package com.example.quant.realtime.live;

import com.example.quant.crypto.OkxMarketService;
import com.example.quant.latency.ExecutionPulse;
import com.example.quant.realtime.event.MarketEvent;
import com.example.quant.realtime.state.InMemoryMarketStateStore;
import jakarta.annotation.PreDestroy;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

/** Health is the intersection of the trading feeds, never a property of a pong or a successful text write. */
public final class TradingFeedHealth {
    private static final Set<String> REQUIRED = Set.of("tickers","books5","mark-price","trades","candle1m");
    private static final int WARMUP = 5;
    private final ExecutionPulse pulse;
    private final Clock clock;
    private final InMemoryMarketStateStore state;
    private final OkxMarketService market;
    private final Consumer<MarketEvent.CandleEvent> persist;
    private final Map<String,Symbol> symbols = new ConcurrentHashMap<>();
    private final ThreadPoolExecutor backfill = new ThreadPoolExecutor(2,2,0L,TimeUnit.MILLISECONDS,
            new ArrayBlockingQueue<>(128), task -> {
                var thread = new Thread(task,"okx-trading-candle-repair");
                thread.setDaemon(true);
                return thread;
            });

    public TradingFeedHealth(ExecutionPulse pulse,Clock clock,InMemoryMarketStateStore state,
                             OkxMarketService market,Consumer<MarketEvent.CandleEvent> persist) {
        this.pulse = pulse;
        pulse.watch("market_repair",backfill);
        this.clock = clock;
        this.state = state;
        this.market = market;
        this.persist = persist;
    }

    public synchronized void desired(Set<String> target) {
        for (String old : List.copyOf(symbols.keySet())) if (!target.contains(old)) {
            Symbol removed = symbols.remove(old);
            synchronized (removed) {
                pulse.marketTrust(old,true,null);
                state.clear(old);
            }
        }
        for (String symbol : target) symbols.computeIfAbsent(symbol, Symbol::new);
    }

    public void disconnected(List<String> channels) {
        for (var symbol : symbols.values()) symbol.disconnected(channels);
    }

    public void acknowledged(String name,String channel) {
        var symbol = symbols.get(name);
        if (symbol != null) symbol.acknowledge(channel);
    }

    public void maintain() {
        Instant now = clock.instant();
        for (var symbol : symbols.values()) symbol.maintain(now);
    }

    public boolean accept(MarketEvent event,String channel,Long previous,Long sequence,long receivedNanos,
                          java.util.function.BooleanSupplier current) {
        var symbol = symbols.get(event.symbol());
        if (symbol == null) return false;
        synchronized (symbol) {
            return current.getAsBoolean() && symbol.accept(event,channel,previous,sequence,receivedNanos);
        }
    }

    /** Public pre-screen only. Require a full trading connection and a book from the current healthy epoch. */
    public MarketEvent.BookEvent prefilterBook(String name) {
        Symbol symbol = symbols.get(name);
        if (symbol == null) return null;
        synchronized (symbol) {
            var now = clock.instant();
            var quote = symbol.quote;
            if (symbols.get(name) != symbol || quote == null || symbol.issue != null || !pulse.trusted(name)
                    || !closedMinute(now).equals(symbol.minute)
                    || !InMemoryMarketStateStore.freshPrice(symbol.price,now)
                    || !InMemoryMarketStateStore.freshPrice(symbol.mark,now)
                    || !recent(quote.receivedAt(),now) || !recent(quote.eventTime(),now)) return null;
            return quote;
        }
    }

    private static boolean recent(Instant at,Instant now) {
        return at != null && !at.isAfter(now) && !at.isBefore(now.minusMillis(250));
    }

    @PreDestroy public void close() {
        backfill.shutdownNow();
        disconnected(List.copyOf(REQUIRED));
    }

    private final class Symbol {
        final String name;
        final Set<String> acknowledged = new HashSet<>();
        final Map<String,Long> sequences = new HashMap<>();
        final Set<String> gaps = new HashSet<>();
        Instant book, price, mark, minute;
        MarketEvent.BookEvent quote;
        Instant retry = Instant.EPOCH;
        Instant tapeReady = Instant.EPOCH;
        boolean hasTrades, repairing;
        int required = WARMUP;
        String issue;

        Symbol(String name) {
            this.name = name;
            issue = "MARKET_SUBSCRIPTION_PENDING";
            pulse.marketTrust(name,false,issue);
        }

        synchronized void disconnected(List<String> channels) {
            if (symbols.get(name) != this) return;
            acknowledged.removeAll(channels);
            channels.forEach(sequences::remove);
            gaps.removeAll(channels);
            if (channels.contains("books5")) book = null;
            if (channels.contains("mark-price")) mark = null;
            if (channels.contains("trades")) {
                price = null;
                if (hasTrades) tapeReady = clock.instant().plusSeconds(60);
            }
            if (channels.contains("candle1m")) retry = Instant.EPOCH;
            trust("MARKET_DISCONNECTED");
        }

        synchronized void acknowledge(String channel) {
            if (symbols.get(name) != this || !acknowledged.add(channel)) return;
            Instant now = clock.instant();
            if ("candle1m".equals(channel)) checkMinutes(now);
            evaluate(now);
        }

        synchronized void maintain(Instant now) {
            if (symbols.get(name) != this) return;
            if (acknowledged.contains("candle1m") && !closedMinute(now).equals(minute)) checkMinutes(now);
            evaluate(now);
        }

        synchronized boolean accept(MarketEvent event,String channel,Long previous,Long sequence,long receivedNanos) {
            if (symbols.get(name) != this) return false;
            Long last = sequences.get(channel);
            boolean reset = previous != null && previous == -1L;
            boolean tape = event instanceof MarketEvent.TradeEvent;
            if (sequence != null && last != null && !reset
                    && (sequence < last || !tape && sequence.equals(last))) return false;
            boolean gap = sequence != null && previous != null && last != null && !reset
                    && !previous.equals(last) && !sequence.equals(last);
            if (gap) {
                // A concurrent submitter must see the gap before the new book can become visible.
                gaps.add(channel);
                trust("MARKET_SEQUENCE_GAP");
                if (tape) tapeReady = clock.instant().plusSeconds(60);
                pulse.count("market_sequence_gap");
            }
            if (!state.accept(event)) return false;
            Instant now = clock.instant();
            if (sequence != null) {
                // Snapshot sequence IDs may jump. Only an explicit predecessor proves a missing link.
                if (reset || previous != null && previous.equals(last)) gaps.remove(channel);
                sequences.put(channel,sequence);
            }
            if (event instanceof MarketEvent.BookEvent) book = event.eventTime();
            else if (event instanceof MarketEvent.MarkEvent) mark = event.eventTime();
            else if (tape || event instanceof MarketEvent.TickEvent) {
                if (tape) hasTrades = true;
                if (price == null || event.eventTime().isAfter(price)) price = event.eventTime();
            } else if (event instanceof MarketEvent.CandleEvent bar && bar.confirmed()) {
                checkMinutes(now);
            }
            evaluate(now);
            if (issue == null && event instanceof MarketEvent.BookEvent snapshot && "books5".equals(channel))
                quote = snapshot;
            pulse.measure("market_processing",System.nanoTime() - receivedNanos);
            // Even while a new entry is blocked, each accepted market change can matter for existing risk.
            pulse.market(event,receivedNanos);
            return true;
        }

        private void evaluate(Instant now) {
            String reason = !acknowledged.containsAll(REQUIRED) ? "MARKET_SUBSCRIPTION_PENDING"
                    : !gaps.isEmpty() || now.isBefore(tapeReady) ? "MARKET_SEQUENCE_GAP"
                    : !InMemoryMarketStateStore.freshPrice(price,now) ? "MARKET_PRICE_STALE"
                    : !InMemoryMarketStateStore.freshPrice(book,now) ? "MARKET_BOOK_STALE"
                    : !InMemoryMarketStateStore.freshPrice(mark,now) ? "MARKET_MARK_STALE"
                    : !closedMinute(now).equals(minute) ? "MARKET_CANDLE_GAP" : null;
            trust(reason);
        }

        private void trust(String reason) {
            if (java.util.Objects.equals(issue,reason)) return;
            issue = reason;
            if (reason != null) quote = null;
            pulse.marketTrust(name,reason == null,reason);
        }

        private void checkMinutes(Instant now) {
            Instant target = closedMinute(now);
            if (minute != null && target.isAfter(minute))
                required = (int) Math.max(WARMUP,Math.min(299,Duration.between(minute,target).toMinutes()));
            if (state.contiguousMinutes(name,now) >= required) {
                minute = target;
                required = WARMUP;
                return;
            }
            if (repairing || now.isBefore(retry) || market == null || !acknowledged.contains("candle1m")) return;
            // Allow a normal close to arrive before spending the public REST budget on a missing minute.
            if (minute != null && target.equals(minute.plusSeconds(60)) && now.isBefore(target.plusSeconds(62))) return;
            repairing = true;
            retry = now.plusSeconds(5);
            int limit = Math.max(30,required + 1);
            try {
                backfill.execute(() -> repair(limit));
            } catch (RejectedExecutionException full) {
                repairing = false;
                pulse.count("market_repair_rejected");
            }
        }

        private void repair(int limit) {
            try {
                if (symbols.get(name) != this) return;
                var rows = market.candles(name,"1m",limit,Duration.ofSeconds(3));
                Instant arrived = clock.instant();
                var history = new ArrayList<MarketEvent.CandleEvent>();
                for (var row : rows) {
                    if (row == null || row.timestamp() == null || row.timestamp().isAfter(closedMinute(arrived))
                            || row.timestamp().getNano() != 0 || row.timestamp().getEpochSecond() % 60 != 0) continue;
                    var bar = new MarketEvent.CandleEvent(name,"1m",row.timestamp(),row.open(),row.high(),row.low(),
                            row.close(),row.volume(),true,arrived,arrived);
                    if (com.example.quant.pit.PitCandleView.confirmed(bar).isPresent()) history.add(bar);
                }
                synchronized (this) {
                    if (symbols.get(name) != this || backfill.isShutdown()) return;
                    var added = state.mergeMissingHistory(name,history,arrived);
                    if (!added.isEmpty()) {
                        added.forEach(persist);
                        pulse.count("market_gap_backfilled");
                    }
                    checkMinutes(clock.instant());
                    evaluate(clock.instant());
                }
            } catch (RuntimeException failure) {
                pulse.count("market_repair_failed");
            } finally {
                synchronized (this) { repairing = false; }
            }
        }
    }

    private static Instant closedMinute(Instant now) {
        return now.truncatedTo(ChronoUnit.MINUTES).minusSeconds(60);
    }
}
