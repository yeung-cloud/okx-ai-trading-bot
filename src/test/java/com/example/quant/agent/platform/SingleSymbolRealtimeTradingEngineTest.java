package com.example.quant.agent.platform;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.startsWith;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.example.quant.account.PositionSnapshotService;
import com.example.quant.config.SingleSymbolProperties;
import com.example.quant.crypto.OkxRestClient;
import com.example.quant.crypto.dto.ContractCandle;
import com.example.quant.okxtrade.OkxInstrumentRules;
import com.example.quant.okxtrade.OkxInstrumentRulesProvider;
import com.example.quant.okxtrade.OkxOrderGateway;
import com.example.quant.okxtrade.OkxPositionMode;
import com.example.quant.okxtrade.OkxPositionModeProvider;
import com.example.quant.realtime.event.MarketEvent;
import com.example.quant.realtime.state.InMemoryMarketStateStore;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.mockito.ArgumentCaptor;
import org.springframework.test.util.ReflectionTestUtils;

class SingleSymbolRealtimeTradingEngineTest {

    @Test
    void fixedMarginEquityModel_profitDoesNotCompound_lossReducesNextMargin_exhaustedReturnsZero() {
        TradingAgentEntity agent = new TradingAgentEntity();
        agent.setAllocatedBudgetUsdt(new BigDecimal("50"));

        // 初始 50 刀
        assertEquals(0, new BigDecimal("50").compareTo(agent.currentEquityUsdt()));
        assertEquals(0, new BigDecimal("50").compareTo(agent.nextOrderMarginUsdt()));

        // 赚 15 刀 → 净值 65，但下次仍用 50 刀（不复利）
        agent.setCumulativeRealizedPnlUsdt(new BigDecimal("15"));
        assertEquals(0, new BigDecimal("65").compareTo(agent.currentEquityUsdt()));
        assertEquals(0, new BigDecimal("50").compareTo(agent.nextOrderMarginUsdt()));

        // 再亏 20 刀 → 累计盈亏 -5，净值 45 → 下次用 45 刀
        agent.setCumulativeRealizedPnlUsdt(new BigDecimal("-5"));
        assertEquals(0, new BigDecimal("45").compareTo(agent.currentEquityUsdt()));
        assertEquals(0, new BigDecimal("45").compareTo(agent.nextOrderMarginUsdt()));

        // 再亏 15 刀 → 累计盈亏 -20，净值 30 → 下次用 30 刀
        agent.setCumulativeRealizedPnlUsdt(new BigDecimal("-20"));
        assertEquals(0, new BigDecimal("30").compareTo(agent.currentEquityUsdt()));
        assertEquals(0, new BigDecimal("30").compareTo(agent.nextOrderMarginUsdt()));

        // 亏完 → 净值 0 → 下次 0（自动暂停）
        agent.setCumulativeRealizedPnlUsdt(new BigDecimal("-50"));
        assertEquals(0, BigDecimal.ZERO.compareTo(agent.currentEquityUsdt()));
        assertEquals(0, BigDecimal.ZERO.compareTo(agent.nextOrderMarginUsdt()));
    }

    @Test
    void decideDirection_neverReturnsSkipOrNoTrade() {
        InMemoryMarketStateStore store = new InMemoryMarketStateStore();
        Instant t0 = Instant.parse("2026-11-30T04:00:00Z");
        // 上涨动量
        store.accept(new MarketEvent.CandleEvent("BTC-USDT-SWAP", "1m", t0,
                new BigDecimal("80000"), new BigDecimal("80100"), new BigDecimal("79950"), new BigDecimal("80080"),
                new BigDecimal("10"), true, t0, t0));
        store.accept(new MarketEvent.TickEvent("BTC-USDT-SWAP",
                new BigDecimal("80120"), new BigDecimal("80119"), new BigDecimal("80121"), new BigDecimal("1000"),
                t0.plusSeconds(10), t0.plusSeconds(10)));
        assertEquals("LONG", SingleSymbolRealtimeTradingEngine.decideDirection(
                TradingAgentDirection.BOTH, store.snapshot("BTC-USDT-SWAP")).direction());

        // 空视图也必须返回明确方向
        assertEquals("LONG", SingleSymbolRealtimeTradingEngine.decideDirection(
                TradingAgentDirection.BOTH, null).direction());
        assertEquals("SHORT", SingleSymbolRealtimeTradingEngine.decideDirection(
                TradingAgentDirection.SHORT_ONLY, store.snapshot("BTC-USDT-SWAP")).direction());
        assertEquals("LONG", SingleSymbolRealtimeTradingEngine.decideDirection(
                TradingAgentDirection.LONG_ONLY, null).direction());
    }

    @ParameterizedTest
    @CsvSource({"1.0,false,false,0.03,2.4", "0.6,true,false,0.01,0.8", "0.6,true,true,0.01,0.8"})
    void engineRespects1MinuteWarmupThenOpensWithFixedMarginAndContinuesAfterTpClose(
            double confidence, boolean losingStreak, boolean rangeMode,
            BigDecimal expectedContracts, BigDecimal expectedMargin) throws Exception {
        TradingAgentRepository agentRepo = mock(TradingAgentRepository.class);
        AgentRunRepository runRepo = mock(AgentRunRepository.class);
        OkxOrderGateway gateway = mock(OkxOrderGateway.class);
        OkxInstrumentRulesProvider rulesProvider = mock(OkxInstrumentRulesProvider.class);
        OkxPositionModeProvider posModeProvider = () -> OkxPositionMode.LONG_SHORT;
        PositionSnapshotService positionSnapshotService = mock(PositionSnapshotService.class);
        OkxRestClient restClient = mock(OkxRestClient.class);
        ObjectMapper om = new ObjectMapper();

        InMemoryMarketStateStore store = new InMemoryMarketStateStore();
        Instant now = Instant.now();
        for (int i = 5; i >= 1; i--) {
            Instant t = now.minusSeconds(i * 60L);
            store.accept(new MarketEvent.CandleEvent("BTC-USDT-SWAP", "1m", t,
                    new BigDecimal("79950"), new BigDecimal("80050"), new BigDecimal("79900"),
                    new BigDecimal("80000"), new BigDecimal("100"), true, t.plusSeconds(60), t.plusSeconds(60)));
        }
        store.accept(new MarketEvent.BookEvent("BTC-USDT-SWAP",
                List.of(new MarketEvent.BookLevel(new BigDecimal("79999"), new BigDecimal("10"))),
                List.of(new MarketEvent.BookLevel(new BigDecimal("80001"), new BigDecimal("10"))),
                1L, now, now));
        store.accept(new MarketEvent.TickEvent("BTC-USDT-SWAP",
                new BigDecimal("80000"), new BigDecimal("79999"), new BigDecimal("80001"), new BigDecimal("1000"),
                now, now));

        // BTC-USDT-SWAP: ctVal=0.01 BTC, lotSz=0.01, minSz=0.01, tickSz=0.1
        when(rulesProvider.rules("BTC-USDT-SWAP")).thenReturn(new OkxInstrumentRules(
                "BTC-USDT-SWAP", new BigDecimal("0.01"), "BTC",
                new BigDecimal("0.01"), new BigDecimal("0.01"), new BigDecimal("0.1"), 100));

        ObjectNode okResp = om.createObjectNode();
        okResp.put("code", "0");
        okResp.putArray("data").addObject().put("ordId", "ORD-1").put("sCode", "0");
        var leverageAck = om.createObjectNode();
        leverageAck.put("code","0").putArray("data").addObject().put("instId","BTC-USDT-SWAP").put("lever","10")
                .put("mgnMode","isolated").put("posSide","long");
        when(gateway.setEntryLeverage(any(), anyString())).thenReturn(leverageAck);
        var empty = om.createObjectNode();
        empty.put("code", "0").putArray("data");
        when(restClient.privateGet(startsWith("/api/v5/account/positions?"))).thenReturn(empty);
        when(restClient.privateGet(startsWith("/api/v5/trade/orders-pending?"))).thenReturn(empty);
        when(restClient.privateGet(startsWith("/api/v5/trade/orders-algo-pending?"))).thenReturn(empty);
        when(restClient.tradingMode()).thenReturn(com.example.quant.config.TradingMode.DEMO);
        var tiers = om.createObjectNode();
        tiers.put("code","0").putArray("data").addObject().put("instFamily","BTC-USDT")
                .put("tier","1").put("mmr","0.004").put("maxLever","100").put("minSz","0").put("maxSz","100000");
        when(restClient.publicGet(startsWith("/api/v5/public/position-tiers?"))).thenReturn(tiers);
        var mark = om.createObjectNode();
        mark.put("code","0").putArray("data").addObject().put("instId","BTC-USDT-SWAP").put("markPx","80000").put("ts",now.toEpochMilli());
        when(restClient.publicGet(startsWith("/api/v5/public/mark-price?"))).thenReturn(mark);
        var book = om.createObjectNode();
        var snapshot = book.put("code","0").putArray("data").addObject().put("instId","BTC-USDT-SWAP").put("ts",now.toEpochMilli());
        snapshot.putArray("bids").addArray().add("79999").add("500");
        snapshot.putArray("asks").addArray().add("80000").add("500");
        when(restClient.publicGet(startsWith("/api/v5/market/books?"))).thenReturn(book);
        when(restClient.privateGet("/api/v5/account/balance")).thenReturn(
                om.readTree("{\"code\":\"0\",\"data\":[{\"totalEq\":\"1000\",\"details\":[{\"ccy\":\"USDT\",\"availBal\":\"1000\"}]}]}"));
        when(restClient.privateGet(startsWith("/api/v5/account/max-size?"))).thenReturn(
                om.readTree("{\"code\":\"0\",\"data\":[{\"instId\":\"BTC-USDT-SWAP\",\"maxBuy\":\"500\"}]}"));
        when(restClient.publicGet(startsWith("/api/v5/public/instruments?"))).thenReturn(okResp);
        when(restClient.privateGet(startsWith("/api/v5/account/trade-fee?"))).thenReturn(
                om.readTree("{\"code\":\"0\",\"data\":[{\"makerU\":\"-0.0002\",\"takerU\":\"-0.0005\"}]}"));
        var lastOrder = new java.util.concurrent.atomic.AtomicReference<Map<String, Object>>();
        when(gateway.placeOrder(any(), any())).thenAnswer(call -> {
            lastOrder.set(call.getArgument(0));
            return okResp;
        });
        when(gateway.queryOrder(any())).thenAnswer(call -> {
            var order = lastOrder.get();
            ObjectNode fill = om.createObjectNode();
            fill.put("code", "0").putArray("data").addObject().put("state", "filled").put("ordId", "ORD-1")
                    .put("clOrdId", order.get("clOrdId").toString()).put("instId", "BTC-USDT-SWAP")
                    .put("accFillSz", order.get("sz").toString()).put("avgPx", "80000").put("side", "buy")
                    .put("cTime", now.toEpochMilli()).put("fillTime", now.toEpochMilli());
            return fill;
        });

        TradingAgentEntity agent = new TradingAgentEntity();
        agent.setId(99L);
        agent.setUserName("admin");
        agent.setName("BTC Test");
        agent.setMode(TradingAgentMode.SINGLE_SYMBOL);
        agent.setActiveSymbol("BTC-USDT-SWAP");
        agent.setStatus(TradingAgentStatus.RUNNING);
        agent.setRunMode(TradingAgentRunMode.AUTO);
        agent.setAllocatedBudgetUsdt(new BigDecimal("50"));
        agent.setMaxLeverage(10);
        agent.setTpPct(new BigDecimal("0.80"));
        agent.setSlPct(new BigDecimal("0.40"));
        agent.setDirectionPreference(TradingAgentDirection.LONG_ONLY);
        // 仍在 1 分钟预热期内
        agent.setNextTradeAt(now.plusSeconds(45));

        when(agentRepo.findById(99L)).thenReturn(Optional.of(agent));
        when(agentRepo.save(any())).thenAnswer(inv -> inv.getArgument(0));
        when(runRepo.save(any())).thenAnswer(inv -> inv.getArgument(0));

        SingleSymbolProperties props = new SingleSymbolProperties();
        props.setExitDefaults(Map.of("rPct", "0.8", "tp1R", "1.1", "tp2R", "2.2", "tp3R", "3.5",
                "tp1Pct", "20", "tp2Pct", "35", "stage1LockR", "0.25", "stage2LockR", "1.2"));
        SingleSymbolRealtimeTradingEngine engine = new SingleSymbolRealtimeTradingEngine(
                agentRepo, runRepo, store, gateway, rulesProvider, posModeProvider,
                positionSnapshotService, restClient, props, null, om, new ExitPolicyResolver(props, null));
        org.junit.jupiter.api.Assertions.assertThrows(IllegalStateException.class, () -> engine.processAgent(99L, true));
        props.setEnabled(true);
        props.setAllowedTradingMode(com.example.quant.config.TradingMode.LIVE);
        assertNull(engine.processAgent(99L, false));
        props.setAllowedTradingMode(com.example.quant.config.TradingMode.DEMO);

        // 1. 预热期内不应下单
        assertNull(engine.processAgent(99L, false));
        verify(gateway, times(0)).placeOrder(any(), any());

        // 模型偏好只留历史。程序风控拒绝时不可触及合约、账户或下单网关。
        agent.setEntryDirection(AgentEntryDirection.REVERSE);
        var scorer = mock(DirectionalConfluenceScorer.class);
        var ledger = mock(SingleSymbolTradeRecordRepository.class);
        engine.configureLedger(ledger);
        var program = new SingleSymbolProgramDecision(scorer, null, true, false, false, true);
        if (rangeMode) {
            // 生产策略独立关闭区间回归。本例显式模拟其开启，保留快速梯度与手填值冲突的保护验证。
            program = org.mockito.Mockito.spy(program);
            org.mockito.Mockito.doAnswer(call -> {
                var result = (SingleSymbolProgramDecision.Decision) call.callRealMethod();
                assertTrue(result.range());
                assertTrue(!result.rangeReversionMode());
                return new SingleSymbolProgramDecision.Decision(result.direction(), result.skip(), result.reason(),
                        result.maker(), result.range(), true, result.riskMultiplier());
            }).when(program).evaluate(any(), anyString(), any(), any(), any(), any(), any());
        }
        engine.configureProgram(program);
        var structure = new DirectionalStructureAnalyzer.Result(rangeMode ? MacroBias.RANGE_BIAS : MacroBias.BULL_BIAS,
                DirectionSetupType.PULLBACK_CONTINUATION, "LONG", false, false, 0.1);
        var neutral = new com.example.quant.news.NewsGateResult("NEUTRAL", 10, "", false);
        var longer = new DirectionalConfluenceScorer.SideScore(neutral, confidence == 1.0 ? 75 : 60, 5, 0, 0);
        var shorter = new DirectionalConfluenceScorer.SideScore(neutral, 15, 5, 0, 0);
        when(scorer.evaluate(any(), anyString(), any(), any(), any(), any())).thenReturn(
                new DirectionalConfluenceScorer.Assessment("LONG", structure, longer, shorter, "SKIP_DIRECTION_CONFLICT", null),
                new DirectionalConfluenceScorer.Assessment("LONG", structure, longer, shorter, "SKIP_NEWS_VETO", null),
                new DirectionalConfluenceScorer.Assessment("LONG", structure, longer, shorter, null, null));
        agent.setNextTradeAt(now.minusSeconds(1));
        assertEquals("SKIP_DIRECTION_CONFLICT", engine.processAgent(99L, false).getDecision());
        verifyNoInteractions(gateway, rulesProvider, ledger);
        agent.setNextTradeAt(now.minusSeconds(1));
        assertEquals("SKIP_NEWS_VETO", engine.processAgent(99L, false).getDecision());
        verifyNoInteractions(gateway, rulesProvider, ledger);

        // 默认目标与手工锁盈冲突时必须阻断，不允许丢弃手填字段。
        new ExitPolicyResolver().setOverrides(agent, "BTC-USDT-SWAP", Map.of("stage2LockR", "3"));
        agent.setNextTradeAt(now.minusSeconds(1));
        assertEquals("SKIP_EXIT_PLAN", engine.processAgent(99L, false).getDecision());
        verifyNoInteractions(gateway, rulesProvider, ledger);
        new ExitPolicyResolver().setOverrides(agent, "BTC-USDT-SWAP", Map.of());
        if (rangeMode) {
            // A valid manual lock for the proposed 2.2R target exceeds the faster 1.5R target.
            new ExitPolicyResolver().setOverrides(agent, "BTC-USDT-SWAP", Map.of("stage2LockR", "1.6"));
            agent.setNextTradeAt(now.minusSeconds(1));
            assertEquals("SKIP_EXIT_PLAN", engine.processAgent(99L, false).getDecision());
            verifyNoInteractions(gateway, rulesProvider, ledger);
            new ExitPolicyResolver().setOverrides(agent, "BTC-USDT-SWAP", Map.of());
        }
        if (losingStreak) {
            var loss = new SingleSymbolTradeRecordEntity();
            loss.setRealizedPnlUsdt(BigDecimal.ONE.negate());
            when(ledger.strategySettlements(eq(99L), eq("admin"), eq("DEMO"), org.mockito.ArgumentMatchers.isNull(),
                org.mockito.ArgumentMatchers.isNull(), any(Instant.class), eq(org.springframework.data.domain.PageRequest.of(0, 3)))).thenReturn(List.of(loss, loss));
        }
        var candles = mock(DirectionCandles.class);
        List<ContractCandle> fifteen = new ArrayList<>();
        for (int i = 15; i > 0; i--) {
            fifteen.add(new ContractCandle(now.minusSeconds(i * 900L), new BigDecimal("80000"),
                    new BigDecimal("80240"), new BigDecimal("79760"), new BigDecimal("80000"), BigDecimal.ONE));
        }
        when(candles.get(eq("BTC-USDT-SWAP"), eq("15m"), any())).thenReturn(fifteen);
        ReflectionTestUtils.setField(engine, "directionCandles", candles);
        // 2. 成交价已大幅偏离时重新评估。行情恢复后的合格机会不受普通风险拒绝的冷却影响。
        agent.setNextTradeAt(now.minusSeconds(1));
        snapshot.putArray("bids").addArray().add("81999").add("500");
        snapshot.putArray("asks").addArray().add("82000").add("500");
        var moved = engine.processAgent(99L, false);
        assertEquals("SKIP_ENTRY_RISK", moved.getDecision());
        assertTrue(moved.getSummaryReason().contains("ENTRY_SIGNAL_DRIFT"));
        verifyNoInteractions(gateway);
        assertTrue(!agent.getNextTradeAt().isAfter(now));
        snapshot.putArray("bids").addArray().add("79999").add("500");
        snapshot.putArray("asks").addArray().add("80000").add("500");
        AgentRunEntity openRun = engine.processAgent(99L, false);
        assertNotNull(openRun);
        assertEquals("OPEN_LONG", openRun.getDecision());
        assertEquals("long", agent.getActivePositionSide());
        var recorded = ArgumentCaptor.forClass(SingleSymbolTradeRecordEntity.class);
        verify(ledger).save(recorded.capture());
        assertNotNull(recorded.getValue().getExitPolicyJson());
        assertEquals(0, new BigDecimal("78800").compareTo(recorded.getValue().getInitialStopPrice()));
        assertEquals(0, new BigDecimal(rangeMode ? "82160" : "84200").compareTo(recorded.getValue().getTp3Price()));
        var frozen = ExitPolicy.fromJson(recorded.getValue().getExitPolicyJson());
        assertEquals(0, new BigDecimal("1.50").compareTo(frozen.rPct()));
        assertEquals(0, new BigDecimal(rangeMode ? "0.50" : "1.2").compareTo(frozen.stage2LockR()));
        assertEquals(0, new BigDecimal(rangeMode ? "50" : "20").compareTo(frozen.tp1Pct()));
        assertEquals(AgentEntryDirection.REVERSE, agent.getEntryDirection());
        assertEquals("RULE", recorded.getValue().getSignalSource());
        assertNull(recorded.getValue().getAiDirectionMode());
        assertNull(recorded.getValue().getAiRawDirection());
        assertNull(recorded.getValue().getAiModel());
        assertNull(openRun.getLlmModel());
        assertTrue(openRun.getStepsJson().contains("RULE_DECISION"));
        assertEquals("LONG", recorded.getValue().getDirection());
        assertEquals(0, expectedMargin.compareTo(agent.getActiveMarginUsdt()));

        @SuppressWarnings("unchecked")
        ArgumentCaptor<Map<String, Object>> payloadCaptor = ArgumentCaptor.forClass(Map.class);
        verify(gateway, times(1)).placeOrder(payloadCaptor.capture(), any());
        Map<String, Object> placed = payloadCaptor.getValue();
        assertEquals(0, expectedContracts.compareTo(new BigDecimal(placed.get("sz").toString())));
        assertEquals("BTC-USDT-SWAP", placed.get("instId"));
        assertEquals("market", placed.get("ordType"));
        assertEquals("buy", placed.get("side"));
        assertEquals("long", placed.get("posSide"));
        @SuppressWarnings("unchecked")
        var attachments = (List<Map<String, String>>) placed.get("attachAlgoOrds");
        assertEquals("A" + placed.get("clOrdId"), attachments.get(0).get("attachAlgoClOrdId"));
        assertEquals(0, new BigDecimal("78800").compareTo(new BigDecimal(attachments.get(0).get("slTriggerPx"))));
        assertTrue(!attachments.get(0).containsKey("tpTriggerPx"));

        when(positionSnapshotService.verifiedPositions()).thenReturn(List.of());
        var protection = mock(SingleSymbolProtectionService.class);
        engine.configureProtection(protection, null, null);
        when(ledger.findFirstByAgentIdAndStatusOrderByOpenedAtDesc(99L, "OPEN"))
                .thenReturn(Optional.of(recorded.getValue()));
        when(protection.retire(agent, "BTC-USDT-SWAP")).thenReturn(SingleSymbolProtectionService.ExitResult.STRATEGY_EXIT);
        when(restClient.privateGet(startsWith("/api/v5/account/positions-history"))).thenReturn(empty);
        assertNull(engine.processAgent(99L, false));
        verify(protection).retire(agent, "BTC-USDT-SWAP");
        assertEquals("long", agent.getActivePositionSide());
        verify(gateway, times(1)).placeOrder(any(), any());

        // A fully manual exit plan continues to work with the rule direction if the model is unavailable.
        new ExitPolicyResolver().setOverrides(agent, "BTC-USDT-SWAP", Map.of("rPct", "0.8", "tp1R", "1.1",
                "tp2R", "2.2", "tp3R", "3.5", "tp1Pct", "20", "tp2Pct", "35",
                "stage1LockR", "0.25", "stage2LockR", "1.2"));
        engine.configureLedger(null);
        engine.configureProgram(new SingleSymbolProgramDecision(null, null, false, false, false, false));

        // 3. 模拟止盈平仓(+15 USDT)后进入 10 分钟冷却
        ObjectNode histResp = om.createObjectNode();
        histResp.put("code", "0");
        var closedPosition = histResp.putArray("data").addObject()
                .put("posSide", "long").put("instId", "BTC-USDT-SWAP").put("mgnMode", "isolated")
                .put("type", "2").put("closeTotalPos", lastOrder.get().get("sz").toString()).put("closeAvgPx", "80123").put("fee", "-0.10")
                .put("cTime", now.toEpochMilli())
                .put("realizedPnl", "15.0")
                .put("uTime", String.valueOf(Instant.now().toEpochMilli()));
        when(restClient.privateGet(startsWith("/api/v5/account/positions-history"))).thenReturn(histResp);

        when(protection.retire(agent, "BTC-USDT-SWAP")).thenReturn(
                SingleSymbolProtectionService.ExitResult.STRATEGY_EXIT,
                SingleSymbolProtectionService.ExitResult.EXTERNAL_OR_UNATTRIBUTED);
        AgentRunEntity closeRun = engine.processAgent(99L, false);
        assertNotNull(closeRun);
        assertEquals("CLOSED", closeRun.getDecision());
        assertEquals(agent.getLastRunAt().plusSeconds(600), agent.getNextTradeAt());
        assertTrue(agent.getLastSummary().contains("止盈冷却 10 分钟"));
        assertEquals(0, new BigDecimal("15").compareTo(agent.getCumulativeRealizedPnlUsdt()));
        assertEquals(0, new BigDecimal("65").compareTo(agent.currentEquityUsdt()));
        assertNull(engine.processAgent(99L, false));
        assertNull(engine.processAgent(99L, true));
        verify(gateway, times(1)).placeOrder(any(), any());

        // 冷却结束后自动开下一单。新仓必须读取同一交易环境的结算余额。
        var resumedLedger = mock(SingleSymbolTradeRecordRepository.class);
        when(resumedLedger.settledAgentNet("admin", 99L, "DEMO")).thenReturn(new BigDecimal("15"));
        engine.configureLedger(resumedLedger);
        agent.setNextTradeAt(Instant.now().minusSeconds(1));
        AgentRunEntity nextRun = engine.processAgent(99L, false);
        assertNotNull(nextRun);
        assertEquals("OPEN_LONG", nextRun.getDecision());
        verify(resumedLedger).settledAgentNet("admin", 99L, "DEMO");
        assertEquals(0, new BigDecimal("6.4").compareTo(agent.getActiveMarginUsdt()));
        verify(gateway, times(2)).placeOrder(any(), any());

        // Exchange-side manual exit with remaining equity: close the ledger, pause, and do not reopen.
        closedPosition.put("closeTotalPos", lastOrder.get().get("sz").toString())
                .put("uTime", Instant.now().toEpochMilli());
        AgentRunEntity external = engine.processAgent(99L, false);
        assertEquals("PAUSED_EXTERNAL_CLOSE", external.getDecision());
        assertEquals(TradingAgentStatus.PAUSED, agent.getStatus());
        assertNull(agent.getActivePositionSide());
        assertTrue(agent.currentEquityUsdt().signum() > 0);
        assertNull(engine.processAgent(99L, false));
        verify(gateway, times(2)).placeOrder(any(), any());

        // Resume deliberately to exercise a separate budget-exhaustion exit.
        when(resumedLedger.settledAgentNet("admin", 99L, "DEMO")).thenReturn(new BigDecimal("30"));
        agent.setStatus(TradingAgentStatus.RUNNING);
        agent.setNextTradeAt(Instant.now().minusSeconds(1));
        engine.processAgent(99L, true);
        // 4. 模拟亏损 -65 USDT → 净值归零 → 自动暂停不再开单
        ObjectNode lossResp = om.createObjectNode();
        lossResp.put("code", "0");
        lossResp.putArray("data").addObject()
                .put("posSide", "long").put("instId", "BTC-USDT-SWAP").put("mgnMode", "isolated")
                .put("type", "2").put("closeTotalPos", lastOrder.get().get("sz").toString()).put("closeAvgPx", "80123").put("fee", "-0.10")
                .put("cTime", now.toEpochMilli())
                .put("realizedPnl", "-80.0")
                .put("uTime", String.valueOf(Instant.now().toEpochMilli()));
        when(restClient.privateGet(startsWith("/api/v5/account/positions-history"))).thenReturn(lossResp);

        AgentRunEntity pauseRun = engine.processAgent(99L, false);
        assertNotNull(pauseRun);
        assertEquals("PAUSED_BUDGET_EXHAUSTED", pauseRun.getDecision());
        assertEquals(TradingAgentStatus.PAUSED, agent.getStatus());
        assertNull(agent.getActivePositionSide());
        verify(gateway, times(3)).placeOrder(any(), any());
        assertTrue(agent.currentEquityUsdt().signum() <= 0);
    }

    @Test
    void leverageTierDowngradeAndMaxMktSzCapAndDelistedAutoStop() {
        // 1. 固定降级阶梯验证: 100 -> 75 -> 50 -> 20 -> 10 -> 5 -> 3
        assertEquals(List.of(100, 75, 50, 20, 10, 5, 3),
                SingleSymbolRealtimeTradingEngine.buildLeverageCandidates(100, 100));
        assertEquals(List.of(50, 20, 10, 5, 3),
                SingleSymbolRealtimeTradingEngine.buildLeverageCandidates(100, 50));
        assertEquals(List.of(20, 10, 5, 3),
                SingleSymbolRealtimeTradingEngine.buildLeverageCandidates(100, 20));

        // 2. maxMktSz 封顶验证
        OkxInstrumentRules injRules = new OkxInstrumentRules(
                "INJ-USDT-SWAP", new BigDecimal("1"), "INJ",
                new BigDecimal("1"), new BigDecimal("1"), new BigDecimal("0.001"),
                50, new BigDecimal("5000"));
        assertEquals(0, new BigDecimal("5000").compareTo(injRules.capToMaxMarketSize(new BigDecimal("18000"))));
        assertEquals(0, new BigDecimal("1200").compareTo(injRules.capToMaxMarketSize(new BigDecimal("1200"))));

        // 3. 51087 下架合约识别
        assertTrue(SingleSymbolRealtimeTradingEngine.isPermanentSymbolUnavailableError(
                "OKX code=1, details=[sCode=51087, sMsg=Listing canceled for this crypto]"));
    }

    @Test
    void subCentPriceFormattingPreservesPrecision() {
        // PEPE 等极低单价币种不得截断为 0 / 0.00
        assertEquals("0.000003505", SingleSymbolAiAdvisor.fmtPrice(new BigDecimal("0.000003505")));
        assertEquals("0.0000000075", SingleSymbolAiAdvisor.fmtPrice(new BigDecimal("0.0000000075")));
        assertEquals("1.2815", SingleSymbolAiAdvisor.fmtPrice(new BigDecimal("1.281500")));
        assertEquals("67123.45", SingleSymbolAiAdvisor.fmtPrice(new BigDecimal("67123.4500")));

        assertEquals("0.000003505", SingleSymbolRealtimeTradingEngine.fmtPrice(new BigDecimal("0.000003505")));
        assertEquals("0.08523", SingleSymbolRealtimeTradingEngine.fmtPrice(new BigDecimal("0.085230")));
        assertEquals("1.2815", SingleSymbolRealtimeTradingEngine.fmtPrice(new BigDecimal("1.281500")));
        assertEquals("67123.45", SingleSymbolRealtimeTradingEngine.fmtPrice(new BigDecimal("67123.4500")));
    }

    @Test
    void macro3dContextAndRegimeClassificationDistinguishTrendingVsRanging() {
        Instant base = Instant.parse("2026-11-29T00:00:00Z");
        // 1. 72h 持续单边上涨（含低价币 PEPE 精度测试）
        List<ContractCandle> trend1h = new ArrayList<>();
        for (int i = 0; i < 72; i++) {
            BigDecimal open = new BigDecimal("0.00000300").add(new BigDecimal("0.00000001").multiply(BigDecimal.valueOf(i)));
            BigDecimal close = open.add(new BigDecimal("0.00000001"));
            trend1h.add(new ContractCandle(base.plusSeconds(i * 3600L), open, close.add(new BigDecimal("0.000000005")),
                    open.subtract(new BigDecimal("0.000000002")), close, new BigDecimal("1000")));
        }
        StringBuilder trendSb = new StringBuilder();
        SingleSymbolAiAdvisor.appendMacro3dContext(trendSb, new BigDecimal("0.00000372"), trend1h);
        String trendText = trendSb.toString();
        assertTrue(trendText.contains("近3日大周期背景(1H):"), trendText);
        assertTrue(trendText.contains("3日单边偏多"), trendText);
        assertTrue(trendText.contains("根4H K线"), trendText);
        assertTrue(trendText.contains("0.000003"), trendText);

        // 2. 72h 横盘箱体震荡
        List<ContractCandle> range1h = new ArrayList<>();
        for (int i = 0; i < 72; i++) {
            double p = 100.0 + (i % 2 == 0 ? 0.4 : -0.4);
            double prev = 100.0 + (i % 2 == 0 ? -0.4 : 0.4);
            range1h.add(new ContractCandle(base.plusSeconds(i * 3600L),
                    BigDecimal.valueOf(prev), BigDecimal.valueOf(Math.max(p, prev) + 0.1),
                    BigDecimal.valueOf(Math.min(p, prev) - 0.1), BigDecimal.valueOf(p), new BigDecimal("500")));
        }
        StringBuilder rangeSb = new StringBuilder();
        SingleSymbolAiAdvisor.appendMacro3dContext(rangeSb, new BigDecimal("100.0"), range1h);
        assertTrue(rangeSb.toString().contains("3日大箱体震荡"), rangeSb.toString());

        // 3. 5m 盘面状态判定：震荡市 vs 单边趋势
        List<double[]> choppy5m = new ArrayList<>();
        for (int i = 0; i < 20; i++) {
            double o = 100.0 + (i % 2 == 0 ? -0.3 : 0.3);
            double c = 100.0 + (i % 2 == 0 ? 0.3 : -0.3);
            choppy5m.add(new double[]{o, Math.max(o, c) + 0.1, Math.min(o, c) - 0.1, c, 100});
        }
        double erChop = SingleSymbolAiAdvisor.computeEfficiencyRatio(choppy5m, 12);
        double adxChop = SingleSymbolAiAdvisor.computeAdx(choppy5m, 14);
        int crossChop = SingleSymbolAiAdvisor.countEmaCrosses(choppy5m, 20, 12);
        String chopRegime = SingleSymbolAiAdvisor.classifyShortTermRegime(erChop, adxChop, crossChop);
        assertTrue(erChop < 0.30, "er=" + erChop);
        assertTrue(crossChop >= 3, "crosses=" + crossChop);
        assertTrue(chopRegime.contains("震荡市") && chopRegime.contains("高抛低吸"), chopRegime);

        List<double[]> strongTrend5m = new ArrayList<>();
        for (int i = 0; i < 20; i++) {
            double o = 100.0 + i * 0.5;
            double c = o + 0.5;
            strongTrend5m.add(new double[]{o, c + 0.1, o - 0.05, c, 200});
        }
        double erTrend = SingleSymbolAiAdvisor.computeEfficiencyRatio(strongTrend5m, 12);
        double adxTrend = SingleSymbolAiAdvisor.computeAdx(strongTrend5m, 14);
        int crossTrend = SingleSymbolAiAdvisor.countEmaCrosses(strongTrend5m, 20, 12);
        String trendRegime = SingleSymbolAiAdvisor.classifyShortTermRegime(erTrend, adxTrend, crossTrend);
        assertTrue(erTrend >= 0.50, "er=" + erTrend);
        assertTrue(trendRegime.contains("单边趋势") && trendRegime.contains("顺势跟随"), trendRegime);

        // 4. 震荡 vs 单边差异化 TP/SL 建议参数验证（防盈亏比倒挂：震荡 tp1R=1.00, tp1Pct=40%）
        String rangeMajorHint = SingleSymbolAiAdvisor.buildRegimeExitGuidance(
                SingleSymbolAiAdvisor.ShortTermRegime.RANGING, SymbolProfile.MAJOR);
        assertTrue(rangeMajorHint.contains("0.45%–0.65%") && rangeMajorHint.contains("tp1R≈1.00") && rangeMajorHint.contains("tp1Pct≈40%"),
                rangeMajorHint);
        String trendMajorHint = SingleSymbolAiAdvisor.buildRegimeExitGuidance(
                SingleSymbolAiAdvisor.ShortTermRegime.TRENDING, SymbolProfile.MAJOR);
        assertTrue(trendMajorHint.contains("0.60%–1.00%") && trendMajorHint.contains("tp3R≈3.20") && trendMajorHint.contains("tp1Pct≈35%"),
                trendMajorHint);
        String rangeMemeHint = SingleSymbolAiAdvisor.buildRegimeExitGuidance(
                SingleSymbolAiAdvisor.ShortTermRegime.RANGING, SymbolProfile.MEME);
        assertTrue(rangeMemeHint.contains("0.65%–0.95%") && rangeMemeHint.contains("tp1Pct≈40%"),
                rangeMemeHint);

        // 4b. 突破启动态（BREAKOUT）抢占滞后震荡标签验证
        List<double[]> breakout5m = new ArrayList<>();
        for (int i = 0; i < 10; i++) {
            double o = 1660.0 + (i % 2 == 0 ? -1.0 : 1.0);
            double c = 1660.0 + (i % 2 == 0 ? 1.0 : -1.0);
            breakout5m.add(new double[]{o, 1662.0, 1658.0, c, 100.0});
        }
        breakout5m.add(new double[]{1660.0, 1669.0, 1660.0, 1668.5, 240.0});
        breakout5m.add(new double[]{1668.5, 1676.0, 1668.0, 1675.5, 280.0});
        assertEquals("向上突破", SingleSymbolAiAdvisor.detectBreakoutDirection(new BigDecimal("1675.5"), breakout5m));
        assertEquals(SingleSymbolAiAdvisor.ShortTermRegime.BREAKOUT,
                SingleSymbolAiAdvisor.detectShortTermRegime(new BigDecimal("1675.5"), breakout5m));

        // 4c. 高杠杆（50x）止盈止损与提前保本微调验证
        String highLeverHint = SingleSymbolAiAdvisor.buildRegimeExitGuidance(
                SingleSymbolAiAdvisor.ShortTermRegime.TRENDING, SymbolProfile.MAJOR, 50);
        assertTrue(highLeverHint.contains("0.45%–0.65%") && highLeverHint.contains("杠杆50x") && highLeverHint.contains("tp1R≈0.65–0.75")
                && highLeverHint.contains("tp2R≈1.35–1.50") && highLeverHint.contains("tp3R≈2.10–2.40")
                && highLeverHint.contains("tp1Pct≈35%–40%") && highLeverHint.contains("tp2Pct≈30%–35%")
                && highLeverHint.contains("stage1LockR≈0.25–0.30") && highLeverHint.contains("stage2LockR≈0.90–1.00")
                && highLeverHint.contains("0.50R"), highLeverHint);
        var exitPolicy = new ExitPolicyResolver().resolve(null, "ETH-USDT-SWAP");
        assertEquals(0, new BigDecimal("0.50").compareTo(
                SingleSymbolLadderExecution.effectiveEarlyBreakEvenR(SymbolProfile.MAJOR, 50, exitPolicy)));
        assertEquals(0, new BigDecimal("0.80").compareTo(
                SingleSymbolLadderExecution.effectiveEarlyBreakEvenR(SymbolProfile.MAJOR, 20, exitPolicy)));
        assertEquals(0, new BigDecimal("0.85").compareTo(
                SingleSymbolLadderExecution.effectiveEarlyBreakEvenR(SymbolProfile.MEME, 20, exitPolicy)));

        // 4d. 近期实盘复盘上下文生成验证（12h内近6笔 + 同向3连亏警示）
        Instant reviewNow = Instant.parse("2026-12-03T03:00:00Z");
        List<SingleSymbolTradeRecordEntity> closed = new ArrayList<>();
        for (int i = 0; i < 3; i++) {
            SingleSymbolTradeRecordEntity r = new SingleSymbolTradeRecordEntity();
            r.setId(200L - i);
            r.setDirection("LONG");
            r.setEntryPrice(new BigDecimal("0.00000340"));
            r.setExitPrice(new BigDecimal("0.00000337"));
            r.setRealizedPnlUsdt(new BigDecimal("-200"));
            r.setProtectionStage(0);
            r.setOpenedAt(reviewNow.minusSeconds((i + 1) * 3600L));
            r.setClosedAt(reviewNow.minusSeconds(i * 3600L + 600L));
            r.recordSettlementReceipt(r.getClosedAt());
            closed.add(r);
        }
        String reviewText = SingleSymbolAiAdvisor.buildRecentTradeReview(closed, reviewNow);
        assertTrue(reviewText.contains("0胜3负") && reviewText.contains("连续3笔LONG亏损"), reviewText);

        // 5. 重启后 1m 仅 5 根时，通过 REST 回补 5m 即可立刻算出 15m/60m/5m 震荡状态
        List<ContractCandle> rest5m = new ArrayList<>();
        for (int i = 0; i < 24; i++) {
            double o = 2000.0 + (i % 2 == 0 ? -4.0 : 4.0);
            double c = 2000.0 + (i % 2 == 0 ? 4.0 : -4.0);
            rest5m.add(new ContractCandle(base.plusSeconds(i * 300L),
                    BigDecimal.valueOf(o), BigDecimal.valueOf(Math.max(o, c) + 1.0),
                    BigDecimal.valueOf(Math.min(o, c) - 1.0), BigDecimal.valueOf(c), new BigDecimal("50")));
        }
        List<MarketEvent.CandleEvent> only5Bars1m = new ArrayList<>();
        Instant tailStart = base.plusSeconds(24 * 300L);
        for (int i = 0; i < 5; i++) {
            only5Bars1m.add(new MarketEvent.CandleEvent("ETH-USDT-SWAP", "1m", tailStart.plusSeconds(i * 60L),
                    new BigDecimal("2000"), new BigDecimal("2002"), new BigDecimal("1999"),
                    new BigDecimal("2001"), new BigDecimal("10"), true,
                    tailStart.plusSeconds((i + 1) * 60L), tailStart.plusSeconds((i + 1) * 60L)));
        }
        List<double[]> merged = SingleSymbolAiAdvisor.merge5mBars(rest5m, only5Bars1m);
        assertEquals(25, merged.size());
        assertEquals(SingleSymbolAiAdvisor.ShortTermRegime.RANGING, SingleSymbolAiAdvisor.detectShortTermRegime(merged));
        StringBuilder mtf = new StringBuilder();
        SingleSymbolAiAdvisor.appendMultiTimeframeContext(mtf, new BigDecimal("2001"), only5Bars1m, merged);
        String mtfText = mtf.toString();
        assertTrue(mtfText.contains("15m涨跌="), mtfText);
        assertTrue(mtfText.contains("近60m区间="), mtfText);
        assertTrue(mtfText.contains("5m EMA20偏离="), mtfText);
        assertTrue(mtfText.contains("盘面状态判定(5m): 震荡市"), mtfText);

        // 6. 持仓趋势反转硬指标门控：多单需 5m EMA20 与 15m 双双转空才触发
        List<double[]> falling5m = new ArrayList<>();
        for (int i = 0; i < 12; i++) {
            double o = 2020.0 - i * 2.0;
            double c = o - 2.0;
            falling5m.add(new double[]{o, o + 0.5, c - 0.5, c, 100});
        }
        assertTrue(SingleSymbolAiAdvisor.hasReversalTrigger("long", new BigDecimal("1995"), List.of(), falling5m));
        assertTrue(!SingleSymbolAiAdvisor.hasReversalTrigger("short", new BigDecimal("1995"), List.of(), falling5m));
    }

    @Test
    void activePositionTimeStopAndRuleReversalCloseRespectStageAndThresholds() {
        TradingAgentRepository agentRepo = mock(TradingAgentRepository.class);
        AgentRunRepository runRepo = mock(AgentRunRepository.class);
        InMemoryMarketStateStore store = new InMemoryMarketStateStore();
        OkxOrderGateway gateway = mock(OkxOrderGateway.class);
        OkxInstrumentRulesProvider rulesProvider = mock(OkxInstrumentRulesProvider.class);
        OkxPositionModeProvider posModeProvider = mock(OkxPositionModeProvider.class);
        when(posModeProvider.positionMode()).thenReturn(OkxPositionMode.LONG_SHORT);
        PositionSnapshotService posService = mock(PositionSnapshotService.class);
        OkxRestClient restClient = mock(OkxRestClient.class);
        SingleSymbolProperties props = new SingleSymbolProperties();
        SingleSymbolAiAdvisor advisor = mock(SingleSymbolAiAdvisor.class);

        SingleSymbolRealtimeTradingEngine engine = new SingleSymbolRealtimeTradingEngine(
                agentRepo, runRepo, store, gateway, rulesProvider, posModeProvider,
                posService, restClient, props, null, new ObjectMapper(), null);
        engine.configureLedger(null);
        engine.configureSystemExit(mock(SingleSymbolProtectionLegRepository.class),
                new com.example.quant.config.TradingProperties(com.example.quant.config.TradingMode.DEMO, true, 60, false));
        var closeReceipt = new ObjectMapper().createObjectNode().put("code","0");
        var closeItem = closeReceipt.putArray("data").addObject().put("instId","ETH-USDT-SWAP").put("posSide","long");
        when(gateway.closePosition(any(), any())).thenAnswer(call -> {
            Map<String,String> request = call.getArgument(0);
            closeItem.put("clOrdId", request.get("clOrdId"));
            return closeReceipt.deepCopy();
        });

        Instant now = Instant.parse("2026-12-02T07:00:00Z");
        store.accept(new MarketEvent.TickEvent("ETH-USDT-SWAP", new BigDecimal("1992"),
                new BigDecimal("1991.5"), new BigDecimal("1992.5"), new BigDecimal("1000"), now, now));

        TradingAgentEntity agent = new TradingAgentEntity();
        agent.setId(33L);
        agent.setRunMode(TradingAgentRunMode.AUTO);
        agent.setUserName("admin");
        agent.setActiveSymbol("ETH-USDT-SWAP");
        agent.setActivePositionSide("long");
        agent.setStatus(TradingAgentStatus.RUNNING);

        // 1. stage >= 1 已锁利：即使持仓 120 分钟也不触发超时或反转平仓
        SingleSymbolTradeRecordEntity lockedTrade = new SingleSymbolTradeRecordEntity();
        lockedTrade.setId(101L);
        lockedTrade.setEntryPrice(new BigDecimal("2000"));
        lockedTrade.setInitialRisk(new BigDecimal("14")); // -8 / 14 = -0.57R
        lockedTrade.setSlPrice(new BigDecimal("1986"));
        lockedTrade.setTpPrice(new BigDecimal("2014"));
        lockedTrade.setProtectionStage(1);
        lockedTrade.setOpenedAt(now.minusSeconds(120 * 60L));
        engine.evaluateActivePositionExit(agent, lockedTrade, "ETH-USDT-SWAP", now);
        verifyNoInteractions(gateway, advisor);

        // 2. stage=0、持仓 25 分钟、浮亏 -0.57R 且 5m EMA20 与 15m 同时下行 → 触发趋势反转主动平仓
        SingleSymbolTradeRecordEntity reversalTrade = new SingleSymbolTradeRecordEntity();
        reversalTrade.setId(102L);
        reversalTrade.setEntryPrice(new BigDecimal("2000"));
        reversalTrade.setUserName(agent.getUserName());
        reversalTrade.setAgentId(agent.getId());
        reversalTrade.setSymbol(agent.getActiveSymbol());
        reversalTrade.setStatus("OPEN");
        reversalTrade.setDirection("LONG");
        reversalTrade.setInitialRisk(new BigDecimal("14"));
        reversalTrade.setSlPrice(new BigDecimal("1986"));
        reversalTrade.setTpPrice(new BigDecimal("2014"));
        reversalTrade.setProtectionStage(0);
        reversalTrade.setOpenedAt(now.minusSeconds(25 * 60L));
        engine.evaluateActivePositionExit(agent, reversalTrade, "ETH-USDT-SWAP", now);
        verifyNoInteractions(gateway, advisor);
        for (int i = 100; i >= 1; i--) {
            Instant time = now.minusSeconds(60L * i);
            var close = BigDecimal.valueOf(1992 + i);
            store.accept(new MarketEvent.CandleEvent("ETH-USDT-SWAP", "1m", time, close.add(BigDecimal.ONE),
                    close.add(BigDecimal.ONE), close, close, BigDecimal.ONE, true, time.plusSeconds(60), time.plusSeconds(60)));
            if (i == 2) {
                // 缺最后一分钟，不足 20 根完整 5m，不能用残缺的当前桶触发反转。
                engine.evaluateActivePositionExit(agent, reversalTrade, "ETH-USDT-SWAP", now);
                verifyNoInteractions(gateway, advisor);
            }
        }
        engine.evaluateActivePositionExit(agent, reversalTrade, "ETH-USDT-SWAP", now);
        engine.evaluateActivePositionExit(agent, reversalTrade, "ETH-USDT-SWAP", now.plusSeconds(1));
        assertTrue(agent.getLastSummary().contains("趋势反转平仓"));
        @SuppressWarnings("unchecked")
        ArgumentCaptor<Map<String, String>> closePayloadCaptor = ArgumentCaptor.forClass(Map.class);
        verify(gateway, times(1)).closePosition(closePayloadCaptor.capture(), any());
        assertTrue(closePayloadCaptor.getValue().get("clOrdId") != null
                && closePayloadCaptor.getValue().get("clOrdId").startsWith("CLOSE"));

        // 3. stage=0、主流币持仓 95 分钟、浮亏 -0.14R（不触发反转，触发 90 分钟超时平仓且零 AI 调用）
        store.accept(new MarketEvent.TickEvent("ETH-USDT-SWAP", new BigDecimal("1998"),
                new BigDecimal("1997.5"), new BigDecimal("1998.5"), new BigDecimal("1000"), now, now));
        SingleSymbolTradeRecordEntity staleTrade = new SingleSymbolTradeRecordEntity();
        staleTrade.setId(103L);
        staleTrade.setEntryPrice(new BigDecimal("2000"));
        staleTrade.setUserName(agent.getUserName());
        staleTrade.setAgentId(agent.getId());
        staleTrade.setSymbol(agent.getActiveSymbol());
        staleTrade.setStatus("OPEN");
        staleTrade.setDirection("LONG");
        staleTrade.setInitialRisk(new BigDecimal("14"));
        staleTrade.setSlPrice(new BigDecimal("1986"));
        staleTrade.setTpPrice(new BigDecimal("2014"));
        staleTrade.setProtectionStage(0);
        staleTrade.setOpenedAt(now.minusSeconds(95 * 60L));
        var badQuote = new ObjectMapper().createObjectNode().put("code","0");
        var row = badQuote.putArray("data").addObject().put("last","1992").put("instId","BTC-USDT-SWAP");
        when(restClient.publicGet("/api/v5/market/ticker?instId=ETH-USDT-SWAP")).thenReturn(badQuote);
        var disconnected = now.plusSeconds(360);
        row.put("ts",Instant.now().minusMillis(200).toEpochMilli());
        engine.evaluateActivePositionExit(agent, staleTrade, "ETH-USDT-SWAP", disconnected);
        row.put("instId","ETH-USDT-SWAP").put("ts",Instant.now().minusSeconds(360).toEpochMilli());
        engine.evaluateActivePositionExit(agent, staleTrade, "ETH-USDT-SWAP", disconnected);
        row.put("ts",Instant.now().plusSeconds(360).toEpochMilli());
        engine.evaluateActivePositionExit(agent, staleTrade, "ETH-USDT-SWAP", disconnected);
        row.remove("ts");
        engine.evaluateActivePositionExit(agent, staleTrade, "ETH-USDT-SWAP", disconnected);
        verify(gateway, times(1)).closePosition(any(), any());
        engine.evaluateActivePositionExit(agent, staleTrade, "ETH-USDT-SWAP", now);
        verify(gateway, times(2)).closePosition(any(), any());
        verifyNoInteractions(advisor);
    }
}
