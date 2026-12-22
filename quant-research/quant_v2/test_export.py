from pathlib import Path
import tempfile
from types import SimpleNamespace
import unittest
from unittest.mock import patch

import numpy as np

from quant_v2.export import artifacts, build_rows, export, verify
from quant_v2.rows import Funding
from quant_v2.test_rows import sample
from quant_lab.features import price_volume


def fixture():
    bars, locked, ledger = sample()
    market = SimpleNamespace(symbol=locked["symbol"], bars=bars, slip=.0001,
                             feature=SimpleNamespace(regime=np.ones(40, int)))
    signals = np.ones(len(bars), dtype=int)
    inputs = dict(markets=[market], early=[signals], late=[signals])
    return dict(inputs=inputs, locked=[locked], ledger=[ledger], windows={"training": (0, 100)},
                features={market.symbol: {80: price_volume(bars, 80, .01).values}},
                contracts={market.symbol: .01}, funding={market.symbol: Funding({}, 0, len(bars), ())})


class ExportTests(unittest.TestCase):
    def test_java_contract_separates_features_fees_outcomes_and_full_ledger(self):
        data = fixture()
        row, = build_rows(**data)
        self.assertEqual((row["symbol"], row["entryMs"], row["entryIndex"]),
                         ("BTC-USDT-SWAP", 1630459200000, 80))
        self.assertEqual((row["feeBps"], row["slippageBps"]), (5., 1.))
        self.assertEqual((row["period"], row["regime"], row["baseline"]), ("training", "trend", "long"))
        self.assertTrue(row["eligible"])
        self.assertEqual(row["features"]["rvol"], 2.)
        self.assertIn("return5Bps", row["features"])
        self.assertEqual(row["ledger"], data["ledger"][0])
        self.assertFalse(any(key in row["features"] for key in ("exit", "net", "return30Bps")))
        self.assertIsNone(row["lowLiquidity"])

    def test_no_inner_join_drops_protected_or_missing_features(self):
        data = fixture()
        data["locked"][0].update(regime="transition", A=dict(ready=False, side="long", evaluated=True))
        data["ledger"][0]["regime"] = "transition"
        data["features"]["BTC-USDT-SWAP"] = {}
        protected, = build_rows(**data)
        self.assertFalse(protected["eligible"])
        self.assertTrue(protected["features"])
        data = fixture()
        data["inputs"]["markets"][0].bars[70, 4] = 0
        data["features"]["BTC-USDT-SWAP"][80] = None
        missing, = build_rows(**data)
        self.assertTrue(missing["eligible"])
        self.assertIsNone(missing["features"])
        self.assertEqual(missing["featureStatus"], "ZERO_VOLUME")

    def test_rejects_wrong_or_missing_prior_measurement_instead_of_imputing(self):
        for original in ({}, {80: None}, {80: {"rvol": 500}}):
            data = fixture()
            data["features"]["BTC-USDT-SWAP"] = original
            with self.subTest(original=original), self.assertRaisesRegex(ValueError, "feature"):
                list(build_rows(**data))

    def test_ledger_result_changes_cannot_enter_the_predictor(self):
        data = fixture()
        before, = build_rows(**data)
        data["ledger"][0] = dict(data["ledger"][0], net=123, exitIndex=95)
        data["inputs"]["markets"][0].bars[95, 0] = 100.1
        after, = build_rows(**data)
        self.assertNotEqual(before["return15Bps"], after["return15Bps"])
        self.assertEqual(before["features"], after["features"])

    def test_publish_fresh_then_recompute_even_if_local_data_is_self_consistent(self):
        packet = artifacts(b'{"entryIndex":1}\n', {"schema": "fixture"}, {"rows": 1})
        replacement = artifacts(b'{"entryIndex":2}\n', {"schema": "fixture"}, {"rows": 1})
        with tempfile.TemporaryDirectory() as base, patch("quant_v2.export.generate", return_value=packet):
            folder = Path(base) / "batch"
            export(folder)
            self.assertEqual(verify(folder)["rows"], 1)
            with self.assertRaises(FileExistsError):
                export(folder)
            for name, content in replacement.items():
                (folder/name).write_bytes(content)
            with self.assertRaisesRegex(ValueError, "mismatch"):
                verify(folder)

    def test_failure_before_publication_does_not_leave_a_partial_run(self):
        with tempfile.TemporaryDirectory() as base, patch("quant_v2.export.generate", side_effect=ValueError("drift")):
            folder = Path(base) / "batch"
            with self.assertRaisesRegex(ValueError, "drift"):
                export(folder)
            self.assertFalse(folder.exists())
