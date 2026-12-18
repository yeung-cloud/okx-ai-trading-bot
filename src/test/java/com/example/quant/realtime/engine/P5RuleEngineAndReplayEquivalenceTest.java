package com.example.quant.realtime.engine;

import com.example.quant.agent.platform.TradingAgentDirection;
import com.example.quant.config.RealtimeProperties;
import com.example.quant.realtime.event.MarketEvent;
import com.example.quant.realtime.state.InMemoryMarketStateStore;
import com.example.quant.replay.ReplayMarketEventSource;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class P5RuleEngineAndReplayEquivalenceTest {

    @Test
    void experimentalRulesAreDisabledByDefault() {
        assertFalse(new ExperimentalMomentumBreakoutRule(false).enabled());
        assertTrue(new ExperimentalMomentumBreakoutRule(false).experimental());
        assertFalse(new ExperimentalMeanReversionRule(false).enabled());
        assertTrue(new ExperimentalMeanReversionRule(false).experimental());
    }

    @Test
    void replayAndLiveProduceIdenticalSignalsWithinLatencyBudget() {
        // 旧版两路共用开盘时间，且用未确认突破根期望开仓。现在独立构造历史和收盘帧，
        // 只在 02:12 这根确认收盘后产生一次信号，并核对手写时间线。
        List<String> replaySignals = runEngineOnEvents(buildBreakoutSeries(true), true);
        List<String> liveSignals = runEngineOnEvents(buildBreakoutSeries(false), false);

        assertEquals(List.of("BTC-USDT-SWAP:LONG:100.9:2026-11-30T02:13:00Z"), replaySignals);
        assertEquals(replaySignals, liveSignals);
    }

    @Test
    void partialBreakoutCannotTriggerEvenWithAConfirmedFlagBeforeClose() {
        for (boolean flag : List.of(false, true)) {
            var bars = buildBreakoutSeries(false);
            var last = bars.remove(12);
            Instant early = last.openTime().plusSeconds(25);
            bars.add(new MarketEvent.CandleEvent(last.symbol(), last.bar(), last.openTime(), last.open(),
                    last.high(), last.low(), last.close(), last.volume(), flag, early, early));
            assertTrue(runEngineOnEvents(bars, false).isEmpty(), "confirmed=" + flag);
            bars.add(last);
            assertEquals(List.of("BTC-USDT-SWAP:LONG:100.9:2026-11-30T02:13:00Z"),
                    runEngineOnEvents(bars, false));
        }
    }

    @Test
    void rejectedOrOlderEventsDoNotReevaluateNewerSnapshot() {
        var bars = buildBreakoutSeries(false);
        var store = new InMemoryMarketStateStore();
        var registry = new SimpleMeterRegistry();
        var engine = new SingleSymbolRuleEngine(store, null, List.of(new ExperimentalMomentumBreakoutRule(true)),
                null, registry);
        var current = bars.get(5);
        engine.registerAgent(new SingleSymbolRuleEngine.AgentConfig(1L, "test", current.symbol(),
                TradingAgentDirection.BOTH, 60, 5, null, false));
        engine.onMarketEvent(current);
        var timer = registry.get("quant.rule.eval.latency").timer();
        assertEquals(1, timer.count());
        engine.onMarketEvent(new MarketEvent.MarkEvent(current.symbol(), null, current.eventTime(), current.eventTime()));
        engine.onMarketEvent(bars.get(4));
        engine.onMarketEvent(new MarketEvent.MarkEvent(current.symbol(), BigDecimal.ONE, null, null));
        engine.onMarketEvent(new MarketEvent.TickEvent(current.symbol(), BigDecimal.ONE, null, null, null,
                current.openTime(), current.openTime()));
        assertEquals(1, timer.count());
        assertEquals(current.close(), store.snapshot(current.symbol()).lastPrice());
    }

    @Test
    void sharedIntrabarStateCannotEnterRuleContextOrIndicators() {
        var store = new InMemoryMarketStateStore();
        var bars = buildBreakoutSeries(false);
        bars.subList(0, 12).forEach(store::accept);
        var last = bars.get(12);
        store.accept(new MarketEvent.CandleEvent(last.symbol(), last.bar(), last.openTime(), last.open(),
                new BigDecimal("120"), last.low(), last.close(), last.volume(), false,
                last.eventTime(), last.eventTime()));
        List<EntryRule.RuleContext> contexts = new ArrayList<>();
        List<Integer> lengths = new ArrayList<>();
        var probe = new ExperimentalMomentumBreakoutRule(true) {
            @Override
            public RuleEvaluation evaluate(InMemoryMarketStateStore.SymbolMarketView view, RuleContext ctx) {
                lengths.add(view.candles1m().size());
                contexts.add(ctx);
                return super.evaluate(view, ctx);
            }
        };
        var engine = new SingleSymbolRuleEngine(store, null, List.of(probe), null, new SimpleMeterRegistry());
        engine.registerAgent(new SingleSymbolRuleEngine.AgentConfig(1L, "test", last.symbol(),
                TradingAgentDirection.BOTH, 60, 5, null, false));
        engine.onMarketEvent(new MarketEvent.TickEvent(last.symbol(), last.close(), null, null, null,
                last.eventTime(), last.eventTime().plusSeconds(2)));
        assertEquals(List.of(12), lengths);
        assertEquals(new BigDecimal("1.00000000"), contexts.get(0).atr14());
        assertEquals(new BigDecimal("100.10000000"), contexts.get(0).ema20());
        assertEquals(last.eventTime().plusSeconds(2), contexts.get(0).now());
        assertEquals(13, store.snapshot(last.symbol()).candles1m().size());
    }

    @Test
    void earlyCandleCannotChangeDecisionPriceOnMarkOrBook() {
        for (boolean confirmed : List.of(true, false)) {
            var store = new InMemoryMarketStateStore();
            var bars = buildBreakoutSeries(false);
            bars.forEach(store::accept);
            var last = bars.get(12);
            Instant t = last.eventTime();
            store.accept(new MarketEvent.CandleEvent(last.symbol(), "1m", t, last.open(), new BigDecimal("120"),
                    last.low(), new BigDecimal("120"), last.volume(), confirmed, t.plusSeconds(1), t.plusSeconds(1)));
            var mark = new MarketEvent.MarkEvent(last.symbol(), last.close(), t.plusSeconds(2), t.plusSeconds(2));
            assertEquals(last.close(), store.acceptForDecision(mark).lastPrice());
            assertEquals(last.close(), store.acceptForDecision(book(last.symbol(), t.plusSeconds(3), "100.91")).lastPrice());
            assertEquals(new BigDecimal("120"), store.snapshot(last.symbol()).lastPrice());
        }
    }

    @Test
    void tradeWindowAdvancesOnReceiptAndWithoutNewTrades() {
        var store = new InMemoryMarketStateStore();
        Instant t = Instant.parse("2026-11-30T02:00:00Z");
        String s = "BTC-USDT-SWAP";
        var late = store.acceptForDecision(new MarketEvent.TradeEvent(s, "1", "sell", BigDecimal.TEN,
                BigDecimal.ONE, t, t.plusSeconds(90)));
        assertEquals(BigDecimal.ZERO, late.sellTradeVolume60s());
        assertEquals(new BigDecimal("0.5000"), late.tradeBuyImbalance());
        var fresh = new MarketEvent.TradeEvent(s, "2", "buy", BigDecimal.TEN, BigDecimal.ONE,
                t.plusSeconds(100), t.plusSeconds(100));
        store.accept(fresh);
        assertEquals(BigDecimal.ONE, store.acceptForDecision(fresh).buyTradeVolume60s());
        assertEquals(BigDecimal.ONE, store.acceptForDecision(book(s, t.plusSeconds(160), "100.91")).buyTradeVolume60s());
        assertEquals(BigDecimal.ZERO, store.acceptForDecision(book(s, t.plusSeconds(161), "100.91")).buyTradeVolume60s());
    }

    private static MarketEvent.BookEvent book(String symbol, Instant t, String ask) {
        return new MarketEvent.BookEvent(symbol,
                List.of(new MarketEvent.BookLevel(new BigDecimal("100.89"), BigDecimal.ONE)),
                List.of(new MarketEvent.BookLevel(new BigDecimal(ask), BigDecimal.ONE)), null, t, t);
    }

    @Test
    void tradeVolumeIncludesBusyMinutesAndExpiresExactlyAtTheBoundary() {
        Instant t = Instant.parse("2026-11-30T02:00:00Z");
        String symbol = "BTC-USDT-SWAP";
        var store = new InMemoryMarketStateStore(() -> t.plusSeconds(60));
        for (int i = 0; i <= 500; i++) {
            Instant at = t.plusMillis(i);
            store.accept(new MarketEvent.TradeEvent(symbol, String.valueOf(i), i == 0 ? "buy" : "sell",
                    BigDecimal.TEN, i == 0 ? BigDecimal.valueOf(1000) : BigDecimal.ONE, at, at));
        }
        assertEquals(new BigDecimal("0.6667"), store.snapshot(symbol).tradeBuyImbalance());
        var view = store.acceptForDecision(book(symbol, t.plusSeconds(60), "100.91"));
        assertEquals(new BigDecimal("0.6667"), view.tradeBuyImbalance());
        var next = store.acceptForDecision(book(symbol, t.plusSeconds(60).plusNanos(1), "100.91"));
        assertEquals(BigDecimal.ZERO, next.buyTradeVolume60s());
        assertEquals(BigDecimal.valueOf(500), next.sellTradeVolume60s());
    }

    @Test
    void intrabarHandoffCannotCancelPendingBookAtSameTime() {
        Instant t = Instant.parse("2026-11-30T02:00:00Z");
        String symbol = "BTC-USDT-SWAP";
        var store = new InMemoryMarketStateStore(() -> t);
        var book = book(symbol, t, "100.91");
        var partial = new MarketEvent.CandleEvent(symbol, "1m", t, BigDecimal.ONE, BigDecimal.ONE,
                BigDecimal.ONE, BigDecimal.ONE, BigDecimal.TEN, false, t, t);
        assertTrue(store.accept(book));
        assertTrue(store.accept(partial));
        assertNull(store.acceptForDecision(partial));
        var view = store.acceptForDecision(book);
        org.junit.jupiter.api.Assertions.assertNotNull(view);
        assertEquals(book, view.latestBook());
        assertNull(view.lastPrice());
        assertNull(store.acceptForDecision(book));
    }

    @Test
    void delayedHandoffCannotReapplyEarlierEventAtSameTimestamp() {
        Instant t = Instant.parse("2026-11-30T02:00:00Z");
        String symbol = "BTC-USDT-SWAP";
        var store = new InMemoryMarketStateStore(() -> t);
        var first = new MarketEvent.TradeEvent(symbol, "a", "buy", BigDecimal.ONE, BigDecimal.ONE, t, t);
        var second = new MarketEvent.TradeEvent(symbol, "b", "sell", BigDecimal.TEN, BigDecimal.ONE, t, t);
        assertTrue(store.accept(first));
        assertTrue(store.accept(second));
        assertEquals(BigDecimal.TEN, store.acceptForDecision(second).lastPrice());
        assertNull(store.acceptForDecision(first));
        assertNull(store.acceptForDecision(second));
        assertEquals(BigDecimal.ONE, store.snapshot(symbol).buyTradeVolume60s());
        assertEquals(BigDecimal.TEN, store.snapshot(symbol).lastPrice());
        var narrow = book(symbol, t, "100.91");
        var wide = book(symbol, t, "103");
        store.accept(narrow);
        store.accept(wide);
        assertEquals(wide, store.acceptForDecision(wide).latestBook());
        assertNull(store.acceptForDecision(narrow));
        assertEquals(wide, store.snapshot(symbol).latestBook());
    }

    @Test
    void delayedSameTimeSnapshotCannotUndoNewerSpreadRejection() throws Exception {
        var bars = buildBreakoutSeries(false);
        var last = bars.get(12);
        var old = book(last.symbol(), last.eventTime(), "100.91");
        var ready = new CountDownLatch(1);
        var resume = new CountDownLatch(1);
        var store = new InMemoryMarketStateStore() {
            @Override public SymbolMarketView acceptForDecision(MarketEvent event) {
                var view = super.acceptForDecision(event);
                if (event == old) {
                    ready.countDown();
                    try {
                        assertTrue(resume.await(5, TimeUnit.SECONDS));
                    } catch (InterruptedException ex) {
                        Thread.currentThread().interrupt();
                        throw new AssertionError(ex);
                    }
                }
                return view;
            }
        };
        bars.forEach(store::accept);
        var submitted = new AtomicInteger();
        var engine = new SingleSymbolRuleEngine(store, null, List.of(new ExperimentalMomentumBreakoutRule(true)),
                (cfg, signal, view, atr) -> {
                    submitted.incrementAndGet();
                    return SingleSymbolRuleEngine.ExecutionOutcome.ok();
                }, new SimpleMeterRegistry());
        engine.registerAgent(new SingleSymbolRuleEngine.AgentConfig(1L, "test", last.symbol(),
                TradingAgentDirection.BOTH, 60, 5, BigDecimal.TEN, false));
        var worker = CompletableFuture.runAsync(() -> engine.onMarketEvent(old));
        try {
            assertTrue(ready.await(5, TimeUnit.SECONDS));
            engine.onMarketEvent(book(last.symbol(), last.eventTime(), "103"));
        } finally {
            resume.countDown();
        }
        worker.get(5, TimeUnit.SECONDS);
        assertEquals(0, submitted.get());
        engine.onMarketEvent(book(last.symbol(), last.eventTime(), "100.91"));
        assertEquals(1, submitted.get());
    }

    @Test
    void momentumAndIndicatorsIgnoreUnconfirmedValuesOnDirectCalls() {
        var store = new InMemoryMarketStateStore();
        var bars = buildBreakoutSeries(false);
        var last = bars.remove(12);
        Instant now = last.eventTime();
        bars.add(new MarketEvent.CandleEvent(last.symbol(), last.bar(), last.openTime(), last.open(),
                last.high(), last.low(), last.close(), last.volume(), false, now, now));
        bars.forEach(store::accept);
        var context = new EntryRule.RuleContext(1L, TradingAgentDirection.BOTH, now,
                BigDecimal.ONE, new BigDecimal("100"), Duration.ofSeconds(5));
        var rule = new ExperimentalMomentumBreakoutRule(true);
        org.junit.jupiter.api.Assertions.assertAll(
                () -> assertTrue(rule.evaluate(store.snapshot(last.symbol()), context).signal().isEmpty()),
                () -> assertEquals(new BigDecimal("1.00000000"), SingleSymbolRuleEngine.computeAtr14(bars)),
                () -> assertEquals(new BigDecimal("100.10000000"), SingleSymbolRuleEngine.computeEma20(bars)));
    }

    @Test
    void meanReversionRequiresConfirmedWickEvenWhenCalledDirectly() {
        var last = buildBreakoutSeries(false).get(12);
        Instant now = last.eventTime();
        var store = new InMemoryMarketStateStore(() -> now);
        store.accept(new MarketEvent.TradeEvent(last.symbol(), "trade", "sell", last.close(), BigDecimal.ONE, now, now));
        var context = new EntryRule.RuleContext(1L, TradingAgentDirection.BOTH, now,
                BigDecimal.ONE, new BigDecimal("100"), Duration.ofSeconds(5));
        var rule = new ExperimentalMeanReversionRule(true);
        for (boolean confirmed : List.of(false, true)) {
            store.accept(new MarketEvent.CandleEvent(last.symbol(), "1m", last.openTime(),
                    new BigDecimal("102"), new BigDecimal("108"), new BigDecimal("101"),
                    new BigDecimal("103"), BigDecimal.TEN, confirmed, now, now));
            assertEquals(confirmed, rule.evaluate(store.snapshot(last.symbol()), context).signal().isPresent());
        }
    }

    @Test
    void stateTransitionsAndCooldownWorkCorrectly() {
        InMemoryMarketStateStore store = new InMemoryMarketStateStore();
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        List<EntryRule.EntrySignal> executed = new ArrayList<>();
        SingleSymbolRuleEngine engine = new SingleSymbolRuleEngine(
                store, new RealtimeProperties(),
                List.of(new ExperimentalMomentumBreakoutRule(true)),
                (agent, sig, view, atr) -> {
                    executed.add(sig);
                    return SingleSymbolRuleEngine.ExecutionOutcome.ok();
                },
                registry);

        SingleSymbolRuleEngine.AgentConfig cfg = new SingleSymbolRuleEngine.AgentConfig(
                1L, "alice", "BTC-USDT-SWAP", TradingAgentDirection.BOTH,
                60, 5, new BigDecimal("10"), false);
        engine.registerAgent(cfg);
        assertEquals(SingleSymbolRuleEngine.State.IDLE, engine.stateOf(1L));

        List<MarketEvent.CandleEvent> events = buildBreakoutSeries(false);
        for (MarketEvent.CandleEvent e : events) {
            engine.onMarketEvent(e);
        }

        assertEquals(1, executed.size());
        assertEquals("LONG", executed.get(0).direction());
        assertEquals(SingleSymbolRuleEngine.State.IN_POSITION, engine.stateOf(1L));

        // Verify rule eval latency well under 50ms budget
        double maxMs = registry.get("quant.rule.eval.latency").timer().max(TimeUnit.MILLISECONDS);
        assertTrue(maxMs < 50.0, "Rule eval latency exceeded 50ms: " + maxMs);

        // Close position -> COOLDOWN -> after 61s returns to IDLE
        Instant closeAt = events.get(events.size() - 1).eventTime().plusSeconds(10);
        engine.markExiting(1L);
        assertEquals(SingleSymbolRuleEngine.State.EXITING, engine.stateOf(1L));
        engine.markPositionClosed(1L, closeAt);
        assertEquals(SingleSymbolRuleEngine.State.COOLDOWN, engine.stateOf(1L));

        // Event after cooldown expires transitions state back to IDLE
        MarketEvent.CandleEvent afterCooldown = new MarketEvent.CandleEvent(
                "BTC-USDT-SWAP", "1m", closeAt.plusSeconds(50),
                new BigDecimal("102"), new BigDecimal("102.1"), new BigDecimal("101.9"),
                new BigDecimal("102"), new BigDecimal("5"), true,
                closeAt.plusSeconds(110), closeAt.plusSeconds(110));
        engine.onMarketEvent(afterCooldown);
        assertEquals(SingleSymbolRuleEngine.State.IDLE, engine.stateOf(1L));
    }

    private static List<String> runEngineOnEvents(List<MarketEvent.CandleEvent> events, boolean viaReplay) {
        InMemoryMarketStateStore store = new InMemoryMarketStateStore();
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        List<String> signals = new ArrayList<>();
        SingleSymbolRuleEngine engine = new SingleSymbolRuleEngine(
                store, new RealtimeProperties(),
                List.of(new ExperimentalMomentumBreakoutRule(true)),
                (agent, sig, view, atr) -> {
                    signals.add(sig.symbol() + ":" + sig.direction() + ":" + sig.signalPrice() + ":" + sig.signalTime());
                    return SingleSymbolRuleEngine.ExecutionOutcome.ok();
                },
                registry);
        engine.registerAgent(new SingleSymbolRuleEngine.AgentConfig(
                1L, "alice", "BTC-USDT-SWAP", TradingAgentDirection.BOTH,
                60, 5, new BigDecimal("10"), false));

        if (viaReplay) {
            ReplayMarketEventSource replay = new ReplayMarketEventSource(events);
            replay.subscribe("BTC-USDT-SWAP", engine::onMarketEvent);
            replay.start();
        } else {
            for (MarketEvent.CandleEvent e : events) {
                engine.onMarketEvent(e);
            }
        }
        return signals;
    }

    private static List<MarketEvent.CandleEvent> buildBreakoutSeries(boolean historical) {
        Instant t0 = Instant.parse("2026-11-30T02:00:00Z");
        List<MarketEvent.CandleEvent> bars = new ArrayList<>();
        for (int i = 0; i < 12; i++) {
            Instant ts = t0.plus(i, ChronoUnit.MINUTES);
            Instant seen = historical ? ts : ts.plusSeconds(60);
            bars.add(new MarketEvent.CandleEvent(
                    "BTC-USDT-SWAP", "1m", ts,
                    new BigDecimal("100.0"), new BigDecimal("100.5"), new BigDecimal("99.5"),
                    new BigDecimal("100.1"), new BigDecimal("10"), true, seen, seen));
        }
        // Bar 12: strong volume breakout above 100.5 while staying within 1.5*ATR of EMA20
        Instant breakTs = t0.plus(12, ChronoUnit.MINUTES);
        Instant seen = historical ? breakTs : breakTs.plusSeconds(60);
        bars.add(new MarketEvent.CandleEvent(
                "BTC-USDT-SWAP", "1m", breakTs,
                new BigDecimal("100.2"), new BigDecimal("101.0"), new BigDecimal("100.1"),
                new BigDecimal("100.9"), new BigDecimal("25"), true, seen, seen));
        return bars;
    }
}
