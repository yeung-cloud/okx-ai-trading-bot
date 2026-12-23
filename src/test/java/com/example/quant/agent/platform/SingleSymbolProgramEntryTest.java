package com.example.quant.agent.platform;

import com.example.quant.account.AccountSnapshotService;
import com.example.quant.config.AgentProperties;
import com.example.quant.config.ContractProperties;
import com.example.quant.config.SingleSymbolProperties;
import com.example.quant.config.TradingMode;
import com.example.quant.crypto.OkxRestClient;
import com.example.quant.okxtrade.OkxInstrumentRules;
import com.example.quant.okxtrade.OkxInstrumentRulesProvider;
import com.example.quant.okxtrade.OkxOrderGateway;
import com.example.quant.realtime.event.MarketEvent;
import com.example.quant.realtime.state.InMemoryMarketStateStore;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.mockito.ArgumentCaptor;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

class SingleSymbolProgramEntryTest {
    private static final String SYMBOL = "ETH-USDT-SWAP";
    private static final BigDecimal PRICE = BigDecimal.valueOf(100);
    private final Instant now = Instant.now().minusSeconds(1);
    private final TradingAgentEntity agent = new TradingAgentEntity();
    private final SingleSymbolTradeRecordRepository ledger = mock(SingleSymbolTradeRecordRepository.class);
    private final OkxInstrumentRulesProvider rules = mock(OkxInstrumentRulesProvider.class);
    private final OkxOrderGateway gateway = mock(OkxOrderGateway.class);
    private final OkxRestClient rest = mock(OkxRestClient.class);
    private Instant current = now.plusSeconds(1);
    private final InMemoryMarketStateStore store = new InMemoryMarketStateStore(() -> current);
    private final SingleSymbolProgramDecision program = mock(SingleSymbolProgramDecision.class);
    private SingleSymbolRealtimeTradingEngine engine;

    @BeforeEach void setup() {
        agent.setId(25L);
        agent.setUserName("paper");
        agent.setMode(TradingAgentMode.SINGLE_SYMBOL);
        agent.setActiveSymbol(SYMBOL);
        agent.setRunMode(TradingAgentRunMode.PAPER);
        agent.setStatus(TradingAgentStatus.RUNNING);
        agent.setAllocatedBudgetUsdt(BigDecimal.valueOf(50));
        agent.setMaxLeverage(5);
        new ExitPolicyResolver().setOverrides(agent, SYMBOL, Map.of("rPct", "1.5"));
        var agents = mock(TradingAgentRepository.class);
        var runs = mock(AgentRunRepository.class);
        when(agents.findById(25L)).thenReturn(Optional.of(agent));
        when(runs.save(any())).thenAnswer(call -> call.getArgument(0));
        var properties = new SingleSymbolProperties();
        properties.setEnabled(true);
        properties.setAllowedTradingMode(TradingMode.DEMO);
        when(rest.tradingMode()).thenReturn(TradingMode.DEMO);
        engine = new SingleSymbolRealtimeTradingEngine(agents, runs, store, gateway, rules, null, null, rest,
                properties, null, new ObjectMapper(), new ExitPolicyResolver());
        engine.configureProgram(program);
        engine.configureLedger(ledger);
        when(program.evaluate(any(), any(), any(), any(), any(), any(), any())).thenReturn(
                new SingleSymbolProgramDecision.Decision("LONG", null, "rule", false, false, false, 1.0));
        when(rules.rules(SYMBOL)).thenReturn(instrument(new BigDecimal("0.01")));
        store.accept(new MarketEvent.TickEvent(SYMBOL, PRICE, PRICE, PRICE, BigDecimal.ONE, now, now));
    }

    private static OkxInstrumentRules instrument(BigDecimal lot) {
        return new OkxInstrumentRules(SYMBOL, BigDecimal.ONE, "ETH", lot, lot, new BigDecimal("0.01"), 100);
    }

    private void closedCandles(int count) {
        for (int i = count; i >= 1; i--) {
            var open = now.minusSeconds(i * 60L);
            var close = open.plusSeconds(60);
            store.accept(new MarketEvent.CandleEvent(SYMBOL, "1m", open, PRICE, BigDecimal.valueOf(101),
                    BigDecimal.valueOf(99), PRICE, BigDecimal.TEN, true, close, close));
        }
    }

    private void candles(int count) {
        closedCandles(count);
        var poison = new BigDecimal("9000");
        store.accept(new MarketEvent.CandleEvent(SYMBOL, "1m", now, PRICE, poison, PRICE, poison,
                BigDecimal.TEN, false, now, now));
        store.accept(new MarketEvent.CandleEvent(SYMBOL, "1m", now.plusSeconds(60), PRICE, poison, PRICE, poison,
                BigDecimal.TEN, true, now.plusSeconds(120), now.plusSeconds(180)));
    }

    @ParameterizedTest
    @CsvSource({
            "long,TICK,98.8,VALID,true", "long,TRADE,101.2,VALID,true",
            "short,TRADE,101.2,VALID,true", "short,TICK,98.8,VALID,true",
            "long,TICK,98.8,BEFORE_OPEN,false", "long,TICK,98.8,OLD_MARKET_EPOCH,false",
            "long,TRADE,98.8,OUT_OF_ORDER,false", "long,TICK,98.8,STALE,false",
            "short,TICK,101.2,EARLIER_POLICY,false", "long,TICK,99.1,VALID,false"
    })
    void queuedPaperBoundaryIsValuedAtItsOwnVisibleQuoteAfterARebound(
            String side, String kind, BigDecimal touch, String state, boolean shouldClose) {
        agent.setActivePositionSide(side);
        agent.setActiveEntryPrice(PRICE);
        agent.setActiveContractSize(BigDecimal.ONE);
        agent.setTpPct(BigDecimal.TEN);
        agent.setSlPct(BigDecimal.TEN);
        var trade = new SingleSymbolTradeRecordEntity();
        trade.setId(501L);
        trade.setOpenedAt(state.equals("BEFORE_OPEN") ? now.plusMillis(600) : now.minusSeconds(60));
        trade.setStatus("OPEN");
        trade.setEntryPrice(PRICE);
        trade.setSlPrice(BigDecimal.valueOf(side.equals("long") ? 99 : 101));
        trade.setTpPrice(BigDecimal.valueOf(side.equals("long") ? 101 : 99));
        when(ledger.findFirstByAgentIdAndStatusOrderByOpenedAtDesc(25L, "OPEN")).thenReturn(Optional.of(trade));
        var pulse = new com.example.quant.latency.ExecutionPulse();
        engine.configureDispatch(pulse, null);
        try {
            var hit = now.plusMillis(500);
            var receive = hit.plusMillis(2);
            var quoteAt = state.equals("OUT_OF_ORDER") ? now.minusMillis(5) : hit;
            MarketEvent event = kind.equals("TICK")
                    ? new MarketEvent.TickEvent(SYMBOL,touch,touch,touch,BigDecimal.ONE,quoteAt,receive)
                    : new MarketEvent.TradeEvent(SYMBOL,"501","buy",touch,BigDecimal.ONE,quoteAt,receive);
            store.accept(event);
            var task = new SingleSymbolEventDispatch.Work(SingleSymbolEventDispatch.Route.of(agent,null),
                    new com.example.quant.latency.ExecutionPulse.Trigger(null,SYMBOL,kind,event,quoteAt,receive,
                            System.nanoTime()),true,pulse.marketVersion(SYMBOL));
            if (state.equals("OLD_MARKET_EPOCH")) {
                pulse.marketTrust(SYMBOL,false,"GAP");
                pulse.marketTrust(SYMBOL,true,null);
            }
            if (state.equals("STALE")) current = now.plusSeconds(7);
            if (state.equals("EARLIER_POLICY")) agent.setUpdatedAt(now.plusMillis(700));
            var recovered = current.minusMillis(100);
            store.accept(new MarketEvent.TickEvent(SYMBOL,PRICE,PRICE,PRICE,BigDecimal.ONE,recovered,recovered));
            assertThat(store.latestPriceAt(SYMBOL,current)).isEqualByComparingTo(PRICE);
            if (state.equals("VALID")) assertThat(store.latestPriceAt(SYMBOL,receive)).isEqualByComparingTo(touch);
            org.springframework.test.util.ReflectionTestUtils.invokeMethod(engine,"processAgent",25L,false,task);
            assertThat(trade.getStatus()).isEqualTo(shouldClose ? "CLOSED" : "OPEN");
            if (shouldClose) {
                assertThat(trade.getClosedAt()).isEqualTo(receive);
                assertThat(agent.getUpdatedAt()).isEqualTo(current);
                if (trade.getRealizedPnlUsdt().signum() < 0)
                    assertThat(agent.getNextTradeAt()).isEqualTo(current.plusSeconds(600));
                assertThat(trade.getExitPrice()).isEqualByComparingTo(touch);
                assertThat(trade.getRealizedPnlUsdt()).isEqualByComparingTo(
                        touch.subtract(PRICE).multiply("long".equals(side) ? BigDecimal.ONE : BigDecimal.ONE.negate()));
            }
            verifyNoInteractions(program,gateway);
        } finally { engine.shutdownDispatch(); }
    }

    private MarketEvent.TickEvent tickAt(int millis, String price) {
        var at = now.plusMillis(millis);
        var value = new BigDecimal(price);
        return new MarketEvent.TickEvent(SYMBOL, value, value, value, BigDecimal.ONE, at, at);
    }

    private MarketEvent.TradeEvent printAt(Instant at, String price) {
        return new MarketEvent.TradeEvent(SYMBOL, "t" + at, "sell", new BigDecimal(price), BigDecimal.ONE, at, at);
    }

    @ParameterizedTest
    @CsvSource({
            "LONG,false,99.99,100.51,100,NEW,ENTRY_SIGNAL_DRIFT",
            "SHORT,false,99.49,100.01,100,NEW,ENTRY_SIGNAL_DRIFT",
            "LONG,true,100.51,100.52,100,NEW,ENTRY_SIGNAL_DRIFT",
            "SHORT,true,99.48,99.49,100,NEW,ENTRY_SIGNAL_DRIFT",
            "LONG,false,99.99,100.01,0.01,NEW,ENTRY_BOOK_DEPTH_CHANGED",
            "SHORT,true,99.99,100.01,0.01,NEW,ENTRY_BOOK_DEPTH_CHANGED",
            "LONG,false,99.99,100.5,100,NEW,ALLOW",
            "SHORT,false,99.5,100.01,100,NEW,ALLOW",
            "LONG,true,99.99,100.51,100,NEW,ALLOW",
            "SHORT,true,99.49,100.01,100,NEW,ALLOW",
            "LONG,false,99.99,101,100,OLDER_THAN_REST,ALLOW",
            "SHORT,false,99.01,100.01,100,LATER_RECEIPT,ALLOW",
            "LONG,false,99.99,100.51,100,OTHER_SYMBOL,ALLOW"
    })
    void newerVisibleBookRevalidatesTheLockedPlanEvenIfThereHasBeenNoTrade(String direction, boolean maker,
            BigDecimal bid, BigDecimal ask, BigDecimal qty, String timing, String expected) {
        closedCandles(5);
        var order = new AtomicReference<Map<String,Object>>();
        var auto = automaticEntry(direction,maker,new BigDecimal("99.99"),new BigDecimal("100.01"),
                new BigDecimal("50"),"20",order);
        var json = new ObjectMapper();
        var restAt = current.minusMillis(10);
        when(rest.publicGet(contains("/market/books"))).thenReturn(json.valueToTree(Map.of(
                "code","0","data",List.of(Map.of("ts",restAt.toEpochMilli(),
                "asks",List.of(List.of("100.01","10")),"bids",List.of(List.of("99.99","10")))))));
        doAnswer(call -> {
            var at = "OLDER_THAN_REST".equals(timing) ? restAt.minusMillis(2) : current;
            var received = "LATER_RECEIPT".equals(timing) ? current.plusSeconds(1) : current;
            String symbol = "OTHER_SYMBOL".equals(timing) ? "SOL-USDT-SWAP" : SYMBOL;
            assertThat(store.accept(new MarketEvent.BookEvent(symbol,List.of(
                    new MarketEvent.BookLevel(bid,qty),new MarketEvent.BookLevel(bid.subtract(BigDecimal.ONE),PRICE)),
                    List.of(new MarketEvent.BookLevel(ask,qty),new MarketEvent.BookLevel(ask.add(BigDecimal.ONE),PRICE)),
                    2L,at,received))).isTrue();
            return json.valueToTree(Map.of("code","0","data",List.of(call.<Map<String,String>>getArgument(0))));
        }).when(gateway).setEntryLeverage(any(),anyString());
        var result = auto.processAgent(25L,false);
        verify(gateway).setEntryLeverage(any(),anyString());
        verify(rest,times(1)).publicGet(contains("/market/books"));
        assertThat(agent.getPendingEntryJson()).isNull();
        assertThat(agent.getStatus()).isEqualTo(TradingAgentStatus.RUNNING);
        if ("ALLOW".equals(expected)) {
            assertThat(result.getDecision()).as(result.getSummaryReason()).isEqualTo("OPEN_" + direction);
            assertThat(order.get()).containsEntry("sz","1").containsEntry("ordType",maker ? "post_only" : "market");
            if (maker) assertThat(order.get()).containsEntry("px","LONG".equals(direction) ? "99.99" : "100.01");
        } else {
            assertThat(order.get()).isNull();
            verify(gateway,never()).placeOrder(any(),any());
            assertThat(result.getDecision()).isEqualTo("SKIP_ENTRY_RISK");
            assertThat(result.getSummaryReason()).contains(expected);
            assertThat(agent.getNextTradeAt()).isNull();
            verify(ledger,never()).save(any());
        }
    }
    @ParameterizedTest
    @CsvSource({"TICK,100.51,false", "TICK,100.50,true", "TRADE,99.49,false", "TRADE,99.5,true"})
    void latestVisiblePriceMustAlsoBeCheckedOnTheScheduledFallback(String source, BigDecimal price, boolean allowed) {
        closedCandles(5);
        var order = new AtomicReference<Map<String,Object>>();
        var auto = automaticEntry("LONG", false, new BigDecimal("99.99"), new BigDecimal("100.01"),
                new BigDecimal("50"), "20", order);
        doAnswer(call -> {
            MarketEvent event = "TICK".equals(source)
                    ? new MarketEvent.TickEvent(SYMBOL, price, price, price, BigDecimal.ONE, current, current)
                    : new MarketEvent.TradeEvent(SYMBOL, "new", "buy", price, BigDecimal.ONE, current, current);
            assertThat(store.accept(event)).isTrue();
            return new ObjectMapper().valueToTree(Map.of("code","0","data",List.of(call.<Map<String,String>>getArgument(0))));
        }).when(gateway).setEntryLeverage(any(), anyString());

        var result = auto.processAgent(25L, false);
        verify(gateway).setEntryLeverage(any(), anyString());
        assertThat(agent.getPendingEntryJson()).isNull();
        if (allowed) {
            assertThat(result.getDecision()).as(result.getSummaryReason()).isEqualTo("OPEN_LONG");
            assertThat(order.get()).containsEntry("sz", "1");
        } else {
            assertThat(order.get()).isNull();
            verify(gateway, never()).placeOrder(any(), any());
            assertThat(result.getDecision()).isEqualTo("SKIP_ENTRY_RISK");
            assertThat(result.getSummaryReason()).contains("ENTRY_SIGNAL_DRIFT");
            assertThat(agent.getNextTradeAt()).isNull();
            verify(ledger, never()).save(any());
        }
    }

    @Test void aBriefPaperStopSurvivesAQueuedTimerAndReboundExactlyOnce() throws Exception {
        assertQueuedStop(List.of(tickAt(100, "98.99"), tickAt(200, "100")), false);
    }

    @Test void identicalRepetitionsDoNotChangeTheFirstTouchTime() throws Exception {
        assertQueuedStop(List.of(tickAt(100, "98.99"), tickAt(101, "98.99"), tickAt(102, "100")), false);
    }

    @Test void aLaterLowerPriceIsNotTheFirstStopPrice() throws Exception {
        assertQueuedStop(List.of(tickAt(99, "100"), tickAt(100, "98.99"), tickAt(101, "98.50"), tickAt(102, "100")), false);
    }

    @Test void olderReceiptsRemainVerifiableAfterTheShortMarketHistoryRollsOff() throws Exception {
        var updates = new java.util.ArrayList<MarketEvent>();
        updates.add(printAt(now.plusMillis(100), "98.99"));
        for (int i = 101; i <= 480; i++) updates.add(printAt(now.plusMillis(i), "100"));
        assertQueuedStop(updates, false);
    }

    @Test void queuedMarkExtremesAreNotExecutablePaperPrices() throws Exception {
        var updates = new java.util.ArrayList<MarketEvent>();
        for (int i = 1; i <= 2; i++) {
            var at = now.plusMillis(i);
            updates.add(new MarketEvent.MarkEvent(SYMBOL, BigDecimal.valueOf(i == 1 ? 95 : 105), at, at));
        }
        updates.add(printAt(now.plusMillis(100), "98.99"));
        for (int i = 101; i <= 165; i++) updates.add(printAt(now.plusMillis(i), "100"));
        assertQueuedStop(updates, false);
    }

    @ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(booleans={false, true})
    void aLaterTargetDoesNotTurnAnEarlierStopIntoAProfit(boolean reconnect) throws Exception {
        assertQueuedStop(List.of(printAt(now.plusMillis(100), "98.99"), printAt(now.plusMillis(101), "100"),
                printAt(now.plusMillis(102), "101.5")), reconnect);
    }

    @Test void burstsAboveCapacityRetainTheFirstNewExtremeBeforeAnOppositeTouch() throws Exception {
        var updates = new java.util.ArrayList<MarketEvent>();
        for (int i = 1; i <= 2500; i++) updates.add(printAt(now.plusNanos(i * 30000L), i % 2 == 0 ? "100.1" : "99.9"));
        updates.add(printAt(now.plusMillis(100), "98.99"));
        updates.add(printAt(now.plusMillis(101), "98.50"));
        updates.add(printAt(now.plusMillis(102), "101.5"));
        assertQueuedStop(updates, true);
    }

    @Test void aFullReserveOfHigherPricesDoesNotSwallowANewLow() throws Exception {
        var updates = new java.util.ArrayList<MarketEvent>();
        for (int i = 1; i <= 2400; i++) {
            var value = new BigDecimal("99.80").add(BigDecimal.valueOf(i, 4));
            updates.add(printAt(now.plusNanos(i * 30000L), value.toPlainString()));
        }
        updates.add(printAt(now.plusMillis(100), "98.99"));
        updates.add(printAt(now.plusMillis(102), "101.5"));
        assertQueuedStop(updates, false);
    }

    @Test void aTickerFallbackCannotSettleAtTheReboundAfterAnEarlierStop() throws Exception {
        assertQueuedStop(List.of(tickAt(6100, "98.99"), tickAt(6200, "101.5")), false, true);
    }

    private void assertQueuedStop(List<MarketEvent> burst, boolean reconnect) throws Exception {
        assertQueuedStop(burst, reconnect, false);
    }

    private void assertQueuedStop(List<MarketEvent> burst, boolean reconnect, boolean waitForTicker) throws Exception {
        agent.setActivePositionSide("long");
        agent.setActiveEntryPrice(PRICE);
        agent.setActiveContractSize(BigDecimal.ONE);
        var trade = new SingleSymbolTradeRecordEntity();
        trade.setId(502L);
        trade.setOpenedAt(now.minusSeconds(60));
        trade.setStatus("OPEN");
        trade.setEntryPrice(PRICE);
        trade.setSlPrice(BigDecimal.valueOf(99));
        trade.setTpPrice(BigDecimal.valueOf(101));
        var busy = new java.util.concurrent.CountDownLatch(1);
        var resume = new java.util.concurrent.CountDownLatch(1);
        var closed = new java.util.concurrent.CountDownLatch(1);
        if (waitForTicker) {
            when(ledger.findFirstByAgentIdAndStatusOrderByOpenedAtDesc(25L, "OPEN")).thenReturn(Optional.of(trade));
            when(rest.publicGet(contains("/market/ticker"))).thenAnswer(invocation -> {
                busy.countDown();
                if (!resume.await(5, java.util.concurrent.TimeUnit.SECONDS)) throw new IllegalStateException("blocked ticker");
                return null;
            });
        } else {
            when(ledger.findFirstByAgentIdAndStatusOrderByOpenedAtDesc(25L, "OPEN")).thenAnswer(invocation -> {
                busy.countDown();
                if (!resume.await(5, java.util.concurrent.TimeUnit.SECONDS)) throw new IllegalStateException("blocked ledger");
                return Optional.of(trade);
            });
        }
        when(ledger.save(any())).thenAnswer(invocation -> {
            if ("CLOSED".equals(trade.getStatus())) closed.countDown();
            return invocation.getArgument(0);
        });
        var pulse = new com.example.quant.latency.ExecutionPulse();
        engine.configureDispatch(pulse,null);
        var dispatch = (SingleSymbolEventDispatch) org.springframework.test.util.ReflectionTestUtils
                .getField(engine,"dispatch");
        try {
            current = waitForTicker ? now.plusSeconds(6) : now;
            if (reconnect) {
                pulse.marketTrust(SYMBOL, false, "GAP");
                pulse.marketTrust(SYMBOL, true, null);
            }
            dispatch.refresh(List.of(agent),current);
            assertThat(busy.await(3,java.util.concurrent.TimeUnit.SECONDS)).isTrue();
            long[] dispatchNanos = new long[burst.size()];
            int index = 0;
            for (var event : burst) {
                current = event.receivedAt();
                long start = System.nanoTime();
                boolean accepted = store.accept(event);
                if (accepted) pulse.market(event);
                dispatchNanos[index++] = System.nanoTime() - start;
                assertThat(accepted).isTrue();
            }
            assertThat(store.latestPriceAt(SYMBOL, current)).isEqualByComparingTo(
                    SingleSymbolEventDispatch.price(burst.get(burst.size() - 1)));
            resume.countDown();
            assertThat(closed.await(3,java.util.concurrent.TimeUnit.SECONDS)).isTrue();
            assertThat(trade.getClosedAt()).isEqualTo(now.plusMillis(waitForTicker ? 6100 : 100));
            assertThat(trade.getExitPrice()).isEqualByComparingTo("98.99");
            assertThat(agent.getNextTradeAt()).isEqualTo(current.plusSeconds(600));
            if (dispatchNanos.length > 2048) {
                java.util.Arrays.sort(dispatchNanos);
                int n = dispatchNanos.length;
                System.out.printf("SIMULATED_PAPER_QUEUE n=%d p50Ns=%d p95Ns=%d p99Ns=%d maxNs=%d%n",
                        n, dispatchNanos[(n * 50 - 1) / 100], dispatchNanos[(n * 95 - 1) / 100],
                        dispatchNanos[(n * 99 - 1) / 100], dispatchNanos[n - 1]);
            }
            verify(ledger,times(1)).save(trade);
            verifyNoInteractions(program,gateway);
        } finally {
            resume.countDown();
            engine.shutdownDispatch();
        }
    }

    @Test void unclosedOrNotYetReceivedMinutesCannotFinishWarmup() {
        agent.setRunMode(TradingAgentRunMode.AUTO);
        candles(4);
        store.accept(new MarketEvent.BookEvent(SYMBOL,
                List.of(new MarketEvent.BookLevel(new BigDecimal("99"), BigDecimal.TEN)),
                List.of(new MarketEvent.BookLevel(new BigDecimal("101"), BigDecimal.TEN)), 1L, now, now));
        assertThat(engine.processAgent(25L, false)).isNull();
        assertThat(agent.getLastDecision()).isEqualTo("WARMUP_WAITING");
        verifyNoInteractions(program, gateway, rules, ledger);
    }

    @Test void allEntryInputsComeFromTheSameClosedSnapshot() {
        candles(16);
        var result = engine.processAgent(25L, false);
        assertThat(result.getDecision()).isEqualTo("OPEN_LONG");
        var view = ArgumentCaptor.forClass(InMemoryMarketStateStore.SymbolMarketView.class);
        var atr = ArgumentCaptor.forClass(BigDecimal.class);
        var asOf = ArgumentCaptor.forClass(Instant.class);
        verify(program).evaluate(eq(agent), eq(SYMBOL), eq(PRICE), view.capture(), atr.capture(), isNull(), asOf.capture());
        assertThat(view.getValue().candles1m()).hasSize(16).allMatch(c -> c.confirmed()
                && !c.eventTime().isAfter(asOf.getValue()) && !c.receivedAt().isAfter(asOf.getValue()));
        assertThat(atr.getValue()).isEqualByComparingTo("2");
        assertThat(agent.getActiveEntryPrice()).isEqualByComparingTo(PRICE);
        verifyNoInteractions(gateway);
    }

    @ParameterizedTest
    @CsvSource({"long,101,99,101.2", "short,99,101,98.8", "long,105,99,98.8", "short,95,101,101.2"})
    void legacyPaperExitsAtTheFrozenBoundariesAndValuesOneObservedPrice(
            String side, BigDecimal target, BigDecimal stop, BigDecimal observed) {
        agent.setActivePositionSide(side);
        agent.setActiveEntryPrice(PRICE);
        agent.setActiveContractSize(BigDecimal.ONE);
        agent.setTpPct(BigDecimal.TEN);
        agent.setSlPct(BigDecimal.TEN);
        var trade = new SingleSymbolTradeRecordEntity();
        trade.setId(501L);
        trade.setOpenedAt(now.minusSeconds(60));
        trade.setStatus("OPEN");
        trade.setEntryPrice(PRICE);
        trade.setSlPrice(stop);
        trade.setTpPrice(target);
        when(ledger.findFirstByAgentIdAndStatusOrderByOpenedAtDesc(25L, "OPEN")).thenReturn(Optional.of(trade));
        var earlier = now.plusMillis(500);
        store.accept(new MarketEvent.TickEvent(SYMBOL, observed, observed, observed, BigDecimal.ONE, earlier, earlier));
        var poison = now.plusSeconds(90);
        store.accept(new MarketEvent.TickEvent(SYMBOL, PRICE, PRICE, PRICE, BigDecimal.ONE, poison, poison));
        var run = engine.processAgent(25L, false);
        assertThat(run).isNotNull();
        assertThat(trade.getStatus()).isEqualTo("CLOSED");
        assertThat(trade.getExitPrice()).isEqualByComparingTo(observed);
        assertThat(trade.getRealizedPnlUsdt()).isEqualByComparingTo(
                observed.subtract(PRICE).multiply("long".equals(side) ? BigDecimal.ONE : BigDecimal.ONE.negate()));
        verifyNoInteractions(gateway);
    }

    @ParameterizedTest
    @CsvSource({"0.01,1,0.29,5.80", "0.005,1,0.14,2.80", "0.01,0.5,0.14,2.80", "1,100,2.25,45"})
    void paperHonoursBothSingleLossCapsMarginBufferRoundingAndActualContracts(
            BigDecimal contractRate, BigDecimal agentPercent, BigDecimal expectedSize, BigDecimal expectedMargin) {
        var properties = new AgentProperties();
        properties.risk().setSingleTradeRiskPercent(agentPercent);
        var contract = new ContractProperties(true, "test", 60, "SWAP", "USDT", null, null, null, null, 5,
                "isolated", null, contractRate, null, null, false);
        engine.configureEntryLimit(contract, properties);
        assertThat(engine.processAgent(25L, false).getDecision()).isEqualTo("OPEN_LONG");
        var trade = ArgumentCaptor.forClass(SingleSymbolTradeRecordEntity.class);
        verify(ledger).save(trade.capture());
        assertThat(trade.getValue().getContractSize()).isEqualByComparingTo(expectedSize);
        assertThat(trade.getValue().getMarginUsdt()).isEqualByComparingTo(expectedMargin);
        assertThat(agent.getActiveMarginUsdt()).isEqualByComparingTo(expectedMargin);
        assertThat(trade.getValue().getMarginUsdt().multiply(BigDecimal.valueOf(5)))
                .isEqualByComparingTo(PRICE.multiply(expectedSize));
        verifyNoInteractions(gateway);
    }

    @Test void paperNeverRoundsUpThroughTheLossLimitToMeetMinimumSize() {
        when(rules.rules(SYMBOL)).thenReturn(instrument(BigDecimal.ONE));
        var result = engine.processAgent(25L, false);
        assertThat(result.getDecision()).isEqualTo("SKIP_RISK_MIN_SIZE");
        assertThat(result.getSummaryReason()).contains("ENTRY_LOSS_MIN_SIZE");
        assertThat(agent.getActiveOrderId()).isNull();
        assertThat(agent.getStatus()).isEqualTo(TradingAgentStatus.RUNNING);
        verify(ledger, never()).save(any());
        verifyNoInteractions(gateway);
    }


    @Test void aDisconnectedPaperFeedCannotCreateAPositionFromTheLastPositiveQuote() {
        current = now.plusSeconds(6);
        assertThat(engine.processAgent(25L, false)).isNull();
        assertThat(agent.getActiveOrderId()).isNull();
        verifyNoInteractions(program, gateway, rules, ledger);
    }

    @Test void paperRespectsAgentSignalTtlEvenWithATradablePrice() {
        agent.setSignalTtlSeconds(1);
        doAnswer(call -> {
            current = current.plusMillis(1001);
            return new SingleSymbolProgramDecision.Decision("LONG", null, "rule", false, false, false, 1.0);
        }).when(program).evaluate(any(), any(), any(), any(), any(), any(), any());
        engine.processAgent(25L, false);
        assertThat(agent.getActiveOrderId()).isNull();
        verify(ledger, never()).save(any());
        verifyNoInteractions(gateway);
    }

    @ParameterizedTest @CsvSource({"0,20","120,0"})
    void aNewTickCannotWarmUpExpiredMinutesOrBook(int minuteLag, int bookLag) {
        agent.setRunMode(TradingAgentRunMode.AUTO);
        for (int i = 5; i >= 1; i--) {
            var open = now.minusSeconds(i * 60L + minuteLag);
            var close = open.plusSeconds(60);
            store.accept(new MarketEvent.CandleEvent(SYMBOL, "1m", open, PRICE, PRICE, PRICE, PRICE,
                    BigDecimal.ONE, true, close, close));
        }
        store.accept(new MarketEvent.BookEvent(SYMBOL,
                List.of(new MarketEvent.BookLevel(new BigDecimal("99"), BigDecimal.TEN)),
                List.of(new MarketEvent.BookLevel(new BigDecimal("101"), BigDecimal.TEN)), 1L,
                now.minusSeconds(bookLag), now));
        assertThat(engine.processAgent(25L, false)).isNull();
        assertThat(agent.getLastDecision()).isEqualTo("WARMUP_WAITING");
        verifyNoInteractions(program, gateway, rules, ledger);
    }

    @Test void paperNewOrderCannotConsumeLiveLossesOrUseLiveProfits() {
        agent.setCumulativeRealizedPnlUsdt(BigDecimal.valueOf(-500));
        when(ledger.settledAgentNet("paper", 25L, "PAPER")).thenReturn(BigDecimal.valueOf(-25));
        assertThat(engine.processAgent(25L, false).getDecision()).isEqualTo("OPEN_LONG");
        verify(ledger).settledAgentNet("paper", 25L, "PAPER");
        assertThat(agent.getActiveMarginUsdt()).isLessThanOrEqualTo(BigDecimal.valueOf(25));
        assertThat(agent.getCumulativeRealizedPnlUsdt()).isEqualByComparingTo("-500");
        verifyNoInteractions(gateway);
    }


    @Test void aFreshRestTickerCanReplaceAnExpiredFeedButMustNotBackdateTheDirection() {
        current = now.plusSeconds(30);
        var replacement = current.plusSeconds(1);
        when(rest.publicGet(contains("/market/ticker?"))).thenAnswer(call -> {
            current = replacement;
            var response = new ObjectMapper().createObjectNode().put("code", "0");
            response.putArray("data").addObject().put("instId", SYMBOL).put("last", "101")
                    .put("ts", replacement.toEpochMilli());
            return response;
        });
        assertThat(engine.processAgent(25L, false).getDecision()).isEqualTo("OPEN_LONG");
        verify(program).evaluate(eq(agent), eq(SYMBOL), eq(new BigDecimal("101")), any(), any(), any(), eq(replacement));
        assertThat(agent.getActiveEntryPrice()).isEqualByComparingTo("101");
        verifyNoInteractions(gateway);
    }

    @Test void expiredControlPricesDoNotBlockAHardStopAtAValidatedRestPrice() {
        current = now.plusSeconds(30);
        agent.setActivePositionSide("long");
        agent.setActiveEntryPrice(PRICE);
        agent.setActiveContractSize(BigDecimal.ONE);
        var trade = new SingleSymbolTradeRecordEntity();
        trade.setId(151L);
        trade.setAgentId(agent.getId());
        trade.setStatus("OPEN");
        trade.setEntryPrice(PRICE);
        trade.setSlPrice(BigDecimal.valueOf(99));
        when(ledger.findFirstByAgentIdAndStatusOrderByOpenedAtDesc(25L, "OPEN")).thenReturn(Optional.of(trade));
        var response = new ObjectMapper().createObjectNode().put("code", "0");
        var row = response.putArray("data").addObject().put("instId", SYMBOL).put("last", "98");
        row.put("ts", now.toEpochMilli());
        when(rest.publicGet(contains("/market/ticker?"))).thenReturn(response);
        assertThat(engine.processAgent(25L, false)).isNull();
        assertThat(trade.getStatus()).isEqualTo("OPEN");
        row.put("ts", current.toEpochMilli());
        assertThat(engine.processAgent(25L, false)).isNotNull();
        assertThat(trade.getStatus()).isEqualTo("CLOSED");
        assertThat(trade.getExitPrice()).isEqualByComparingTo("98");
        assertThat(trade.getClosedAt()).isEqualTo(current);
        verifyNoInteractions(program, gateway);
    }


    @Test void oneClosedMinuteAfterAnOutageCannotBorrowFourOldBarsForWarmup() {
        agent.setRunMode(TradingAgentRunMode.AUTO);
        for (int offset : List.of(65, 64, 63, 62, 1)) {
            var open = now.minusSeconds(offset * 60L);
            var close = open.plusSeconds(60);
            store.accept(new MarketEvent.CandleEvent(SYMBOL, "1m", open, PRICE, PRICE, PRICE, PRICE,
                    BigDecimal.ONE, true, close, close));
        }
        store.accept(new MarketEvent.BookEvent(SYMBOL,
                List.of(new MarketEvent.BookLevel(new BigDecimal("99"), BigDecimal.TEN)),
                List.of(new MarketEvent.BookLevel(new BigDecimal("101"), BigDecimal.TEN)), 1L, now, now));
        assertThat(engine.processAgent(25L, false)).isNull();
        assertThat(agent.getLastDecision()).isEqualTo("WARMUP_WAITING");
        verifyNoInteractions(program, gateway, rules, ledger);
    }


    @Test void newOrdersCannotSpendAggregateEquityWhenTheVenueLedgerIsMissing() {
        engine.configureLedger(null);
        agent.setCumulativeRealizedPnlUsdt(BigDecimal.valueOf(500));
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> engine.processAgent(25L, false))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("账本");
        assertThat(agent.getActiveOrderId()).isNull();
        verifyNoInteractions(rules, gateway);
    }


    @Test void freshRestPriceDrivesTheActualMajorFallbackWithoutRefreshingTapeOrClosedBars() {
        current = now.plusSeconds(30);
        agent.setDirectionPreference(TradingAgentDirection.BOTH);
        for (int i = 5; i > 0; i--) {
            var open = now.minusSeconds(i * 60L);
            var close = open.plusSeconds(60);
            var higher = BigDecimal.valueOf(101);
            store.accept(new MarketEvent.CandleEvent(SYMBOL, "1m", open, PRICE, higher, PRICE, higher,
                    BigDecimal.TEN, true, close, close));
        }
        store.accept(new MarketEvent.TickEvent(SYMBOL, BigDecimal.valueOf(101), PRICE, PRICE, BigDecimal.ONE, now, now));
        store.accept(new MarketEvent.BookEvent(SYMBOL,
                List.of(new MarketEvent.BookLevel(BigDecimal.valueOf(99), BigDecimal.TEN)),
                List.of(new MarketEvent.BookLevel(BigDecimal.valueOf(99), BigDecimal.TEN)), 1L, current, current));
        var ticker = new ObjectMapper().createObjectNode().put("code", "0");
        ticker.putArray("data").addObject().put("instId", SYMBOL).put("ts", current.toEpochMilli()).put("last", "99");
        when(rest.publicGet(contains("/market/ticker?"))).thenReturn(ticker);
        var actual = spy(new SingleSymbolProgramDecision(null, null, false, false, false, false));
        engine.configureProgram(actual);
        var result = engine.processAgent(25L, false);
        assertThat(result.getDecision()).isEqualTo("OPEN_SHORT");
        assertThat(agent.getActiveEntryPrice()).isEqualByComparingTo("99");
        var capture = ArgumentCaptor.forClass(InMemoryMarketStateStore.SymbolMarketView.class);
        verify(actual).evaluate(eq(agent), eq(SYMBOL), eq(BigDecimal.valueOf(99)), capture.capture(),
                any(), any(), eq(current));
        assertThat(capture.getValue().lastPrice()).isEqualByComparingTo("99");
        assertThat(capture.getValue().lastUpdateAt()).isEqualTo(now);
        assertThat(capture.getValue().latestBook().eventTime()).isEqualTo(current);
        assertThat(capture.getValue().candles1m()).hasSize(5)
                .allMatch(c -> c.close().compareTo(BigDecimal.valueOf(101)) == 0 && !c.receivedAt().isAfter(now));
        assertThat(store.decisionSnapshot(SYMBOL, current).lastPrice()).isEqualByComparingTo("101");
        verifyNoInteractions(gateway);
    }


    @ParameterizedTest
    @CsvSource({
            "LONG,true,99.60,100.10,20.40,20,OPEN_LONG",
            "SHORT,true,99.50,99.60,20.40,20,OPEN_SHORT",
            "LONG,false,99.50,99.60,20.40,20,OPEN_LONG",
            "SHORT,false,99.60,99.70,20.40,20,OPEN_SHORT",
            "LONG,true,100.00,100.10,20.40,20,PAUSED_BELOW_MIN_SIZE",
            "SHORT,true,99.90,100.00,20.45,20,PAUSED_BELOW_MIN_SIZE",
            "LONG,true,99.60,100.10,20.40,0,SKIP_ENTRY_RISK",
            "LONG,true,99.40,100.10,20.40,20,SKIP_ENTRY_RISK"
    })
    void autoMinimumUsesCurrentExecutablePriceAndFeesBeforeDecidingWhetherToPause(String direction, boolean maker,
            BigDecimal bid, BigDecimal ask, BigDecimal budget, String max, String decision) {
        var order = new AtomicReference<Map<String, Object>>();
        candles(5);
        var auto = automaticEntry(direction, maker, bid, ask, budget, max, order);
        var result = auto.processAgent(25L, false);
        assertThat(result.getDecision()).as(result.getSummaryReason()).isEqualTo(decision);
        verify(rest).publicGet(contains("/market/books"));
        if (decision.startsWith("OPEN_")) {
            assertThat(order.get().get("ordType")).isEqualTo(maker ? "post_only" : "market");
            assertThat(order.get().get("sz")).isEqualTo("1");
            if (maker) assertThat(order.get().get("px")).isEqualTo("99.6");
            assertThat(agent.getStatus()).isEqualTo(TradingAgentStatus.RUNNING);
            assertThat(agent.getActiveMarginUsdt()).isEqualByComparingTo("19.92");
            assertThat(agent.getActiveEntryPrice()).isEqualByComparingTo("99.60");
        } else {
            assertThat(agent.getStatus()).isEqualTo(decision.startsWith("PAUSED")
                    ? TradingAgentStatus.PAUSED : TradingAgentStatus.RUNNING);
            assertThat(agent.getPendingEntryJson()).isNull();
            verifyNoInteractions(gateway);
            verify(ledger, never()).save(any());
        }
    }

    @Test void paperMinimumStillUsesTheSimulationEntryPrice() {
        agent.setAllocatedBudgetUsdt(new BigDecimal("20.40"));
        when(ledger.settledAgentNet("paper", 25L, "PAPER")).thenReturn(new BigDecimal("179.60"));
        when(rules.rules(SYMBOL)).thenReturn(instrument(BigDecimal.ONE));
        assertThat(engine.processAgent(25L, false).getDecision()).isEqualTo("PAUSED_BELOW_MIN_SIZE");
        assertThat(agent.getStatus()).isEqualTo(TradingAgentStatus.PAUSED);
        verifyNoInteractions(gateway);
        verify(rest, never()).publicGet(contains("/market/books"));
    }

    @ParameterizedTest
    @CsvSource({
            "50,21.50,21.50",
            "50,21.50,200",
            "50,200,19",
            "50,0,200",
            "50,0.00001,200",
            "20.4599,19,200"
    })
    void temporaryAccountLimitSkipsOneRoundAndReevaluatesAfterRecovery(BigDecimal budget,
            String snapshotAvailable, String realtimeAvailable) {
        var order = new AtomicReference<Map<String, Object>>();
        closedCandles(5);
        var auto = automaticEntry("LONG", true, PRICE, new BigDecimal("100.10"), budget, "20", order);
        auto.configureAccountSnapshot(new AccountSnapshotService(rest));
        when(rest.privateGet(contains("/account/balance"))).thenReturn(
                balance(snapshotAvailable), balance(realtimeAvailable), balance("200"));

        var skipped = auto.processAgent(25L, false);
        assertThat(skipped.getDecision()).as(skipped.getSummaryReason()).isEqualTo("SKIP_ENTRY_RISK");
        assertThat(skipped.getSummaryReason()).contains("ENTRY_MIN_SIZE");
        assertThat(agent.getStatus()).isEqualTo(TradingAgentStatus.RUNNING);
        assertThat(agent.getNextTradeAt()).isEqualTo(current.plusSeconds(60));
        assertThat(agent.getPendingEntryJson()).isNull();
        verifyNoInteractions(gateway);
        verify(ledger, never()).save(any());
        verify(rest, times(2)).privateGet(contains("/account/balance"));

        current = agent.getNextTradeAt();
        var closed = now.plusSeconds(60);
        store.accept(new MarketEvent.CandleEvent(SYMBOL, "1m", now, PRICE, PRICE, PRICE, PRICE,
                BigDecimal.TEN, true, closed, closed));
        store.accept(new MarketEvent.TickEvent(SYMBOL, PRICE, PRICE, PRICE, BigDecimal.ONE, current, current));
        store.accept(new MarketEvent.BookEvent(SYMBOL,
                List.of(new MarketEvent.BookLevel(PRICE, BigDecimal.TEN)),
                List.of(new MarketEvent.BookLevel(new BigDecimal("100.10"), BigDecimal.TEN)), 2L, current, current));
        var recovered = auto.processAgent(25L, false);
        assertThat(recovered).as(agent.getLastDecision()).isNotNull();
        assertThat(recovered.getDecision()).as(recovered.getSummaryReason()).isEqualTo("OPEN_LONG");
        assertThat(agent.getStatus()).isEqualTo(TradingAgentStatus.RUNNING);
        assertThat(agent.getActiveEntryPrice()).isEqualByComparingTo("100");
        assertThat(agent.getActiveMarginUsdt()).isEqualByComparingTo("20");
        assertThat(order.get()).containsEntry("ordType", "post_only").containsEntry("px", "100").containsEntry("sz", "1");
        verify(gateway).placeOrder(any(), any());
        verify(rest, times(4)).privateGet(contains("/account/balance"));
        verify(program, times(2)).evaluate(any(), any(), any(), any(), any(), any(), any());
    }

    @ParameterizedTest
    @CsvSource({"21.50,200,0.5,10", "200,19,0.5,10", "200,200,1,20"})
    void affordableOrderUsesTheTighterOfBothBalanceChecks(String snapshotAvailable, String realtimeAvailable,
            String quantity, String margin) {
        candles(5);
        var order = new AtomicReference<Map<String, Object>>();
        var auto = automaticEntry("LONG", true, PRICE, new BigDecimal("100.10"), new BigDecimal("50"), "20", order);
        auto.configureAccountSnapshot(new AccountSnapshotService(rest));
        when(rules.rules(SYMBOL)).thenReturn(instrument(new BigDecimal("0.5")));
        when(rest.privateGet(contains("/account/balance"))).thenReturn(balance(snapshotAvailable), balance(realtimeAvailable));

        var result = auto.processAgent(25L, false);
        assertThat(result.getDecision()).as(result.getSummaryReason()).isEqualTo("OPEN_LONG");
        assertThat(agent.getStatus()).isEqualTo(TradingAgentStatus.RUNNING);
        assertThat(order.get()).containsEntry("sz", quantity);
        assertThat(agent.getActiveMarginUsdt()).isEqualByComparingTo(margin);
        verify(gateway).placeOrder(any(), any());
    }

    @Test void bothBalanceReadsAreFreshAndBoundToTheSameExistingSignalDeadline() {
        candles(5);
        var order = new AtomicReference<Map<String, Object>>();
        var auto = automaticEntry("LONG", true, PRICE, new BigDecimal("100.10"), new BigDecimal("50"), "20", order);
        auto.configureAccountSnapshot(new AccountSnapshotService(rest));
        when(rules.rules(SYMBOL)).thenReturn(instrument(new BigDecimal("0.5")));
        var windows = new java.util.ArrayList<java.time.Duration>();
        org.mockito.Mockito.doAnswer(call -> {
            windows.add(com.example.quant.crypto.EntryReadProbe.remaining());
            return balance(windows.size() == 1 ? "21.50" : "200");
        }).when(rest).privateGet(contains("/account/balance"));
        var result = auto.processAgent(25L, false);
        assertThat(result.getDecision()).as(result.getSummaryReason()).isEqualTo("OPEN_LONG");
        assertThat(order.get()).containsEntry("sz","0.5");
        assertThat(windows).hasSize(2).doesNotContainNull();
        assertThat(windows.get(1)).isLessThanOrEqualTo(windows.get(0));
        assertThat(com.example.quant.crypto.EntryReadProbe.remaining()).isNull();
    }

    @Test void fixedBudgetShortfallStillPausesEvenWithALowerAccountLimit() {
        var order = new AtomicReference<Map<String, Object>>();
        candles(5);
        var auto = automaticEntry("LONG", true, PRICE, new BigDecimal("100.10"), new BigDecimal("20.45"), "20", order);
        auto.configureAccountSnapshot(new AccountSnapshotService(rest));
        when(rest.privateGet(contains("/account/balance"))).thenReturn(balance("19"));

        var result = auto.processAgent(25L, false);
        assertThat(result.getDecision()).isEqualTo("PAUSED_BELOW_MIN_SIZE");
        assertThat(result.getSummaryReason()).contains("可用保证金 20.45 USDT", "约需保证金 20.46 USDT");
        assertThat(agent.getStatus()).isEqualTo(TradingAgentStatus.PAUSED);
        assertThat(agent.getPendingEntryJson()).isNull();
        verifyNoInteractions(gateway);
        verify(ledger, never()).save(any());
    }

    @Test void transientOrderLimitIsNotAFixedBudgetShortfall() {
        candles(5);
        var auto = automaticEntry("LONG", true, PRICE, new BigDecimal("100.10"),
                new BigDecimal("50"), "20", new AtomicReference<>());
        auto.configureAccountSnapshot(new AccountSnapshotService(rest));
        when(rules.rules(SYMBOL)).thenReturn(new OkxInstrumentRules(SYMBOL, BigDecimal.ONE, "ETH", BigDecimal.ONE,
                BigDecimal.ONE, new BigDecimal("0.01"), 100, new BigDecimal("0.9")));

        var result = auto.processAgent(25L, false);
        assertThat(result.getDecision()).as(result.getSummaryReason()).isEqualTo("SKIP_ENTRY_RISK");
        assertThat(result.getSummaryReason()).contains("ENTRY_MIN_SIZE");
        assertThat(agent.getStatus()).isEqualTo(TradingAgentStatus.RUNNING);
        verifyNoInteractions(gateway);
        verify(ledger, never()).save(any());
    }

    private static com.fasterxml.jackson.databind.JsonNode balance(String available) {
        return new ObjectMapper().valueToTree(Map.of("code", "0", "data", List.of(Map.of(
                "totalEq", "200", "details", List.of(Map.of("ccy", "USDT", "availBal", available))))));
    }

    private SingleSymbolRealtimeTradingEngine automaticEntry(String direction, boolean maker, BigDecimal bid,
            BigDecimal ask, BigDecimal budget, String max, AtomicReference<Map<String, Object>> order) {
        agent.setRunMode(TradingAgentRunMode.AUTO);
        agent.setAllocatedBudgetUsdt(budget);
        store.accept(new MarketEvent.BookEvent(SYMBOL,
                List.of(new MarketEvent.BookLevel(bid, BigDecimal.TEN)),
                List.of(new MarketEvent.BookLevel(ask, BigDecimal.TEN)), 1L, now, now));
        var agents = mock(TradingAgentRepository.class);
        var runs = mock(AgentRunRepository.class);
        when(agents.findById(25L)).thenReturn(Optional.of(agent));
        when(runs.save(any())).thenAnswer(call -> call.getArgument(0));
        var properties = new SingleSymbolProperties();
        properties.setEnabled(true);
        properties.setAllowedTradingMode(TradingMode.DEMO);
        var mapper = new ObjectMapper();
        var auto = new SingleSymbolRealtimeTradingEngine(agents, runs, store, gateway, rules,
                () -> com.example.quant.okxtrade.OkxPositionMode.NET, null, rest,
                properties, null, mapper, new ExitPolicyResolver());
        auto.configureProgram(program);
        auto.configureLedger(ledger);
        var limits = new AgentProperties();
        limits.preConfirmRefresh().setMaxPriceDeviationPct(new BigDecimal("0.50"));
        auto.configureEntryLimit(new ContractProperties(true, "test", 60, "SWAP", "USDT", null,
                null, null, null, 5, "isolated", null, new BigDecimal("0.01"), null, null, false), limits);
        when(program.evaluate(any(), any(), any(), any(), any(), any(), any())).thenReturn(
                new SingleSymbolProgramDecision.Decision(direction, null, "rule", maker, false, false, 1.0));
        when(ledger.settledAgentNet("paper", 25L, "DEMO")).thenReturn(new BigDecimal("200").subtract(budget));
        when(rules.rules(SYMBOL)).thenReturn(instrument(BigDecimal.ONE));
        java.util.function.Function<Map<String, ?>, com.fasterxml.jackson.databind.JsonNode> ok =
                row -> mapper.valueToTree(Map.of("code", "0", "data", List.of(row)));
        when(rest.privateGet(anyString())).thenReturn(mapper.valueToTree(Map.of("code", "0", "data", List.of())));
        when(rest.privateGet(contains("/account/balance"))).thenReturn(ok.apply(Map.of("totalEq", "200",
                "details", List.of(Map.of("ccy", "USDT", "availBal", "200")))));
        when(rest.privateGet(contains("/account/max-size"))).thenReturn(ok.apply(Map.of(
                "instId", SYMBOL, "maxBuy", max, "maxSell", max)));
        when(rest.publicGet(contains("/market/books"))).thenAnswer(call -> ok.apply(Map.of(
                "asks", List.of(List.of(ask.toPlainString(), "10")), "bids", List.of(List.of(bid.toPlainString(), "10")),
                "ts", System.currentTimeMillis())));
        when(rest.publicGet(contains("position-tiers"))).thenReturn(ok.apply(Map.of(
                "instFamily", "ETH-USDT", "minSz", "0", "maxSz", "50", "mmr", "0.003", "maxLever", "100")));
        when(rest.publicGet(contains("mark-price"))).thenAnswer(call -> ok.apply(Map.of(
                "instId", SYMBOL, "markPx", "100", "ts", System.currentTimeMillis())));
        when(gateway.setEntryLeverage(any(), anyString())).thenAnswer(call -> ok.apply(call.getArgument(0)));
        when(gateway.placeOrder(any(), any())).thenAnswer(call -> {
            order.set(call.getArgument(0));
            return ok.apply(Map.of("instId", SYMBOL, "sCode", "0", "ordId", "10001",
                    "clOrdId", order.get().get("clOrdId")));
        });
        when(gateway.queryOrder(any())).thenAnswer(call -> ok.apply(Map.of(
                "instId", SYMBOL, "clOrdId", order.get().get("clOrdId"), "ordId", "10001", "state", "filled",
                "accFillSz", order.get().get("sz"), "avgPx", order.get().getOrDefault("px", "99.60"),
                "fee", "-0.05", "feeCcy", "USDT")));
        return auto;
    }
}
