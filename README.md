#  Kokkiri SQL - pgdescribe

```
    .-"-.             .-"-.
   /     \___________/     \
  |        o       o        |      _ __   __ _  __| | ___  ___  ___ _ __(_) |__   ___
   \         _____         /      | '_ \ / _` |/ _` |/ _ \/ __|/ __| '__| | '_ \ / _ \
    '-.____ (     ) ____.-'       | |_) | (_| | (_| |  __/\__ \ (__| |  | | |_) |  __/
          /  \   /  \             | .__/ \__, |\__,_|\___||___/\___|_|  |_|_.__/ \___|
         '    | |    '            |_|    |___/
              | | 
              \ \/|
               \ \/
                 
```

Informally, **Kokkiri SQL** — 코끼리, Korean for elephant. `pgdescribe` and `pgd`
are what the build, the config file and the error codes answer to.

The command is `pgd` — **p**ost**g**res **d**escribe — which is the whole
mechanism in three letters. A Postgres-only, AI-first alternative to SqlDelight.
There is no SQL grammar:
your migrations are applied to a real Postgres, and every query is described by
the server itself. Whatever Postgres accepts is what the tool accepts.

**Status: M7, partly.** CLI and Gradle plugin, enums, domains, arrays and
jsonb, per-column nullability proved with Postgres' own parser, plus `COPY`
bulk loading, JDBC batching and exact-cardinality queries. The R2DBC target is
still an open decision — see [docs/PLAN.md](docs/PLAN.md) §17.

## What works well for LLMs

- **A small amount of context is enough to start.** `schema.md` gives an agent
  the current tables, columns, and keys in one file. Named queries use native
  PostgreSQL syntax, and the generated Kotlin puts their SQL and comments next
  to the typed function signatures. The agent can see what a query does and
  how to call it without reconstructing the migration history.
- **The CLI gives agents and CI the same feedback.** `pgd check` asks real
  PostgreSQL to describe the queries against the migrations, then validates
  Kotlin generation without writing project files. Diagnostics point to the
  SQL source, carry stable codes, and include hints when available.
  `pgd generate` turns the checked queries into
  Kotlin signatures and handles the JDBC bindings and row mapping. Gradle
  brings the same analysis into the build, where the Kotlin compiler checks
  the call sites against the generated signatures.
- **The same CLI can check a rolling deploy.** `pgd compat` compares the
  deployed release's query signatures before and after proposed migrations.
  `pgd check --queries` can check those queries against the candidate schema.
  [See the rolling-deploy example](#checking-a-migration-against-code-that-is-already-deployed).

The [SQL repair benchmark](benchmark/README.md) compares agent repairs with and
without `pgd` feedback using PostgreSQL fixtures and behavioral tests.

## Quick start

### Install from GitHub Releases

The `pgd` CLI runs on Java 17 or newer. Use Java 22 or newer to enable precise
nullability analysis with the bundled parser.

Download the [latest release](https://github.com/griffio/kokkiri-sql/releases/latest).

```bash
curl -fL -o pgd.zip \
  https://github.com/griffio/kokkiri-sql/releases/latest/download/pgd.zip
```

To pin a specific version, use its release tag, for example `v0.1.0`.

```bash
curl -fL -o pgd.zip \
  https://github.com/griffio/kokkiri-sql/releases/download/v0.1.0/pgd.zip
```

Extract the archive to your preferred directory and check that the CLI runs.

```bash
mkdir -p ~/tools && unzip -q pgd.zip -d ~/tools
~/tools/pgd/bin/pgd --help
```

### Try the example from a source checkout

```bash
./gradlew :pgd-cli:installDist
pgd-cli/build/install/pgd/bin/pgd check --dir example/db
pgd-cli/build/install/pgd/bin/pgd generate --dir example/db
```

A project looks like this:

```
db/
  migrations/V001__users.sql     plain SQL, Flyway naming, the only schema truth
  queries/users.sql              one or more named statements
  pgd.toml                       optional settings
  schema.md                      generated summary of the current schema
  schema.json                    the same, machine-readable
```

```sql
-- name: FindActiveUsers :many
-- params: since
SELECT u.id, u.email, o.total_cents
FROM users u
LEFT JOIN orders o ON o.user_id = u.id
WHERE u.active AND u.created_at > $1::timestamptz;
```

Queries keep native `$1` placeholders, so any file here can be pasted straight
into `psql`.

Parameters are non-null unless the name says otherwise. `since?` accepts NULL,
which is the honest form of an optional filter — no sentinel value:

```sql
-- name: FindUsers :many
-- Every active user, or only those created after `since` when it is given.
-- params: since?
SELECT id, email FROM users
WHERE active AND ($1::timestamptz IS NULL OR created_at > $1::timestamptz);
```

```kotlin
fun Connection.findUsers(since: OffsetDateTime?): List<FindUsersRow>
```

Each supported single-column primary key gets a distinct inline value class,
named from its schema, table and key column. Direct key columns in results use
that wrapper, and a single-column foreign key uses the wrapper of the primary
key it references. Expressions keep their described PostgreSQL scalar type.

Parameter identity must be stated because PostgreSQL describes parameter types,
but does not say which key column a parameter represents. Use `-- key-param:`
for a named query parameter, or qualify a predicate parameter with its
predicate name:

```sql
-- name: FindUserById :one
-- params: userId
-- key-param: userId = users.id
SELECT id, email FROM users WHERE id = $1::bigint;

-- name: ListUsers :many
-- predicate: byId(id) = u.id = $1
-- key-param: byId.id = users.id
SELECT u.id, u.email FROM users u WHERE /* pgd:filter */ TRUE;
```

The generated parameter and result types are `UsersId`; nullable key
parameters become `UsersId?`. Composite keys are not wrapped. An annotation is
checked against the named key column and the parameter's PostgreSQL type.
Generated wrappers use the underlying scalar for JDBC reads and writes, so no
runtime library is added.

Prose in the comment block after the header, or in a comment block directly
above it, becomes the generated function's KDoc. It is not part of the
statement, so it is never sent to Postgres, and a directive written after it is
still read.

## Inspecting a named query

```bash
pgd describe FindActiveUsers --dir db
pgd describe FindActiveUsers --dir db --format json
```

Use the name from the `-- name:` header. `describe` uses the project's
`pgd.toml` and migrations to show the query's source location, cardinality,
ordered parameters and columns, and generated Kotlin signatures. The report
includes the PostgreSQL version, effective nullability mode, and the evidence
for each column's nullability. COPY queries list the fields supplied by each
input row. The command writes no project files.

An unknown name reports `PGD2006`, duplicate declarations report `PGD2001`,
and errors in the selected query use the same diagnostics as `check`.

## What check reports

`check` and `generate` report the same SQL and Kotlin generation errors for
the same configuration, including `[types]` aliases in `pgd.toml`. Query names
and their generated Kotlin function names must be unique across the project.
SQL filenames must also produce distinct Kotlin paths, including when the
project generates `Enums.kt` or `PgdCopy.kt`.

```
db/queries/users.sql:4:8: error [PGD1001] FindActiveUsers: column u.emial does not exist
  hint:   Perhaps you meant to reference the column "u.email".
db/queries/users.sql:10: error [PGD1002] RenameUser: Query 'RenameUser' is declared :one but returns no columns.
  hint:   Add a RETURNING clause, or change the tag to :exec or :execrows.
```

### JSON report contract

`--format json` (also `--format=json`) writes one UTF-8 JSON object to stdout,
followed by a newline. This applies to successful commands, failed commands,
and help. The CLI keeps progress and incidental logs on stderr.

| Field | Value |
| --- | --- |
| `reportVersion` | `1`. New fields may be added within this version. |
| `ok` | `true` if the invocation succeeded. |
| `migrationsApplied`, `queriesChecked` | The counts from analysis, or `0` when no analysis report was available. |
| `diagnostics` | An array of project diagnostics, or `[]` if none were reported. Each diagnostic has `severity`, `code`, `file`, `line`, and `message`, with nullable `column`, `query`, `sqlState`, `detail`, and `hint`. Lines and columns are 1-based. |
| `deployedMigrationsApplied` | The number of deployed migrations applied by `compat`. For that command `migrationsApplied` counts the candidate migrations. |
| `nullability` | The effective analysis mode, or `null` when unavailable. |
| `postgresVersion`, `description` | For `describe`, the server version when available and the selected query's contract when analysis succeeds. The `parameters` and `columns` arrays are in SQL order and `columns[].evidence` gives a source and explanation. |
| `written` | Paths reported by `generate`, or `null` when unavailable or inapplicable. |
| `databasesDropped` | The number of databases dropped by a successful `clean`, or `null`. |
| `help` | The usage text when help is requested, or `null`. |
| `failure` | `null` on success. On failure, an object with a `category` and nullable `message` and `sqlState` fields. |

| `failure.category` | Meaning | Exit code |
| --- | --- | --- |
| `validation` | Fix project inputs using `diagnostics`, including malformed `pgd.toml`, rejected SQL, and Kotlin generation errors. | `1` |
| `usage` | Fix the command or flags using `failure.message`. | `2` |
| `environment` | Check server availability, connection settings, or other runtime dependencies. Unexpected internal failures also use this category. PostgreSQL connection failures include SQLSTATE when available and omit credentials. | `2`, or `1` when reported as a project diagnostic (`PGD5002` for an unavailable parser) |

Successful invocations exit `0`.

### Checking a migration against code that is already deployed

`check` normally reads migrations and queries from the same commit, so a green
run proves *new code against new schema* — and says nothing about the instances
still running the previous release. During a rolling deploy those instances are
old code against new schema, and a dropped column takes them down.

`--queries` points the two halves at different revisions:

```bash
git worktree add ../deployed "$DEPLOYED_TAG"
pgd check --dir db --queries ../deployed/db/queries
```

That applies the *new* migrations and describes the *deployed* queries against
them, so a migration that would break running code fails the build:

```
../deployed/db/queries/users.sql:3:23: error [PGD1001] FindActiveUsers: column u.display_name does not exist
```

Use `compat` to also catch changes that PostgreSQL still accepts, such as a
changed column type or an expanded `SELECT *`.

```bash
pgd compat --dir db --deployed-dir ../deployed/db --format json
```

`compat` describes the deployed project's queries on both schemas. It uses
each project's migration directory and the deployed project's queries and
nullability settings. `--queries` can override the deployed queries directory.

Signature errors report the deployed query's location and a `change` object
with string values `before` and `after` and a 1-based `position` for a parameter
or column. Column-count changes have a `null` position. Types are compared by
schema-qualified PostgreSQL name.

| Code | Change |
| --- | --- |
| `PGD6001` | Parameter type |
| `PGD6002` | Result column count |
| `PGD6003` | Result column label at a given position |
| `PGD6004` | Result column type at a given position |
| `PGD6005` | A result column became nullable, or a `COPY` input began requiring a non-null value |
| `PGD6006` | Wildcard projection warning, including `SELECT *` and `SELECT t.*` |

Rejected SQL and signature errors exit `1`. Wildcard warnings alone exit `0`.

The way out is the usual two-release split. First ship a release that removes
every reference to the column, with no migration; `generate` drops the field
from the row class and the compiler finds the call sites. Then ship the
migration on its own — at which point `generate` should leave the Kotlin
byte-for-byte unchanged, and only `schema.md` and `schema.json` move. That empty
diff is the proof that nothing deployed still reads the column.

## What generate produces

Plain Kotlin against `java.sql`. No runtime library, no driver abstraction,
nothing to learn — extension functions on `java.sql.Connection`:

```kotlin
data class FindUserByEmailRow(
    val id: UsersId,
    val email: String,
    val displayName: String?,
    val createdAt: OffsetDateTime,
)

/**
 * ```sql
 * SELECT id, email, display_name, created_at FROM users WHERE email = $1::text
 * ```
 */
fun Connection.findUserByEmail(email: String): FindUserByEmailRow? = ...
```

The original SQL is inlined as KDoc, so the generated file doubles as an
always-current summary of the schema and the query set.

Cardinality decides the return type:

| Tag | Returns |
|---|---|
| `:many` | `List<Row>` |
| `:one` | `Row?` — throws if a second row matches |
| `:exactlyone` | `Row` — throws if there is no row, or more than one |
| `:exec` | `Unit` |
| `:execrows` | `Int`, the affected row count |
| `:copy` | `Long`, the number of rows bulk loaded |

A single non-null column collapses to the value itself, so
`SELECT name FROM users` returns `List<String>` rather than a wrapper. The one
exception is `:one` over a nullable column, where collapsing would conflate "no
row matched" with "the value was NULL"; that keeps its wrapper.

### Your own row class

Every query with a row class also gets a mapper overload, and the mapper form is
the one that does the work — the `Row` form is a one-line delegate to it:

```kotlin
fun <T : Any> Connection.findUserByEmail(
    email: String,
    mapper: (
        id: UsersId,
        email: String,
        displayName: String?,
        createdAt: OffsetDateTime,
    ) -> T,
): T? = ...

/** Maps each row to [FindUserByEmailRow]. */
fun Connection.findUserByEmail(email: String): FindUserByEmailRow? =
    findUserByEmail(email, ::FindUserByEmailRow)
```

So a class the generator will never emit — `@Serializable`, `internal`, a
`value class` field, a constructor that does work — is built straight off the
`ResultSet` with no throwaway row in between:

```kotlin
@Serializable
internal data class User(val id: UsersId, val email: String, val name: String?)

val users = connection.findUserByEmail("ada@example.com") { id, email, name, _ ->
    User(id, email, name)
}
```

The mapper's parameter list is a typed contract against the query. Add a column,
change one to nullable, and every hand-written mapper stops compiling at the
call site rather than failing at runtime — the same feedback loop the row class
gives you, extended to classes pgd does not own.

Arguments are positional, because Kotlin does not allow named arguments when
invoking a function type. The parameter names are still there for the IDE, and
`Row` stays as the worked example of the shape a mapper has to match.

### Composing WHERE predicates

A `:many` SELECT can declare one optional WHERE filter and a set of predicates
that Kotlin callers can combine at runtime.

```sql
-- name: ListUsers :many
-- params: active, resultLimit
-- predicate: byContact(value) = u.email = $1 OR u.display_name = $1
-- predicate: byId(id) = u.id = $1
SELECT u.id, u.email
FROM users u
WHERE (u.active = $1) AND /* pgd:filter */ TRUE
ORDER BY u.id
LIMIT $2;
```

Each `-- predicate:` line declares a factory and one Boolean SQL expression.
Number placeholders from `$1` within each declaration and list their names in
that order. Use `name?` for a nullable parameter and `()` for a factory with no
parameters. PostgreSQL checks every expression in the query's scope and infers
the factory's argument types.

Put `/* pgd:filter */ TRUE` at the end of the outer WHERE condition. Enclose any
required condition in parentheses before `AND`, as above, or use
`WHERE /* pgd:filter */ TRUE` by itself. The base SQL runs directly in PostgreSQL
with `TRUE` in place of the optional filter.

```kotlin
val filter = ListUsersFilter.byContact("Ada")
    .or(ListUsersFilter.byContact("ada@example.com"))
    .and(ListUsersFilter.byId(42L))

val matches = connection.listUsers(active = true, resultLimit = 20, filter = filter)
val allActive = connection.listUsers(active = true, resultLimit = 20)
```

The generated filter type belongs to its query. Each `and` or `or` call groups
its two operands, and the generated JDBC code binds every placeholder occurrence
in SQL order.

### Bulk loading and batching

`:copy` generates a streaming loader over `COPY ... FROM STDIN`:

```sql
-- name: BulkLoadEvents :copy
COPY events (user_id, name, note, feeling) FROM STDIN;
```

```kotlin
val loaded: Long = connection.bulkLoadEvents(rows)
```

COPY cannot be prepared, so pgd validates it by describing
`SELECT <columns> FROM <table> WHERE false` instead — the table and every column
name are still checked by Postgres, and the column types and `NOT NULL`
constraints come back with them. Rows stream out rather than being buffered, and
a failure mid-load cancels the copy so the connection is not left stuck. Arrays
are not supported in COPY text format and are a build error.

`-- batch` adds a second entry point to any `:exec` or `:execrows` query:

```sql
-- name: AnnotateEvent :execrows
-- params: id, note
-- batch
UPDATE events SET note = $2::text WHERE id = $1::bigint;
```

```kotlin
val counts: IntArray = connection.annotateEventBatch(rows)
```

### Nullability

This is the part that has to be right, because a `LEFT JOIN` column typed
non-null is exactly the silent bug the tool exists to prevent.

Postgres does not report result nullability over the wire, so it has to be
derived. A column is typed non-null when it passes straight through from a
`NOT NULL` base column and nothing in the statement can null it. Override per
column with `-- notnull:` / `-- nullable:` when you know better.

How precisely "nothing can null it" is decided depends on whether Postgres' own
parser is available:

| Mode | Behaviour |
|---|---|
| `precise` | Requires libpg_query. Only relations actually on the nullable side of an outer join are demoted, and expressions SQL defines as never NULL are proven non-null (below). Fails the run if the parser is missing. |
| `auto` (default) | `precise` when libpg_query is installed, `conservative` when it is not. |
| `conservative` | Never uses the parser. Any outer join, `ROLLUP`, `CUBE` or `GROUPING SETS` anywhere in the statement demotes every column. |

```sql
SELECT u.id, u.email, o.total_cents
FROM users u LEFT JOIN orders o ON o.user_id = u.id
```

`conservative` types all three nullable. `precise` gives `id: UsersId`,
`email: String`, `total_cents: Int?`. Both are wrong only in the safe direction;
`precise` is just less pessimistic.

A self-join with one outer arm (`FROM users a LEFT JOIN users b`) stays
conservative even in `precise` mode: both columns come from `users`, so neither
can be proven.

`precise` also proves the expressions that cannot be NULL whatever the data,
which pgjdbc says nothing about:

- `count(...)` (not as a window function), `EXISTS (...)`, `ARRAY(...)`, and
  `IS [NOT] NULL` / `IS [NOT] TRUE` tests;
- a scalar `(SELECT count(*) ...)` with no `GROUP BY`, `HAVING`, `LIMIT` or
  `OFFSET`, which always yields exactly one row;
- non-NULL literals, casts, `COALESCE` with a proven argument, and `+`, `-`,
  `*` over proven operands (assuming built-in operators);
- a CTE or subquery column whose own expression is proven, unless an outer
  join or `ROLLUP`/`CUBE`/`GROUPING SETS` can null it.

So `SELECT count(*) FROM t` is a `Long` without `-- notnull:`. A target list
containing `*`, or a `UNION`, is not analysed, since the proofs are matched to
result columns by position.

`check` and `generate` end their summary with the mode that actually ran, e.g.
`Nullability: precise, proved with libpg_query.`, so a build log shows which
types were produced.

Set the mode in `pgd.toml`:

```toml
nullability = "auto"
```

**Pin it if a team shares the generated code.** Under `auto`, output depends on
whether libpg_query happens to be installed, so two machines can produce
different types from the same inputs.

### Postgres' parser

`pgd-native` binds [libpg_query](https://github.com/pganalyze/libpg_query) — the
real Postgres parser as a C library — through Java's Foreign Function & Memory
API. It is entirely optional: without it, `auto` falls back and the run still
succeeds.

```bash
brew install libpg_query      # or your platform's package
```

The parser needs **Java 22 or newer** (where FFM was finalised). The CLI release
archives bundle the parser for Linux x64 (glibc and Alpine), macOS x64 and
arm64, and Windows x64. The parser loads from `native/` beside the distribution's
`lib/` directory. On macOS arm64, pass `--url` to use an existing PostgreSQL
server with an arm64 JVM.

Set `PGD_LIBPG_QUERY` or `-Dpgd.libpgquery.path=` to override library selection.
Without a bundled library, pgd searches `java.library.path` and the usual system
directories. `PGD_NO_NATIVE=1` disables the parser.

The CLI launchers enable native access by default and support Java 17 for
conservative analysis. If you invoke the CLI main class directly on Java 24
or newer, pass `--enable-native-access=ALL-UNNAMED` to enable native access.

### Types

| Postgres | Kotlin |
|---|---|
| `int2` / `int4` / `int8` (and `serial` spellings) | `Short` / `Int` / `Long` |
| `text`, `varchar`, `bpchar`, `json`, `jsonb`, `xml` | `String` |
| `bool` | `Boolean` |
| `numeric` | `BigDecimal` |
| `float4` / `float8` | `Float` / `Double` |
| `bytea` | `ByteArray` |
| `uuid` | `java.util.UUID` |
| `date` / `time` / `timetz` | `LocalDate` / `LocalTime` / `OffsetTime` |
| `timestamp` | `LocalDateTime` |
| `timestamptz` | `OffsetDateTime` |
| enum types | a generated Kotlin `enum class` |
| domains | their base type |
| arrays | `List<T?>` |

`timestamptz` maps to `OffsetDateTime`, never `LocalDateTime` — it is an
instant, and mapping it to a local type is one of the silent failures this tool
exists to stop. Array elements are `T?` because a Postgres array may hold NULL
in any slot regardless of the column's own nullability.

Anything else — composites, ranges, extension types — is a build error, never a
silent `String`. Map it in `pgd.toml`.

## pgd.toml

Optional, read from the project directory. Command-line flags win over it, and
paths in it are relative to the file.

```toml
package = "com.example.db"
output  = "../src/main/kotlin"
visibility = "internal" # public by default

[types]
# Treat a Postgres type as another Postgres type. For extension types pgd does
# not know, or to opt an enum out of getting its own Kotlin class.
interval = "text"
mood     = "text"
```

Set `visibility = "internal"` to keep generated row classes, key wrappers,
enums, query functions and their overloads inside the module that owns the
queries. The setting also covers batch and COPY APIs so no public declaration
exposes an internal generated type. `public` is the default. `--visibility`
overrides the file setting for `check`, `describe` and `generate`.

## schema.md

`generate` and `schema` write a `schema.md` and `schema.json` snapshot of the
current schema — tables, columns, nullability, defaults, keys, enums, domains.
It exists so a session reads one current file instead of replaying every
migration to work out what the schema is now.

## Gradle

```kotlin
plugins {
    kotlin("jvm")
    id("io.pgdescribe")
}

pgd {
    directory.set(layout.projectDirectory.dir("db"))   // default
    packageName.set("com.example.db")                  // or set it in pgd.toml
    visibility.set("internal")                         // optional; or set it in pgd.toml
}
```

`pgdGenerate` writes Kotlin into `build/generated/pgd/kotlin` and adds it to the
main Kotlin source set, so `compileKotlin` just works. `pgdCheck` verifies
the SQL and Kotlin generation without writing Kotlin or schema files. The
lifecycle `check` task runs `pgdCheck`.

Both tasks are `@CacheableTask` and properly incremental: they re-run when a
migration, a query or `pgd.toml` changes, and not when anything else in the
project directory does. `pgdGenerate` clears its output directory first, so
deleting a query removes its generated file rather than leaving a stale one.

The JDBC URL is deliberately *not* a task input — which server ran the analysis
does not change the result, so switching `PGD_URL` will not invalidate anything.

## Where the database comes from

By default an embedded Postgres 18 (Zonky's pinned binaries) — no Docker daemon
needed. Point at an already-running server with `--url` or `PGD_URL` to skip the
start-up cost:

| Provider | Cold run on the example |
|---|---|
| embedded (default) | ~2.0s |
| `--url` (running server) | ~0.44s |

Either way, migrations are applied to a freshly created scratch database that is
dropped on the way out. The database named in your URL is never migrated into.

### Template caching

On a server whose databases outlive the process, the migrated schema is kept as
a template database keyed by a hash of the migrations, and each run clones from
it instead of replaying every migration. With 120 migrations that takes a run
from ~1.54s to ~0.73s, and the saving grows with the migration count.

The template is built under a temporary name and renamed into place, so a run
that dies midway leaves a database nobody will match on rather than a corrupt
cache entry. `pgd clean --url <jdbc>` drops every template and scratch database
pgd has created on a server.

## Building

Built with JDK 25, emits Java 17 bytecode, so `pgd` runs on any JDK 17+.

```bash
./gradlew build
```
