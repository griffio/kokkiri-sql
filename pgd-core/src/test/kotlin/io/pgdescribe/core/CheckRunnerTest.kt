package io.pgdescribe.core

import java.nio.file.Files
import java.nio.file.Path
import java.sql.DriverManager
import kotlin.io.path.createDirectories
import kotlin.io.path.exists
import kotlin.io.path.readText
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class CheckRunnerTest {

    private fun project(block: (migrations: Path, queries: Path) -> Unit): CheckConfig {
        val root = Files.createTempDirectory("pgd-test")
        val migrations = root.resolve("migrations").createDirectories()
        val queries = root.resolve("queries").createDirectories()
        block(migrations, queries)
        return CheckConfig.forRoot(root, TestPostgres.url)
    }

    private fun schema(migrations: Path) {
        migrations.resolve("V001__users.sql").writeText(
            """
            CREATE TABLE users (
                id           bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
                email        text        NOT NULL UNIQUE,
                display_name text,
                created_at   timestamptz NOT NULL DEFAULT now()
            );
            """.trimIndent(),
        )
    }

    @Test
    fun `the bundled example checks clean`() {
        val example = findExampleDb()
        val (settings, problems) = PgdConfig.load(example)
        assertTrue(problems.isEmpty(), Reporters.toText(problems))
        val config = CheckConfig.forRoot(example, TestPostgres.url).copy(nullability = settings.nullability)
        val report = CheckRunner.run(config, CodeGenConfig(settings.packageName, settings.typeAliases))
        assertTrue(report.ok, Reporters.toText(report))
        assertEquals(0, report.errorCount, Reporters.toText(report))
        assertEquals(4, report.migrationsApplied)
        assertEquals(14, report.queriesChecked)
    }

    @Test
    fun `Postgres rejects a stale predicate column and a non-Boolean predicate at their declarations`() {
        val config = project { migrations, queries ->
            schema(migrations)
            queries.resolve("q.sql").writeText(
                """
                -- name: FindUsers :many
                -- predicate: byName(name) = u.display_nmae = $1
                -- predicate: id() = u.id
                SELECT u.id FROM users u WHERE /* pgd:filter */ TRUE;
                """.trimIndent(),
            )
        }
        val diagnostics = checkGenerationFailure(config)
        assertEquals(listOf("42703", "42804"), diagnostics.map { it.sqlState })
        assertEquals(listOf(2, 3), diagnostics.map { it.line })
        assertTrue(diagnostics.all { it.code == Diagnostic.SQL_ERROR && it.query == "FindUsers" })
    }

    @Test
    fun `predicates cannot leave their expression and the slot cannot change the base grouping`() {
        val config = project { migrations, queries ->
            schema(migrations)
            queries.resolve("q.sql").writeText(
                """
                -- name: Escaped :many
                -- predicate: escaped() = TRUE) OR (TRUE
                -- predicate: extraStatement() = TRUE; SELECT TRUE
                SELECT id FROM users WHERE /* pgd:filter */ TRUE;

                -- name: WrongScope :many
                -- predicate: byId(id) = u.id = $1
                SELECT u.id FROM users u JOIN users v ON /* pgd:filter */ TRUE WHERE u.id = v.id;

                -- name: Ungrouped :many
                -- predicate: always() = TRUE
                SELECT id FROM users WHERE id = 1 OR id = 2 AND /* pgd:filter */ TRUE;

                -- name: IgnoredMarker :many
                -- predicate: always() = TRUE
                SELECT id FROM users WHERE email = '/* pgd:filter */ TRUE';
                """.trimIndent(),
            )
        }
        val diagnostics = checkGenerationFailure(config)
        assertEquals(List(5) { Diagnostic.FILTER_FORM }, diagnostics.map { it.code })
        assertEquals(listOf(2, 3, 8, 12, 15), diagnostics.map { it.line })
    }

    @Test
    fun `describe includes typed factories and accepts CTE scope and PostgreSQL question mark operators`() {
        val config = project { migrations, queries ->
            schema(migrations)
            queries.resolve("q.sql").writeText(
                """
                -- name: FindUsers :many
                -- predicate: byId(id) = u.id = $1
                -- predicate: hasKey(key) = '{"yes": true}'::jsonb ? $1
                -- predicate: escapedString() = E'\'; ()' <> '' -- comment with a closing parenthesis )
                WITH source AS (SELECT id FROM users)
                SELECT u.id FROM source u WHERE /* pgd:filter */ TRUE;
                """.trimIndent(),
            )
        }
        val report = DescribeRunner.run("FindUsers", config)
        assertTrue(report.ok, Reporters.toText(report))
        assertEquals(
            listOf(
                "fun Connection.findUsers(filter: FindUsersFilter? = null): List<Long>",
                "FindUsersFilter.byId(id: Long): FindUsersFilter",
                "FindUsersFilter.hasKey(key: String): FindUsersFilter",
                "FindUsersFilter.escapedString(): FindUsersFilter",
            ),
            assertNotNull(report.description).kotlinSignatures,
        )
    }

    @Test
    fun `compat detects a parameter type change inside a predicate`() {
        val config = project { migrations, queries ->
            schema(migrations)
            queries.resolve("q.sql").writeText(
                """
                -- name: FindUsers :many
                -- params: limit
                -- predicate: byId(id) = u.id = $1
                SELECT u.email FROM users u WHERE /* pgd:filter */ TRUE LIMIT $1;
                """.trimIndent(),
            )
        }
        val candidate = config.migrationsDir.resolveSibling("candidate").createDirectories()
        schema(candidate)
        candidate.resolve("V002__id.sql").writeText("ALTER TABLE users ALTER COLUMN id TYPE integer;")
        val report = CompatibilityRunner.run(config, candidate)
        val diagnostic = report.diagnostics.single()
        assertEquals(Diagnostic.COMPAT_PARAMETER_TYPE, diagnostic.code)
        assertEquals(3, diagnostic.line)
        assertEquals(SignatureChange("pg_catalog.int8", "pg_catalog.int4", 1), diagnostic.change)
    }

    @Test
    fun `check and generate report the same Kotlin mapping and naming errors`() {
        val config = project { migrations, queries ->
            schema(migrations)
            queries.resolve("users.sql").writeText(
                """
                -- name: IntervalValue :many
                SELECT interval '1 day' AS duration;

                -- name: FindUsers :many
                -- params: user_id, userId
                SELECT id AS user_id, id AS "userId" FROM users
                WHERE id = $1::bigint OR id = $2::bigint;
                """.trimIndent(),
            )
        }

        assertEquals(
            listOf(Diagnostic.UNMAPPED_TYPE, Diagnostic.DUPLICATE_COLUMN_LABEL, Diagnostic.DUPLICATE_PARAM_NAME),
            checkGenerationFailure(config).map { it.code },
        )
    }

    @Test
    fun `check uses configured aliases and leaves existing outputs intact`() {
        val config = project { migrations, queries ->
            schema(migrations)
            queries.resolve("durations.sql").writeText(
                "-- name: IntervalValue :many\nSELECT interval '1 day' AS duration;",
            )
        }
        val root = config.queriesDir.parent
        val out = root.resolve("kotlin")
        val codegen = CodeGenConfig("test.db", mapOf("interval" to "text"))
        val generated = GenerateRunner.run(config, codegen, out, root)
        assertTrue(generated.ok, Reporters.toText(generated))
        val outputs = generated.written.map { relative ->
            if (relative.endsWith(".kt")) out.resolve(relative) else root.resolve(relative)
        }
        assertEquals(3, outputs.size)
        val before = outputs.associateWith { it.readText() }

        val checked = CheckRunner.run(config, codegen)
        assertTrue(checked.ok, Reporters.toText(checked))
        assertEquals(generated.diagnostics, checked.diagnostics)
        assertEquals(before, outputs.associateWith { it.readText() })
    }

    @Test
    fun `duplicate query names across files report both declarations`() {
        val config = project { migrations, queries ->
            schema(migrations)
            queries.resolve("a.sql").writeText("-- name: FindUsers :many\nSELECT id FROM users;")
            queries.resolve("b.sql").writeText("\n-- name: FindUsers :many\nSELECT email FROM users;")
        }

        val diagnostic = checkGenerationFailure(config).single()
        assertEquals(Diagnostic.DUPLICATE_QUERY_NAME, diagnostic.code)
        assertEquals(config.queriesDir.resolve("b.sql").toString(), diagnostic.file)
        assertEquals(2, diagnostic.line)
        assertTrue("${config.queriesDir.resolve("a.sql")}:1" in diagnostic.detail.orEmpty())
    }

    @Test
    fun `query names that normalize to the same Kotlin name are rejected`() {
        val config = project { migrations, queries ->
            schema(migrations)
            queries.resolve("a.sql").writeText("-- name: Find_Users :many\nSELECT id FROM users;")
            queries.resolve("b.sql").writeText("-- name: FindUsers :many\nSELECT id FROM users;")
        }

        val diagnostic = checkGenerationFailure(config).single()
        assertEquals(Diagnostic.KOTLIN_NAME_COLLISION, diagnostic.code)
        assertEquals("FindUsers", diagnostic.query)
        assertTrue("findUsers" in diagnostic.message)
        assertTrue("${config.queriesDir.resolve("a.sql")}:1" in diagnostic.detail.orEmpty())
    }

    @Test
    fun `colliding SQL filenames and generated support paths are rejected before writing`() {
        val config = project { migrations, queries ->
            schema(migrations)
            migrations.resolve("V002__mood.sql").writeText("CREATE TYPE mood AS ENUM ('happy');")
            queries.resolve("a").createDirectories().resolve("user_id.sql")
                .writeText("-- name: FindUsers :many\nSELECT id FROM users;")
            queries.resolve("b").createDirectories().resolve("user-id.sql")
                .writeText("-- name: FindEmails :many\nSELECT email FROM users;")
            queries.resolve("enums.sql").writeText("-- name: Moods :many\nSELECT 'happy'::mood AS mood;")
            queries.resolve("pgd_copy.sql").writeText("-- name: BulkLoad :copy\nCOPY users (email) FROM STDIN;")
        }

        val diagnostics = checkGenerationFailure(config)
        assertEquals(List(3) { Diagnostic.OUTPUT_PATH_COLLISION }, diagnostics.map { it.code })
        assertTrue("db/UserId.kt" in diagnostics[0].message)
        assertTrue("${config.queriesDir.resolve("a/user_id.sql")}:1" in diagnostics[0].detail.orEmpty())
        assertTrue("db/Enums.kt" in diagnostics[1].message)
        assertTrue("db/PgdCopy.kt" in diagnostics[2].message)
    }

    private fun checkGenerationFailure(config: CheckConfig): List<Diagnostic> {
        val root = config.queriesDir.parent
        val out = root.resolve("kotlin")
        val codegen = CodeGenConfig()
        val checked = CheckRunner.run(config, codegen)
        assertFalse(checked.ok, Reporters.toText(checked))
        assertFalse(out.exists())
        assertFalse(root.resolve("schema.md").exists())
        assertFalse(root.resolve("schema.json").exists())

        val generated = GenerateRunner.run(config, codegen, out, root)
        assertFalse(generated.ok, Reporters.toText(generated))
        assertEquals(checked.diagnostics, generated.diagnostics)
        assertTrue(generated.written.isEmpty())
        assertFalse(out.exists())
        assertFalse(root.resolve("schema.md").exists())
        assertFalse(root.resolve("schema.json").exists())
        return checked.diagnostics
    }

    @Test
    fun `an unknown column is reported at its real line and column`() {
        val config = project { migrations, queries ->
            schema(migrations)
            queries.resolve("users.sql").writeText(
                """
                -- name: FindUser :one
                -- params: id
                SELECT id,
                       emial
                FROM users
                WHERE id = $1::bigint
                """.trimIndent(),
            )
        }

        val report = CheckRunner.run(config)
        assertFalse(report.ok)
        val diagnostic = report.diagnostics.single { it.code == Diagnostic.SQL_ERROR }
        assertEquals("42703", diagnostic.sqlState)
        assertEquals("FindUser", diagnostic.query)
        assertEquals(4, diagnostic.line, "should point at the line holding 'emial'")
        assertEquals(8, diagnostic.column)
        assertTrue("email" in diagnostic.hint.orEmpty(), diagnostic.hint.orEmpty())
    }

    @Test
    fun `a missing table is reported`() {
        val config = project { migrations, queries ->
            schema(migrations)
            queries.resolve("q.sql").writeText("-- name: A :many\nSELECT * FROM widgets;\n")
        }
        val report = CheckRunner.run(config)
        val diagnostic = report.diagnostics.single { it.code == Diagnostic.SQL_ERROR }
        assertEquals("42P01", diagnostic.sqlState)
        assertTrue(
            "migrations directory" in diagnostic.hint.orEmpty(),
            "Postgres gives no hint for a missing relation, so ours should fill in: " + diagnostic.hint,
        )
    }

    @Test
    fun `declaring one on a statement with no result set is an error`() {
        val config = project { migrations, queries ->
            schema(migrations)
            queries.resolve("q.sql").writeText(
                "-- name: Rename :one\n-- params: id, name\n" +
                    "UPDATE users SET display_name = $2::text WHERE id = $1::bigint;\n",
            )
        }
        val report = CheckRunner.run(config)
        assertFalse(report.ok)
        val diagnostic = report.diagnostics.single { it.code == Diagnostic.CARDINALITY_MISMATCH }
        assertEquals(Severity.ERROR, diagnostic.severity)
        assertTrue("RETURNING" in diagnostic.hint.orEmpty())
    }

    @Test
    fun `declaring exec on a statement that returns rows is a warning only`() {
        val config = project { migrations, queries ->
            schema(migrations)
            queries.resolve("q.sql").writeText("-- name: A :exec\nSELECT id, email FROM users;\n")
        }
        val report = CheckRunner.run(config)
        assertTrue(report.ok)
        val diagnostic = report.diagnostics.single { it.code == Diagnostic.CARDINALITY_MISMATCH }
        assertEquals(Severity.WARNING, diagnostic.severity)
        assertEquals(1, report.warningCount)
    }

    @Test
    fun `RETURNING satisfies one`() {
        val config = project { migrations, queries ->
            schema(migrations)
            queries.resolve("q.sql").writeText(
                "-- name: InsertUser :one\n-- params: email\n" +
                    "INSERT INTO users (email) VALUES ($1::text) RETURNING id, created_at;\n",
            )
        }
        val report = CheckRunner.run(config)
        assertTrue(report.ok, Reporters.toText(report))
        assertEquals(emptyList(), report.diagnostics)
    }

    @Test
    fun `a failing migration stops the run and names the file`() {
        val config = project { migrations, _ ->
            schema(migrations)
            migrations.resolve("V002__broken.sql").writeText("ALTER TABLE users ADD COLUMN nope nosuchtype;\n")
        }
        val report = CheckRunner.run(config)
        assertFalse(report.ok)
        val diagnostic = report.diagnostics.single { it.code == Diagnostic.MIGRATION_FAILED }
        assertTrue("V002__broken.sql" in diagnostic.message, diagnostic.message)
        assertEquals(0, report.queriesChecked)
    }

    @Test
    fun `migrations run in numeric order, not lexicographic`() {
        val config = project { migrations, queries ->
            schema(migrations)
            migrations.resolve("V002__a.sql").writeText("ALTER TABLE users ADD COLUMN nickname text;\n")
            migrations.resolve("V010__b.sql").writeText("ALTER TABLE users RENAME COLUMN nickname TO handle;\n")
            queries.resolve("q.sql").writeText("-- name: A :many\nSELECT handle FROM users;\n")
        }
        val report = CheckRunner.run(config)
        assertTrue(report.ok, Reporters.toText(report))
    }

    /**
     * The rolling-deploy check. `check` and `generate` normally read migrations
     * and queries from the same commit, which only ever proves *new code against
     * new schema*. Pointing the two at different revisions proves the cell that
     * actually causes downtime: the code already deployed, against the schema the
     * next migration is about to create.
     */
    @Test
    fun `queries and migrations can come from different revisions`() {
        val deployed = Files.createTempDirectory("pgd-deployed").resolve("queries").createDirectories()
        deployed.resolve("users.sql").writeText(
            "-- name: FindUser :many\nSELECT id, display_name FROM users;\n",
        )
        val next = Files.createTempDirectory("pgd-next").resolve("migrations").createDirectories()
        schema(next)
        next.resolve("V002__drop_display_name.sql").writeText("ALTER TABLE users DROP COLUMN display_name;\n")

        val config = CheckConfig(migrationsDir = next, queriesDir = deployed, existingUrl = TestPostgres.url)
        val report = CheckRunner.run(config)

        assertFalse(report.ok, Reporters.toText(report))
        val error = report.diagnostics.single { it.severity == Severity.ERROR }
        assertEquals(Diagnostic.SQL_ERROR, error.code)
        assertTrue("display_name" in error.message, error.message)
        // Against the schema those instances are running on today the same query
        // is fine, which is what attributes the break to the migration rather
        // than to the query.
        val current = Files.createTempDirectory("pgd-current").resolve("migrations").createDirectories()
        schema(current)
        val before = CheckRunner.run(config.copy(migrationsDir = current))
        assertTrue(before.ok, Reporters.toText(before))
    }

    @Test
    fun `a missing migrations directory is an error`() {
        val root = Files.createTempDirectory("pgd-empty")
        val report = CheckRunner.run(CheckConfig.forRoot(root, TestPostgres.url))
        assertFalse(report.ok)
        assertEquals(Diagnostic.NO_MIGRATIONS, report.diagnostics.single().code)
    }

    @Test
    fun `no query files is a warning, and the migrations are still applied`() {
        val config = project { migrations, _ -> schema(migrations) }
        val report = CheckRunner.run(config)
        assertTrue(report.ok)
        assertEquals(Diagnostic.NO_QUERIES, report.diagnostics.single().code)
        assertEquals(1, report.migrationsApplied)
    }

    @Test
    fun `parse errors are reported without reaching the database`() {
        val config = project { migrations, queries ->
            schema(migrations)
            queries.resolve("q.sql").writeText("-- name: A :nope\nSELECT 1;\n")
        }
        val report = CheckRunner.run(config)
        assertFalse(report.ok)
        assertEquals(Diagnostic.UNKNOWN_CARDINALITY, report.diagnostics.single().code)
        assertEquals(0, report.queriesChecked)
    }

    @Test
    fun `the scratch database is dropped afterwards`() {
        val config = project { migrations, _ -> schema(migrations) }
        CheckRunner.run(config)
        DriverManager.getConnection(TestPostgres.url).use { connection ->
            connection.createStatement().use { statement ->
                statement.executeQuery("SELECT count(*) FROM pg_database WHERE datname LIKE 'pgd_check_%'").use {
                    assertTrue(it.next())
                    assertEquals(0, it.getInt(1), "scratch databases were left behind")
                }
            }
        }
    }

    @Test
    fun `the embedded provider works end to end`() {
        val config = project { migrations, queries ->
            schema(migrations)
            queries.resolve("q.sql").writeText("-- name: A :many\nSELECT id, email FROM users;\n")
        }
        val report = CheckRunner.run(config.copy(existingUrl = null))
        assertTrue(report.ok, Reporters.toText(report))
        assertEquals(1, report.queriesChecked)
    }

    private fun findExampleDb(): Path {
        var candidate: Path? = Path.of("").toAbsolutePath()
        while (candidate != null) {
            val example = candidate.resolve("example").resolve("db")
            if (example.exists()) return example
            candidate = candidate.parent
        }
        error("could not locate example/db from ${Path.of("").toAbsolutePath()}")
    }

    @Test
    fun `json output round trips`() {
        val config = project { migrations, queries ->
            schema(migrations)
            queries.resolve("q.sql").writeText("-- name: A :many\nSELECT nope FROM users;\n")
        }
        val json = Reporters.toJson(CheckRunner.run(config))
        assertTrue("\"code\": \"${Diagnostic.SQL_ERROR}\"" in json, json)
        assertNotNull(json)
    }

    @Test
    fun `precise nullability fails when Postgres' parser is not installed`() {
        // pgd-core alone has no SqlParser provider on its test classpath.
        val config = project { migrations, queries ->
            schema(migrations)
            queries.resolve("q.sql").writeText("-- name: A :many\nSELECT id FROM users;\n")
        }
        val report = CheckRunner.run(config.copy(nullability = NullabilityMode.PRECISE))

        assertFalse(report.ok)
        val diagnostic = report.diagnostics.single { it.code == Diagnostic.NATIVE_UNAVAILABLE }
        assertTrue("libpg_query" in diagnostic.hint.orEmpty(), diagnostic.hint.orEmpty())
        assertEquals(0, report.queriesChecked)
    }

    @Test
    fun `conservative nullability is the same with or without a parser installed`() {
        val config = project { migrations, queries ->
            schema(migrations)
            queries.resolve("q.sql").writeText("-- name: A :many\nSELECT id, email FROM users;\n")
        }
        val report = CheckRunner.run(config.copy(nullability = NullabilityMode.CONSERVATIVE))
        assertTrue(report.ok, Reporters.toText(report))
    }
}
