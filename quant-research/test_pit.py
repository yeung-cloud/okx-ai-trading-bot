"""Synthetic tests only. No local market cache or network required."""
from pathlib import Path
import unittest

import numpy as np

from backtest import Market, replay
from regime import CALM, Features
from risk import load_config


class OpeningFillTests(unittest.TestCase):
    def simulate(self, sub, *, index=1, previous=10., current=10., timeout_volume=10., gap=False):
        # Same fixed candidate, costs, prices and 60-minute time stop in both execution grids.
        n = 16
        bars = np.tile([100., 100.2, 99.8, 100., 10.], (n * sub, 1))
        if index:
            bars[index * sub - 1, 4] = previous
        bars[index * sub, 4] = current
        bars[(index + 12) * sub, 4] = timeout_volume
        if gap:
            bars[index * sub + 1, :4] = 98.
            bars[index * sub + 1, 4] = timeout_volume
        five = bars[::sub].copy()
        feature = Features(five, np.full(n, CALM), np.zeros(n, bool), np.ones(n), np.ones(n))
        market = Market("SYNTH", feature, {}, np.zeros(n), bars, .001, .01, {}, .0001)
        cfg = load_config(Path(__file__).with_name("fund-config.json"))
        return replay([market], cfg, np.ones(n), 0, 0, n, (np.array([index]), [np.ones(n)]))

    def test_entry_invariant_to_current_volume(self):
        for sub in (1, 5):
            with self.subTest(execution_minutes=5 // sub):
                base = self.simulate(sub)
                self.assertEqual([sub], [row['entryIndex'] for row in base['ledger']])
                self.assertEqual(base['ledger'], self.simulate(sub, current=0.)['ledger'])

    def test_previous_execution_bar_supplies_liquidity(self):
        for sub in (1, 5):
            with self.subTest(execution_minutes=5 // sub):
                result = self.simulate(sub, previous=0.)
                self.assertEqual([], result['ledger'])
                self.assertEqual({'noTradeVolume': 1}, result['rejectReasons'])

    def test_first_bar_does_not_wrap_around_to_last(self):
        self.assertEqual([], self.simulate(5, index=0)['ledger'])

    def test_timeout_at_open_does_not_read_that_bars_volume(self):
        base = self.simulate(5)
        self.assertEqual('timeout', base['ledger'][0]['reason'])
        self.assertEqual(base['ledger'], self.simulate(5, timeout_volume=0.)['ledger'])

    def test_stop_gapping_through_open_does_not_use_future_volume(self):
        base = self.simulate(5, gap=True)
        self.assertEqual('stop', base['ledger'][0]['reason'])
        self.assertEqual(base['ledger'], self.simulate(5, gap=True, timeout_volume=0.)['ledger'])
