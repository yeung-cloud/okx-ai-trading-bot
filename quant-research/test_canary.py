"""Poison the unseen suffix of a complete synthetic walk-forward fold."""
import json
import struct
import unittest
from unittest.mock import patch

import numpy as np

import exam
from backtest import GRID, Market, candidate_indices, day_ids, replay
from feed import SWAPS
from pit.canary import assert_same_sequence
from regime import aggregate
from risk import load_config
from test_pit import minutes


FOLD = next(exam.periods())
_, SPLIT, END = FOLD
DAY = 1440
DAYS = day_ids(exam.START, END)
CFG = load_config(exam.HOME / "fund-config.json")
RULES = json.loads((exam.HOME / "instruments.json").read_text())


def poison(raw, cut, seed):
    # The cut is just after observing this minute's open. No final OHLCV is known yet.
    return [np.vstack((bars[:cut], minutes(seed + k, bars[cut, 0], len(bars) - cut)))
            for k, bars in enumerate(raw)]


def observe(raw, *, leak_volume=False):
    markets = [Market.build(s, aggregate(bars, 5), bars, RULES[s], {})
               for s, bars in zip(SWAPS, raw)]
    # Only restrict the synthetic time span. Use the actual training grid, tie-break and replay.
    with patch.object(exam, "COUNT", END), patch.object(exam, "periods", return_value=[FOLD]):
        folds, windows = exam.train(markets, CFG, DAYS)
    candidates = candidate_indices(markets, windows, DAYS)
    execution = candidates
    if leak_volume:
        # Negative control: keep strategy signals intact but veto fills at the open
        # using the execution minute's total volume, before running the ledger.
        allowed = [np.where(bars[::5, 4] > 0, side, 0) for bars, side in zip(raw, candidates[1])]
        execution = candidates[0], allowed
    result = replay(markets, CFG, DAYS, exam.START, SPLIT, END, execution)
    scores = folds[0]["trainingScores"]
    signals = np.column_stack([m.signals[w] for m in markets for w in GRID] + candidates[1])
    return dict(scores=[struct.pack(">d", scores[w]) for w in GRID],
                windows=windows, signals=signals, indices=candidates[0], ledger=result["ledger"])


def entries(ledger, cut):
    for row in ledger:
        i = row["entryIndex"]
        if i > cut:
            break
        # Exit, net, holding period and equityAfter may belong to the unseen suffix.
        yield (i, row["symbol"], row["side"], row["regime"], row["leverage"],
               struct.pack(">5d", *(row[k] for k in
                           ("entryEstimate", "units", "plannedLoss", "equityBefore", "stop"))))


def compare(before, after, raw, changed, cut, *, leak_next=False):
    last = cut // 5
    assert_same_sequence("trainingScores", before["scores"], after["scores"])
    for field in ("windows", "signals"):
        assert_same_sequence(field, (v.tobytes() for v in before[field][:last + 1]),
                             (v.tobytes() for v in after[field][:last + 1]))
    assert_same_sequence("candidates", (i for i in before["indices"] if i <= last),
                         (i for i in after["indices"] if i <= last))
    if leak_next:
        def indicator(bars):
            # Negative control: the value at i uses close[i + 1].
            return np.diff(bars[0][:, 3])[:cut].view(np.uint64)
        assert_same_sequence("nextClose", indicator(raw), indicator(changed))
    assert_same_sequence("entries", entries(before["ledger"], cut),
                         entries(after["ledger"], cut))


class CanaryTests(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.raw = [minutes(100, 23000., END * 5), minutes(101, 1600., END * 5)]
        cls.baseline = observe(cls.raw)

    def test_detect_next_close_at_previous_minute(self):
        cut = 116 * DAY + 9 * 60 + 37
        changed = poison(self.raw, cut, 700)
        after = observe(changed)
        with self.assertRaisesRegex(AssertionError, rf"^nextClose\[{cut-1}\] differs$"):
            compare(self.baseline, after, self.raw, changed, cut, leak_next=True)

    def test_detect_current_volume_at_first_open_fill(self):
        first = self.baseline["ledger"][0]
        cut = first["entryIndex"]
        changed = [a.copy() for a in self.raw]
        changed[SWAPS.index(first["symbol"])][cut, 4] = 0.
        leaky_before = observe(self.raw, leak_volume=True)
        leaky_after = observe(changed, leak_volume=True)
        with self.assertRaisesRegex(AssertionError, r"^entries\[0\] differs$"):
            compare(leaky_before, leaky_after, self.raw, changed, cut)
        compare(self.baseline, observe(changed), self.raw, changed, cut)

    def test_random_future_preserves_decisions_bit_for_bit(self):
        first = self.baseline["ledger"][0]["entryIndex"]
        self.assertGreater(first, SPLIT * 5)
        self.assertTrue(np.any(self.baseline["signals"][SPLIT:first // 5 + 1, -2:]))
        self.assertIn(self.baseline["windows"][SPLIT], GRID)
        cuts = (SPLIT * 5, first, 99 * DAY + 12 * 60, 106 * DAY + 13 * 60 + 25, 116 * DAY + 9 * 60 + 37)
        for n, cut in enumerate(cuts):
            with self.subTest(cut=cut):
                changed = poison(self.raw, cut, 700 + 10 * n)
                for a, b in zip(self.raw, changed):
                    self.assertEqual(a[cut, 0], b[cut, 0])
                    self.assertNotEqual(a[cut, 3], b[cut, 3])
                after = observe(changed)
                if cut >= first:
                    self.assertTrue(list(entries(after["ledger"], cut)))
                compare(self.baseline, after, self.raw, changed, cut)
