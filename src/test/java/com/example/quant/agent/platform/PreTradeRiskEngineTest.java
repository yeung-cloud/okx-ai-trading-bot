package com.example.quant.agent.platform;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.example.quant.account.AccountSnapshotService;
import com.example.quant.account.PositionSnapshotService;
import com.example.quant.auth.AuthUserContext;
import com.example.quant.config.AccountRiskProperties;
import com.example.quant.config.AgentProperties;
import com.example.quant.config.ContractProperties;
import com.example.quant.config.SingleSymbolProperties;
import com.example.quant.config.TradingMode;
import com.example.quant.ledger.LedgerPnlService;
import com.example.quant.okxtrade.OkxInstrumentRules;
import com.example.quant.order.OrderStatus;
import com.example.quant.order.PendingOrder;
import com.example.quant.order.PendingOrderEntity;
import com.example.quant.order.PendingOrderRepository;
import com.example.quant.risk.AccountRiskGuardService;
import com.example.quant.tradeplan.CanonicalExecutablePlan;
import com.example.quant.tradeplan.TradePlanType;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class PreTradeRiskEngineTest {
    private static final String SYMBOL = "BTC-USDT-SWAP";
    private final AccountSnapshotService accounts = mock(AccountSnapshotService.class);
    private final PendingOrderRepository orders = mock(PendingOrderRepository.class);
    private final TradingAgentRepository agents = mock(TradingAgentRepository.class);
    private final SingleSymbolTradeRecordRepository trades = mock(SingleSymbolTradeRecordRepository.class);
    private final LedgerPnlService ledger = mock(LedgerPnlService.class);
    private final AccountRiskProperties caps = new AccountRiskProperties();
    private final ObjectMapper mapper = new ObjectMapper();
    private final Map<String, Object> payload = new HashMap<>();
    private PreTradeRiskEngine risk;
    private final AccountDayRisk dayRisk = mock(AccountDayRisk.class);

    @BeforeEach
    void setup() {
        var positions = mock(PositionSnapshotService.class);

        var limits = mock(ContractProperties.class);
        var properties = new SingleSymbolProperties();
        properties.setEnabled(true);
        when(limits.maxSingleLossRate()).thenReturn(new BigDecimal("0.01"));
        when(limits.maxDailyLossRate()).thenReturn(new BigDecimal("0.03"));
        when(accounts.verifiedEquity()).thenReturn(new BigDecimal("1000"));
        when(positions.verifiedRiskPositions()).thenReturn(List.of());
        when(ledger.summary("alice")).thenReturn(new LedgerPnlService.Summary(null, null, null, null,
                BigDecimal.ZERO, "EXCHANGE_RECENT_LEDGER"));
        daily("0", "0");
        risk = new PreTradeRiskEngine(new AccountRiskGuardService(caps, null, null), accounts, positions,
                ledger, dayRisk, orders, agents, trades, symbol -> new OkxInstrumentRules(symbol,
                new BigDecimal("0.01"), "BTC", BigDecimal.ONE, BigDecimal.ONE, new BigDecimal("0.1")),
                properties, limits, new AgentProperties(), mapper);
        payload.putAll(Map.of("clOrdId", "entry1", "instId", SYMBOL, "side", "buy", "tdMode", "isolated",
                "ordType", "market", "sz", "1", "attachAlgoOrds", List.of(Map.of(
                        "slTriggerPx", "79200", "slTriggerPxType", "mark", "slOrdPx", "-1"))));
    }

    private void verifyEntry() {
        AuthUserContext.runAs("alice", () -> risk.verify(payload, TradingMode.DEMO));
    }

    private TradingAgentEntity fixed(long timestamp) throws Exception {
        var agent = new TradingAgentEntity();
        agent.setId(1L);
        agent.setUserName("alice");
        agent.setActiveSymbol(SYMBOL);
        agent.setMode(TradingAgentMode.SINGLE_SYMBOL);
        agent.setRunMode(TradingAgentRunMode.AUTO);
        agent.setStatus(TradingAgentStatus.RUNNING);
        agent.setAllocatedBudgetUsdt(new BigDecimal("1000"));
        var policy = new ExitPolicyResolver().resolve(agent, SYMBOL);
        var intent = new SingleSymbolLiveEntry.Intent("entry1", SYMBOL, "long", 10, BigDecimal.ONE,
                new BigDecimal("80000"), new BigDecimal("82000"), new BigDecimal("79200"), "model", "reason",
                null, policy.toJson(), "DEMO", timestamp, timestamp, null);
        agent.setPendingEntryJson(mapper.writeValueAsString(intent));
        when(agents.findByUserNameOrderByUpdatedAtDesc("alice")).thenReturn(List.of(agent));
        return agent;
    }

    @Test
    void fixedIntentRechecksBothEquitiesAndRejectsChangedOrExpiredOrders() throws Exception {
        assertThatThrownBy(this::verifyEntry).hasMessage("ENTRY_INTENT_MISSING");
        var agent = fixed(System.currentTimeMillis());
        verifyEntry();
        agent.setCumulativeRealizedPnlUsdt(new BigDecimal("-200"));
        when(trades.settledAgentNet("alice", 1L, "DEMO")).thenReturn(new BigDecimal("-200"));
        assertThatThrownBy(this::verifyEntry).hasMessage("ENTRY_SINGLE_LOSS_LIMIT");
        agent.setCumulativeRealizedPnlUsdt(new BigDecimal("300"));
        assertThatThrownBy(this::verifyEntry).hasMessage("ENTRY_SINGLE_LOSS_LIMIT");
        agent.setCumulativeRealizedPnlUsdt(BigDecimal.ZERO);
        when(trades.settledAgentNet("alice", 1L, "DEMO")).thenReturn(BigDecimal.ZERO);
        when(accounts.verifiedEquity()).thenReturn(new BigDecimal("800"));
        assertThatThrownBy(this::verifyEntry).hasMessage("ENTRY_SINGLE_LOSS_LIMIT");
        when(accounts.verifiedEquity()).thenReturn(new BigDecimal("1000"));
        fixed(1);
        assertThatThrownBy(this::verifyEntry).hasMessageContaining("ENTRY_BOOK_STALE");
        payload.put("sz", "2");
        assertThatThrownBy(this::verifyEntry).hasMessage("ENTRY_PAYLOAD_MISMATCH");
    }

    @Test
    void projectedLossMustFitBothDayLimits() throws Exception {
        var agent = fixed(System.currentTimeMillis());
        agent.setMaxDailyLossPct(new BigDecimal("0.5"));
        assertThatThrownBy(this::verifyEntry).hasMessage("AGENT_DAILY_LOSS_LIMIT");
        agent.setMaxDailyLossPct(new BigDecimal("4"));
        when(ledger.summary("alice")).thenReturn(new LedgerPnlService.Summary(null, null, null, null,
                new BigDecimal("-25"), "EXCHANGE_RECENT_LEDGER"));
        daily("-25", "0");
        assertThatThrownBy(this::verifyEntry).hasMessage("ENTRY_DAILY_LOSS_LIMIT");
    }

    @Test
    void ordinaryEntryRequiresMatchingSubmittingOrderAndVerifiedLedger() {
        var row = mock(PendingOrderEntity.class);
        var order = mock(PendingOrder.class);
        when(orders.findByUserNameAndStatusIn(eq("alice"), anyCollection())).thenReturn(List.of(row));
        when(row.toDomain()).thenReturn(order);
        when(row.getExchangeMode()).thenReturn("DEMO");
        when(order.id()).thenReturn(UUID.randomUUID());
        when(order.status()).thenReturn(OrderStatus.UNKNOWN_SUBMIT_STATUS);
        assertThatThrownBy(this::verifyEntry).hasMessage("ACCOUNT_ENTRY_UNRESOLVED");
        when(order.status()).thenReturn(OrderStatus.SUBMITTING);
        when(order.userConfirmed()).thenReturn(true);
        when(order.instId()).thenReturn(SYMBOL);
        when(order.clientOrderId()).thenReturn("entry1");
        when(order.side()).thenReturn("buy");
        when(order.orderType()).thenReturn("MARKET");
        when(order.tdMode()).thenReturn("isolated");
        when(order.expireAt()).thenReturn(Instant.now().plusSeconds(60));
        when(order.executableContractQuantity()).thenReturn(BigDecimal.ONE);
        var price = new BigDecimal("80000");
        var stop = new BigDecimal("79200");
        when(order.canonicalExecutablePlan()).thenReturn(new CanonicalExecutablePlan(
                UUID.randomUUID(), SYMBOL, TradePlanType.OPEN_LONG, "v1", "v1",
                new CanonicalExecutablePlan.Entry(new BigDecimal("0.01"), BigDecimal.ONE, price),
                new CanonicalExecutablePlan.StopLoss(stop, stop, "mark", "tick"), List.of(),
                new CanonicalExecutablePlan.Risk(BigDecimal.TEN, new BigDecimal("8"), price,
                        new BigDecimal("9"), BigDecimal.ONE, Instant.now()), null,
                CanonicalExecutablePlan.CompilationStatus.ACCEPTED, List.of()));
        verifyEntry();
        caps.setAccountMaxGrossExposureUsdt(new BigDecimal("799"));
        assertThatThrownBy(this::verifyEntry).hasMessage("ACCOUNT_GROSS_EXPOSURE_EXCEEDED");
        when(ledger.summary("alice")).thenReturn(null);
        assertThatThrownBy(this::verifyEntry).hasMessage("DAILY_LEDGER_SYNC_REQUIRED");
        payload.remove("attachAlgoOrds");
        assertThatThrownBy(this::verifyEntry).hasMessage("ENTRY_STOP_MISMATCH");
    }

    private void daily(String net, String reserved) {
        when(dayRisk.read(eq("alice"), eq("DEMO"), org.mockito.ArgumentMatchers.any(),
                org.mockito.ArgumentMatchers.nullable(String.class))).thenReturn(
                new AccountDayRisk.Snapshot(new BigDecimal(net), Map.of("ETH-USDT-SWAP", new BigDecimal(reserved))));
    }

    @Test
    void includesOutstandingRiskFromOtherPathAndKeepsAffordableEntry() throws Exception {
        fixed(System.currentTimeMillis()).setMaxDailyLossPct(new BigDecimal("4"));
        daily("-15", "9");
        assertThatThrownBy(this::verifyEntry).hasMessage("ENTRY_DAILY_LOSS_LIMIT");
        daily("-15", "4");
        verifyEntry();
    }

    @Test
    void openStopAndFloatingLossUseLargerExposureOncePerSymbol() {
        var snapshot = new AccountDayRisk.Snapshot(new BigDecimal("-15"), Map.of(SYMBOL, new BigDecimal("9")));
        org.assertj.core.api.Assertions.assertThat(snapshot.lossWithPositions(Map.of(SYMBOL, new BigDecimal("4"))))
                .isEqualByComparingTo("24");
        org.assertj.core.api.Assertions.assertThat(snapshot.lossWithPositions(Map.of(SYMBOL, new BigDecimal("12"))))
                .isEqualByComparingTo("27");
        org.assertj.core.api.Assertions.assertThat(snapshot.reserved()).isEqualByComparingTo("9");
    }

    @Test
    void partialFillKeepsWorkingRemainderUntilCancellationAndExcludesCurrentClaim() {
        var fills = mock(com.example.quant.ledger.TradeFillRepository.class);
        var claims = mock(com.example.quant.risk.DailyRiskEntryClaimRepository.class);
        var exchange = mock(com.example.quant.agent.execution.TradeOrderRepository.class);
        var view = new AccountDayRisk(fills, mock(com.example.quant.ledger.AccountBillRepository.class),
                mock(com.example.quant.account.ClosePositionRecordRepository.class), trades, claims, orders,
                mock(SingleSymbolExecutionFillRepository.class), symbol -> null, exchange);
        var row = mock(PendingOrderEntity.class);
        var order = mock(PendingOrder.class);
        when(row.getId()).thenReturn("pending");
        when(row.getUserName()).thenReturn("alice");
        when(row.getInstId()).thenReturn(SYMBOL);
        when(row.getStatus()).thenReturn("PROTECTION_SUBMITTED");
        when(row.getExchangeMode()).thenReturn("DEMO");
        when(row.toDomain()).thenReturn(order);
        when(order.side()).thenReturn("buy");
        when(order.externalOrderId()).thenReturn("entry");
        when(order.executableContractQuantity()).thenReturn(BigDecimal.TEN);
        when(orders.findByUserNameAndExchangeModeInAndStatusNotIn(eq("alice"), anyCollection(), anyCollection()))
                .thenReturn(List.of(row));
        var claim = new com.example.quant.risk.DailyRiskEntryClaimEntity();
        claim.setEntryKey("pending");
        claim.setExchangeMode("DEMO");
        claim.setReservedLossUsdt(new BigDecimal("9"));
        when(claims.findByUserNameAndExchangeModeInAndOutcomeRecordedFalse(eq("alice"), anyCollection()))
                .thenReturn(List.of(claim));
        var fill = new com.example.quant.ledger.TradeFillEntity();
        fill.setTradeId("t");
        fill.setInstId(SYMBOL);
        fill.setOrdId("entry");
        fill.setPendingOrderId("pending");
        fill.setSide("buy");
        fill.setFillSize(new BigDecimal("2"));
        fill.setFillTime(Instant.parse("2026-11-01T00:00:00Z"));
        fill.setFeeCurrency("USDT");
        fill.setFee(BigDecimal.ZERO);
        fill.setFillPnl(BigDecimal.ZERO);
        when(fills.findByUserNameAndExchangeMode("alice", "DEMO")).thenReturn(List.of(fill));
        var day = java.time.LocalDate.of(2026, 11, 1);
        org.assertj.core.api.Assertions.assertThat(view.read("alice", "DEMO", day, null).reserved())
                .isEqualByComparingTo("9");
        org.assertj.core.api.Assertions.assertThat(view.read("alice", "DEMO", day, "pending").reserved()).isZero();
        var cancelled = new com.example.quant.agent.execution.TradeOrderEntity();
        cancelled.setPendingOrderId("pending");
        cancelled.setStatus("PARTIALLY_FILLED_CANCELED");
        cancelled.setFilledSize(new BigDecimal("2"));
        when(exchange.findFirstByUserNameAndOkxOrdIdAndExchangeMode("alice", "entry", "DEMO"))
                .thenReturn(java.util.Optional.of(cancelled));
        org.assertj.core.api.Assertions.assertThat(view.read("alice", "DEMO", day, null).reserved())
                .isEqualByComparingTo("1.8");
    }
}
