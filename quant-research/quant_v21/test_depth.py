"""Checks on small local records. No network or exchange access."""
from datetime import datetime
from decimal import Decimal as D
from hashlib import sha256
import io
import json
from pathlib import Path
from tempfile import TemporaryDirectory
import unittest

from . import archive_depth as arc


class ArchiveInvariants(unittest.TestCase):
    def setUp(self):
        self.start = arc.CASES[0][1]
        self.symbol = arc.CASES[0][0]

    def test_public_files_use_their_own_day_cutoffs(self):
        paths = arc.source_groups()
        self.assertEqual(len(paths), 15)
        self.assertEqual(set(paths), set(arc.PINNED))
        self.assertEqual(len(arc.CASES), 11)
        self.assertEqual(len(set(arc.CASES)), 11)
        btc = [ts for symbol, ts, _ in arc.CASES if symbol.startswith("BTC")]
        window = int(datetime.fromisoformat("2026-01-11T16:30:00+00:00").timestamp()) * 1000
        self.assertIn(window, btc)
        self.assertIn(window, paths["BTC-USDT-SWAP-trades-2026-01-12.zip"])
        self.assertIn(window, paths["BTC-USDT-SWAP-L2orderbook-400lv-2026-01-11.tar.gz"])

    def test_rejects_missing_corrupt_and_redirected_inputs(self):
        with TemporaryDirectory() as tmp:
            p = Path(tmp)/"archive"
            h = sha256(b"official").hexdigest()
            with self.assertRaises(ValueError):
                arc.check_file(p,h)
            p.write_bytes(b"official")
            arc.check_file(p,h)
            q = Path(tmp)/"link"
            q.symlink_to(p)
            with self.assertRaises(ValueError):
                arc.check_file(q,h)
            p.write_bytes(b"altered")
            with self.assertRaises(ValueError):
                arc.check_file(p,h)

    def depth(self, step=0, action="snapshot", symbol=None):
        return json.dumps({"instId":symbol or self.symbol,"action":action, "ts":str(self.start+step),
                           "bids":[["5","3","2"]],"asks":[["6","3","2"]]},separators=(",",":")).encode()+b"\n"

    def test_book_boundary_includes_one_independent_next_snapshot_only_for_reconciliation(self):
        rows = [self.depth(-900000), self.depth(1), self.depth(100,"update"), self.depth(900002),
                self.depth(900022,"update")]
        out = io.BytesIO()
        arc.cut_books(io.BytesIO(b"".join(rows)),self.symbol,{self.start:out})
        self.assertEqual(out.getvalue(), b"".join(rows[1:4]))
        for inputs in (rows[:3], [self.depth(0,symbol="OTHER")]+rows[2:], [self.depth(),self.depth(3000)],
                       [self.depth(),self.depth(110,"update"),self.depth(30,"update"),self.depth(900000)]):
            with self.subTest(data=inputs), self.assertRaises(ValueError):
                arc.cut_books(io.BytesIO(b"".join(inputs)),self.symbol,{self.start:io.BytesIO()})

    def test_prints_in_window_include_left_exclude_right_and_preserve_identity(self):
        def tick(at,tid):
            return f"{self.symbol},{tid},buy,123,0.02,{self.start+at},0\r\n".encode()
        raw = [b"instrument_name,trade_id,side,price,size,created_time,source\r\n",tick(-1,3),tick(0,4),
               tick(50,5),tick(900000,6)]
        out = io.BytesIO()
        arc.cut_trades(io.BytesIO(b"".join(raw)),self.symbol,{self.start:out})
        self.assertEqual(out.getvalue(),b"".join(raw[2:4]))
        for inputs in ([b"bad\n"]+raw[1:],raw[:1]+[tick(1,2),tick(0,3)],raw[:1]+[tick(1,2),tick(1,2)]):
            with self.subTest(data=inputs), self.assertRaises(ValueError):
                arc.cut_trades(io.BytesIO(b"".join(inputs)),self.symbol,{self.start:io.BytesIO()})

class PairedEvidence(unittest.TestCase):
    def test_walk_prices_only_available_size_and_refuses_partial_levels(self):
        from .depth import vwap
        self.assertEqual(vwap([["99","0.1"],["100.5","0.2"]],D("0.15")), D("99.5"))
        self.assertEqual(vwap([["100.5","0.2"],["99","0.1"]],D("0.3")), D("100"))
        self.assertIsNone(vwap([["99","0.1"]],D("0.2")))
        for qty in (D("0"),D("-1")):
            with self.assertRaises(ValueError):
                vwap([["1","3"]],qty)

    def test_counterfactual_walk_holds_original_size_and_sign_even_when_market_moves(self):
        from .depth import impact
        point = dict(asks=[["101","1"],["104","2"]], bids=[["99","1"],["98","3"]])
        self.assertEqual(impact(point, "buy", D("2"),D("100")),250)
        self.assertEqual(impact(point, "sell", D("2"),D("100")),150)
        self.assertEqual(impact(point, "sell", D("2"),D("98.5")),0)
        self.assertIsNone(impact(point,"sell",D("5"),D("100")))
        with self.assertRaises(ValueError):
            impact(point,"hold",D("1"),D("100"))

    def test_latency_may_differ_but_not_positions_direction_protection_or_risk(self):
        from .depth import fixed
        sample = dict(symbol="BTC-USDT-SWAP", at=1, topology="SINGLE", side="buy", margin="2",
                      contracts="2", posts=1, protection=5, risk="", stop="99", target="101",
                      localNs={"evaluation":1000})
        self.assertEqual(fixed(sample),fixed(dict(sample,localNs={})))
        for key in set(sample)-{"localNs"}:
            with self.subTest(key=key):
                self.assertNotEqual(fixed(sample),fixed({**sample,key:"tamper"}))

    def test_fixed_samples_do_not_use_trades_or_depth_from_later_offsets(self):
        from .depth import check_point
        snap = dict(at=5000,tradeAt=4999,tradeId="3",price="99",bookAt=5000,
                    bids=[["98","1"]],asks=[["100","2"]])
        ref = ((4999,"3","99"),5000,[{D("98"):D("1")},{D("100"):D("2")}])
        check_point(snap,*ref)
        for change in ({"tradeAt":5001},{"bookAt":5001},{"tradeId":"4"},{"price":"100"},
                       {"bids":[["98","1.1"]]},{"asks":[["101","2"]]}):
            with self.subTest(change=change), self.assertRaises(ValueError):
                check_point(dict(snap,**change),*ref)


class BurstInvariants(unittest.TestCase):
    def test_adjacent_samples_are_one_opportunity_unless_side_or_qualification_changes(self):
        from .burst import episodes
        def observation(t, side=None, timer=False, event=True):
            return dict(at=t, posts=int(side is not None),side=side,timer=timer,event=event)
        data = [observation(0,"buy",True,False),observation(1,"buy"),observation(10,"buy"),
                observation(20),observation(30,"buy"),observation(70,"buy"),observation(100,"sell"),
                observation(2000,"sell",True),observation(3100),observation(4000,None,True,False)]
        result=episodes(data)
        self.assertEqual([g["side"] for g in result],["buy","buy","sell"])
        self.assertEqual([g["events"] for g in result],[2,2,2])
        self.assertEqual([g["timerChecks"] for g in result],[1,0,1])
        self.assertEqual([g["openLeft"] for g in result],[True,False,False])
        self.assertEqual([g["openRight"] for g in result],[False,False,False])

    def test_never_credits_an_ineligible_tick_or_infers_a_close_after_file_end(self):
        from .burst import episodes
        samples=[dict(posts=0,event=True,timer=False,at=10),
                 dict(posts=1,event=True,timer=False,at=50,side="sell")]
        self.assertEqual(episodes(samples[:1]),[])
        self.assertTrue(episodes(samples)[0]["openRight"])
        with self.assertRaises(ValueError):
            episodes([samples[1],samples[0]])
        with self.assertRaises(ValueError):
            episodes([samples[0],samples[0]])

    def test_baseline_and_event_replay_differences_are_never_summed_away(self):
        from .burst import aligned
        old=[dict(symbol="X",at=0,posts=1,side="buy",localNs={"evaluation":20})]
        self.assertEqual(aligned(old,[dict(old[0],localNs={"evaluation":11})]),1)
        for after in ([],[dict(old[0],side="sell")],[dict(old[0],at=1)],[dict(old[0],posts=0)]):
            with self.subTest(data=after), self.assertRaises(ValueError):
                aligned(old,after)

