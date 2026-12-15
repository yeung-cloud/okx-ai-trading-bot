"""Offline controls and historical-data replay tests; no account or model access."""
import json
from pathlib import Path
import tempfile
import unittest

import numpy as np

from backtest import Market, GRID, STEP, candidate_indices, day_ids, levels, replay
from exam import periods, START, END, TEST, HOME, COUNT
from feed import SWAPS, ROOT, iso, utc
from regime import CALM, RANGING, NERVOUS, FREE_FALL, features
from risk import load_config, allowance, limit, size
from strategies import calm, free_fall

CFG=load_config(HOME/'fund-config.json')


class RiskTests(unittest.TestCase):
    def test_limit_variants(self):
        both={'amount':20,'percent':3}
        self.assertEqual(limit(both,1000,.03),20)
        self.assertEqual(limit(both,500,.03),15)
        self.assertEqual(limit({'amount':12},1000,.03),12)
        self.assertEqual(limit({'percent':2},1000,.03),20)
        self.assertLess(allowance(dict(CFG,trade={'amount':100}),1000,1000,1000),10)
        self.assertLessEqual(allowance(CFG,970,1000,1000),0)
        self.assertLessEqual(allowance(CFG,850,860,1000),0)

    def test_bad_config_rejected(self):
        with tempfile.TemporaryDirectory() as d:
            p=Path(d)/'test.json'
            for invalid in (dict(CFG,version=-1),dict(CFG,capital=1e-9),
                            dict(CFG,capital=True),dict(CFG,trade={}),
                            dict(CFG,daily={'percent':-1}),dict(CFG,live=True),
                            dict(CFG,minLeverage=22),dict(CFG,drawdown={'amount':0})):
                p.write_text(json.dumps(invalid))
                with self.assertRaises(ValueError):
                    load_config(p)
            p.write_text('{"capital":10,'+json.dumps(CFG)[1:])
            with self.assertRaises(ValueError):
                load_config(p)

    def test_no_lookahead_fold_boundaries(self):
        folds=list(periods())
        self.assertEqual(len(folds),60)
        self.assertEqual(folds[0][1]*STEP+START,TEST)
        self.assertEqual(folds[-1][2]*STEP+START,END)
        for a,b in zip(folds,folds[1:]):
            self.assertTrue(a[0]<a[1]<a[2]==b[1])
            self.assertLessEqual(a[0],b[0])

    def test_rule_only_stop(self):
        self.assertTrue(free_fall.must_exit(FREE_FALL))
        self.assertEqual(free_fall.entries(None),0)
        self.assertFalse(free_fall.must_exit(CALM))
        self.assertGreaterEqual(calm.trail(1,2,3,1),2)
        self.assertLessEqual(calm.trail(-1,2,3,1),2)


class ReplayTests(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.markets=[]
        # Use the first complete UTC month of held-out OKX 5m observations.
        cls.t0=utc('2021-12-01')
        cls.n=(utc('2022-01-01')-cls.t0)//STEP
        cls.days=day_ids(cls.t0,cls.n)
        for symbol in SWAPS:
            rows={}
            for path in (ROOT/symbol/'5m').glob('*.json'):
                if not cls.t0<int(path.stem)<cls.t0+(cls.n+301)*STEP:
                    continue
                for row in json.loads(path.read_bytes())['data']:
                    if row[8]=='1':
                        rows[int(row[0])]=[float(v) for v in row[1:6]]
            bars=np.array([rows[cls.t0+i*STEP] for i in range(cls.n)])
            rule=json.loads((HOME/'instruments.json').read_text())[symbol]
            cls.markets.append(Market.build(symbol,bars,None,rule,{}))

    def test_entries_use_only_closed_bars(self):
        for m in self.markets:
            for end in (1200,3000,6000):
                copy=m.bars[:end+12].copy()
                copy[end:]=m.bars[:12]
                smaller=Market.build(m.symbol,copy,None,
                    json.loads((HOME/'instruments.json').read_text())[m.symbol],{})
                for w in GRID:
                    np.testing.assert_array_equal(smaller.signals[w][:end+1],m.signals[w][:end+1])

    def test_half_size_and_too_small(self):
        m=self.markets[0]
        p=m.bars[2000,0]
        atr=m.feature.atr[2000]
        args=(atr,m.unit,.0005,m.slip)
        for max_lev in (1,20):
            cfg=dict(CFG,maxLeverage=max_lev)
            normal=size(cfg,5,1000,p,p-1.5*atr,*args,False)
            half=size(cfg,5,1000,p,p-2.5*atr,*args,True)
            self.assertGreater(normal[0],0)
            self.assertLessEqual(half[0],normal[0]*.5+1e-12)
            self.assertLessEqual(half[2],2.5)
            self.assertEqual(0,size(cfg,1e-8,1000,p,p-1.5*atr,*args,False)[0])

    def test_ledger_and_settlements(self):
        cand=candidate_indices(self.markets,np.full(self.n,12),self.days)
        self.assertTrue(all(0<i%96<84 for i in cand[0]))
        r=replay(self.markets,CFG,self.days,self.t0,0,self.n,cand)
        self.assertTrue(r['ledger'])
        prior=-1
        for row in r['ledger']:
            self.assertGreater(row['entryIndex'],prior)
            prior=row['exitIndex']
            self.assertLess(row['plannedLoss'],.01*row['equityBefore'])
            self.assertLessEqual(row['minutes'],60)
            self.assertNotEqual(row['regime'],'free_fall')
            self.assertAlmostEqual(row['equityBefore']+row['net'],row['equityAfter'])
        self.assertAlmostEqual(r['curve'][-1],1000+sum(x['net'] for x in r['ledger']))

    def test_dublin_summer_boundary(self):
        d=day_ids(utc('2022-07-01'),self.n)
        idx,_=candidate_indices(self.markets,np.full(self.n,12),d)
        self.assertTrue(all(d[i]==d[min(i+12,len(d)-1)] for i in idx))
