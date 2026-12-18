"""Read-only reconciliation of independent challenge ledgers. No strategy imports.

Every period starts at the configured capital. Only the trade-close drawdown
floor can be reconstructed without the path of the open positions. A successful
audit does not attest to execution prices, the spot benchmark or eligibility.
"""
import argparse
from collections import Counter
import csv
from datetime import datetime, timedelta
import hashlib
import json
import math
from pathlib import Path
import statistics
from zoneinfo import ZoneInfo

UTC_DAY = timedelta(days=1)
MINUTE = timedelta(minutes=1)
DUBLIN = ZoneInfo("Europe/Dublin")
HERE = Path(__file__).resolve().parent
RULES = ("impulse", "retest", "exhaustion")
PERIODS = {
    "rolling": ("2021-12-01", "2026-12-01", "2021-09-01"),
    "stress": ("2021-12-01", "2026-12-01", "2021-09-01"),
    "bear": ("2022-01-01", "2023-01-01", "2021-09-01"),
    "earlier": ("2021-04-01", "2021-09-01", "2021-03-25"),
    "recent": ("2026-12-01", "2026-12-14", "2026-11-24"),
}
PERIODS.update(dict.fromkeys(RULES, PERIODS["rolling"]))
COLUMNS = set(("entry exit entryIndex exitIndex symbol side regime units leverage "
               "entryEstimate exitEstimate fee funding net minutes stop plannedLoss "
               "equityBefore equityAfter reason policy").split())


def require(ok, detail):
    if not ok:
        raise ValueError(detail)


def compare(actual, expected, key):
    require(math.isfinite(expected) and math.isclose(actual, expected, abs_tol=1e-8, rel_tol=1e-10),
            f"{key} {actual} != {expected}")


def timestamp(value):
    stamp = datetime.fromisoformat(value)
    require(stamp.utcoffset() == timedelta(0) and not (stamp.second or stamp.microsecond),
            f"bad UTC candle time {value}")
    return stamp


def cap(rule, base, ceiling):
    fixed, pct = rule.get("amount"), rule.get("percent")
    require(fixed is not None or pct is not None, "missing limit")
    require(fixed is None or 0 < fixed < 1e12, "bad absolute limit")
    require(pct is None or 0 < pct <= 100, "bad percentage limit")
    return min(fixed if fixed is not None else math.inf, base * min(pct or ceiling, ceiling) / 100)


def frozen_bytes(folder, root, expected_digest):
    """Custom output may be next to a different generation of the frozen walk."""
    for parent in dict.fromkeys((folder.parent, root / "pit-v1", root)):
        path = parent / "frozen.json"
        if path.is_file():
            raw = path.read_bytes()
            if hashlib.sha256(raw).hexdigest() == expected_digest:
                return raw
    raise ValueError("freeze checksum")


def selection(folder, report):
    """Check the frozen walk and the first-fold-only outside diagnostic."""
    root = HERE.parents[1] / ".data/fund/challenge"
    frozen = json.loads(frozen_bytes(folder, root, report["frozenSha256"]))
    require(frozen["config"] == report["config"] and frozen["protocol"]["ordersEnabled"] is False,
            "configuration changed")
    require(frozen["protocol"] == json.loads((HERE / "protocol.json").read_text()), "protocol changed")
    months = {}
    for i, fold in enumerate(frozen["folds"]):
        def month_at(offset):
            year, month = divmod(2021*12+11+offset, 12)
            return f"{year:04d}-{month+1:02d}-01T00:00:00+00:00"
        require((fold["train"],fold["test"],fold["endExclusive"]) ==
                (month_at(max(i-4,-3)),month_at(i),month_at(i+1)), "training/test boundary mismatch")
        scores = fold["training"]
        require(set(scores) == set(RULES) and all(math.isfinite(s["score"]) for s in scores.values()),
                "training score missing")
        ranked = sorted(RULES, key=lambda key: -scores[key]["score"])
        qualified = [k for k in ranked if scores[k]["trades"] >= 8 and scores[k]["score"] > 0]
        choice = qualified[0] if qualified else "cash"
        require(fold["selected"] == choice and fold["best"] == ranked[0], "training selection mismatch")
        months[fold["test"][:7]] = choice
        if i == 0:
            require(frozen["diagnostic"] == report["selection"] == (qualified or ranked)[0],
                    "outside test must use the first training window")
    require(len(months) == 60 and Counter(months.values()) == report["selectionMonths"],
            "incomplete frozen walk")
    return months


def verify_period(cfg, period, rows, months, outside):
    start, end = (timestamp(period[k]) for k in ("start", "endExclusive"))
    origin = timestamp(period["origin"])
    key = period["key"]
    require((start.date().isoformat(), end.date().isoformat(), origin.date().isoformat()) == PERIODS[key]
            and origin.hour == origin.minute == 0, "wrong window")
    require(start < end and start.hour == start.minute == end.hour == end.minute == 0,
            "expected complete UTC days")
    scale = period["scale"]
    require(scale == (2 if key == "stress" else 1), "cost multiplier")
    initial = float(cfg["capital"])
    require(0 < initial < 1e12 and 1 <= cfg["minLeverage"] <= cfg["maxLeverage"] <= 100,
            "invalid fund parameters")
    balance = peak = day_open = initial
    last_exit, risk_date = start - MINUTE, None
    daily, policies = {}, Counter()
    active, intervals, regimes = set(), set(), Counter()
    overruns = 0
    fees = funding = worst = 0.0
    n = 0
    for n, row in enumerate(rows, 1):
        label = f"trade {n}"
        require(None not in row and None not in row.values(), label + " malformed CSV")
        entry = timestamp(row["entry"])
        exit_at = timestamp(row["exit"])
        require(start <= entry <= exit_at < end and entry > last_exit, label + " outside period or overlap")
        hold = (exit_at-entry)//MINUTE
        max_hold = 30 if row["regime"] == "nervous" else 60
        require(entry.minute%5 == 0 and hold == int(row["minutes"]) <= max_hold, label + " holding time")
        require(entry-origin == int(row["entryIndex"])*MINUTE and
                exit_at-origin == int(row["exitIndex"])*MINUTE, label + " source index")
        require(5 <= entry.hour%8 * 60 + entry.minute < 420, label + " settlement exclusion")
        interval = (row["symbol"], entry.date(), entry.hour//8)
        require(interval not in intervals, label + " duplicate 8h entry")
        intervals.add(interval)
        month = row["entry"][:7]
        active.add(month)
        regimes[row["regime"]] += 1
        require(entry.date() == exit_at.date(), label + " UTC daily mark unavailable")
        day = entry.astimezone(DUBLIN).date()
        require(day == exit_at.astimezone(DUBLIN).date(), label + " crossed a risk day")
        if day != risk_date:
            day_open, risk_date = balance, day
        last_exit = exit_at
        require(row["symbol"] in ("BTC-USDT-SWAP", "ETH-USDT-SWAP")
                and row["regime"] in ("calm", "ranging", "nervous")
                and row["policy"].strip(), label + " inadmissible entry")
        expected = key if key in RULES else outside if key in ("earlier","recent") else months[month]
        require(row["policy"] == expected and expected in RULES, label + " policy mismatch")
        policies[row["policy"]] += 1
        direction = {"long": 1, "short": -1}[row["side"]]
        fill, close, qty, stop, planned, carry = (float(row[k]) for k in
            ("entryEstimate", "exitEstimate", "units", "stop", "plannedLoss", "funding"))
        require(all(0 < x < math.inf for x in (fill, close, qty, stop, planned))
                and (fill-stop)*direction > 0 and math.isfinite(carry), label + " size or stop")
        lev = int(row["leverage"])
        require(cfg["minLeverage"] <= lev <= cfg["maxLeverage"] and qty*fill <= balance+1e-8,
                label + " exposure")
        compare(float(row["equityBefore"]), balance, label+" opening equity")
        fee = (fill+close)*qty*.0005*scale
        compare(float(row["fee"]), fee, label+" fees")
        fraction = .5 if row["regime"] == "nervous" else 1.
        require(planned < balance*.01*fraction and
                planned <= fraction*min(cap(cfg["trade"],balance,1),200)+1e-8,
                label+" single-loss cap")
        slip = (.0001 if row["symbol"].startswith("BTC") else .0005)*scale
        charge = (fill + stop*(1+slip))*.0005*scale + stop*slip + fill*slip/(1-slip)
        compare(planned, (abs(fill-stop)+charge)*qty, label+" projected loss")
        # Realized peaks alone give a necessary but not sufficient drawdown test.
        require(balance-planned/fraction > max(day_open-cap(cfg["daily"],day_open,3),
                                      peak-cap(cfg["drawdown"],peak,15)), label+" remaining risk")
        pnl = direction*qty*(close-fill)-fee-carry
        compare(float(row["net"]), pnl, label+" net")
        overruns += -float(row["net"]) > planned+1e-8
        fees += fee
        funding += carry
        balance += pnl
        compare(float(row["equityAfter"]), balance, label+" closing equity")
        require(balance > 0, label+" exhausted account")
        peak = max(peak, balance)
        worst = max(worst, 1-balance/peak)
        daily[exit_at.date()] = balance

    stats = period["strategy"]
    require(regimes == period["perRegime"] and len(active) == period["activeMonths"], "activity mismatch")
    compare(period["fees"], fees, "cumulative fees")
    compare(period["funding"], funding, "cumulative funding")
    require(period["stopOverruns"] == overruns, "unexpected overshoot count")
    require(stats["trades"] == n, "unexpected trade count")
    compare(stats["returnPct"], 100*(balance/initial-1), "return percentage")
    require(100*worst-1e-8 <= stats["drawdownPct"] <= 100, "drawdown below realized floor")
    prev = initial
    changes = []
    for day in range((end-start).days):
        nav = daily.get((start+day*UTC_DAY).date(), prev)
        changes.append(nav/prev-1)
        prev = nav
    sigma = statistics.stdev(changes) if len(changes)>1 else 0
    if sigma > 1e-12:
        compare(stats["sharpe"], statistics.mean(changes)*math.sqrt(365)/sigma, "Sharpe")
    else:
        require(stats["sharpe"] is None, "undefined Sharpe")
    if not n:
        compare(stats["drawdownPct"], 0, "idle drawdown")
    return dict(trades=n, net=balance-initial, fees=fees, funding=funding,
                realizedDrawdownFloorPct=worst*100, days=len(changes), policies=dict(policies))


def check_folder(folder):
    report = json.loads((folder/"report.json").read_text(encoding="utf-8"))
    require(report["status"] == "BLOCKED" and report["ordersEnabled"] is False,
            "research lock missing")
    months = selection(folder, report)
    summaries = {}
    for period in report["metrics"]:
        key = period["key"]
        require(key in PERIODS and key not in summaries, "bad period key")
        path = folder/(key+".csv")
        require(path.resolve().parent == folder.resolve(), "ledger outside results folder")
        require(hashlib.sha256(path.read_bytes()).hexdigest() == period["ledgerSha256"], key+" checksum")
        with path.open(newline="", encoding="utf-8") as f:
            reader = csv.DictReader(f)
            names = reader.fieldnames or []
            require(COLUMNS.issubset(names) and len(names) == len(set(names)), key+" invalid header")
            try:
                summaries[key] = verify_period(report["config"], period, reader, months, report["selection"])
            except (ValueError, KeyError, ArithmeticError) as error:
                raise ValueError(f"{key}: {error}") from error
    require(set(summaries) == set(PERIODS), "missing independent windows")
    return {"audit": "RECONCILED", "ordersEnabled": False, "periods": summaries}


if __name__ == "__main__":
    command = argparse.ArgumentParser(description=__doc__)
    command.add_argument("results", type=Path)
    try:
        print(json.dumps(check_folder(command.parse_args().results), ensure_ascii=False, indent=2, allow_nan=False))
    except (OSError, ValueError, TypeError, KeyError, ArithmeticError, csv.Error) as error:
        raise SystemExit(f"AUDIT FAILED: {error}")
