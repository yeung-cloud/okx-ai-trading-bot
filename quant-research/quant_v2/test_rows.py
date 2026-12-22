"""Synthetic, isolated tests. No archives, credentials or remote clients."""
import unittest

import numpy as np

from quant_v2.rows import Funding, outcome, prior_context, signal_count, check_pair, split


ORIGIN = 1630454400000
MINUTE = 60000


def sample():
    bars = np.tile([100., 102., 98., 100., 3.], (190, 1))
    bars[79, 4] = 6.
    bars[95, 0], bars[110, 0] = 101., 99.5
    locked = dict(symbol="BTC-USDT-SWAP", entryIndex="80", entry="2021-09-01T01:20:00+00:00",
                  regime="trend", baseline="long", move15="1", move30="-1", move60="0",
                  A=dict(side="long", ready=True, evaluated=True))
    ledger = dict(symbol=locked["symbol"], regime="trend", entry=locked["entry"], entryIndex=80,
                  side="long", originalSide="long", nervous=False)
    return bars, locked, ledger


class OpportunityTests(unittest.TestCase):
    def test_horizons_are_raw_open_to_open_returns_including_flat_zero(self):
        bars, locked, _ = sample()
        result = outcome(bars, 80, locked, Funding({}, 0, len(bars), ()))
        self.assertAlmostEqual(result["return15Bps"], 100.)
        self.assertAlmostEqual(result["return30Bps"], -50.)
        self.assertEqual(result["return60Bps"], 0.)
        self.assertEqual(result["fundingStatus"], "NO_SETTLEMENT")
        self.assertEqual(result["funding60Bps"], 0.)
        locked["baseline"] = "short"
        self.assertEqual(result, outcome(bars, 80, locked, Funding({}, 0, len(bars), ())))

    def test_missing_end_volume_does_not_discard_other_windows_or_turn_into_flat(self):
        bars, locked, _ = sample()
        bars[110, 4] = 0
        locked["move30"] = ""
        result = outcome(bars, 80, locked, Funding({}, 0, len(bars), ()))
        self.assertIsNone(result["return30Bps"])
        self.assertIsNone(result["funding30Bps"])
        self.assertAlmostEqual(result["return15Bps"], 100.)
        self.assertEqual(result["return60Bps"], 0.)

    def test_gap_recent_missing_or_unpriced_settlement_never_imputed(self):
        bars, locked, _ = sample()
        for coverage, reason in ((Funding({}, 0, 80, ()), "NO_ARCHIVE"),
                                 (Funding({}, 0, 190, ((75, 120),)), "ARCHIVE_GAP")):
            result = outcome(bars, 80, locked, coverage)
            self.assertEqual(result["fundingStatus"], reason)
            self.assertIsNone(result["funding15Bps"])
            self.assertIsNone(result["funding60Bps"])
            self.assertAlmostEqual(result["return30Bps"], -50.)

    def test_signed_long_debits_use_settlement_price_and_exclude_opening_instant(self):
        bars, locked, _ = sample()
        funding = Funding({80: .09, 95: .001, 110: -.002, 141: .1}, 0, 190, ())
        result = outcome(bars, 80, locked, funding)
        self.assertEqual(result["fundingStatus"], "OBSERVED")
        self.assertAlmostEqual(result["funding15Bps"], 10.1)
        self.assertAlmostEqual(result["funding30Bps"], -9.8)
        self.assertAlmostEqual(result["funding60Bps"], -9.8)

    def test_funding_coverage_is_checked_separately_at_each_endpoint(self):
        bars, locked, _ = sample()
        bars[113, 4] = 0
        for coverage in (Funding({95: .001}, 0, 111, ()),
                         Funding({95: .001}, 0, 190, ((110, 120),)),
                         Funding({95: .001, 113: .01}, 0, 190, ())):
            with self.subTest(coverage=coverage):
                result = outcome(bars, 80, locked, coverage)
                self.assertAlmostEqual(result["funding15Bps"], 10.1)
                self.assertAlmostEqual(result["funding30Bps"], 10.1)
                self.assertIsNone(result["funding60Bps"])

    def test_nonfinite_entry_or_unpriced_settlement_cannot_create_a_number(self):
        bars, locked, _ = sample()
        bars[82, 0] = float("inf")
        funding = Funding({82: .001}, 0, 190, ())
        result = outcome(bars, 80, locked, funding)
        self.assertIsNone(result["funding15Bps"])
        bars[80, 4] = float("inf")
        with self.assertRaises(ValueError):
            outcome(bars, 80, locked, funding)

    def test_rejects_wrong_sign_missing_entry_and_short_history(self):
        bars, locked, _ = sample()
        funding = Funding({}, 0, 190, ())
        with self.assertRaisesRegex(ValueError, "label"):
            outcome(bars, 80, dict(locked, move30="1"), funding)
        with self.assertRaises(ValueError):
            outcome(bars[:130], 80, locked, funding)
        bars[80, 4] = 0
        with self.assertRaises(ValueError):
            outcome(bars, 80, locked, funding)

    def test_prior_features_ignore_future_and_preserve_unknown_depth(self):
        bars, _, _ = sample()
        before = prior_context(bars, 80, .01, True, 2)
        self.assertEqual(before["featureStatus"], "OK")
        self.assertEqual(before["features"]["rvol"], 2.)
        self.assertTrue(before["extremeVolatility"])
        self.assertTrue(before["simultaneousSignal"])
        self.assertIsNone(before["lowLiquidity"])
        self.assertFalse(before["lowLiquidityProxy"])
        bars[80:, :] = 123456
        self.assertEqual(before, prior_context(bars, 80, .01, True, 2))
        bars[60, 4] = 0
        missing = prior_context(bars, 80, .01, False, 1)
        self.assertEqual(missing["featureStatus"], "ZERO_VOLUME")
        self.assertIsNone(missing["features"])
        self.assertTrue(missing["lowLiquidityProxy"])
        self.assertFalse(missing["simultaneousSignal"])

    def test_signal_count_selects_the_frozen_daily_gate_before_market_competition(self):
        early, late = [[1], [-1]], [[0], [-1]]
        self.assertEqual(signal_count(early, late, 0, 4, 0, 1, (5, 10)), 2)
        self.assertEqual(signal_count(early, late, 0, 5, 1, -1, (5, 10)), 1)
        with self.assertRaises(ValueError):
            signal_count(early, late, 0, 5, 0, 1, (5, 10))
        with self.assertRaises(ValueError):
            signal_count(early, late, 0, 10, 1, -1, (5, 10))

    def test_joint_key_clock_direction_and_regime_must_match(self):
        _, locked, ledger = sample()
        self.assertEqual(check_pair(locked, ledger, ORIGIN, 79), 80)
        for change in (dict(symbol="ETH-USDT-SWAP"), dict(side="short"), dict(entryIndex=81),
                       dict(originalSide="short"), dict(regime="breakout"), dict(entry="not-clock")):
            with self.subTest(change=change), self.assertRaises(ValueError):
                check_pair(locked, dict(ledger, **change), ORIGIN, 79)
        with self.assertRaises(ValueError):
            check_pair(locked, ledger, ORIGIN, 80)
        with self.assertRaises(ValueError):
            check_pair(dict(locked, A=dict(side="short", ready=True, evaluated=True)), ledger, ORIGIN, 79)

    def test_windows_are_disjoint_and_end_exclusive(self):
        windows = {"training": (10, 16), "validation": (16, 20), "outOfSample": (20, 30), "recent": (30, 40)}
        self.assertEqual([split(i, windows) for i in (10, 16, 20, 30)], list(windows))
        with self.assertRaises(ValueError):
            split(40, windows)
        with self.assertRaises(ValueError):
            split(17, dict(windows, training=(10, 19)))
