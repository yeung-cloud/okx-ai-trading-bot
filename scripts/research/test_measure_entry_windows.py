"""Negative tests for the optional latency experiment. No network, orders or database."""
import copy
import unittest
from measure_entry_windows import compare, sample


def row(version, *, width=250, phase=35, delay=10):
    return {
        "version": version, "width": width, "phase": phase, "delay": delay,
        "closedNs": width * 1_000_000 + 50_000, "evalNs": 36_000_000,
        "bookNs": 110_000_000, "postNs": 220_000_000, "finishNs": 221_000_000,
        "protectedNs": 220_600_000, "checks": 1, "approved": True, "posts": 1, "calls": 18,
        "signal": "long", "order": "same", "reason": "SENT", "protected": True,
        "simulation": True, "withdrawnAtSend": False, "delayNs": 181_500_000,
    }


class OutcomeTest(unittest.TestCase):
    def test_before_close_is_timely_and_waits_overlap(self):
        self.assertEqual(sample(row("V2")), "IN_TIME")

    def test_legacy_submitted_after_withdrawal_is_not_a_captured_opportunity(self):
        old = row("V1", width=100)
        old.update(bookNs=80_000_000, withdrawnAtSend=True)
        self.assertEqual(sample(old), "AFTER_WITHDRAWAL")
        current = dict(old, version="V2")
        with self.assertRaises(ValueError):
            sample(current)

    def test_late_local_delivery_cannot_make_a_post_timely(self):
        self.assertEqual(sample(dict(row("V2"), closedNs=251_000_000,postNs=250_500_000,
                                     protectedNs=252_000_000,finishNs=253_000_000)), "LATE_DELIVERY")

    def test_rejections_are_not_counted_as_posts_or_as_timer_misses(self):
        blocked = dict(row("V2"), approved=False, posts=0, checks=0, calls=14,
                       postNs=None, protectedNs=None, protected=False, order=None,
                       reason="ENTRY_SIGNAL_DRIFT", finishNs=300_000_000)
        self.assertEqual(sample(blocked), "QUOTE_CHANGED")
        self.assertEqual(sample(dict(blocked,evalNs=251_000_000,bookNs=260_000_000)), "TIMER_MISS")
        self.assertEqual(sample(dict(blocked,reason="ENTRY_SIGNAL_STALE")), "EXPIRED")

    def test_incomplete_unprotected_or_unauthorized_results_fail(self):
        for edit in (dict(approved=False), dict(checks=0), dict(protected=False), dict(simulation=False),
                     dict(phase=-1), dict(posts=2), dict(delayNs=0), dict(postNs=None), dict(signal=""),
                     dict(absolute_closing_time=0)):
            with self.subTest(edit=edit), self.assertRaises(ValueError):
                sample(dict(row("V2"), **edit))

    def test_pairing_does_not_hide_changed_orders_or_missing_trials(self):
        grid = {(250,35,10)}
        a,b = row("V1"),row("V2")
        self.assertEqual(compare([a],[b],grid)["V2"]["totals"]["IN_TIME"], 1)
        for edited in ([], [dict(b,order="other")], [dict(b,signal="other")], [dict(b,phase=535)],
                       [b, copy.deepcopy(b)], [dict(b,version="V1")]):
            with self.subTest(candidate=edited), self.assertRaises(ValueError):
                compare([a],edited,grid)
