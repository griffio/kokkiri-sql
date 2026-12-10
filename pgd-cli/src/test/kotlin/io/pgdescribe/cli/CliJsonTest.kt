package io.pgdescribe.cli

import io.pgdescribe.core.EmbeddedPostgresServer
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import kotlin.io.path.createDirectory
import kotlin.io.path.exists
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
    fun `describe shows the generated contract and why join columns are nullable`() {
        val root = project()
        root.resolve("pgd.toml").writeText(
            "package = \"example.queries\"\noutput = \"generated\"\nnullability = \"conservative\"\n[types]\nint8 = \"text\"\n",
        )
        root.resolve("migrations/V001__users.sql").writeText(
            "CREATE TABLE users (id bigint NOT NULL, name text NOT NULL); CREATE TABLE teams (id int NOT NULL);",
        )
        val queryFile = root.resolve("queries/users.sql")
        val sql = """
            -- name: FindUsers :many
            -- params: max_id?, wanted_name
            -- notnull: id
            SELECT u.id, t.id AS team_id
            FROM users u LEFT JOIN teams t ON t.id = u.id
            WHERE u.name = ${'$'}2::text AND (${'$'}1::bigint IS NULL OR u.id <= ${'$'}1::bigint);
        """.trimIndent()
        queryFile.writeText("$sql\n\n-- name: Broken :many\nSELECT missing FROM users;\n")
        EmbeddedPostgresServer.start().use { server ->
            val flags = arrayOf("--dir", root.toString(), "--url", server.urlFor("postgres"))
            val json = run("describe", "FindUsers", *flags, "--format=json").report(0)
            assertEquals(1, json.getValue("queriesChecked").jsonPrimitive.int)
            assertEquals("conservative", json.string("nullability"))
            assertTrue(json.string("postgresVersion").first().isDigit())
            val query = json.getValue("description").jsonObject
            assertEquals(queryFile.toString(), query.string("file"))
            assertEquals(1, query.getValue("headerLine").jsonPrimitive.int)
            assertEquals(4, query.getValue("sqlStartLine").jsonPrimitive.int)
            assertEquals(":many", query.string("cardinality"))
            assertEquals("example.queries", query.string("kotlinPackage"))
            val params = query.getValue("parameters").jsonArray.map { it.jsonObject }
            assertEquals(listOf("maxId", "wantedName"), params.map { it.string("kotlinName") })
            assertEquals(listOf("int8", "text"), params.map { it.string("postgresType") })
            assertEquals(listOf("String?", "String"), params.map { it.string("kotlinType") })
            val columns = query.getValue("columns").jsonArray.map { it.jsonObject }
            assertEquals(listOf("id", "team_id"), columns.map { it.string("label") })
            assertEquals(listOf("int8", "int4"), columns.map { it.string("postgresType") })
            assertEquals(listOf("String", "Int?"), columns.map { it.string("kotlinType") })
            assertEquals(listOf(false, true), columns.map { it.getValue("nullable").jsonPrimitive.boolean })
            assertEquals(
                listOf("DIRECTIVE_OVERRIDE", "CONSERVATIVE_FALLBACK"),
                columns.map { it.getValue("evidence").jsonObject.string("source") },
            )

            val text = run("describe", *flags, "FindUsers", "--quiet")
            assertEquals(0, text.exitCode, text.stderr)
            assertTrue("users.sql:1 (SQL starts on line 4)" in text.stdout)
            assertTrue("LEFT JOIN" in text.stdout)
            assertTrue("-- notnull" in text.stdout)
            for (output in listOf("generated", "schema.md", "schema.json")) assertFalse(root.resolve(output).exists())

            val broken = run("describe", "Broken", *flags, "--format=json").report(1, "validation")
            val diagnostic = broken.getValue("diagnostics").jsonArray.single().jsonObject
            assertEquals("PGD1001", diagnostic.string("code"))
            assertEquals("42703", diagnostic.string("sqlState"))

            queryFile.writeText(sql)
            val generated = run("generate", *flags, "--no-schema", "--format=json").report(0)
            val path = generated.getValue("written").jsonArray.single().jsonPrimitive.content
            val kotlin = root.resolve("generated").resolve(path).readText()
            val signatures = query.getValue("kotlinSignatures").jsonArray.map { it.jsonPrimitive.content }
            assertEquals("fun Connection.findUsers(maxId: String?, wantedName: String): List<FindUsersRow>", signatures[0])
            assertEquals(2, signatures.size)
            for (signature in signatures) assertTrue(signature in kotlin, signature)
        }
    }

    @Test
    fun `describe diagnoses missing names ambiguous names and malformed selected headers`() {
        val root = project()
        root.resolve("queries/other.sql").writeText(
            "-- name: FindUsers :many\nSELECT id FROM users;\n-- name: BadHeader :invalid\nSELECT 1;\n",
        )
        for ((name, code) in listOf("NoSuchQuery" to "PGD2006", "FindUsers" to "PGD2001", "BadHeader" to "PGD2003")) {
            // Name resolution happens before trying to connect to PostgreSQL.
            val report = run("describe", name, "--dir", root.toString(), "--url", "invalid", "--format=json")
                .report(1, "validation")
            val diagnostic = report.getValue("diagnostics").jsonArray.single().jsonObject
            assertEquals(code, diagnostic.string("code"))
            assertEquals(name, diagnostic.string("query"))
        }
    }

    @Test
    fun `compat reports SQL rejected only by candidate migrations`() {
        val deployed = project()
        val candidate = project()
        candidate.resolve("migrations/V002__drop_id.sql").writeText("ALTER TABLE users DROP COLUMN id;")
        val report = run(*compatArgs(deployed, candidate)).report(1, "validation")
        val diagnostic = report.getValue("diagnostics").jsonArray.single().jsonObject
        assertEquals("PGD1001", diagnostic.string("code"))
        assertEquals("42703", diagnostic.string("sqlState"))
        assertEquals("FindUsers", diagnostic.string("query"))
        assertEquals(deployed.resolve("queries/users.sql").toString(), diagnostic.string("file"))
        assertEquals(2, diagnostic.getValue("line").jsonPrimitive.int)
        assertTrue("candidate migrations" in diagnostic.string("detail"))
    }

    @Test
    fun `compat reports ordered signature changes that still describe`() {
        val deployed = project()
        val candidate = project()
        val schema = "CREATE TABLE users (id bigint NOT NULL, name text NOT NULL, active boolean);"
        for (root in listOf(deployed, candidate)) root.resolve("migrations/V001__users.sql").writeText(schema)
        candidate.resolve("migrations/V002__change_users.sql").writeText(
            """
            ALTER TABLE users ALTER COLUMN id TYPE integer, ALTER COLUMN name DROP NOT NULL;
            ALTER TABLE users RENAME COLUMN active TO enabled;
            ALTER TABLE users ADD COLUMN created_at timestamptz;
            """.trimIndent(),
        )
        val queries = deployed.resolve("queries/users.sql")
        queries.writeText(
            """
            -- name: LookupUser :one
            SELECT id, name FROM users WHERE id = ${'$'}1;

            -- name: ListUsers :many
            SELECT u.* FROM users u;

            -- name: CountUsers :exactlyone
            SELECT count(*) FROM users;
            """.trimIndent(),
        )
        EmbeddedPostgresServer.start().use { server ->
            val url = server.urlFor("postgres")
            run("check", "--dir", candidate.toString(), "--queries", queries.parent.toString(), "--url", url,
                "--format", "json").report(0)
            val invocation = run(*compatArgs(deployed, candidate), "--url", url)
            val report = invocation.report(1, "validation")
            assertEquals(1, report.getValue("deployedMigrationsApplied").jsonPrimitive.int)
            assertEquals(2, report.getValue("migrationsApplied").jsonPrimitive.int)
            assertEquals(3, report.getValue("queriesChecked").jsonPrimitive.int)
            val diagnostics = report.getValue("diagnostics").jsonArray.map { it.jsonObject }

            fun assertChange(query: String, code: String, old: String, new: String, position: Int?, line: Int) {
                val diagnostic = diagnostics.single { it.string("query") == query && it.string("code") == code }
                assertEquals(queries.toString(), diagnostic.string("file"))
                assertEquals(line, diagnostic.getValue("line").jsonPrimitive.int)
                val change = diagnostic.getValue("change").jsonObject
                assertEquals(old, change.string("before"))
                assertEquals(new, change.string("after"))
                assertEquals(position, change.getValue("position").takeUnless { it == JsonNull }?.jsonPrimitive?.int)
            }

            assertChange("LookupUser", "PGD6001", "pg_catalog.int8", "pg_catalog.int4", 1, 1)
            assertChange("LookupUser", "PGD6004", "pg_catalog.int8", "pg_catalog.int4", 1, 1)
            assertChange("LookupUser", "PGD6005", "non-null", "nullable", 2, 1)
            assertChange("ListUsers", "PGD6002", "3", "4", null, 4)
            assertChange("ListUsers", "PGD6003", "active", "enabled", 3, 4)
            val warning = diagnostics.single { it.string("severity") == "WARNING" }
            assertEquals("PGD6006", warning.string("code"))
            assertEquals("ListUsers", warning.string("query"))
            assertEquals(5, warning.getValue("line").jsonPrimitive.int)
            assertEquals(10, warning.getValue("column").jsonPrimitive.int)
            assertTrue(diagnostics.none { it.string("query") == "CountUsers" })

            val text = run(*compatArgs(deployed, candidate), "--format", "text", "--quiet", "--url", url)
            assertEquals(1, text.exitCode)
            assertTrue("Changed from 'pg_catalog.int8' to 'pg_catalog.int4'." in text.stdout)
        }
    }

    @Test
    fun `compat compares qualified type names across independently migrated databases`() {
        val deployed = project()
        val candidate = project()
        val schema = """
            CREATE SCHEMA a;
            CREATE SCHEMA b;
            CREATE TYPE a.status AS ENUM ('ready');
            CREATE TYPE b.status AS ENUM ('ready');
            CREATE TABLE jobs (id bigserial PRIMARY KEY, states a.status[] NOT NULL);
        """.trimIndent()
        deployed.resolve("migrations/V001__users.sql").writeText(schema)
        candidate.resolve("migrations/V001__users.sql").writeText(schema)
        deployed.resolve("queries/users.sql").writeText(
            "-- name: ListJobs :many\nSELECT * FROM jobs WHERE states = ${'$'}1;\n",
        )
        // The candidate's own queries are irrelevant, even if they would fail.
        candidate.resolve("queries/users.sql").writeText("-- name: Unused :one\nSELECT missing FROM jobs;")
        candidate.resolve("migrations/V002__unrelated.sql").writeText("CREATE TABLE unrelated (id integer);")
        EmbeddedPostgresServer.start().use { server ->
            val args = compatArgs(deployed, candidate) + arrayOf("--url", server.urlFor("postgres") + "&currentSchema=public,a,b")
            val compatible = run(*args).report(0)
            assertEquals("PGD6006", compatible.getValue("diagnostics").jsonArray.single().jsonObject.string("code"))

            candidate.resolve("migrations/V003__move_status.sql").writeText(
                "ALTER TABLE jobs ALTER COLUMN states TYPE b.status[] USING states::text::b.status[];",
            )
            val incompatible = run(*args).report(1, "validation")
            val diagnostics = incompatible.getValue("diagnostics").jsonArray.map { it.jsonObject }
            for (code in listOf("PGD6001", "PGD6004")) {
                val change = diagnostics.single { it.string("code") == code }.getValue("change").jsonObject
                assertEquals("a.status[]", change.string("before"))
                assertEquals("b.status[]", change.string("after"))
            }
        }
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
            arrayOf("compat", "--format", "json"),
            arrayOf("describe", "--format", "json"),
            arrayOf("describe", "FindUsers", "Extra", "--format", "json"),
            arrayOf("check", "--deployed-dir", ".", "--format", "json"),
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

    private fun compatArgs(deployed: Path, candidate: Path): Array<String> =
        arrayOf("compat", "--deployed-dir", deployed.toString(), "--dir", candidate.toString(), "--format", "json")

    private fun JsonObject.string(key: String): String = getValue(key).jsonPrimitive.content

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
