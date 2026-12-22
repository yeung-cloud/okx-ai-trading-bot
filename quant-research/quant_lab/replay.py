"""Continuous single-position research account, independent of the locked pairs.

Use V11 order construction and V10 controls. The archived book checked the
volume of the entry minute before accepting an opening fill. Here orders and
scheduled exit decisions use only prior liquidity. Absence of a print defers
a pending exit to the first executable minute. It cannot revoke an entry.
"""
from collections import Counter, defaultdict
from itertools import zip_longest
import math

import numpy as np

from .legacy import book, cfg, decide, e, risk, simulate
from .public import MINUTE


def _close(market, tag, native, start, right, side, bracket, equity, peak, opening,
           config, fee, slip, nervous):
    entry, stop, target, units, _, _ = bracket
    initial, unit_r = stop, abs(entry-stop)
    expiry = start + (30 if nervous else 60)
    marks = []
    funding, ambiguous = 0., False
    brake = None
    reason = ""
    signal_minute = None
    for minute in range(start, right):
        if minute // 480 != start // 480:
            raise ValueError("unresolved regular funding interval")
        price = market.bars[minute, 0]
        if minute > start and minute in market.funding:
            # A known non-standard settlement is paid by a long for a
            # positive rate. Unknown rates are never invented.
            funding += units * side * price * market.funding[minute]
        k = minute // 5
        if not reason:
            if minute >= expiry:
                reason = "timeout"
            elif market.feature.regime[k] == simulate.FREE_FALL:
                reason = "free_fall"
            elif tag == decide.TREND and market.feature.trend[k] * native < 0:
                reason = "trend_reversal"
        if reason and signal_minute is None:
            signal_minute = minute
        _, high, low, close, volume = market.bars[minute]
        if volume <= 0:
            if not brake:
                brake = dict(at=e.iso(e.START + (minute+1)*MINUTE), reason="NO_VOLUME")
            if not reason:
                reason = "resumed_exit"
                signal_minute = minute + 1
        elif reason:
            # A scheduled order stays pending until the first observed print.
            break
        else:
            hit = low <= stop if side > 0 else high >= stop
            take = high >= target if side > 0 else low <= target
            if hit:
                ambiguous = bool(take)
                price = min(price, stop) if side > 0 else max(price, stop)
                reason = "trail" if stop != initial else "stop"
                break
            if take:
                price = max(price, target) if side > 0 else min(price, target)
                reason = "target"
                break
        mark = equity + units*side*(close-entry) - units*entry*fee - funding
        marks.append(mark)
        peak = max(peak, mark)
        if mark <= peak - risk.limit(config["drawdown"], peak, .15):
            reason, brake = reason or "equity_brake", dict(at=e.iso(e.START + (minute+1)*MINUTE), reason="DRAWDOWN")
        elif mark <= opening - risk.limit(config["daily"], opening, .03) and not brake:
            reason, brake = "equity_brake", dict(at=e.iso(e.START + (minute+1)*MINUTE), reason="DAY")
        if not reason:
            stop = simulate.raise_stop(side, stop, entry, close, unit_r, market.feature.atr[k],
                                       tag, fee, slip, market.tick)
    else:
        raise ValueError("incomplete position history")
    gross = units*side*(price-market.bars[start, 0])
    exit_price = price*(1-side*slip)
    fees = units*(entry+exit_price)*fee
    net = units*side*(exit_price-entry) - fees - funding
    marks.append(equity + net)
    row = dict(exit=e.iso(e.START + minute*MINUTE), exitIndex=int(minute), exitEstimate=exit_price,
               stop=initial, finalStop=stop, target=target, minutes=int(minute-start),
               gross=gross, slippage=gross-units*side*(exit_price-entry),
               net=net, fee=fees, reason=reason, ambiguous=ambiguous,
               funding=funding, nervous=bool(nervous))
    row["exitSignalIndex"] = int(signal_minute if signal_minute is not None else minute)
    row["waitedMinutes"] = int(minute - row["exitSignalIndex"])
    return minute, marks, row, brake


def replay(markets, days, pools, early, late, chosen, left, right, config, scale=1):
    if not 0 <= left < right <= len(days)*5 or scale not in (1, 2) or config != cfg():
        raise ValueError("invalid period, changed costs or risk")
    for pool, base, stricter, side in zip(pools, early, late, chosen, strict=True):
        if (np.any(np.abs(base) != np.abs(side)) or np.any((stricter != 0) & (stricter != base))
                or np.any((side != base) & ~np.isin(pool.regime, decide.TAGS))):
            raise ValueError("changed opening gate or protected regime")
    states = [simulate.State() for _ in markets]
    cash = peak = float(config["capital"])
    curve = np.full(right-left, np.nan)
    pending, day, session, paused = left, None, None, None
    count = 0
    low, high = simulate.PLAN["dailyGoal"]
    errors, locks, rows = Counter(), [], []
    fee = .0005 * scale
    indices = np.flatnonzero(np.logical_or.reduce([s[left:right] != 0 for s in early])) + left
    for i in indices:
        if i//1440 != session:
            count, session = 0, i//1440
        if count >= high:
            errors["dailyLimit"] += 1
            continue
        active = late if count >= low else early
        if not any(side[i] for side in active):
            errors["higherThreshold"] += 1
            continue
        k = i // 5
        if i < pending or days[k] == paused:
            errors["holdingOrPaused"] += 1
            continue
        if days[k] != day:
            day, opening = days[k], cash
        room = risk.allowance(config, cash, opening, peak)
        if room <= 0:
            break
        for market, pool, base, choice, state in zip(markets, pools, active, chosen, states, strict=True):
            native = int(base[i])
            if not native:
                continue
            if i < state.next_minute:
                errors["cooldown"] += 1
                continue
            tag = int(pool.regime[i])
            if (not pool.eligible[i] or tag not in simulate.STOP or native != pool.side[i]
                    or abs(native) != 1 or market.feature.blocked[k] or i == 0
                    or not 5 <= i % 480 < 420 or not market.bars[i-1, 4] > 0
                    or market.feature.regime[k] == simulate.FREE_FALL
                    or tag == decide.TREND and market.feature.trend[k] != native):
                raise ValueError("unsafe original candidate")
            nervous = market.feature.regime[k] == simulate.NERVOUS
            slip = market.slip * scale
            factor = state.multiplier()
            budget = min(room, risk.limit(config["trade"], cash, .01) * factor)
            account = dict(cfg=config, equity=cash)
            original, failure = book.order(market, pool, i, native, fee, slip, budget, account, nervous)
            if failure:
                errors[failure] += 1
                continue
            side, bracket = int(choice[i]), original
            if side != native:
                bracket, failure = book.order(market, pool, i, side, fee, slip, budget, account, nervous)
                if failure:
                    side, bracket = native, original
                    errors["directionFallback"] += 1
            end, marks, row, brake = _close(market, tag, native, i, right, side, bracket, cash, peak,
                                            opening, config, fee, slip, nervous)
            entry, _, _, units, leverage, planned = bracket
            row.update(symbol=market.symbol, entryIndex=int(i), entry=e.iso(e.START + i*MINUTE),
                       entryQuality="OPEN_ESTIMATE" if market.bars[i, 4] > 0 else "NO_PRINT_ESTIMATE",
                       entryEstimate=entry, side="long" if side > 0 else "short", regime=decide.LABEL[tag],
                       equityBefore=cash, equityAfter=marks[-1], units=units, leverage=leverage,
                       plannedLoss=planned, lossesBefore=state.losses, riskFactor=factor,
                       originalSide="long" if native > 0 else "short")
            rows.append(row)
            count += 1
            curve[i-left:end+1-left] = marks
            state.settle(end, row["net"])
            cash, peak, pending = marks[-1], max(peak, max(marks)), end+1
            if cash <= peak-risk.limit(config["drawdown"], peak, .15):
                brake = dict(at=row["exit"], reason="DRAWDOWN")
            elif not brake and cash <= opening-risk.limit(config["daily"], opening, .03):
                brake = dict(at=row["exit"], reason="DAY")
            if brake:
                locks.append(brake)
                paused = day
            break
        if locks and locks[-1]["reason"] == "DRAWDOWN":
            break
    nav = np.r_[float(config["capital"]), curve]
    carry = np.maximum.accumulate(np.where(np.isfinite(nav), np.arange(len(nav)), 0))
    return dict(curve=nav[carry[1:]], ledger=rows, ending=cash, locks=locks, rejected=dict(errors))


def reconcile(rows, frozen):
    """Compare every field in each frozen V10 row except the run label."""
    first = None
    errors = matched = 0
    for i, (current, prior) in enumerate(zip_longest(rows, frozen)):
        if current is None or prior is None:
            field = "rowCount"
        else:
            field = next((k for k, v in prior.items() if k != "policy" and str(current[k]) != v), None)
        if field is not None:
            errors += 1
            if first is None:
                first = dict(row=i+1, field=field)
        else:
            matched += 1
    return dict(matched=matched, mismatches=errors, first=first)


def _breakdown(rows, field):
    parts = defaultdict(list)
    for row in rows:
        parts[row[field]].append(row["net"])
    return {k: dict(trades=len(values), net=sum(values), wins=sum(int(x > 0) for x in values))
            for k, values in parts.items()}


def stats(run, initial, scale):
    rows = run["ledger"]
    curve = run["curve"]
    if len(curve) >= 2880:
        result = e.metrics(curve, initial, 1440, len(rows))
    else:
        nav = np.r_[initial, curve]
        result = dict(returnPct=100*(run["ending"]/initial-1), trades=len(rows), sharpe=None,
                      drawdownPct=100*np.max(1-nav/np.maximum.accumulate(nav)))
    costs = {name: sum(r[key] for r in rows) for name, key in
             (("gross", "gross"), ("slippage", "slippage"), ("fees", "fee"), ("funding", "funding"))}
    net = run["ending"]-initial
    if not math.isclose(costs["gross"]-costs["slippage"]-costs["fees"]-costs["funding"], net,
                        abs_tol=1e-8, rel_tol=1e-10):
        raise ValueError("expense reconciliation failed")
    regimes = _breakdown(rows, "regime")
    for label, stats_by_regime in regimes.items():
        subset = [row for row in rows if row["regime"] == label]
        stats_by_regime.update(bySide=_breakdown(subset, "side"), byOriginalSide=_breakdown(subset, "originalSide"))
    return dict(**result, **costs, net=net, ending=run["ending"], scale=scale,
                changed=sum(r["side"] != r["originalSide"] for r in rows), rejected=run["rejected"],
                breaks=dict(Counter(event["reason"] for event in run["locks"])),
                stopOverruns=sum(int(-r["net"] > r["plannedLoss"]+1e-8) for r in rows),
                ambiguous=sum(r["ambiguous"] for r in rows),
                delayedExits=sum(r["waitedMinutes"] > 0 for r in rows),
                unverifiedEntries=sum(r["entryQuality"] == "NO_PRINT_ESTIMATE" for r in rows),
                bySymbol=_breakdown(rows, "symbol"), byRegime=regimes,
                bySide=_breakdown(rows, "side"))
