"""Known repairs and plausible wrong fixes used to test the grading oracle."""

from pathlib import Path
import tempfile

from bench import TASKS, grade, pgd, prepare, require, snapshot


def replace(path, old, new):
    original = path.read_text()
    if old not in original:
        raise AssertionError(f"Missing expected text in {path}: {old!r}")
    path.write_text(original.replace(old, new, 1))


def expect(binary, port, work, task, initial, correct, reason=None):
    result = grade(binary, port, work, task, initial)
    if result["correct"] != correct or (reason and reason not in result["reason"]):
        raise AssertionError(f"{task.name}: expected {correct=} and {reason=}, got {result}")
    return result


def green_check(binary, port, work):
    require(pgd(binary, port, work, "check", "--dir", "db", "--quiet"))


def test_fixtures(binary, port):
    for task in TASKS:
        with tempfile.TemporaryDirectory(prefix="pgd-bench-test-") as directory:
            work = Path(directory)
            prepare(work, task, binary, port)
            initial = snapshot(work)
            source = work / task.sql
            expect(binary, port, work, task, initial, False)
            if task.name == "stale-column":
                replace(source, "id, recipient, body", "id, destination AS recipient, body")
                replace(source, "OR recipient =", "OR destination =")
                expect(binary, port, work, task, initial, True)
                reference = source.read_bytes()
                replace(source, "OR destination =", "OR COALESCE(destination, '') =")
                green_check(binary, port, work)
                expect(binary, port, work, task, initial, False, "empty string is an exact address")
                source.write_bytes(reference)
                replace(source, "ORDER BY id;", "ORDER BY id LIMIT 1;")
                green_check(binary, port, work)
                expect(binary, port, work, task, initial, False, "all unsent, in ID order")
                source.write_bytes(reference)
            elif task.name == "outer-join":
                replace(source, "a.id\nWHERE a.segment = $1::text AND c.redeemed_at IS NULL",
                        "a.id AND c.redeemed_at IS NULL\nWHERE a.segment = $1::text")
                green_check(binary, port, work)
                expect(binary, port, work, task, initial, False, "unexpected signature")
                replace(source, "account_id, coupon_code", "account_id")
                expect(binary, port, work, task, initial, True)
                reference = source.read_bytes()
                replace(source, "c.code AS coupon_code", "COALESCE(c.code, '') AS coupon_code")
                green_check(binary, port, work)
                expect(binary, port, work, task, initial, False, "active, already redeemed, and absent coupons")
                source.write_bytes(reference)
                replace(source, "LEFT JOIN", "JOIN")
                green_check(binary, port, work)
                expect(binary, port, work, task, initial, False, "active, already redeemed, and absent coupons")
                source.write_bytes(reference)
            else:
                migration = work / task.migration
                migration.write_text("ALTER TABLE shipments ADD COLUMN delivery_zone text;\n")
                replace(source, "id, delivery_note, delivery_zone", "id, note AS delivery_note, delivery_zone")
                expect(binary, port, work, task, initial, True)
                reference = source.read_bytes()
                migration.write_text(migration.read_text() + "ALTER TABLE shipments ADD COLUMN delivery_note text;\n"
                                     "UPDATE shipments SET delivery_note = note;\n")
                source.write_bytes(initial[task.sql])
                green_check(binary, port, work)
                require(pgd(binary, port, work, "compat", "--deployed-dir", "deployed", "--dir", "db", "--quiet"))
                expect(binary, port, work, task, initial, False, "new reader sees writes by the old app")
                migration.write_text("ALTER TABLE shipments ADD COLUMN delivery_zone text;\n")
                source.write_bytes(reference)
            artifact = next(path for path in initial if path.startswith("generated/"))
            (work / artifact).write_text("// manually edited\n")
            result = expect(binary, port, work, task, initial, False, "unexpected path change")
            if result["generated_edits"] != [artifact] or result["other_edits"]:
                raise AssertionError(f"Generated edit was not tracked: {result}")
            require(pgd(binary, port, work, "generate", "--dir", "db", "--quiet"))
            require(pgd(binary, port, work, "schema", "--dir", "db", "--quiet"))
            print(f"{task.name}: starter rejected, reference accepted, wrong fixes rejected")
