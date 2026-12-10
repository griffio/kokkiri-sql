package io.pgdescribe.core

import java.nio.file.Path
import kotlinx.serialization.json.Json

public object Reporters {

    private val json = Json {
        prettyPrint = true
        encodeDefaults = true
    }

    public fun toJson(report: CheckReport): String = json.encodeToString(CheckReport.serializer(), report)

    public fun toJson(report: GenerateReport): String = json.encodeToString(GenerateReport.serializer(), report)

    public fun toText(report: CheckReport, relativeTo: Path? = null): String =
        diagnostics(report.diagnostics, relativeTo) +
            summary(
                report.queriesChecked,
                report.migrationsApplied,
                report.errorCount,
                report.warningCount,
                report.nullability,
                report.deployedMigrationsApplied,
            )

    public fun toText(report: GenerateReport, relativeTo: Path? = null): String = buildString {
        append(diagnostics(report.diagnostics, relativeTo))
        append(
            summary(
                report.queriesChecked,
                report.migrationsApplied,
                report.errorCount,
                report.warningCount,
                report.nullability,
            ),
        )
        append(
            if (report.written.isEmpty()) {
                "Wrote nothing.\n"
            } else {
                "Wrote ${report.written.size} file(s): ${report.written.joinToString(", ")}\n"
            },
        )
    }

    public fun toText(report: DescribeReport, relativeTo: Path? = null): String = buildString {
        append(diagnostics(report.diagnostics, relativeTo))
        val query = report.description
        if (query != null) {
            val file = displayPath(query.file, relativeTo)
            append("${query.name} ${query.cardinality} at $file:${query.headerLine} (SQL starts on line ${query.sqlStartLine})\n")
        }
        report.postgresVersion?.let { append("PostgreSQL $it\n") }
        report.nullability?.let { append("Nullability: $it\n") }
        if (query != null) {
            append("\nKotlin package ${query.kotlinPackage}\n")
            query.kotlinSignatures.forEach { append("$it\n") }
            if (query.parameters.isNotEmpty()) {
                append("\nParameters\n")
                for (param in query.parameters) {
                    append("  \$${param.index} ${param.kotlinName}: ${param.postgresType} → ${param.kotlinType}\n")
                }
            }
            if (query.columns.isNotEmpty()) {
                append(if (query.cardinality == Cardinality.COPY.tag) "\nCOPY fields\n" else "\nResult columns\n")
                for (column in query.columns) {
                    append("  ${column.index}. ${column.label}: ${column.postgresType} → ${column.kotlinName}: ${column.kotlinType}\n")
                    append("     ${column.evidence.explanation}\n")
                }
            }
        }
    }

    /** Renders a bare diagnostic list, for problems found before any run starts. */
    public fun toText(diagnostics: List<Diagnostic>, relativeTo: Path? = null): String =
        diagnostics(diagnostics, relativeTo)

    /** Compact, one problem per block, always `file:line:col`. */
    private fun diagnostics(diagnostics: List<Diagnostic>, relativeTo: Path?): String {
        val out = StringBuilder()
        for (d in diagnostics) {
            val file = displayPath(d.file, relativeTo)
            val position = listOfNotNull(file, d.line.toString(), d.column?.toString()).joinToString(":")
            val subject = d.query?.let { "$it: " } ?: ""
            out.append("$position: ${d.severity.name.lowercase()} [${d.code}] $subject${d.message}\n")
            d.change?.let { out.append("  Changed from '${it.before}' to '${it.after}'.\n") }
            d.detail?.let { out.append("  detail: $it\n") }
            d.hint?.let { out.append("  hint:   $it\n") }
        }
        if (diagnostics.isNotEmpty()) out.append('\n')
        return out.toString()
    }

    private fun displayPath(file: String, relativeTo: Path?): String = relativeTo?.let { root ->
        runCatching { root.relativize(Path.of(file)).toString() }.getOrDefault(file)
    } ?: file

    private fun summary(
        queries: Int, migrations: Int, errors: Int, warnings: Int, nullability: String?, deployedMigrations: Int? = null,
    ): String =
        "Checked $queries quer${if (queries == 1) "y" else "ies"} against " +
            (deployedMigrations?.let { "$it deployed and $migrations candidate migration(s)" } ?: "$migrations migration(s)") + ": " +
            "$errors error(s), $warnings warning(s).\n" +
            // The mode decides the generated types, so a build log must say which ran.
            (nullability?.let { "Nullability: $it.\n" } ?: "")
}
