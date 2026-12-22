from types import SimpleNamespace
import unittest

import numpy as np

from quant_lab.legacy import cfg, decide, check_dependencies, e
from quant_lab.replay import replay, reconcile, stats


def sample(side=1, tag=1):
    size = 1440
    bars = np.tile([100., 100.2, 99.8, 100., 10.], (size, 1))
    state = SimpleNamespace(atr=np.ones(size//5), blocked=np.zeros(size//5, dtype=bool),
                            trend=np.full(size//5, side), regime=np.ones(size//5))
    market = SimpleNamespace(symbol="BTC-USDT-SWAP", bars=bars, feature=state,
                             unit=.0001, tick=.01, slip=.0001, funding={})
    signal = np.zeros(size, np.int8)
    signal[120] = side
    pool = SimpleNamespace(eligible=np.ones(size, bool), side=signal, regime=np.full(size, tag),
                           mid=np.full(size//5, 100. + side*1.5))
    return dict(markets=[market], days=np.ones(size//5, int), pools=[pool], early=[signal],
                late=[signal.copy()], chosen=[signal.copy()], left=0, right=size, config=cfg())


class ReplayTests(unittest.TestCase):
    def test_frozen_only_accepts_identified_pit_drift(self):
        frozen = {"backtest.py": "a", "challenge/study.py": "b", "risk.py": "fixed"}
        pit = dict(frozen, **{"backtest.py": "c", "challenge/study.py": "d"})
        drift = check_dependencies(frozen, pit, pit)
        self.assertFalse(cfg().get("ordersEnabled", False))
        self.assertEqual(sorted(drift), ["backtest.py", "challenge/study.py"])
        self.assertEqual(cfg()["trade"]["percent"], .005)
        with self.assertRaises(ValueError):
            check_dependencies(frozen, pit, dict(pit, **{"risk.py": "drift"}))
        with self.assertRaises(ValueError):
            check_dependencies(frozen, pit, dict(pit, **{"backtest.py": "unknown"}))

    def test_account_breakdown_is_jointly_grouped_by_regime_and_actual_side(self):
        data = sample()
        run = replay(**data)
        report = stats(run, data["config"]["capital"], 1)
        regime = run["ledger"][0]["regime"]
        detail = report["byRegime"][regime]
        self.assertEqual(detail["bySide"]["long"]["trades"], 1)
        self.assertEqual(detail["byOriginalSide"]["long"]["net"], detail["net"])

    def test_current_volume_does_not_cancel_open_and_timeout(self):
        data = sample()
        original = replay(**data)["ledger"][0]
        data["markets"][0].bars[180, 4] = 0
        delayed = replay(**data)
        # Timeout still fires at the original open. The same execution economics
        # land one minute later when there was no trade in the timeout minute.
        self.assertEqual(dict(original, exitIndex=181, minutes=61, exit=e.iso(e.START + 181*60000),
                              exitSignalIndex=180, waitedMinutes=1), delayed["ledger"][0])
        self.assertEqual(delayed["locks"], [{"at": e.iso(e.START+181*60000), "reason": "NO_VOLUME"}])
        data["markets"][0].bars[120, 4] = 0
        result = replay(**data)
        altered, = result["ledger"]
        for key in ("entry", "side", "entryEstimate", "plannedLoss", "units", "stop", "target"):
            self.assertEqual(altered[key], original[key])
        self.assertEqual((altered["reason"], result["locks"][0]["reason"]), ("resumed_exit", "NO_VOLUME"))
        self.assertEqual(altered["entryQuality"], "NO_PRINT_ESTIMATE")
        self.assertEqual(stats(result, data["config"]["capital"], 1)["unverifiedEntries"], 1)

    def test_zero_print_during_exit_keeps_exposure_until_resumption_with_carry_and_slippage(self):
        for signal_at, reason in [(180, "timeout"), (125, "trend_reversal")]:
            data = sample()
            market, = data["markets"]
            if reason == "trend_reversal":
                market.feature.trend[25] = -1
            market.bars[signal_at:signal_at+5, 4] = 0
            market.funding[signal_at+3] = .001
            market.bars[signal_at+5, 0] = 99
            account = replay(**data)
            trade, = account["ledger"]
            self.assertEqual(trade["exitSignalIndex"], signal_at)
            self.assertEqual(trade["reason"], reason)
            self.assertEqual(trade["waitedMinutes"], 5)
            self.assertEqual(trade["exitIndex"], signal_at + 5)
            self.assertAlmostEqual(trade["exitEstimate"], 99 * .9999)
            self.assertAlmostEqual(trade["funding"], trade["units"] * .001 * 100)
            self.assertEqual(account["locks"][0]["reason"], "NO_VOLUME")
            self.assertEqual(len(account["curve"]), data["right"])
            data["right"] = signal_at + 4
            with self.assertRaisesRegex(ValueError, "incomplete position history"):
                replay(**data)

    def test_prior_zero_volume_and_protected_change_and_dropped_signal_fail_closed(self):
        data = sample()
        data["markets"][0].bars[119, 4] = 0
        with self.assertRaises(ValueError):
            replay(**data)
        for chosen, tag in ((0, decide.TREND), (-1, 3), (-1, 4)):
            with self.subTest(chosen=chosen, tag=tag), self.assertRaises(ValueError):
                data = sample(tag=tag)
                data["chosen"][0][120] = chosen
                replay(**data)

    def test_funding_is_signed_with_per_side_fee_and_slippage_and_stress_resizing(self):
        for side in (1, -1):
            data = sample(side=side)
            data["markets"][0].funding[122] = .001
            normal = replay(**data)
            stressed = replay(**data, scale=2)
            row, = normal["ledger"]
            self.assertAlmostEqual(row["funding"], row["units"]*100*.001*side)
            self.assertAlmostEqual(row["net"], -row["funding"]-row["fee"]-row["slippage"])
            self.assertAlmostEqual(row["fee"], row["units"]*200*.0005)
            self.assertAlmostEqual(row["slippage"], row["units"]*200*.0001)
            self.assertLess(stressed["ledger"][0]["units"], row["units"])
            self.assertAlmostEqual(normal["ending"], cfg()["capital"] + row["net"])
            self.assertEqual(normal["curve"][-1], normal["ending"])
            self.assertLess((normal["curve"][122] - normal["curve"][121])*side, 0.)

    def test_inverted_trend_uses_original_invalidation_and_stop_first_in_ambiguous_bar(self):
        data = sample()
        data["chosen"][0][120] = -1
        data["markets"][0].feature.trend[25] = -1
        trade, = replay(**data)["ledger"]
        self.assertEqual((trade["side"], trade["reason"], trade["exitIndex"]), ("short", "trend_reversal", 125))
        data["markets"][0].bars[122, 1:3] = (105., 95.)
        trade, = replay(**data)["ledger"]
        self.assertTrue(trade["ambiguous"])
        self.assertEqual(trade["reason"], "stop")

    def test_mirror_range_target_and_original_safety_fallback(self):
        data = sample(tag=decide.RANGE)
        data["chosen"][0][120] = -1
        trade, = replay(**data)["ledger"]
        self.assertEqual((trade["side"], trade["target"]), ("short", 98.50))
        data["pools"][0].mid[:] = 201.
        run = replay(**data)
        trade, = run["ledger"]
        self.assertEqual(trade["side"], "long")
        self.assertEqual(run["rejected"]["directionFallback"], 1)

    def test_reconciliation_checks_every_field_and_row_count(self):
        ledger = replay(**sample())["ledger"]
        frozen = [{"policy": "rolling", **{k: str(v) for k, v in ledger[0].items()}}]
        self.assertEqual(reconcile(ledger, frozen), {"matched": 1, "mismatches": 0, "first": None})
        frozen[0]["fee"] = "0.0"
        self.assertEqual(reconcile(ledger, frozen)["first"]["field"], "fee")
        self.assertEqual(reconcile([], frozen)["mismatches"], 1)

    def test_accounting_by_symbol_and_side_includes_empty_activity(self):
        data = sample()
        run = replay(**data)
        report = stats(run, cfg()["capital"], scale=1)
        self.assertEqual((report["trades"], report["bySide"]["long"]["trades"]), (1, 1))
        self.assertGreater(report["drawdownPct"], 0.)
        self.assertAlmostEqual(report["net"], report["gross"]-report["slippage"]-report["fees"]-report["funding"])
        self.assertEqual(report["bySymbol"]["BTC-USDT-SWAP"]["trades"], 1)
        data["early"][0][:] = data["late"][0][:] = data["chosen"][0][:] = 0
        empty = stats(replay(**data), cfg()["capital"], scale=1)
        self.assertEqual((empty["trades"], empty["sharpe"]), (0, None))
