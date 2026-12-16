"""Verify tooling/ci/app-test-weights.properties format and deterministic LPT shard balance."""

from __future__ import annotations

from pathlib import Path
import unittest


WEIGHTS_PATH = Path(__file__).with_name("app-test-weights.properties")


def load_weights(path: Path = WEIGHTS_PATH) -> list[tuple[str, int]]:
    entries: list[tuple[str, int]] = []
    seen: set[str] = set()
    for lineno, raw in enumerate(path.read_text(encoding="utf-8").splitlines(), start=1):
        line = raw.strip()
        if not line or line.startswith("#"):
            continue
        if "=" not in line:
            raise AssertionError(f"Line {lineno} missing '=': {raw!r}")
        key, val = line.split("=", 1)
        key = key.strip()
        weight = int(val.strip())
        if not key or "/" not in key or "$" in key or key.endswith(".class"):
            raise AssertionError(f"Line {lineno} invalid class path: {key!r}")
        if weight <= 0:
            raise AssertionError(f"Line {lineno} non-positive weight: {weight}")
        if key in seen:
            raise AssertionError(f"Line {lineno} duplicate class path: {key!r}")
        seen.add(key)
        entries.append((key, weight))
    return entries


def assign_lpt(entries: list[tuple[str, int]], shard_count: int) -> tuple[dict[str, int], list[int]]:
    ordered = sorted(entries, key=lambda item: (-item[1], item[0]))
    loads = [0] * shard_count
    assigned: dict[str, int] = {}
    for cls, weight in ordered:
        best = min(range(shard_count), key=lambda idx: (loads[idx], idx))
        assigned[cls] = best
        loads[best] += weight
    return assigned, loads


class AppTestWeightsTests(unittest.TestCase):
    def test_weights_file_is_well_formed_and_sorted(self):
        entries = load_weights()
        self.assertGreater(len(entries), 100)
        keys = [k for k, _ in entries]
        self.assertEqual(keys, sorted(keys))

    def test_lpt_partition_is_disjoint_exhaustive_and_balanced(self):
        entries = load_weights()
        for shard_count in (2, 3, 4):
            assigned, loads = assign_lpt(entries, shard_count)
            self.assertEqual(len(assigned), len(entries))
            self.assertTrue(all(0 <= s < shard_count for s in assigned.values()))
            self.assertLessEqual(max(loads) / min(loads), 1.05, f"Skew too high for {shard_count} shards: {loads}")


if __name__ == "__main__":
    unittest.main()
