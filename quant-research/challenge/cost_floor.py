"""Fixed-path attribution of existing V1/V2 ledgers. Never simulates a new order.

python3 -B quant-research/challenge/cost_floor.py
All inputs are local. Each ledger and its subgroups are analyzed independently.
"""
from collections import defaultdict
import csv
from datetime import datetime, timezone
import hashlib
import json
import math
from pathlib import Path
import statistics

BASE = Path(__file__).resolve().parents[2] / ".data" / "fund"
LEDGERS = {"rolling", "bear", "stress", "impulse", "retest", "exhaustion", "earlier", "recent"}
SLIP = {"BTC-USDT-SWAP": .0001, "ETH-USDT-SWAP": .0005}
FEE = .0005


def require(ok, detail):
    if not ok:
        raise ValueError(detail)


def check(a, b, label):
    require(math.isfinite(a) and math.isclose(a, b, rel_tol=1e-10, abs_tol=1e-8),
            f"{label}: {a} != {b}")


def parse_time(text):
    value = datetime.fromisoformat(text)
    require(value.utcoffset() == timezone.utc.utcoffset(None), f"expected UTC: {text}")
    return value


def decompose(row, scale):
    """Undo adverse price adjustments on both sides. Preserve size and funding."""
    sign = {"long": 1, "short": -1}[row["side"]]
    slip = scale * SLIP[row["symbol"]]
    entry, close, qty, fees, paid, net = (float(row[k]) for k in
        ("entryEstimate", "exitEstimate", "units", "fee", "funding", "net"))
    require(all(0 < n < math.inf for n in (entry, close, qty)), "invalid size or price")
    ref_in = entry / (1 + sign*slip)
    ref_out = close / (1 - sign*slip)
    ref_volume = qty*(ref_in+ref_out)
    filled_volume = qty*(entry+close)
    gross = sign*qty*(ref_out-ref_in)
    slippage = ref_volume*slip
    check(fees, filled_volume*scale*FEE, "fee")
    check(gross-slippage-fees-paid, net, "cost bridge")
    return dict(entry=row["entry"], symbol=row["symbol"], regime=row["regime"],
                side=row["side"], gross=gross, fees=fees, slippage=slippage,
                funding=paid, net=net, turnover=ref_volume, feeBase=filled_volume)


def summary(rows):
    def total(key):
        return math.fsum(row[key] for row in rows)

    gross, fee, slip, funding, net, volume, filled = map(total,
        ("gross", "fees", "slippage", "funding", "net", "turnover", "feeBase"))

    def bps(amount, basis=volume):
        return 10000*amount/basis if basis else None

    return dict(trades=len(rows), referenceTurnover=volume, gross=gross, fees=fee,
                slippage=slip, fundingPaid=funding, net=net,
                breakEvenAllCostsBps=bps(gross),
                breakEvenFeeAndSlipBps=bps(gross-funding),
                modeledFeeAndSlipBps=bps(fee+slip),
                modeledFeeBps=bps(fee, filled), modeledSlippageBps=bps(slip),
                breakEvenFeeAtModeledSlipBps=bps(gross-funding-slip, filled),
                netEdgeBps=bps(net))


def group(rows, key):
    groups = defaultdict(list)
    for row in rows:
        groups[key(row)].append(row)
    return {k: summary(v) for k,v in sorted(groups.items())}


def stability(rows, start, end):
    require(rows, "no impulse trades")
    by_month = group(rows, lambda x: x["entry"][:7])
    months = (end.year-start.year)*12 + end.month-start.month
    by_year = group(rows, lambda x: x["entry"][:4])
    for year in range(start.year, end.year+1):
        by_year.setdefault(str(year), summary([]))
    winners = sorted((x for x in rows if x["net"] > 0), key=lambda x: -x["net"])
    positive = math.fsum(x["net"] for x in winners)
    removed = {}
    for count in (1, 3, 5):
        if count <= len(winners):
            keep = [row for row in rows if row not in winners[:count]]
            removed[str(count)] = dict(
                shareOfPositiveNetPct=100*math.fsum(x["net"] for x in winners[:count])/positive,
                remaining=summary(keep))
    return dict(firstEntry=rows[0]["entry"], lastEntry=rows[-1]["entry"],
                months=months, activeMonths=len(by_month), idleMonths=months-len(by_month),
                positiveGrossMonths=sum(r["gross"] > 0 for r in by_month.values()),
                positiveNetMonths=sum(r["net"] > 0 for r in by_month.values()),
                medianActiveMonthNet=statistics.median(r["net"] for r in by_month.values()),
                netWinningTrades=len(winners), medianTradeNet=statistics.median(r["net"] for r in rows),
                largestNetWinner=winners[0] if winners else None, excludingTopNetWinners=removed,
                byEntryYear=by_year, byActiveEntryMonth=by_month)


def ledger(path, cfg, spec):
    scale = spec["scale"]
    require(scale in (1, 2), "unknown fee/slippage scale")
    sha = hashlib.sha256(path.read_bytes()).hexdigest()
    if "ledgerSha256" in spec:
        require(sha == spec["ledgerSha256"], f"{path.name} checksum mismatch")
    start, end = (parse_time(spec[k]) for k in ("start", "endExclusive"))
    equity = cfg["capital"]
    items = []
    last_exit = None
    with path.open(newline="", encoding="utf-8") as f:
        for row in csv.DictReader(f):
            entry, close = parse_time(row["entry"]), parse_time(row["exit"])
            require(start <= entry <= close < end and (last_exit is None or entry > last_exit),
                    f"{path.name}: time boundary or overlap")
            last_exit = close
            check(float(row["equityBefore"]), equity, "opening equity")
            item = decompose(row, scale)
            items.append(item)
            equity += item["net"]
            check(float(row["equityAfter"]), equity, "closing equity")
    totals = summary(items)
    require(len(items) == spec["strategy"]["trades"], "trade count")
    check(totals["net"], cfg["capital"]*spec["strategy"]["returnPct"]/100, "ledger net")
    out = dict(ledger=path.name, sha256=sha, start=spec["start"], endExclusive=spec["endExclusive"],
               feeBpsPerSide=FEE*scale*10000,
               slippageBpsPerSide={sym: cost*scale*10000 for sym,cost in SLIP.items()},
               totals=totals, bySymbol=group(items, lambda x: x["symbol"]),
               byRegime=group(items, lambda x: x["regime"]),
               bySymbolAndRegime=group(items, lambda x: x["symbol"]+"/"+x["regime"]))
    if spec["key"] == "impulse":
        out["stability"] = stability(items, start, end)
    return out


def run():
    main, challenge = BASE / "results", BASE / "challenge" / "results"
    v1, v2 = [json.loads((p / "report.json").read_text(encoding="utf-8")) for p in (main,challenge)]
    for report in (v1, v2):
        require(report["status"] == "BLOCKED" and report["ordersEnabled"] is False, "research only")
    require(v1["config"] == v2["config"], "fund settings changed")
    check(v1["feesPerSide"]["swap"], FEE, "fee assumption")
    for sym, slip in SLIP.items():
        check(v1["slippagePerSide"][sym], slip, "slippage assumption")
    baseline = dict(key="v1", start=v1["start"], endExclusive=v1["endExclusive"],
                    scale=1, strategy=v1["strategyPath"])
    result = {"v1": ledger(main/"trades.csv", v1["config"], baseline)}
    require(len(v2["metrics"]) == len(LEDGERS) and {m["key"] for m in v2["metrics"]} == LEDGERS,
            "unexpected challenge ledgers")
    for spec in v2["metrics"]:
        key = spec["key"]
        result[key] = ledger(challenge/(key+".csv"), v2["config"], spec)
    return dict(method="FIXED_PATH_ATTRIBUTION", ordersEnabled=False, currency="USDT",
                notes=[
                    "各账簿分别核算。仅反推已记录成交估算中的价差和成本，保留原交易时点、方向、数量和退出路径。没有改费率重跑策略。",
                    "单边基点按开、平两侧参考名义金额合计加权。盈亏平衡总成本为毛利除以参考成交额乘 10000，手续费和滑点可承受额度另扣已记录资金费。负数表示即使免收对应成本也无法保本。",
                    "单独手续费按含滑点的开平名义金额计。币种和行情分组使用原始入场标签，无交易时基点为空。缺失历史资金费未补造，仅使用账本已记金额。",
                    "稳定性按 UTC 入场年月归属，移除净盈利最高的交易后不重算后续仓位。年度和月份是原路径的分解，各次独立诊断不拼接成组合业绩。"
                ], ledgers=result)


if __name__ == "__main__":
    try:
        print(json.dumps(run(), ensure_ascii=False, allow_nan=False, indent=2))
    except (OSError, ValueError, ArithmeticError, KeyError, csv.Error) as error:
        raise SystemExit(f"COST CHECK FAILED: {error}")
