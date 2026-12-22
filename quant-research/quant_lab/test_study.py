import hashlib
import gzip
import json
from pathlib import Path
import tempfile
from types import SimpleNamespace
import unittest
import zipfile
from unittest.mock import patch

import numpy as np

from quant_lab.__main__ import main
from quant_lab.legacy import FIRST, e
from quant_lab.public import MINUTE, ingest, read_archive
from quant_lab.study import _hybrid, evaluate, fit_groups, public_inputs, publish, verify
from quant_lab.test_models import forecast, pair


class StudyTests(unittest.TestCase):
    def setUp(self):
        root = tempfile.TemporaryDirectory()
        self.addCleanup(root.cleanup)
        self.base = Path(root.name)

    def test_cli_import_and_inspect_use_no_network_and_verify_inputs(self):
        name = "SOLUSDT-trades-2025-01-01"
        src = self.base/(name+".zip")
        out = self.base/"test"
        with zipfile.ZipFile(src, "x") as archive:
            archive.writestr(name+".csv", "4,210,3,630,1735689600100,false\n")
        with patch("socket.socket.connect", side_effect=AssertionError("network forbidden")), patch("builtins.print"):
            main(["ingest", "--file", str(src), "--out", str(out), "--source", "binance-um",
                  "--symbol", "SOL-USDT-SWAP", "--kind", "trades", "--modeled-delay-ms", "100",
                  "--sha256", hashlib.sha256(src.read_bytes()).hexdigest()])
        row, = read_archive(out)
        self.assertEqual((row.symbol, row.values), ("SOL-USDT-SWAP", (210., 630.)))
        with self.assertRaisesRegex(ValueError, "BTC/ETH"):
            public_inputs([out])

    def test_insufficient_groups_never_emit_baseline_performance_as_factor_evidence(self):
        records = {"rolling": [pair(0), pair(1)], "recent": [pair(2)]}
        paths = [forecast([1, 1, 1], [False, False, False])]
        group = evaluate("C", paths, records, {}, self.base, {})
        self.assertEqual(group["coverage"], {"available": 0, "eligible": 3})
        self.assertEqual(group["status"], "INSUFFICIENT_DATA")
        self.assertIsNone(group["fixed"])
        self.assertIsNone(group["portfolio"])
        self.assertTrue(group["reason"])
        self.assertEqual(list(self.base.iterdir()), [])

    def test_publishing_is_fresh_deterministic_and_detects_replaced_outputs(self):
        def job(path):
            (path/"scores.csv").write_text("group,correct30\nA,15\n")
            return {"status": "BLOCKED", "ordersEnabled": False, "autoPromote": False,
                    "schema": "quant-lab/v1"}

        a, b = self.base/"a", self.base/"b"
        publish(a, job)
        publish(b, job)
        self.assertEqual(verify(a), verify(b))
        self.assertEqual((a/"manifest.json").read_bytes(), (b/"manifest.json").read_bytes())
        with self.assertRaises(FileExistsError):
            publish(a, job)
        (a/"scores.csv").write_text("tampered")
        with self.assertRaisesRegex(ValueError, "fingerprint"):
            verify(a)

    def test_future_sample_count_does_not_change_old_recommendations(self):
        from quant_lab.study import _decisions
        pairs = [pair(i) for i in range(80)]
        models = {"E": [forecast([-1] * 80)]}
        early = list(_decisions(pairs[:-1], {"E": {"status": "INSUFFICIENT_DATA"}}, models))
        later = list(_decisions(pairs, {"E": {"status": "EVALUATED"}}, models))
        self.assertEqual([r["E"]["side"] for r in early], ["short"] * 79)
        self.assertEqual([r["E"]["side"] for r in early], [r["E"]["side"] for r in later[:-1]])
        self.assertFalse(early[0]["E"]["evaluated"])

    def test_regime_side_breakdown_keeps_both_baseline_and_selected_directions(self):
        from quant_lab.models import compare
        records = [pair(0), pair(1), pair(2, "trend")]
        result = compare(records, [forecast([1, -1, -1])])
        self.assertEqual(result["byRegime"]["range"]["bySide"]["short"]["correct30"], 1)
        self.assertEqual(result["byRegime"]["range"]["byOriginalSide"]["long"]["locked"], 2)
        self.assertEqual(result["byRegime"]["trend"]["bySide"]["short"]["correct30"], 1)

    def test_partial_results_and_unlocks_are_not_published(self):
        def broken(path):
            (path/"data").write_text("partial")
            raise ValueError("missing prices")

        for operation in [broken, lambda path: {"ordersEnabled": True}]:
            target = self.base/"result"
            with self.assertRaises(ValueError):
                publish(target, operation)
            self.assertFalse(target.exists())

    def test_single_removal_does_not_gain_extra_observations_from_missing_input(self):
        a = forecast([-1, -1, -1])
        b = forecast([-1, 1, -1], [True, False, True])
        inputs = {"early": [np.ones(3, np.int8)]}
        with patch("quant_lab.study.HOLDOUT", 0):
            mixed = _hybrid(inputs, {"B": [a], "F": [b]}, ["B", "F"])
            subset, = _hybrid(inputs, {"B": [a]}, ["B"], ablation=True, reference=mixed)
        self.assertEqual(list(subset.side), [-1, 1, -1])
        np.testing.assert_array_equal(subset.ready, mixed[0].ready)

    def test_synthetic_public_exports_replay_through_every_factor_and_single_removals(self):
        # This is an independent adverse price path, never the real-data result.
        symbol, pair_id = e.SWAPS[0], "BTC/USDT:USDT"
        n = FIRST + 30*120
        native = np.zeros(n, dtype=np.int8)
        indices = np.arange(FIRST-30*210, n, 30)
        native[indices] = 1
        regime = np.ones(n, dtype=np.int8)
        regime[indices[::2]] = 2
        bars = np.tile([100., 101., 90., 100., 10.], (n, 1))
        bars[:, 0] -= np.arange(n)*.00005
        streams = {kind: [] for kind in ("trades", "depth", "oi", "funding", "candles")}
        for index in indices:
            now = int(e.START + index*MINUTE)
            for age in reversed(range(5)):
                trade = dict(timestamp=now-age*MINUTE-20, symbol=pair_id, id=len(streams["trades"])+1,
                             price=100, side="buy", cost=125000)
                streams["trades"].append(dict(receivedAtMs=now-10, data=trade))
            for age in (6, 1):
                data = dict(timestamp=now-age*MINUTE, symbol=pair_id, openInterestAmount=1000-age)
                streams["oi"].append(dict(receivedAtMs=now-10, data=data))
            tick = dict(timestamp=now-1000, symbol=pair_id)
            streams["depth"].append(dict(receivedAtMs=now-10, data=dict(tick, bids=[[99, 1]], asks=[[101, 1]])))
            streams["funding"].append(dict(receivedAtMs=now-10, data=dict(tick, fundingRate=.0001)))
            for age in (2, 1):
                data = dict(ohlcv=[now-age*MINUTE, 100, 101, 99, 100, 12], symbol=pair_id)
                streams["candles"].append(dict(receivedAtMs=now, data=data))
        archives = []
        for kind, rows in streams.items():
            file, out = self.base/(kind+".jsonl"), self.base/kind
            file.write_text("".join(json.dumps(row)+"\n" for row in rows))
            ingest(file, out, "ccxt-binance" if kind == "candles" else "ccxt-okx", symbol, kind)
            archives.append(out)
        _, sources = public_inputs(archives)
        inputs = dict(markets=[SimpleNamespace(symbol=symbol, bars=bars)],
                      pools=[SimpleNamespace(regime=regime)], early=[native])
        with patch("quant_lab.study._settled", return_value=()), patch(
                "socket.socket.connect", side_effect=AssertionError("network forbidden")):
            models, quality = fit_groups(inputs, sources, self.base)
        for key in "BCDEF":
            self.assertEqual(quality[symbol][key]["OK"], 120)
            self.assertEqual(models[key][0].side[FIRST], -1)
        self.assertTrue(models["G"][0].ready[FIRST])
        with gzip.open(self.base/"training.jsonl.gz", "rt") as records:
            rows = [json.loads(line) for line in records]
        self.assertEqual({row["group"] for row in rows}, {*"BCDEFG", "B-minus-price", "B-minus-volume"})
        for row in rows:
            if row["group"] == "B-minus-price":
                self.assertEqual(row["features"], ["rvol"])
            if row["group"] == "B-minus-volume":
                self.assertFalse(set(row["features"]) & {"rvol", "logNotional", "impactBpsPerMillion"})
        self.assertTrue(all(row["lastLabelMinute"] < row["testMinute"] for row in rows))
        with patch("quant_lab.study.HOLDOUT", FIRST):
            for omitted in [None, *"BCDEF"]:
                active = [key for key in "BCDEF" if key != omitted]
                fit, = _hybrid(inputs, models, active, ablation=omitted is not None)
                self.assertEqual(fit.side[FIRST], -1)
                np.testing.assert_array_equal(fit.side[:FIRST], native[:FIRST])
