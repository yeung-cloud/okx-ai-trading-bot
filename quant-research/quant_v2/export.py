"""Export fixed opportunities without editing V1, executing orders or calling a service."""
from collections import Counter
from hashlib import sha256
import json

from .freeze import (BASE_SHA, MANIFEST_SHA, ROOT, _minute, compare_labels, encode, pinned, records,
                     reproduce)
from .rows import ACTIVE, HORIZONS, Funding, check_pair, outcome, prior_context, signal_count, split


def build_rows(inputs, locked, ledger, windows, features, contracts, funding):
    from quant_lab.legacy import e, simulate

    symbols = {market.symbol: n for n, market in enumerate(inputs["markets"])}
    previous, per_day = -1, Counter()
    for decision, trade in zip(locked, ledger, strict=True):
        i = check_pair(decision, trade, e.START, previous)
        symbol = decision["symbol"]
        n = symbols[symbol]
        market = inputs["markets"][n]
        side = 1 if decision["baseline"] == "long" else -1
        signals = signal_count(inputs["early"], inputs["late"], i, per_day[i//1440],
                               n, side, simulate.PLAN["dailyGoal"])
        nervous = bool(market.feature.regime[i//5] == simulate.NERVOUS)
        if nervous != trade["nervous"]:
            raise ValueError("V1 volatility state drift")
        context = prior_context(market.bars, i, contracts[symbol], nervous, signals)
        eligible = decision["regime"] in ACTIVE
        # V1 stored B only for trend and range. Check every stored observation,
        # including nulls, and calculate diagnostics separately for other regimes.
        if eligible and (i not in features[symbol] or context["features"] != features[symbol][i]):
            raise ValueError("V1 historical feature drift")
        yield dict(entryIndex=i, entryMs=e.START+i*60_000, symbol=symbol, period=split(i, windows),
                   regime=decision["regime"], baseline=decision["baseline"], eligible=eligible,
                   feeBps=5., slippageBps=market.slip*10_000, **context,
                   **outcome(market.bars, i, decision, funding[symbol]), ledger=trade)
        previous = i
        per_day[i//1440] += 1


def _count(rows):
    counts = {}
    for name in ("period", "symbol", "regime", "featureStatus", "fundingStatus"):
        counts[name] = dict(Counter(r[name] for r in rows))
    for name in ("eligible", "extremeVolatility", "simultaneousSignal", "lowLiquidityProxy"):
        counts[name] = sum(r[name] for r in rows)
    counts["observedL2"] = sum(r["lowLiquidity"] is not None for r in rows)
    counts["horizons"] = {}
    for h in HORIZONS:
        prices = [r[f"return{h}Bps"] for r in rows]
        counts["horizons"][str(h)] = dict(
            missing=prices.count(None), flat=prices.count(0.),
            scored=sum(x is not None and x != 0 for x in prices),
            unknownFunding=sum(r[f"funding{h}Bps"] is None for r in rows))
    return counts


def artifacts(lines, comparison, details):
    files = {"opportunities.jsonl": lines, "comparison.json": encode(comparison)+b"\n"}
    manifest = dict(schema="quant-v2-input/1", status="BLOCKED", ordersEnabled=False,
                    autoPromote=False, **details,
                    files={name: sha256(data).hexdigest() for name, data in files.items()})
    files["manifest.json"] = encode(manifest)+b"\n"
    files["manifest.sha256"] = (sha256(files["manifest.json"]).hexdigest()+"\n").encode()
    return files


def generate():
    baseline, report = pinned()
    from quant_lab.legacy import END, e, load

    inputs, pairs, audit = load()
    if audit["sources"] != report["audit"]["sources"]:
        raise ValueError("market archive drift")
    ledger, windows, proof = reproduce(inputs, report, baseline)
    locked = records("locked.jsonl.gz")
    for current, prior in zip(locked, pairs["rolling"]+pairs["recent"], strict=True):
        if any(current[k] != prior[k] for k in
               ("entry", "symbol", "entryIndex", "regime", "baseline", "move15", "move30", "move60")):
            raise ValueError("opportunity differs from V10/V11 records")
    if len(locked) != baseline["fixedDecisions"]:
        raise ValueError("changed opportunity count")
    contracts = {s: float(spec["ctVal"]) for s, spec in
                 json.loads((ROOT / "quant-research/instruments.json").read_text()).items()}
    funding, archived = {}, {}
    for market in inputs["markets"]:
        symbol = market.symbol
        values = records(symbol+".features.jsonl.gz")
        archived[symbol] = {r["entryIndex"]: r.get("B") for r in values}
        if len(archived[symbol]) != len(values):
            raise ValueError("duplicate V1 features")
        # Use the pinned V1 report's original coverage, never infer a continuous
        # funding history from a sparse set of observed settlements.
        gaps = report["audit"]["funding"][symbol]["gaps"]
        bounds = tuple((_minute(a, e.START), _minute(b, e.START)) for a, b in gaps)
        funding[symbol] = Funding(market.funding, 0, END, bounds)
    rows = list(build_rows(inputs, locked, ledger, windows, archived, contracts, funding))
    counts = _count(rows)
    proof.update(schema="quant-v2-baseline-comparison/1", status="MATCHED", ordersEnabled=False,
                 baselineSha256=BASE_SHA, v1ManifestSha256=MANIFEST_SHA,
                 originalLedgers=baseline["originalLedgersSha256"], resetPeriods=report["periods"],
                 fixedSource=["A.rolling", "A.recent"], fixedRows=len(rows),
                 signedHorizonPairs=compare_labels(locked, rows))
    details = dict(
        baselineSha256=BASE_SHA, v1ManifestSha256=MANIFEST_SHA, reportSha256=baseline["report"]["reportSha256"],
        rows=len(rows), horizonSlots=len(rows)*len(HORIZONS), counts=counts,
        periods={k: report["periods"][k] for k in windows}, universe=report["universe"],
        timing=dict(entry="UTC epoch milliseconds", featureBars="[t-61m,t)", horizonMinutes=list(HORIZONS),
                    labelAvailable="entryMs + (horizonMinutes + 1) * 60000",
                    ledgerAvailable="V1 realized outcome only, never a forecast input"),
        fields=dict(
            eligible="Only V1 trend and range may change side. Keep every opportunity.",
            extremeVolatility="V1 confirmed nervous regime from prior closed hourly bars.",
            signalCount="Same-minute BTC/ETH native candidates after UTC daily gate, before account competition.",
            lowLiquidity="null: no observed historical L2.",
            lowLiquidityProxy="Any zero-volume bar in the previous 61 closed minutes. No L2 inference.",
            features="Recomputed closed-bar B. Protected regimes for diagnostics only. Missing data remains null.",
            returnBps="10000 * (horizon open / entry open - 1). Null if no endpoint print. Flat = 0.",
            fundingBps="Long debit per entry notional on (entry, horizon]. Null on missing coverage or price.",
            fundingStatus="Coverage through 60 minutes. Each funding amount uses its own window.",
            feeBps="Per side. Slippage is also per side. Do not subtract costs again from ledger.net.",
            ledger="Original complete A rolling/recent row. The recent account starts again from 1000 USDT."),
        risk=report["protocol"]["risk"], fundingCoverage=report["audit"]["funding"])
    # Detect a concurrent change to V1 while replaying. No archived output is
    # replaced or used as a writable staging area.
    pinned()
    return artifacts(b"".join(encode(row)+b"\n" for row in rows), proof, details)


def _summary(files):
    manifest = json.loads(files["manifest.json"])
    return dict(rows=manifest["rows"], sha256=manifest["files"]["opportunities.jsonl"],
                ordersEnabled=False)


def export(destination):
    if destination.exists() or destination.is_symlink():
        raise FileExistsError("choose a new output directory")
    files = generate()
    destination.mkdir(parents=True, exist_ok=False)
    # Manifest is written last. An interrupted run can never pass verification.
    for name, content in files.items():
        with (destination / name).open("xb") as output:
            output.write(content)
    return _summary(files)


def verify(directory):
    """Read-only verification against pinned inputs, not user-replaceable local digests."""
    if directory.is_symlink() or not directory.is_dir():
        raise ValueError("expected an export folder")
    expected = generate()
    if set(expected) != {f.name for f in directory.iterdir()}:
        raise ValueError("export inventory mismatch")
    for name, content in expected.items():
        path = directory / name
        if path.is_symlink() or not path.is_file() or path.read_bytes() != content:
            raise ValueError("export mismatch: " + name)
    return _summary(expected)
