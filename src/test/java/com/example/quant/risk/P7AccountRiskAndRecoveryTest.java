package com.example.quant.risk;

import com.example.quant.account.ExchangePositionEntity;
import com.example.quant.account.ExchangePositionRepository;
import com.example.quant.account.dto.PositionSummary;
import com.example.quant.agent.platform.TradingAgentEntity;
import com.example.quant.agent.platform.TradingAgentRepository;
import com.example.quant.agent.platform.TradingAgentRunMode;
import com.example.quant.config.AccountRiskProperties;
import com.example.quant.system.OkxRuntimeReconciliationService;
import com.example.quant.system.TradingReadinessService;
import com.example.quant.task.AutoTradeRecoveryTask;
import com.example.quant.task.TradingStartupRecovery;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.math.BigDecimal;
import java.util.List;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class P7AccountRiskAndRecoveryTest {
    private PositionSummary position(String symbol, String side, String size, String pnl, String notional) {
        return new PositionSummary(symbol, side, size, BigDecimal.TEN, pnl == null ? null : new BigDecimal(pnl),
                BigDecimal.ONE, BigDecimal.ONE, "isolated", BigDecimal.TEN, BigDecimal.ZERO,
                new BigDecimal(notional), BigDecimal.ONE, "OKX_DEMO");
    }

    @Test
    void countsSignedNetShortAndRejectsIncompleteRiskData() {
        var properties = new AccountRiskProperties();
        properties.setMaxSameDirectionPositions(1);
        var guard = new AccountRiskGuardService(properties, null, null);
        var shortLeg = position("SOL-USDT-SWAP", "net", "-4", "0", "-500");
        assertEquals("MAX_SAME_DIRECTION_POSITIONS", guard.evaluateNewEntry(new AccountRiskGuardService.CheckRequest(
                "BTC-USDT-SWAP", "sell", BigDecimal.TEN, BigDecimal.TEN, BigDecimal.ZERO, List.of(shortLeg))).rejectCode());
        assertEquals("ACCOUNT_GROSS_EXPOSURE_EXCEEDED", guard.evaluateNewEntry(new AccountRiskGuardService.CheckRequest(
                "BTC-USDT-SWAP", "buy", new BigDecimal("4501"), BigDecimal.TEN, BigDecimal.ZERO, List.of(shortLeg))).rejectCode());
        for (var incomplete : List.of(position("SOL-USDT-SWAP","net","-4",null,"500"),
                position("SOL-USDT-SWAP","long","4","0","0"))) {
            assertEquals("POSITION_RISK_UNKNOWN", guard.evaluateNewEntry(new AccountRiskGuardService.CheckRequest(
                    "BTC-USDT-SWAP", "buy", BigDecimal.TEN, BigDecimal.TEN, BigDecimal.ZERO, List.of(incomplete))).rejectCode());
        }
    }

    @Test
    void blocksOnUnrealizedPnlDailyLossGrossExposureCorrelationGroupAndKillSwitch() {
        AccountRiskProperties props = new AccountRiskProperties();
        props.setAccountMaxGrossExposureUsdt(new BigDecimal("1000"));
        props.setMaxSameDirectionPositions(3);
        props.setMaxMajorsGroupPositions(1);
        props.setMaxAltsGroupPositions(2);
        props.setMaxDailyLossPctWithUnrealized(new BigDecimal("3.0"));
        props.setDailyLossAction(AccountRiskProperties.DailyLossAction.CLOSE_ONLY);

        AccountRiskGuardService guard = new AccountRiskGuardService(props, null, new SimpleMeterRegistry());

        // 1. Unrealized PnL (-25) + Realized (-10) = -35 on 1000 equity = 3.5% >= 3.0% -> CLOSE_ONLY
        PositionSummary losingPos = position("SOL-USDT-SWAP", "long", "1", "-25", "100");
        var uPnlRes = guard.evaluateNewEntry(new AccountRiskGuardService.CheckRequest(
                "DOGE-USDT-SWAP", "LONG", new BigDecimal("200"),
                new BigDecimal("1000"), new BigDecimal("-10"), List.of(losingPos)));
        assertFalse(uPnlRes.allowed());
        assertEquals("DAILY_LOSS_WITH_UPNL_BREACHED", uPnlRes.rejectCode());
        assertTrue(uPnlRes.closeOnlyTriggered());

        // 2. Gross exposure exceeded: existing 800 + proposed 300 > 1000
        PositionSummary bigPos = position("SOL-USDT-SWAP", "long", "8", "0", "800");
        var expRes = guard.evaluateNewEntry(new AccountRiskGuardService.CheckRequest(
                "DOGE-USDT-SWAP", "LONG", new BigDecimal("300"),
                new BigDecimal("1000"), BigDecimal.ZERO, List.of(bigPos)));
        assertFalse(expRes.allowed());
        assertEquals("ACCOUNT_GROSS_EXPOSURE_EXCEEDED", expRes.rejectCode());

        // 3. Majors correlation group cap (max 1): BTC open -> ETH blocked
        PositionSummary btcPos = position("BTC-USDT-SWAP", "long", "0.001", "0", "60");
        var groupRes = guard.evaluateNewEntry(new AccountRiskGuardService.CheckRequest(
                "ETH-USDT-SWAP", "LONG", new BigDecimal("100"),
                new BigDecimal("1000"), BigDecimal.ZERO, List.of(btcPos)));
        assertFalse(groupRes.allowed());
        assertEquals("MAJORS_CORRELATION_GROUP_CAP", groupRes.rejectCode());

        // 4. Kill switch blocks everything
        guard.activateKillSwitch("FAULT_INJECTION");
        assertTrue(guard.isKillSwitchActive());
        var killRes = guard.evaluateNewEntry(new AccountRiskGuardService.CheckRequest(
                "XRP-USDT-SWAP", "LONG", new BigDecimal("50"),
                new BigDecimal("1000"), BigDecimal.ZERO, List.of()));
        assertFalse(killRes.allowed());
        assertEquals("KILL_SWITCH_ACTIVE", killRes.rejectCode());
        guard.deactivateKillSwitch();
        assertFalse(guard.isKillSwitchActive());
    }

    @Test
    void startupRecoveryReconcilesAllAdditionalNonPaperAgentAndOpenPositionOwners() {
        AutoTradeRecoveryTask recoveryTask = mock(AutoTradeRecoveryTask.class);
        TradingReadinessService readiness = mock(TradingReadinessService.class);
        OkxRuntimeReconciliationService recon = mock(OkxRuntimeReconciliationService.class);
        TradingAgentRepository agentRepo = mock(TradingAgentRepository.class);
        ExchangePositionRepository posRepo = mock(ExchangePositionRepository.class);

        TradingAgentEntity bobAgent = new TradingAgentEntity();
        bobAgent.setUserName("bob");
        bobAgent.setRunMode(TradingAgentRunMode.AUTO);
        when(agentRepo.findAll()).thenReturn(List.of(bobAgent));

        ExchangePositionEntity carolPos = new ExchangePositionEntity();
        carolPos.setUserName("carol");
        carolPos.setInstId("BTC-USDT-SWAP");
        carolPos.setSize(BigDecimal.ONE);
        carolPos.setOwnership("MANAGED");
        when(posRepo.findByOwnershipNot("CLOSED")).thenReturn(List.of(carolPos));

        TradingStartupRecovery startup = new TradingStartupRecovery(recoveryTask, readiness, recon, null, null);
        inject(startup, "tradingAgentRepository", agentRepo);
        inject(startup, "exchangePositionRepository", posRepo);

        // Call package-private helper via reflection
        int count = invokeReconcileAdditional(startup, "admin");
        assertEquals(2, count);
        verify(recoveryTask).runOnceForOwner("bob");
        verify(recoveryTask).runOnceForOwner("carol");
        verify(recon).reconcile("bob");
        verify(recon).reconcile("carol");
    }

    private static void inject(Object target, String field, Object val) {
        try {
            var f = target.getClass().getDeclaredField(field);
            f.setAccessible(true);
            f.set(target, val);
        } catch (ReflectiveOperationException ex) {
            throw new RuntimeException(ex);
        }
    }

    private static int invokeReconcileAdditional(TradingStartupRecovery target, String primaryOwner) {
        try {
            var m = target.getClass().getDeclaredMethod("reconcileAdditionalAgentOwners", String.class);
            m.setAccessible(true);
            return (int) m.invoke(target, primaryOwner);
        } catch (ReflectiveOperationException ex) {
            throw new RuntimeException(ex);
        }
    }
}
