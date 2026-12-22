package com.example.quant.agent.platform;

import com.example.quant.ai.AiAnalysisService;
import com.example.quant.ai.LlmRuntimeConfig;
import com.example.quant.ai.UserLlmProfileService;
import com.example.quant.config.AgentProperties;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

@DataJpaTest(showSql = false, properties = "spring.datasource.url=jdbc:h2:mem:agent_memories;MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1")
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@ActiveProfiles("test")
@Import(AgentMemoryService.class)
class AgentMemoryServiceTest {
    @Autowired AgentMemoryService service;
    @Autowired TradingAgentRepository agents;
    @Autowired AgentMemoryRepository memories;
    @Autowired SingleSymbolTradeRecordRepository trades;
    @Autowired AgentRunRepository runs;
    @MockBean AiAnalysisService ai;
    @MockBean UserLlmProfileService profiles;
    TradingAgentEntity agent;

    @BeforeEach void createAgent() {
        agent = new TradingAgentEntity();
        agent.setUserName("alice");
        agent.setName("BTC agent");
        agent.setCreatedAt(Instant.now());
        agent.setUpdatedAt(agent.getCreatedAt());
        agents.saveAndFlush(agent);
    }

    private Optional<AgentMemoryView> auto(long tradeId) {
        return service.recordAutoReflection("alice", agent.getId(), tradeId, "LIVE", "AUTO_CLOSE_AI",
                "LESSON", "BTC", "检查深度");
    }

    @Test void evictsOldestUnpinnedAndDuplicateCannotEvictAnother() {
        Instant started = Instant.parse("2026-10-01T10:00:00Z");
        for (int i = 0; i < 50; i++) {
            AgentMemoryEntity row = new AgentMemoryEntity();
            row.setAgentId(agent.getId());
            row.setUserName("alice");
            row.setMemoryType("LESSON");
            row.setContent("旧记忆" + i);
            row.setPinned(i == 0);
            row.setCreatedAt(started.plusSeconds(i));
            row.setUpdatedAt(started.minusSeconds(i)); // Eviction follows creation time.
            memories.save(row);
        }
        assertThat(auto(18).orElseThrow()).satisfies(m -> {
            assertThat(m.sourceTradeId()).isEqualTo(18L);
            assertThat(m.source()).isEqualTo("AUTO_CLOSE_AI");
            assertThat(m.tradeMode()).isEqualTo("LIVE");
            assertThat(m.pinned()).isFalse();
            assertThat(m.enabled()).isTrue();
        });
        assertThat(auto(18)).isEmpty();
        var rows = service.listForUser("alice", agent.getId());
        assertThat(rows).hasSize(50).extracting(AgentMemoryView::content).contains("旧记忆0", "旧记忆2").doesNotContain("旧记忆1");
    }

    @Test void promptKeepsManualRulesAndFiveNewestEligibleReflectionsByCreationTime() {
        Instant now = Instant.now();
        for (int i = 0; i < 9; i++) {
            service.addForUser("alice", agent.getId(), new SaveAgentMemoryRequest("MARKET_REGIME", null, "manual-" + i, false));
        }
        for (int i = 0; i < 7; i++) {
            var row = new AgentMemoryEntity();
            row.setAgentId(agent.getId());
            row.setUserName("alice");
            row.setSource("AUTO_CLOSE_RULE");
            row.setContent("auto-" + i);
            row.setMemoryType(i == 0 || i == 2 ? "MARKET_REGIME" : "LESSON");
            long ageHours = i == 0 ? 73 : i >= 5 ? 75 + i : i + 1;
            row.setCreatedAt(now.minusSeconds(ageHours * 3600));
            row.setUpdatedAt(now.plusSeconds(i));
            row.setPinned(i == 0 || i == 6);
            memories.save(row);
        }
        var manual = memories.findByAgentIdAndUserNameOrderByPinnedDescUpdatedAtDesc(agent.getId(), "alice").stream()
                .filter(m -> m.getContent().equals("manual-0")).findFirst().orElseThrow();
        manual.setCreatedAt(now.minusSeconds(100 * 3600));
        memories.saveAndFlush(manual);
        var prompt = service.buildMemoryContext(agent.getId(), "alice");
        assertThat(prompt.lines()).hasSize(14);
        for (int i = 0; i < 9; i++) assertThat(prompt).contains("manual-" + i);
        assertThat(prompt).contains("auto-1", "auto-2", "auto-3", "auto-4", "auto-5")
                .doesNotContain("auto-0", "auto-6");
    }

    @Test void allPinnedArePreserved() {
        for (int i = 0; i < 50; i++) {
            var m = service.addForUser("alice", agent.getId(), new SaveAgentMemoryRequest("USER_RULE", null, "纪律" + i, true));
            assertThat(m.source()).isEqualTo("MANUAL");
            assertThat(m.tradeMode()).isNull();
        }
        assertThat(auto(19)).isEmpty();
        assertThat(service.listForUser("alice", agent.getId())).hasSize(50).allMatch(AgentMemoryView::pinned);
    }

    @Test @Transactional(propagation = Propagation.NOT_SUPPORTED)
    void concurrentDeliveriesCreateExactlyOneMemory() throws Exception {
        var pool = Executors.newFixedThreadPool(2);
        var ready = new CountDownLatch(2);
        try {
            java.util.concurrent.Callable<Boolean> write = () -> {
                ready.countDown();
                if (!ready.await(5, TimeUnit.SECONDS)) throw new IllegalStateException("workers did not start");
                return auto(20).isPresent();
            };
            var first = pool.submit(write);
            var second = pool.submit(write);
            assertThat(first.get(10, TimeUnit.SECONDS)).isNotEqualTo(second.get(10, TimeUnit.SECONDS));
            assertThat(memories.countByAgentId(agent.getId())).isOne();
        } finally {
            pool.shutdownNow();
        }
    }

    @Test void manualReflectionHasItsOwnSource() {
        var run = new AgentRunEntity();
        run.setAgentId(agent.getId());
        run.setUserName("alice");
        run.setRunMode("PAPER");
        run.setDecision("CLOSED");
        run.setCreatedAt(Instant.now());
        runs.saveAndFlush(run);
        var model = new LlmRuntimeConfig("http://unused", "test", "test");
        when(profiles.resolveRuntimeConfig("alice", null)).thenReturn(Optional.of(model));
        var reply = new ObjectMapper().createObjectNode();
        reply.putArray("lessons").addObject().put("memoryType", "LESSON").put("content", "复核价差");
        when(ai.completeJson(eq(model), anyString(), anyString())).thenReturn(reply);
        assertThat(service.reflectNowForUser("alice", agent.getId())).singleElement()
                .satisfies(m -> assertThat(m.source()).isEqualTo("MANUAL_REFLECT"));
    }

    @Test @Transactional(propagation = Propagation.NOT_SUPPORTED)
    void settledTradeWritesRuleAndNextEntryPromptReadsIt() {
        var row = new SingleSymbolTradeRecordEntity();
        row.setUserName("alice");
        row.setAgentId(agent.getId());
        row.setSymbol("BTC-USDT-SWAP");
        row.setStatus("CLOSED");
        row.setDirection("LONG");
        row.setMarginUsdt(BigDecimal.TEN);
        row.setContractSize(BigDecimal.ONE);
        row.setExchangeMode("DEMO");
        row.setReferenceEntryPrice(new BigDecimal("100"));
        row.setEntryPrice(new BigDecimal("101"));
        row.setOpenedAt(Instant.parse("2026-10-01T10:00:00Z"));
        row.setClosedAt(row.getOpenedAt().plusSeconds(600));
        row.recordSettlementReceipt(row.getClosedAt().plusSeconds(1));
        row.setRealizedPnlUsdt(BigDecimal.ONE);
        trades.saveAndFlush(row);
        var reflection = new AutoCloseReflectionService(trades, service, profiles, ai, new AgentProperties());
        try {
            reflection.submit(agent, row, "平仓", "DEMO");
            org.awaitility.Awaitility.await().atMost(5, TimeUnit.SECONDS)
                    .until(() -> memories.existsByAgentIdAndSourceTradeId(agent.getId(), row.getId()));
        } finally {
            reflection.shutdown();
        }
        var saved = service.listForUser("alice", agent.getId()).get(0);
        assertThat(saved.source()).isEqualTo("AUTO_CLOSE_RULE");
        assertThat(saved.sourceTradeId()).isEqualTo(row.getId());
        assertThat(service.buildMemoryContext(agent.getId(), "bob")).isEmpty();

        var runtime = new LlmRuntimeConfig("http://unused", "test", "test");
        when(profiles.resolveRuntimeConfig("alice", null)).thenReturn(Optional.of(runtime));
        when(ai.completeJson(eq(runtime), anyString(), anyString())).thenReturn(new ObjectMapper().createObjectNode().put("direction", "NEUTRAL"));
        var advisor = new SingleSymbolAiAdvisor(profiles, ai);
        advisor.memoryService = service;
        advisor.analyze(agent, row.getSymbol(), row.getEntryPrice(), null, null);
        var prompt = ArgumentCaptor.forClass(String.class);
        verify(ai).completeJson(eq(runtime), anyString(), prompt.capture());
        assertThat(prompt.getValue()).contains("历史交易复盘记忆", "DEMO", saved.content());
    }
}
