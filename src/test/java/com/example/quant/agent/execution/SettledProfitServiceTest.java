package com.example.quant.agent.execution;

import com.example.quant.account.ClosePositionRecordEntity;
import com.example.quant.account.ClosePositionRecordRepository;
import com.example.quant.agent.platform.SingleSymbolTradeRecordEntity;
import com.example.quant.agent.platform.SingleSymbolTradeRecordRepository;
import com.example.quant.auth.AuthUserContext;
import com.example.quant.ledger.TradeFillEntity;
import com.example.quant.ledger.TradeFillRepository;
import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.web.server.ResponseStatusException;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@DataJpaTest(showSql = false, properties = "spring.datasource.url=jdbc:h2:mem:settled_profit;MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1")
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@ActiveProfiles("test")
class SettledProfitServiceTest {
    @Autowired SingleSymbolTradeRecordRepository fixed;
    @Autowired ClosePositionRecordRepository closes;
    @Autowired TradeFillRepository fills;

    private static final String SYMBOL = "BTC-USDT-SWAP";
    private static final Instant BEFORE = Instant.parse("2026-10-31T15:59:59Z");
    private static final Instant AFTER = BEFORE.plusSeconds(1);

    @Test
    void aggregatesFullOwnedExchangeHistoryByShanghaiSettlementDateAfterAgentDeletion() {
        var service = new SettledProfitService(fixed, closes, fills);
        for (int i = 0; i <= 500; i++) fixed("alice", "order-" + i, BEFORE);
        fixed("alice", "PAPER-9", AFTER);
        fixed("bob", "order-501", BEFORE);
        var manualFixed = receipt("alice", null, "exit-fixed", AFTER);
        manualFixed.setSingleSymbolAgentId(100L);
        closes.save(manualFixed);

        // An adopted manual exit can occur on the next Shanghai day; its anonymous fill, duplicate
        // receipt, and fixed-symbol round trip must each contribute only once.
        closes.save(receipt("alice", null, "exit-scan", BEFORE));
        closes.save(receipt("alice", "p1", "exit-scan", BEFORE));
        fills.save(fill("p1", "entry-scan", "e1", "buy", "0", "-0.2", BEFORE));
        fills.save(fill(null, "exit-scan", "e2", "sell", "-10", "-0.1", AFTER));
        closes.save(receipt("alice", "overlap", "exit-copy", BEFORE));
        fills.save(fill("overlap", "order-500", "f1", "buy", "0", "-0.1", BEFORE));
        fills.save(fill("overlap", "exit-copy", "f2", "sell", "1", "-0.1", AFTER));

        var unknownFunding = receipt("alice", "unknown-funding", "exit-pending", AFTER);
        unknownFunding.setFundingFee(null);
        closes.save(unknownFunding);
        closes.save(receipt("alice", null, "external", BEFORE));

        var result = AuthUserContext.callAs("alice", service::summary);
        assertThat(result.dailyNetUsdt()).hasSize(2);
        assertThat(result.dailyNetUsdt().get(LocalDate.of(2026, 10, 31))).isEqualByComparingTo("501");
        assertThat(result.dailyNetUsdt().get(LocalDate.of(2026, 11, 1))).isEqualByComparingTo("-10.8");
        assertThat(result.totalNetUsdt()).isEqualByComparingTo("490.2");
        assertThat(result.awaitingSettlement()).isEqualTo(1);
        assertThat(AuthUserContext.callAs("bob", service::summary).totalNetUsdt()).isEqualByComparingTo("1");
    }

    @Test
    void emptyAndZeroProfitAreDistinctFromAnUnauthenticatedRequest() {
        var service = new SettledProfitService(fixed, closes, fills);
        assertThatThrownBy(service::summary).isInstanceOf(ResponseStatusException.class);
        assertThat(AuthUserContext.callAs("new-owner", service::summary).totalNetUsdt()).isZero();
        fixed("today-owner", "today-order", Instant.now());
        assertThat(AuthUserContext.callAs("today-owner", service::summary).todayNetUsdt()).isEqualByComparingTo("1");
    }

    private void fixed(String owner, String order, Instant time) {
        var trade = new SingleSymbolTradeRecordEntity();
        trade.setAgentId(100L); // History has no dependency on an extant agent.
        trade.setUserName(owner);
        trade.setExchangeMode("UNKNOWN");
        trade.setSymbol(SYMBOL);
        trade.setOrderId(order);
        trade.setDirection("LONG");
        trade.setStatus("CLOSED");
        trade.setOpenedAt(time.minusSeconds(60));
        trade.setClosedAt(time);
        trade.setContractSize(BigDecimal.ONE);
        trade.setEntryPrice(BigDecimal.TEN);
        trade.setMarginUsdt(BigDecimal.ONE);
        trade.setRealizedPnlUsdt(BigDecimal.ONE);
        fixed.save(trade);
    }

    private static ClosePositionRecordEntity receipt(String owner, String pending, String order, Instant time) {
        var receipt = new ClosePositionRecordEntity();
        receipt.setUserName(owner);
        receipt.setInstId(SYMBOL);
        receipt.setPendingOrderId(pending);
        receipt.setCloseOrderId(order);
        receipt.setFundingFee(new BigDecimal("-0.5"));
        receipt.setSize(BigDecimal.ONE);
        receipt.setStatus("CLOSED");
        receipt.setPnlCompleteness("COMPLETE");
        receipt.setSource("MANUAL");
        receipt.setCreatedAt(time);
        receipt.setUpdatedAt(time);
        return receipt;
    }

    private static TradeFillEntity fill(String pending, String order, String tradeId, String side,
                                        String gross, String fee, Instant time) {
        var fill = new TradeFillEntity();
        fill.setUserName("alice");
        fill.setInstId(SYMBOL);
        fill.setPendingOrderId(pending);
        fill.setOrdId(order);
        fill.setTradeId(tradeId);
        fill.setSide(side);
        fill.setFeeCurrency("USDT");
        fill.setFillTime(time);
        fill.setFillSize(BigDecimal.ONE);
        fill.setFillPnl(new BigDecimal(gross));
        fill.setFee(new BigDecimal(fee));
        return fill;
    }

    @Test
    void sameExchangeIdIsIndependentAndLegacyFundingDoesNotPoisonAnotherDay() {
        var other = fill("p2", "order", "same", "sell", "-50", "0", AFTER);
        other.setExchangeMode("LIVE");
        fills.save(other);
        var partial = fill("p1", "order", "same", "sell", "-18", "0", AFTER);
        partial.setExchangeMode("DEMO");
        fills.saveAndFlush(partial);
        var previous = receipt("alice", "old", "old-exit", BEFORE);
        previous.setFundingFee(null);
        closes.save(previous);
        var trade = new SingleSymbolTradeRecordEntity();
        trade.setUserName("alice");
        trade.setSymbol(SYMBOL);
        trade.setOrderId("fixed");
        trade.setExchangeMode("DEMO");
        trade.setStatus("CLOSED");
        trade.setOpenedAt(AFTER);
        trade.setClosedAt(AFTER);
        trade.setRealizedPnlUsdt(new BigDecimal("-15"));
        var day = LocalDate.of(2026, 11, 1);
        var risk = new com.example.quant.agent.platform.AccountDayRisk(fills, bills, closes, fixed, claims, orders,
                executions, symbol -> null, exchangeOrders);
        var snapshot = risk.read("alice", "DEMO", day, null);
        assertThat(snapshot.realized()).isEqualByComparingTo("-18");
        trade.setDirection("LONG");
        trade.setAgentId(101L);
        trade.setContractSize(BigDecimal.ONE);
        trade.setEntryPrice(BigDecimal.TEN);
        trade.setMarginUsdt(BigDecimal.ONE);
        fixed.saveAndFlush(trade);
        assertThat(risk.read("alice", "DEMO", day, null).realized()).isEqualByComparingTo("-33");
        assertThat(risk.read("alice", "LIVE", day, null).realized()).isEqualByComparingTo("-50");
    }

    @Autowired TradeOrderRepository exchangeOrders;
    @Autowired com.example.quant.ledger.AccountBillRepository bills;
    @Autowired com.example.quant.risk.DailyRiskEntryClaimRepository claims;
    @Autowired com.example.quant.order.PendingOrderRepository orders;
    @Autowired com.example.quant.agent.platform.SingleSymbolExecutionFillRepository executions;

    @Test
    void adoptedManualExitMustHaveUniqueOwnerInThisExchange() {
        var close = receipt("alice", "life", "manual", AFTER);
        close.setExchangeMode("DEMO");
        closes.save(close);
        var anonymous = fill(null, "manual", "exit", "sell", "-10", "-0.1", AFTER);
        anonymous.setExchangeMode("DEMO");
        fills.saveAndFlush(anonymous);
        var other = receipt("alice", "live", "manual", AFTER);
        other.setExchangeMode("LIVE");
        closes.saveAndFlush(other);
        assertThat(fills.findByUserNameAndPendingOrderId("alice", "life"))
                .extracting(TradeFillEntity::getTradeId).containsExactly("exit");
        assertThat(fills.findByUserNameAndPendingOrderId("alice", "live")).isEmpty();
        var duplicate = receipt("alice", "another", "manual", AFTER);
        duplicate.setExchangeMode("DEMO");
        closes.saveAndFlush(duplicate);
        assertThat(fills.findByUserNameAndPendingOrderId("alice", "life")).isEmpty();
    }

    @Test
    void overnightFundingMustReconcileAndOnlyTodaysFillsAreCharged() {
        var close = receipt("alice", "life", "exit", AFTER);
        close.setExchangeMode("DEMO");
        closes.save(close);
        var opened = fill("life", "entry", "1", "buy", "0", "-0.20", BEFORE);
        var closed = fill("life", "exit", "2", "sell", "-18", "-0.10", AFTER);
        opened.setExchangeMode("DEMO");
        closed.setExchangeMode("DEMO");
        fills.saveAllAndFlush(java.util.List.of(opened, closed));
        var risk = new com.example.quant.agent.platform.AccountDayRisk(fills, bills, closes, fixed, claims, orders,
                executions, symbol -> null, exchangeOrders);
        var day = LocalDate.of(2026, 11, 1);
        assertThatThrownBy(() -> risk.read("alice", "DEMO", day, null))
                .hasMessage("DAILY_RISK_PRIOR_CLOSE_UNSETTLED");
        var bill = new com.example.quant.ledger.AccountBillEntity();
        bill.setUserName("alice");
        bill.setExchangeMode("DEMO");
        bill.setInstId(SYMBOL);
        bill.setBillId("funding");
        bill.setType("8");
        bill.setSubType("173");
        bill.setCurrency("USDT");
        bill.setBillTime(AFTER);
        bill.setCategory("FUNDING");
        bill.setPnl(new BigDecimal("-0.50"));
        bills.saveAndFlush(bill);
        assertThat(risk.read("alice", "DEMO", day, null).realized()).isEqualByComparingTo("-18.60");
    }
}
