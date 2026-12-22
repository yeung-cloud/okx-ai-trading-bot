"""Minute decisions see only closed bars and strictly earlier public events."""
from collections import defaultdict, deque
from dataclasses import dataclass, field
import heapq
import math

import numpy as np

from .public import MINUTE


LARGE_USDT = 100_000.
DEPTH_TTL = 15_000
FLOW_WINDOW = 5 * MINUTE
OI_TTL = 2 * MINUTE
FUNDING_TTL = 480 * MINUTE
HISTORY_MS = {"candles": 2 * MINUTE, "trades": FLOW_WINDOW, "depth": DEPTH_TTL,
              "oi": 5 * MINUTE + OI_TTL, "funding": FUNDING_TTL, "macro": 31 * 1440 * MINUTE}


@dataclass(frozen=True)
class Feature:
    status: str
    values: dict[str, float] = field(default_factory=dict)
    basis: str | None = None


@dataclass(frozen=True)
class Snapshot:
    cutoff: int
    records: dict[tuple[str, str], tuple]

    def stream(self, kind, source="ccxt-okx"):
        return self.records.get((source, kind), ())


def _event_key(row):
    return row.event_ms, row.symbol, row.source, row.kind, row.trade_id or 0, row.received_ms


class Feed:
    """Merge event-ordered archives into a bounded historical window per symbol.

    Late arrivals stay hidden, even when their event timestamp is old. An old
    observation may remain for a STALE label, never as a substitute for a gap.
    """
    def __init__(self, streams, symbol=None):
        self.rows = heapq.merge(*streams, key=_event_key)
        self.next_row = next(self.rows, None)
        self.groups = defaultdict(deque)
        self.symbol = symbol
        self.last = -1

    def at(self, cutoff):
        if cutoff < self.last:
            raise ValueError("replay clock cannot move backwards")
        self.last = cutoff
        while self.next_row is not None and self.next_row.event_ms < cutoff:
            row = self.next_row
            self.next_row = next(self.rows, None)
            if self.symbol is None:
                self.symbol = row.symbol
            if row.symbol != self.symbol:
                continue
            group = self.groups[row.source, row.kind]
            if group:
                prior = group[-1]
                if _event_key(row) < _event_key(prior):
                    raise ValueError("unordered archive")
                if (row.trade_id == prior.trade_id if row.trade_id is not None else row.event_ms == prior.event_ms):
                    if row.values != prior.values or row.event_ms != prior.event_ms:
                        raise ValueError("conflicting public record across archives")
                    continue
            group.append(row)
            while len(group) > 1 and group[0].event_ms < cutoff - HISTORY_MS[row.kind]:
                group.popleft()
        output = {}
        for key, group in self.groups.items():
            while len(group) > 1 and group[0].event_ms < cutoff - HISTORY_MS[key[1]]:
                group.popleft()
            output[key] = tuple(item for item in group if item.visible(cutoff))
        return Snapshot(cutoff, output)

    def finish(self):
        # Also verify compressed files after the final decision, without using
        # their values in the study.
        for _ in self.rows:
            pass


def price_volume(bars, index, contract_value):
    if not 61 <= index <= len(bars):
        return Feature("SHORT_HISTORY")
    previous = bars[index-61:index]
    if not np.isfinite(previous).all() or contract_value <= 0:
        return Feature("INVALID")
    if np.any(previous[:, 4] <= 0):
        return Feature("ZERO_VOLUME")
    opening, high, low, close, volume = previous[-1]
    notional = volume * close * contract_value
    move = (close / previous[-2, 3] - 1) * 10_000
    return Feature("OK", {
        "rvol": volume / previous[:-1, 4].mean(),
        "return1Bps": move, "return5Bps": (close / previous[-6, 3] - 1) * 10_000,
        "bodyBps": (close / opening - 1) * 10_000,
        "rangeBps": (high - low) / close * 10_000,
        "closeLocation": (2*close-low-high) / (high-low) if high > low else 0.,
        "logNotional": math.log1p(notional), "impactBpsPerMillion": abs(move) * 1_000_000 / notional,
    })


def _flow(snapshot):
    rows = snapshot.stream("trades")
    if not rows:
        return Feature("MISSING")
    start = snapshot.cutoff - FLOW_WINDOW
    if rows[-1].event_ms < start:
        return Feature("STALE")
    if any(b.trade_id != a.trade_id + 1 for a, b in zip(rows, rows[1:])):
        return Feature("TRADE_GAP")
    if len({(r.event_ms - start)//MINUTE for r in rows}) != 5:
        return Feature("INCOMPLETE_FLOW")
    quotes = [r.values[1] for r in rows]
    buy_sell = sum(quotes)
    total = sum(map(abs, quotes))
    large = [value for value in quotes if abs(value) >= LARGE_USDT]
    return Feature("OK", {"cvdUsdt": buy_sell, "flowImbalance": buy_sell/total,
                          "largeNetUsdt": sum(large), "largeShare": sum(map(abs, large))/total})


def _depth(snapshot, contract_value):
    books = snapshot.stream("depth")
    if not books:
        return Feature("MISSING")
    row = books[-1]
    if snapshot.cutoff - row.event_ms > DEPTH_TTL:
        return Feature("STALE")
    bid, ask, bids, asks = row.values
    return Feature("OK", {"spreadBps": (ask-bid)*20_000/(bid+ask),
                          "depthUsdt": (bids+asks)*contract_value,
                          "imbalance": (bids-asks)/(bids+asks)})


def _derivatives(snapshot):
    oi = snapshot.stream("oi")
    rates = [items[-1] for source in ("ccxt-okx", "okx-archive")
             if (items := snapshot.stream("funding", source))]
    if not oi:
        return Feature("MISSING_OI")
    if not rates:
        return Feature("MISSING_FUNDING")
    rate = max(rates, key=lambda item: item.event_ms)
    if snapshot.cutoff - rate.event_ms > FUNDING_TTL:
        return Feature("STALE_FUNDING")
    if any(item.event_ms == rate.event_ms and item.values != rate.values for item in rates):
        return Feature("CONFLICT_FUNDING")
    if snapshot.cutoff - oi[-1].event_ms > OI_TTL:
        return Feature("STALE_OI")
    reference = snapshot.cutoff - 5*MINUTE
    prior = next((r for r in reversed(oi) if r.event_ms <= reference), None)
    if prior is None or reference - prior.event_ms > OI_TTL:
        return Feature("MISSING_OI_REFERENCE")
    return Feature("OK", {"oiChangePct": (oi[-1].values[0]/prior.values[0]-1)*100,
                          "fundingBps": rate.values[0]*10_000}, rate.source)


def _cross(snapshot, bars, index):
    if index < 2:
        return Feature("MISSING")
    if min(bars[index-2:index, 4]) <= 0:
        return Feature("ZERO_VOLUME")
    trades = snapshot.stream("trades", "binance-um")
    # Compare complete, same-minute pairs only. A stale preferred source
    # must never hide the backup. Do not stitch isolated closes together.
    usable = []
    missing = "MISSING"
    for source, label in (("binance-um", "BINANCE_CLOSED_CANDLES"),
                          ("ccxt-binance", "CCXT_BINANCE_CLOSED_CANDLES")):
        rows = snapshot.stream("candles", source)
        if not rows:
            continue
        if rows[-1].event_ms != snapshot.cutoff - MINUTE:
            if missing == "MISSING":
                missing = "STALE"
        elif len(rows) != 2 or rows[0].event_ms != snapshot.cutoff - 2*MINUTE:
            missing = "GAP"
        elif min(rows[0].values[4], rows[1].values[4]) <= 0:
            missing = "ZERO_VOLUME"
        else:
            usable.append((rows[0].values[3], rows[1].values[3], label))
    if usable:
        before, now, basis = usable[0]
        if any(left != before or right != now for left, right, _ in usable):
            return Feature("CONFLICT")
    elif not trades:
        return Feature(missing)
    else:
        # A trade-only archive provides last *observed* prints. No OHLCV
        # candle is invented, and Binance flow never stands in for OKX CVD.
        start = snapshot.cutoff - 2*MINUTE
        ticks = [row for row in trades if row.event_ms >= start]
        if not ticks:
            return Feature("STALE")
        if any(b.trade_id != a.trade_id + 1 for a, b in zip(ticks, ticks[1:])):
            return Feature("TRADE_GAP")
        last = {(tick.event_ms-start)//MINUTE: tick.values[0] for tick in ticks}
        if len(last) != 2:
            return Feature("GAP")
        before, now = last[0], last[1]
        basis = "BINANCE_OBSERVED_TRADES"
    previous = before / bars[index-2, 3]
    ratio = now / bars[index-1, 3]
    return Feature("OK", {"basisBps": (ratio-1)*10_000, "changeBps": (ratio-previous)*10_000,
                          "externalReturnBps": (now/before-1)*10_000}, basis)


def factors(bars, index, contract_value, snapshot):
    return {"B": price_volume(bars, index, contract_value),
            "C": _flow(snapshot), "D": _depth(snapshot, contract_value),
            "E": _derivatives(snapshot), "F": _cross(snapshot, bars, index)}
