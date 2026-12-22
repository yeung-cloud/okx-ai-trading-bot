package com.example.quant.agent.platform;

import com.example.quant.account.OkxCredentialStore;
import com.example.quant.account.StoredOkxCredential;
import com.example.quant.ai.AiAnalysisService;
import com.example.quant.ai.LlmRuntimeConfig;
import com.example.quant.ai.UserLlmProfileService;
import com.example.quant.crypto.ContractAnalysisService;
import com.example.quant.crypto.dto.ContractCandidate;
import com.example.quant.crypto.dto.ContractFactorScore;
import com.example.quant.crypto.dto.ContractSignalType;
import com.example.quant.market.DirectionBias;
import com.example.quant.market.MarketType;
import com.example.quant.order.PendingOrderService;
import com.example.quant.risk.RiskLevel;
import com.example.quant.tradeplan.TradePlanService;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class TradingAgentPlatformTest {
    private final List<TradingAgentEntity> agents = new java.util.concurrent.CopyOnWriteArrayList<>();
    private final List<AgentRunEntity> runs = new java.util.concurrent.CopyOnWriteArrayList<>();
    private final AtomicLong agentSeq = new AtomicLong(1);
    private final AtomicLong runSeq = new AtomicLong(1);
    private final ObjectMapper objectMapper = new ObjectMapper();

    private TradingAgentRepository agentRepository;
    private AgentRunRepository runRepository;
    private UserLlmProfileService llmProfileService;
    private OkxCredentialStore okxCredentialStore;
    private AiAnalysisService aiAnalysisService;
    private TradingAgentService agentService;
    private TradingAgentOrchestrator orchestrator;

    @BeforeEach
    void setUp() {
        agents.clear();
        runs.clear();
        agentSeq.set(1);
        runSeq.set(1);

        agentRepository = mock(TradingAgentRepository.class);
        runRepository = mock(AgentRunRepository.class);
        llmProfileService = mock(UserLlmProfileService.class);
        okxCredentialStore = mock(OkxCredentialStore.class);
        aiAnalysisService = mock(AiAnalysisService.class);

        when(agentRepository.save(any(TradingAgentEntity.class))).thenAnswer(inv -> {
            TradingAgentEntity e = inv.getArgument(0);
            if (e.getId() == null) {
                e.setId(agentSeq.getAndIncrement());
                agents.add(e);
            }
            return e;
        });
        when(agentRepository.findByUserNameOrderByUpdatedAtDesc(anyString())).thenAnswer(inv -> {
            String u = inv.getArgument(0);
            return agents.stream().filter(a -> u.equals(a.getUserName())).toList();
        });
        when(agentRepository.findByIdAndUserName(anyLong(), anyString())).thenAnswer(inv -> {
            Long id = inv.getArgument(0);
            String u = inv.getArgument(1);
            return agents.stream().filter(a -> id.equals(a.getId()) && u.equals(a.getUserName())).findFirst();
        });
        when(agentRepository.findByStatusOrderByUpdatedAtAsc(any(TradingAgentStatus.class))).thenAnswer(inv -> {
            TradingAgentStatus st = inv.getArgument(0);
            return agents.stream().filter(a -> a.getStatus() == st).toList();
        });
        when(agentRepository.countByUserName(anyString())).thenAnswer(inv -> {
            String u = inv.getArgument(0);
            return agents.stream().filter(a -> u.equals(a.getUserName())).count();
        });

        when(runRepository.save(any(AgentRunEntity.class))).thenAnswer(inv -> {
            AgentRunEntity r = inv.getArgument(0);
            if (r.getId() == null) {
                r.setId(runSeq.getAndIncrement());
                runs.add(r);
            }
            return r;
        });

        agentService = new TradingAgentService(
                agentRepository, runRepository, llmProfileService, okxCredentialStore, objectMapper
        );
        orchestrator = new TradingAgentOrchestrator(
                agentRepository,
                runRepository,
                agentService,
                new com.example.quant.config.AgentProperties(),
                okxCredentialStore,
                mock(ContractAnalysisService.class),
                mock(TradePlanService.class),
                mock(PendingOrderService.class),
                objectMapper
        );
    }

    @Test
    void restartingAnUnboundFixedAgentReacquiresItsOwnSymbolOrReportsConflict() {
        var fixed = agentService.saveForUser("alice", fixedAgentRequest());
        var entity = agents.get(0);
        entity.setRunMode(TradingAgentRunMode.PAPER);
        entity.setActiveSymbol(null);
        var venue = mock(SingleSymbolTradeRecordRepository.class);
        when(venue.settledAgentNet("alice", fixed.id(), "PAPER")).thenReturn(BigDecimal.ZERO);
        agentService.configurePositionRepositories(venue, mock(SingleSymbolProtectionLegRepository.class));
        when(agentRepository.findByUserNameAndActiveSymbol("alice", "ETH-USDT-SWAP"))
                .thenReturn(Optional.of(new TradingAgentEntity()), Optional.empty());
        assertThatThrownBy(() -> agentService.startForUser("alice", fixed.id())).hasMessageContaining("已绑定其他");
        assertThat(entity.getStatus()).isEqualTo(TradingAgentStatus.PAUSED);
        var restarted = agentService.startForUser("alice", fixed.id());
        assertThat(restarted.activeSymbol()).isEqualTo("ETH-USDT-SWAP");
        assertThat(restarted.status()).isEqualTo("RUNNING");
    }

    private SaveTradingAgentRequest fixedAgentRequest() {
        return new SaveTradingAgentRequest(null, "ETH", null, "AUTO", null, new BigDecimal("70000"),
                1, 100, null, null, null, "BOTH", null,
                null, null, true, 1, "ETH-USDT-SWAP", null, null);
    }

    @Test
    void enforcesPlatformHardRiskCapsWithoutRequiringResearchModels() {
        TradingAgentView created = agentService.saveForUser("alice", new SaveTradingAgentRequest(
                null, "HighRiskAttempt", "CUSTOM", "PAPER", null,
                new BigDecimal("200"), 10, 150, 60, 60,
                new BigDecimal("25.0"),
                "BOTH", "", "", "test prompt"
        ));

        assertThat(created.maxLeverage()).isEqualTo(TradingAgentService.PLATFORM_HARD_MAX_LEVERAGE);
        assertThat(created.maxOpenPositions()).isEqualTo(TradingAgentService.PLATFORM_HARD_MAX_POSITIONS);
        assertThat(created.maxDailyLossPct()).isEqualByComparingTo(TradingAgentService.PLATFORM_HARD_MAX_DAILY_LOSS_PCT);

        TradingAgentView started = agentService.startForUser("alice", created.id());
        assertThat(started.status()).isEqualTo("RUNNING");
        org.mockito.Mockito.verifyNoInteractions(llmProfileService, aiAnalysisService);
        assertThatThrownBy(() -> agentService.saveForUser("alice", new SaveTradingAgentRequest(
                null, "OtherProfile", "CUSTOM", "PAPER", 9L, new BigDecimal("200"), 1, 5, 60, 60,
                new BigDecimal("3.0"), "BOTH", "", "", "")))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("大模型 API");
        assertThat(agents).hasSize(1);

        assertThatThrownBy(() -> agentService.pauseForUser("bob", created.id()))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("不存在");
    }

    @Test
    void staleResearchSettingsCannotBlockEditingOrStartingButOkxOwnershipRemainsMandatory() {
        var created = agentService.saveForUser("alice", new SaveTradingAgentRequest(
                null, "Existing", "CUSTOM", "AUTO", null, new BigDecimal("200"), 1, 5, 60, 60,
                new BigDecimal("3.0"), "BOTH", "", "", ""));
        var entity = agents.get(0);
        entity.setEntryDirection(AgentEntryDirection.REVERSE);
        entity.setLlmProfileId(19L);
        var edited = agentService.saveForUser("alice", new SaveTradingAgentRequest(
                created.id(), "Edited", "CUSTOM", "AUTO", 19L, new BigDecimal("150"), 1, 5, 60, 60,
                new BigDecimal("2.0"), "SHORT_ONLY", "", "", ""));
        assertThat(edited.entryDirection()).isEqualTo(AgentEntryDirection.REVERSE);
        assertThat(edited.llmProfileId()).isEqualTo(19L);
        assertThatThrownBy(() -> agentService.startForUser("alice", created.id()))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("OKX");
        assertThatThrownBy(() -> agentService.startForUser("bob", created.id()))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("不存在");
        when(okxCredentialStore.findActive("alice")).thenReturn(Optional.of(new StoredOkxCredential("k", "s", "p", "mask")));
        assertThat(agentService.startForUser("alice", created.id()).status()).isEqualTo("RUNNING");
        org.mockito.Mockito.verifyNoInteractions(llmProfileService, aiAnalysisService);
    }

    @Test
    void programRanksValidSymbolsWithoutProfileAndEnforcesDirectionAndExclusion() {
        var agent = agentService.saveForUser("alice", new SaveTradingAgentRequest(
                null, "Rule", "TREND_BALANCED", "PAPER", null,
                new BigDecimal("100"), 2, 5, 60, 60,
                new BigDecimal("3.0"), "LONG_ONLY", "", "", ""
        ));
        var entity = agents.stream().filter(a -> a.getId().equals(agent.id())).findFirst().orElseThrow();
        org.mockito.Mockito.clearInvocations(llmProfileService, aiAnalysisService);
        var lower = sampleCandidate("SOL-USDT-SWAP", 82, new BigDecimal("80"));
        var higher = sampleCandidate("ETH-USDT-SWAP", 89, new BigDecimal("85"));
        var claimed = new java.util.HashSet<String>();
        var first = orchestrator.executeAgentRound(entity, "one", List.of(lower, higher), Map.of(), claimed);
        assertThat(first.getDecision()).isEqualTo("PAPER_TRADE");
        assertThat(first.getLlmModel()).isNull();
        assertThat(first.getSelectedInstId()).isEqualTo(higher.instId());
        assertThat(first.getSelectedDirection()).isEqualTo("LONG");
        var next = orchestrator.executeAgentRound(entity, "two", List.of(higher, lower), Map.of(), claimed);
        assertThat(next.getSelectedInstId()).isEqualTo(lower.instId());
        entity.setDirectionPreference(TradingAgentDirection.SHORT_ONLY);
        var shortOnly = orchestrator.executeAgentRound(entity, "three", List.of(higher, lower), Map.of(), new java.util.HashSet<>());
        assertThat(shortOnly.getDecision()).isEqualTo("SKIP");
        org.mockito.Mockito.verifyNoInteractions(llmProfileService, aiAnalysisService);
    }

    @Test
    void dispatchesSharedScanWithSameAccountSymbolExclusivityAndAntiHallucinationGuard() throws Exception {
        LlmRuntimeConfig aliceLlm = new LlmRuntimeConfig("https://api.deepseek.com/v1", "sk-alice", "deepseek-chat");
        when(llmProfileService.resolveRuntimeConfig(eq("alice"), any())).thenReturn(Optional.of(aliceLlm));
        when(okxCredentialStore.findActive("alice")).thenReturn(Optional.of(
                new StoredOkxCredential("k", "s", "p", "mask")
        ));

        TradingAgentView a1 = agentService.saveForUser("alice", new SaveTradingAgentRequest(
                null, "Trend-1", "TREND_BALANCED", "PAPER", null,
                new BigDecimal("100"), 2, 5, 60, 60,
                new BigDecimal("3.0"),
                "BOTH", "", "", ""
        ));
        TradingAgentView a2 = agentService.saveForUser("alice", new SaveTradingAgentRequest(
                null, "Trend-2", "TREND_BALANCED", "PAPER", null,
                new BigDecimal("100"), 2, 5, 60, 60,
                new BigDecimal("3.0"),
                "BOTH", "", "", ""
        ));
        agentService.startForUser("alice", a1.id());
        agentService.startForUser("alice", a2.id());

        when(aiAnalysisService.completeJson(eq(aliceLlm), anyString(), anyString()))
                .thenReturn(objectMapper.readTree("{\"action\":\"TRADE\",\"instId\":\"SOL-USDT-SWAP\",\"reason\":\"趋势清晰\"}"));

        ContractCandidate sol = sampleCandidate("SOL-USDT-SWAP", 82, new BigDecimal("80"));
        int dispatched = orchestrator.dispatchScan("scan-1", List.of(sol), Map.of());

        assertThat(dispatched).isEqualTo(2);
        assertThat(runs).hasSize(2);
        long paperTrades = runs.stream().filter(r -> "PAPER_TRADE".equals(r.getDecision())).count();
        long prevented = runs.stream().filter(r -> "SKIP".equals(r.getDecision()) || "BLOCKED".equals(r.getDecision())).count();
        assertThat(paperTrades).isEqualTo(1);
        assertThat(prevented).isEqualTo(1);
        assertThat(runs.stream().filter(r -> "PAPER_TRADE".equals(r.getDecision())).findFirst().orElseThrow().getSelectedInstId())
                .isEqualTo("SOL-USDT-SWAP");

        // Cooldown check: immediate second dispatch within evalIntervalMinutes is skipped
        assertThat(orchestrator.dispatchScan("scan-cooldown", List.of(sol), Map.of())).isEqualTo(0);

        // Reset lastRunAt to simulate cooldown elapsed, then verify anti-hallucination guard
        agents.forEach(a -> a.setLastRunAt(Instant.now().minusSeconds(600)));
        when(aiAnalysisService.completeJson(eq(aliceLlm), anyString(), anyString()))
                .thenReturn(objectMapper.readTree("{\"action\":\"TRADE\",\"instId\":\"FAKE-USDT-SWAP\",\"reason\":\"hallucinated\"}"));
        orchestrator.dispatchScan("scan-2", List.of(sol), Map.of());
        assertThat(runs.get(2).getDecision()).isEqualTo("PAPER_TRADE");
        assertThat(runs.get(2).getSelectedInstId()).isEqualTo("SOL-USDT-SWAP");
        assertThat(runs.get(2).getSummaryReason()).doesNotContain("FAKE-USDT-SWAP");
        assertThat(runs.get(3).getDecision()).isEqualTo("SKIP");
        org.mockito.Mockito.verifyNoInteractions(aiAnalysisService);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void neverCallsToolsOrFailoverEvenWhenEnabledAndModelWouldFail(boolean failOnFollowUp) throws Exception {
        LlmRuntimeConfig aliceLlm = new LlmRuntimeConfig("https://api.deepseek.com/v1", "sk-alice", "deepseek-chat");
        when(llmProfileService.resolveRuntimeConfig(eq("alice"), any())).thenReturn(Optional.of(aliceLlm));

        TradingAgentView agent = agentService.saveForUser("alice", new SaveTradingAgentRequest(
                null, "ToolAgent", "TREND_BALANCED", "PAPER", null,
                new BigDecimal("100"), 2, 5, 60, 60,
                new BigDecimal("3.0"),
                "BOTH", "", "", "", true
        ));
        agentService.startForUser("alice", agent.id());

        var backup = new LlmRuntimeConfig("https://backup.test", "test", "backup");
        var tool = objectMapper.readTree("{\"action\":\"TOOL_CALL\",\"tool\":\"inspect_candidate_detail\",\"instId\":\"SOL-USDT-SWAP\"}");
        var decision = objectMapper.readTree("{\"action\":\"TRADE\",\"instId\":\"SOL-USDT-SWAP\",\"reason\":\"盘口深度充足，确认入场\"}");
        var primary = when(aiAnalysisService.completeJson(eq(aliceLlm), anyString(), anyString())).thenReturn(tool);
        if (failOnFollowUp) {
            when(llmProfileService.resolveRuntimeConfigs(eq("alice"), any())).thenReturn(List.of(aliceLlm, backup));
            primary.thenThrow(new IllegalStateException("HTTP 503"));
            when(aiAnalysisService.completeJson(eq(backup), anyString(), org.mockito.ArgumentMatchers.contains("只读工具返回 #1")))
                    .thenReturn(decision);
        } else {
            primary.thenReturn(decision);
        }

        ContractCandidate sol = sampleCandidate("SOL-USDT-SWAP", 84, new BigDecimal("82"));
        org.mockito.Mockito.clearInvocations(llmProfileService, aiAnalysisService);
        orchestrator.dispatchScan("scan-tool-1", List.of(sol), Map.of());
        org.mockito.Mockito.verifyNoInteractions(llmProfileService, aiAnalysisService);

        assertThat(runs).hasSize(1);
        AgentRunView view = agentService.toRunView(runs.get(0));
        assertThat(view.llmModel()).isNull();
        assertThat(view.decision()).isEqualTo("PAPER_TRADE");
        assertThat(view.steps()).extracting(AgentRunStep::stage)
                .containsExactly("FILTER", "RULE_DECISION", "RISK_GATE", "EXECUTION");
    }

    @Test
    void perAgentRejectionsKeepTheSymbolAndGateWithoutChangingTheSelectedSide() {
        var source = new org.springframework.jdbc.datasource.DriverManagerDataSource(
                "jdbc:h2:mem:filter_" + java.util.UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1", "sa", "");
        new org.springframework.jdbc.datasource.init.ResourceDatabasePopulator(
                new org.springframework.core.io.ClassPathResource("db/migration/V87__decision_journal.sql")).execute(source);
        var events = new com.example.quant.agent.journal.DecisionJournal(
                new org.springframework.jdbc.core.JdbcTemplate(source),
                new org.springframework.jdbc.datasource.DataSourceTransactionManager(source),
                objectMapper.findAndRegisterModules(),
                new com.example.quant.config.TradingProperties(com.example.quant.config.TradingMode.DEMO, true, 60, false));
        org.springframework.test.util.ReflectionTestUtils.setField(orchestrator, "journal", events);
        var agent = agentService.saveForUser("alice", new SaveTradingAgentRequest(
                null, "Monitor", "TREND_BALANCED", "PAPER", null, new BigDecimal("100"), 2, 5, 60, 60,
                new BigDecimal("3.0"), "BOTH", "", "ETH", "", true));
        agentService.startForUser("alice", agent.id());
        var sol = sampleCandidate("SOL-USDT-SWAP", 84, new BigDecimal("82"));
        var low = sampleCandidate("ADA-USDT-SWAP", 42, new BigDecimal("82"));
        var blocked = sampleCandidate("ETH-USDT-SWAP", 95, new BigDecimal("91"));
        orchestrator.dispatchScan("s", List.of(sol, low, blocked), Map.of());
        assertThat(runs).singleElement().satisfies(r -> assertThat(r.getSelectedInstId()).isEqualTo(sol.instId()));
        com.example.quant.auth.AuthUserContext.runAs("alice", () -> {
            var rows = events.search(null, null, "REJECTED", null, 10);
            assertThat(rows).hasSize(2);
            assertThat(rows).extracting(e -> e.symbol() + "/" + e.reason())
                    .containsExactlyInAnyOrder("ADA-USDT-SWAP/SCORE_TOO_LOW", "ETH-USDT-SWAP/BLACKLIST");
            assertThat(rows).allMatch(e -> e.agentId().equals(agent.id()) && e.scanId().equals("s")
                    && e.facts().path("runMode").asText().equals("PAPER"));
        });
    }

    private static ContractCandidate sampleCandidate(String instId, int score, BigDecimal finalRank) {
        return new ContractCandidate(
                MarketType.OKX_SWAP,
                instId,
                instId.split("-")[0],
                "USDT",
                new BigDecimal("150"),
                new BigDecimal("4.2"),
                new BigDecimal("0.6"),
                new BigDecimal("85000000"),
                new BigDecimal("2.1"),
                new BigDecimal("0.0001"),
                new BigDecimal("10000000"),
                new BigDecimal("0.05"),
                DirectionBias.BULLISH,
                new BigDecimal("2.5"),
                score,
                new ContractFactorScore(20, 18, 20, 8, 8, 4, 4),
                new BigDecimal("150"),
                new BigDecimal("148"),
                new BigDecimal("156"),
                5,
                new BigDecimal("3.0"),
                new BigDecimal("2.5"),
                new BigDecimal("20000"),
                new BigDecimal("20000"),
                new BigDecimal("4.0"),
                DirectionBias.BULLISH,
                DirectionBias.BULLISH,
                RiskLevel.LOW,
                List.of("trend_up"),
                List.of(),
                Instant.now(),
                ContractSignalType.STRONG_LONG,
                "AUTO_TRADE_ALLOWED",
                "LIMIT",
                new BigDecimal("4.2"),
                new BigDecimal("1.1"),
                new BigDecimal("1.3"),
                finalRank,
                null,
                null,
                com.example.quant.crypto.dto.ContractNewsRiskAnalysis.low()
        );
    }


    @Test void aFixedAgentStartsAndSizesAgainstItsOwnVenueWithoutErasingHistory() {
        var saved = agentService.saveForUser("alice", fixedAgentRequest());
        var entity = agents.get(0);
        entity.setAllocatedBudgetUsdt(BigDecimal.TEN);
        entity.setCumulativeRealizedPnlUsdt(BigDecimal.valueOf(-20));
        var ledger = mock(SingleSymbolTradeRecordRepository.class);
        agentService.configurePositionRepositories(ledger, mock(SingleSymbolProtectionLegRepository.class));
        when(ledger.settledAgentNet("alice", saved.id(), "LIVE")).thenReturn(BigDecimal.ZERO);
        when(ledger.settledAgentNet("alice", saved.id(), "PAPER")).thenReturn(BigDecimal.valueOf(-20));
        when(okxCredentialStore.findActive("alice")).thenReturn(Optional.of(new StoredOkxCredential("k", "s", "p", "mask")));
        org.springframework.test.util.ReflectionTestUtils.setField(agentService, "tradingSettings",
                new com.example.quant.config.TradingProperties(com.example.quant.config.TradingMode.LIVE, true, 60, false));
        assertThat(agentService.startForUser("alice", saved.id()).status()).isEqualTo("RUNNING");
        org.mockito.Mockito.verify(ledger).settledAgentNet("alice", saved.id(), "LIVE");
        entity.setStatus(TradingAgentStatus.PAUSED);
        entity.setRunMode(TradingAgentRunMode.PAPER);
        entity.setCumulativeRealizedPnlUsdt(BigDecimal.valueOf(30));
        assertThatThrownBy(() -> agentService.startForUser("alice", saved.id())).hasMessageContaining("耗尽");
        assertThat(entity.getCumulativeRealizedPnlUsdt()).isEqualByComparingTo("30");
        assertThat(entity.getStatus()).isEqualTo(TradingAgentStatus.PAUSED);
    }


    @Test void missingVenueLedgerCannotTurnPositiveCrossVenueHistoryIntoStartPermission() {
        var saved = agentService.saveForUser("alice", fixedAgentRequest());
        var entity = agents.get(0);
        entity.setRunMode(TradingAgentRunMode.PAPER);
        entity.setCumulativeRealizedPnlUsdt(BigDecimal.valueOf(500));
        assertThatThrownBy(() -> agentService.startForUser("alice", saved.id()))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("账本");
        assertThat(entity.getStatus()).isEqualTo(TradingAgentStatus.PAUSED);
        assertThat(entity.getCumulativeRealizedPnlUsdt()).isEqualByComparingTo("500");
    }
}
