"""Chronological, purged factor experiments with fixed entry opportunities."""
from collections import defaultdict
from dataclasses import dataclass

import numpy as np

from .legacy import FIRST, decide, e
from .public import MINUTE


HORIZONS = (15, 30, 60)
POLICY = decide.POLICY


@dataclass
class Forecast:
    side: np.ndarray
    ready: np.ndarray
    history: list


def walk(indices, native, tags, bars, matrix, *, first=FIRST, separate=False):
    """One symbol. Refit every week using resolved 30m labels from the prior 180 days.

    Unlike a filter, insufficient history, stale inputs or weak scores all
    preserve the original side. Fit on candidates, never portfolio outcomes.
    """
    side = native.copy()
    ready = np.zeros(len(native), bool)
    history = []
    width = POLICY["labelMinutes"]
    step = POLICY["refitDays"] * 1440
    valid = np.isfinite(matrix).all(axis=1)
    if not valid.any():
        return Forecast(side, ready, history)
    if (np.any(np.diff(indices) <= 0) or np.any(abs(native[indices]) != 1)
            or not np.isin(tags[indices], decide.TAGS).all()):
        raise ValueError("unsafe training opportunities")
    sign = native[indices, None]
    # Estimate continuation for a long or a short, using only this group's
    # measurements and original direction. Standardization is fitted inside
    # decide.fit on training rows, never on the full period.
    x = np.column_stack((sign, matrix, matrix * sign))
    for split in range(first, len(native), step):
        left = split - POLICY["trainingDays"]*1440
        test_window = (indices >= split) & (indices < split + step)
        train_window = (indices >= left) & (indices + width < split)
        for tag in (decide.TAGS if separate else (None,)):
            usable = valid if tag is None else valid & (tags[indices] == tag)
            test = np.flatnonzero(test_window & usable)
            if not len(test):
                continue
            train = np.flatnonzero(train_window & usable)
            train = train[np.unique(indices[train]//width, return_index=True)[1]]
            j = indices[train]
            liquid = (bars[j, 4] > 0) & (bars[j+width, 4] > 0)
            train, j = train[liquid], j[liquid]
            record = dict(testMinute=split, regime=decide.LABEL[tag] if tag else "pooled",
                          labelCount=len(train), lastLabelMinute=int(j[-1]+width) if len(j) else None)
            history.append(record)
            if len(train) < POLICY["minLabels"]:
                continue
            y = np.sign(bars[j+width, 0] - bars[j, 0]) * native[j]
            weights, bias = decide.fit(x[train], y)
            scores = x[test] @ weights + bias
            if not np.isfinite(scores).all():
                raise ValueError("invalid forecast")
            ready[indices[test]] = True
            side[indices[test[scores < -POLICY["margin"]]]] *= -1
            record.update(weights=weights.tolist(), bias=bias)
    return Forecast(side, ready, history)


def combine(base, members, start, *, ablation=False):
    if len(members) < (1 if ablation else 2):
        raise ValueError("need at least two independently validated inputs")
    ready = np.logical_and.reduce([m.ready for m in members])
    ready[:start] = False
    vote = np.sum([m.side for m in members], axis=0)
    side = base.copy()
    # Ties, unready inputs and protected regimes preserve the native direction.
    side[ready & (vote*base < 0)] *= -1
    return Forecast(side, ready, [])


def qualified(scores, portfolio, original):
    """H has a frozen selection boundary. Never inspect final-period results."""
    return (scores["availableScored30"] >= POLICY["minLabels"]
            and scores["gained30"] > scores["lost30"]
            and all(not portfolio[key].get("unverifiedEntries") and not original[key].get("unverifiedEntries") and
                    portfolio[key]["net"] >= original[key]["net"] and
                    portfolio[key]["drawdownPct"] <= original[key]["drawdownPct"]
                    for key in ("validation", "validationStress")))


def _scores(rows):
    totals = {"locked": len(rows), "eligible": 0, "changed": 0, "available": 0}
    for n in HORIZONS:
        for field in ("scored", "correct", "flat", "missing", "gained", "lost", "availableScored"):
            totals[field+str(n)] = 0
    for row, side, available in rows:
        eligible = row["regime"] in ("trend", "range")
        totals["eligible"] += eligible
        totals["available"] += int(available and eligible)
        totals["changed"] += side != row["baseline"]
        for n in map(str, HORIZONS):
            result = row["move"+n]
            if result in ("", "0"):
                totals[("flat" if result == "0" else "missing")+n] += 1
                continue
            if result not in ("-1", "1"):
                raise ValueError("invalid outcome")
            label = "long" if result == "1" else "short"
            correct, old = label == side, label == row["baseline"]
            totals["scored"+n] += 1
            totals["correct"+n] += correct
            totals["gained"+n] += correct and not old
            totals["lost"+n] += old and not correct
            totals["availableScored"+n] += int(available and eligible)
    for n in map(str, HORIZONS):
        sample = totals["scored"+n]
        totals["accuracy"+n+"Pct"] = 100 * totals["correct"+n] / sample if sample else None
    return totals


def prediction(row, models):
    model = models[e.SWAPS.index(row["symbol"])]
    i = int(row["entryIndex"])
    direction = int(model.side[i])
    if direction not in (-1, 1):
        raise ValueError("abstention at a frozen opportunity")
    side = "long" if direction > 0 else "short"
    if side != row["baseline"] and (row["regime"] not in ("trend", "range") or not model.ready[i]):
        raise ValueError("changed protected or unavailable direction")
    return side, bool(model.ready[i])


def _grouped(rows, field):
    groups = defaultdict(list)
    for item in rows:
        groups[item[1] if field == "side" else item[0][field]].append(item)
    return groups


def _side_counts(rows):
    return {name: {key: _scores(group) for key, group in _grouped(rows, field).items()}
            for field, name in (("side", "bySide"), ("baseline", "byOriginalSide"))}


def compare(records, models):
    rows = [(row, *prediction(row, models)) for row in records]
    summary = _scores(rows)
    summary.update(_side_counts(rows))
    summary["bySymbol"] = {k: _scores(v) for k, v in _grouped(rows, "symbol").items()}
    summary["byRegime"] = {k: {**_scores(v), **_side_counts(v)} for k, v in _grouped(rows, "regime").items()}
    return summary


def counterfactuals(records, decisions):
    """A pre-existing, anonymized rejection or disagreement is a diagnostic only.

    The input is never routed to a forecaster, entry selector or portfolio.
    """
    index = {(row["symbol"], row["entry"]): row for row in records}
    groups = {"AI_DISAGREE": [], "REJECT": []}
    late = 0
    seen = set()
    for event in decisions:
        kind = event["kind"]
        fields = {"kind", "symbol", "entry", "observedAtMs"}
        if kind == "AI_DISAGREE":
            fields.add("side")
        key = event["symbol"], event["entry"]
        if kind not in groups or set(event) != fields or key not in index or (key, kind) in seen:
            raise ValueError("invalid, duplicate or unknown counterfactual")
        seen.add((key, kind))
        row = index[key]
        if type(event["observedAtMs"]) is not int or event["observedAtMs"] <= 0:
            raise ValueError("invalid counterfactual clock")
        if event["observedAtMs"] >= e.START + int(row["entryIndex"])*MINUTE:
            late += 1
            continue
        side = event.get("side", row["baseline"])
        if side not in ("long", "short") or kind == "AI_DISAGREE" and side == row["baseline"]:
            raise ValueError("invalid alternate side")
        groups[kind].append((row, side, True))
    return dict(late=late, **{k: _scores(v) if v else None for k, v in groups.items()})
