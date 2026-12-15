"""Regression checks with actual archived OKX candles."""
import copy
import json
import unittest

import numpy as np

from research_v4 import (BASE, SWAPS, SPOTS, HOME, Market, EARLY, LAST, read, utc,
                         signals, aggregate, day_ids, select, reasons)
from ny_window import candidates, session, FOLDER
from audit_edge import training, verify_portfolio
from direction import FOLDER as DIRECTION, assign, confirmation
from regime import CALM


class EdgeTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.rules = json.loads((HOME/'instruments.json').read_text())
        cls.data = [read(s,'1m',EARLY,LAST,BASE/'raw')[0] for s in SWAPS+SPOTS]
        cls.days = day_ids(EARLY, len(cls.data[0])//5)

    def features(self, data):
        markets = [Market.build(sym, aggregate(data[k],5), None, self.rules[sym], {})
                   for k,sym in enumerate(SWAPS)]
        old = signals(markets, [aggregate(s,5) for s in data[2:]], self.days)
        new = candidates(EARLY, markets, [s[:,[0,3]] for s in data[2:]], self.days)
        third = confirmation(markets, [aggregate(s,5) for s in data[2:]], self.days)
        directional = assign(markets,third)
        return {**old,**new,**directional}, markets

    def test_no_future(self):
        baseline, markets = self.features(self.data)
        for key, (idx, sides) in baseline.items():
            for m, side in zip(markets,sides):
                self.assertFalse(np.any(side[m.feature.blocked]))
                self.assertTrue(np.all(np.count_nonzero(side.reshape(-1,96),axis=1)<=1))
            for i in idx[:1]:
                changed = [np.concatenate([a[:i*5],a[i*5:][::-1]]) for a in self.data]
                other,_ = self.features(changed)
                for x,y in zip(sides,other[key][1]):
                    np.testing.assert_array_equal(x[:i+1],y[:i+1])

    def test_session_dst(self):
        for date, hour in [('2023-03-10',13),('2023-03-13',12),('2023-11-06',13)]:
            self.assertEqual(np.flatnonzero(session(utc(date),288)).tolist(),[hour*12+7])
        self.assertFalse(session(utc('2023-03-12'),288).any())

    def test_missing_or_underpowered_never_qualifies(self):
        scores = dict(basis=dict(trades=7,score=1), shock=dict(unscorable='missing exit'),
                      cascade=dict(trades=10,score=0))
        self.assertEqual(select(scores),'cash')
        scores['basis']['trades'] = 8
        self.assertEqual(select(scores),'basis')

    def test_decisions_and_rejections(self):
        for folder in (BASE,FOLDER,DIRECTION):
            lock = json.loads((folder/'freeze.json').read_text())
            report = json.loads((folder/'results/report.json').read_text())
            self.assertEqual(training(lock),report['choices'])
            self.assertFalse(report['ordersEnabled'])
            self.assertEqual(report['status'],'BLOCKED')
            rolling = report['metrics'][0]
            bad = copy.deepcopy(rolling)
            bad['strategy']['trades'] += 1
            with self.assertRaises(ValueError):
                verify_portfolio(1000,bad,folder/'results/rolling.csv',report['choices'])
            self.assertTrue(set(reasons([rolling])) <= set(report['reasons']))

    def test_direction_confirmation(self):
        data = self.data
        markets = [Market.build(sym,aggregate(data[k],5),None,self.rules[sym],{})
                   for k,sym in enumerate(SWAPS)]
        raw = confirmation(markets,[aggregate(s,5) for s in data[2:]],self.days)
        result = assign(markets,raw)
        self.assertGreater(len(result['anchor'][0]),0)
        for k, m in enumerate(markets):
            side = result['anchor'][1][k]
            for i in np.flatnonzero(side):
                self.assertFalse(m.feature.blocked[i])
                if m.feature.regime[i] == CALM:
                    self.assertEqual(m.feature.trend[i], side[i])
                    policy = 'pullback' if side[i]>0 else 'spot'
                    self.assertEqual(raw[policy][1][k][i],side[i])
                else:
                    self.assertEqual(raw['pullback'][1][k][i],side[i])
                    self.assertEqual(raw['spot'][1][k][i-1],side[i])

    def test_control_is_never_selected(self):
        frozen = json.loads((DIRECTION/'freeze.json').read_text())
        self.assertNotIn('mirror',training(frozen).values())
        frozen['folds'][0]['selected'] = 'mirror'
        with self.assertRaises(ValueError):
            training(frozen)

    def test_all_supplementary_windows_exclude_training(self):
        windows = []
        for root in (BASE, FOLDER, DIRECTION):
            record = json.loads((root/'freeze.json').read_text())
            a, b, c = map(utc,record['plan']['priorWindow'])
            self.assertEqual(b-a,7*86400000)
            self.assertLess(c,utc('2021-09-01'))
            windows.append((a,c))
        windows.sort()
        self.assertEqual(windows[0][1],windows[1][0])
        self.assertEqual(windows[1][1],windows[2][0])
