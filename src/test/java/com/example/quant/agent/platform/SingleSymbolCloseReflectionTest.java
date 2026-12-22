package com.example.quant.agent.platform;

import com.example.quant.account.PositionSnapshotService;
import com.example.quant.config.SingleSymbolProperties;
import com.example.quant.config.TradingMode;
import com.example.quant.crypto.OkxRestClient;
import com.example.quant.okxtrade.OkxInstrumentRules;
import com.example.quant.okxtrade.OkxInstrumentRulesProvider;
import com.example.quant.okxtrade.OkxOrderGateway;
import com.example.quant.okxtrade.OkxPositionModeProvider;
import com.example.quant.realtime.state.InMemoryMarketStateStore;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionTemplate;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

class SingleSymbolCloseReflectionTest {
    @ParameterizedTest
    @CsvSource({"PAPER,false,false,2,'',0", "DEMO,false,false,2,'',0", "LIVE,false,false,2,'',0",
            "DEMO,true,false,2,'',0", "PAPER,false,true,2,'',0", "LIVE,true,true,2,'',0",
            "DEMO,false,true,-1,'',600", "DEMO,false,false,-1,'',600", "DEMO,false,false,-1,-1,600",
            "DEMO,false,false,-1,-1/-1,3600", "DEMO,false,false,-1,-1/0/-1,600"})
    void reflectionFollowsSettlementCommit(String mode, boolean archived, boolean rollback,
                                          int pnl, String priorPnls, int lossCooldownSeconds) {
        var agents = mock(TradingAgentRepository.class);
        var runs = mock(AgentRunRepository.class);
        var trades = mock(SingleSymbolTradeRecordRepository.class);
        var rest = mock(OkxRestClient.class);
        var gateway = mock(OkxOrderGateway.class);
        var rules = mock(OkxInstrumentRulesProvider.class);
        var mapper = new ObjectMapper();
        var engine = new SingleSymbolRealtimeTradingEngine(agents, runs, new InMemoryMarketStateStore(), gateway,
                rules, mock(OkxPositionModeProvider.class), mock(PositionSnapshotService.class), rest,
                new SingleSymbolProperties(), null, mapper, new ExitPolicyResolver());
        var reflection = mock(AutoCloseReflectionService.class);
        engine.autoReflection = reflection;
        var journal = com.example.quant.agent.journal.JournalFixture.create();
        org.springframework.test.util.ReflectionTestUtils.setField(engine, "journal", journal);
        var tx = new TransactionTemplate(new DataSourceTransactionManager(new DriverManagerDataSource("jdbc:h2:mem:reflection_tx")));
        engine.configureProtection(null, null, tx);
        var advisor = mock(SingleSymbolAiAdvisor.class);
        engine.configureLedger(trades);
        var agent = new TradingAgentEntity();
        String symbol = "BTC-USDT-SWAP";
        Instant opened = Instant.now().minusSeconds(600);
        agent.setId(3L);
        agent.setUserName("alice");
        agent.setMode(TradingAgentMode.SINGLE_SYMBOL);
        agent.setActiveSymbol(symbol);
        agent.setActiveOrderId("ord1");
        agent.setActiveEntryPrice(BigDecimal.TEN);
        agent.setActiveContractSize(BigDecimal.ONE);
        agent.setActivePositionSide("long");
        agent.setRunMode(mode.equals("PAPER") ? TradingAgentRunMode.PAPER : TradingAgentRunMode.AUTO);
        var row = new SingleSymbolTradeRecordEntity();
        row.setId(11L);
        row.setAgentId(3L);
        row.setUserName("alice");
        row.setSymbol(symbol);
        row.setDirection("LONG");
        row.setOrderId(mode.equals("PAPER") ? "PAPER-ord1" : "ord1");
        row.setFeeUsdt(new BigDecimal("0.05"));
        row.setOpenedAt(opened);
        row.setStatus("OPEN");
        // Legacy DEMO rows resolve the active exchange mode. LIVE rows carry their entry mode.
        if (mode.equals("LIVE")) row.setExchangeMode(mode);
        if (archived) {
            agent.setArchivedAt(Instant.now());
            agent.setArchivedExchangeMode(mode);
        }
        when(agents.findById(3L)).thenReturn(Optional.of(agent));
        when(trades.findFirstByAgentIdAndStatusOrderByOpenedAtDesc(3L, "OPEN")).thenReturn(Optional.of(row));
        if (pnl < 0) agent.setAllocatedBudgetUsdt(BigDecimal.TEN);
        if (!priorPnls.isEmpty()) {
            var history = List.of(priorPnls.split("/")).stream().map(value -> {
                var closed = new SingleSymbolTradeRecordEntity();
                closed.setRealizedPnlUsdt(new BigDecimal(value));
                return closed;
            }).toList();
            when(trades.strategySettlements(eq(3L), eq("alice"), eq(mode), org.mockito.ArgumentMatchers.isNull(),
                org.mockito.ArgumentMatchers.isNull(), any(Instant.class), eq(org.springframework.data.domain.PageRequest.of(0, 3)))).thenReturn(history);
        }
        if (mode.equals("PAPER")) {
            var ticker = mapper.createObjectNode();
            ticker.put("code","0").putArray("data").addObject().put("last", "12")
                    .put("instId", symbol).put("ts", Instant.now().toEpochMilli());
            when(rest.publicGet(startsWith("/api/v5/market/ticker"))).thenReturn(ticker);
            when(rules.rules(symbol)).thenReturn(new OkxInstrumentRules(symbol, BigDecimal.ONE, "BTC", BigDecimal.ONE,
                    BigDecimal.ONE, BigDecimal.ONE, 10));
        } else {
            when(rest.tradingMode()).thenReturn(TradingMode.valueOf(mode));
            var entry = mapper.createObjectNode();
            entry.put("code", "0").putArray("data").addObject().put("instId", symbol).put("ordId", "ord1")
                    .put("side", "buy").put("cTime", opened.toEpochMilli()).put("fillTime", opened.toEpochMilli());
            when(gateway.queryOrder(any())).thenReturn(entry);
            var history = mapper.createObjectNode();
            history.put("code", "0").putArray("data").addObject().put("instId", symbol).put("mgnMode", "isolated")
                    .put("posSide", "long").put("type", "2").put("closeTotalPos", "1").put("closeAvgPx", "12")
                    .put("realizedPnl", Integer.toString(pnl)).put("fee", "-0.1").put("cTime", opened.toEpochMilli())
                    .put("uTime", opened.plusSeconds(500).toEpochMilli());
            when(rest.privateGet(startsWith("/api/v5/account/positions-history"))).thenReturn(history);
        }
        tx.executeWithoutResult(status -> {
            if (archived) engine.settleArchivedTrade(agent);
            else engine.processAgent(3L, false);
            assertThat(row.getStatus()).isEqualTo("CLOSED");
            assertThat(row.getSettlementReceivedAt()).isNotNull().isAfterOrEqualTo(row.getClosedAt());
            verify(trades).save(row);
            verifyNoInteractions(reflection);
            verify(advisor, never()).recordRecentLoss(any(), any(), any());
            if (rollback) status.setRollbackOnly();
        });
        if (rollback) verifyNoInteractions(reflection);
        else verify(reflection).submit(eq(agent), eq(row), contains("平仓"), eq(mode));
        com.example.quant.auth.AuthUserContext.runAs("alice", () -> {
            var entries = journal.search(row.getOrderId(), symbol, mode.equals("PAPER") ? "PAPER_EXIT" : "EXIT", null, 10);
            if (rollback) assertThat(entries).isEmpty();
            else assertThat(entries).singleElement().satisfies(e -> {
                assertThat(e.facts().get("netPnl").decimalValue())
                        .isEqualByComparingTo(mode.equals("PAPER") ? new BigDecimal("1.9") : BigDecimal.valueOf(pnl));
                assertThat(e.facts().get("fee").decimalValue()).isEqualByComparingTo("0.1");
            });
        });
        if (lossCooldownSeconds > 0) {
            verifyNoInteractions(advisor);
            assertThat(row.getRealizedPnlUsdt()).isNegative();
            assertThat(agent.getNextTradeAt()).isEqualTo(agent.getLastRunAt().plusSeconds(lossCooldownSeconds));
            if (lossCooldownSeconds == 3600) assertThat(agent.getLastSummary()).contains("连续亏损 3 笔，自动冷却 60 分钟并减半仓位");
        }
    }
}
