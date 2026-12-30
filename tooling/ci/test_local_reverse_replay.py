"""Synthetic reverse replay fixtures. Block sizes count both sides, excluding markers."""

import unittest

import local_reverse_replay as replay
import rebase_grade as grade


def blocks(*sizes):
    return grade.parse_conflict_regions(b"".join(
        b"<<<<<<< fork\n" + b"local\n" * (size - 1) + b"=======\nprior\n>>>>>>> upstream\n"
        for size in sizes
    ))


class ReverseReplayTests(unittest.TestCase):
    def test_701_fewer_regions_hide_one_much_larger_block(self):
        rows = replay.compare_paths(
            {"fragment": blocks(57, *([9] * 59), 4), "screen": None},
            {"fragment": blocks(1140, *([22] * 6), 24), "screen": None},
        )
        self.assertEqual(list(replay.report_lines(rows)), [
            "fragment: regions 61->8, body lines 592->1296, largest block 57->1140 lines (fewer regions, larger block)",
            "screen: unmeasured conflict -> unmeasured conflict",
        ])

    def test_687_smaller_conflicts_on_both_paths(self):
        # One window: all three historical inputs had identical fetch files.
        # Per-file totals match the replay. Individual block sizes are synthetic.
        rows = replay.compare_paths(
            {"fetch": blocks(12, 12, 12), "service": blocks(50, 30, 30, 27)},
            {"fetch": blocks(9), "service": blocks(21, 21)},
        )
        lines = list(replay.report_lines(rows))
        self.assertEqual(lines[-1], "Total: regions 7->3, body lines 173->51, largest block 50->21 lines")
        self.assertNotIn("fewer regions", " ".join(lines))

    def test_either_size_can_grow_independently(self):
        before = {"a": blocks(4, 4), "b": blocks(8, 2, 2)}
        after = {"a": blocks(6), "b": blocks(7, 7)}
        lines = list(replay.report_lines(replay.compare_paths(before, after)))
        self.assertIn("fewer regions, larger block", lines[0])
        self.assertIn("fewer regions, more conflict lines", lines[1])

    def test_clean_side_is_zero_but_missing_measurement_is_unknown(self):
        rows = replay.compare_paths({"removed": blocks(2), "opaque": None}, {"added": blocks(3, 3)})
        self.assertEqual(rows["removed"]["largest_block_after"], 0)
        self.assertEqual(rows["added"]["region_lines_before"], 0)
        self.assertIsNone(rows["opaque"]["regions_before"])
        self.assertEqual(replay.describe(rows["opaque"]), "unmeasured conflict -> clean")
