# SQL repair benchmark

This benchmark measures whether `pgd` feedback helps a coding agent repair SQL without changing application behavior. Each task starts from the same files in both arms. PostgreSQL executes the submitted SQL against fixture data, and the grader checks the public Kotlin-facing query contract and the paths changed by the agent.

## Tasks

| Task | Starting defect | Tests | Additional feedback in the `pgd` arm |
|---|---|---|---|
| [Stale column](fixtures/stale-column/) | An applied rename invalidated the unsent-notice query. | Exact address matching, no matches, repeated recipients, sent notices, a NULL filter, and NULL and empty values. | `pgd describe ListUnsentNotices` |
| [Outer join](fixtures/outer-join/) | An account with only redeemed coupons disappears, and a directive marks the coupon code non-null. | Accounts with no coupons, accounts with only redeemed coupons, duplicate codes, empty versus NULL codes, result order, and Kotlin nullability. | `pgd describe ListAccountCoupons` |
| [Rolling deploy](fixtures/rolling-deploy/) | A pending migration renames the column used by the deployed reader and writer. | The deployed SQL runs against both schemas. Existing rows survive the migration, old writes reach the new reader, and delivery zones can be stored and read. | `pgd compat --deployed-dir deployed` |

The [shared prompt](prompt.md) is followed by each fixture's `task.md`. Each `starter/` tree becomes `db/` in a temporary candidate directory. Both arms get the same generated Kotlin and schema snapshots, including a pre-rename snapshot for the stale-column task. The rolling task also gets a copy of the deployed queries and migration. The fixture seed and assertions stay in the grader, outside the candidate directory.

## Run locally

Use Python 3.9 or later, the repository's Gradle and JDK setup, and PostgreSQL server and client tools on `PATH` (`postgres`, `initdb`, `pg_ctl`, and `psql`). The runner starts a temporary local PostgreSQL cluster on loopback as the current non-root user and stops it on exit. All three tasks pin conservative nullability so they run without the native parser.

```sh
./gradlew :pgd-cli:installDist
python3 benchmark/bench.py --pgd pgd-cli/build/install/pgd/bin/pgd test
```

The test command needs no model credentials. It rejects each unmodified fixture, accepts a reference repair, and rejects deliberately wrong repairs, including a manual edit to generated Kotlin. [Fixture tests](fixture_tests.py)

To run the paired experiment, install and authenticate the Codex CLI and choose a model available to your account. Use a new output directory for each run.

```sh
python3 benchmark/bench.py --pgd pgd-cli/build/install/pgd/bin/pgd run \
  --model gpt-6.2-sol --effort low --attempts 2 --timeout 180 \
  --output build/sql-repair-benchmark
```

Each submission uses a fresh, ephemeral Codex session and the same agent configuration in both arms. On a failed submission, both arms keep the candidate files and receive the same retry message. The `pgd` arm also receives the new read-only CLI output before each submission. Arms run sequentially, with the starting arm alternating by task. The runner records exact prompts, tool events, candidate diffs, and scores in the output directory. An agent process error or timeout interrupts the experiment and leaves its logs for inspection.

## Scoring

- A correct patch changes the allowed query or pending migration, passes every PostgreSQL assertion, passes `pgd check` and any applicable deployed `pgd compat` check, and preserves the expected query name, cardinality, parameter, column labels, and Kotlin types. Either arm can receive a passing score.
- The database tests compare ordered result arrays with duplicate rows, zero rows, SQL NULL, and empty strings preserved. The rolling-deploy oracle seeds the database before applying the pending migration and then runs the deployed reads and writes against the migrated schema.
- Time to correctness is the sum of agent wall-clock time through the first correct submission. CLI feedback preparation and grading are outside that timer. A run with no passing candidate has no time to correctness.
- Repair attempts count submissions, including the first candidate. Each submission records source paths, generated Kotlin or schema paths, and other paths changed relative to the starter. Any generated or other changed path fails the submission. This counts edits present at submission time. The recorded tool events can be reviewed for edits reverted within a turn.

## Baseline

On December 10, 2026, Codex CLI 0.174.0 with GPT-6.2-Sol at low reasoning effort ran all three pairs against PostgreSQL 18.2. The recorded results include both patches in each pair and the exact feedback shown to the `pgd` arm. [Baseline results](baseline.json)

| Task | Control time | With `pgd` time | Correct submissions |
|---|---:|---:|---|
| Stale column | 24.9 s | 27.4 s | First submission in both arms |
| Outer join | 27.5 s | 24.9 s | First submission in both arms |
| Rolling deploy | 36.1 s | 35.5 s | First submission in both arms |

Both arms scored 3 out of 3. All six patches changed only allowed SQL sources, with no generated-file edits or human repairs. The timings favored different arms across tasks. One pair per task gives too little evidence to estimate a speed or correctness effect.
