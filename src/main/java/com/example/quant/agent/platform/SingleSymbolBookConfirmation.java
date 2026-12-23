package com.example.quant.agent.platform;

import com.example.quant.agent.platform.SingleSymbolEntryRisk.Book;
import com.example.quant.agent.platform.SingleSymbolEntryRisk.SignalChanged;
import com.example.quant.agent.platform.SingleSymbolEntryRisk.SignalWindow;
import com.example.quant.crypto.OkxRestClient;
import com.example.quant.okxtrade.OkxInstrumentRules;
import com.example.quant.realtime.event.MarketEvent.BookEvent;
import com.example.quant.realtime.event.MarketEvent.BookLevel;
import java.math.BigDecimal;
import java.util.List;

/**
 * One attempt, on its submitting thread. A newer books5 observation can invalidate an already sized
 * order, never enlarge it, reprice it, refresh its original lifetime or replace a required REST check.
 */
final class SingleSymbolBookConfirmation {
    private final SignalWindow window;
    private final OkxInstrumentRules rules;
    private final boolean buy;
    private final boolean maker;
    private final BigDecimal reference;
    private final BigDecimal size;
    private final BigDecimal slipPct;
    private Book checked;
    private BookEvent refreshedFor;

    SingleSymbolBookConfirmation(SignalWindow window, OkxInstrumentRules rules, boolean buy, boolean maker,
                                 BigDecimal reference, BigDecimal size, BigDecimal slipPct, Book original) {
        this.window = window;
        this.rules = rules;
        this.buy = buy;
        this.maker = maker;
        this.reference = reference;
        this.size = size;
        this.slipPct = slipPct;
        this.checked = original;
    }

    /** Only a changed, truncated side can require one more depth read. Never call REST at the wire. */
    void verify(OkxRestClient rest) {
        BookEvent newer = inconclusive();
        if (newer == null) return;
        if (refreshedFor != null) throw unverified();
        refreshedFor = newer;
        try {
            Book complete = SingleSymbolEntryRisk.preflight(window,
                    () -> SingleSymbolEntryRisk.book(rest, rules.instId(), buy, slipPct));
            if (complete.timestamp() < newer.eventTime().toEpochMilli()) throw unverified();
            window.requireCurrent(reference, maker ? rules.normalizePrice(complete.makerPrice()) : complete.entry());
            if (complete.contracts().compareTo(size) < 0) throw insufficient();
            checked = complete;
            beforeSend();
        } catch (SignalChanged changed) {
            throw changed;
        } catch (RuntimeException unavailable) {
            throw unverified();
        }
    }

    void beforeSend() {
        if (inconclusive() != null) throw unverified();
    }

    private BookEvent inconclusive() {
        if (window == null || window.latestBook() == null) return null;
        try {
            return assess(window.latestBook().get());
        } catch (SignalChanged changed) {
            throw changed;
        } catch (RuntimeException failure) {
            throw unverified();
        }
    }

    private BookEvent assess(BookEvent update) {
        if (update == null) return null;
        if (!rules.instId().equals(update.symbol()) || update.eventTime() == null || update.receivedAt() == null)
            throw unverified();
        long time = update.eventTime().toEpochMilli();
        // The REST snapshot supersedes a tie visible at evaluation, but never a subsequent conflicting arrival.
        if (time < checked.timestamp() || time == checked.timestamp()
                && (update == refreshedFor || !update.receivedAt().isAfter(window.evaluatedAt()))) return null;
        BigDecimal bid = best(update.bids(), false);
        BigDecimal ask = best(update.asks(), true);
        if (bid.compareTo(ask) > 0) throw unverified();
        var levels = buy ? update.asks() : update.bids();
        BigDecimal best = buy ? ask : bid;
        BigDecimal executable = maker ? rules.normalizePrice(buy ? bid : ask) : best;
        window.requireCurrent(reference, executable);
        BigDecimal band = best.multiply(slipPct.movePointLeft(2));
        BigDecimal covered = BigDecimal.ZERO;
        // If all five visible levels are unchanged, the original full-depth proof still applies.
        boolean same = levels.size() == 5 && checked.prefix().size() == 5;
        for (int i = 0; i < levels.size(); i++) {
            BookLevel level = levels.get(i);
            BigDecimal price = level.price();
            if (price.subtract(best).abs().compareTo(band) > 0) throw insufficient();
            covered = covered.add(level.size());
            if (covered.compareTo(size) >= 0) return null;
            same = same && price.compareTo(checked.prefix().get(i).price()) == 0
                    && level.size().compareTo(checked.prefix().get(i).size()) == 0;
        }
        return same ? null : update;
    }

    private static BigDecimal best(List<BookLevel> levels, boolean ascending) {
        if (levels == null || levels.isEmpty() || levels.size() > 5) throw unverified();
        BigDecimal previous = null;
        for (BookLevel level : levels) {
            if (level == null || level.price() == null || level.price().signum() <= 0
                    || level.size() == null || level.size().signum() <= 0) throw unverified();
            if (previous != null && (ascending ? level.price().compareTo(previous) <= 0
                    : level.price().compareTo(previous) >= 0)) throw unverified();
            previous = level.price();
        }
        return levels.get(0).price();
    }

    private static SignalChanged unverified() {
        return new SignalChanged("ENTRY_BOOK_UNCONFIRMED: 盘口已变动，原委托数量的可成交深度无法确认");
    }

    private static SignalChanged insufficient() {
        return new SignalChanged("ENTRY_BOOK_DEPTH_CHANGED: 最新盘口在滑点限制内的深度不足，等待重新评估");
    }
}
