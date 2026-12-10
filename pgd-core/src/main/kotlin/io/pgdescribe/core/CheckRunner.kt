package io.pgdescribe.core

import java.nio.file.Path
import kotlin.io.path.extension
import kotlin.io.path.isDirectory
import kotlin.io.path.isRegularFile
import kotlin.io.path.walk

public data class CheckConfig(
    val migrationsDir: Path,
    val queriesDir: Path,
    /** When set (or `PGD_URL`), use this server instead of starting an embedded one. */
    val existingUrl: String? = null,
    val nullability: NullabilityMode = NullabilityMode.AUTO,
) {
    public companion object {
        public fun forRoot(root: Path, existingUrl: String? = null): CheckConfig = CheckConfig(
            migrationsDir = root.resolve("migrations"),
            queriesDir = root.resolve("queries"),
            existingUrl = existingUrl,
        )
    }
}

/** Everything both `check` and `generate` need from one pass over the project. */
public data class ProjectAnalysis(
    val analyzed: List<AnalyzedQuery>,
    val diagnostics: List<Diagnostic>,
    val migrationsApplied: Int,
    val queriesParsed: Int,
    val catalog: PgCatalog = PgCatalog.EMPTY,
    /**
     * The effective nullability mode, e.g. `precise, proved with libpg_query`. It
     * decides the generated types, so the report says which one ran rather
     * than leaving it to a log line.
     */
    val nullability: String? = null,
    val postgresVersion: String? = null,
) {
    public val ok: Boolean get() = diagnostics.none { it.severity == Severity.ERROR }

    public fun toReport(): CheckReport = CheckReport(
        ok = ok,
        migrationsApplied = migrationsApplied,
        queriesChecked = queriesParsed,
        diagnostics = diagnostics,
        nullability = nullability,
    )
}

/**
 * Applies the migrations to a scratch database and asks Postgres to describe
 * every query.
 */
public object ProjectAnalyzer {

    public fun analyze(config: CheckConfig, log: (String) -> Unit = {}): ProjectAnalysis =
        analyze(config, log, sources = null)

    internal fun analyze(
        config: CheckConfig,
        log: (String) -> Unit,
        sources: QuerySources?,
        signatureTypes: MutableMap<String, SignatureTypes>? = null,
    ): ProjectAnalysis {
        val diagnostics = mutableListOf<Diagnostic>()

        if (!config.migrationsDir.isDirectory()) {
            return ProjectAnalysis(
                analyzed = emptyList(),
                diagnostics = listOf(
                    Diagnostic(
                        severity = Severity.ERROR,
                        code = Diagnostic.NO_MIGRATIONS,
                        file = config.migrationsDir.toString(),
                        line = 1,
                        message = "Migrations directory not found.",
                        hint = "Create it and add a migration, e.g. migrations/V001__initial.sql.",
                    ),
                ),
                migrationsApplied = 0,
                queriesParsed = 0,
            )
        }

        val migrations = Migrations.load(config.migrationsDir)
        if (migrations.isEmpty()) {
            diagnostics += Diagnostic(
                severity = Severity.WARNING,
                code = Diagnostic.NO_MIGRATIONS,
                file = config.migrationsDir.toString(),
                line = 1,
                message = "No migrations found; every query will be checked against an empty schema.",
                hint = "Migration files are named V<version>__<description>.sql, e.g. V001__users.sql.",
            )
        }

        val (queries, queryDiagnostics) = sources ?: readQuerySources(config.queriesDir)
        diagnostics += queryDiagnostics

        val parser = when (config.nullability) {
            NullabilityMode.CONSERVATIVE -> null
            NullabilityMode.AUTO -> SqlParsers.available()
            NullabilityMode.PRECISE -> SqlParsers.available() ?: return ProjectAnalysis(
                analyzed = emptyList(),
                diagnostics = diagnostics + Diagnostic(
                    severity = Severity.ERROR,
                    code = Diagnostic.NATIVE_UNAVAILABLE,
                    file = config.migrationsDir.toString(),
                    line = 1,
                    message = "nullability is set to precise, but Postgres' parser is not available.",
                    hint = "Install libpg_query (brew install libpg_query) and put pgd-native on the " +
                        "classpath, or set nullability = \"auto\" in ${PgdConfig.FILE_NAME}.",
                ),
                migrationsApplied = 0,
                queriesParsed = 0,
            )
        }
        log(
            if (parser != null) {
                "Nullability: proving with ${parser.description}"
            } else if (config.nullability == NullabilityMode.AUTO) {
                "Nullability: conservative (Postgres' parser not installed)"
            } else {
                "Nullability: conservative"
            },
        )
        val nullability = when {
            parser != null && config.nullability == NullabilityMode.AUTO -> "auto, proved with ${parser.description}"
            parser != null -> "precise, proved with ${parser.description}"
            config.nullability == NullabilityMode.AUTO -> "auto, conservative (Postgres' parser not installed)"
            else -> "conservative"
        }

        val analyzed = mutableListOf<AnalyzedQuery>()
        var catalog = PgCatalog.EMPTY
        var postgresVersion: String? = null
        val server = if (config.existingUrl != null) {
            ExistingPostgresServer(config.existingUrl)
        } else {
            EmbeddedPostgresServer.start()
        }

        server.use {
            log("Using ${server.description}")
            val prepared = ScratchDatabases.prepare(server, migrations, log)
            val scratch = prepared.database
                ?: return ProjectAnalysis(
                    analyzed = emptyList(),
                    diagnostics = diagnostics + prepared.diagnostics,
                    migrationsApplied = 0,
                    queriesParsed = 0,
                )
            try {
                scratch.connect().use { connection ->
                    log(
                        if (prepared.clonedFromTemplate && !prepared.builtTemplate) {
                            "Cloned ${migrations.size} migration(s) into ${scratch.name}"
                        } else {
                            "Applied ${migrations.size} migration(s) to ${scratch.name}"
                        },
                    )

                    catalog = PgCatalog.read(connection)
                    postgresVersion = connection.metaData.databaseProductVersion

                    val analyzer = QueryAnalyzer(connection, parser)
                    val signatureReader = signatureTypes?.let { SignatureTypeReader(connection) }
                    for (query in queries) {
                        val analysis = analyzer.analyze(query)
                        diagnostics += analysis.diagnostics
                        analysis.analyzed?.let {
                            analyzed += it
                            if (signatureReader != null && analysis.diagnostics.none { it.code == Diagnostic.UNRESOLVED_PARAM }) {
                                signatureTypes[query.name] = signatureReader.read(it)
                            }
                        }
                    }
                }
            } finally {
                scratch.close()
            }
        }

        return ProjectAnalysis(
            analyzed = analyzed,
            diagnostics = diagnostics.sortedWith(compareBy({ it.file }, { it.line }, { it.code })),
            migrationsApplied = migrations.size,
            queriesParsed = queries.size,
            catalog = catalog,
            nullability = nullability,
            postgresVersion = postgresVersion,
        )
    }
}

internal data class QuerySources(val queries: List<ParsedQuery>, val diagnostics: List<Diagnostic>)

@OptIn(kotlin.io.path.ExperimentalPathApi::class)
internal fun readQuerySources(dir: Path): QuerySources {
    val queryFiles = if (dir.isDirectory()) {
        dir.walk()
            .filter { it.isRegularFile() && it.extension.equals("sql", ignoreCase = true) }
            .sortedBy { it.toString() }
            .toList()
    } else {
        emptyList()
    }
    val diagnostics = mutableListOf<Diagnostic>()
    if (queryFiles.isEmpty()) {
        diagnostics += Diagnostic(
            severity = Severity.WARNING,
            code = Diagnostic.NO_QUERIES,
            file = dir.toString(),
            line = 1,
            message = "No .sql query files found.",
            hint = "Add one, e.g. queries/users.sql with a `-- name: FindUser :one` header.",
        )
    }

    val names = linkedMapOf<String, ParsedQuery>()
    for (file in queryFiles) {
        val parsed = QueryParser.parseFile(file)
        diagnostics += parsed.diagnostics
        for (query in parsed.queries) {
            val first = names.putIfAbsent(query.name, query)
            if (first != null) {
                diagnostics += Diagnostic(
                    severity = Severity.ERROR,
                    code = Diagnostic.DUPLICATE_QUERY_NAME,
                    file = query.file.toString(),
                    line = query.headerLine,
                    query = query.name,
                    message = "Duplicate query name '${query.name}'.",
                    detail = "First declared at ${first.file}:${first.headerLine}.",
                    hint = "Query names must be unique across all SQL files. Rename one of them.",
                )
            }
        }
    }
    return QuerySources(names.values.toList(), diagnostics)
}

/** `pgd check`: validate the SQL and generated Kotlin, without writing outputs. */
public object CheckRunner {
    public fun run(config: CheckConfig, log: (String) -> Unit = {}): CheckReport =
        run(config, CodeGenConfig(), log)

    public fun run(config: CheckConfig, codegen: CodeGenConfig, log: (String) -> Unit = {}): CheckReport =
        planGeneration(config, codegen, log).analysis.toReport()
}
