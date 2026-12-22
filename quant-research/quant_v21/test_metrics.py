"""Failures must stay visible, including unsubmitted and invalid signals."""
import unittest
from pathlib import Path
from tempfile import TemporaryDirectory

from .metrics import (latency, fields, window, identity, transport, check_against_stages,
                      checked_tsv, compare_records)
from .runner import fresh, environment, pinned_sources


class ExecutionReportTest(unittest.TestCase):
    def test_nearest_rank_uses_every_sample_and_keeps_tail(self):
        report = latency(range(100, 0, -1))
        self.assertEqual(report, dict(n=100, mean=50.5, p50=50, p90=90, p95=95, p99=99, maximum=100))
        self.assertEqual(latency([12, 11])["p50"], 11)
        self.assertIsNone(latency([]))
        for bad in [-1, float("inf"), float("nan")]:
            with self.assertRaises(ValueError):
                latency([0.0, bad])

    def test_wall_time_uses_legal_controls_and_counts_every_refusal(self):
        rows = [fields("width=100 phase=35 raw=2 legal=1 actualClose=103.1 detected=1 evaluated=1 posts=1 "
                       "postMs=50.3 outcome=ALLOWED"),
                fields("width=100 phase=135 raw=2 legal=1 actualClose=100.1 detected=0 evaluated=0 posts=0 "
                       "postMs=NA outcome=MISSED"),
                fields("width=100 phase=235 raw=2 legal=1 actualClose=100.4 detected=1 evaluated=1 posts=0 "
                       "postMs=NA outcome=RISK_REJECTED")]
        result = window(rows)
        self.assertEqual([result[x] for x in ("raw","legal","detected","evaluated","posts","missed",
                                              "risk_rejected","expired_rejected","market_rejected")],
                         [6, 3, 2, 2, 1, 1, 1, 0, 0])
        self.assertEqual(result["post_ms"]["mean"], 50.3)
        for change in [dict(postMs="100.0"),dict(evaluated="0"),dict(legal="0"),dict(posts="2"),
                       dict(outcome="POSTED_LATE"),dict(outcome="UNCLASSIFIED")]:
            with self.assertRaises(ValueError):
                window([dict(rows[0], **change)])
        with self.assertRaises(ValueError):
            window(rows + rows[:1])

    def test_transport_does_not_subtract_overlapping_calls_or_impute_timeout(self):
        r = fields("ms=500 trial=0 calls=18 cumulativeWait=9003.1234 decision=6111.248 post=NA ack=NA status=STALE")
        t = transport([r])
        self.assertEqual((t["attempts"],t["submitted"],t["decision_ms"]["p50"]), (1,0,6111.248))
        self.assertIsNone(t["post_ms"])
        self.assertIsNone(t["ack_ms"])
        self.assertNotIn("local_ms",t)
        for invalid in [dict(status="SENT"),dict(post="0"),dict(ack="2")]:
            with self.assertRaises(ValueError):
                transport([dict(r,**invalid)])

    def test_repeated_key_cannot_mask_a_failure(self):
        for line in ["x=1 x=2", "x=1 error", "=1", ""]:
            with self.assertRaises(ValueError):
                fields(line)

    def test_recompute_stage_from_raw_nanoseconds(self):
        group = dict(case="SINGLE",agents="1",rest_ms="0",window_ms="0",stage="strategy")
        raw = [dict(group,elapsed_ns="1000000"),dict(group,elapsed_ns="2000000")]
        stages = [dict(group,n="2",mean_ms="1.5",p50_ms="1",p90_ms="2",p95_ms="2",p99_ms="2",max_ms="2")]
        check_against_stages(raw,stages)
        for changed in [stages+stages,[],[dict(stages[0],p99_ms="1")],[dict(stages[0],n="1")]]:
            with self.assertRaises(ValueError):
                check_against_stages(raw,changed)

    def test_strategy_order_or_stop_change_is_not_parity(self):
        row = dict(case="SINGLE",agents="1",rest_ms="0",window_ms="0",trial="1",agent="1",symbol="BTC",stop="1.51")
        self.assertEqual(len(identity([row])),1)
        self.assertEqual(compare_records([row],[row])["records"],1)
        for other in [[dict(row,stop="1.52")],[],[row,row],[dict(row,agent="3")]]:
            with self.assertRaises(ValueError):
                compare_records([row],other)
        # A newly discovered event is reported in a separate table, never fixed-time parity.
        self.assertEqual(compare_records([row],[row,dict(row,case="WINDOW")])["records"],1)

    def test_no_empty_or_truncated_tables(self):
        with TemporaryDirectory() as d:
            path=Path(d)/"timing.tsv"
            for data in ["", "a\tb\n", "a\tb\n1\n","a\ta\n1\t2\n","a\tb\n1\t2\t3\n"]:
                path.write_text(data)
                with self.assertRaises(ValueError):
                    checked_tsv(path)

    def test_only_safe_new_output_locations(self):
        with TemporaryDirectory() as d:
            root=Path(d)
            (root/"other").mkdir()
            (root/"link").symlink_to(root/"other")
            for name in ["..", "/tmp", "../other", "", "other", "link", "x/y", ".env"]:
                with self.assertRaises((ValueError, FileExistsError)):
                    fresh(root, name)
            self.assertEqual(fresh(root, "smoke-1"), root/"smoke-1")
            with self.assertRaises(ValueError):
                fresh(root/"link","invalid")

    def test_sanitized_h2_no_parent_credentials(self):
        env = environment()
        self.assertFalse(any(x.startswith(("OKX_", "QUANT_", "AWS_")) for x in env))
        self.assertTrue(env["SPRING_DATASOURCE_URL"].startswith("jdbc:h2:mem:"))
        self.assertIn("-Dhttps.proxyPort=1",env["JAVA_TOOL_OPTIONS"])

    def test_zip_path_and_hash_are_validated_before_use(self):
        import zipfile
        from hashlib import sha256
        with TemporaryDirectory() as d:
            path = Path(d)/"test.zip"
            with zipfile.ZipFile(path,"w") as z:
                z.writestr("pom.xml","abc")
            digest=sha256(b"abc").hexdigest()
            self.assertEqual(pinned_sources(path,{"pom.xml":digest}),{"pom.xml":b"abc"})
            for bad in [{"pom.xml":"0"*64},{"pom.xml":digest,"src/other":digest}]:
                with self.assertRaises(ValueError):
                    pinned_sources(path,bad)
            with zipfile.ZipFile(path,"a") as z:
                z.writestr("../other","abc")
            with self.assertRaises(ValueError):
                pinned_sources(path,{"pom.xml":digest,"../other":digest})
