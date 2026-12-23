"""Synthetic clock cases. The full source archives are optional and never downloaded by these tests."""
import gzip
import json
from pathlib import Path
from tempfile import TemporaryDirectory
import unittest

from . import survey


class CalendarTest(unittest.TestCase):
    symbol = "BTC-USDT-SWAP"
    start = 1768149000000

    def sample(self, times, ticks=(4,2001), step=survey.BIN):
        with TemporaryDirectory() as tmp:
            root = Path(tmp)
            key = survey.unit(self.symbol,self.start)
            with gzip.open(root/(key+".books.gz"),"wt") as f:
                for i,t in enumerate([*times,survey.WIDTH]):
                    full = i in (0,len(times))
                    levels = 52 if full else 1
                    f.write(json.dumps(dict(instId=self.symbol, ts=str(self.start+t),
                            action="snapshot" if full else "update",
                            asks=[[str(110+p),str(i+1),3] for p in range(levels)],
                            bids=[[str(105-p),str(i+1),3] for p in range(levels)]),
                            separators=(",",":"))+"\n")
            with gzip.open(root/(key+".trades.gz"),"wt") as f:
                for i,t in enumerate(ticks):
                    f.write(f"{self.symbol},{i},buy,{105+i},1,{self.start+t}\n")
            return list(survey.calendar(root,self.symbol,self.start,step=step))

    def test_full_frames_use_the_whole_timer_period_without_future_data(self):
        periods=[dict(firstAt=self.start+120,lastAt=self.start+610,events=1,timerChecks=0),
                 dict(firstAt=self.start+1700,lastAt=self.start+1720,events=2,timerChecks=0),
                 dict(firstAt=self.start+2199,lastAt=self.start+3000,events=1,timerChecks=1)]
        frames=self.sample([0,10,40,120,610,1700,1720,2000,2001],ticks=(0,14,2000),step=1)
        groups=list(survey.focus_periods(frames,self.start,periods))
        self.assertEqual(len(groups),1)
        first,group=groups[0]
        self.assertEqual(first,self.start)
        self.assertEqual([row["at"]-self.start for row in group],[0,10,40,120,610,1700,1720,2000])
        self.assertEqual([row["tradeAt"]-self.start for row in group],[0,0,14,14,14,14,14,2000])
        self.assertEqual(len([pt for pt in group if pt['timer']]),2)
        self.assertEqual(list(survey.focus_periods(frames,self.start,periods[-1:])),[])

    def test_missing_timer_or_intermediate_quote_prevents_complete_period_claim(self):
        runs=[dict(firstAt=self.start+121,lastAt=self.start+640,events=1,timerChecks=0)]
        frames=self.sample([0,120,620,1501,2000],ticks=(0,2000),step=1)
        for points in (frames[1:],frames[:4],[frames[0],dict(frames[1],missing="NO_TRADE"),*frames[2:]]):
            with self.assertRaisesRegex(ValueError,"incomplete surrounding period"):
                list(survey.focus_periods(points,self.start,runs))

    def test_touching_periods_preserve_the_shared_timer_and_do_not_synthesize_a_break(self):
        periods=[dict(firstAt=self.start+t,lastAt=self.start+t,events=1,timerChecks=0) for t in (4,2400)]
        frames=self.sample([0,4,2000,2400,4000],ticks=(0,4,2400),step=1)
        left,right=list(survey.focus_periods(iter(frames),self.start,periods))
        self.assertEqual(left[1][-1],right[1][0])
        self.assertEqual(len(left[1]),3)
        self.assertEqual(len(right[1]),3)
        with self.assertRaisesRegex(ValueError,"incomplete surrounding period"):
            list(survey.focus_periods(frames,self.start,[dict(periods[0],lastAt=self.start+2401)]))

    def test_focus_summary_rejects_missing_time_and_invalid_sampling_points(self):
        from . import focus
        frames=self.sample([0,4,1001,2000],ticks=(0,4,2000),step=1)[:4]
        data=[dict(**{k:r[k] for k in ("at","symbol","bookAt","tradeAt")},topology="SINGLE",plans=1,
                   posts=0,qualified=False,approved=False,checks=0,risk="",signal="NONE/SKIP_TEST",protection=0,
                   localNs={"evaluation":500,"strategy":900}) for r in frames]
        data[1].update(posts=1,protection=5,qualified=True,checks=1,approved=True,side="buy",
                       type="market",contracts="1",margin="1",simulationPx="110",target="115",stop="100",
                       localNs={"evaluation":500,"strategy":900,"submission":2500,"initialProtection":4700})
        record=focus.analyze(frames,data,list(data))
        self.assertEqual(record["event"]["permitted"],1)
        self.assertEqual(record["timer"]["permitted"],0)
        self.assertEqual(record["localMs"]["V2"]["submission"]["p95"],.0025)
        broken=[*data]
        broken[1]=dict(broken[1],localNs={"evaluation":500,"strategy":900})
        with self.assertRaisesRegex(ValueError,"missing or inconsistent timings"):
            focus.analyze(frames,data,broken)
        with self.assertRaisesRegex(ValueError,"observation number mismatch"):
            focus.analyze(frames[:-1],data,list(data))

    def test_first_actual_frame_per_bin_and_an_independent_grid_no_lookahead(self):
        rows=self.sample([3,4,99,150,155,1990,2000,2001,2105])
        self.assertEqual(len([r for r in rows if r["timer"]]),450)
        self.assertEqual([r["at"]-self.start for r in rows if r["event"]],[3,150,1990,2000,2105])
        self.assertEqual(rows[0]["missing"],"NO_BOOK")
        self.assertEqual(rows[1]["missing"],"NO_TRADE")
        self.assertEqual(rows[2]["bids"][0],["105","4"])
        self.assertEqual(len(rows[2]["asks"]),50)
        same = [r for r in rows if r["event"] and r["timer"]]
        self.assertEqual(len(same),1)
        self.assertEqual((same[0]["price"],same[0]["tradeAt"]),("105",self.start+4))
        self.assertEqual(same[0]["asks"][0][1],"7")
        self.assertEqual(next(r["price"] for r in rows if r["at"]==self.start+2105),"106")
        self.assertTrue(rows[-1]["missing"])

    def test_stale_events_and_timer_observations_are_explicit_even_when_book_keeps_moving(self):
        rows=self.sample([0,5000,6001,7010,9000],ticks=(0,7011))
        ready=[r["at"]-self.start for r in rows if not r["missing"] and r["event"]]
        self.assertEqual(ready,[0,5000,9000])
        self.assertEqual(next(r["missing"] for r in rows if r["at"]==self.start+7010),"STALE_TRADE")
        self.assertEqual(rows[-1]["missing"],"STALE_BOOK")

    def test_independent_market_fill_check_uses_each_level_and_protection(self):
        row=next(r for r in self.sample([4,8]) if not r["missing"])
        result=dict(**{k:row[k] for k in ("at","symbol","bookAt","tradeAt")},
                    topology="SINGLE",plans=1,posts=1,qualified=True,approved=True,checks=1,risk="",
                    protection=5,type="market",side="buy",contracts="2",simulationPx="110.5",
                    target="112",stop="109",margin="20")
        survey.check(row,result)
        for change in (dict(simulationPx="110"),dict(at=row["at"]+1),dict(protection=4),
                       dict(qualified=False),dict(approved=False),dict(risk="RISK_BLOCKED"),dict(posts=2)):
            with self.assertRaises(ValueError):
                survey.check(row,{**result,**change})

    def test_missing_and_rejected_samples_do_not_create_timer_opportunities(self):
        rows=self.sample([3,4,99,150,155,1990,2000,2001,2105])
        valid=[x for x in rows if not x["missing"]]
        decisions=[dict(**{k:row[k] for k in ("at","symbol","bookAt","tradeAt")},
                        topology="SINGLE",plans=1,posts=0,qualified=False,approved=False,checks=0,risk="",
                        signal="NONE/SKIP_TEST",protection=0) for row in valid]
        decisions[1].update(posts=1,protection=5,qualified=True,checks=1,approved=True,side="buy",
                            type="market",contracts="1",margin="1",simulationPx="110",target="115",stop="100")
        report=survey.window_summary(rows,decisions,list(decisions))
        self.assertEqual(report["timer"]["raw"],450)
        self.assertEqual(report["timer"]["permitted"],0)
        self.assertEqual(report["event"]["permitted"],1)
        merged=survey.summarize({"one":report})
        self.assertEqual(merged["eventOnly"],1)
        self.assertEqual(merged["observedRuns"],1)
        self.assertEqual(merged["eventOnlyBracketAtMostMs"]["2000"],1)
        changed=list(decisions)
        changed[1]={**decisions[1],"target":"116"}
        with self.assertRaises(ValueError):
            survey.window_summary(rows,decisions,changed)

    def test_balanced_batches_consume_every_input_once(self):
        for count in (101,1000,1001,9450):
            rows=list(range(count))
            chunks=list(survey.chunks(rows))
            self.assertEqual(sum(chunks,[]),rows)
            self.assertTrue(all(3<len(c)<=survey.BATCH for c in chunks))

    def test_duplicate_or_out_of_order_book_is_an_input_error(self):
        for times in ([0,5,5],[10,5]):
            with self.assertRaises(ValueError):
                self.sample(times)

    def test_real_intervals_are_measured_between_observations_without_inventing_edges(self):
        rows=[dict(at=self.start+i, posts=int(bool(side)),side=side,event=ev,timer=tm)
              for i,side,ev,tm in ((0,"",0,1),(130,"buy",1,0),(225,"buy",1,0),
                                 (337,"sell",1,0),(2000,"sell",0,1),(2200,"",1,0))]
        groups=survey.observations(rows)
        self.assertEqual(groups[0]["spanMs"],95)
        self.assertEqual(groups[0]["bracketMs"],337)
        self.assertEqual(groups[0]["timerChecks"],0)
        self.assertEqual(groups[1]["timerChecks"],1)
        self.assertIsNone(survey.observations(rows[1:3])[0]["bracketMs"])

    def test_unavailable_evidence_breaks_a_run_and_cannot_bound_a_short_opportunity(self):
        rows=[dict(at=i,posts=p,side="sell",event=True,timer=False,missing=m)
              for i,p,m in ((0,0,""),(50,1,""),(70,0,"NO_TRADE"),(140,1,""),(200,0,""))]
        groups=survey.observations(rows)
        self.assertEqual(len(groups),2)
        self.assertEqual([r["bracketMs"] for r in groups],[None,None])
