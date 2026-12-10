package io.pgdescribe.cli

import io.pgdescribe.core.CheckReport
import io.pgdescribe.core.DescribeReport
import io.pgdescribe.core.Diagnostic
import io.pgdescribe.core.GenerateReport
import io.pgdescribe.core.QueryDescription
import io.pgdescribe.core.Reporters
import java.io.PrintStream
import java.nio.file.Path
import kotlinx.serialization.EncodeDefault
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

@Serializable
private enum class FailureCategory {
    @SerialName("validation") VALIDATION,
    @SerialName("usage") USAGE,
    @SerialName("environment") ENVIRONMENT,
}

@Serializable
private data class Failure(
    val category: FailureCategory,
    val message: String? = null,
    val sqlState: String? = null,
)

@OptIn(ExperimentalSerializationApi::class)
@Serializable
private data class CliReport(
    val failure: Failure? = null,
    val migrationsApplied: Int = 0,
    val queriesChecked: Int = 0,
    val diagnostics: List<Diagnostic> = emptyList(),
    val nullability: String? = null,
    val written: List<String>? = null,
    val databasesDropped: Int? = null,
    val help: String? = null,
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    val deployedMigrationsApplied: Int? = null,
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    val postgresVersion: String? = null,
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    val description: QueryDescription? = null,
) {
    val reportVersion: Int = 1
    val ok: Boolean = failure == null
}

internal class CliOutput(private val stdout: PrintStream, private val json: Boolean) {
    fun checked(report: CheckReport, relativeTo: Path?): Int = checked(
        report.ok, report.migrationsApplied, report.queriesChecked, report.diagnostics, report.nullability,
        deployedMigrationsApplied = report.deployedMigrationsApplied,
    ) { stdout.print(Reporters.toText(report, relativeTo)) }

    fun generated(report: GenerateReport, relativeTo: Path?): Int = checked(
        report.ok, report.migrationsApplied, report.queriesChecked, report.diagnostics, report.nullability, report.written,
    ) { stdout.print(Reporters.toText(report, relativeTo)) }

    fun described(report: DescribeReport, relativeTo: Path?): Int = checked(
        report.ok, report.migrationsApplied, report.queriesChecked, report.diagnostics, report.nullability,
        postgresVersion = report.postgresVersion, description = report.description,
    ) { stdout.print(Reporters.toText(report, relativeTo)) }

    fun invalidConfig(diagnostics: List<Diagnostic>, relativeTo: Path?, generate: Boolean): Int =
        checked(ok = false, diagnostics = diagnostics, written = if (generate) emptyList() else null) {
            stdout.print(Reporters.toText(diagnostics, relativeTo))
        }

    private fun checked(
        ok: Boolean,
        migrationsApplied: Int = 0,
        queriesChecked: Int = 0,
        diagnostics: List<Diagnostic>,
        nullability: String? = null,
        written: List<String>? = null,
        deployedMigrationsApplied: Int? = null,
        postgresVersion: String? = null,
        description: QueryDescription? = null,
        text: () -> Unit,
    ): Int {
        val failure = when {
            ok -> null
            diagnostics.any { it.code == Diagnostic.NATIVE_UNAVAILABLE } -> Failure(FailureCategory.ENVIRONMENT)
            else -> Failure(FailureCategory.VALIDATION)
        }
        return emit(
            CliReport(
                failure, migrationsApplied, queriesChecked, diagnostics, nullability, written,
                deployedMigrationsApplied = deployedMigrationsApplied,
                postgresVersion = postgresVersion,
                description = description,
            ),
            if (ok) 0 else 1,
            text,
        )
    }

    fun cleaned(dropped: Int): Int = emit(CliReport(databasesDropped = dropped), 0) {
        stdout.println("Dropped $dropped database(s).")
    }

    fun help(): Int = emit(CliReport(help = USAGE), 0) { stdout.println(USAGE) }

    fun badUsage(message: String): Int = emit(CliReport(Failure(FailureCategory.USAGE, message)), 2) {
        System.err.println("pgd: $message\n\n$USAGE")
    }

    fun failed(message: String, sqlState: String? = null): Int =
        emit(CliReport(Failure(FailureCategory.ENVIRONMENT, message, sqlState)), 2) {
            val state = sqlState?.let { " (SQLSTATE $it)" }.orEmpty()
            System.err.println("pgd: $message$state")
        }

    private fun emit(report: CliReport, exitCode: Int, text: () -> Unit): Int {
        if (json) {
            stdout.write((JSON.encodeToString(report) + "\n").toByteArray(Charsets.UTF_8))
            stdout.flush()
        } else {
            text()
        }
        return exitCode
    }

    private companion object {
        val JSON = Json {
            prettyPrint = true
            encodeDefaults = true
        }
    }
}
