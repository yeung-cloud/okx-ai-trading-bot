"""Small, isolated checks of the before/after evidence and OOS windows."""
from datetime import datetime, timedelta, timezone
from hashlib import sha256
from pathlib import Path
from tempfile import TemporaryDirectory
import unittest

from quant_v2.compare import (allow_classes, audit_pair, compare_sources, stats, time_window, verify_snapshot)
from quant_v2.freeze import encode


TIME = datetime(2026, 11, 22, tzinfo=timezone.utc)


def pair(t=TIME, protected=False):
    row = dict(entryMs=int(t.timestamp()*1000), symbol="BTC-USDT-SWAP", period="outOfSample",
               baseline="long", regime="transition" if protected else "trend", eligible=not protected)
    predicted = dict(at=t.isoformat(), symbol=row["symbol"], programSide="LONG", regime=row["regime"].upper(),
                     eligible=row["eligible"], period=row["period"], windows={})
    for h in (15, 30, 60):
        row[f"return{h}Bps"] = 22.
        row[f"funding{h}Bps"] = 0.
        sample = dict(programBps=10., mathBps=0., retainedBps=10., stressBps=0., retainedChanged=False)
        predicted["windows"][str(h)] = dict(availableAt=(t+timedelta(minutes=h+1)).isoformat(),
                trainedThrough=(t-timedelta(minutes=1)).isoformat(), retained="LONG", direction="FLAT",
                outcome=dict(moveBps=22., fundingBps=0., known=sample, noSettlement=sample))
    return row, predicted


class BeforeAfterTests(unittest.TestCase):
    def test_current_and_historical_portfolio_sources_are_both_pinned(self):
        from quant_v2.compare import PORTFOLIO, SOURCE, CURRENT_SOURCE, replay_sources
        self.assertEqual(set(SOURCE), set(CURRENT_SOURCE))
        self.assertEqual(len(SOURCE), 4)
        self.assertEqual(SOURCE[PORTFOLIO], "a624e58e857ff28f094deabfaa76669fbba4806ba8712ea09f543d11e9d0d2b3")
        self.assertEqual(CURRENT_SOURCE[PORTFOLIO], "d48e94998cae82ed94ae9545cb127e838e783d04b430d9531cce0bceb42732f7")
        old, new = replay_sources()
        self.assertEqual([p for p in old if old[p] != new[p]], [PORTFOLIO])
        for code, hashes in ((old, SOURCE), (new, CURRENT_SOURCE)):
            self.assertEqual({k: sha256(v).hexdigest() for k, v in code.items()}, hashes)

    def test_replay_rejects_changes_in_either_portfolio_and_in_the_common_model(self):
        from quant_v2 import compare
        from unittest.mock import patch
        paths = [compare.FROZEN_PORTFOLIO, compare.ROOT / compare.PORTFOLIO,
                 compare.ROOT / compare.RESEARCH / "math/EdgeEngine.java"]
        read = Path.read_bytes
        for changed in paths:
            with self.subTest(changed=changed):
                def drift(path):
                    return read(path) + (b" " if path == changed else b"")
                with patch.object(Path, "read_bytes", drift):
                    with self.assertRaisesRegex(ValueError, "reference changed"):
                        compare.replay_sources()

    def test_pinned_snapshot_allows_only_a_later_java_source_inventory(self):
        with TemporaryDirectory() as name:
            directory = Path(name)
            frozen = dict(javaSourceComparison={"current": 1}, matched=9487,
                          isolatedResearchRun={"productionExecutorLoaded": False})
            payload = encode(frozen) + b"\n"
            digest = sha256(payload).hexdigest()
            (directory/"compare.json").write_bytes(payload)
            (directory/"compare.sha256").write_text(digest+"\n")
            self.assertTrue(verify_snapshot(directory, frozen, None))
            later = dict(frozen, javaSourceComparison={"current": 2})
            with self.assertRaises(ValueError):
                verify_snapshot(directory, later, None)
            self.assertFalse(verify_snapshot(directory, later, digest))
            with self.assertRaises(ValueError):
                verify_snapshot(directory, later, "0"*64)
            with self.assertRaises(ValueError):
                verify_snapshot(directory, dict(later, matched=0), digest)
            with self.assertRaises(ValueError):
                verify_snapshot(directory, dict(later, isolatedResearchRun={}), digest)

    def test_trusted_snapshot_never_masks_a_change_to_an_inventoried_replay(self):
        with TemporaryDirectory() as name:
            directory = Path(name)
            run = dict(productionExecutorLoaded=False, verifiedReportSha256="same")
            inventory = dict(current=3, currentResearchRun=run)
            payload = encode(dict(javaSourceComparison=inventory, matched=9487)) + b"\n"
            digest = sha256(payload).hexdigest()
            (directory/"compare.json").write_bytes(payload)
            (directory/"compare.sha256").write_text(digest+"\n")
            later = dict(javaSourceComparison=dict(inventory, current=4), matched=9487)
            self.assertFalse(verify_snapshot(directory, later, digest))
            for drift in (dict(current=4), dict(inventory, currentResearchRun=dict(run, verifiedReportSha256="changed"))):
                with self.assertRaises(ValueError):
                    verify_snapshot(directory, dict(later, javaSourceComparison=drift), digest)

    def test_executors_have_a_separate_source_comparison(self):
        result = compare_sources({"A.java": "1", "B.java": "2"}, {"B.java": "3", "C.java": "4"})
        self.assertEqual(result["removed"], ["A.java"])
        self.assertEqual(result["added"], ["C.java"])
        self.assertEqual(result["modified"]["B.java"], {"before": "2", "after": "3"})
        self.assertNotEqual(result["beforeSha256"], result["afterSha256"])

    def test_replay_class_whitelist_rejects_any_application_or_execution_dependency(self):
        names = ["research.shadow." + name for name in ("ShadowPortfolio", "math.EdgeEngine",
                                                       "math.ProbabilityEngine", "offline.ShadowReplay")]
        prefix = "com.example.quant."
        expected = [prefix+name for name in names]
        self.assertEqual(allow_classes(expected+[expected[0]+"$Sample"]), sorted(expected))
        for change in (expected[:-1], expected+[prefix+"agent.execution.AutoTradeService"],
                       expected+[prefix+"QuantAssistantApplication"]):
            with self.assertRaises(ValueError):
                allow_classes(change)

    def test_ledger_time_and_protected_side_are_reconciled_separately_from_math(self):
        source, audit = pair(protected=True)
        audit_pair(source, audit)
        for change in (dict(trainedThrough=TIME.isoformat()), dict(retained="SHORT"),
                       dict(availableAt=TIME.isoformat())):
            source, audit = pair(protected=True)
            audit["windows"]["30"].update(change)
            with self.subTest(change=change), self.assertRaises(ValueError):
                audit_pair(source, audit)
        source, audit = pair()
        audit["programSide"] = "SHORT"
        with self.assertRaises(ValueError):
            audit_pair(source, audit)

    def test_unobserved_archive_tail_and_unknown_funding_are_never_scored_as_zero(self):
        known = pair()
        absent = pair(TIME+timedelta(days=2))
        absent[0]["funding30Bps"] = None
        absent[1]["windows"]["30"]["outcome"].update(known=None, fundingBps=None)
        end = TIME+timedelta(days=30)
        selected = time_window([pair(TIME-timedelta(minutes=1)),known,absent,pair(end)], end,
                               TIME+timedelta(days=22))
        self.assertEqual(selected["coveredDays"],22)
        self.assertEqual(selected["missingDays"],8)
        self.assertEqual(selected["opportunities"],2)
        thirty = selected["windows"]["30"]
        self.assertEqual(thirty["known"]["scored"],1)
        self.assertEqual(thirty["noSettlementScenario"]["scored"],2)
        self.assertEqual(thirty["unknownFunding"],1)
        self.assertEqual(thirty["known"]["mathMeanBps"],0.)
        self.assertIsNone(thirty["known"]["nonFlatMeanBps"])

    def test_boundary_labels_are_not_known_at_the_window_end(self):
        source, audit = pair()
        cutoff = TIME + timedelta(minutes=31)
        missing = stats([(source,audit)],30,cutoff)
        self.assertEqual(missing["immature"],1)
        self.assertIsNone(missing["known"]["programMeanBps"])
        self.assertEqual(stats([(source,audit)],15,cutoff)["known"]["scored"],1)
