package com.example.quant.config;

import com.example.quant.account.OkxAccountBindingService;
import com.example.quant.account.dto.OkxAccountBindingStatus;
import com.example.quant.agent.platform.*;
import com.example.quant.auth.AuthUserContext;
import com.example.quant.controller.TerminalController;
import com.example.quant.order.PendingOrderRepository;
import com.example.quant.system.TradingReadinessService;
import java.util.List;
import com.example.quant.risk.AccountRiskGuardService;
import com.example.quant.agent.execution.TradeOrderRepository;
import com.example.quant.account.ExchangePositionRepository;
import com.example.quant.system.TradingEngineState;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class TerminalStatusTest {
    @Test void statusReadsOnlyThisOwnersOpenTradesAndReportsMissingProtectionEvidence() {
        var agents=mock(TradingAgentRepository.class);
        var orders=mock(PendingOrderRepository.class);
        var trades=mock(SingleSymbolTradeRecordRepository.class);
        var binding=mock(OkxAccountBindingService.class);
        var mode=new TradingProperties(TradingMode.DEMO,true,60,false);
        when(trades.openPositionIds("ann","DEMO")).thenReturn(List.of(41L,42L));
        when(binding.status()).thenReturn(new OkxAccountBindingStatus(true,"fixture",TradingMode.DEMO));
        var api=new TerminalController(new TerminalEnvironment(mode,true,null),agents,orders,trades,binding,
                new TradingReadinessService(),mock(AccountRiskGuardService.class),
                mock(TradeOrderRepository.class),mock(ExchangePositionRepository.class));
        var health = new com.example.quant.latency.ProtectionHeartbeat(new AgentProperties());
        org.springframework.test.util.ReflectionTestUtils.setField(api,"heartbeats",health);
        health.fixed("ann","DEMO",41L);
        health.fixed("ann","LIVE",42L);
        health.fixed("bob","DEMO",42L);
        var unknown=AuthUserContext.callAs("ann",api::status);
        assertThat(unknown.holding()).isEqualTo(2);
        assertThat(unknown.alerts()).containsExactly("PROTECTION_UNKNOWN");
        health.fixed("ann","DEMO",42L);
        assertThat(AuthUserContext.callAs("ann",api::status).alerts()).isEmpty();
        verify(trades,times(2)).openPositionIds("ann","DEMO");
        verify(agents,never()).save(any());
    }

    @Test void onlyLocalUserAndVenueDataAreCountedAndReadingDoesNotStopAnAgent() {
        var agents = mock(TradingAgentRepository.class);
        var orders = mock(PendingOrderRepository.class);
        var trades = mock(SingleSymbolTradeRecordRepository.class);
        var binding = mock(OkxAccountBindingService.class);
        var env = new TerminalEnvironment(new TradingProperties(TradingMode.LIVE, true, 90, false), true, null);
        var live = new TradingAgentEntity();
        live.setStatus(TradingAgentStatus.RUNNING);
        live.setRunMode(TradingAgentRunMode.AUTO);
        live.setPendingEntryJson("{}");
        var paper = new TradingAgentEntity();
        paper.setStatus(TradingAgentStatus.RUNNING);
        paper.setActivePositionSide("long");
        when(agents.findByUserNameOrderByUpdatedAtDesc("ann")).thenReturn(List.of(live, paper));
        when(trades.countOpenPositions("ann", "LIVE")).thenReturn(2L);
        when(orders.countByUserNameAndExchangeModeAndStatusIn(eq("ann"), eq("LIVE"), argThat(s -> s != null && s.contains("ACTIVE")))).thenReturn(3L);
        when(orders.countByUserNameAndExchangeModeAndStatusIn(eq("ann"), eq("LIVE"), argThat(s -> s != null && s.contains("SUBMITTING")))).thenReturn(1L);
        when(binding.status()).thenReturn(new OkxAccountBindingStatus(true, "unused", TradingMode.LIVE));
        var guard = mock(AccountRiskGuardService.class);
        var exchangeOrders = mock(TradeOrderRepository.class);
        var positions = mock(ExchangePositionRepository.class);
        var readiness = new TradingReadinessService();
        readiness.update(TradingEngineState.READY, "STARTED");
        var api = new TerminalController(env, agents, orders, trades, binding, readiness, guard, exchangeOrders, positions);
        assertThatThrownBy(api::status).isInstanceOf(java.util.NoSuchElementException.class);
        var view = AuthUserContext.callAs("ann", api::status);
        assertThat(view.mode()).isEqualTo(TradingMode.LIVE);
        assertThat(view.username()).isEqualTo("ann");
        assertThat(view.running()).isOne();
        assertThat(view.holding()).isEqualTo(5);
        assertThat(view.pending()).isEqualTo(2);
        assertThat(live.getStatus()).isEqualTo(TradingAgentStatus.RUNNING);
        verify(agents).findByUserNameOrderByUpdatedAtDesc("ann");
        verifyNoMoreInteractions(agents);
        assertThat(view.engine()).isEqualTo("READY");
        assertThat(view.alerts()).isEmpty();

        when(guard.entriesHalted()).thenReturn(true);
        when(orders.countByUserNameAndExchangeModeAndStatusIn(eq("ann"), eq("LIVE"),
                argThat(s -> s != null && s.contains("PROTECTION_FAILED") && !s.contains("ACTIVE")))).thenReturn(1L);
        when(exchangeOrders.countByUserNameAndStatusInAndExchangeMode(eq("ann"),
                argThat(s -> s != null && s.contains("CLOSE_SUBMIT_UNKNOWN")),eq("LIVE"))).thenReturn(2L);
        when(positions.countByUserNameAndOwnershipAndExchangeMode("ann","UNMANAGED","LIVE")).thenReturn(1L);
        var halted = AuthUserContext.callAs("ann", api::status);
        assertThat(halted.engine()).isEqualTo("EMERGENCY_STOP");
        assertThat(halted.alerts()).containsExactly("EMERGENCY_STOP", "PROTECTION_ATTENTION", "UNKNOWN_ORDER", "UNMANAGED");
        assertThat(halted.running()).isOne();
        reset(guard, orders, exchangeOrders, positions);
        when(trades.countProtectionUnverified("ann","LIVE")).thenReturn(1L);
        live.setStatus(TradingAgentStatus.ERROR_STOPPED);
        var attention = AuthUserContext.callAs("ann", api::status);
        assertThat(attention.alerts()).containsExactly("PROTECTION_UNVERIFIED","AGENT_ERROR");
        assertThat(attention.running()).isZero();
        verify(agents, never()).save(any());
    }
}
