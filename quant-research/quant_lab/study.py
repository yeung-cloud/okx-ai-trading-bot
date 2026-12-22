"""Produce a reproducible offline report and supporting row-level evidence."""
from collections import Counter, defaultdict
import csv
import gzip
import json
from pathlib import Path
import tempfile

import numpy as np

from .features import Feed, factors, LARGE_USDT, DEPTH_TTL, OI_TTL, FUNDING_TTL, HISTORY_MS
from .legacy import BASE, FIRST, END, ROOT, cfg, decide, e, load, read_rows
from .models import Forecast, POLICY, combine, compare, counterfactuals, prediction, qualified, walk
from .public import MINUTE, Observation, canonical, digest, read_archive, read_manifest
from .replay import reconcile, replay, stats


VALIDATION = (e.utc("2024-01-01")-e.START)//MINUTE
HOLDOUT = (e.utc("2025-01-01")-e.START)//MINUTE
NAMES = {"A": "原始方向", "B": "量价与相对成交量", "C": "逐笔 CVD 与大单",
         "D": "盘口深度与失衡", "E": "持仓量与资金费率", "F": "跨所价差",
         "G": "趋势和震荡分别拟合量价", "H": "验证通过的因子组合",
         "B-minus-price": "去掉价格相关变量，仅保留相对成交量",
         "B-minus-volume": "去掉成交量相关变量，仅保留价格"}
PRICE_CONTROLS = {
    "B-minus-price": ("rvol",),
    "B-minus-volume": ("return1Bps", "return5Bps", "bodyBps", "rangeBps", "closeLocation"),
}
MISSING = {"C": "缺少可用的 OKX 连续逐笔成交", "D": "缺少时点有效的 OKX 盘口",
           "E": "OKX 持仓量和资金费率缺少可配对的时点记录", "F": "缺少对齐的币安永续分钟线或逐笔成交",
           "H": "前一验证窗通过的独立因子不足两项"}


def _json(obj):
    def scalar(x):
        if isinstance(x, np.generic):
            return x.item()
        raise TypeError(type(x).__name__)
    return json.dumps(obj, sort_keys=True, ensure_ascii=False, allow_nan=False,
                      separators=(",", ":"), default=scalar)


def _write_rows(path, rows):
    with path.open("xb") as file, gzip.GzipFile(filename="", fileobj=file, mode="wb", mtime=0) as output:
        for row in rows:
            output.write((_json(row) + "\n").encode())


def _guard(report):
    if (report.get("schema") != "quant-lab/v1" or report.get("status") != "BLOCKED"
            or report.get("ordersEnabled") is not False or report.get("autoPromote") is not False):
        raise ValueError("unsafe or unknown report")


def publish(destination, job):
    if destination.exists() or destination.is_symlink():
        raise FileExistsError("choose a fresh output directory")
    destination.parent.mkdir(parents=True, exist_ok=True)
    with tempfile.TemporaryDirectory(dir=destination.parent) as tmp:
        stage = Path(tmp) / "results"
        stage.mkdir()
        report = job(stage)
        _guard(report)
        (stage / "report.json").write_text(_json(report)+"\n")
        fingerprints = {file.name: digest(file) for file in stage.iterdir()}
        manifest = stage / "manifest.json"
        manifest.write_text(canonical(fingerprints)+"\n")
        (stage / "manifest.sha256").write_text(digest(manifest)+"\n")
        verify(stage)
        stage.rename(destination)
    return report


def verify(directory):
    manifest = directory / "manifest.json"
    fingerprint = directory / "manifest.sha256"
    if manifest.is_symlink() or fingerprint.is_symlink() or digest(manifest) != fingerprint.read_text().strip():
        raise ValueError("manifest fingerprint mismatch")
    files = json.loads(manifest.read_text())
    if {path.name for path in directory.iterdir()} != {*files, "manifest.json", "manifest.sha256"}:
        raise ValueError("unexpected output inventory")
    for name, expected in files.items():
        path = directory / name
        if path.is_symlink() or digest(path) != expected:
            raise ValueError("output fingerprint mismatch: " + name)
    if "report.json" not in files:
        raise ValueError("report not covered by manifest")
    report = json.loads((directory / "report.json").read_text())
    _guard(report)
    return dict(files=len(files), reportSha256=files["report.json"], ordersEnabled=False)


def public_inputs(paths):
    sources, archives = [], defaultdict(list)
    for path in paths:
        meta = read_manifest(path)
        if meta["kind"] != "macro" and meta["symbol"] not in e.SWAPS:
            raise ValueError("frozen replay is limited to BTC/ETH")
        summary = {k: v for k, v in meta.items() if k != "files"}
        summary["manifestSha256"] = digest(path / "manifest.json")
        sources.append(summary)
        archives[meta["symbol"]].append(path)
    return sources, archives


def _settled(symbol):
    # Exact exchange timestamps. Historical rates are assumed visible after
    # settlement. They are not represented as observed API capture times.
    with (e.DATA / "funding.csv").open() as file:
        for row in csv.DictReader(file):
            if row["symbol"] == symbol:
                timestamp = int(row["timestamp_ms"])
                yield Observation("okx-archive", symbol, "funding", timestamp, timestamp, (float(row["rate"]),))


def _macro(paths, records):
    observations = {}
    for series, sources in paths.items():
        if series in e.SWAPS:
            continue
        feed = Feed([read_archive(p) for p in sources], symbol=series)
        counts = Counter()
        for row in records:
            cutoff = e.START + int(row["entryIndex"])*MINUTE
            visible = feed.at(cutoff).stream("macro", "openbb")
            if not visible:
                counts["missing"] += 1
            elif cutoff - visible[-1].event_ms > HISTORY_MS["macro"]:
                counts["stale"] += 1
            else:
                counts["visible"] += 1
        feed.finish()
        observations[series] = dict(counts)
    return observations


def fit_groups(inputs, archives, directory):
    models = defaultdict(list)
    records = []
    quality = {}
    instruments = json.loads((ROOT / "instruments.json").read_text())
    for market, pool, native in zip(inputs["markets"], inputs["pools"], inputs["early"], strict=True):
        symbol = market.symbol
        contract = float(instruments[symbol]["ctVal"])
        streams = [read_archive(p) for p in archives.get(symbol, [])]
        feed = Feed([*streams, _settled(symbol)], symbol=symbol)
        tracked = (native != 0) & np.isin(pool.regime, decide.TAGS)
        indices = np.flatnonzero(tracked)
        models["A"].append(Forecast(native, tracked, []))
        columns, matrices = {}, {}
        basis = {}
        quality[symbol] = {k: Counter() for k in "BCDEF"}
        for j, i in enumerate(indices):
            view = feed.at(e.START + int(i)*MINUTE)
            measurements = factors(market.bars, i, contract, view)
            for group, feature in measurements.items():
                if i >= FIRST:
                    quality[symbol][group][feature.status] += 1
                if feature.status != "OK":
                    continue
                if feature.basis:
                    basis[group, j] = feature.basis
                if group not in matrices:
                    columns[group] = tuple(feature.values)
                    matrices[group] = np.full((len(indices), len(feature.values)), np.nan)
                matrices[group][j] = [feature.values[key] for key in columns[group]]
        feed.finish()
        for key in (*"BCDEFG", *PRICE_CONTROLS):
            source = "B" if key == "G" or key in PRICE_CONTROLS else key
            if source in matrices:
                fields = PRICE_CONTROLS.get(key, columns[source])
                matrix = matrices[source][:, [columns[source].index(name) for name in fields]]
                model = walk(indices, native, pool.regime, market.bars, matrix, separate=key == "G")
                records.extend(dict(group=key, symbol=symbol, features=fields, **r) for r in model.history)
            else:
                model = Forecast(native, np.zeros(len(native), bool), [])
            models[key].append(model)
        _write_rows(directory / (symbol+".features.jsonl.gz"), (
            dict(entryIndex=int(i), crossSource=basis.get(("F", j)), fundingSource=basis.get(("E", j)), **{key: dict(zip(columns[key], array[j], strict=True))
                                      for key, array in matrices.items() if np.isfinite(array[j]).all()})
            for j, i in enumerate(indices)))
    _write_rows(directory / "training.jsonl.gz", records)
    return models, quality


def _periods(end):
    return {"rolling": (FIRST, END), "training": (FIRST, VALIDATION),
            "validation": (VALIDATION, HOLDOUT), "outOfSample": (HOLDOUT, END), "recent": (END, end)}


def _portfolio(key, models, inputs, directory, audit):
    periods = _periods(len(inputs["days"])*5)
    results = {}
    for name, period, scale in [(n, n, 1) for n in periods] + [
            ("stress", "rolling", 2), ("validationStress", "validation", 2),
            ("outOfSampleStress", "outOfSample", 2), ("recentStress", "recent", 2)]:
        left, right = periods[period]
        run = replay(**inputs, chosen=[m.side for m in models], left=left, right=right, scale=scale)
        if key == "A" and name in ("rolling", "stress", "recent"):
            check = reconcile(run["ledger"], read_rows(BASE / (name+".csv")))
            audit.setdefault("reproduction", {})[name] = check
            if check["mismatches"]:
                raise ValueError("PIT replay differs from frozen account: " + name + " " + _json(check))
        results[name] = stats(run, inputs["config"]["capital"], scale)
        _write_rows(directory / f"{key}.{name}.ledger.jsonl.gz", run["ledger"])
        _write_rows(directory / f"{key}.{name}.daily.jsonl.gz", (
            dict(endExclusive=e.iso(e.START + (left + day*1440)*MINUTE), equity=value)
            for day, value in enumerate(run["curve"][1439::1440], 1)))
    return results


def evaluate(key, models, pairs, inputs, directory, audit, *, reason=None):
    rows = pairs["rolling"] + pairs["recent"]
    eligible = [r for r in rows if r["regime"] in ("trend", "range")]
    available = sum(prediction(r, models)[1] for r in eligible) if models else 0
    coverage = dict(available=available, eligible=len(eligible))
    name = NAMES.get(key, key)
    if available < POLICY["minLabels"]:
        why = reason or (MISSING.get(key) if not available else None) or "训练或可用方向样本不足"
        return dict(id=key, name=name, coverage=coverage, status="INSUFFICIENT_DATA",
                    reason=why, fixed=None, portfolio=None)
    fixed = {}
    for period, (left, right) in _periods(len(inputs["days"])*5).items():
        subset = [r for r in rows if left <= int(r["entryIndex"]) < right]
        fixed[period] = compare(subset, models)
    if fixed["rolling"]["locked"] != len(pairs["rolling"]) or fixed["recent"]["locked"] != len(pairs["recent"]):
        raise ValueError("changed frozen denominator")
    portfolio = _portfolio(key, models, inputs, directory, audit)
    return dict(id=key, name=name, coverage=coverage, status="EVALUATED", reason=None,
                fixed=fixed, portfolio=portfolio)


def _hybrid(inputs, models, members, ablation=False, reference=None):
    trials = []
    for i, native in enumerate(inputs["early"]):
        trial = combine(native, [models[k][i] for k in members], start=HOLDOUT, ablation=ablation)
        if reference is not None:
            # Removing a sparse input must not silently turn missing-data
            # fallbacks into new evidence for the other inputs.
            trial.ready &= reference[i].ready
            trial.side[~trial.ready] = native[~trial.ready]
        trials.append(trial)
    return trials


def _decisions(records, groups, models):
    for row in records:
        item = {name: row[name] for name in ("symbol", "entry", "entryIndex", "regime",
                                            "baseline", "move15", "move30", "move60")}
        for key, group in groups.items():
            side, ready = prediction(row, models[key]) if models[key] else (row["baseline"], False)
            # Eligibility to publish statistics is assessed after the fact.
            # It cannot change a point-in-time prediction.
            item[key] = dict(side=side,
                             ready=ready, evaluated=group["status"] == "EVALUATED")
        yield item


def study(directory, *, archives=(), decisions=None):
    sources, paths = public_inputs(archives)
    inputs, pairs, audit = load()
    rows = pairs["rolling"] + pairs["recent"]
    audit["publicInputs"] = sources
    audit["macroContextOnly"] = _macro(paths, rows)
    annotations = []
    if decisions:
        with decisions.open() as stream:
            annotations = [json.loads(line) for line in stream]
        audit["annotationsSha256"] = digest(decisions)
    counter = counterfactuals(rows, annotations)
    models, quality = fit_groups(inputs, paths, directory)
    audit["candidateFeatures"] = quality
    groups, passed = {}, []
    for key in "ABCDEFG":
        group = evaluate(key, models[key], pairs, inputs, directory, audit)
        groups[key] = group
        if key in "BCDEFG" and group["status"] == "EVALUATED":
            group["passedValidation"] = qualified(group["fixed"]["validation"], group["portfolio"],
                                                  groups["A"]["portfolio"])
            if key != "G" and group["passedValidation"]:
                passed.append(key)
    models["H"] = _hybrid(inputs, models, passed) if len(passed) >= 2 else []
    groups["H"] = evaluate("H", models["H"], pairs, inputs, directory, audit,
                           reason=MISSING["H"] if len(passed) < 2 else "窗外共同可用的方向样本不足")
    groups["H"]["members"] = passed
    ablations = []
    for key in PRICE_CONTROLS:
        trial = evaluate(key, models[key], pairs, inputs, directory, audit)
        trial.update(parent="B", removed=key.split("-")[-1])
        ablations.append(trial)
    groups["G"]["withoutRegimeSplit"] = "B"
    if groups["H"]["status"] == "EVALUATED":
        for omitted in passed:
            remaining = [k for k in passed if k != omitted]
            key = "H-minus-"+omitted
            models[key] = _hybrid(inputs, models, remaining, ablation=True, reference=models["H"])
            trial = evaluate(key, models[key], pairs, inputs, directory, audit)
            trial.update(parent="H", removed=omitted)
            ablations.append(trial)
    all_groups = {**groups, **{item["id"]: item for item in ablations}}
    _write_rows(directory / "locked.jsonl.gz", _decisions(rows, all_groups, models))
    audit["code"] = {p.name: digest(p) for p in Path(__file__).parent.glob("*.py")
                     if not p.name.startswith("test_")}
    periods = {k: dict(start=e.iso(e.START + a*MINUTE), endExclusive=e.iso(e.START + b*MINUTE))
               for k, (a, b) in _periods(len(inputs["days"])*5).items()}
    return dict(schema="quant-lab/v1", status="BLOCKED", mode="OFFLINE_RESEARCH", ordersEnabled=False,
                autoPromote=False, universe=list(e.SWAPS), audit=audit, groups=list(groups.values()),
                periods=periods, ablations=ablations, counterfactuals=counter,
                protocol=dict(risk=cfg(), feePerSide=.0005, slippagePerSide={m.symbol: m.slip for m in inputs["markets"]},
                              doubleCost="FEES_AND_SLIPPAGE_REPLAY", horizonsMinutes=[15, 30, 60],
                              primaryMinutes=30, largeUsdt=LARGE_USDT, depthTtlMs=DEPTH_TTL,
                              oiTtlMs=OI_TTL, fundingTtlMs=FUNDING_TTL,
                              timing="OKX_CANDLES_AT_CLOSE_SETTLEMENTS_AFTER_TIMESTAMP_MODELED",
                              minimumLabels=POLICY["minLabels"], trainingDays=POLICY["trainingDays"],
                              refitDays=POLICY["refitDays"], activeRegimes=["trend", "range"],
                              combinationStart=periods["outOfSample"]["start"],
                              gate="验证窗可评分样本至少 80，30 分钟净增命中为正。常规和双倍成本无零量入场估价，净额及回撤均不劣于 A",
                              combination="至少两组通过后，所有输入可用才按多数判向，平票和证据不足沿用原方向",
                              execution="开仓和预定离场信号只用已知流动性。离场无成交时维持敞口并计资金费，等首个有成交的分钟估算。各资金窗口独立起算。"),
                reasons=["复用历史区间，窗外结果并非全新盲测。仅有 BTC、ETH 的冻结机会。",
                         "资金费记录有缺口，补充期费率缺失。避开常规结算，已知非标准结算按分钟开盘名义价值估算。",
                         "手续费、滑点和合约规格为研究假设，无法证明真实成交。禁止下单及自动采用。"])
