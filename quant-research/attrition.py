"""Read-only attribution of a single out-of-sample replay, excluding restart experiments.

Run with python3 -B quant-research/attrition.py .data/fund/results
"""
import argparse
import csv
from collections import Counter, defaultdict
from datetime import datetime, timedelta, timezone
import json
import math
from pathlib import Path


def timestamp(raw):
    value = datetime.fromisoformat(raw)
    if value.tzinfo is None:
        raise ValueError("Timestamps must include a timezone")
    return value.astimezone(timezone.utc)


def money(row, rates):
    """Undo the two adverse price multipliers on this fixed trade path only."""
    side = {"long": 1, "short": -1}[row["side"]]
    slip = rates[row["symbol"]]
    size = float(row["units"])
    entry = float(row["entryEstimate"])
    exit_price = float(row["exitEstimate"])
    if not 0 <= slip < 1 or min(size, entry, exit_price) <= 0:
        raise ValueError("Invalid quantity, estimate or slippage")
    entry_reference = entry / (1 + side * slip)
    exit_reference = exit_price / (1 - side * slip)
    gross = side * size * (exit_reference - entry_reference)
    adjusted = side * size * (exit_price - entry)
    fee, funding, net = (float(row[k]) for k in ("fee", "funding", "net"))
    if not math.isclose(adjusted - fee - funding, net, abs_tol=1e-8):
        raise ValueError(f"Trade P&L mismatch at {row['entry']}")
    return dict(grossBeforeCosts=gross, slippage=gross-adjusted, grossAfterSlippage=adjusted,
                fees=fee, fundingPaid=funding, totalCosts=gross-net, net=net)


def summary(rows):
    keys = ("grossBeforeCosts", "slippage", "grossAfterSlippage", "fees",
            "fundingPaid", "totalCosts", "net")
    return dict(trades=len(rows), **{k: round(math.fsum(r[k] for r in rows), 8) for k in keys})


def attribute(folder):
    report = json.loads((folder / "report.json").read_text(encoding="utf-8"))
    if report["mode"] != "OFFLINE_RESEARCH" or report["ordersEnabled"] is not False:
        raise ValueError("Expected an isolated research report")
    start, end = (timestamp(report[k]) for k in ("start", "endExclusive"))
    capital = report["config"]["capital"]
    before = capital
    by_day = {}
    next_day = start
    with (folder / "equity.csv").open(encoding="utf-8", newline="") as f:
        for row in csv.DictReader(f):
            boundary = timestamp(row["endUtcExclusive"])
            if boundary != next_day + timedelta(days=1):
                raise ValueError("Missing or repeated equity day")
            after = float(row["researchEquity"])
            if not math.isfinite(after) or after <= 0:
                raise ValueError("Invalid daily equity")
            by_day[next_day.date().isoformat()] = (after-before, 100 * (after/before-1))
            before, next_day = after, boundary
    if not by_day or next_day != end:
        raise ValueError("Incomplete equity range")
    months = {day[:7] for day in by_day}
    entries = Counter()
    exits = Counter()
    regimes, symbols = defaultdict(list), defaultdict(list)
    values = []
    overrun = []
    ambiguous = same_bar = 0
    first = last = None
    with (folder / "trades.csv").open(encoding="utf-8", newline="") as f:
        for row in csv.DictReader(f):
            t, u = timestamp(row["entry"]), timestamp(row["exit"])
            if not start <= t <= u < end:
                raise ValueError("Trade outside test range")
            first = t if first is None else min(t, first)
            last = u if last is None else max(u, last)
            entries[t.date().isoformat()] += 1
            exits[row["reason"]] += 1
            ambiguous += {"True": 1, "False": 0}[row["ambiguous"]]
            same_bar += t == u
            trade = money(row, report["slippagePerSide"])
            values.append(trade)
            regimes[row["regime"]].append(trade)
            symbols[row["symbol"]].append(trade)
            excess = -trade["net"] - float(row["plannedLoss"])
            if excess > 1e-8:
                overrun.append(excess)
    if (len(values) != report["strategyPath"]["trades"] or
            not math.isclose(math.fsum(v["net"] for v in values), before-capital, abs_tol=1e-6)):
        raise ValueError("Trade count or aggregate P&L mismatch")
    monthly = Counter()
    for day, count in entries.items():
        monthly[day[:7]] += count
    worst = min(by_day, key=lambda d: by_day[d][0])
    busiest = max(monthly, key=monthly.get) if monthly else None
    return dict(
        mode="OFFLINE_RESEARCH", status=report["status"], currency="USDT",
        start=report["start"], endExclusive=report["endExclusive"], barMinutes=report["barMinutes"],
        slippagePerSide=report["slippagePerSide"], totals=summary(values),
        regimes={k: summary(regimes[k]) for k in report["regimes"]},
        symbols={k: summary(v) for k, v in symbols.items()},
        exitReasons=dict(exits), stops=exits["stop"], bothStopAndTarget=ambiguous,
        entryExitSameBar=same_bar, lossesAbovePlan=len(overrun),
        lossesAbovePlanTotal=round(math.fsum(overrun), 8),
        worstDayUtc=dict(day=worst, net=round(by_day[worst][0], 8), returnPct=round(by_day[worst][1], 8)),
        activity=dict(firstEntry=first.isoformat() if first else None,
                      lastExitBar=last.isoformat() if last else None,
                      days=len(by_day), daysWithoutEntries=len(by_day)-len(entries),
                      months=len(months), monthsWithoutEntries=len(months)-len(monthly),
                      busiestMonth=busiest,
                      busiestMonthSharePct=round(100*monthly[busiest]/len(values), 4) if values else None,
                      entriesByMonth=dict(sorted(monthly.items()))),
        notes=[
            "只分析连续样本外主账。以 UTC 入场日和入场月统计活跃度，最差日按净值减少金额排序。",
            "滑点按报告中的单边比例反推。毛损益固定原交易时点与数量，仅去除价格滑点，不代表无成本重跑。",
            "入场参考价取信号后的开盘价。止损按触发价与跳空开盘价中较差者，止盈按目标价与跳空开盘价中较优者，定时与风险退出按对应开盘价，窗口期末按收盘价。均为估算。",
            "同根进出不代表实际持仓零分钟。超预算指本次估算净亏损超过下单前的预计亏损。资金费正数表示支出，负数表示收入。",
        ])


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("folder", type=Path)
    print(json.dumps(attribute(parser.parse_args().folder), ensure_ascii=False, allow_nan=False, indent=2))
