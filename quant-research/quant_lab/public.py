"""Immutable UTC partitions of public records. CLI imports never request a URL.

Binance UM inputs are the original single-CSV ZIPs. Supply the observed archive
receipt or an explicit historical delay model, never both. CCXT exports use one
{"receivedAtMs": ..., "data": ...} per line, as returned by capture(). OpenBB
macro exports add "publishedAtMs" and use data={"date": ..., "value": ...}.
"""
from contextlib import ExitStack
import csv
from dataclasses import dataclass
from datetime import datetime, timezone
import gzip
import hashlib
import io
import json
import math
from pathlib import Path
import re
import tempfile
import time
import zipfile


MINUTE = 60_000
DAY = 1_440 * MINUTE
PUBLIC_METHODS = {
    "candles": "fetch_ohlcv", "trades": "fetch_trades", "depth": "fetch_order_book",
    "funding": "fetch_funding_rate", "oi": "fetch_open_interest",
}
FIELDS = {
    "depth": ("bids", "asks"), "funding": ("fundingRate",), "oi": ("openInterestAmount",),
    "trades": ("id", "price", "cost", "side"),
}
SOURCES = {"binance-um": {"candles", "trades"}, "openbb": {"macro"},
           "ccxt-binance": {"candles"}, "ccxt-okx": set(PUBLIC_METHODS)}


def digest(path):
    with path.open("rb") as stream:
        return hashlib.file_digest(stream, "sha256").hexdigest()


def canonical(obj):
    return json.dumps(obj, sort_keys=True, allow_nan=False, separators=(",", ":"))


def symbol_id(symbol):
    if not re.fullmatch(r"[A-Z0-9]{1,32}-USDT-SWAP", symbol):
        raise ValueError("expected an OKX linear USDT perpetual symbol")
    return symbol.split("-")[0]


def validate(source, symbol, kind):
    if kind not in SOURCES.get(source, ()):
        raise ValueError("unsupported public stream")
    if source == "openbb":
        if not re.fullmatch(r"[A-Z0-9_]{1,32}", symbol):
            raise ValueError("invalid series")
    else:
        symbol_id(symbol)


def timestamp(value):
    if type(value) is not int or not 1_000_000_000_000 <= value < 10_000_000_000_000:
        raise ValueError("UTC milliseconds required")
    return value


def utc_day(ms):
    return datetime.fromtimestamp(ms / 1000, timezone.utc).date().isoformat()


def number(value):
    if type(value) not in (str, float, int) or not math.isfinite(result := float(value)):
        raise ValueError("invalid numeric observation")
    return result


@dataclass(frozen=True, slots=True)
class Observation:
    source: str
    symbol: str
    kind: str
    event_ms: int
    received_ms: int
    values: tuple[float, ...]
    trade_id: int | None = None

    def visible(self, cutoff):
        if self.kind == "candles":
            return self.event_ms + MINUTE <= cutoff and self.received_ms <= cutoff
        return max(self.event_ms, self.received_ms) < cutoff


def capture(client, symbol, kind, *, now_ms=lambda: time.time_ns() // 1_000_000):
    """Optional, explicit public-only CCXT adapter. No client is created here.

    Pass a fresh unauthenticated okx or binance client. The archive importer is
    separate, so a replay cannot fall back to this method on a cache miss.
    """
    source = "ccxt-" + client.id
    validate(source, symbol, kind)
    if any(getattr(client, name, None)
           for name in ("apiKey", "secret", "password", "uid", "privateKey", "token", "headers")):
        raise ValueError("an unauthenticated public client is required")
    pair = symbol_id(symbol) + "/USDT:USDT"
    if kind == "candles":
        data = client.fetch_ohlcv(pair, "1m")
    else:
        data = getattr(client, PUBLIC_METHODS[kind])(pair)
    received = timestamp(now_ms())
    rows = data if kind in ("trades", "candles") else [data]
    output = []
    for row in rows:
        if kind == "candles":
            if timestamp(row[0]) + MINUTE > received:
                continue
            clean = {"symbol": pair, "ohlcv": row}
        else:
            clean = {key: row[key] for key in ("timestamp", "symbol", *FIELDS[kind])}
        packet = {"data": clean, "receivedAtMs": received}
        decode(source, symbol, kind, packet)
        output.append(packet)
    return output


def _binance(source, symbol, kind, row, received_ms, modeled_delay_ms):
    if kind == "candles":
        if len(row) != 12:
            raise ValueError("wrong Binance UM kline columns")
        event = timestamp(int(row[0]))
        if int(row[6]) != event + MINUTE - 1:
            raise ValueError("one-minute UM klines required")
        values = tuple(map(number, row[1:6]))
        for item in row[7:]:
            number(item)
        trade_id = None
    else:
        if len(row) != 6 or row[5].lower() not in ("true", "false"):
            raise ValueError("expected UM trades with is_buyer_maker")
        trade_id, event = int(row[0]), timestamp(int(row[4]))
        price, qty, quote = map(number, row[1:4])
        if trade_id < 0 or min(price, qty, quote) <= 0:
            raise ValueError("invalid trade")
        values = (price, -quote if row[5].lower() == "true" else quote)
    if modeled_delay_ms is not None:
        received_ms = event + (MINUTE if kind == "candles" else 0) + modeled_delay_ms
    return Observation(source, symbol, kind, event, timestamp(received_ms), values, trade_id)


def _book(book):
    sides = []
    for side, direction in (("bids", -1), ("asks", 1)):
        levels = book[side]
        if not levels or len(levels) > 5000:
            raise ValueError("invalid number of depth levels")
        prices, size = [], 0.
        for level in levels:
            if len(level) not in (2, 3):
                raise ValueError("malformed depth level")
            price, qty, *_ = map(number, level)
            if min(price, qty) <= 0 or prices and direction * (price - prices[-1]) <= 0:
                raise ValueError("invalid level or depth ordering")
            prices.append(price)
            if len(prices) <= 5:
                size += price * qty
        sides.append((prices[0], number(size)))
    (bid, bids), (ask, asks) = sides
    if bid >= ask:
        raise ValueError("crossed order book")
    return bid, ask, bids, asks


def decode(source, symbol, kind, raw, *, received_ms=None, modeled_delay_ms=None):
    validate(source, symbol, kind)
    if source == "binance-um":
        row = _binance(source, symbol, kind, raw, received_ms, modeled_delay_ms)
    else:
        fields = {"receivedAtMs", "data"}
        if kind == "macro":
            fields.add("publishedAtMs")
        if set(raw) != fields:
            raise ValueError("unexpected export fields")
        data, received = raw["data"], timestamp(raw["receivedAtMs"])
        trade_id = None
        if kind == "macro":
            event = timestamp(raw["publishedAtMs"])
            if set(data) != {"date", "value"} or datetime.strptime(
                    data["date"], "%Y-%m-%d").date().isoformat() > utc_day(event):
                raise ValueError("observation needs its first publication or revision timestamp")
            values = (number(data["value"]),)
        else:
            required = {"symbol", "ohlcv"} if kind == "candles" else {"symbol", "timestamp", *FIELDS[kind]}
            if set(data) != required or data["symbol"] != symbol_id(symbol) + "/USDT:USDT":
                raise ValueError("unexpected CCXT symbol or fields")
            if kind == "candles":
                event = timestamp(data["ohlcv"][0])
                values = tuple(map(number, data["ohlcv"][1:]))
            else:
                event = timestamp(data["timestamp"])
                if kind == "trades":
                    if not re.fullmatch(r"[0-9]+", str(data["id"])):
                        raise ValueError("invalid public trade id")
                    trade_id = int(data["id"])
                    price, cost = number(data["price"]), number(data["cost"])
                    if data["side"] not in {"buy", "sell"} or min(price, cost) <= 0 or trade_id < 0:
                        raise ValueError("invalid public trade")
                    values = (price, cost if data["side"] == "buy" else -cost)
                elif kind == "depth":
                    values = _book(data)
                else:
                    value = number(data[FIELDS[kind][0]])
                    if kind == "oi" and value <= 0:
                        raise ValueError("non-positive open interest")
                    values = (value,)
        row = Observation(source, symbol, kind, event, received, values, trade_id)
    if row.received_ms < row.event_ms + (MINUTE if kind == "candles" else 0):
        raise ValueError("arrival before event or confirmed close")
    if kind == "candles":
        opening, high, low, close, volume = row.values
        if row.event_ms % MINUTE or not 0 < low <= min(opening, close) <= max(opening, close) <= high or volume < 0:
            raise ValueError("invalid closed candle")
    return row


def raw_records(path, source, symbol, kind):
    if source != "binance-um":
        with path.open(encoding="utf-8") as lines:
            for line in lines:
                yield json.loads(line)
        return
    with zipfile.ZipFile(path) as archive:
        entry, = archive.infolist()
        prefix = symbol_id(symbol) + "USDT-" + ("1m" if kind == "candles" else "trades")
        member = re.fullmatch(prefix + r"-(\d{4}-\d{2}(?:-\d{2})?)\.csv", entry.filename)
        if not member:
            raise ValueError("unexpected symbol or ZIP member path")
        if entry.file_size > 8_000_000_000 or entry.flag_bits & 1:
            raise ValueError("oversize or encrypted ZIP member")
        with archive.open(entry) as data, io.TextIOWrapper(data, encoding="utf-8-sig", newline="") as text:
            prior_day = None
            for index, row in enumerate(csv.reader(text)):
                if index == 0 and row and row[0].lower() in {"open_time", "id", "trade_id"}:
                    continue
                if len(row) != (12 if kind == "candles" else 6):
                    raise ValueError("unexpected Binance UM columns")
                event = timestamp(int(row[0 if kind == "candles" else 4]))
                if event // DAY != prior_day and not utc_day(event).startswith(member.group(1)):
                    raise ValueError("ZIP member date does not match event time")
                prior_day = event // DAY
                yield row


def _write_parts(directory, records, metadata):
    source, symbol, kind = (metadata[key] for key in ("source", "symbol", "kind"))
    previous = None
    part = None
    with ExitStack() as files:
        for raw in records:
            row = decode(source, symbol, kind, raw, received_ms=metadata["receivedAtMs"],
                         modeled_delay_ms=metadata["modeledDelayMs"])
            if previous is not None:
                if row.event_ms < previous.event_ms:
                    raise ValueError("public exports must be ordered by event time")
                same = row.trade_id == previous.trade_id if kind == "trades" else row.event_ms == previous.event_ms
                if same:
                    if (row.event_ms != previous.event_ms or row.values != previous.values
                            or row.received_ms < previous.received_ms):
                        raise ValueError("conflicting identity or unordered duplicate")
                    metadata["duplicates"] += 1
                    continue
                if kind == "trades":
                    if row.trade_id < previous.trade_id:
                        raise ValueError("trade IDs must increase")
                    metadata["missingTradeIds"] += row.trade_id - previous.trade_id - 1
                elif kind == "candles":
                    metadata["missingMinutes"] += (row.event_ms - previous.event_ms) // MINUTE - 1
            date = utc_day(row.event_ms)
            if not part or date != part["date"]:
                if part:
                    files.close()
                    part["sha256"] = digest(path)
                path = directory / source / symbol / date / (kind + ".jsonl.gz")
                path.parent.mkdir(parents=True, exist_ok=True)
                output = files.enter_context(gzip.GzipFile(filename="", mode="wb", mtime=0,
                                                           fileobj=files.enter_context(path.open("xb"))))
                part = dict(date=date, path=str(path.relative_to(directory)), count=0)
                metadata["files"].append(part)
            output.write((canonical({"raw": raw}) + "\n").encode())
            part["count"] += 1
            metadata["records"] += 1
            previous = row
        if not part:
            raise ValueError("empty source")
    part["sha256"] = digest(path)


def _timing(source, received_ms, modeled_delay_ms):
    if source == "binance-um":
        if (received_ms is None) == (modeled_delay_ms is None):
            raise ValueError("provide either actual receipt or an explicit research delay")
        if received_ms is not None:
            timestamp(received_ms)
        if modeled_delay_ms is not None and (type(modeled_delay_ms) is not int or modeled_delay_ms < 0):
            raise ValueError("invalid modeled delay")
    elif received_ms is not None or modeled_delay_ms is not None:
        raise ValueError("exported data requires its original per-record timestamps")
    return "MODELED" if modeled_delay_ms is not None else "OBSERVED"


def ingest(path, destination, source, symbol, kind, *, received_ms=None,
           modeled_delay_ms=None, expected_sha256=None):
    """Create a fresh, content-checked archive. Never replace an existing run."""
    validate(source, symbol, kind)
    if destination.exists() or destination.is_symlink():
        raise FileExistsError(destination)
    timing = _timing(source, received_ms, modeled_delay_ms)
    fingerprint = digest(path)
    if expected_sha256 is not None and expected_sha256.lower() != fingerprint:
        raise ValueError("source checksum mismatch")
    metadata = dict(schema="public/v1", source=source, symbol=symbol, kind=kind, inputSha256=fingerprint,
                    checksumProvided=expected_sha256 is not None, receivedAtMs=received_ms,
                    modeledDelayMs=modeled_delay_ms, timing=timing,
                    records=0, duplicates=0, missingMinutes=0, missingTradeIds=0, files=[])
    destination.parent.mkdir(parents=True, exist_ok=True)
    with tempfile.TemporaryDirectory(dir=destination.parent) as work:
        stage = Path(work) / "archive"
        _write_parts(stage, raw_records(path, source, symbol, kind), metadata)
        if fingerprint != digest(path):
            raise ValueError("input changed during import")
        manifest = stage / "manifest.json"
        manifest.write_text(canonical(metadata) + "\n")
        (stage / "manifest.sha256").write_text(digest(manifest) + "\n")
        stage.rename(destination)
    return metadata


def read_manifest(directory):
    manifest = directory / "manifest.json"
    fingerprint = directory / "manifest.sha256"
    if manifest.is_symlink() or fingerprint.is_symlink() or digest(manifest) != fingerprint.read_text().strip():
        raise ValueError("manifest fingerprint mismatch")
    meta = json.loads(manifest.read_text())
    counts = {"records", "duplicates", "missingMinutes", "missingTradeIds"}
    if (set(meta) != {"schema", "source", "symbol", "kind", "inputSha256", "checksumProvided",
                     "receivedAtMs", "modeledDelayMs", "timing", "files", *counts}
            or not re.fullmatch(r"[a-f0-9]{64}", meta["inputSha256"])
            or type(meta["checksumProvided"]) is not bool
            or any(type(meta[k]) is not int or meta[k] < 0 for k in counts)):
        raise ValueError("unknown manifest fields")
    validate(meta["source"], meta["symbol"], meta["kind"])
    timing = _timing(meta["source"], meta["receivedAtMs"], meta["modeledDelayMs"])
    if meta["schema"] != "public/v1" or not meta["files"] or meta["timing"] != timing:
        raise ValueError("invalid manifest")
    return meta


def read_archive(directory):
    meta = read_manifest(directory)
    source, symbol, kind = (meta[key] for key in ("source", "symbol", "kind"))
    count, last = 0, ""
    for file in meta["files"]:
        date = file["date"]
        expected = Path(source) / symbol / date / (kind + ".jsonl.gz")
        path = directory / expected
        if (not re.fullmatch(r"\d{4}-\d{2}-\d{2}", date) or date <= last or file["path"] != str(expected)
                or path.resolve() != directory.resolve() / expected):
            raise ValueError("invalid archive path")
        if digest(path) != file["sha256"]:
            raise ValueError("partition fingerprint mismatch")
        last, n = date, 0
        with gzip.open(path, "rt", encoding="utf-8") as stream:
            for line in stream:
                row = decode(source, symbol, kind, json.loads(line)["raw"], received_ms=meta["receivedAtMs"],
                             modeled_delay_ms=meta["modeledDelayMs"])
                if utc_day(row.event_ms) != date:
                    raise ValueError("wrong date partition")
                n += 1
                yield row
        if n != file["count"]:
            raise ValueError("partition length changed")
        count += n
    if count != meta["records"]:
        raise ValueError("archive length changed")
