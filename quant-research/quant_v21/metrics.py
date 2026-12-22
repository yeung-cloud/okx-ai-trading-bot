"""Strict offline evidence checks. All percentiles are nearest ranks over individual samples."""
from collections import Counter, defaultdict
import csv
from hashlib import sha256
import json
import math


GROUP = ("case", "agents", "rest_ms", "window_ms")
OUTCOMES = ("ALLOWED", "MISSED", "RISK_REJECTED", "EXPIRED_REJECTED", "MARKET_REJECTED")
WIDTHS = (100, 250, 500, 1000, 2000, 5000)


def require(condition, reason):
    if not condition:
        raise ValueError(reason)


def digest(data):
    return sha256(json.dumps(data, sort_keys=True, allow_nan=False, ensure_ascii=False,
                             separators=(",", ":")).encode()).hexdigest()


def latency(samples):
    data = sorted(float(x) for x in samples)
    if not data:
        return None
    require(all(math.isfinite(x) and x >= 0 for x in data), "invalid latency")
    n = len(data)
    return dict(n=n, mean=round(math.fsum(data) / n, 6), maximum=data[-1],
                **{f"p{p}": data[(p * n - 1) // 100] for p in (50, 90, 95, 99)})


def fields(line):
    result = {}
    for token in line.split():
        key, sep, value = token.partition("=")
        require(key and sep and value and key not in result, "bad key or value")
        result[key] = value
    require(result, "no data")
    return result


def checked_tsv(path):
    require(path.is_file() and not path.is_symlink(), "missing or linked table")
    with path.open(encoding="utf-8", newline="") as source:
        reader = csv.DictReader(source, delimiter="\t", strict=True)
        names = reader.fieldnames
        require(names and all(names) and len(names) == len(set(names)), "bad headers")
        rows = list(reader)
    require(rows and all(None not in r and None not in r.values() for r in rows), "empty or ragged table")
    return rows


def group_by(rows, keys):
    groups = defaultdict(list)
    for row in rows:
        groups[tuple(row[k] for k in keys)].append(row)
    return groups


def unique(rows, keys):
    result = {tuple(r[k] for k in keys): r for r in rows}
    require(len(result) == len(rows), f"duplicate key {keys}")
    return result


def identity(rows):
    return unique([row for row in rows if row["case"] != "WINDOW"], GROUP + ("trial", "agent"))


def compare_records(before, after):
    old, new = identity(before), identity(after)
    require(old and old.keys() == new.keys(), "fixed event inputs or counts differ")
    for key in old:
        require(old[key] == new[key], f"execution changed for {key}")
    return dict(records=len(old), sha256=digest([old[k] for k in sorted(old)]))


def check_against_stages(raw, stages):
    keys = GROUP + ("stage",)
    grouped = group_by(raw, keys)
    summaries = unique(stages, keys)
    require(grouped and grouped.keys() == summaries.keys(), "missing stages")
    for key, rows in grouped.items():
        value = latency(int(r["elapsed_ns"]) / 1e6 for r in rows)
        summary = summaries[key]
        require(value["n"] == int(summary["n"]), f"sample count changed {key}")
        for stat in ("p50", "p90", "p95", "p99", "mean", "maximum"):
            column = "max_ms" if stat == "maximum" else stat + "_ms"
            # Java prints six decimals, rounding a mean of half a nanosecond can differ by one ns.
            delta = abs(float(summary[column]) - value[stat])
            require(delta <= (1.00001e-6 if stat == "mean" else 1e-9), f"changed {key} {column}")


def window(rows):
    require(rows and len({r["width"] for r in rows}) == 1, "mixed window")
    unique(rows, ("phase",))
    counts = Counter()
    for row in rows:
        outcome = row["outcome"]
        require(outcome in OUTCOMES, "unknown outcome or late send")
        counts[outcome] += 1
        require(row["raw"] == "2" and row["legal"] == "1", "missing paired legal control")
        posts, evaluated, detected = (int(row[k]) for k in ("posts", "evaluated", "detected"))
        require(0 <= posts <= evaluated <= detected <= 1 and posts == (outcome == "ALLOWED"),
                "impossible submission")
        close = float(row["actualClose"])
        require(math.isfinite(close) and close > 0, "missing actual close")
        if posts:
            require(0 <= float(row["postMs"]) < min(float(row["width"]), close), "late send")
        else:
            require(row["postMs"] == "NA", "time of nonexistent post")
    totals = {k: sum(int(r[k]) for r in rows) for k in ("raw", "legal", "detected", "evaluated", "posts")}
    totals.update({k.lower(): counts[k] for k in OUTCOMES if k != "ALLOWED"})
    totals["post_ms"] = latency(row["postMs"] for row in rows if row["posts"] == "1")
    totals["actual_close_ms"] = latency(row["actualClose"] for row in rows)
    return totals


def transport(rows):
    unique(rows, ("ms", "trial"))
    for r in rows:
        sent = r["status"] == "SENT"
        require(sent or r["status"].endswith("STALE"), "unexpected transport status")
        require((r["post"] != "NA") == (r["ack"] != "NA") == sent, "bad transport chronology")
        if sent:
            require(float(r["post"]) <= float(r["decision"]), "post after completion")
    return dict(attempts=len(rows), submitted=sum(r["status"] == "SENT" for r in rows),
                outcomes=dict(Counter(r["status"] for r in rows)),
                call_counts=dict(Counter(r["calls"] for r in rows)),
                **{k+"_ms": latency(r[k] for r in rows if r[k] != "NA")
                   for k in ("post", "decision", "ack", "cumulativeWait")})


def count_check(samples, events, counts):
    """Reconcile the individual traces to their counts. Refusals never become missed opportunities."""
    raw = Counter(tuple(r[k] for k in GROUP) for r in events)
    grouped = group_by(samples, GROUP)
    totals = unique(counts, GROUP)
    require(grouped.keys() == raw.keys() == totals.keys(), "missing input groups")
    for key, rows in grouped.items():
        n = totals[key]
        outcomes = Counter(row["outcome"] for row in rows)
        require(not set(outcomes).difference(OUTCOMES), "unknown outcome or late order")
        for row in rows:
            require(row["eligible"] in ("true","false"), "missing eligibility")
            require(int(row["posts"]) == (row["outcome"] == "ALLOWED"), "wrong order count")
            if row["posts"] == "1":
                require(row["eligible"] == "true" and row["risk_check"] == "1", "uncleared order")
                require(0 <= int(row["post_ms"]) - int(row["eval_ms"]) <= 5000, "expired order")
        expected = dict(legal=sum(r["eligible"] == "true" for r in rows), raw_book_events=raw[key],
                        allowed_on_time=outcomes["ALLOWED"], posted_late=0,
                        **{k.lower():outcomes[k] for k in OUTCOMES[1:]})
        width = int(key[3])
        for stat, col in (("detected","detected_ms"), ("evaluated","eval_ms")):
            expected[stat] = sum(r["eligible"] == "true" and 0 <= int(r[col]) and
                                 (width == 0 or int(r[col]) < width) for r in rows)
        for k, value in expected.items():
            require(int(n[k]) == value, f"bad count {key} {k}")
    return totals
