from copy import deepcopy
from pathlib import Path
import tempfile
import unittest

from quant_v2.freeze import compare_ledger, compare_risk, compare_labels, checked, record_sha


def row():
    return dict(symbol="BTC-USDT-SWAP", side="long", originalSide="long", regime="trend",
                entryIndex=10, exitIndex=20, entry="a", exit="b", entryEstimate=100., exitEstimate=103.,
                stop=99., finalStop=99.5, target=103., units=.1, leverage=1, plannedLoss=.05,
                equityBefore=1000., equityAfter=1000.27, riskFactor=1., fee=.01, funding=0.,
                slippage=.02, gross=.3, net=.27, reason="target")


class FreezeTests(unittest.TestCase):
    def test_horizon_pair_hashes_include_missing_and_flat_slots_and_exact_decision_keys(self):
        locked = [dict(symbol="ETH-USDT-SWAP", entryIndex="17", baseline="short",
                       move15="", move30="0", move60="-1")]
        rows = [dict(symbol="ETH-USDT-SWAP", entryIndex=17, baseline="short",
                     return15Bps=None, return30Bps=0., return60Bps=-1.23)]
        proof = compare_labels(locked, rows)
        self.assertEqual(list(proof), ["15", "30", "60"])
        for horizon in proof.values():
            self.assertEqual(horizon["matched"], 1)
            self.assertEqual(horizon["before"], horizon["after"])
        for changed in (dict(return15Bps=0.), dict(return30Bps=None), dict(return60Bps=.1),
                        dict(baseline="long"), dict(entryIndex=18), dict(symbol="BTC-USDT-SWAP")):
            with self.subTest(changed=changed), self.assertRaises(ValueError):
                compare_labels(locked, [dict(rows[0], **changed)])

    def test_field_digests_freeze_size_side_protection_risk_and_expenses(self):
        original = [row(), dict(row(), entryIndex=30)]
        after = deepcopy(original)
        comparison = compare_ledger(original, after)
        self.assertEqual(comparison["matched"], 2)
        self.assertEqual(comparison["beforeSha256"], comparison["afterSha256"])
        self.assertEqual(set(comparison["fields"]), set(row()))
        for field, versions in comparison["fields"].items():
            self.assertEqual(versions["before"], record_sha([r[field] for r in original]))
            self.assertEqual(versions["before"], versions["after"])

    def test_changed_deleted_reordered_or_extra_fields_cannot_pass(self):
        original = [row(), dict(row(), entryIndex=30)]
        for key in ("symbol", "side", "originalSide", "regime", "entryIndex", "exitIndex",
                    "units", "leverage", "stop", "finalStop", "target", "plannedLoss", "fee",
                    "funding", "slippage", "net", "equityBefore", "equityAfter", "riskFactor"):
            with self.subTest(key=key), self.assertRaisesRegex(ValueError, key):
                compare_ledger(original, [dict(row(), **{key: "drift"}), original[1]])
        for after in (original[:1], original[::-1], [dict(row(), extra="x"), original[1]],
                      [{k:v for k,v in row().items() if k != "target"}, original[1]]):
            with self.assertRaises(ValueError):
                compare_ledger(original, after)

    def test_change_to_cost_or_nested_risk_stops_before_publication(self):
        base = dict(risk={"capital": 1000., "trade": {"percent": .005}}, feePerSide=.0005,
                    slippagePerSide={"BTC-USDT-SWAP": .0001})
        proof = compare_risk(base, deepcopy(base))
        self.assertEqual(proof["before"], proof["after"])
        for key in ("risk", "feePerSide", "slippagePerSide"):
            changed = deepcopy(base)
            if key == "risk":
                changed[key]["trade"]["percent"] = .006
            else:
                changed[key] = 0
            with self.assertRaisesRegex(ValueError, key):
                compare_risk(base, changed)

    def test_mismatch_or_symlink_fails_closed(self):
        with tempfile.TemporaryDirectory() as folder:
            target = Path(folder) / "record.json"
            target.write_text('{"a":1}')
            self.assertEqual(checked(target, record_sha({"a": 1})), {"a": 1})
            with self.assertRaises(ValueError):
                checked(target, "0"*64)
            alias = target.with_name("alias")
            alias.symlink_to(target)
            with self.assertRaises(ValueError):
                checked(alias, record_sha({"a": 1}))
