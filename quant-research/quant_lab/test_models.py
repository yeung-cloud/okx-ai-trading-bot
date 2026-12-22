import unittest

import numpy as np

from quant_lab.models import Forecast, combine, compare, counterfactuals, qualified, walk
from quant_lab.legacy import e


def case():
    n = 3 * 1440 + 60
    native = np.zeros(n, dtype=np.int8)
    indices = np.arange(30, n - 30, 30)
    native[indices] = 1
    tags = np.ones(n, dtype=np.int8)
    tags[indices[::2]] = 2
    bars = np.tile([100., 100., 100., 100., 1.], (n, 1))
    bars[:, 0] -= np.arange(n) * .001
    values = np.ones((len(indices), 2))
    return dict(indices=indices, native=native, tags=tags, bars=bars, matrix=values, first=2880)


def pair(i, tag="range"):
    return dict(symbol=e.SWAPS[0], entry=e.iso(e.START + i*60000), entryIndex=str(i),
                regime=tag, baseline="long", move15="", move30="-1", move60="0")


def forecast(sides, ready=None):
    ready = ready if ready is not None else [True] * len(sides)
    return Forecast(np.asarray(sides), np.asarray(ready), [])


class ModelTests(unittest.TestCase):
    def test_walk_purges_boundary_and_does_not_see_future(self):
        data = case()
        model = walk(**data)
        self.assertLess(model.history[0]["lastLabelMinute"], 2880)
        self.assertEqual(model.history[0]["labelCount"], 94)
        self.assertEqual(model.side[2880], -1)
        self.assertTrue(model.ready[2880])
        data["bars"][2880:, 0] = 500.
        self.assertEqual(model.side[2880], walk(**data).side[2880])
        np.testing.assert_array_equal(abs(model.side), abs(data["native"]))

    def test_split_and_missing_features_do_not_trigger_when_insufficient(self):
        data = case()
        divided = walk(**data, separate=True)
        self.assertEqual(set(x["regime"] for x in divided.history), {"trend", "range"})
        self.assertFalse(divided.ready.any())
        np.testing.assert_array_equal(divided.side, data["native"])
        data["matrix"][data["indices"] == 2880] = np.nan
        model = walk(**data)
        self.assertFalse(model.ready[2880])
        self.assertEqual(model.side[2880], 1)
        self.assertEqual(model.side[2910], -1)

    def test_combination_only_after_prior_validation_and_fallback_on_no_consensus(self):
        base = np.ones(4, dtype=np.int8)
        b = forecast([-1, -1, -1, -1])
        c = forecast([-1, -1, 1, -1], [True, True, True, False])
        combined = combine(base, [b, c], start=1)
        self.assertEqual(list(combined.side), [1, -1, 1, 1])
        self.assertEqual(list(combined.ready), [False, True, True, False])
        with self.assertRaises(ValueError):
            combine(base, [b], start=1)
        self.assertEqual(list(combine(base, [b], start=1, ablation=True).side), [1, -1, -1, -1])

    def test_validation_gate_rejects_higher_drawdown_or_failed_stress_and_ignores_later_results(self):
        old = {"net": -30, "drawdownPct": 4}
        good = {"net": 1, "drawdownPct": 3}
        base = dict(validation=old, validationStress=old)
        portfolio = dict(validation=good.copy(), validationStress=good.copy(), outOfSample=old)
        scores = dict(availableScored30=100, gained30=50, lost30=10)
        self.assertTrue(qualified(scores, portfolio, base))
        portfolio["validation"]["unverifiedEntries"] = 1
        self.assertFalse(qualified(scores, portfolio, base))
        portfolio["validation"]["unverifiedEntries"] = 0
        portfolio["validation"]["drawdownPct"] = 5
        self.assertFalse(qualified(scores, portfolio, base))
        portfolio["validation"]["drawdownPct"] = 3
        portfolio["validationStress"]["net"] = -31
        self.assertFalse(qualified(scores, portfolio, base))
        self.assertFalse(qualified(dict(scores, availableScored30=79), base, base))

    def test_all_locked_rows_retained_and_correct_denominators(self):
        records = [pair(0), pair(1, "transition"), pair(2, "trend")]
        out = compare(records, [forecast([-1, 1, 1], [True, False, False])])
        self.assertEqual((out["locked"], out["eligible"], out["available"]), (3, 2, 1))
        self.assertEqual((out["missing15"], out["flat60"], out["scored30"], out["correct30"]), (3, 3, 3, 1))
        self.assertIsNone(out["accuracy15Pct"])
        self.assertEqual((out["gained30"], out["lost30"]), (1, 0))
        self.assertEqual(out["byRegime"]["range"]["correct30"], 1)
        self.assertEqual(out["bySide"]["short"]["locked"], 1)
        self.assertEqual(out["bySymbol"][e.SWAPS[0]]["locked"], 3)
        for sides in ([0, 1, 1], [-1, -1, 1]):
            with self.assertRaises(ValueError):
                compare(records, [forecast(sides)])

    def test_rejections_and_ai_disagreement_are_independent_diagnostics(self):
        pairs = [pair(1), pair(2)]
        seen = [row.copy() for row in pairs]
        common = {"symbol": e.SWAPS[0], "entry": pairs[0]["entry"], "observedAtMs": e.START+59999}
        ai = dict(common, kind="AI_DISAGREE", side="short")
        late = dict(ai, entry=pairs[1]["entry"], observedAtMs=e.START+120000)
        result = counterfactuals(pairs, [ai, dict(common, kind="REJECT"), late])
        self.assertEqual(result["late"], 1)
        self.assertEqual(result["AI_DISAGREE"]["correct30"], 1)
        self.assertEqual(result["REJECT"]["correct30"], 0)
        self.assertEqual(pairs, seen)
        with self.assertRaises(ValueError):
            counterfactuals(pairs, [ai, ai])
        self.assertIsNone(counterfactuals(pairs, [])["AI_DISAGREE"])
