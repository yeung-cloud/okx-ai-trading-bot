"""Split decision-time context from future labels and realized V1 outcomes."""
from dataclasses import dataclass
from datetime import datetime, timezone
import math

MINUTE = 60_000
HORIZONS = (15, 30, 60)
ACTIVE = ("trend", "range")


@dataclass(frozen=True)
class Funding:
    """V1's minute indices, [start, end) coverage, and open gap boundaries."""
    rates: dict
    start: int
    end: int
    gaps: tuple

    def window(self, bars, first, last):
        if first < self.start or last >= self.end:
            return "NO_ARCHIVE", None
        if any(first < b and last > a for a, b in self.gaps):
            return "ARCHIVE_GAP", None
        charges = []
        for index in range(first + 1, last + 1):
            if index in self.rates:
                price, volume = bars[index, 0], bars[index, 4]
                if not (math.isfinite(volume) and volume > 0 and math.isfinite(price) and price > 0
                        and math.isfinite(self.rates[index])):
                    return "ARCHIVE_GAP", None
                charges.append(self.rates[index] * price / bars[first, 0] * 10_000)
        return ("OBSERVED" if charges else "NO_SETTLEMENT"), math.fsum(charges)


def move(change):
    return "" if change is None else "1" if change > 0 else "-1" if change < 0 else "0"


def outcome(bars, i, locked, funding):
    """Signed market returns, *not* baseline P&L. Horizon h matures at t+h+1.

    The endpoint uses its open price, but the V1 availability check needs the
    completed endpoint minute's volume. Keep a missing label distinct from 0.
    """
    if (i < 0 or i + max(HORIZONS) >= len(bars)
            or not math.isfinite(bars[i, 4]) or bars[i, 4] <= 0):
        raise ValueError("unpriced entry or incomplete label horizon")
    opening = bars[i, 0]
    fields = {}
    for h in HORIZONS:
        exit_price, volume = bars[i+h, 0], bars[i+h, 4]
        if not (math.isfinite(opening) and math.isfinite(exit_price) and min(opening, exit_price) > 0
                and math.isfinite(volume) and volume >= 0):
            raise ValueError("invalid price or volume")
        change = (exit_price / opening - 1)*10_000 if volume > 0 else None
        if move(change) != locked["move"+str(h)]:
            raise ValueError("market label differs from frozen opportunity")
        status, charge = funding.window(bars, i, i+h)
        if h == max(HORIZONS):
            fields["fundingStatus"] = status
        fields[f"return{h}Bps"] = change
        fields[f"funding{h}Bps"] = charge if change is not None else None
    return fields


def prior_context(bars, index, contract, nervous, count):
    from quant_lab.features import price_volume

    feature = price_volume(bars, index, contract)
    if feature.status not in ("OK", "ZERO_VOLUME"):
        raise ValueError("incomplete historical feature context")
    return dict(features=feature.values or None, featureStatus=feature.status,
                extremeVolatility=bool(nervous), simultaneousSignal=count > 1, signalCount=count,
                lowLiquidity=None, lowLiquidityProxy=feature.status == "ZERO_VOLUME")


def signal_count(early, late, index, prior_entries, asset, native, daily_goal):
    # Count candidates before the single-position account picks one instrument.
    threshold, limit = daily_goal
    signals = late if prior_entries >= threshold else early
    if not 0 <= prior_entries < limit or native not in (-1, 1) or signals[asset][index] != native:
        raise ValueError("candidate differs from frozen UTC-day gate")
    return sum(int(series[index] != 0) for series in signals)


def check_pair(locked, ledger, origin, previous):
    i = int(locked["entryIndex"])
    stamp = datetime.fromtimestamp((origin+i*MINUTE)/1000, timezone.utc).isoformat()
    if (i <= previous or i != ledger["entryIndex"] or locked["entry"] != stamp
            or any(locked[key] != ledger[key] for key in ("symbol", "entry", "regime"))
            or locked["regime"] not in (*ACTIVE, "breakout", "transition")
            or locked["baseline"] not in ("long", "short")
            or not locked["baseline"] == ledger["originalSide"] == ledger["side"] == locked["A"]["side"]
            or locked["A"]["evaluated"] is not True
            or locked["A"]["ready"] is not (locked["regime"] in ACTIVE)):
        raise ValueError("frozen V1 decision and account differ")
    return i


def split(index, windows):
    period, = [k for k, (left, right) in windows.items() if left <= index < right]
    return period
