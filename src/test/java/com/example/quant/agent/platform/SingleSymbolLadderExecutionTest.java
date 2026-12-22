package com.example.quant.agent.platform;

import com.example.quant.account.dto.PositionSummary;
import com.example.quant.okxtrade.*;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.math.BigDecimal;
import java.util.*;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class SingleSymbolLadderExecutionTest {
    private static final String SYMBOL = "X-USDT-SWAP";
    private final ObjectMapper json = new ObjectMapper();
    private final SingleSymbolTradeRecordRepository records = mock(SingleSymbolTradeRecordRepository.class);
    private final SingleSymbolProtectionLegRepository repository = mock(SingleSymbolProtectionLegRepository.class);
    private final SingleSymbolTradeRecordEntity trade = new SingleSymbolTradeRecordEntity();
    private final List<SingleSymbolProtectionLeg> legs = new ArrayList<>();
    private final Exchange exchange = new Exchange();
    private final ObjectNode entry = json.createObjectNode();
    private final OkxInstrumentRules rules = new OkxInstrumentRules(SYMBOL,n("1"),"X",n("1"),n("1"),n(".01"));
    private SingleSymbolLadderExecution service;

    @BeforeEach void setup() {
        trade.setId(321L);
        trade.setUserName("owner");
        trade.setOrderId("entry");
        trade.setDirection("LONG");
        trade.setSymbol(SYMBOL);
        trade.setInitialStopPrice(n("99"));
        trade.setSlPrice(n("99"));
        policy(3,"0.1");
        entry.put("instId",SYMBOL).put("clOrdId","SSentry").put("posSide","net").put("state","filled")
                .put("avgPx","100").put("accFillSz","100").put("fee","-5").put("feeCcy","USDT");
        when(repository.findByTradeIdOrderByGenerationAsc(321L)).thenAnswer(i -> new ArrayList<>(legs));
        when(repository.saveAndFlush(any())).thenAnswer(i -> {
            SingleSymbolProtectionLeg leg = i.getArgument(0);
            if (!legs.contains(leg)) legs.add(leg);
            return leg;
        });
        restart();
    }

    @Test void fullResidualTerminalAndStopWorkAlongsideTwoThirtyPercentPostOnlyMakers() {
        arm();
        assertThat(legs).extracting(l -> l.role).containsExactly("S","T","P","Q");
        assertThat(exchange.live("S").path("slTriggerPxType").asText()).isEqualTo("mark");
        assertThat(exchange.live("T").path("tpOrdPx").asText()).isEqualTo("-1");
        assertThat(leg("T").requestedSize).isEqualByComparingTo("100");
        assertThat(leg("P").requestedSize).isEqualByComparingTo("30");
        assertThat(leg("Q").requestedPrice).isEqualByComparingTo("102");
        assertThat(leg("Q").orderType).isEqualTo("post_only");
        assertThat(trade.getConfirmedStopSize()).isEqualByComparingTo("100");
    }

    @Test void markTouchRaisesStopWithNoMakerFillAndNeverLoosensAfterRestart() {
        arm();
        tick("100","101");
        assertThat(trade.getProtectionStage()).isEqualTo(1);
        assertThat(exchange.live("S").path("slTriggerPx").asText()).isEqualTo("100.12");
        restart();
        tick("100","102.5");
        assertThat(trade.getProtectionStage()).isEqualTo(2);
        assertThat(exchange.live("S").path("slTriggerPx").asText()).isEqualTo("101");
        tick("100","105");
        tick("100","101.1");
        assertThat(trade.getConfirmedStopPrice()).isEqualByComparingTo("101");
        assertThat(legs).hasSize(4);
    }

    @Test void locksAtFrozenStrategyMultiplesAcrossRestarts() throws Exception {
        var plan = (ObjectNode) json.readTree(trade.getExitPolicyJson());
        plan.put("stage1LockR", "0.45").put("stage2LockR", "1.4");
        trade.setExitPolicyJson(plan.toString());
        arm();
        tick("100","101");
        assertThat(new BigDecimal(exchange.live("S").path("slTriggerPx").asText())).isEqualByComparingTo("100.45");
        restart();
        tick("100","102.2");
        assertThat(new BigDecimal(exchange.live("S").path("slTriggerPx").asText())).isEqualByComparingTo("101.4");
    }

    @Test void partialMakerFillUsesActualPriceAndFeesAndResizesStopBeforeAnyTarget() {
        arm();
        exchange.fillMaker("P","10","101.1","-0.2","partially_filled");
        tick("90","100.5");
        // 10 * (101.10 - 100) - 0.20 - 0.50 = 10.30 net on the original 10,000 notional.
        assertThat(exchange.live("S").path("sz").asText()).isEqualTo("90");
        assertThat(exchange.live("S").path("slTriggerPx").asText()).isEqualTo("100.01");
        assertThat(exchange.live("T").path("sz").asText()).isEqualTo("100");
        tick("90","100.5");
        assertThat(exchange.live("T").path("sz").asText()).isEqualTo("90");
        assertThat(leg("P").averageFillPrice).isEqualByComparingTo("101.1");
        assertThat(leg("P").signedFeeUsdt).isEqualByComparingTo("-0.2");
        assertThat(leg("P").childOrderIds).isEqualTo(leg("P").exchangeOrderId);
        restart();
        tick("90","100.5");
        assertThat(legs).hasSize(4);
    }

    @Test void unauditedMakerFillStillResizesStopAndTerminalTargetUsingConfirmedQuantity() {
        arm();
        exchange.fillMaker("P","10","101.1","","partially_filled");
        tick("90","100.5");
        assertThat(exchange.live("S").path("sz").asText()).isEqualTo("90");
        assertThat(leg("P").confirmedFill).isEqualByComparingTo("10");
        assertThat(leg("P").signedFeeUsdt).isNull();
        tick("90","100.5");
        assertThat(exchange.live("T").path("sz").asText()).isEqualTo("90");
        tick("90","100.5");
        assertThat(trade.getProtectionStatus()).isEqualTo("EXIT_FILL_FACTS_PENDING");
        exchange.fillMaker("P","10","101.1","-0.2","partially_filled");
        tick("90","100.5");
        assertThat(exchange.live("S").path("slTriggerPx").asText()).isEqualTo("100.01");
    }

    @Test void lateStageOneReadbackExitsImmediatelyAndLeavesProtectionUntilMarketFill() {
        arm();
        exchange.fillMaker("P","10","101.1","-0.2","partially_filled");
        tick("90","99.90");
        assertThat(leg("E").orderType).isEqualTo("market");
        assertThat(leg("E").requestedSize).isEqualByComparingTo("90");
        assertThat(exchange.live("S").path("state").asText()).isEqualTo("live");
        assertThat(exchange.cancelled).isEmpty();
        restart();
        tick("90","100.2");
        assertThat(legs.stream().filter(l -> l.role.equals("E"))).hasSize(1);
        exchange.fillMaker("E","90","99.85","-4.5","filled");
        exchange.algos.put("foreign",json.createObjectNode().put("algoClOrdId","foreign").put("state","live"));
        assertThat(retire()).isEqualTo(SingleSymbolProtectionService.ExitResult.WAITING);
        assertThat(retire()).isEqualTo(SingleSymbolProtectionService.ExitResult.STRATEGY_EXIT);
        assertThat(exchange.cancelled).hasSize(4).doesNotContain("foreign");
        assertThat(trade.getConfirmedStopSize()).isNull();
    }

    @Test void initialStopBeforeAnyTargetClosesAllAndCancelsThreeUnusedTargets() {
        arm();
        fillTrigger("S","100","98.99");
        assertThat(retire()).isEqualTo(SingleSymbolProtectionService.ExitResult.WAITING);
        assertThat(retire()).isEqualTo(SingleSymbolProtectionService.ExitResult.STRATEGY_EXIT);
        assertThat(trade.getProtectionStage()).isZero();
        assertThat(leg("S").confirmedFill).isEqualByComparingTo("100");
        assertThat(exchange.cancelled).containsExactlyInAnyOrder(leg("P").clientId,leg("Q").clientId,leg("T").clientId);
    }

    @Test void thirdTargetCompletesTheLastFortyPercentAndRetiresOnlyTheRemainingStop() {
        arm();
        exchange.fillMaker("P","30","101","-0.5","filled");
        tick("70","101");
        tick("70","101");
        exchange.fillMaker("Q","30","102","-0.6","filled");
        tick("40","102");
        tick("40","102");
        assertThat(trade.getProtectionStage()).isEqualTo(2);
        assertThat(exchange.live("T").path("sz").asText()).isEqualTo("40");
        fillTrigger("T","40","102.99");
        assertThat(retire()).isEqualTo(SingleSymbolProtectionService.ExitResult.WAITING);
        assertThat(retire()).isEqualTo(SingleSymbolProtectionService.ExitResult.STRATEGY_EXIT);
        assertThat(exchange.cancelled).containsExactly(leg("S").clientId);
        assertThat(leg("T").confirmedFill).isEqualByComparingTo("40");
    }

    private void fillTrigger(String role,String size,String price) {
        exchange.live(role).put("state","effective").put("ordId","child");
        exchange.regular.put("child",json.createObjectNode().put("instId",SYMBOL).put("ordId","child")
                .put("posSide","net").put("side","sell").put("state","filled")
                .put("accFillSz",size).put("avgPx",price).put("fee","-1").put("feeCcy","USDT"));
    }

    @Test void thirdTargetPartialChildAtTerminalSweepsOnlyRemainingPosition() {
        arm();
        ObjectNode t = exchange.live("T");
        t.put("state","effective").put("ordId","child");
        exchange.regular.put("child",json.createObjectNode().put("instId",SYMBOL).put("ordId","child")
                .put("posSide","net").put("side","sell").put("state","partially_filled").put("accFillSz","60")
                .put("avgPx","103.01").put("fee","-2.5").put("feeCcy","USDT"));
        tick("40","102.8");
        assertThat(exchange.live("S").path("sz").asText()).isEqualTo("40");
        assertThat(legs).noneMatch(l -> l.role.equals("E"));
        exchange.regular.get("child").put("state","canceled");
        tick("40","102.8");
        assertThat(leg("T").confirmedFill).isEqualByComparingTo("60");
        assertThat(leg("T").childOrderIds).isEqualTo("child");
        assertThat(leg("E").requestedSize).isEqualByComparingTo("40");
    }

    @Test void terminalTriggerFailureWithNoChildStillClosesAfterMarkReversal() {
        arm();
        exchange.live("T").put("state","order_failed");
        tick("100","100.2");
        assertThat(leg("E").orderType).isEqualTo("market");
        assertThat(leg("E").requestedSize).isEqualByComparingTo("100");
        assertThat(leg("E").referencePrice).isEqualByComparingTo("103");
    }

    @Test void terminalMarkTouchBeforePlacementClosesEvenWhenThePollingSnapshotMissedIt() {
        tick("100","100"); // stop only
        var market = new com.example.quant.realtime.state.InMemoryMarketStateStore();
        var now = java.time.Instant.now();
        entry.put("fillTime",now.minusMillis(500).toEpochMilli());
        market.accept(new com.example.quant.realtime.event.MarketEvent.MarkEvent(SYMBOL,n("103.1"),now,now));
        service.markTouches = new SingleSymbolMarkTouches(mock(com.example.quant.crypto.OkxRestClient.class),market);
        tick("100","101.5");
        assertThat(leg("T").orderType).isEqualTo("market");
        assertThat(legs).extracting(l -> l.role).containsExactly("S","T");
    }

    @Test void exhaustedDeviationCapUsesOriginalMarkTriggerAndPersistsFallback() {
        policy(8,"0");
        arm();
        exchange.live("P").put("state","canceled");
        tick("100","100.5");
        assertThat(leg("P").generation).isEqualTo(2);
        assertThat(leg("P").orderType).isEqualTo("conditional");
        assertThat(leg("P").fallbackReason).isEqualTo("POST_ONLY_FALLBACK");
        assertThat(exchange.live("P").path("tpTriggerPx").asText()).isEqualTo("101");
        tick("100","100.5");
        assertThat(trade.getProtectionStatus()).isEqualTo("POST_ONLY_FALLBACK");
    }

    @Test void retryMovesOneTickThenFallsBackToMarketOnAlreadyCrossedMark() {
        policy(1,"1");
        arm();
        exchange.live("P").put("state","canceled");
        tick("100","100.5");
        assertThat(leg("P").requestedPrice).isEqualByComparingTo("101.01");
        exchange.live("P").put("state","canceled");
        tick("100","101.5"); // stop amendment first
        tick("100","101.5");
        assertThat(leg("P").orderType).isEqualTo("market");
        assertThat(leg("P").targetPrice).isEqualByComparingTo("101");
    }

    @Test void shortTinyPositionHasOnlyStopAndFinalTargetButStillLocksAtSkippedStages() {
        trade.setDirection("SHORT");
        trade.setInitialStopPrice(n("101")); trade.setSlPrice(n("101"));
        entry.put("accFillSz","2");
        for (int i=0;i<3;i++) tick("2","100");
        assertThat(legs).extracting(l -> l.role).containsExactly("S","T");
        assertThat(exchange.live("T").path("tpTriggerPx").asText()).isEqualTo("97");
        tick("2","99");
        assertThat(exchange.live("S").path("slTriggerPx").asText()).isEqualTo("99.88");
        tick("2","98");
        assertThat(exchange.live("S").path("slTriggerPx").asText()).isEqualTo("99");
    }

    @Test void unknownMakerAcknowledgementCannotLeadToAnotherPlacement() {
        tick("100","100");
        tick("100","100");
        exchange.loseAck = true;
        assertThatThrownBy(() -> tick("100","100")).hasMessage("lost ack");
        assertThat(leg("P").terminal).isFalse();
        restart();
        tick("100","100");
        assertThat(legs).extracting(l -> l.role).containsExactly("S","T","P","Q");
    }

    private void policy(int retries,String deviation) {
        trade.setExitPolicyJson(new ExitPolicy(n("1"),n("1"),n("2"),n("3"),n("30"),n("30"),n(".05"),
                n(".01"),n(".5"),3,retries,n(deviation),"POST_ONLY","POST_ONLY","MARK_MARKET","MARK_MARKET").toJson());
    }
    private void arm() { for (int i=0;i<5;i++) tick("100","100"); }
    private void restart() { service = new SingleSymbolLadderExecution(records,repository,exchange); }
    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.CsvSource({"50,100.44,100.45,100.60", "75,100.29,100.30,100.40"})
    void calibratedEarlyTriggerAndFirstTargetUseTheExchangeGrid(int leverage, String before, String trigger, String tp1) {
        var base = new ExitPolicyResolver().resolve(null, SYMBOL).withRiskPct(n("0.6"));
        trade.setInitialStopPrice(n("99.40"));
        trade.setSlPrice(n("99.40"));
        trade.setLeverage(leverage);
        trade.setExitPolicyJson(ExitPolicyResolver.calibrate(null, base, leverage).toJson());
        arm();
        assertThat(trade.getTpPrice()).isEqualByComparingTo(tp1);
        tick("100", before);
        assertThat(new BigDecimal(exchange.live("S").path("slTriggerPx").asText())).isEqualByComparingTo("99.40");
        tick("100", trigger);
        assertThat(new BigDecimal(exchange.live("S").path("slTriggerPx").asText())).isEqualByComparingTo("100.20");
        assertThat(trade.getProtectionStage()).isZero();
        tick("100", tp1);
        assertThat(trade.getProtectionStage()).isEqualTo(1);
    }

    @Test void exchangeStopAmendsToYellowLightAndNeverLoosensWhenWarningClears() {
        arm();
        tick("100", "99.8", n("99.45"));
        assertThat(exchange.live("S").path("slTriggerPx").asText()).isEqualTo("99.45");
        assertThat(trade.getInitialStopPrice()).isEqualByComparingTo("99");
        tick("100", "99.8");
        assertThat(trade.getConfirmedStopPrice()).isEqualByComparingTo("99.45");
        tick("100", "100.5", n("100.31"));
        assertThat(exchange.live("S").path("slTriggerPx").asText()).isEqualTo("100.31");
    }

    private void tick(String size,String mark) { tick(size, mark, null); }
    private void tick(String size,String mark, BigDecimal yellowStop) {
        var pos = new PositionSummary(SYMBOL,"net",size,n("100"),null,null,null,"isolated",null,null,null,null,
                "OKX_DEMO","MANAGED","",n(mark),null);
        service.reconcile(trade,pos,entry,rules,exchange.pending(), yellowStop);
    }
    private SingleSymbolProtectionService.ExitResult retire() {
        return service.retire(trade,entry,exchange.pending());
    }
    private SingleSymbolProtectionLeg leg(String role) {
        return legs.stream().filter(l -> l.role.equals(role)).reduce((a,b) -> b).orElseThrow();
    }
    private static BigDecimal n(String s) { return new BigDecimal(s); }

    private final class Exchange implements OkxOrderGateway {
        final Map<String,ObjectNode> algos = new HashMap<>(), regular = new HashMap<>();
        final Set<String> cancelled = new HashSet<>();
        boolean loseAck;
        ObjectNode live(String role) {
            var l = leg(role);
            return ("conditional".equals(l.orderType) ? algos : regular).get(l.clientId);
        }
        List<JsonNode> pending() {
            return algos.values().stream().filter(a -> a.path("state").asText().equals("live")).map(a -> (JsonNode)a).toList();
        }
        void fillMaker(String role,String size,String price,String fee,String state) {
            live(role).put("accFillSz",size).put("avgPx",price).put("fee",fee).put("feeCcy","USDT").put("state",state);
        }
        JsonNode wrap(Object v) { return json.valueToTree(Map.of("code","0","data",List.of(v))); }
        JsonNode ack() { return wrap(Map.of("sCode","0")); }
        @Override public JsonNode placeOrder(Map<String,Object> p) { throw new AssertionError("Missing owner context"); }
        @Override public JsonNode placeOrder(Map<String,Object> p, TradingOperationContext ctx) {
            assertThat(ctx.owner()).isEqualTo("owner");
            assertThat(p.get("reduceOnly")).isEqualTo("true");
            String id = p.get("clOrdId").toString();
            ObjectNode row = json.valueToTree(p);
            regular.put(id,row.put("ordId",id+"Id").put("state","live").put("accFillSz","0"));
            if (loseAck) { loseAck = false; throw new IllegalStateException("lost ack"); }
            return ack();
        }
        @Override public JsonNode closePosition(Map<String,String> p, TradingOperationContext context) {
            context.requireCurrent();
            String id = p.get("clOrdId");
            var order = json.createObjectNode().put("instId", SYMBOL).put("clOrdId", id)
                    .put("ordId", id + "Id").put("ordType", "market").put("side", "sell")
                    .put("posSide", "net").put("state", "live").put("accFillSz", "0");
            regular.put(id, order);
            return wrap(order);
        }
        @Override public JsonNode queryOrder(Map<String,String> p) {
            return wrap(regular.get(p.getOrDefault("clOrdId",p.get("ordId"))));
        }
        @Override public JsonNode placeAlgoOrder(Map<String,String> p, TradingOperationContext ctx) {
            String id = p.get("algoClOrdId");
            ObjectNode row = json.valueToTree(p);
            algos.put(id,row.put("algoId",id+"Id").put("state","live"));
            return ack();
        }
        @Override public JsonNode queryAlgoOrder(Map<String,String> p) {
            var order = algos.values().stream().filter(a -> a.path("algoId").asText().equals(p.get("algoId"))
                    || a.path("algoClOrdId").asText().equals(p.get("algoClOrdId"))).findFirst().orElseThrow();
            return wrap(order);
        }
        @Override public JsonNode amendAlgoOrder(Map<String,String> p, TradingOperationContext ctx) {
            var order = algos.values().stream().filter(a -> a.path("algoId").asText().equals(p.get("algoId"))).findFirst().orElseThrow();
            order.put("sz",p.get("newSz"));
            if (p.containsKey("newSlTriggerPx")) order.put("slTriggerPx",p.get("newSlTriggerPx"));
            return ack();
        }
        @Override public JsonNode cancelOrder(Map<String,String> p) {
            regular.get(p.get("clOrdId")).put("state","canceled");
            cancelled.add(p.get("clOrdId"));
            return ack();
        }
        @Override public JsonNode cancelAlgoOrder(Map<String,String> p) {
            var order = algos.values().stream().filter(a -> a.path("algoId").asText().equals(p.get("algoId"))).findFirst().orElseThrow();
            order.put("state","canceled"); cancelled.add(order.path("algoClOrdId").asText()); return ack();
        }
    }


    private TradingAgentEntity anActiveAgent() {
        trade.setStatus("OPEN");
        trade.setAgentId(4L);
        trade.setExchangeMode("DEMO");
        var agent = new TradingAgentEntity();
        agent.setRunMode(TradingAgentRunMode.AUTO);
        agent.setUserName(trade.getUserName());
        agent.setId(trade.getAgentId());
        agent.setActiveSymbol(SYMBOL);
        agent.setActivePositionSide("long");
        return agent;
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"claimExpired", "refused", "gatewayExpired", "limiterExpired"})
    void unexecutedDiscretionaryClaimsDoNotTriggerNextRoundMarketExitOrCancelMakers(String failure) {
        arm();
        var agent = anActiveAgent();
        var settings = new com.example.quant.config.TradingProperties(
                com.example.quant.config.TradingMode.DEMO, true, 60, false);
        if ("gatewayExpired".equals(failure) || "limiterExpired".equals(failure)) {
            var positions = mock(com.example.quant.account.PositionSnapshotService.class);
            var rest = mock(com.example.quant.crypto.OkxRestClient.class);
            var gateway = new OkxRestOrderGateway(rest, settings);
            var original = java.time.Instant.now().minusSeconds(4);
            var clock = new java.util.concurrent.atomic.AtomicReference<>(original.plusSeconds(4));
            when(positions.positions()).thenAnswer(call -> {
                if ("gatewayExpired".equals(failure)) clock.set(original.plusSeconds(6));
                return List.of(new PositionSummary(SYMBOL, "net", "100", n("100"), null, null, null,
                        "isolated", null, null, null, null, "OKX_DEMO", "MANAGED", "MATCHED"));
            });
            org.springframework.test.util.ReflectionTestUtils.setField(gateway, "exposureReductionGuard",
                    new ExposureReductionGuard(positions, settings));
            when(rest.privatePost(eq("/api/v5/trade/close-position"), any(), any(Runnable.class))).thenAnswer(call -> {
                clock.set(original.plusSeconds(6));
                call.<Runnable>getArgument(2).run();
                throw new AssertionError("expired close reached transport");
            });
            var exit = new SingleSymbolSystemExit(repository, gateway, settings.mode());
            assertThatThrownBy(() -> com.example.quant.auth.AuthUserContext.runAs("owner", () ->
                    exit.submit(agent, trade, OkxPositionMode.NET, n("99.2"), "TIME_STOP",
                            () -> com.example.quant.realtime.state.InMemoryMarketStateStore.freshPrice(
                                    original, clock.get()))))
                    .isInstanceOf(OrderNotSubmittedException.class).hasMessageContaining("STALE");
            verify(positions).positions();
            if ("limiterExpired".equals(failure)) {
                verify(rest).privatePost(eq("/api/v5/trade/close-position"), any(), any(Runnable.class));
                verifyNoMoreInteractions(rest);
            } else {
                verifyNoInteractions(rest);
            }
        } else {
            var gateway = mock(OkxOrderGateway.class);
            var exit = new SingleSymbolSystemExit(repository, gateway, settings.mode());
            if ("claimExpired".equals(failure)) {
                assertThat(exit.submit(agent, trade, OkxPositionMode.NET, n("99.2"), "TIME_STOP",
                        () -> legs.stream().noneMatch(l -> "E".equals(l.role)))).isFalse();
                verifyNoInteractions(gateway);
            } else {
                when(gateway.closePosition(any(), any())).thenReturn(exchange.wrap(Map.of("sCode", "51008")));
                assertThatThrownBy(() -> exit.submit(agent, trade, OkxPositionMode.NET, n("99.2"), "TIME_STOP"))
                        .isInstanceOf(OkxApiRejectedException.class);
            }
        }
        var abandoned = leg("E");
        assertThat(abandoned.terminal).isTrue();
        assertThat(abandoned.exchangeState).isEqualTo("rejected");
        assertThat(abandoned.confirmedFill).isZero();
        restart();
        for (int i = 0; i < 5; i++) tick("100", "100.5");
        assertThat(exchange.cancelled).isEmpty();
        assertThat(legs).filteredOn(l -> "E".equals(l.role)).containsExactly(abandoned);
        assertThat(exchange.live("S").path("state").asText()).isEqualTo("live");
        // A genuinely crossed hard stop must still close the current size immediately.
        tick("100", "98.50");
        assertThat(leg("E").clientId).startsWith("SP");
        assertThat(leg("E").requestedSize).isEqualByComparingTo("100");
        assertThat(leg("E").fallbackReason).isEqualTo("STOP_ALREADY_CROSSED");
        assertThat(exchange.cancelled).isEmpty();
    }

    @Test void rejectedHardExitStillReleasesReservedMakersAndRetriesTheResidual() {
        arm();
        var rejected = new SingleSymbolProtectionLeg(trade.getId(), "E", 1);
        rejected.market = true;
        rejected.orderType = "market";
        rejected.referencePrice = n("99");
        rejected.terminal = true;
        rejected.exchangeState = "rejected";
        rejected.fallbackReason = "STOP_ALREADY_CROSSED";
        legs.add(rejected);
        restart();
        for (int i = 0; i < 4; i++) tick("100", "100.5");
        assertThat(exchange.cancelled).containsExactlyInAnyOrder(leg("P").clientId, leg("Q").clientId);
        assertThat(leg("E").generation).isEqualTo(2);
        assertThat(leg("E").fallbackReason).isEqualTo("TERMINAL_EXIT_RESIDUAL");
        assertThat(leg("E").requestedSize).isEqualByComparingTo("100");
    }


    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"canceled", "mmp_canceled"})
    void canceledUnfilledSystemCloseRestoresProtectionAndRequiresANewSignal(String state) {
        arm();
        var agent = anActiveAgent();
        var feed = new com.example.quant.realtime.state.InMemoryMarketStateStore();
        var engine = new SingleSymbolRealtimeTradingEngine(mock(TradingAgentRepository.class),
                mock(AgentRunRepository.class), feed, exchange, symbol -> rules,
                () -> OkxPositionMode.NET, null, null, null, null, null, null);
        engine.configureSystemExit(repository, new com.example.quant.config.TradingProperties(
                com.example.quant.config.TradingMode.DEMO, true, 60, false));
        var now = java.time.Instant.now();
        trade.setOpenedAt(now.minusSeconds(120 * 60L));
        java.util.function.BiConsumer<Integer, String> evaluate = (seconds, px) -> {
            var time = now.plusSeconds(seconds);
            var price = n(px);
            feed.accept(new com.example.quant.realtime.event.MarketEvent.TickEvent(
                    SYMBOL, price, price, price, BigDecimal.ONE, time, time));
            engine.evaluateActivePositionExit(agent, trade, SYMBOL, time);
        };
        evaluate.accept(0, "99.2");
        var first = leg("E");
        assertThat(first.clientId).startsWith("CLOSE");
        assertThat(agent.getLastSummary()).contains("超时");
        tick("100", "100.1");
        assertThat(trade.getProtectionStatus()).isEqualTo("EXIT_EXECUTION_PENDING");
        exchange.live("E").put("state", state);
        if ("mmp_canceled".equals(state)) exchange.live("S").put("state", "canceled");
        restart();
        for (int i = 0; i < 4; i++) tick("100", "100.1");
        assertThat(first.terminal).isTrue();
        assertThat(first.confirmedFill).isZero();
        assertThat(first.exchangeState).isEqualTo(state);
        assertThat(legs).filteredOn(l -> "E".equals(l.role)).containsExactly(first);
        assertThat(trade.getProtectionStatus()).isEqualTo("PROTECTION_CONFIRMED");
        assertThat(exchange.live("S").path("state").asText()).isEqualTo("live");
        assertThat(exchange.live("S").path("sz").asText()).isEqualTo("100");
        assertThat(exchange.cancelled).isEmpty();
        evaluate.accept(1, "100.1");
        assertThat(legs).filteredOn(l -> "E".equals(l.role)).containsExactly(first);
        evaluate.accept(2, "99.2");
        assertThat(leg("E").clientId).startsWith("CLOSE").isNotEqualTo(first.clientId);
        assertThat(leg("E").generation).isEqualTo(2);
        assertThat(leg("E").fallbackReason).isEqualTo("TIME_STOP");
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.CsvSource({
            "canceled,10,90", "mmp_canceled,10,90", "canceled,0,100", "mmp_canceled,0,100"
    })
    void canceledPartialDiscretionaryAndZeroFillHardExitsStillCloseTheResidual(
            String state, String filled, String remaining) {
        arm();
        if ("0".equals(filled)) {
            tick("100", "98.50");
            assertThat(leg("E").clientId).startsWith("SP");
        } else {
            var agent = anActiveAgent();
            var exit = new SingleSymbolSystemExit(repository, exchange, com.example.quant.config.TradingMode.DEMO);
            assertThat(exit.submit(agent, trade, OkxPositionMode.NET, n("99.2"), "TIME_STOP")).isTrue();
            assertThat(leg("E").clientId).startsWith("CLOSE");
        }
        var original = leg("E");
        exchange.fillMaker("E", filled, "99.2", "-0.1", state);
        restart();
        tick(remaining, "100.1");
        assertThat(original.terminal).isTrue();
        assertThat(original.confirmedFill).isEqualByComparingTo(filled);
        assertThat(leg("E").clientId).startsWith("SP").isNotEqualTo(original.clientId);
        assertThat(leg("E").requestedSize).isEqualByComparingTo(remaining);
        assertThat(leg("E").fallbackReason).isEqualTo("TERMINAL_EXIT_RESIDUAL");
    }


    @Test void canceledCloseDoesNotMisattributeAnExternalSettlementToTheStrategy() {
        arm();
        var agent = anActiveAgent();
        agent.setMode(TradingAgentMode.SINGLE_SYMBOL);
        agent.setStatus(TradingAgentStatus.RUNNING);
        agent.setActiveOrderId(trade.getOrderId());
        agent.setActiveContractSize(n("100"));
        trade.setFeeUsdt(n("5"));
        var now = java.time.Instant.now();
        trade.setOpenedAt(now.minusSeconds(120 * 60L));
        var feed = new com.example.quant.realtime.state.InMemoryMarketStateStore();
        var rest = mock(com.example.quant.crypto.OkxRestClient.class);
        var agents = mock(TradingAgentRepository.class);
        var runs = mock(AgentRunRepository.class);
        var protection = mock(SingleSymbolProtectionService.class);
        var engine = new SingleSymbolRealtimeTradingEngine(agents, runs, feed, exchange, symbol -> rules,
                () -> OkxPositionMode.NET, mock(com.example.quant.account.PositionSnapshotService.class),
                rest, null, null, json, null);
        var mode = com.example.quant.config.TradingMode.DEMO;
        engine.configureSystemExit(repository, new com.example.quant.config.TradingProperties(mode, true, 60, false));
        engine.configureLedger(records);
        engine.configureProtection(protection, null, null);
        when(rest.tradingMode()).thenReturn(mode);
        when(agents.findById(agent.getId())).thenReturn(Optional.of(agent));
        when(runs.save(any())).thenAnswer(call -> call.getArgument(0));
        when(records.findFirstByAgentIdAndStatusOrderByOpenedAtDesc(agent.getId(), "OPEN"))
                .thenReturn(Optional.of(trade));
        when(protection.retire(agent, SYMBOL)).thenAnswer(call -> retire());
        long opened = trade.getOpenedAt().toEpochMilli();
        exchange.regular.put("entry", entry.put("ordId", "entry").put("side", "buy")
                .put("cTime", opened).put("fillTime", opened));
        when(rest.privateGet(startsWith("/api/v5/account/positions-history"))).thenReturn(exchange.wrap(Map.of(
                "instId", SYMBOL, "posSide", "long", "mgnMode", "isolated", "type", "2", "closeTotalPos", "100",
                "closeAvgPx", "100.1", "realizedPnl", "1", "fee", "-5", "cTime", opened, "uTime", now.toEpochMilli())));
        feed.accept(new com.example.quant.realtime.event.MarketEvent.TickEvent(
                SYMBOL, n("99.2"), n("99.2"), n("99.2"), BigDecimal.ONE, now, now));
        engine.evaluateActivePositionExit(agent, trade, SYMBOL, now);
        assertThat(agent.getLastSummary()).contains("超时");
        exchange.live("E").put("state", "canceled");
        // Flat immediately after a manual close: no interim open-position evaluation to clear the mark.
        assertThat(engine.processAgent(agent.getId(), false)).isNull();
        assertThat(leg("E").terminal).isTrue();
        var closed = engine.processAgent(agent.getId(), false);
        assertThat(closed.getDecision()).isEqualTo("PAUSED_EXTERNAL_CLOSE");
        assertThat(agent.getStatus()).isEqualTo(TradingAgentStatus.PAUSED);
        assertThat(agent.getLastSummary()).doesNotContain("超时").contains("手动");
        assertThat(trade.getStatus()).isEqualTo("CLOSED");
    }
}
