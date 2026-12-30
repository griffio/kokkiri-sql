package io.pgdescribe.core

import java.nio.file.Path
import kotlin.io.path.createParentDirectories
import kotlin.io.path.writeText
import kotlinx.serialization.Serializable

@Serializable
public data class GenerateReport(
    val ok: Boolean,
    val migrationsApplied: Int,
    val queriesChecked: Int,
    /** Paths written, relative to the output directory. Empty when nothing was written. */
    val written: List<String>,
    val diagnostics: List<Diagnostic>,
    /** How nullability was decided, e.g. `precise, proved with libpg_query`; null when no analysis ran. */
    val nullability: String? = null,
) {
    public val errorCount: Int get() = diagnostics.count { it.severity == Severity.ERROR }
    public val warningCount: Int get() = diagnostics.count { it.severity == Severity.WARNING }
}

/**
 * `pgd generate`: check, then emit Kotlin. Nothing is written unless the whole
 * project checks clean, so a half-generated source tree is never left behind.
 */
public object GenerateRunner {

    public fun run(
        config: CheckConfig,
        codegen: CodeGenConfig,
        outputDir: Path,
        /** Where `schema.md` and `schema.json` go; null to skip them. */
        schemaDir: Path? = null,
        log: (String) -> Unit = {},
    ): GenerateReport {
        val (analysis, files) = planGeneration(config, codegen, log)
        val extras = if (analysis.ok && schemaDir != null) {
            listOf(
                schemaDir.resolve("schema.md") to SchemaWriter.toMarkdown(analysis.catalog),
                schemaDir.resolve("schema.json") to SchemaWriter.toJson(analysis.catalog),
            )
        } else {
            emptyList()
        }

        if (analysis.ok) {
            for (file in files) {
                val target = outputDir.resolve(file.relativePath)
                target.createParentDirectories()
                target.writeText(file.contents)
                // The path on disk, not the package-relative one, which reads
                // like a directory that exists and usually does not.
                log("Wrote ${display(target)}")
            }
            for ((target, contents) in extras) {
                target.createParentDirectories()
                target.writeText(contents)
                log("Wrote ${display(target)}")
            }
        }

        return GenerateReport(
            ok = analysis.ok,
            migrationsApplied = analysis.migrationsApplied,
            queriesChecked = analysis.queriesParsed,
            written = if (analysis.ok) files.map { it.relativePath } + extras.map { it.first.fileName.toString() } else emptyList(),
            diagnostics = analysis.diagnostics,
            nullability = analysis.nullability,
        )
    }
}

internal data class GenerationPlan(
    val analysis: ProjectAnalysis,
    val files: List<GeneratedFile>,
    val queries: Map<String, KotlinQuery> = emptyMap(),
)

/** Build the same Kotlin in memory for both commands before writing any files. */
internal fun planGeneration(config: CheckConfig, codegen: CodeGenConfig, log: (String) -> Unit): GenerationPlan =
    planGeneration(config, codegen, ProjectAnalyzer.analyze(config, log))

internal fun planGeneration(config: CheckConfig, codegen: CodeGenConfig, analysis: ProjectAnalysis): GenerationPlan {
    if (!analysis.ok) return GenerationPlan(analysis, emptyList())

    val registry = TypeRegistry(analysis.catalog, codegen.typeAliases)
    val (files, problems, queries) = CodeGenerator.generate(analysis.analyzed, codegen, registry)
    val enumProblems = registry.enumProblems.map { problem ->
        Diagnostic(
            severity = Severity.ERROR,
            code = Diagnostic.ENUM_COLLISION,
            file = config.migrationsDir.toString(),
            line = 1,
            message = problem,
            hint = "Rename the type or label, or map it to text in pgd.toml under [types].",
        )
    }
    val keyProblems = registry.keyProblems.map { problem ->
        Diagnostic(
            severity = Severity.ERROR,
            code = Diagnostic.KEY_TYPE,
            file = config.migrationsDir.toString(),
            line = 1,
            message = problem,
            hint = "Rename or move the colliding table so each generated key wrapper has a unique Kotlin name.",
        )
    }
    val diagnostics = (analysis.diagnostics + problems + enumProblems + keyProblems)
        .sortedWith(compareBy({ it.file }, { it.line }, { it.code }))
    return GenerationPlan(analysis.copy(diagnostics = diagnostics), files, queries)
}

/** A written path, relative to the working directory when it is underneath it. */
private fun display(path: Path): String {
    val absolute = path.toAbsolutePath().normalize()
    val here = Path.of("").toAbsolutePath().normalize()
    return if (absolute.startsWith(here)) here.relativize(absolute).toString() else absolute.toString()
}

/** `pgd schema`: write the schema snapshot without generating any Kotlin. */
public object SchemaRunner {

    public fun run(config: CheckConfig, outputDir: Path, log: (String) -> Unit = {}): CheckReport {
        val analysis = ProjectAnalyzer.analyze(config, log)
        if (analysis.ok) {
            for ((name, contents) in listOf(
                "schema.md" to SchemaWriter.toMarkdown(analysis.catalog),
                "schema.json" to SchemaWriter.toJson(analysis.catalog),
            )) {
                val target = outputDir.resolve(name)
                target.createParentDirectories()
                target.writeText(contents)
                log("Wrote ${display(target)}")
            }
        }
        return analysis.toReport()
    }
}

/** `pgd clean`: drop every template and scratch database pgd has left behind. */
public object CleanRunner {
    public fun run(url: String, log: (String) -> Unit = {}): Int =
        ExistingPostgresServer(url).use { ScratchDatabases.clean(it, log) }
}
