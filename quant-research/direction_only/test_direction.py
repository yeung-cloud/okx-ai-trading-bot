"""Direction-only regression tests. Archived prices, no service or account access."""
import csv
import json
import unittest
import numpy as np
from decide import HOME,V10,e,MINUTE,DAY,TREND,RANGE,POLICY,capped,decide
from guarded import guarded
from book import replay
import watch_direction as monitor


class DirectionTests(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.seed = monitor.archive()
        cls.markets,cls.days,cls.last = monitor.window(cls.seed,monitor.observe.FORWARD)
        cls.p,cls.a,cls.b,cls.variants,cls.history = decide(cls.markets,cls.days,monitor.ORIGIN,cls.last)
        cls.variants['guarded'] = guarded(cls.p,cls.variants)
        with (HOME/'guarded/pairs_recent.csv').open() as f:
            cls.pairs = list(csv.DictReader(f))

    def test_never_suppress_or_add(self):
        for variant in self.variants.values():
            for p,s,d in zip(self.p,self.a,variant,strict=True):
                np.testing.assert_array_equal(np.abs(d),np.abs(s))
                allowed = np.isin(p.regime,[TREND,RANGE])
                np.testing.assert_array_equal(s[~allowed],d[~allowed])

    def test_fixed_clock_and_sides(self):
        with (V10/'results/recent.csv').open() as f:
            original = list(csv.DictReader(f))
        for row,prior in zip(self.pairs,original,strict=True):
            self.assertEqual((row['symbol'],row['entry'],row['baseline']),
                             (prior['symbol'],prior['entry'],prior['side']))
            i = (e.utc(row['entry'])-monitor.ORIGIN)//MINUTE
            k = e.SWAPS.index(row['symbol'])
            for key,sides in self.variants.items():
                self.assertEqual(sides[k][i],1 if row[key]=='long' else -1)

    def test_future_prices_cannot_change_current_direction(self):
        for label in ['trend','range']:
            row = next(r for r in self.pairs if r['regime']==label and r['walk']!=r['baseline'])
            cutoff = e.utc(row['entry'])
            i = (cutoff-monitor.ORIGIN)//MINUTE
            m,days,n = monitor.window([s[:i] for s in self.seed],cutoff)
            pools,_,_,variants,_ = decide(m,days,monitor.ORIGIN,n)
            variants['guarded'] = guarded(pools,variants)
            for key,sides in variants.items():
                for x,y in zip(sides,self.variants[key],strict=True):
                    np.testing.assert_array_equal(x[:i+1],y[:i+1])

    def test_training_purge_and_fallback(self):
        self.assertTrue(any('weights' in r for r in self.history))
        self.assertTrue(any('weights' not in r for r in self.history))
        for r in self.history:
            if r['lastLabelMinute'] is not None:
                self.assertLess(r['lastLabelMinute'],r['testMinute'])
            self.assertEqual('weights' in r,r['labelCount']>=POLICY['minLabels'])

    def test_reject_deletion_and_unrelated_flip(self):
        left = (monitor.FIRST-monitor.ORIGIN)//MINUTE
        for field in ('trend','transition'):
            row = next(r for r in self.pairs if r['regime']==field)
            i = (e.utc(row['entry'])-monitor.ORIGIN)//MINUTE
            k = e.SWAPS.index(row['symbol'])
            sides = [v.copy() for v in self.a]
            sides[k][i] *= 0 if field=='trend' else -1
            with self.assertRaises(ValueError):
                replay(self.markets,self.days,self.p,self.a,self.b,sides,capped(e.CFG),
                       monitor.ORIGIN,left,self.last)

    def test_monitor_replay_agrees(self):
        result = monitor.inspect(self.seed,monitor.observe.FORWARD)
        self.assertFalse(result['ordersEnabled'])
        with (HOME/'results/recent.csv').open() as f:
            expected = list(csv.DictReader(f))
        for x,y in zip(result['closedEstimates'],expected,strict=True):
            self.assertEqual((x['entry'],x['side'],x['exit']),(y['entry'],y['side'],y['exit']))
            self.assertAlmostEqual(x['net'],float(y['net']))

    def test_missing_minute_fails(self):
        with self.assertRaises(ValueError):
            monitor.window([self.seed[0][:-1],self.seed[1]],monitor.observe.FORWARD)

    def test_original_guards_preserved(self):
        original = json.loads((V10/'results/report.json').read_text())
        for folder in ('results','guarded'):
            study = json.loads((HOME/folder/'report.json').read_text())
            self.assertFalse(study['ordersEnabled'])
            self.assertEqual(study['status'],'BLOCKED')
            self.assertEqual(original['config'],study['config'])
            for part in study['metrics']:
                self.assertEqual(part['daysAbove'],0)
                self.assertFalse(set(part['flips'])-{'trend','range'})
