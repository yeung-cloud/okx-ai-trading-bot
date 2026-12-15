"""Regression checks use real archived observations and immutable reports."""
import copy
import csv
import json
from pathlib import Path
from tempfile import TemporaryDirectory
import unittest
from unittest.mock import patch
import numpy as np

import observe
import rolling
import replay_v7 as v7
from pace import scan, walk, threshold
from audit_activity import frequency


class TestActivity(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.seed = observe.load_seed()
        cls.report = json.loads((rolling.BASE/'results/report.json').read_text())
        with (rolling.BASE/'results/recent.csv').open() as f:
            cls.recent = list(csv.DictReader(f))
        cls.rules = json.loads((v7.HOME/'instruments.json').read_text())
        cls.days = v7.day_ids(observe.ORIGIN,len(cls.seed[0])//5)

    def prepare(self, arrays):
        mkts = [v7.Market.build(s,v7.aggregate(a,5),a,self.rules[s],{})
                for s,a in zip(v7.SWAPS,arrays,strict=True)]
        pools = [scan(m,self.days) for m in mkts]
        ix = (observe.FIRST-observe.ORIGIN)//v7.STEP
        old = walk(pools,[(0,ix,len(self.days))],8)[0]
        current,_ = rolling.signals(mkts,self.days)
        return mkts,old,current

    def test_current_bar_cannot_change_its_signal(self):
        _,old,new = self.prepare(self.seed)
        for design,signals in enumerate((old,new),1):
            self.assertGreater(len(signals[0]),0)
            i = int(signals[0][-1])
            future = [np.concatenate([a[:5*i],a[5*i:][::-1]]) for a in self.seed]
            alt = self.prepare(future)[design]
            for a,b in zip(signals[1],alt[1]):
                np.testing.assert_array_equal(a[:i+1],b[:i+1])

    def test_no_overnight_or_crash(self):
        mkts,old,new = self.prepare(self.seed)
        for idx,sides in (old,new):
            self.assertTrue(((idx%96>0)&(idx%96<84)).all())
            self.assertTrue((self.days[idx]==self.days[idx+12]).all())
            for market,side in zip(mkts,sides):
                self.assertFalse(np.any(side[market.feature.blocked]))
                self.assertTrue((np.count_nonzero(side.reshape(-1,96),axis=1)<=1).all())

    def test_previous_84_completed_blocks_only(self):
        mkts,_,_ = self.prepare(self.seed)
        p = rolling.cost_adjusted(mkts[0],scan(mkts[0],self.days))
        _,levels = rolling.timed(p)
        for i,actual in enumerate(levels,84):
            peaks = [max(p.strength[k*96:(k+1)*96]) for k in range(i-84,i)]
            self.assertEqual(actual,sorted(peaks,reverse=True)[5])
        with self.assertRaises(ValueError):
            threshold(p,0,95,8)
        with self.assertRaises(ValueError):
            rolling.timed(p,0)

    def test_cap_does_not_change_or_increase_config(self):
        original = copy.deepcopy(v7.CFG)
        reduced = v7.capped(original)
        self.assertEqual(original,v7.CFG)
        self.assertLessEqual(reduced['trade']['percent'],.05)
        original['trade'] = dict(percent=.01,amount=.1)
        self.assertEqual(v7.capped(original)['trade'],original['trade'])
        for k in ('capital','daily','drawdown','minLeverage','maxLeverage'):
            self.assertEqual(original[k],reduced[k])

    def test_activity_is_not_inferred_from_config(self):
        part = copy.deepcopy(self.report['metrics'][0])
        with (rolling.BASE/'results/rolling.csv').open() as f:
            rows = list(csv.DictReader(f))
        frequency(rows,part)
        part['longestQuietDays'] += 1
        with self.assertRaises(ValueError):
            frequency(rows,part)

    def test_latest_incomplete_trade_not_booked(self):
        self.assertTrue(self.recent)
        ts = v7.utc(self.recent[0]['entry'])
        i = (ts-observe.ORIGIN)//observe.MINUTE
        result = observe.inspect([s[:i] for s in self.seed],ts)
        self.assertEqual(result['closedEstimates'],[])
        seen = {r['symbol']:r['candidate'] for r in result['latest']}
        self.assertEqual(seen[self.recent[0]['symbol']],self.recent[0]['side'].upper())
        after = observe.inspect([s[:i+65] for s in self.seed],ts+65*observe.MINUTE)
        self.assertAlmostEqual(after['closedEstimates'][0]['net'],float(self.recent[0]['net']))

    def test_restart_and_archived_replay_agree(self):
        with TemporaryDirectory() as temp:
            status = Path(temp)/'status.json'
            for _ in range(2):
                result = observe.inspect(self.seed,observe.FORWARD)
                observe.publish(status,result)
                stored = json.loads(status.read_text())
                self.assertFalse(stored['ordersEnabled'])
                self.assertEqual(len(stored['closedEstimates']),len(self.recent))
                for entry,expected in zip(stored['closedEstimates'],self.recent,strict=True):
                    self.assertEqual(entry['entry'],expected['entry'])
                    self.assertEqual(entry['exit'],expected['exit'])
                    self.assertAlmostEqual(entry['net'],float(expected['net']))

    def test_stale_and_boundary_crossing_fail_closed(self):
        with self.assertRaises(ValueError):
            observe.inspect([a[:-1] for a in self.seed],observe.FORWARD)
        with TemporaryDirectory() as temp, patch.object(observe,'exchange_time',
                side_effect=[observe.FORWARD,observe.FORWARD+v7.STEP]):
            with self.assertRaises(ValueError):
                observe.once(self.seed,Path(temp))
            self.assertFalse((Path(temp)/'status.json').exists())

    def test_coverage_cannot_unlock_research(self):
        for root in (v7.BASE,rolling.BASE):
            report = json.loads((root/'results/report.json').read_text())
            self.assertFalse(report['ordersEnabled'])
            self.assertEqual(report['status'],'BLOCKED')
            self.assertEqual(v7.reasons(report['metrics']),report['reasons'])
            main = report['metrics'][0]
            self.assertGreaterEqual(main['activeMonths'],48)
            self.assertGreaterEqual(main['strategy']['trades'],500)
            self.assertLessEqual(main['longestQuietDays'],31)
