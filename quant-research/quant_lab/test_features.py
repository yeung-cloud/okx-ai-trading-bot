import unittest
import numpy as np

from quant_lab.features import Feed, factors, price_volume
from quant_lab.public import MINUTE, Observation


T = 1735689600000
S = "BTC-USDT-SWAP"


def row(kind, age, values, *, received=1, trade_id=None, source="ccxt-okx", symbol=S):
    return Observation(source, symbol, kind, T - age, T - received, tuple(values), trade_id)


def candles():
    bars = np.tile([100., 101., 99., 100., 3.], (80, 1))
    bars[64] = [100., 103., 99., 102., 6.]
    return bars


class FactorTimeTests(unittest.TestCase):
    def test_closed_rvol_and_future_poison(self):
        bars = candles()
        before = price_volume(bars, 65, .01)
        self.assertEqual(before.status, "OK")
        self.assertEqual(before.values["rvol"], 2.)
        self.assertAlmostEqual(before.values["return1Bps"], 200.)
        bars[65:, :] = 42.
        self.assertEqual(before, price_volume(bars, 65, .01))
        self.assertEqual(price_volume(bars, 59, .01).status, "SHORT_HISTORY")
        bars[64, 4] = 0
        self.assertEqual(price_volume(bars, 65, .01).status, "ZERO_VOLUME")

    def test_delayed_book_cannot_replace_visible_snapshot_until_received(self):
        rows = [row("depth", 3000, [99, 101, 100, 300], received=1000),
                row("depth", 1000, [99, 101, 600, 200], received=0)]
        feed = Feed([rows])
        f = factors(candles(), 65, .01, feed.at(T))["D"]
        self.assertEqual(f.values["imbalance"], -.5)
        self.assertEqual(f.values["spreadBps"], 200.)
        self.assertEqual(factors(candles(), 65, .01, feed.at(T + 1))["D"].values["imbalance"], .5)
        self.assertEqual(factors(candles(), 65, .01, feed.at(T + 60000))["D"].status, "STALE")
        with self.assertRaises(ValueError):
            feed.at(T)

    def test_signed_large_trade_flow_requires_recent_unbroken_history(self):
        trades = [row("trades", i * MINUTE + 500, [100., 120000. if i == 0 else -1000.],
                      trade_id=8-i) for i in range(4, -1, -1)]
        view = Feed([trades, trades]).at(T)
        result = factors(candles(), 65, .01, view)["C"]
        self.assertEqual(result.values["cvdUsdt"], 116000)
        self.assertEqual(result.values["largeNetUsdt"], 120000)
        self.assertEqual(result.values["largeShare"], 120000/124000)
        self.assertEqual(factors(candles(), 65, .01, Feed([trades[1:]]).at(T))["C"].status,
                         "INCOMPLETE_FLOW")
        missing = trades[:2] + trades[3:]
        self.assertEqual(factors(candles(), 65, .01, Feed([missing]).at(T))["C"].status, "TRADE_GAP")
        with self.assertRaisesRegex(ValueError, "conflict"):
            Feed([trades, [row("trades", 500, [100., -1.], trade_id=8)]]).at(T)

    def test_joint_oi_funding_as_of_and_freshness(self):
        oi = [row("oi", 6*MINUTE, [200]), row("oi", MINUTE, [220])]
        rate = row("funding", 50*MINUTE, [.0001], received=60)
        valid = factors(candles(), 65, .01, Feed([oi, [rate]]).at(T))["E"]
        self.assertAlmostEqual(valid.values["oiChangePct"], 10.)
        self.assertAlmostEqual(valid.values["fundingBps"], 1.)
        self.assertEqual(factors(candles(), 65, .01, Feed([oi]).at(T))["E"].status, "MISSING_FUNDING")
        stale = row("funding", 481*MINUTE, [.0001], received=1)
        self.assertEqual(factors(candles(), 65, .01, Feed([oi, [stale]]).at(T))["E"].status, "STALE_FUNDING")

    def test_cross_venue_prices_must_use_same_closed_minute(self):
        kline = [row("candles", i*MINUTE, [100., 104., 99., 103. if i == 1 else 100., 5.],
                     received=(i-1)*MINUTE, source="binance-um") for i in (2, 1)]
        x = factors(candles(), 65, .01, Feed([kline]).at(T))["F"]
        self.assertAlmostEqual(x.values["basisBps"], (103/102-1)*10000)
        self.assertNotEqual(factors(candles(), 65, .01, Feed([kline[:-1]]).at(T))["F"].status, "OK")
        self.assertNotEqual(factors(candles(), 65, .01, Feed([kline]).at(T+MINUTE))["F"].status, "OK")

    def test_binance_trades_are_cross_venue_evidence_only_and_never_impute_okx_flow(self):
        rows = [row("trades", age, [price, 5000], trade_id=i, source="binance-um")
                for i, (age, price) in enumerate([(90000, 100), (61000, 101), (30000, 104), (20, 103)])]
        result = factors(candles(), 65, .01, Feed([rows]).at(T))
        self.assertEqual(result["C"].status, "MISSING")
        self.assertEqual(result["F"].basis, "BINANCE_OBSERVED_TRADES")
        self.assertAlmostEqual(result["F"].values["basisBps"], (103/102-1)*10000)
        missing = [rows[0], *rows[2:]]
        self.assertEqual(factors(candles(), 65, .01, Feed([missing]).at(T))["F"].status, "TRADE_GAP")

    def test_alternative_sources_are_not_hidden_by_expired_or_partial_primary(self):
        expired = row("candles", 3*MINUTE, [101., 104., 99., 100., 3.], source="binance-um")
        pair = [row("candles", i*MINUTE, [100., 103., 99., 102. if i == 1 else 100., 10.],
                    received=(i-1)*MINUTE, source="ccxt-binance") for i in (2, 1)]
        ticks = [row("trades", age, [px, 6000], trade_id=i, source="binance-um")
                 for i, (age, px) in enumerate([(90000, 101), (500, 105)])]

        def cross(*streams):
            return factors(candles(), 65, .01, Feed(streams).at(T))["F"]

        self.assertEqual(cross([expired], pair, ticks).basis, "CCXT_BINANCE_CLOSED_CANDLES")
        self.assertEqual(cross([expired], ticks).basis, "BINANCE_OBSERVED_TRADES")
        self.assertEqual(cross([expired], pair[:-1], ticks).basis, "BINANCE_OBSERVED_TRADES")
        disagree = [row("candles", i*MINUTE, [100., 103., 99., 101., 10.], received=(i-1)*MINUTE,
                        source="binance-um") for i in (2, 1)]
        self.assertEqual(cross(disagree, pair).status, "CONFLICT")

    def test_newest_visible_funding_and_shared_time_conflict(self):
        oi = [row("oi", 6*MINUTE, [200]), row("oi", MINUTE, [220])]
        fresh = row("funding", 42*MINUTE, [.0002], source="okx-archive")
        for age in [50, 481]:
            older = row("funding", age*MINUTE, [.0001])
            e = factors(candles(), 65, .01, Feed([oi, [older], [fresh]]).at(T))["E"]
            self.assertEqual(e.values["fundingBps"], 2)
            self.assertEqual(e.basis, "okx-archive")
        same_time = row("funding", 42*MINUTE, [.0001])
        conflict = factors(candles(), 65, .01, Feed([oi, [same_time], [fresh]]).at(T))["E"]
        self.assertEqual(conflict.status, "CONFLICT_FUNDING")

    def test_missing_data_never_synthesizes_flow_depth_or_cross_venue(self):
        result = factors(candles(), 65, .01, Feed([]).at(T))
        self.assertEqual({k for k,v in result.items() if v.status == "OK"}, {"B"})
        self.assertTrue(all(v.values == {} for k,v in result.items() if k != "B"))

    def test_different_symbols_are_not_pooled(self):
        tick = row("depth", 3000, [99, 101, 100, 300], symbol="ETH-USDT-SWAP")
        feed = Feed([[tick]], symbol=S)
        self.assertEqual(factors(candles(), 65, .01, feed.at(T))["D"].status, "MISSING")
