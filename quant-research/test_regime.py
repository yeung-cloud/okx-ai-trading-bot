"""Offline checks. Run snapshot.py first to include public-data integration cases."""
from datetime import datetime
import json
import unittest

import numpy as np

from feed import ROOT, SWAPS
from regime import CALM, FREE_FALL, NAMES, NERVOUS, RANGING, UNKNOWN, classify, confirm
from snapshot import HOUR, checked_hours, clock, measure


class StateTests(unittest.TestCase):
    def test_three_observations_and_immediate_crash_freeze(self):
        samples = ([RANGING]*3 + [CALM]*2 + [FREE_FALL] + [NERVOUS]*3
                   + [FREE_FALL]*3 + [CALM, RANGING, CALM, CALM, CALM])
        states, locked = confirm(samples)
        self.assertEqual(states.tolist(), [UNKNOWN]*2 + [RANGING]*6 + [NERVOUS]*3
                         + [FREE_FALL]*5 + [CALM])
        self.assertEqual(locked.tolist(), [True]*2 + [False]*3 + [True]*3
                         + [False] + [True]*7 + [False])

    def test_missing_history_resets_confirmation(self):
        tags, blocked = confirm([CALM]*3 + [UNKNOWN] + [CALM]*3)
        self.assertEqual(tags.tolist(), [UNKNOWN, UNKNOWN, CALM, UNKNOWN, UNKNOWN, UNKNOWN, CALM])
        self.assertEqual(blocked.tolist(), [True, True, False, True, True, True, False])

    def test_outdated_or_inconsistent_clock(self):
        clock(HOUR, HOUR+1, HOUR+5001, 5000)
        for server, local, elapsed in [(HOUR, HOUR+5001, 3), (HOUR, HOUR, 5001),
                                        (HOUR, HOUR-1, 0), (2*HOUR, 2*HOUR, 0)]:
            with self.assertRaises(ValueError):
                clock(HOUR, server, local, elapsed)


class PublicSampleTests(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        path = ROOT / 'current.json'
        if not path.exists():
            raise unittest.SkipTest('run snapshot.py to obtain the public sample')
        report = json.loads(path.read_text())
        if report['status'] != 'OBSERVATION' or report['ordersEnabled']:
            raise AssertionError('snapshot not verified')
        cls.cutoff = int(datetime.fromisoformat(report['cutoff']).timestamp()*1000)
        cls.markets = report['markets']
        if [m['symbol'] for m in cls.markets] != list(SWAPS):
            raise AssertionError('missing markets')

    def test_independent_scalar_reference(self):
        for market in self.markets:
            bars = market['closedRows']
            close = [float(x[4]) for x in bars]
            amplitude = [(float(x[2])-float(x[3]))/float(x[4]) for x in bars]
            history = []
            state = UNKNOWN
            for i in range(86, len(bars)+1):
                recent = close[i-13:i]
                ret = recent[-1]/recent[-7]-1
                ratio = (sum(amplitude[i-14:i])/14)/(sum(amplitude[i-86:i-14])/72)
                moves = sum(abs(b-a) for a,b in zip(recent,recent[1:]))
                efficiency = abs(recent[-1]-recent[0])/moves if moves else 0
                candidate = (FREE_FALL if ret<=-.04 else NERVOUS if ratio>=1.5 else
                             RANGING if efficiency<.35 else CALM)
                history.append(candidate)
                if history[-3:]==[candidate]*3:
                    state=candidate
            self.assertAlmostEqual(market['return6h'],ret)
            self.assertAlmostEqual(market['efficiency12h'],efficiency)
            self.assertAlmostEqual(market['amplitudeRatio'],ratio)
            self.assertEqual(market['candidate'],NAMES[candidate])
            self.assertEqual(market['confirmed'],NAMES[state])
            self.assertEqual(market['blockedByRegime'],
                             state in (UNKNOWN,FREE_FALL) or FREE_FALL in history[-3:])

    def test_no_lookahead_at_every_hour(self):
        for m in self.markets:
            _, data = checked_hours(m['closedRows'],self.cutoff)
            full = classify(data)
            for i in range(86, len(data)):
                # Observe the decision without access to row i or any future bar.
                unseen=np.vstack([data[:i],np.full((1,5), np.nan)])
                partial=classify(unseen)
                np.testing.assert_allclose([a[i] for a in full], [a[-1] for a in partial],
                                           rtol=0,atol=0)

    def test_missing_duplicate_stale_unconfirmed(self):
        rows=self.markets[0]['closedRows']
        for invalid in [rows[:-1],rows[1:]+rows[-1:],rows[:40]+rows[41:],
                        rows[:-1]+[rows[-1][:-1]+['0']], rows[-87:]]:
            with self.assertRaises(ValueError):
                checked_hours(invalid,self.cutoff)

    def test_open_prices_never_used(self):
        for m in self.markets:
            forming = [str(self.cutoff)]+[None]*7+['0']
            rows = m['closedRows'][-299:]
            result = measure(m['symbol'],[forming]+rows[::-1],self.cutoff)
            self.assertEqual(measure(m['symbol'],rows,self.cutoff), result)


if __name__ == '__main__':
    unittest.main()
