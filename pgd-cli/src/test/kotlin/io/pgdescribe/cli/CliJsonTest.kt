package io.pgdescribe.cli

import io.pgdescribe.core.EmbeddedPostgresServer
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import kotlin.io.path.createDirectory
import kotlin.io.path.readText
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Rule
import org.junit.rules.TemporaryFolder

class CliJsonTest {
    @get:Rule
    val temp = TemporaryFolder()

    @Test
    fun `successful commands retain their report fields and write only JSON`() {
        val root = project()
        val out = temp.newFolder().toPath().toString()
        EmbeddedPostgresServer.start().use { server ->
            val url = server.urlFor("postgres")
            val flags = arrayOf("--format", "json", "--dir", root.toString(), "--url", url)

            val checked = run("check", *flags).report(0)
            assertEquals(1, checked.getValue("migrationsApplied").jsonPrimitive.int)
            assertEquals(1, checked.getValue("queriesChecked").jsonPrimitive.int)
            assertEquals("conservative", checked.getValue("nullability").jsonPrimitive.content)
            assertTrue(checked.getValue("diagnostics").jsonArray.isEmpty())

            val generated = run("generate", *flags, "--out", out, "--no-schema").report(0)
            assertTrue(generated.getValue("written").jsonArray.isNotEmpty())
            val schema = run("schema", *flags, "--out", out).report(0)
            assertEquals(1, schema.getValue("migrationsApplied").jsonPrimitive.int)

            val cleaned = run("clean", "--url", url, "--format=json").report(0)
            assertEquals(1, cleaned.getValue("databasesDropped").jsonPrimitive.int)
        }
    }

    @Test
    fun `malformed TOML and incorrect settings carry file diagnostics`() {
        for (contents in listOf("package = [", "types = 42")) {
            val root = temp.newFolder().toPath()
            val config = root.resolve("pgd.toml").apply { writeText(contents) }
            val report = run("check", "--dir", root.toString(), "--format", "json").report(1, "validation")
            val diagnostic = report.getValue("diagnostics").jsonArray.first().jsonObject
            assertEquals(config.toString(), diagnostic.getValue("file").jsonPrimitive.content)
            assertEquals("PGD5001", diagnostic.getValue("code").jsonPrimitive.content)
            assertEquals(1, diagnostic.getValue("line").jsonPrimitive.int)
            assertTrue(diagnostic.getValue("column").jsonPrimitive.int >= 1)
            assertTrue(diagnostic.getValue("hint").jsonPrimitive.content.isNotBlank())
        }
    }

    @Test
    fun `rejected SQL keeps the PostgreSQL hint and location`() {
        val root = project(column = "idd")
        val report = run("check", "--dir", root.toString(), "--format", "json").report(1, "validation")
        val diagnostic = report.getValue("diagnostics").jsonArray.single().jsonObject
        assertEquals("PGD1001", diagnostic.getValue("code").jsonPrimitive.content)
        assertEquals("42703", diagnostic.getValue("sqlState").jsonPrimitive.content)
        assertEquals(root.resolve("queries/users.sql").toString(), diagnostic.getValue("file").jsonPrimitive.content)
        assertEquals(2, diagnostic.getValue("line").jsonPrimitive.int)
        assertEquals(8, diagnostic.getValue("column").jsonPrimitive.int)
        assertTrue("users.id" in diagnostic.getValue("hint").jsonPrimitive.content)
    }

    @Test
    fun `a missing parser is an environment failure with the existing diagnostic exit code`() {
        val root = project()
        root.resolve("pgd.toml").writeText("nullability = \"precise\"\n")
        val report = run("check", "--dir", root.toString(), "--format", "json").report(1, "environment")
        val diagnostic = report.getValue("diagnostics").jsonArray.single().jsonObject
        assertEquals("PGD5002", diagnostic.getValue("code").jsonPrimitive.content)
        assertTrue(diagnostic.getValue("hint").jsonPrimitive.content.isNotBlank())
    }

    @Test
    fun `bad arguments emit a usage failure even when format follows the error`() {
        val badInvocations = listOf(
            arrayOf("check", "--unknown", "--format", "json"),
            arrayOf("check", "--format", "json", "--dir"),
            arrayOf("check", "--url", "--format", "json"),
            arrayOf("unknown", "--format=json"),
            arrayOf("--format", "json"),
            arrayOf("clean", "--format", "json"),
            arrayOf("check", "--format", "json", "--format", "xml"),
        )
        for (args in badInvocations) {
            val report = run(*args).report(2, "usage")
            assertTrue(report.getValue("failure").jsonObject.getValue("message").jsonPrimitive.content.isNotBlank())
        }
    }

    @Test
    fun `help emits one JSON report when requested and defaults to text`() {
        val report = run("--help", "--format", "json").report(0)
        assertTrue("Usage:" in report.getValue("help").jsonPrimitive.content)
        val text = run("--help")
        assertEquals(0, text.exitCode)
        assertTrue("Usage:" in text.stdout)
    }

    @Test
    fun `connection failures report SQLSTATE without exposing credentials on either stream`() {
        val root = project()
        val username = "nonexistent_pgd_test_user"
        val password = "pgd-test%20password"
        EmbeddedPostgresServer.start().use { server ->
            val url = server.urlFor("postgres").substringBefore('?') + "?user=$username&password=$password"
            val result = run("check", "--dir", root.toString(), "--url", url, "--format", "json")
            val report = result.report(2, "environment")
            assertEquals("28000", report.getValue("failure").jsonObject.getValue("sqlState").jsonPrimitive.content)
            result.assertCredentialsAbsent(username, password, "pgd-test password")
        }

        // Exercise both pgd's URL parser and the driver's URL parser.
        for (url in listOf("not-a-jdbc-url", "jdbc:postgresql://127.0.0.1:badport/postgres")) {
            val result = run("clean", "--url", "$url?user=$username&password=$password", "--format", "json")
            result.report(2, "environment")
            result.assertCredentialsAbsent(username, password, "pgd-test password")
        }
    }

    @Test
    fun `unexpected output failure still produces a report`() {
        val root = project()
        val out = temp.newFolder().toPath()
        out.resolve("schema.md").createDirectory()
        val report = run("schema", "--dir", root.toString(), "--out", out.toString(), "--format", "json")
            .report(2, "environment")
        assertTrue("schema.md" in report.getValue("failure").jsonObject.getValue("message").jsonPrimitive.content)
    }

    private fun project(column: String = "id"): Path {
        val root = temp.newFolder().toPath()
        root.resolve("pgd.toml").writeText("nullability = \"conservative\"\n")
        root.resolve("migrations").createDirectory().resolve("V001__users.sql")
            .writeText("CREATE TABLE users (id bigint NOT NULL);\n")
        root.resolve("queries").createDirectory().resolve("users.sql")
            .writeText("-- name: FindUsers :many\nSELECT $column FROM users;\n")
        return root
    }

    private fun run(vararg args: String): Invocation {
        val executable = if (System.getProperty("os.name").startsWith("Windows")) "java.exe" else "java"
        val java = Path.of(System.getProperty("java.home"), "bin", executable).toString()
        val classpath = System.getProperty("pgd.cli.classpath")
        val stdout = temp.newFile()
        val stderr = temp.newFile()
        val process = ProcessBuilder(java, "-Dpgd.native.disabled=true", "-cp", classpath, "io.pgdescribe.cli.MainKt", *args)
            .redirectOutput(stdout)
            .redirectError(stderr)
            .apply { environment().remove("PGD_URL") }
            .start()
        try {
            assertTrue(process.waitFor(60, TimeUnit.SECONDS), "CLI process timed out")
            return Invocation(process.exitValue(), stdout.toPath().readText(), stderr.toPath().readText())
        } finally {
            if (process.isAlive) process.destroyForcibly()
        }
    }

    private data class Invocation(val exitCode: Int, val stdout: String, val stderr: String) {
        fun report(expectedExit: Int, category: String? = null): JsonObject {
            assertEquals(expectedExit, exitCode, "$stdout\n$stderr")
            // Parsing the entire stream also fails on progress lines or a second document.
            val report = Json.parseToJsonElement(stdout).jsonObject
            assertEquals(1, report.getValue("reportVersion").jsonPrimitive.int)
            assertEquals(expectedExit == 0, report.getValue("ok").jsonPrimitive.boolean)
            val failure = report.getValue("failure")
            if (category == null) {
                assertEquals(JsonNull, failure)
            } else {
                assertEquals(category, failure.jsonObject.getValue("category").jsonPrimitive.content)
            }
            return report
        }

        fun assertCredentialsAbsent(vararg credentials: String) {
            for (credential in credentials) {
                assertFalse(credential in stdout)
                assertFalse(credential in stderr)
            }
        }
    }
}
