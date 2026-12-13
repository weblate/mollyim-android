#!/usr/bin/env python3
# Copyright 2026 Collie
# SPDX-License-Identifier: AGPL-3.0-only
"""Check DatabaseOpen.tla against the migrations in this checkout.

Reads the Signal and Collie migration facts out of the Kotlin and Java source, then asks the TLC
model checker to try every order of opening, killing, restoring and updating the app. Each scenario
says what must happen; broken designs must be caught, or a pass would mean nothing.
"""

import argparse
import hashlib
import os
import re
import subprocess
import sys
import tempfile
import urllib.request
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]
APP = ROOT / "app/src/main/java/org/thoughtcrime/securesms"
MODEL = Path(__file__).with_name("DatabaseOpen.tla")
TLC_URL = "https://github.com/tlaplus/tlaplus/releases/download/v1.7.4/tla2tools.jar"
TLC_SHA256 = "936a262061c914694dfd669a543be24573c45d5aa0ff20a8b96b23d01e050e88"
INVARIANTS = ("NeverStuck", "NothingSkipped", "OpenIsComplete", "RepairOnlyOldBeta")


def number(text, name):
    match = re.search(rf"const val {name} = (\d+)", text)
    if not match:
        sys.exit(f"Cannot find {name}. Update check.py and review DatabaseOpen.tla against the new code.")
    return int(match.group(1))


def read_source():
    helpers = APP / "database/helpers"
    signal = (helpers / "SignalDatabaseMigrations.kt").read_text()
    collie = (helpers / "CollieDatabaseMigrations.kt").read_text()

    if number(collie, "DATABASE_VERSION") != 2:
        sys.exit("Collie's schema version changed. Add the new step to CollieMigration in DatabaseOpen.tla.")

    legacy_target = number(collie, "LEGACY_DOWNGRADE_TARGET_VERSION")
    target = number(signal, "DATABASE_VERSION")
    migrations = {int(v): name for v, name in re.findall(r"^\s+(\d+) to (V\d+_\w+)", signal, re.M)}
    adds_column = set()
    for version in range(legacy_target + 1, target + 1):
        if version not in migrations:
            sys.exit(f"Signal version {version} has no migration. The model assumes one for each version.")
        body = (helpers / "migration" / f"{migrations[version]}.kt").read_text()
        if re.search(r"(CREATE|DROP) TABLE[^\n]*\bmessage\b|RENAME TO message\b", body):
            sys.exit(f"{migrations[version]} recreates the message table, which drops Collie's columns. See README.md.")
        if "ADD COLUMN" in body and "columnExists" not in body:
            adds_column.add(version)

    can_recover = re.search(r"fun canRecoverLegacyBetaDatabase\(.*?\n  }\n", collie, re.S)
    if not can_recover or "META_TABLE_NAME" not in can_recover.group() or "hasLegacyBetaSchema" not in can_recover.group():
        sys.exit("canRecoverLegacyBetaDatabase changed. Review LooksLikeBeta in DatabaseOpen.tla.")

    importer = (APP / "backup/FullBackupImporter.java").read_text()
    finalize = re.search(r"void finalizeImportedVersion\(.*?\n  }\n", importer, re.S)
    if not finalize:
        sys.exit("FullBackupImporter.finalizeImportedVersion is gone. Review RestoreBackup in DatabaseOpen.tla.")

    return {
        "Target": target,
        "Future": target + 2,
        "AddsColumn": adds_column,
        "LegacyMin": number(collie, "LEGACY_DOWNGRADE_MIN_VERSION"),
        "LegacyMax": number(collie, "LEGACY_DOWNGRADE_MAX_VERSION"),
        "LegacyTarget": legacy_target,
        "Rebuilds": set(),
        "RepairChecksCollieVersion": True,
        "RepairChecksCollieColumns": True,
        "RestoreFinishesRepair": "recoverLegacyBetaDatabase(" in finalize.group(),
        "OpenChecksColumns": False,
    }


def tla(value):
    if isinstance(value, bool):
        return "TRUE" if value else "FALSE"
    if isinstance(value, set):
        return "{" + ", ".join(map(str, sorted(value))) + "}"
    return str(value)


def find_tlc(argument):
    jar = Path(argument or os.environ.get("TLA2TOOLS", Path.home() / ".cache/collie/tla2tools-1.7.4.jar"))
    if not jar.exists():
        print(f"Downloading the TLC model checker (2 MB) to {jar}")
        jar.parent.mkdir(parents=True, exist_ok=True)
        data = urllib.request.urlopen(TLC_URL, timeout=60).read()
        if hashlib.sha256(data).hexdigest() != TLC_SHA256:
            sys.exit("The downloaded tla2tools.jar does not match the pinned checksum.")
        jar.write_bytes(data)
    elif hashlib.sha256(jar.read_bytes()).hexdigest() != TLC_SHA256:
        sys.exit(f"{jar} does not match the pinned checksum.")
    return jar


def run(jar, constants):
    """Returns (violated rule or None, number of distinct states, steps leading to the violation)."""
    with tempfile.TemporaryDirectory() as scratch:
        Path(scratch, MODEL.name).write_text(MODEL.read_text())
        config = ["SPECIFICATION Spec", "CHECK_DEADLOCK FALSE"]
        config += [f"INVARIANT {name}" for name in INVARIANTS]
        config += [f"CONSTANT {name} = {tla(value)}" for name, value in constants.items()]
        Path(scratch, "DatabaseOpen.cfg").write_text("\n".join(config) + "\n")
        output = subprocess.run(
            ["java", "-XX:+UseParallelGC", "-Xmx512m", "-cp", str(jar), "tlc2.TLC", "-workers", "1", "DatabaseOpen"],
            cwd=scratch, capture_output=True, text=True,
        ).stdout
    states = re.search(r"(\d+) distinct states found", output)
    violated = re.search(r"Invariant (\w+) is violated", output)
    if not states or not (violated or "No error has been found" in output):
        sys.exit(output)
    return violated.group(1) if violated else None, int(states.group(1)), describe(output)


def describe(output):
    steps = []
    for action, body in re.findall(r"State \d+: <(\w+)[^\n]*\n(.*?)(?=\n\n|\Z)", output, re.S):
        value = dict(re.findall(r"/\\ (\w+) = ([^\n]+)", body))
        steps.append(
            f"{action.replace('Initial', 'Start'):<16} Signal {value['version']}, Collie {value['collie']}, "
            f"Collie columns {'yes' if 'local_event' in value['columns'] else 'some' if 'source' in value['columns'] else 'no'}, "
            f"app wants {value['app']}, {value['process'].strip(chr(34))}"
        )
    return steps


def main():
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("--tlc", help="path to tla2tools.jar 1.7.4 (default: download once to ~/.cache/collie)")
    parser.add_argument("--trace", action="store_true", help="show the shortest route to every failure")
    options = parser.parse_args()

    today = read_source()
    jar = find_tlc(options.tlc)
    rebuild = {**today, "Rebuilds": {today["Target"] + 1}}
    trusting = {"RepairChecksCollieVersion": False, "RepairChecksCollieColumns": False}
    scenarios = [
        ("The design in this checkout", today, True),
        ("A future Signal version recreates the message table", rebuild, False),
        ("The same, and opening checks Collie's real columns", {**rebuild, "OpenChecksColumns": True}, True),
        ("Broken on purpose: a restore leaves the repair unfinished", {**today, "RestoreFinishesRepair": False}, False),
        ("Broken on purpose: no Beta repair", {**today, "LegacyMax": today["LegacyMin"] - 1}, False),
        ("Broken on purpose: the repair goes back to 335, not 333", {**today, "LegacyTarget": 335}, False),
        ("Broken on purpose: the repair trusts the version number alone", {**today, **trusting}, False),
    ]

    print(f"Read from source: Signal {today['Target']}, repair {today['LegacyMin']}-{today['LegacyMax']} to "
          f"{today['LegacyTarget']}, migrations that cannot run twice: {sorted(today['AddsColumn'])}\n")
    surprises = 0
    for name, constants, should_hold in scenarios:
        violated, states, steps = run(jar, constants)
        expected = (violated is None) == should_hold
        surprises += not expected
        result = f"breaks {violated}" if violated else "holds"
        print(f"{'ok  ' if expected else 'FAIL'}  {name}: {result} ({states} states)")
        if violated and (options.trace or not expected):
            print("".join(f"        {step}\n" for step in steps), end="")
    if surprises:
        print(f"\n{surprises} scenario(s) did not behave as required.")
    return 1 if surprises else 0


if __name__ == "__main__":
    sys.exit(main())
