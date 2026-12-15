package com.example.quant.fund;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.Set;

/**
 * Offline risk checks. A clean check is never a broker authorization. Account values
 * must come from a reconciled fund ledger, never from the settings form.
 */
final class FundRisk {
    static final ZoneId ZONE = ZoneId.of("Europe/Dublin");
    private static final Set<String> SYMBOLS = Set.of("BTC-USDT-SWAP", "ETH-USDT-SWAP");

    record Snapshot(Instant accountAt, Instant quoteAt, LocalDate day, BigDecimal dayStart, BigDecimal peak,
                    BigDecimal equity, boolean reconciled, boolean protectedPositions, boolean flatAndNoPending) {}

    /** Quantity is in base currency. Costs include round-trip fees, slippage and any payable funding. */
    record Entry(long version, String symbol, int leverage, boolean longSide, boolean nervous,
                 BigDecimal entry, BigDecimal stop, BigDecimal quantity, BigDecimal costs, boolean attachedStop,
                 BigDecimal atr) {}

    record State(Instant lastAccountAt, LocalDate day, BigDecimal dayStart, BigDecimal peak,
                 LocalDate blockedDay, String brake, boolean reviewRequested) {
        static State initial() {
            return new State(null, null, null, null, null, null, false);
        }

        State requestReview() {
            if (brake == null || reviewRequested) throw new IllegalArgumentException("没有可申请复核的熔断");
            return new State(lastAccountAt, day, dayStart, peak, blockedDay, brake, true);
        }

        State lock(String reason) {
            // Do not hide an existing drawdown latch behind a subsequent outage.
            return new State(lastAccountAt, day, dayStart, peak, blockedDay,
                    "DRAWDOWN".equals(brake) ? brake : reason, false);
        }
    }

    record Decision(State state, String reason, BigDecimal projectedLoss) {
        // These are required actions for a future demo adapter. There is no execution capability here.
        boolean cancelExposureIncreasingOrders() { return state.brake() != null; }
        boolean keepProtectiveStops() { return true; }
    }

    static Decision assess(FundConfig config, State prior, Snapshot s, Entry entry, Instant now) {
        if (s == null || !s.reconciled || !fresh(s.accountAt, now)
                || prior.lastAccountAt != null && s.accountAt.isBefore(prior.lastAccountAt)
                || !LocalDate.ofInstant(now, ZONE).equals(s.day)
                || !LocalDate.ofInstant(s.accountAt, ZONE).equals(s.day)
                || !positive(s.dayStart) || !positive(s.peak) || s.equity == null
                || s.peak.compareTo(s.dayStart) < 0 || s.peak.compareTo(s.equity) < 0
                || prior.peak != null && s.peak.compareTo(prior.peak) < 0
                || s.day.equals(prior.day) && s.dayStart.compareTo(prior.dayStart) != 0)
            return block(prior, "ACCOUNT_UNVERIFIED", null);

        BigDecimal dayRoom = s.equity.subtract(s.dayStart).add(config.dailyBudget(s.dayStart));
        BigDecimal peakRoom = s.equity.subtract(s.peak).add(config.drawdownBudget(s.peak));
        State state = new State(s.accountAt, s.day, s.dayStart, s.peak,
                dayRoom.signum() <= 0 ? s.day : prior.blockedDay, prior.brake, prior.reviewRequested);
        if (peakRoom.signum() <= 0) return block(state, "DRAWDOWN", null);
        if (s.day.equals(state.blockedDay)) return block(state, "DAILY_LOSS", null);
        if (!s.protectedPositions) return block(state, "PROTECTION_UNCONFIRMED", null);
        if (!fresh(s.quoteAt, now)) return block(state, "QUOTE_STALE", null);

        if (state.brake != null) {
            // Recheck without an order. A settings edit, process restart or account recovery alone never unlocks.
            if (!state.reviewRequested || entry != null || !s.flatAndNoPending
                    || prior.lastAccountAt != null && !s.accountAt.isAfter(prior.lastAccountAt))
                return new Decision(state, "BRAKE_LOCKED", null);
            return new Decision(new State(s.accountAt, s.day, s.dayStart, s.peak, null, null, false),
                    "REVIEWED_RESEARCH_ONLY", null);
        }
        if (entry == null) return new Decision(state, "OBSERVED", null);
        if (!s.flatAndNoPending) return block(state, "FUND_BUSY", null);
        if (entry.version != config.version() || entry.symbol == null || !SYMBOLS.contains(entry.symbol)
                || entry.leverage < config.minLeverage() || entry.leverage > config.maxLeverage()
                || !positive(entry.entry) || !positive(entry.quantity) || entry.costs == null || entry.costs.signum() < 0)
            return block(state, "ENTRY_INVALID", null);
        if (!entry.attachedStop || !positive(entry.stop)
                || (entry.longSide ? entry.stop.compareTo(entry.entry) >= 0 : entry.stop.compareTo(entry.entry) <= 0))
            return block(state, "STOP_INVALID", null);
        BigDecimal distance = entry.entry.subtract(entry.stop).abs();
        BigDecimal loss = distance.multiply(entry.quantity).add(entry.costs);
        BigDecimal leverage = BigDecimal.valueOf(entry.leverage);
        BigDecimal notional = entry.entry.multiply(entry.quantity);
        // The research portfolio caps gross notional at equity; leverage only alters margin.
        if (notional.compareTo(s.equity) > 0 || notional.compareTo(s.equity.multiply(new BigDecimal("0.90")).multiply(leverage)) > 0)
            return block(state, "EXPOSURE_LIMIT", loss);
        // Same conservative distance proxy as offline research. It does not replace exchange liquidation checks.
        if (distance.add(entry.entry.movePointLeft(2)).multiply(leverage).compareTo(entry.entry) >= 0)
            return block(state, "STOP_BUFFER", loss);
        if (loss.compareTo(s.equity.movePointLeft(2)) >= 0
                || loss.compareTo(config.tradeBudget(s.equity, entry.nervous)) > 0)
            return block(state, "TRADE_LIMIT", loss);
        BigDecimal sizedLoss = loss;
        if (entry.nervous) {
            BigDecimal referenceCap = config.maxLeverage() == 1 ? s.equity.multiply(new BigDecimal("0.90")) : s.equity;
            if (!positive(entry.atr) || notional.multiply(BigDecimal.valueOf(2)).compareTo(referenceCap) > 0)
                return block(state, "NERVOUS_SIZE", loss);
            BigDecimal normalLoss = entry.atr.multiply(new BigDecimal("1.5")).multiply(entry.quantity).add(entry.costs);
            sizedLoss = normalLoss.max(loss).multiply(BigDecimal.valueOf(2));
            if (sizedLoss.compareTo(config.tradeBudget(s.equity, false)) > 0
                    || sizedLoss.compareTo(s.equity.movePointLeft(2)) >= 0)
                return block(state, "NERVOUS_SIZE", loss);
        }
        if (sizedLoss.compareTo(dayRoom) >= 0 || sizedLoss.compareTo(peakRoom) >= 0)
            return block(state, "INSUFFICIENT_HEADROOM", loss);
        return new Decision(state, "EXAM_UNVERIFIED", loss);
    }

    private static boolean positive(BigDecimal value) {
        return value != null && value.signum() > 0;
    }

    private static boolean fresh(Instant at, Instant now) {
        return at != null && !at.isAfter(now) && !at.isBefore(now.minusSeconds(5));
    }

    private static Decision block(State state, String reason, BigDecimal projectedLoss) {
        return new Decision(state.lock(reason), reason, projectedLoss);
    }
}
