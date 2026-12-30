package io.pgdescribe.cli

import io.pgdescribe.core.CheckConfig
import io.pgdescribe.core.CheckRunner
import io.pgdescribe.core.CleanRunner
import io.pgdescribe.core.CodeGenConfig
import io.pgdescribe.core.CompatibilityRunner
import io.pgdescribe.core.DescribeRunner
import io.pgdescribe.core.GenerateRunner
import io.pgdescribe.core.GeneratedVisibility
import io.pgdescribe.core.PgdConfig
import io.pgdescribe.core.SchemaRunner
import io.pgdescribe.core.Severity
import java.nio.file.Path
import java.sql.SQLException
import java.util.logging.Level
import java.util.logging.Logger
import kotlin.io.path.isDirectory
import kotlin.system.exitProcess

internal val USAGE = """
pgd — verify PostgreSQL queries against your migrations, and generate Kotlin for them.

Usage:
  pgd check [options]
  pgd describe <name> [options]
  pgd compat --deployed-dir <path> [options]
  pgd generate [options]
  pgd schema [options]
  pgd clean --url <jdbc> [--format <fmt>]

Options:
  --dir <path>       Project directory holding migrations/, queries/ and pgd.toml
                     (default: db, else .)
  --url <jdbc>       Check against an existing server instead of an embedded one.
                     Also read from PGD_URL. A scratch database is created and dropped;
                     the database named in the URL is never migrated into.
  --queries <path>   Check these queries instead of <dir>/queries. Point it at a
                     previous release's checkout to learn whether a migration
                     breaks the code that is already deployed. For compat, it
                     overrides the deployed project's queries directory.
  --format <fmt>     text (default) or json
  --quiet            Suppress progress messages on stderr
  -h, --help         Show this message

check, describe and generate:
  --package <name>   Package for generated code
  --visibility <mode> Generated visibility: public (default) or internal

compat:
  --deployed-dir <path>  Deployed project directory holding pgd.toml, migrations/
                         and queries/. Compare its queries on both schemas.

generate:
  --out <path>       Output directory for generated Kotlin
  --no-schema        Do not write schema.md / schema.json

schema:
  --out <path>       Where to write schema.md and schema.json (default: --dir)

clean:
  Drops the template and scratch databases pgd has created on a server. Only
  meaningful with --url; an embedded server is discarded when the run ends.

Settings also come from pgd.toml in the project directory; flags win over the file.

Exit codes:
  0  no errors
  1  errors found
  2  bad usage, environment or internal failure
""".trim()

private class Options {
    var dir: String? = null
    var url: String? = System.getenv("PGD_URL")
    var format: String = "text"
    var quiet: Boolean = false
    var queries: String? = null
    var deployedDir: String? = null
    var queryName: String? = null
    var out: String? = null
    var packageName: String? = null
    var visibility: String? = null
    var noSchema: Boolean = false
    var help: Boolean = false
    var problem: String? = null

    fun reject(message: String) {
        if (problem == null) problem = message
    }

    fun selectFormat(value: String?) {
        when (value) {
            "text", "json" -> format = value
            null -> Unit // The parser already recorded a missing value.
            else -> reject("--format must be text or json.")
        }
    }

    val root: Path
        get() {
            dir?.let { return Path.of(it).toAbsolutePath().normalize() }
            // Prefer the documented db/ layout, but tolerate a bare migrations/queries pair.
            val cwd = Path.of("").toAbsolutePath()
            val db = cwd.resolve("db")
            return if (db.resolve("migrations").isDirectory()) db else cwd
        }

    val log: (String) -> Unit
        get() = if (quiet || format == "json") {
            {}
        } else {
            { message -> System.err.println(message) }
        }
}

private val COMMANDS = setOf("check", "describe", "compat", "generate", "schema", "clean")
private val PACKAGE = Regex("""^[A-Za-z_][A-Za-z0-9_]*(\.[A-Za-z_][A-Za-z0-9_]*)*$""")
private val POSTGRES_LOGGER = Logger.getLogger("org.postgresql")

public fun main(args: Array<String>) {
    val command = args.firstOrNull()?.takeUnless { it.startsWith('-') }
    val options = parseOptions(args, command)
    val stdout = System.out
    val json = options.format == "json"
    if (json) System.setOut(System.err)
    val output = CliOutput(stdout, json)

    // pgjdbc can log complete JDBC URLs, including credentials, when parsing fails.
    POSTGRES_LOGGER.level = Level.OFF

    val exitCode = try {
        runCommand(command, options, output)
    } catch (e: SQLException) {
        // Driver and server error messages can echo credentials, even when the URL was valid.
        output.failed(
            "PostgreSQL operation failed. Check the server, connection settings and database permissions.",
            sqlState = e.sqlState,
        )
    } catch (e: Exception) {
        output.failed(e.message ?: e.javaClass.simpleName)
    }
    exitProcess(exitCode)
}

private fun parseOptions(args: Array<String>, command: String?): Options {
    val options = Options()
    options.help = command == "help"
    if (command != null && command !in COMMANDS && !options.help) {
        options.reject("Unknown command '$command'.")
    }

    // Continue after a usage error so --format can still select the report format.
    var i = if (command == null) 0 else 1
    while (i < args.size) {
        val arg = args[i++]
        fun value(): String? {
            val next = args.getOrNull(i)
            if (next == null || next.startsWith("--") || next == "-h") {
                options.reject("$arg needs a value.")
                return null
            }
            i++
            return next
        }
        when (arg) {
            "--dir" -> options.dir = value()
            "--url" -> options.url = value()
            "--queries" -> options.queries = value()
            "--deployed-dir" -> options.deployedDir = value()
            "--out" -> options.out = value()
            "--package" -> options.packageName = value()
            "--visibility" -> options.visibility = value()
            "--format" -> options.selectFormat(value())
            "--quiet" -> options.quiet = true
            "--no-schema" -> options.noSchema = true
            "-h", "--help" -> options.help = true
            else -> if (arg.startsWith("--format=")) {
                options.selectFormat(arg.substringAfter('='))
            } else if (command == "describe" && !arg.startsWith('-')) {
                if (options.queryName == null) options.queryName = arg
                else options.reject("describe takes one query name.")
            } else {
                options.reject("Unknown option '${arg.substringBefore('=')}'.")
            }
        }
    }
    return options
}

private fun runCommand(command: String?, options: Options, output: CliOutput): Int {
    options.problem?.let { return output.badUsage(it) }
    if (options.help) return output.help()
    if (command == null) return output.badUsage("A command is required.")
    if (command == "describe" && options.queryName.isNullOrBlank()) return output.badUsage("describe needs a query name.")
    if (command == "compat" && options.deployedDir == null) return output.badUsage("compat needs --deployed-dir.")
    if (command != "compat" && options.deployedDir != null) return output.badUsage("--deployed-dir is only used by compat.")

    if (command == "clean") {
        val url = options.url ?: return output.badUsage("clean needs --url or PGD_URL.")
        return output.cleaned(CleanRunner.run(url, options.log))
    }

    val root = options.root
    val (fileConfig, configProblems) = PgdConfig.load(root)
    if (configProblems.any { it.severity == Severity.ERROR }) {
        return output.invalidConfig(configProblems, root.parent, command == "generate")
    }

    if (options.visibility != null && command !in setOf("check", "describe", "generate")) {
        return output.badUsage("--visibility is only used by check, describe and generate.")
    }
    val visibility = options.visibility?.let { value ->
        GeneratedVisibility.parse(value)
            ?: return output.badUsage("--visibility must be one of ${GeneratedVisibility.names}.")
    } ?: fileConfig.visibility

    // Flags are relative to the shell, as in --out below.
    val queries = options.queries?.let { Path.of(it).toAbsolutePath().normalize() }
    if (command == "compat") {
        val deployed = Path.of(checkNotNull(options.deployedDir)).toAbsolutePath().normalize()
        val (deployedConfig, deployedProblems) = PgdConfig.load(deployed)
        if (deployedProblems.any { it.severity == Severity.ERROR }) {
            return output.invalidConfig(deployedProblems, root.parent, generate = false)
        }
        val deployedCheck = CheckConfig(
            migrationsDir = deployed.resolve(deployedConfig.migrations),
            queriesDir = queries ?: deployed.resolve(deployedConfig.queries),
            existingUrl = options.url,
            nullability = deployedConfig.nullability,
        )
        return output.checked(CompatibilityRunner.run(deployedCheck, root.resolve(fileConfig.migrations), options.log), root.parent)
    }

    val checkConfig = CheckConfig(
        migrationsDir = root.resolve(fileConfig.migrations),
        queriesDir = queries ?: root.resolve(fileConfig.queries),
        existingUrl = options.url,
        nullability = fileConfig.nullability,
    )
    val codegen = CodeGenConfig(options.packageName ?: fileConfig.packageName, fileConfig.typeAliases, visibility)
    if (command != "schema" && !PACKAGE.matches(codegen.packageName)) {
        return output.badUsage("'${codegen.packageName}' is not a valid Kotlin package name.")
    }

    return when (command) {
        "check" -> output.checked(CheckRunner.run(checkConfig, codegen, options.log), root.parent)
        "describe" -> output.described(
            DescribeRunner.run(checkNotNull(options.queryName), checkConfig, codegen, options.log), root.parent,
        )
        "schema" -> {
            val out = options.out?.let { Path.of(it).toAbsolutePath().normalize() } ?: root
            output.checked(SchemaRunner.run(checkConfig, out, options.log), root.parent)
        }
        else -> {
            val report = GenerateRunner.run(
                config = checkConfig,
                codegen = codegen,
                // Flags are relative to the shell; pgd.toml paths are relative to pgd.toml.
                outputDir = options.out?.let { Path.of(it).toAbsolutePath().normalize() }
                    ?: root.resolve(fileConfig.output).normalize(),
                schemaDir = if (options.noSchema) null else root,
                log = options.log,
            )
            output.generated(report, root.parent)
        }
    }
}
