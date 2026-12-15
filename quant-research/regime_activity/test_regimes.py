"""No broker, private key or remote service. All price paths are archived minutes."""
import csv
import copy
import json
import unittest
from pathlib import Path
from tempfile import TemporaryDirectory

import numpy as np
from routing import signals, coverage, ROUTES, NAMES, LOOKBACK, BLOCK, RANK, budget, engine as e
from regime import CALM, RANGING, NERVOUS, FREE_FALL
from study_v9 import BASE
import observe
from watch import inspect


class RoutingTests(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.arrays = observe.load_seed()
        cls.markets,cls.days,_ = observe.window(cls.arrays,observe.FORWARD)
        cls.signal,cls.details = signals(cls.markets,cls.days)
        cls.report = json.loads((BASE/'results/report.json').read_text())
        with (BASE/'results/recent.csv').open() as f:
            cls.recent = list(csv.DictReader(f))

    def test_routes_by_state_and_protective_rules(self):
        self.assertEqual(len(set(ROUTES.values())),4)
        observed = set()
        for market,side in zip(self.markets,self.signal[1]):
            f = market.feature
            self.assertFalse(np.any(side[f.blocked | (f.regime==FREE_FALL)]))
            self.assertTrue((np.count_nonzero(side.reshape(-1,96),axis=1)<=1).all())
            for i in np.flatnonzero(side):
                tag = f.regime[i]
                observed.add(tag)
                self.assertIn(tag,(CALM,RANGING,NERVOUS))
                self.assertTrue(0<i%96<84)
                self.assertEqual(self.days[i],self.days[i+12])
                if tag==CALM:
                    self.assertEqual(side[i],f.trend[i])
                if tag==RANGING:
                    self.assertGreater(side[i]*(market.mean[i]-f.candles[i-1,3]),0)
                if tag==NERVOUS:
                    prev = f.candles[i-13:i-1]
                    high,low,close = f.candles[i-1,1:4]
                    if side[i]>0:
                        self.assertTrue(low<min(prev[:,2])<close)
                    else:
                        self.assertTrue(high>max(prev[:,1])>close)
        self.assertEqual(observed,{CALM,RANGING,NERVOUS})

    def test_cutoffs_do_not_mix_states(self):
        for m,d in zip(self.markets,self.details):
            for tag,percent in RANK.items():
                for i in range(LOOKBACK,len(self.days)//BLOCK,7):
                    sample = []
                    for j in range(i-LOOKBACK,i):
                        span = slice(j*BLOCK,(j+1)*BLOCK)
                        valid = (m.feature.regime[span]==tag) & d['valid'][span]
                        if valid.any():
                            sample.append(max(d['score'][span][valid]))
                    want = sorted(sample)[int(percent*(len(sample)-1))] if len(sample)>=6 else 0.
                    self.assertEqual(d['history'][NAMES[tag]][i],want)

    def test_no_lookahead_at_each_state(self):
        for state in ('calm','ranging','nervous'):
            trade = next(r for r in self.recent if r['regime']==state)
            cut = e.utc(trade['entry'])
            n = (cut-observe.ORIGIN)//60000
            result = inspect([s[:n] for s in self.arrays],cut)
            event = next(r for r in result['latest'] if r['symbol']==trade['symbol'])
            self.assertEqual(event['regime'],state)
            self.assertEqual(event['candidate'],trade['side'].upper())
            self.assertTrue(all(r['entry']<trade['entry'] for r in result['closedEstimates']))
            markets,days,i = observe.window([s[:n] for s in self.arrays],cut)
            _,details = signals(markets,days)
            for a,b in zip(coverage(markets,days,details)[1],
                           coverage(self.markets,self.days,self.details)[1]):
                np.testing.assert_array_equal(a[:i+1],b[:i+1])

    def test_recent_ledger_matches_monitor_and_restarts(self):
        with TemporaryDirectory() as tmp:
            path = Path(tmp)/'status.json'
            for _ in range(2):
                observe.publish(path,inspect(self.arrays,observe.FORWARD))
                status = json.loads(path.read_text())
                self.assertFalse(status['ordersEnabled'])
                self.assertEqual(len(status['closedEstimates']),len(self.recent))
                for x,y in zip(status['closedEstimates'],self.recent,strict=True):
                    self.assertEqual((x['entry'],x['exit']),(y['entry'],y['exit']))
                    self.assertAlmostEqual(x['net'],float(y['net']))

    def test_budgets_never_increase(self):
        old = copy.deepcopy(e.CFG)
        self.assertEqual(budget(old)['trade']['percent'],.01)
        self.assertEqual(old,e.CFG)
        old['trade'] = dict(percent=.005,amount=.02)
        self.assertEqual(budget(old),old)
        with self.assertRaises(ValueError):
            budget(e.CFG,.06)

    def test_missing_minute_fails_closed(self):
        with self.assertRaises(ValueError):
            inspect([self.arrays[0][:-1],self.arrays[1]],observe.FORWARD)

    def test_no_empty_week_and_no_unlock(self):
        main = self.report['metrics'][0]
        self.assertEqual(len(main['weeks']),260)
        self.assertGreater(min(main['weeks']),0)
        self.assertEqual(main['activeMonths'],60)
        self.assertGreater(main['strategy']['trades'],2*1826)
        self.assertEqual(self.report['status'],'BLOCKED')
        self.assertFalse(self.report['ordersEnabled'])
        self.assertGreater(main['overdue'],0)
        self.assertTrue(any('超时' in r for r in self.report['reasons']))
