package com.example.quant.realtime.state;

import com.example.quant.pit.PitCandleView;
import com.example.quant.pit.PointInTimeClock;
import com.example.quant.pit.Visibility;
import com.example.quant.realtime.event.MarketEvent;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.Collections;
import java.util.Deque;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import org.springframework.stereotype.Component;

/**
 * 快层纯内存行情状态存储（零 DB / Redis IO）：
 * <ul>
 *   <li>每币维护 1m K 线环形缓冲（含当前未收盘 K 线，最多 300 根）</li>
 *   <li>最新 5 档盘口快照与点差/深度计算</li>
 *   <li>最近 60 秒成交流窗口（买卖盘失衡统计）</li>
 *   <li>单调时间戳校验，丢弃乱序/陈旧消息</li>
 * </ul>
 */
@Component
public class InMemoryMarketStateStore {
    private static final int MAX_CANDLES = 300;
    private static final Duration TRADE_WINDOW = Duration.ofSeconds(60);
    private static final BigDecimal TEN_THOUSAND = BigDecimal.valueOf(10_000L);

    private final Map<String, MutableSymbolState> states = new ConcurrentHashMap<>();
    private final AtomicLong decisionSequence = new AtomicLong();
    private final PointInTimeClock clock;

    public InMemoryMarketStateStore() {
        this(Instant::now);
    }

    public InMemoryMarketStateStore(PointInTimeClock clock) {
        this.clock = clock;
    }

    /** 读交易时钟，确保决策、校验及回放使用同一时间源。 */
    public Instant now() { return clock.now(); }

    public record SymbolMarketView(
            String symbol,
            List<MarketEvent.CandleEvent> candles1m,
            MarketEvent.TickEvent latestTick,
            MarketEvent.BookEvent latestBook,
            BigDecimal lastPrice,
            BigDecimal spreadBps,
            BigDecimal top5BidDepthUsdt,
            BigDecimal top5AskDepthUsdt,
            BigDecimal buyTradeVolume60s,
            BigDecimal sellTradeVolume60s,
            Instant lastUpdateAt,
            @com.fasterxml.jackson.annotation.JsonIgnore long decisionSequence
    ) {
        public SymbolMarketView(String symbol, List<MarketEvent.CandleEvent> candles1m,
                                MarketEvent.TickEvent latestTick, MarketEvent.BookEvent latestBook,
                                BigDecimal lastPrice, BigDecimal spreadBps, BigDecimal top5BidDepthUsdt,
                                BigDecimal top5AskDepthUsdt, BigDecimal buyTradeVolume60s,
                                BigDecimal sellTradeVolume60s, Instant lastUpdateAt) {
            this(symbol, candles1m, latestTick, latestBook, lastPrice, spreadBps, top5BidDepthUsdt,
                    top5AskDepthUsdt, buyTradeVolume60s, sellTradeVolume60s, lastUpdateAt, 0L);
        }

        public BigDecimal bestBid() {
            if (latestBook != null && latestBook.bids() != null && !latestBook.bids().isEmpty()) {
                return latestBook.bids().get(0).price();
            }
            return latestTick == null ? lastPrice : latestTick.bidPrice();
        }

        public BigDecimal bestAsk() {
            if (latestBook != null && latestBook.asks() != null && !latestBook.asks().isEmpty()) {
                return latestBook.asks().get(0).price();
            }
            return latestTick == null ? lastPrice : latestTick.askPrice();
        }

        /** 盘口买盘占比 (0..1)，无成交数据时返回 0.5 */
        public BigDecimal tradeBuyImbalance() {
            BigDecimal total = buyTradeVolume60s.add(sellTradeVolume60s);
            if (total.signum() <= 0) {
                return new BigDecimal("0.5000");
            }
            return buyTradeVolume60s.divide(total, 4, RoundingMode.HALF_UP);
        }
    }

    /**
     * 更新内存行情状态；若消息时间倒退或数据异常返回 {@code false}（调用方计入 dropped 指标）。
     */
    public boolean accept(MarketEvent event) {
        if (event == null || event.symbol() == null || event.symbol().isBlank() || event.eventTime() == null) {
            return false;
        }
        String key = event.symbol().trim().toUpperCase(Locale.ROOT);
        MutableSymbolState state = states.computeIfAbsent(key, MutableSymbolState::new);
        return state.apply(event);
    }

    /** 仅收盘规则入口使用。按币种原子检查跨通道时间、接收并截取快照，拒收不触发决策。 */
    public SymbolMarketView acceptForDecision(MarketEvent event) {
        if (event == null || event.symbol() == null || event.symbol().isBlank() || event.eventTime() == null) {
            return null;
        }
        Instant now = Visibility.availableAt(event);
        if (event instanceof MarketEvent.CandleEvent c && decisionCandle(c) == null) {
            return null;
        }
        String key = event.symbol().trim().toUpperCase(Locale.ROOT);
        MutableSymbolState state = states.computeIfAbsent(key, MutableSymbolState::new);
        synchronized (state) {
            if (now.isBefore(state.latestAvailableAt)) return null;
            if (state.appliedAtLatestTime.contains(event)) {
                if (event != state.pendingDecision) return null;
            } else if (!state.apply(event)) {
                return null;
            }
            state.pendingDecision = null;
            return state.toView(now, decisionSequence.incrementAndGet());
        }
    }

    private static MarketEvent.CandleEvent decisionCandle(MarketEvent.CandleEvent candle) {
        if (!"1m".equals(candle.bar())) return null;
        return PitCandleView.confirmed(candle)
                .filter(bar -> !bar.eventTime().isAfter(Visibility.availableAt(candle))).orElse(null);
    }

    public SymbolMarketView snapshot(String symbol) {
        if (symbol == null || symbol.isBlank()) {
            return null;
        }
        MutableSymbolState state = states.get(symbol.trim().toUpperCase(Locale.ROOT));
        if (state == null) return null;
        synchronized (state) {
            return state.toView(clock.now(), 0L);
        }
    }

    /** Non-mutating view for a decision whose clock was captured before acquiring this symbol's lock. */
    public SymbolMarketView decisionSnapshot(String symbol, Instant asOf) {
        if (symbol == null || asOf == null) return null;
        var state = states.get(symbol.trim().toUpperCase(Locale.ROOT));
        if (state == null) return null;
        synchronized (state) {
            return state.decisionView(asOf);
        }
    }

    /**
     * Backfill is historical evidence, never a live price, listener notification or pending decision.
     * Record its actual receipt time separately from the close and preserve newer live revisions.
     */
    public int mergeConfirmedHistory(String symbol, List<MarketEvent.CandleEvent> bars, Instant received) {
        return mergeMissingHistory(symbol,bars,received).size();
    }

    public List<MarketEvent.CandleEvent> mergeMissingHistory(String symbol, List<MarketEvent.CandleEvent> bars, Instant received) {
        if (symbol == null || symbol.isBlank() || bars == null || received == null) return List.of();
        String key = symbol.trim().toUpperCase(Locale.ROOT);
        var state = states.computeIfAbsent(key,MutableSymbolState::new);
        synchronized (state) {
            var added = new java.util.ArrayList<MarketEvent.CandleEvent>();
            var existing = new java.util.HashSet<Instant>();
            for (var live : state.revisions) existing.add(live.openTime());
            for (var bar : bars) {
                if (bar == null || !key.equals(bar.symbol()) || bar.openTime() == null
                        || bar.openTime().getNano() != 0 || bar.openTime().getEpochSecond() % 60 != 0
                        || bar.openTime().plusSeconds(60).isAfter(received) || bar.eventTime() == null
                        || Visibility.availableAt(bar).isAfter(received) || decisionCandle(bar) == null
                        || existing.contains(bar.openTime())) continue;
                var known = new MarketEvent.CandleEvent(key,"1m",bar.openTime(),bar.open(),bar.high(),bar.low(),
                        bar.close(),bar.volume(),true,received,received);
                if (state.history.putIfAbsent(known.openTime(),known) == null) added.add(known);
            }
            while (state.history.size() > MAX_CANDLES) state.history.pollFirstEntry();
            if (!added.isEmpty()) state.cachedMinutes = null;
            return List.copyOf(added);
        }
    }

    /** Count the contiguous suffix ending at the last fully closed minute, without scanning the trade tape. */
    public int contiguousMinutes(String symbol, Instant asOf) {
        if (symbol == null || asOf == null) return 0;
        var state = states.get(symbol.trim().toUpperCase(Locale.ROOT));
        if (state == null) return 0;
        synchronized (state) {
            var bars = state.closedAt(asOf);
            var time = asOf.truncatedTo(java.time.temporal.ChronoUnit.MINUTES).minusSeconds(60);
            int count = 0;
            while (count < MAX_CANDLES && bars.containsKey(time)) {
                count++;
                time = time.minusSeconds(60);
            }
            return count;
        }
    }

    /** Same five-second maximum age as executable order-book quotes. Future observations are never actionable. */
    public static boolean freshPrice(Instant source, Instant asOf) {
        return source != null && asOf != null && !source.isAfter(asOf) && !source.isBefore(asOf.minusSeconds(5));
    }

    /** 只读盘中振幅，保留同桶旧版本，防止后到的修订覆盖决策当时可见的行情。 */
    public List<MarketEvent.CandleEvent> intrabarMinutesAt(String symbol, Instant asOf) {
        if (symbol == null || asOf == null) return List.of();
        var state = states.get(symbol.trim().toUpperCase(Locale.ROOT));
        if (state == null) return List.of();
        synchronized (state) {
            var bars = new ArrayDeque<MarketEvent.CandleEvent>();
            for (var frame : state.minuteUpdates) {
                if (!Visibility.availableAt(frame).isAfter(asOf) && !frame.openTime().isAfter(asOf)
                        && frame.openTime().isAfter(asOf.minusSeconds(300))
                        && (!frame.confirmed() || !frame.openTime().plusSeconds(60).isAfter(asOf))) {
                    MutableSymbolState.appendMinute(bars, frame);
                }
            }
            return List.copyOf(bars);
        }
    }

    /** Bounded lookup used by the last pre-submit check. Do not rebuild a candle or trade history here. */
    public MarketEvent.BookEvent latestBookAt(String symbol, Instant asOf) {
        if (symbol == null || asOf == null) return null;
        var state = states.get(symbol.trim().toUpperCase(Locale.ROOT));
        if (state == null) return null;
        synchronized (state) {
            return MutableSymbolState.visible(state.recentBooks, asOf);
        }
    }

    public record PriceObservation(BigDecimal price, Instant observedAt) {}

    /** Intrabar price for protective checks only. Keep it separate from closed-bar features. */
    public BigDecimal latestPriceAt(String symbol, Instant asOf) {
        var quote = latestQuoteAt(symbol, asOf);
        return quote == null ? null : quote.price();
    }

    public PriceObservation latestQuoteAt(String symbol, Instant asOf) {
        if (symbol == null || asOf == null) return null;
        var state = states.get(symbol.trim().toUpperCase(Locale.ROOT));
        if (state == null) return null;
        synchronized (state) {
            Instant latest = null;
            BigDecimal price = null;
            int priority = -1;
            // Match decisionView: at equal exchange timestamps prefer trades, then ticks, then bars.
            // Within one channel the latest visible arrival wins.
            var itr = state.prices.descendingIterator();
            while (itr.hasNext()) {
                var frame = itr.next();
                if (Visibility.availableAt(frame).isAfter(asOf)) continue;
                Instant observed = frame.eventTime();
                BigDecimal value;
                if (frame instanceof MarketEvent.CandleEvent c) {
                    if (!"1m".equals(c.bar()) || c.openTime() == null || c.openTime().isAfter(asOf)) continue;
                    // OKX sends the candle open time. An old bucket received now cannot refresh its final price.
                    Instant end = c.openTime().plusSeconds(60);
                    if (c.confirmed()) {
                        if (end.isAfter(asOf)) continue;
                        observed = end;
                    } else if (observed == null || !observed.isAfter(c.openTime()) || !observed.isBefore(end)
                            || observed.equals(c.receivedAt())) {
                        // 本地接收时间、桶起点均不能证明盘中收盘价的真实行情时间。
                        continue;
                    }
                    value = c.close();
                } else if (frame instanceof MarketEvent.TickEvent tick) value = tick.lastPrice();
                else if (frame instanceof MarketEvent.TradeEvent trade) value = trade.price();
                else continue;
                int rank = frame instanceof MarketEvent.TradeEvent ? 2 : frame instanceof MarketEvent.TickEvent ? 1 : 0;
                if (value == null || value.signum() <= 0 || !freshPrice(observed, asOf)
                        || latest != null && (observed.isBefore(latest) || observed.equals(latest) && rank <= priority)) continue;
                latest = observed;
                priority = rank;
                price = value;
            }
            return latest == null ? null : new PriceObservation(price, latest);
        }
    }

    /** Public feed sizes are in contracts. They do not identify wallets or establish a USDT amount. */
    public record Flow(long count, BigDecimal buys, BigDecimal sells, BigDecimal largestContracts,
                       String largestSide, Instant firstAt, Instant lastAt, boolean truncated,
                       String largestId, Instant largestAt) {
        public BigDecimal deltaContracts() { return buys.subtract(sells); }
    }

    public Flow flowSnapshot(String symbol, Instant asOf) {
        if (symbol == null || asOf == null) return null;
        var state = states.get(symbol.trim().toUpperCase(Locale.ROOT));
        if (state == null) return null;
        synchronized (state) {
            return state.flow(asOf);
        }
    }

    public BigDecimal favorableMarkSince(String symbol, Instant since, boolean isLong) {
        if (symbol == null || since == null) return null;
        var state = states.get(symbol.toUpperCase(Locale.ROOT));
        return state == null ? null : state.favorableMarkSince(since,isLong);
    }

    public void clear(String symbol) {
        if (symbol != null) {
            states.remove(symbol.trim().toUpperCase(Locale.ROOT));
        }
    }

    private static final class MutableSymbolState {
        private final String symbol;
        private final Deque<MarketEvent.CandleEvent> candles = new ArrayDeque<>(MAX_CANDLES + 1);
        private final Deque<MarketEvent.CandleEvent> closedMinutes = new ArrayDeque<>(MAX_CANDLES + 1);
        private final Deque<MarketEvent.TradeEvent> trades = new ArrayDeque<>();
        // Bound the time and space used for concurrent, read-only decision snapshots. Keep prior
        // revisions so a correction received after the decision does not erase its original bar.
        private final Deque<MarketEvent.CandleEvent> revisions = new ArrayDeque<>();
        private final TreeMap<Instant,MarketEvent.CandleEvent> history = new TreeMap<>();
        private List<MarketEvent.CandleEvent> cachedMinutes;
        private Instant minutesCachedAt;
        private final Deque<MarketEvent> prices = new ArrayDeque<>();
        private final Deque<MarketEvent.CandleEvent> minuteUpdates = new ArrayDeque<>();
        private final Deque<MarketEvent.TickEvent> recentTicks = new ArrayDeque<>();
        private final Deque<MarketEvent.BookEvent> recentBooks = new ArrayDeque<>();
        private final Deque<MarketEvent.TradeEvent> recentTrades = new ArrayDeque<>();
        private final Set<String> tradeIds = new java.util.HashSet<>();
        private Instant lastEviction;
        private Instant lastExpiredTrade;
        private BigDecimal buyVolume = BigDecimal.ZERO;
        private BigDecimal sellVolume = BigDecimal.ZERO;
        private final Deque<MarketEvent.MarkEvent> marks = new ArrayDeque<>();
        private MarketEvent.TickEvent latestTick;
        private MarketEvent.BookEvent latestBook;
        private BigDecimal lastPrice;
        private BigDecimal decisionPrice;
        private Instant decisionUpdateAt;
        private Instant lastTickTime;
        private Instant lastBookTime;
        private Instant lastTradeTime;
        private Instant lastUpdateAt;
        private Instant latestAvailableAt = Instant.MIN;
        // WS 先写共享状态，再转交同一对象。仅保留当前时点的对象身份，防止倒序转交重放旧帧。
        private final Set<MarketEvent> appliedAtLatestTime = Collections.newSetFromMap(new IdentityHashMap<>());
        private MarketEvent pendingDecision;

        private MutableSymbolState(String symbol) {
            this.symbol = symbol;
        }

        synchronized BigDecimal favorableMarkSince(Instant since, boolean isLong) {
            BigDecimal result = null;
            for (var mark : marks) {
                if (!mark.eventTime().isBefore(since))
                    result = result == null ? mark.price() : isLong ? result.max(mark.price()) : result.min(mark.price());
            }
            return result;
        }

        synchronized boolean apply(MarketEvent event) {
            if (appliedAtLatestTime.contains(event) || !update(event)) return false;
            if (event instanceof MarketEvent.TickEvent || event instanceof MarketEvent.CandleEvent
                    || event instanceof MarketEvent.TradeEvent) remember(prices, event, 256);
            Instant available = Visibility.availableAt(event);
            if (available.isAfter(latestAvailableAt)) {
                latestAvailableAt = available;
                appliedAtLatestTime.clear();
                pendingDecision = null;
            }
            // 盘中线只更新展示数据，不能顶掉同一时刻尚未转交的可决策快照。
            if (available.equals(latestAvailableAt)
                    && (!(event instanceof MarketEvent.CandleEvent candle) || decisionCandle(candle) != null)) {
                appliedAtLatestTime.add(event);
                pendingDecision = event;
            }
            return true;
        }

        private boolean update(MarketEvent event) {
            if (event instanceof MarketEvent.MarkEvent mark) {
                if (mark.price() == null || mark.price().signum() <= 0) return false;
                var last = marks.peekLast();
                if (last != null && mark.eventTime().isBefore(last.eventTime())) return false;
                marks.addLast(mark);
                // Complete older minutes can be recovered independently from OKX mark candles.
                Instant earliest = mark.eventTime().minusSeconds(180);
                while (marks.size() > 4096 || marks.peekFirst().eventTime().isBefore(earliest)) marks.removeFirst();
                return true;
            }
            if (event instanceof MarketEvent.CandleEvent ce) {
                if (ce.close() == null || ce.close().signum() <= 0 || ce.openTime() == null) {
                    return false;
                }
                MarketEvent.CandleEvent tail = candles.peekLast();
                if (tail != null && ce.openTime().isBefore(tail.openTime())) {
                    return false; // 乱序旧 K 线丢弃
                }
                appendMinute(candles, ce);
                if ("1m".equals(ce.bar())) remember(minuteUpdates, ce, MAX_CANDLES * 2);
                lastPrice = ce.close();
                lastUpdateAt = ce.receivedAt() != null ? ce.receivedAt() : ce.eventTime();
                var closed = decisionCandle(ce);
                if (closed != null) {
                    cachedMinutes = null;
                    appendMinute(closedMinutes, closed);
                    remember(revisions, closed, MAX_CANDLES * 2);
                    decisionPrice = lastPrice;
                    decisionUpdateAt = closed.eventTime();
                }
                return true;
            }
            if (event instanceof MarketEvent.TickEvent te) {
                if (te.lastPrice() == null || te.lastPrice().signum() <= 0) {
                    return false;
                }
                if (lastTickTime != null && te.eventTime().isBefore(lastTickTime)) {
                    return false;
                }
                remember(recentTicks, te, 32);
                latestTick = te;
                lastTickTime = te.eventTime();
                lastPrice = te.lastPrice();
                decisionPrice = lastPrice;
                decisionUpdateAt = Visibility.availableAt(te);
                lastUpdateAt = te.receivedAt() != null ? te.receivedAt() : te.eventTime();
                return true;
            }
            if (event instanceof MarketEvent.BookEvent be) {
                if (be.bids() == null || be.bids().isEmpty() || be.asks() == null || be.asks().isEmpty()) {
                    return false;
                }
                BigDecimal bestBid = be.bids().get(0).price();
                BigDecimal bestAsk = be.asks().get(0).price();
                if (bestBid == null || bestAsk == null || bestBid.signum() <= 0 || bestAsk.compareTo(bestBid) < 0) {
                    return false; // 倒挂盘口异常丢弃
                }
                if (lastBookTime != null && be.eventTime().isBefore(lastBookTime)) {
                    return false;
                }
                remember(recentBooks, be, 32);
                latestBook = be;
                decisionUpdateAt = Visibility.availableAt(be);
                lastBookTime = be.eventTime();
                lastUpdateAt = be.receivedAt() != null ? be.receivedAt() : be.eventTime();
                return true;
            }
            if (event instanceof MarketEvent.TradeEvent tr) {
                if (tr.price() == null || tr.price().signum() <= 0 || tr.size() == null || tr.size().signum() <= 0) {
                    return false;
                }
                if (lastTradeTime != null && tr.eventTime().isBefore(lastTradeTime)) {
                    return false;
                }
                if (!"buy".equalsIgnoreCase(tr.side()) && !"sell".equalsIgnoreCase(tr.side())) return false;
                if (tr.tradeId() != null && !tr.tradeId().isBlank() && !tradeIds.add(tr.tradeId())) return false;
                Instant previousTime = lastTradeTime;
                recentTrades.addLast(tr);
                // Expire relative to the preceding event, retaining a racing reader's 60 s window.
                while (recentTrades.size() > 131072 || (previousTime != null &&
                        recentTrades.getFirst().eventTime().isBefore(previousTime.minusSeconds(65)))) {
                    var old = recentTrades.removeFirst();
                    lastEviction = old.eventTime();
                    tradeIds.remove(old.tradeId());
                }
                trades.addLast(tr);
                lastTradeTime = tr.eventTime();
                if ("buy".equalsIgnoreCase(tr.side())) buyVolume = buyVolume.add(tr.size());
                else sellVolume = sellVolume.add(tr.size());
                lastPrice = tr.price();
                decisionPrice = lastPrice;
                decisionUpdateAt = Visibility.availableAt(tr);
                lastUpdateAt = tr.receivedAt() != null ? tr.receivedAt() : tr.eventTime();
                expireTrades(tr.eventTime().minus(TRADE_WINDOW));
                return true;
            }
            return false;
        }

        private void expireTrades(Instant cutoff) {
            while (!trades.isEmpty() && trades.getFirst().eventTime().isBefore(cutoff)) {
                var tr = trades.removeFirst();
                lastExpiredTrade = tr.eventTime();
                if ("buy".equalsIgnoreCase(tr.side())) buyVolume = buyVolume.subtract(tr.size());
                else sellVolume = sellVolume.subtract(tr.size());
            }
        }

        private static void appendMinute(Deque<MarketEvent.CandleEvent> series, MarketEvent.CandleEvent candle) {
            if (!series.isEmpty() && candle.openTime().equals(series.getLast().openTime())) series.removeLast();
            series.addLast(candle);
            if (series.size() > MAX_CANDLES) series.removeFirst();
        }

        private SymbolMarketView toView(Instant asOf, long sequence) {
            BigDecimal buyVol = BigDecimal.ZERO;
            BigDecimal sellVol = BigDecimal.ZERO;
            Instant cutoff = asOf.minus(TRADE_WINDOW);
            if (sequence > 0) {
                // 决策时间单调且已覆盖所有接收时间，增量维护整个窗口，避免高频时逐笔重算。
                expireTrades(cutoff);
                buyVol = buyVolume;
                sellVol = sellVolume;
            } else {
                // 普通查询使用独立时钟，不能推进回放的窗口。
                for (MarketEvent.TradeEvent tr : trades) {
                    if (tr.eventTime().isBefore(cutoff) || Visibility.availableAt(tr).isAfter(asOf)) continue;
                    if ("buy".equalsIgnoreCase(tr.side())) buyVol = buyVol.add(tr.size());
                    else sellVol = sellVol.add(tr.size());
                }
            }
            return view(List.copyOf(sequence > 0 ? closedMinutes : candles), latestTick, latestBook,
                    sequence > 0 ? decisionPrice : lastPrice, buyVol, sellVol,
                    sequence > 0 ? decisionUpdateAt : lastUpdateAt, sequence);
        }

        private static <T> void remember(Deque<T> history, T update, int bound) {
            history.addLast(update);
            if (history.size() > bound) history.removeFirst();
        }

        private static <T extends MarketEvent> T visible(Deque<T> events, Instant asOf) {
            var iterator = events.descendingIterator();
            while (iterator.hasNext()) {
                T frame = iterator.next();
                if (!Visibility.availableAt(frame).isAfter(asOf)) return frame;
            }
            return null;
        }

        private Flow flow(Instant asOf) {
            Instant first = null, last = null, cutoff = asOf.minus(TRADE_WINDOW);
            long count = 0;
            BigDecimal buy = BigDecimal.ZERO, sell = BigDecimal.ZERO, large = BigDecimal.ZERO;
            String side = null, largestId = null;
            Instant largestAt = null;
            var iterator = recentTrades.descendingIterator();
            while (iterator.hasNext()) {
                var trade = iterator.next();
                if (trade.eventTime().isBefore(cutoff)) break;
                if (Visibility.availableAt(trade).isAfter(asOf)) continue;
                count++;
                if (last == null) last = trade.eventTime();
                first = trade.eventTime();
                if ("buy".equalsIgnoreCase(trade.side())) buy = buy.add(trade.size());
                else sell = sell.add(trade.size());
                if (trade.size().compareTo(large) > 0) {
                    large = trade.size();
                    side = trade.side();
                    largestId = trade.tradeId();
                    largestAt = trade.eventTime();
                }
            }
            return new Flow(count, buy, sell, large, side, first, last,
                    lastEviction != null && !lastEviction.isBefore(cutoff), largestId, largestAt);
        }

        private TreeMap<Instant,MarketEvent.CandleEvent> closedAt(Instant asOf) {
            var bars = new TreeMap<Instant,MarketEvent.CandleEvent>();
            for (var candle : history.values()) {
                if (!Visibility.availableAt(candle).isAfter(asOf)) bars.put(candle.openTime(),candle);
            }
            for (var candle : revisions) {
                if (!Visibility.availableAt(candle).isAfter(asOf)) bars.put(candle.openTime(),candle);
            }
            while (bars.size() > MAX_CANDLES) bars.pollFirstEntry();
            return bars;
        }

        private SymbolMarketView decisionView(Instant asOf) {
            List<MarketEvent.CandleEvent> bars;
            if (cachedMinutes != null && !asOf.isBefore(minutesCachedAt)) {
                bars = cachedMinutes;
            } else {
                bars = List.copyOf(closedAt(asOf).values());
                // An earlier as-of read must not replace the current window or cache a partial view.
                if (!asOf.isBefore(latestAvailableAt) && history.values().stream()
                        .noneMatch(bar -> Visibility.availableAt(bar).isAfter(asOf))) {
                    cachedMinutes = bars;
                    minutesCachedAt = asOf;
                }
            }
            var candle = visible(revisions,asOf);
            var tick = visible(recentTicks, asOf);
            var book = visible(recentBooks, asOf);
            var trade = visible(recentTrades, asOf);
            BigDecimal price = candle == null ? null : candle.close();
            // PitCandleView 的 eventTime 包含到达延迟，价格源时间始终是该分钟的收盘边界。
            Instant updated = candle == null ? null : candle.openTime().plusSeconds(60);
            if (tick != null && (updated == null || !tick.eventTime().isBefore(updated))) {
                price = tick.lastPrice();
                updated = tick.eventTime();
            }
            if (trade != null && (updated == null || !trade.eventTime().isBefore(updated))) {
                price = trade.price();
                updated = trade.eventTime();
            }
            var cutoff = asOf.minus(TRADE_WINDOW);
            BigDecimal buys = BigDecimal.ZERO, sells = BigDecimal.ZERO;
            if (lastEviction == null || lastEviction.isBefore(cutoff)) {
                if (!asOf.isBefore(latestAvailableAt) && (lastExpiredTrade == null || lastExpiredTrade.isBefore(cutoff))) {
                    // Running totals already contain the complete tape through the last event. Only
                    // discount the prefix that expired since then. Never advance a racing reader's clock.
                    buys = buyVolume;
                    sells = sellVolume;
                    for (var item : trades) {
                        if (!item.eventTime().isBefore(cutoff)) break;
                        if ("buy".equalsIgnoreCase(item.side())) buys = buys.subtract(item.size());
                        else sells = sells.subtract(item.size());
                    }
                } else {
                    var flow = flow(asOf);
                    buys = flow.buys();
                    sells = flow.sells();
                }
            }
            return view(bars, tick, book, price,buys,sells,updated,0L);
        }

        private SymbolMarketView view(List<MarketEvent.CandleEvent> bars, MarketEvent.TickEvent latestTick,
                                      MarketEvent.BookEvent latestBook, BigDecimal price,
                                      BigDecimal buyVol, BigDecimal sellVol, Instant update, long sequence) {
            BigDecimal spreadBps = null;
            BigDecimal bidDepth = BigDecimal.ZERO;
            BigDecimal askDepth = BigDecimal.ZERO;
            if (latestBook != null && !latestBook.bids().isEmpty() && !latestBook.asks().isEmpty()) {
                BigDecimal bestBid = latestBook.bids().get(0).price();
                BigDecimal bestAsk = latestBook.asks().get(0).price();
                BigDecimal mid = bestBid.add(bestAsk).divide(BigDecimal.valueOf(2), 12, RoundingMode.HALF_UP);
                if (mid.signum() > 0) {
                    spreadBps = bestAsk.subtract(bestBid).multiply(TEN_THOUSAND).divide(mid, 4, RoundingMode.HALF_UP);
                }
                for (MarketEvent.BookLevel lvl : latestBook.bids()) {
                    if (lvl.price() != null && lvl.size() != null) {
                        bidDepth = bidDepth.add(lvl.price().multiply(lvl.size()));
                    }
                }
                for (MarketEvent.BookLevel lvl : latestBook.asks()) {
                    if (lvl.price() != null && lvl.size() != null) {
                        askDepth = askDepth.add(lvl.price().multiply(lvl.size()));
                    }
                }
            }
            return new SymbolMarketView(symbol, bars, latestTick, latestBook, price, spreadBps,
                    bidDepth, askDepth, buyVol, sellVol, update, sequence);
        }
    }
}
