package com.example.quant.agent.platform;

import com.example.quant.account.ExchangePositionEntity;
import com.example.quant.account.ExchangePositionRepository;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

@SpringBootTest
@ActiveProfiles("test")
class P3SingleSymbolBindingTest {

    @Autowired
    private AgentSymbolBindingService bindingService;

    @Autowired
    private TradingAgentRepository agentRepository;

    @Autowired
    private ExchangePositionRepository positionRepository;

    @BeforeEach
    void setUp() {
        bindingService.setCustomLiquidityProvider(symbol ->
                AgentSymbolBindingService.LiquiditySnapshot.ok(
                        BigDecimal.valueOf(50_000_000), new BigDecimal("2"), BigDecimal.valueOf(50_000)));
    }

    @Test
    void enforcesLiquidityCheckSinglePositionCapAndConcurrentUniqueBinding() throws Exception {
        TradingAgentEntity a1 = saveAgent("p3user", "Agent-1");
        TradingAgentEntity a2 = saveAgent("p3user", "Agent-2");

        // 流动性不达标应直接拒绝
        bindingService.setCustomLiquidityProvider(sym ->
                AgentSymbolBindingService.LiquiditySnapshot.ok(
                        BigDecimal.valueOf(500_000), new BigDecimal("2"), BigDecimal.valueOf(50_000)));
        var rejected = bindingService.bind("p3user", a1.getId(), req("BTC-USDT-SWAP", 60));
        assertFalse(rejected.success());
        assertTrue(rejected.reason().startsWith("LIQUIDITY_VOLUME_24H_BELOW_"));

        // 恢复健康流动性，并发绑定同一币种：仅允许 1 个成功
        bindingService.setCustomLiquidityProvider(sym ->
                AgentSymbolBindingService.LiquiditySnapshot.ok(
                        BigDecimal.valueOf(80_000_000), new BigDecimal("2"), BigDecimal.valueOf(80_000)));
        CountDownLatch ready = new CountDownLatch(2);
        CountDownLatch go = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Callable<AgentSymbolBindingService.BindResult> task1 = () -> {
                ready.countDown();
                go.await();
                return bindingService.bind("p3user", a1.getId(), req("ETH-USDT-SWAP", 120));
            };
            Callable<AgentSymbolBindingService.BindResult> task2 = () -> {
                ready.countDown();
                go.await();
                return bindingService.bind("p3user", a2.getId(), req("ETH-USDT-SWAP", 120));
            };
            Future<AgentSymbolBindingService.BindResult> f1 = pool.submit(task1);
            Future<AgentSymbolBindingService.BindResult> f2 = pool.submit(task2);
            ready.await();
            go.countDown();

            var r1 = f1.get();
            var r2 = f2.get();
            long successCount = List.of(r1, r2).stream().filter(AgentSymbolBindingService.BindResult::success).count();
            assertEquals(1, successCount);
            TradingAgentEntity winner = r1.success() ? r1.agent() : r2.agent();
            assertEquals(1, winner.getMaxOpenPositions());
            assertEquals(TradingAgentMode.SINGLE_SYMBOL, winner.getMode());
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void unbindWithOpenPositionEntersExitOnlyAndAutoUnbindsAfterPositionClosed() {
        TradingAgentEntity agent = saveAgent("p3exit", "Exit-Agent");
        var bound = bindingService.bind("p3exit", agent.getId(), req("SOL-USDT-SWAP", 10));
        assertTrue(bound.success());

        ExchangePositionEntity pos = new ExchangePositionEntity();
        pos.setUserName("p3exit");
        pos.setExchangeMode("DISABLED");
        pos.setInstId("SOL-USDT-SWAP");
        pos.setPosSide("long");
        pos.setSize(BigDecimal.ONE);
        pos.setOwnership("MANAGED");
        pos.setReason("OPEN");
        pos.setUpdatedAt(Instant.now());
        positionRepository.save(pos);

        // 有持仓时解绑 -> 进入 EXIT_ONLY，不释放 activeSymbol
        var deferred = bindingService.unbind("p3exit", agent.getId(), "MANUAL");
        assertTrue(deferred.success());
        assertEquals("EXIT_ONLY", deferred.status());
        assertTrue(deferred.agent().isExitOnly());
        assertEquals("SOL-USDT-SWAP", deferred.agent().getActiveSymbol());

        // 平仓后再自动解绑 -> 彻底释放 activeSymbol
        pos.setOwnership("CLOSED");
        pos.setSize(BigDecimal.ZERO);
        positionRepository.save(pos);

        int autoUnbound = bindingService.processAutoUnbinds(Instant.now().plusSeconds(3600));
        assertTrue(autoUnbound >= 1);
        TradingAgentEntity reloaded = agentRepository.findById(agent.getId()).orElseThrow();
        assertNull(reloaded.getActiveSymbol());
        assertFalse(reloaded.isExitOnly());
        assertEquals(TradingAgentStatus.PAUSED, reloaded.getStatus());
    }

    @Test
    void permanentFormBindingSurvivesLongPeriodsWithoutANewSignal() {
        var agent = saveAgent("permanent", "ETH");
        agent.setMode(TradingAgentMode.SINGLE_SYMBOL);
        agent.setActiveSymbol("ETH-USDT-SWAP");
        agent.setBindSource("AGENT_FORM");
        agent.setLastRunAt(Instant.now().minusSeconds(5 * 3600));
        agentRepository.saveAndFlush(agent);
        bindingService.processAutoUnbinds(Instant.now());
        assertEquals("ETH-USDT-SWAP", agentRepository.findById(agent.getId()).orElseThrow().getActiveSymbol());
    }

    private TradingAgentEntity saveAgent(String user, String name) {
        TradingAgentEntity e = new TradingAgentEntity();
        e.setUserName(user);
        e.setName(name);
        e.setStatus(TradingAgentStatus.PAUSED);
        e.setRunMode(TradingAgentRunMode.PAPER);
        e.setCreatedAt(Instant.now());
        e.setUpdatedAt(Instant.now());
        return agentRepository.save(e);
    }

    private static AgentSymbolBindingService.BindRequest req(String symbol, int ttl) {
        return new AgentSymbolBindingService.BindRequest(
                symbol, ttl, "RECOMMENDATION", null, null,
                new BigDecimal("1.2"), null, new BigDecimal("0.6"), null,
                15, 60, 5);
    }
}
