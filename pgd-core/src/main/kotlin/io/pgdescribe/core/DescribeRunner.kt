package io.pgdescribe.core

import kotlinx.serialization.Serializable

@Serializable
public data class DescribedParameter(
    val index: Int,
    val name: String?,
    val postgresType: String,
    val kotlinName: String,
    val kotlinType: String,
    val nullable: Boolean,
)

@Serializable
public data class DescribedColumn(
    val index: Int,
    val label: String,
    val postgresType: String,
    val kotlinName: String,
    val kotlinType: String,
    val baseTable: String?,
    val baseColumn: String?,
    val nullable: Boolean,
    val evidence: NullabilityEvidence,
)

@Serializable
public data class QueryDescription(
    val name: String,
    val file: String,
    val headerLine: Int,
    val sqlStartLine: Int,
    val cardinality: String,
    val parameters: List<DescribedParameter>,
    /** For COPY these are the input fields, in COPY order. */
    val columns: List<DescribedColumn>,
    val kotlinPackage: String,
    val kotlinSignatures: List<String>,
)

public data class DescribeReport(
    val diagnostics: List<Diagnostic>,
    val migrationsApplied: Int = 0,
    val queriesChecked: Int = 0,
    val postgresVersion: String? = null,
    val nullability: String? = null,
    val description: QueryDescription? = null,
) {
    public val ok: Boolean get() = diagnostics.none { it.severity == Severity.ERROR }
}

/** Describe a single named query using the same analysis and type mapping as generation. */
public object DescribeRunner {
    public fun run(
        name: String,
        config: CheckConfig,
        codegen: CodeGenConfig = CodeGenConfig(),
        log: (String) -> Unit = {},
    ): DescribeReport {
        val sources = readQuerySources(config.queriesDir)
        val query = sources.queries.singleOrNull { it.name == name }
        val diagnostics = sources.diagnostics.filter { it.query == name }
        if (query == null && diagnostics.isEmpty()) {
            return DescribeReport(listOf(Diagnostic(
                severity = Severity.ERROR,
                code = Diagnostic.QUERY_NOT_FOUND,
                file = config.queriesDir.toString(),
                line = 1,
                query = name,
                message = "No query named '$name' was found.",
                hint = "Use the exact name from a `-- name:` header in this project's queries directory.",
            )))
        }
        // A malformed or empty declaration is omitted by the parser, but still claims its name.
        val headerCodes = setOf(Diagnostic.MALFORMED_HEADER, Diagnostic.UNKNOWN_CARDINALITY, Diagnostic.EMPTY_QUERY)
        val locations = (listOfNotNull(query?.let { it.file.toString() to it.headerLine }) +
            diagnostics.filter { it.code in headerCodes }.map { it.file to it.line }).distinct()
        if (locations.size > 1 && diagnostics.none { it.code == Diagnostic.DUPLICATE_QUERY_NAME }) {
            val (file, line) = locations.first()
            return DescribeReport(diagnostics + Diagnostic(
                severity = Severity.ERROR,
                code = Diagnostic.DUPLICATE_QUERY_NAME,
                file = file,
                line = line,
                query = name,
                message = "Query name '$name' is ambiguous.",
                detail = "Declared at ${locations.joinToString { (path, number) -> "$path:$number" }}.",
                hint = "Give each query its own name.",
            ))
        }
        if (query == null || diagnostics.any { it.severity == Severity.ERROR }) return DescribeReport(diagnostics)

        val selected = QuerySources(listOf(query), diagnostics)
        val plan = planGeneration(config, codegen, ProjectAnalyzer.analyze(config, log, selected))
        val analysis = plan.analysis
        val analyzed = analysis.analyzed.singleOrNull()
        val description = if (analysis.ok && analyzed != null) {
            describe(analyzed, plan.queries.getValue(name), codegen.packageName)
        } else null
        return DescribeReport(
            diagnostics = analysis.diagnostics,
            migrationsApplied = analysis.migrationsApplied,
            queriesChecked = analysis.queriesParsed,
            postgresVersion = analysis.postgresVersion,
            nullability = if (analyzed?.nullabilityFallback == true) {
                "conservative (no usable parse tree for this query)"
            } else analysis.nullability,
            description = description,
        )
    }

    private fun describe(analyzed: AnalyzedQuery, kotlin: KotlinQuery, packageName: String): QueryDescription {
        val query = analyzed.query
        return QueryDescription(
            name = query.name,
            file = query.file.toString(),
            headerLine = query.headerLine,
            sqlStartLine = query.sqlStartLine,
            cardinality = query.cardinality.tag,
            parameters = analyzed.params.zip(kotlin.params) { param, generated ->
                DescribedParameter(
                    param.index, param.name, checkNotNull(param.typeName), generated.name, generated.kotlinType, param.nullable,
                )
            },
            columns = analyzed.columns.zip(kotlin.columns) { column, generated ->
                DescribedColumn(
                    column.index, column.label, checkNotNull(column.typeName), generated.property, generated.kotlinType,
                    column.baseTable, column.baseColumn, column.nullable, checkNotNull(column.nullabilityEvidence),
                )
            },
            kotlinPackage = packageName,
            kotlinSignatures = kotlin.signatures,
        )
    }
}
