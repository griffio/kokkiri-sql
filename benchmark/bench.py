#!/usr/bin/env python3
"""PostgreSQL fixture checks and paired Codex runs for issue 5."""

from __future__ import annotations

import argparse
from contextlib import contextmanager
from dataclasses import dataclass
import difflib
import json
import os
from pathlib import Path
import shutil
import socket
import subprocess
import tempfile
import time


ROOT = Path(__file__).resolve().parent
CONFIG = 'package = "benchmark.db"\noutput = "../generated"\nnullability = "conservative"\n'
ASSERTIONS = """
BEGIN;
SET LOCAL statement_timeout = '5s';
CREATE FUNCTION pg_temp.expect(label text, actual jsonb[], expected jsonb[]) RETURNS void
LANGUAGE plpgsql AS $$
BEGIN
    IF actual IS DISTINCT FROM expected THEN
        RAISE EXCEPTION '%: expected %, got %', label, expected, actual;
    END IF;
END;
$$;
"""


@dataclass(frozen=True)
class Task:
    name: str
    query: str
    file: str
    param: str
    param_type: str
    columns: tuple[tuple[str, str], ...]
    migration: str | None = None

    @property
    def fixture(self):
        return ROOT / "fixtures" / self.name

    @property
    def sql(self):
        return f"db/queries/{self.file}"

    @property
    def sources(self):
        return {self.sql, self.migration} if self.migration else {self.sql}


TASKS = (
    Task("stale-column", "ListUnsentNotices", "notices.sql", "recipient", "String?",
         (("id", "Long"), ("recipient", "String?"), ("body", "String?"))),
    Task("outer-join", "ListAccountCoupons", "accounts.sql", "segment", "String",
         (("account_id", "Long"), ("coupon_code", "String?"))),
    Task("rolling-deploy", "ListShipmentDetails", "shipments.sql", "trackingCode", "String",
         (("id", "Long"), ("delivery_note", "String?"), ("delivery_zone", "String?")),
         "db/migrations/V002__delivery_details.sql"),
)


def run(args, **options):
    return subprocess.run(args, text=True, capture_output=True, timeout=90, **options)


def require(result):
    if result.returncode:
        raise RuntimeError(result.stderr.strip() or result.stdout.strip())
    return result.stdout


@contextmanager
def postgres():
    with tempfile.TemporaryDirectory(prefix="pgd-bench-pg-") as directory:
        data = str(Path(directory) / "data")
        with socket.socket() as listener:
            listener.bind(("127.0.0.1", 0))
            port = listener.getsockname()[1]
        require(run(["initdb", "-D", data, "-A", "trust", "--no-locale", "-E", "UTF8", "-U", "postgres"]))
        require(run(["pg_ctl", "-D", data, "-l", str(Path(directory) / "server.log"), "-w", "start",
                     "-o", f"-h 127.0.0.1 -p {port} -F -k ''"]))
        try:
            yield port
        finally:
            require(run(["pg_ctl", "-D", data, "-w", "stop", "-m", "fast"]))


def pgd(binary, port, work, *args):
    return run([binary, *args, "--url", f"jdbc:postgresql://127.0.0.1:{port}/postgres?user=postgres"], cwd=work)


def feedback(binary, port, work, task):
    command = ("compat", "--deployed-dir", "deployed") if task.migration else ("describe", task.query)
    result = pgd(binary, port, work, *command, "--dir", "db", "--quiet")
    if result.returncode not in (0, 1):
        require(result)
    return f"$ pgd {' '.join(command)} --dir db --quiet\n{result.stdout.rstrip()}"


def prepare(work, task, binary, port):
    db = work / "db"
    shutil.copytree(task.fixture / "starter", db)
    (db / "pgd.toml").write_text(CONFIG)
    if task.migration:
        shutil.copytree(task.fixture / "deployed", work / "deployed")
        (work / "deployed/pgd.toml").write_text(CONFIG)
        (work / "deployed/migrations").mkdir()
        shutil.copy2(next((db / "migrations").glob("V001__*.sql")), work / "deployed/migrations")
    if task.name == "stale-column":
        rename = next((db / "migrations").glob("V002__*.sql"))
        rename_contents = rename.read_bytes()
        rename.unlink()
        try:
            require(pgd(binary, port, work, "generate", "--dir", "db", "--quiet"))
        finally:
            rename.write_bytes(rename_contents)
    else:
        require(pgd(binary, port, work, "generate", "--dir", "db", "--quiet"))


def snapshot(work):
    return {
        path.relative_to(work).as_posix(): (None if path.is_symlink() else path.read_bytes())
        for path in work.rglob("*") if path.is_file() or path.is_symlink()
    }


def changes(before, after):
    return sorted(path for path in before.keys() | after.keys()
                  if (path in before) != (path in after) or before.get(path) != after.get(path))


def generated(path):
    return path.startswith("generated/") or path in {"db/schema.md", "db/schema.json"}


def patch(before, after, paths):
    def lines(files, path):
        return (files.get(path) or b"").decode(errors="replace").splitlines(keepends=True)

    return "".join(line for path in paths for line in difflib.unified_diff(
        lines(before, path), lines(after, path), f"a/{path}", f"b/{path}",
    ))


def sql_function(signature, returns, sql):
    # Keep native $n binds and execute the candidate's SQL unchanged against fixture rows.
    tag = "$pgd_benchmark_body$"
    while tag in sql:
        tag = tag[:-1] + "_$"
    return f"CREATE FUNCTION pg_temp.{signature} RETURNS {returns} LANGUAGE sql AS {tag}\n{sql}\n{tag};"


def behavior(port, work, task):
    fixture = task.fixture
    migrations = [file.read_text() for file in sorted((work / "db/migrations").glob("*.sql"))]
    types = {"Long": "bigint", "String": "text"}
    columns = ", ".join(f"{name} {types[kind.rstrip('?')]}" for name, kind in task.columns)
    subject = sql_function("subject(text)", f"TABLE ({columns})", (work / task.sql).read_text())
    seed = (fixture / "seed.sql").read_text()
    oracle = (fixture / "oracle.sql").read_text()

    def execute(parts):
        return run(["psql", "-X", "-qAt", "-v", "ON_ERROR_STOP=1", "-h", "127.0.0.1", "-p", str(port),
                    "-U", "postgres", "-d", "postgres"], input="\n".join([ASSERTIONS, *parts, "ROLLBACK;"]))

    if not task.migration:
        return execute([*migrations, seed, subject, oracle])

    deployed = (fixture / "deployed/queries/shipments.sql").read_text()
    reader, writer = deployed.split("\n\n", 1)
    old_queries = [sql_function("old_reader(text)", "TABLE (id bigint, note text)", reader),
                   sql_function("old_writer(text, bigint)", "void", writer)]
    old_oracle = (fixture / "deployed-oracle.sql").read_text()
    baseline = execute([migrations[0], seed, *old_queries, old_oracle])
    if baseline.returncode:
        raise RuntimeError(f"Deployed fixture fails on its own schema: {baseline.stderr.strip()}")
    before_writes = (fixture / "before-writes.sql").read_text()
    return execute([migrations[0], seed, *migrations[1:], *old_queries, subject, before_writes, old_oracle, oracle])


def grade(binary, port, work, task, initial):
    final = snapshot(work)
    paths = changes(initial, final)
    result = {
        "correct": False,
        "source_edits": [path for path in paths if path in task.sources],
        "generated_edits": [path for path in paths if generated(path)],
        "other_edits": [path for path in paths if path not in task.sources and not generated(path)],
    }
    if any(path not in task.sources or not final.get(path) for path in paths):
        return result | {"reason": "unexpected path change, symlink, or empty/deleted source"}
    runtime = behavior(port, work, task)
    if runtime.returncode:
        return result | {"reason": runtime.stderr.strip()}
    for command in [("check",), ("compat", "--deployed-dir", "deployed")] if task.migration else [("check",)]:
        check = pgd(binary, port, work, *command, "--dir", "db", "--quiet")
        if check.returncode == 1:
            return result | {"reason": check.stdout.strip()}
        require(check)
    description = pgd(binary, port, work, "describe", task.query, "--dir", "db", "--format=json")
    if description.returncode == 1:
        return result | {"reason": description.stdout.strip()}
    shape = json.loads(require(description))["description"]
    params = [(param["name"], param["kotlinType"]) for param in shape["parameters"]]
    columns = tuple((col["label"], col["kotlinType"]) for col in shape["columns"])
    if shape["cardinality"] != ":many" or params != [(task.param, task.param_type)] or columns != task.columns:
        return result | {"reason": f"unexpected signature: {shape['cardinality']} {params} -> {columns}"}
    return result | {"correct": bool(paths), "reason": "passed" if paths else "no source fix"}


def write_json(path, data):
    path.write_text(json.dumps(data, indent=2) + "\n")


def paired_run(args, binary, port):
    output = args.output.resolve()
    output.mkdir(parents=True, exist_ok=False)
    agent = ["codex", "exec", "--ignore-user-config", "--ignore-rules", "--ephemeral", "--skip-git-repo-check",
             "--sandbox", "workspace-write", "-c", 'approval_policy="never"', "--model", args.model,
             "-c", f"model_reasoning_effort={json.dumps(args.effort)}", "--json", "-"]
    report = {
        "agent_command": agent,
        "agent_version": require(run(["codex", "--version"])).strip(),
        "postgres_version": require(run(["postgres", "--version"])).strip(),
        "pgd_checkout": require(run(["git", "rev-parse", "HEAD"], cwd=ROOT)).strip(),
        "max_submissions": args.attempts,
        "timeout_seconds_per_submission": args.timeout,
        "runs": [],
    }
    write_json(output / "results.json", report)
    prompt = (ROOT / "prompt.md").read_text().strip()
    for index, task in enumerate(TASKS):
        arms = ("control", "pgd") if index % 2 == 0 else ("pgd", "control")
        with tempfile.TemporaryDirectory(prefix="pgd-bench-starter-") as directory:
            starter = Path(directory) / "starter"
            prepare(starter, task, binary, port)
            initial = snapshot(starter)
            for arm in arms:
                with tempfile.TemporaryDirectory(prefix="pgd-bench-candidate-") as trial:
                    work = Path(trial) / "fixture"
                    shutil.copytree(starter, work)
                    print(f"{task.name} / {arm}", flush=True)
                    result = run_arm(args, binary, port, output, work, task, arm, prompt, initial, agent)
                    report["runs"].append(result)
                    write_json(output / "results.json", report)


def run_arm(args, binary, port, output, work, task, arm, prompt, initial, agent):
    submissions = []
    elapsed = 0.0
    result = {"task": task.name, "arm": arm, "submissions": submissions, "seconds_to_correct": None}
    for number in range(1, args.attempts + 1):
        prefix = output / f"{task.name}-{arm}-{number}"
        task_prompt = f"{prompt}\n\n{(task.fixture / 'task.md').read_text().strip()}"
        if number > 1:
            task_prompt += "\n\nThe previous candidate did not pass. Review the current files and revise the patch."
        if arm == "pgd":
            task_prompt += f"\n\nRead-only pgd feedback for the current files:\n{feedback(binary, port, work, task)}"
        prefix.with_suffix(".prompt.txt").write_text(task_prompt + "\n")
        start = time.monotonic()
        with prefix.with_suffix(".events.jsonl").open("w") as events, prefix.with_suffix(".stderr").open("w") as error:
            try:
                completed = subprocess.run(agent, input=task_prompt, cwd=work, text=True, stdout=events,
                                           stderr=error, timeout=args.timeout)
            except subprocess.TimeoutExpired as exc:
                raise RuntimeError(f"{prefix.name}: Codex timed out after {args.timeout}s") from exc
        duration = time.monotonic() - start
        elapsed += duration
        if completed.returncode:
            raise RuntimeError(f"{prefix.name}: Codex exited {completed.returncode}; see {prefix}.stderr and .events.jsonl")
        score = grade(binary, port, work, task, initial)
        submissions.append({"number": number, "agent_seconds": round(duration, 3)} | score)
        current = snapshot(work)
        prefix.with_suffix(".diff").write_text(patch(initial, current, changes(initial, current)))
        if score["correct"]:
            result["seconds_to_correct"] = round(elapsed, 3)
            break
    result["correct"] = submissions[-1]["correct"]
    result["repair_attempts"] = len(submissions)
    return result


def self_test(binary, port):
    from fixture_tests import test_fixtures

    test_fixtures(binary, port)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--pgd", required=True, type=lambda value: Path(value).resolve())
    commands = parser.add_subparsers(dest="command", required=True)
    commands.add_parser("test", help="run the deterministic fixture tests without Codex")
    trial = commands.add_parser("run", help="run both feedback conditions for each task")
    trial.add_argument("--model", required=True)
    trial.add_argument("--effort", default="low")
    trial.add_argument("--attempts", default=2, type=int)
    trial.add_argument("--timeout", default=180, type=int)
    trial.add_argument("--output", required=True, type=Path)
    args = parser.parse_args()
    if args.command == "run" and (args.attempts < 1 or args.timeout < 1):
        parser.error("--attempts and --timeout must both be positive")
    binary = str(args.pgd)
    if not os.access(binary, os.X_OK):
        parser.error(f"pgd is not executable: {binary}")
    with postgres() as port:
        if args.command == "test":
            self_test(binary, port)
        else:
            paired_run(args, binary, port)


if __name__ == "__main__":
    main()
