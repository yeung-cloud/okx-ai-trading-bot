"""Read OKX public market-data-history archives into audit-friendly UTC files.

Official API: https://www.okx.com/docs-v5/en/#public-data-rest-api-get-historical-market-data
Scope: 2021-09-01 inclusive to 2026-12-01 exclusive (UTC). Requires curl,
the dependencies used by feed.py and about 1.2 GB for raw and derived data.
Archive bars lacking confirmation are discarded. A public confirmed REST
bar is required for every gap. Missing funding observations are flagged.
No credentials, no private endpoints, no forward filling or synthetic prices.
"""
import argparse
import csv
import datetime as dt
import hashlib
import heapq
import io
import json
import math
import subprocess
import time
import urllib.parse
import zipfile
from concurrent.futures import ThreadPoolExecutor
from pathlib import Path

import numpy as np

import feed

BASE = Path(__file__).resolve().parents[1] / ".data" / "fund-scout"
API = "https://www.okx.com/api/v5/public/market-data-history"
SYMBOLS = ("BTC-USDT", "ETH-USDT")
UTC = dt.timezone.utc
START = int(dt.datetime(2021, 9, 1, tzinfo=UTC).timestamp() * 1000)
END = int(dt.datetime(2026, 12, 1, tzinfo=UTC).timestamp() * 1000)
MINUTE = 60_000
INTERVAL = 8 * 60 * MINUTE


def get(name, url):
    path = BASE / name
    if not path.exists():
        for tries in range(5):
            try:
                data = subprocess.check_output(["curl", "-q", "-fsS", "--max-time", "45",
                                                "--max-filesize", "12000000", url])
                if name.endswith(".zip"):
                    with zipfile.ZipFile(io.BytesIO(data)) as z:
                        if z.testzip():
                            raise ValueError("Corrupt archive")
                elif json.loads(data)["code"] != "0":
                    raise ValueError("Failed catalogue query")
                temp = path.with_suffix(".part")
                temp.write_bytes(data)
                temp.replace(path)
                break
            except (OSError, ValueError, zipfile.BadZipFile, subprocess.CalledProcessError) as exc:
                if tries == 4:
                    raise
                print(f"retry {name} {exc}", flush=True)
                time.sleep(2 ** tries)
    return dict(filename=name, url=url, sha256=hashlib.sha256(path.read_bytes()).hexdigest())


def catalogue(module, inst_type):
    month_index = 2021 * 12 + 8
    month_end = 2026 * 12 + 11
    paths = {}
    index = []
    # OKX archives follow UTC+8. Include the first eight hours of December.
    while month_index <= month_end:
        right = min(month_index + 9, month_end)
        def utc(month):
            return int(dt.datetime(month // 12, month % 12 + 1, 1, tzinfo=UTC).timestamp() * 1000)
        params = dict(module=module, instType=inst_type, dateAggrType="monthly",
                      begin=utc(month_index), end=utc(right)-INTERVAL-1)
        params["instFamilyList" if inst_type == "SWAP" else "instIdList"] = ",".join(SYMBOLS)
        if month_index == month_end:
            params.update(dateAggrType="daily", begin=END, end=END+MINUTE)
        name = f"catalogue-{inst_type}-{module}-{month_index}.json"
        url = API + "?" + urllib.parse.urlencode(params)
        if not (BASE / name).exists():
            time.sleep(0.52)
        index.append(get(name, url))
        for group in json.loads((BASE / name).read_bytes())["data"][0]["details"]:
            for row in group["groupDetails"]:
                filename = row["filename"]
                address = row["url"]
                if (not address.startswith("https://static.okx.com/cdn/okex/traderecords/")
                        or not filename.endswith(".zip") or Path(filename).name != filename
                        or not filename.startswith(SYMBOLS)):
                    raise ValueError(filename)
                paths[filename] = address
        if right == month_index:
            break
        month_index = right
    return index, paths


def manifest_for(batch, records):
    """Do not silently bless changed inputs on a repeat run."""
    dest = BASE / f"manifest-{batch}.json"
    if dest.exists() and json.loads(dest.read_text()) != records:
        raise ValueError(f"Source data changed for {batch}. Preserve the prior dataset and re-audit separately.")
    if not dest.exists():
        tmp = dest.with_suffix(".part")
        tmp.write_text(json.dumps(records, indent=2))
        tmp.replace(dest)


def collect(module, inst_type):
    index, paths = catalogue(module, inst_type)
    print(f"{inst_type} module {module}: {len(paths)} archive files", flush=True)
    with ThreadPoolExecutor(max_workers=5) as pool:
        for n, entry in enumerate(pool.map(lambda item: get(*item), sorted(paths.items())), 1):
            index.append(entry)
            if n % 10 == 0:
                print(f"{n}/{len(paths)}", flush=True)
    manifest_for(f"{inst_type}-{module}", index)
    return sorted(paths)


def utc_time(ms):
    return dt.datetime.fromtimestamp(ms / 1000, UTC).isoformat()


def rows(filename):
    with zipfile.ZipFile(BASE / filename) as z:
        info, = z.infolist()
        if info.file_size > 25_000_000:
            raise ValueError(f"Oversized archive: {filename}")
        with z.open(info) as f:
            yield from csv.reader(io.TextIOWrapper(f, encoding="utf-8-sig", newline=""))


def funding():
    files = collect(3, "SWAP")
    values = {}
    for name in files:
        reader = rows(name)
        if next(reader) != ["instrument_name", "funding_rate", "funding_time"]:
            raise ValueError(f"Funding header mismatch in {name}")
        for sym, rate, ts in reader:
            if not name.startswith(sym + "-fundingrates-") or not math.isfinite(float(rate)):
                raise ValueError(f"Invalid funding record: {name}, {ts}")
            if START <= int(ts) < END:
                key = (sym, int(ts))
                if key in values:
                    raise ValueError(f"Duplicate rate {key}")
                values[key] = rate

    # The December daily funding archive may not exist. Obtain the final
    # November UTC rate from public settlement history, verifying the overlap.
    quality = {}
    overlap = []
    for base in SYMBOLS:
        sym = base + "-SWAP"
        filename = f"{sym}-funding-tail-{END}.json"
        url = (f"https://www.okx.com/api/v5/public/funding-rate-history?"
               f"instId={sym}&after={END}&limit=3")
        if (sym, END - INTERVAL) not in values:
            overlap.append(get(filename, url))
            for row in json.loads((BASE / filename).read_bytes())["data"]:
                key = (row["instId"], int(row["fundingTime"]))
                rate = row["realizedRate"]
                if key[0] != sym or not (END-3*INTERVAL <= key[1] < END) or not math.isfinite(float(rate)):
                    raise ValueError(f"Invalid API tail record {key}")
                if key in values and float(values[key]) != float(rate):
                    raise ValueError(f"Conflicting settlement values at {key}")
                values[key] = rate
        stamps = sorted(t for symbol, t in values if symbol == sym)
        if not stamps or stamps[0] != START or stamps[-1] != END - INTERVAL:
            raise ValueError(f"Missing funding boundary for {sym}")
        gaps = [(utc_time(x), utc_time(y)) for x, y in zip([START - INTERVAL, *stamps], [*stamps, END])
                if y - x >= 2 * INTERVAL]
        irregular = [utc_time(t) for t in stamps if t % INTERVAL]
        quality[sym] = dict(observed=len(stamps), first=utc_time(stamps[0]), last=utc_time(stamps[-1]),
                            observedGapBoundaries=gaps, offEightHourGrid=irregular)
    manifest_for("funding-tail", overlap)
    path = BASE / "funding.csv"
    with path.with_suffix(".tmp").open("w", newline="") as out:
        writer = csv.writer(out)
        writer.writerow(["symbol", "timestamp_ms", "rate"])
        writer.writerows((s, t, values[s, t]) for s, t in sorted(values))
    path.with_suffix(".tmp").replace(path)
    save_quality(path, quality)


def save_quality(path, quality):
    with path.open("rb") as fp:
        digest = hashlib.file_digest(fp, "sha256").hexdigest()
    result = dict(path=path.name, sha256=digest, startInclusive=utc_time(START), endExclusive=utc_time(END),
                  metrics=quality)
    path.with_suffix(".quality.json").write_text(json.dumps(result, indent=2))
    print(path.name, digest, flush=True)


def _prices(sym, files, quality):
    header = ["instrument_name", "open", "high", "low", "close", "vol",
              "vol_ccy", "vol_quote", "open_time", "confirm"]
    for name in files:
        if not name.startswith(sym + "-candlesticks-"):
            continue
        reader = rows(name)
        if next(reader) != header:
            raise ValueError(f"Candle header mismatch in {name}")
        for row in reader:
            if len(row) != len(header):
                raise ValueError(f"Malformed record in {name}")
            ts = int(row[8])
            if not START <= ts < END:
                continue
            if row[0] != sym or ts % MINUTE:
                raise ValueError(f"Wrong symbol or timestamp in {name}: {ts}")
            if row[9] != "1":
                quality["unconfirmed"] += 1
                continue
            yield ts, *map(float, row[1:6])


def candles(sym, files, supplement=None):
    path = BASE / f"{sym}.csv"
    if supplement is None:
        supplement = {}
    quality = dict(rows=0, missing=[], unconfirmed=0, zeroVolume=0,
                   jumpsOverOnePct=[], maxAdjacentGapPct=0, maxMinuteRangePct=0)
    expected = START
    last_price = None
    temp = path.with_suffix(".tmp")
    with temp.open("w", newline="") as out:
        out.write("timestamp_ms,open,high,low,close,volume\n")
        archive = _prices(sym, files, quality)
        for ts, o, h, l, c, vol in _merged(archive, supplement):
            if ts % MINUTE or ts < expected:
                raise ValueError(f"{sym} duplicate or invalid timestamp at {ts}")
            if not (0 < l <= min(o, c) <= max(o, c) <= h < math.inf and 0 <= vol < math.inf):
                raise ValueError(f"Bad OHLCV {sym}: {ts}")
            if ts != expected:
                quality["missing"].append((utc_time(expected), utc_time(ts)))
            elif last_price:
                diff = abs(o / last_price - 1) * 100
                if diff > 1:
                    quality["jumpsOverOnePct"].append((utc_time(ts), diff))
                if diff > quality["maxAdjacentGapPct"]:
                    quality.update(maxAdjacentGapPct=diff, maxAdjacentGapAt=utc_time(ts))
            size = (h / l - 1) * 100
            if size > quality["maxMinuteRangePct"]:
                quality.update(maxMinuteRangePct=size, maxMinuteRangeAt=utc_time(ts))
            quality["rows"] += 1
            if vol == 0:
                quality["zeroVolume"] += 1
            out.write(f"{ts},{o},{h},{l},{c},{vol}\n")
            expected = ts + MINUTE
            last_price = c
    quality["recoveredFromRest"] = len(supplement)
    if expected < END:
        quality["missing"].append((utc_time(expected), utc_time(END)))
    if not quality["rows"]:
        raise ValueError(f"No records found for {sym}")
    if quality["missing"]:
        temp.unlink()
    else:
        temp.replace(path)
        save_quality(path, quality)
    return quality


def _merged(archive, supplement):
    """REST can only supply missing minutes, never replace a confirmed archive row."""
    extra = ((ts, *supplement[ts]) for ts in sorted(supplement))
    yield from heapq.merge(archive, extra)


def recover(sym, missing):
    records = {}
    manifest = []
    if not missing:
        return {}
    cache = BASE / "rest"
    ends = set()
    for left, right in missing:
        ends.update(feed.pages(feed.utc(left), feed.utc(right), "1m"))
    print(f"{sym}: verifying {len(ends)} 1m REST pages", flush=True)
    with ThreadPoolExecutor(max_workers=8) as pool:
        for i, path in enumerate(pool.map(lambda t: feed.page(sym, "1m", t, cache), sorted(ends)), 1):
            if i % 250 == 0:
                print(sym, i, "/", len(ends), flush=True)
            data = path.read_bytes()
            manifest.append(dict(filename=str(path.relative_to(BASE)),
                                 url=f"{feed.API}?instId={sym}&bar=1m&after={path.stem}&limit=300",
                                 sha256=hashlib.sha256(data).hexdigest()))
            reply = json.loads(data)
            if reply["code"] != "0" or not reply["data"]:
                raise ValueError(f"Missing 1m response: {path}")
            for row in reply["data"]:
                ts = int(row[0])
                if row[8] != "1" or ts % MINUTE or ts >= int(path.stem):
                    raise ValueError(f"Invalid 1m REST candle: {path}, {ts}")
                value = tuple(map(float, row[1:6]))
                if ts in records and records[ts] != value:
                    raise ValueError(f"Conflicting candles: {sym} {ts}")
                records[ts] = value
    manifest_for(f"{sym}-rest", manifest)
    supplement = {ts: records[ts] for left, right in missing
                  for ts in range(feed.utc(left), feed.utc(right), MINUTE)}
    return supplement


def complete(sym, files, quality):
    if quality["missing"]:
        (BASE / f"{sym}.archive-quality.json").write_text(json.dumps(quality, indent=2))
        supplement = recover(sym, quality["missing"])
        quality = candles(sym, files, supplement)
    if quality["missing"] or quality["rows"] != (END - START) // MINUTE:
        raise ValueError(f"Incomplete UTC range for {sym}")
    return quality


def verify():
    """Offline verification of all input batches and assembled file fingerprints."""
    series = feed.SWAPS + feed.SPOTS
    batches = ["SWAP-2", "SPOT-2", "SWAP-3", "funding-tail"]
    for sym in series:
        info = json.loads((BASE / f"{sym}.quality.json").read_text())["metrics"]
        if info["missing"] or info["rows"] != (END - START) // MINUTE:
            raise ValueError(f"Missing candles for {sym}")
        if info["recoveredFromRest"]:
            batches.append(f"{sym}-rest")
    files = {}
    for batch in batches:
        for rec in json.loads((BASE / f"manifest-{batch}.json").read_text()):
            files[rec["filename"]] = rec["sha256"]
    for label in (*series, "funding"):
        info = json.loads((BASE / f"{label}.quality.json").read_text())
        files[f"{label}.csv"] = info["sha256"]
    for filename, digest in files.items():
        local = (BASE / filename).resolve()
        if not local.is_relative_to(BASE):
            raise ValueError("Invalid cached filename")
        with local.open("rb") as f:
            if hashlib.file_digest(f, "sha256").hexdigest() != digest:
                raise ValueError(f"Checksum mismatch for {filename}")
    print(f"Verified {len(files)} files. Funding gaps remain visible in funding.quality.json.")


def crosscheck(sym):
    """Compare independent OKX bar sizes without changing the source series."""
    is_swap = sym in feed.SWAPS
    unit = "5m" if is_swap else "1Dutc"
    width = feed.BAR[unit] // MINUTE
    reference, source = feed.read(sym, unit, START, END)
    raw = np.loadtxt(BASE / f"{sym}.csv", delimiter=",", skiprows=1)
    if not np.array_equal(raw[:, 0], np.arange(START, END, MINUTE)):
        raise ValueError(f"Non-contiguous 1m series for {sym}")
    bars = raw[:, 1:].reshape(-1, width, 5)
    grouped = np.column_stack((bars[:, 0, 0], bars[:, :, 1].max(axis=1),
                               bars[:, :, 2].min(axis=1), bars[:, -1, 3], bars[:, :, 4].sum(axis=1)))
    delta = np.abs(grouped - reference)
    price = np.flatnonzero((delta[:, :4] > 1e-7).any(axis=1))
    volume = np.flatnonzero(delta[:, 4] > 1e-6)

    def times(indices):
        return [utc_time(START + int(i) * feed.BAR[unit]) for i in indices]

    result = dict(symbol=sym, step=width, covered=len(grouped), total=len(reference),
                  priceMismatch=times(price), volumeMismatch=times(volume), source=source,
                  maxAbsoluteDifferences=delta.max(axis=0).tolist(),
                  minuteSha256=json.loads((BASE / f"{sym}.quality.json").read_text())["sha256"])
    (BASE / f"{sym}.crosscheck.json").write_text(json.dumps(result, indent=2))
    print(f"{sym}: {len(price)} OHLC and {len(volume)} volume differences in {len(grouped)} {unit} bars")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--verify", action="store_true", help="only verify the existing corpus offline")
    parser.add_argument("--crosscheck", action="store_true",
                        help="compare minutes to cached OKX 5m swap and 1Dutc spot data")
    args = parser.parse_args()
    if args.verify or args.crosscheck:
        verify()
        if args.crosscheck:
            for sym in feed.SWAPS + feed.SPOTS:
                crosscheck(sym)
        return
    BASE.mkdir(exist_ok=True, parents=True)
    funding()
    for kind in ("SWAP", "SPOT"):
        files = collect(2, kind)
        for base in SYMBOLS:
            sym = base + ("-SWAP" if kind == "SWAP" else "")
            complete(sym, files, candles(sym, files))
    verify()


if __name__ == "__main__":
    main()
