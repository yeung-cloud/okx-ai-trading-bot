"""Synthetic tests only. No local market cache or network required."""
from dataclasses import FrozenInstanceError, replace
from datetime import datetime, timedelta, timezone
import json
from pathlib import Path
import unittest

import numpy as np

from backtest import Market, candidate_indices, day_ids, replay
from exam import HOME, START, periods
from feed import SWAPS
from pit import Candle, Event, PointInTimeView, ReplayClock
from pit.canary import assert_same_prefix
from regime import CALM, Features, aggregate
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


class SyntheticReplayTests(unittest.TestCase):
    @staticmethod
    def minutes(seed, price, n):
        # Same 122-day synthetic path as the audit, no historical cache.
        rng = np.random.default_rng(seed)
        close = price * np.exp(np.cumsum(rng.normal(0, .0011, n)))
        opening = np.r_[price, close[:-1]]
        high = np.maximum(opening, close) * (1 + rng.uniform(0, .001, n))
        low = np.minimum(opening, close) * (1 - rng.uniform(0, .001, n))
        return np.column_stack((opening, high, low, close, rng.lognormal(3, 1, n)))

    def test_rebuilding_signals_after_entry_volume_mutation_preserves_ledger(self):
        _, left, right = next(periods())
        days = day_ids(START, right)
        cfg = load_config(HOME / 'fund-config.json')
        rules = json.loads((HOME / 'instruments.json').read_text())
        raw = [self.minutes(100, 23000., right * 5), self.minutes(101, 1600., right * 5)]

        def simulate():
            markets = [Market.build(s, aggregate(rows, 5), rows, rules[s], {})
                       for s, rows in zip(SWAPS, raw)]
            candidates = candidate_indices(markets, np.full(right, 12), days)
            return replay(markets, cfg, days, START, left, right, candidates)['ledger']

        baseline = simulate()
        self.assertTrue(baseline)
        first = baseline[0]
        self.assertEqual("2021-12-01T01:15:00+00:00", first['entry'])
        raw[SWAPS.index(first['symbol'])][first['entryIndex'], 4] = 0.
        self.assertEqual(baseline, simulate())


class PointInTimeTests(unittest.TestCase):
    def setUp(self):
        self.open = datetime(2025, 1, 1, 12, tzinfo=timezone.utc)
        self.minute = timedelta(minutes=1)
        self.close = self.open + self.minute
        self.bar = Candle(self.open, self.minute, 100., 102., 99., 101., 10.)

    def test_only_complete_confirmed_bars_at_or_before_close(self):
        source = [replace(self.bar, open_time=self.close),
                  replace(self.bar, bar_width=5 * self.minute),
                  replace(self.bar, confirmed=False), self.bar]
        before = PointInTimeView(self.close - timedelta(microseconds=1), source)
        self.assertEqual((), before.closed)
        at = PointInTimeView(self.close, source)
        source.clear()
        self.assertEqual((self.bar,), at.closed)
        with self.assertRaises(FrozenInstanceError):
            at.closed[0].close = 0.
        with self.assertRaises(FrozenInstanceError):
            at.as_of = self.open

    def test_strict_events_deep_copy_and_chronological_order(self):
        payload = {'nested': [{'score': 3}]}
        first = Event(self.open, payload)
        second = Event(self.close - timedelta(microseconds=1), {'score': 4})
        events = [Event(self.close, {}), second, first, Event(self.close + self.minute, {})]
        view = PointInTimeView(self.close, events=events)
        events.clear()
        payload['nested'][0]['score'] = 777
        self.assertEqual([self.open, second.visible_at], [e.visible_at for e in view.events])
        nested = view.events[0].payload['nested']
        self.assertEqual(3, nested[0]['score'])
        with self.assertRaises(TypeError):
            nested[0]['score'] = 12
        with self.assertRaises(TypeError):
            nested[0] = {}

    def test_replay_clock_freezes_offset_and_never_rewinds(self):
        clock = ReplayClock(datetime.fromisoformat("2025-01-01T20:00:00+08:00"))
        frozen = PointInTimeView(clock.now(), [self.bar])
        clock.advance_to(self.close)
        self.assertEqual(self.open, frozen.as_of)
        self.assertEqual((), frozen.closed)
        self.assertEqual((self.bar,), PointInTimeView(clock.now(), [self.bar]).closed)
        with self.assertRaises(ValueError):
            clock.advance_to(self.open)

    def test_reject_ambiguous_time_and_nonpositive_period(self):
        naive = self.open.replace(tzinfo=None)
        with self.assertRaises(ValueError):
            PointInTimeView(naive)
        with self.assertRaises(ValueError):
            Event(naive, {})
        with self.assertRaises(ValueError):
            replace(self.bar, open_time=naive)
        with self.assertRaises(ValueError):
            replace(self.bar, bar_width=timedelta(0))

    def test_future_mutation_preserves_the_visible_prefix(self):
        baseline = PointInTimeView(self.close, [self.bar, replace(self.bar, open_time=self.close)])
        poisoned = PointInTimeView(self.close, [self.bar, replace(self.bar, open_time=self.close, close=99.)])
        assert_same_prefix(baseline, poisoned)
        with self.assertRaisesRegex(AssertionError, r'closed\[0\]'):
            assert_same_prefix(baseline, PointInTimeView(self.close, [replace(self.bar, close=99.)]))
        with self.assertRaisesRegex(AssertionError, r'events\[0\]'):
            assert_same_prefix(baseline, PointInTimeView(self.close, [self.bar], [Event(self.open, {})]))
