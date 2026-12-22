package com.example.quant.agent.platform;

import com.example.quant.okxtrade.*;
import com.example.quant.realtime.event.MarketEvent;
import com.example.quant.realtime.state.InMemoryMarketStateStore;
import java.math.BigDecimal;
import java.time.Instant;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

class SingleSymbolYellowLightTest {
    private final String symbol = "ETH-USDT-SWAP";
    private final Instant opened = Instant.parse("2026-12-01T00:00:00Z");
    private final TradingAgentEntity agent = new TradingAgentEntity();
    private final SingleSymbolTradeRecordEntity trade = new SingleSymbolTradeRecordEntity();
    private final DirectionalConfluenceScorer scorer = mock(DirectionalConfluenceScorer.class);
    private final OkxOrderGateway gateway = mock(OkxOrderGateway.class);
    private final SingleSymbolProtectionService protection = mock(SingleSymbolProtectionService.class);
    private final InMemoryMarketStateStore store = new InMemoryMarketStateStore();
    private final OkxInstrumentRulesProvider instruments = mock(OkxInstrumentRulesProvider.class);
    private final SingleSymbolYellowLight yellow = new SingleSymbolYellowLight(scorer, instruments, true);
    private final TradingAgentRepository agents = mock(TradingAgentRepository.class);
    private final AgentRunRepository runs = mock(AgentRunRepository.class);
    private final SingleSymbolTradeRecordRepository records = mock(SingleSymbolTradeRecordRepository.class);
    private final SingleSymbolRealtimeTradingEngine engine = new SingleSymbolRealtimeTradingEngine(
            agents, runs, store, gateway, instruments, () -> OkxPositionMode.LONG_SHORT,
            null, null, null, null, null, null);
    private double lead;

    @BeforeEach void setup() {
        engine.yellowLight = yellow;
        engine.configureProtection(protection, null, null);
        agent.setRunMode(TradingAgentRunMode.AUTO);
        agent.setId(77L);
        agent.setUserName("owner");
        agent.setActivePositionSide("long");
        trade.setId(7L);
        agent.setActiveSymbol(symbol);
        trade.setSymbol(symbol);
        trade.setDirection("LONG");
        trade.setStatus("OPEN");
        trade.setAgentId(agent.getId());
        trade.setUserName(agent.getUserName());
        engine.configureSystemExit(mock(SingleSymbolProtectionLegRepository.class),
                new com.example.quant.config.TradingProperties(com.example.quant.config.TradingMode.DEMO, true, 60, false));
        trade.setEntryPrice(new BigDecimal("100"));
        trade.setInitialRisk(BigDecimal.ONE);
        trade.setInitialStopPrice(new BigDecimal("99"));
        trade.setSlPrice(trade.getInitialStopPrice());
        trade.setOpenedAt(opened);
        when(instruments.rules(symbol)).thenReturn(new OkxInstrumentRules(symbol, BigDecimal.ONE, "ETH",
                BigDecimal.ONE, BigDecimal.ONE, new BigDecimal(".01")));
        when(scorer.evaluate(eq(agent), eq(symbol), any(), any(), anyString(), any())).thenAnswer(call -> {
            var news = new com.example.quant.news.NewsGateResult("NEUTRAL", 0, "", false);
            boolean longSide = "LONG".equals(call.getArgument(4));
            var current = new DirectionalConfluenceScorer.SideScore(news, 40, 0, 0, 0);
            var opposite = new DirectionalConfluenceScorer.SideScore(news, 40, lead, 0, 0);
            return new DirectionalConfluenceScorer.Assessment("LONG", null,
                    longSide ? current : opposite, longSide ? opposite : current, null, null);
        });
    }

    private void tick(long seconds, String price, double oppositeLead) {
        lead = oppositeLead;
        Instant time = opened.plusSeconds(seconds);
        BigDecimal mark = new BigDecimal(price);
        store.accept(new MarketEvent.TickEvent(symbol, mark, mark, mark, BigDecimal.ONE, time, time));
        engine.evaluateActivePositionExit(agent, trade, symbol, time);
    }

    @Test void requiresThreeMinutesAndTwoConsecutiveSpacedScoresThenLocksHalfNet() {
        tick(179, "101", 30);
        verifyNoInteractions(scorer);
        tick(180, "101", 15);
        tick(209, "101", 25);
        tick(210, "101", 14.99);
        tick(240, "101", 24.99);
        verifyNoInteractions(protection, gateway);
        tick(270, "101", 15);
        assertThat(yellow.stop(7L)).isEqualByComparingTo("100.60");
        tick(300, "100.8", 16);
        assertThat(yellow.stop(7L)).isEqualByComparingTo("100.60");
        verify(protection).reconcile(agent, symbol);
        verify(scorer, times(5)).evaluate(eq(agent), eq(symbol), any(), any(), eq("LONG"), any());
        verifyNoInteractions(gateway);
    }

    @Test void strongLeadTrailsProfitableShortAfterTp1WithoutClosingOrLoosening() {
        trade.setProtectionStage(1);
        agent.setActivePositionSide("short");
        trade.setEntryPrice(new BigDecimal("1520"));
        trade.setInitialStopPrice(new BigDecimal("1521"));
        trade.setSlPrice(trade.getInitialStopPrice());
        tick(180, "1506.1", 25);
        assertThat(yellow.stop(7L)).isEqualByComparingTo("1509.12");
        tick(210, "1500.0", 30);
        assertThat(yellow.stop(7L)).isEqualByComparingTo("1503.00");
        tick(240, "1500.0", 30);
        tick(270, "1500.5", 30);
        assertThat(yellow.stop(7L)).isEqualByComparingTo("1503.00");
        verify(protection, times(2)).reconcile(agent, symbol);
        verifyNoInteractions(gateway);
    }

    @Test void strongLeadTrailsLongDirectlyEvenWhenHalfNetWouldBeTighter() {
        lead = 25;
        var action = yellow.evaluate(agent, trade, symbol, new BigDecimal("100.28"), store.snapshot(symbol),
                opened.plusSeconds(180), true, new BigDecimal("0.28"), BigDecimal.ONE);
        assertThat(action.closeReason()).isNull();
        assertThat(action.stop()).isEqualByComparingTo("100.07");
    }

    @Test void strongLeadUsesTwoTicksWhenWiderThanPercentageTrail() {
        when(instruments.rules(symbol)).thenReturn(new OkxInstrumentRules(symbol, BigDecimal.ONE, "ETH",
                BigDecimal.ONE, BigDecimal.ONE, new BigDecimal("0.25")));
        tick(180, "100.55", 25);
        assertThat(yellow.stop(7L)).isEqualByComparingTo("100.00");
        verify(protection).reconcile(agent, symbol);
        verifyNoInteractions(gateway);
    }

    @Test void ordinaryWarningGivesBarelyProfitableShortMinimumClearance() {
        agent.setActivePositionSide("short");
        trade.setEntryPrice(new BigDecimal("1497.19")); // Net move 0.35562 after costs.
        trade.setInitialStopPrice(new BigDecimal("1500"));
        trade.setSlPrice(trade.getInitialStopPrice());
        tick(180, "1493.84", 24.99);
        tick(210, "1493.84", 24.99);
        assertThat(yellow.stop(7L)).isEqualByComparingTo("1496.09");
        verify(protection).reconcile(agent, symbol);
        verifyNoInteractions(gateway);
    }

    @Test void ordinaryWarningLeavesAtLeastTwoTicksBelowLiveForLong() {
        when(instruments.rules(symbol)).thenReturn(new OkxInstrumentRules(symbol, BigDecimal.ONE, "ETH",
                BigDecimal.ONE, BigDecimal.ONE, new BigDecimal("0.25")));
        tick(180, "100.75", 15);
        tick(210, "100.75", 15);
        assertThat(yellow.stop(7L)).isEqualByComparingTo("100.25");
    }

    @Test void strongWarningPreservesTighterExistingStopUntilPriceMovesFarther() {
        trade.setConfirmedStopPrice(new BigDecimal("100.10"));
        tick(180, "100.28", 25);
        assertThat(yellow.stop(7L)).isNull();
        verifyNoInteractions(protection);
        tick(210, "100.35", 25);
        assertThat(yellow.stop(7L)).isEqualByComparingTo("100.14");
        verify(protection).reconcile(agent, symbol);
    }

    @Test void lossTightensOnlyWithBufferAndClosesOnConfirmedLeadAtTwenty() {
        var receipt = new com.fasterxml.jackson.databind.ObjectMapper().createObjectNode().put("code", "0");
        var item = receipt.putArray("data").addObject().put("instId", symbol).put("posSide", "long");
        when(gateway.closePosition(any(), any())).thenAnswer(call -> {
            java.util.Map<String,String> request = call.getArgument(0);
            item.put("clOrdId", request.get("clOrdId"));
            return receipt;
        });
        tick(180, "99.46", 25);
        verifyNoInteractions(protection, gateway);
        tick(210, "99.47", 20);
        assertThat(yellow.stop(7L)).isEqualByComparingTo("99.45");
        assertThat(trade.getInitialStopPrice()).isEqualByComparingTo("99");
        verify(protection).reconcile(agent, symbol);
        tick(240, "99.44", 19.99);
        verifyNoInteractions(gateway);
        tick(270, "99.44", 20);
        verify(gateway).closePosition(any(), any());
        assertThat(agent.getLastSummary()).contains("黄灯预警主动减损平仓");
    }

    @Test void lateTickAndFutureCandleCannotChangeTheYellowLightDecision() {
        var now = opened.plusSeconds(180);
        var price = new BigDecimal("101");
        store.accept(new MarketEvent.TickEvent(symbol, price, price, price, BigDecimal.ONE, now, now));
        var later = now.plusSeconds(90);
        var poison = new BigDecimal("80");
        store.accept(new MarketEvent.CandleEvent(symbol, "1m", now, price, price, poison, poison,
                BigDecimal.TEN, true, now.plusSeconds(60), later));
        store.accept(new MarketEvent.TickEvent(symbol, poison, poison, poison, BigDecimal.ONE, now, later));
        lead = 30;
        engine.evaluateActivePositionExit(agent, trade, symbol, now);
        verify(scorer).evaluate(eq(agent), eq(symbol), eq(price),
                argThat(view -> view.candles1m().isEmpty() && price.equals(view.lastPrice())), eq("LONG"), eq(now));
        assertThat(yellow.stop(7L)).isGreaterThan(trade.getEntryPrice());
        verifyNoInteractions(gateway);
    }

    @Test void paperProtectsLocallySettlesOnStopAndClearsAllTradeState() {
        agent.setRunMode(TradingAgentRunMode.PAPER);
        agent.setMode(TradingAgentMode.SINGLE_SYMBOL);
        agent.setStatus(TradingAgentStatus.RUNNING);
        agent.setAllocatedBudgetUsdt(BigDecimal.TEN);
        agent.setActiveSymbol(symbol);
        agent.setActiveContractSize(BigDecimal.ONE);
        agent.setActiveEntryPrice(trade.getEntryPrice());
        agent.setTpPct(BigDecimal.TEN);
        agent.setSlPct(BigDecimal.TEN);
        when(agents.findById(77L)).thenReturn(java.util.Optional.of(agent));
        when(records.findFirstByAgentIdAndStatusOrderByOpenedAtDesc(77L, "OPEN")).thenReturn(java.util.Optional.of(trade));
        when(runs.save(any())).thenAnswer(call -> call.getArgument(0));
        engine.configureLedger(records);
        tick(180, "101", 15);
        tick(210, "101", 15);
        assertThat(trade.getSlPrice()).isEqualByComparingTo("100.60");
        verify(records).saveAndFlush(trade);
        var time = Instant.now();
        var mark = new BigDecimal("100.59");
        store.accept(new MarketEvent.TickEvent(symbol, mark, mark, mark, BigDecimal.ONE, time, time));
        var closed = engine.processAgent(77L, false);
        assertThat(closed.getDecision()).isEqualTo("CLOSED");
        assertThat(closed.getSummaryReason()).contains("黄灯保护止损");
        assertThat(trade.getExitPrice()).isEqualByComparingTo(mark);
        assertThat(agent.getActivePositionSide()).isNull();
        assertThat(yellow.stop(7L)).isNull();
        agent.setActivePositionSide("long");
        tick(211, "102", 15);
        assertThat(yellow.stop(7L)).isNull();
        verify(scorer, times(3)).evaluate(eq(agent), eq(symbol), any(), any(), anyString(), any());
        verifyNoInteractions(gateway, protection);
    }

    @Test void usesFrozenCostsAndPreservesAnAlreadyTighterConfirmedShortStop() {
        agent.setActivePositionSide("short");
        var frozen = new ExitPolicyResolver().resolve(agent, symbol).withFeePct(new BigDecimal("0.15"));
        trade.setExitPolicyJson(frozen.toJson()); // 0.40% round trip.
        trade.setInitialStopPrice(new BigDecimal("101"));
        trade.setSlPrice(new BigDecimal("101"));
        trade.setConfirmedStopPrice(new BigDecimal("99.25"));
        tick(180, "99", 16);
        tick(210, "99", 16);
        verifyNoInteractions(protection);
        tick(240, "98.8", 16);
        assertThat(yellow.stop(7L)).isEqualByComparingTo("99.20");
        verify(protection).reconcile(agent, symbol);
        assertThat(trade.getInitialStopPrice()).isEqualByComparingTo("101");
    }

    @Test void paperStrongWarningPersistsTrailingStopAndDisabledSwitchSkipsScoring() {
        agent.setRunMode(TradingAgentRunMode.PAPER);
        engine.configureLedger(records);
        engine.yellowLight = new SingleSymbolYellowLight(scorer, instruments, false);
        tick(180, "101", 25);
        verifyNoInteractions(scorer);
        engine.yellowLight = yellow;
        tick(181, "101", 25);
        assertThat(trade.getSlPrice()).isEqualByComparingTo("100.79");
        verify(records).saveAndFlush(trade);
        verifyNoInteractions(gateway, protection);
    }


    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"reconcile", "score", "rules", "claim"})
    void aDelayedRemoteReadCannotApplyAnExpiredPrice(String delayAt) {
        var start = Instant.now();
        var clock = new java.util.concurrent.atomic.AtomicReference<>(start);
        var feed = new InMemoryMarketStateStore(clock::get);
        var positionService = mock(com.example.quant.account.PositionSnapshotService.class);
        var rest = mock(com.example.quant.crypto.OkxRestClient.class);
        var legs = mock(SingleSymbolProtectionLegRepository.class);
        var local = new SingleSymbolRealtimeTradingEngine(agents, runs, feed, gateway, instruments,
                () -> OkxPositionMode.LONG_SHORT, positionService, rest, null, null, null, null);
        local.configureLedger(records);
        local.configureProtection(protection, null, null);
        local.configureSystemExit(legs, new com.example.quant.config.TradingProperties(
                com.example.quant.config.TradingMode.DEMO, true, 60, false));
        agent.setMode(TradingAgentMode.SINGLE_SYMBOL);
        agent.setStatus(TradingAgentStatus.RUNNING);
        trade.setOpenedAt(start.minusSeconds(120 * 60));
        trade.setEntryPrice(BigDecimal.valueOf(2000));
        trade.setInitialRisk(BigDecimal.valueOf(14));
        trade.setSlPrice(BigDecimal.valueOf(1986));
        trade.setInitialStopPrice(trade.getSlPrice());
        when(agents.findById(77L)).thenReturn(java.util.Optional.of(agent));
        when(records.findFirstByAgentIdAndStatusOrderByOpenedAtDesc(77L, "OPEN"))
                .thenReturn(java.util.Optional.of(trade));
        when(positionService.verifiedPositions()).thenReturn(java.util.List.of(
                new com.example.quant.account.dto.PositionSummary(symbol, "long", "1", trade.getEntryPrice(),
                        BigDecimal.ZERO, BigDecimal.ONE, BigDecimal.ONE, "isolated", BigDecimal.TEN,
                        null, null, null, "DEMO")));
        var observed = start.minusSeconds(4);
        var old = BigDecimal.valueOf("rules".equals(delayAt) ? 2020 : 1992);
        feed.accept(new MarketEvent.TickEvent(symbol, old, old, old, BigDecimal.ONE, observed, observed));
        Runnable waitForRead = () -> {
            var next = start.plusSeconds(1);
            var updated = BigDecimal.valueOf(2005);
            feed.accept(new MarketEvent.TickEvent(symbol, updated, updated, updated, BigDecimal.ONE, next, next));
            clock.set(start.plusSeconds(2));
        };
        if ("reconcile".equals(delayAt)) {
            doAnswer(call -> { waitForRead.run(); return null; }).when(protection).reconcile(agent, symbol);
        } else if ("score".equals(delayAt) || "rules".equals(delayAt)) {
            local.yellowLight = yellow;
            lead = 30;
            if ("score".equals(delayAt)) {
                doAnswer(call -> {
                    waitForRead.run();
                    var news = new com.example.quant.news.NewsGateResult("NEUTRAL", 0, "", false);
                    return new DirectionalConfluenceScorer.Assessment("LONG", null,
                            new DirectionalConfluenceScorer.SideScore(news, 40, 0, 0, 0),
                            new DirectionalConfluenceScorer.SideScore(news, 40, 30, 0, 0), null, null);
                }).when(scorer).evaluate(eq(agent), eq(symbol), any(), any(), anyString(), any());
            } else {
                doAnswer(call -> {
                    waitForRead.run();
                    return new OkxInstrumentRules(symbol, BigDecimal.ONE, "ETH", BigDecimal.ONE,
                            BigDecimal.ONE, new BigDecimal(".01"));
                }).when(instruments).rules(symbol);
            }
        } else {
            when(legs.saveAndFlush(any())).thenAnswer(call -> {
                waitForRead.run();
                return call.getArgument(0);
            });
        }
        local.processAgent(77L, false);
        assertThat(clock.get()).isEqualTo(start.plusSeconds(2));
        verify(protection).reconcile(agent, symbol);
        verifyNoInteractions(gateway);
        assertThat(yellow.stop(7L)).isNull();
        if ("claim".equals(delayAt)) {
            verify(legs, times(2)).saveAndFlush(argThat(leg -> leg.terminal && "rejected".equals(leg.exchangeState)));
        }
    }
}
