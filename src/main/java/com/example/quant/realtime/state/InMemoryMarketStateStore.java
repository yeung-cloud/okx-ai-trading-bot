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
                lastPrice = ce.close();
                lastUpdateAt = ce.receivedAt() != null ? ce.receivedAt() : ce.eventTime();
                var closed = decisionCandle(ce);
                if (closed != null) {
                    appendMinute(closedMinutes, closed);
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
            return new SymbolMarketView(
                    symbol,
                    List.copyOf(sequence > 0 ? closedMinutes : candles),
                    latestTick,
                    latestBook,
                    sequence > 0 ? decisionPrice : lastPrice,
                    spreadBps,
                    bidDepth,
                    askDepth,
                    buyVol,
                    sellVol,
                    sequence > 0 ? decisionUpdateAt : lastUpdateAt,
                    sequence
            );
        }
    }
}
