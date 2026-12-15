"""Offline checks. All candle and order examples come from retained exchange data."""
from collections import Counter
import copy
import csv
import json
from pathlib import Path
from tempfile import TemporaryDirectory
import unittest
from unittest.mock import patch
import numpy as np

import monitor
from signals_v10 import DAY, LABEL, TREND, CRASH, LOOKBACK, identify, select, base as e
from simulate import PLAN, MINUTE, State, capped, replay
from study_v10 import BASE
from audit_v10 import limits


class MinuteTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.seed = monitor.observe.load_seed()
        cls.cut = monitor.observe.FORWARD
        cls.markets,cls.days,cls.i = monitor.window(cls.seed,cls.cut)
        cls.pools = [identify(m,cls.days) for m in cls.markets]
        cls.early = [select(p,PLAN['pace'])[0] for p in cls.pools]
        cls.late = [select(p,PLAN['latePace'])[0] for p in cls.pools]
        with (BASE/'results/recent.csv').open() as f:
            cls.recent = list(csv.DictReader(f))
        cls.report = json.loads((BASE/'results/report.json').read_text())

    def test_cooldowns_and_loss_reset(self):
        state = State()
        self.assertEqual(state.multiplier(),1.)
        for i in range(1,4):
            state.settle(100*i,-1)
            self.assertEqual(state.next_minute,100*i+(60 if i==3 else 10))
            self.assertEqual(state.multiplier(),.5 if i>=2 else 1.)
        state.settle(400,1)
        self.assertEqual((state.next_minute,state.multiplier(),state.losses),(410,1.,0))

    def test_cap_and_minimum_lot(self):
        original = copy.deepcopy(e.CFG)
        self.assertEqual(capped(original)['trade']['percent'],.005)
        self.assertEqual(original,e.CFG)
        original['trade'] = dict(percent=.002,amount=.02)
        self.assertEqual(capped(original),original)
        with self.assertRaises(ValueError):
            capped(original,1.)
        self.assertGreater(self.report['metrics'][0]['rejected']['sizeOrMargin'],0)

    def test_only_past_bars_and_within_regime_threshold(self):
        # Truncate before genuine off-grid entries. Recompute on only that prefix.
        for name in ('trend','range','transition'):
            row = next(r for r in self.recent if r['regime']==name and int(r['entryIndex'])%5)
            cut = e.utc(row['entry'])
            n = (cut-monitor.ORIGIN)//MINUTE
            m,d,i = monitor.window([a[:n] for a in self.seed],cut)
            k = e.SWAPS.index(row['symbol'])
            p = identify(m[k],d)
            self.assertEqual(LABEL[p.regime[i]],name)
            for key,full in [(PLAN['pace'],self.early),(PLAN['latePace'],self.late)]:
                side,_ = select(p,key)
                np.testing.assert_array_equal(full[k][:i+1],side[:i+1])
            self.assertEqual(self.early[k][i],1 if row['side']=='long' else -1)

    def test_regime_and_funding_safety(self):
        found = set()
        for m,p,side,late in zip(self.markets,self.pools,self.early,self.late,strict=True):
            i = np.flatnonzero(side)
            self.assertTrue(((i%480>=5)&(i%480<420)).all())
            self.assertFalse(m.feature.blocked[i//5].any())
            self.assertFalse((p.regime[i]==CRASH).any())
            aligned = i[p.regime[i]==TREND]
            np.testing.assert_array_equal(side[aligned],m.feature.trend[aligned//5])
            self.assertTrue(np.all(side[late!=0]==late[late!=0]))
            self.assertFalse(side[:LOOKBACK*DAY].any())
            found.update(LABEL[x] for x in p.regime[:self.i])
        self.assertTrue(set(LABEL[1:])<=found)

    def test_fifth_trade_changes_gate_and_tenth_stops(self):
        daily = Counter()
        for row in self.recent:
            day = row['entry'][:10]
            k = e.SWAPS.index(row['symbol'])
            i = (e.utc(row['entry'])-monitor.ORIGIN)//MINUTE
            signal = self.late if daily[day]>=5 else self.early
            self.assertNotEqual(signal[k][i],0)
            daily[day] += 1
        self.assertEqual(max(daily.values()),10)
        self.assertEqual(len(daily),13)

    def test_no_same_minute_reversal_and_stop_ratchet(self):
        with (BASE/'results/rolling.csv').open() as f:
            rows = list(csv.DictReader(f))
        self.assertFalse(any(r['minutes']=='0' and r['reason']=='trend_reversal' for r in rows))
        self.assertTrue(any(r['reason']=='trail' for r in rows))
        for r in rows:
            d = 1 if r['side']=='long' else -1
            self.assertGreaterEqual(d*(float(r['finalStop'])-float(r['stop'])),-1e-8)
            self.assertLess(float(r['plannedLoss']),float(r['equityBefore'])*.01)

    def test_bad_risk_record_rejected(self):
        r = dict(self.recent[0])
        r['plannedLoss'] = r['equityBefore']
        with self.assertRaises(ValueError):
            limits(r,0,float(r['equityBefore']),capped(e.CFG),True)

    def test_monitor_matches_historical_replay(self):
        with TemporaryDirectory() as folder:
            path = Path(folder)/'status.json'
            for _ in range(2):
                result = monitor.inspect(self.seed,self.cut)
                monitor.observe.publish(path,result)
                saved = json.loads(path.read_text())
                self.assertFalse(saved['ordersEnabled'])
                self.assertEqual(len(saved['closedEstimates']),len(self.recent))
                for a,b in zip(saved['closedEstimates'],self.recent,strict=True):
                    self.assertEqual((a['entry'],a['exit']),(b['entry'],b['exit']))
                    self.assertAlmostEqual(a['net'],float(b['net']))

    def test_reject_stale_stream_and_minute_rollover(self):
        with self.assertRaises(ValueError):
            monitor.window([a[:-1] for a in self.seed],self.cut)
        with TemporaryDirectory() as folder, patch.object(monitor.observe,'exchange_time',
                side_effect=[self.cut,self.cut+MINUTE]):
            with self.assertRaises(ValueError):
                monitor.once(self.seed,Path(folder))
            self.assertFalse((Path(folder)/'status.json').exists())

    def test_five_year_report_locked(self):
        main = self.report['metrics'][0]
        self.assertEqual(self.report['status'],'BLOCKED')
        self.assertFalse(self.report['ordersEnabled'])
        self.assertGreater(main['offFiveMinute'],0)
        self.assertGreaterEqual(main['tradesPerDay'],5)
        self.assertEqual(main['daysAbove'],0)
        self.assertEqual(main['daysInGoal']+main['daysBelow'],1826)
