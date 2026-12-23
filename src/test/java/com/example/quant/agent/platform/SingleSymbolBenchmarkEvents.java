package com.example.quant.agent.platform;

import com.example.quant.account.JpaOkxCredentialRepository;
import com.example.quant.agent.platform.SingleSymbolBenchmarkFixture.Events;
import com.example.quant.agent.platform.SingleSymbolBenchmarkFixture.Scenario;
import com.example.quant.latency.ExecutionPulse;
import com.example.quant.latency.ExecutionTelemetry;
import com.example.quant.latency.TimingStore;
import com.example.quant.realtime.event.MarketEvent;
import java.util.List;
import java.util.Map;
import static org.mockito.Mockito.*;

/** V2-only bridge. The frozen timer build must not include this file or any production V2 classes. */
final class SingleSymbolBenchmarkEvents implements Events {
    private final ExecutionPulse pulse = new ExecutionPulse();
    private final ExecutionTelemetry telemetry;
    private final Scenario fixture;

    // The timer-only reference on a current build uses the same approval query as its event counterpart.
    static void bindApproval(Scenario fixture) {
        // A display-only write does not advance the execution revision. The H2 integration
        // test verifies the actual conditional update. Keep this offline transport scoped too.
        when(fixture.agents.displayMarketScreen(anyLong(), anyString(), anyString(), anyLong(), anyString(), anyString()))
                .thenAnswer(i -> {
                    var account=fixture.all.get(i.getArgument(0));
                    if (account==null) return 0;
                    var a=account.a;
                    return a.getUserName().equals(i.getArgument(1)) && a.getActiveSymbol().equals(i.getArgument(2))
                            && a.getRevision()==i.<Long>getArgument(3) && a.getMode()==TradingAgentMode.SINGLE_SYMBOL
                            && (a.getRunMode()==TradingAgentRunMode.AUTO || a.getRunMode()==TradingAgentRunMode.PAPER)
                            && a.getArchivedAt()==null && a.getStatus()==TradingAgentStatus.RUNNING && !a.isExitOnly()
                            && a.getPendingEntryJson()==null
                            && (a.getActivePositionSide()==null || a.getActivePositionSide().isBlank()) ? 1 : 0;
                });
        when(fixture.agents.fixedApprovalRevision(anyLong(),anyString(),anyString())).thenAnswer(i -> {
            var a = fixture.all.get(i.getArgument(0)).a;
            return a.getStatus() == TradingAgentStatus.RUNNING && a.getPendingEntryJson() == null
                    && a.getUserName().equals(i.getArgument(1)) && a.getActiveSymbol().equals(i.getArgument(2))
                    && a.getArchivedAt() == null && !a.isExitOnly() && a.getRunMode() == TradingAgentRunMode.AUTO
                    && a.getMode() == TradingAgentMode.SINGLE_SYMBOL
                    && (a.getActivePositionSide() == null || a.getActivePositionSide().isBlank())
                    ? java.util.Optional.of(a.getRevision()) : java.util.Optional.empty();
        });
    }

    SingleSymbolBenchmarkEvents(Scenario fixture) {
        this.fixture = fixture;
        var bindings = mock(JpaOkxCredentialRepository.class);
        when(bindings.activeBindingIds(anyString())).thenReturn(List.of(7L));
        telemetry = new ExecutionTelemetry(pulse, fixture.settings, mock(TimingStore.class)) {
            @Override public ExecutionPulse.Window begin(ExecutionPulse.Trigger event, String owner,
                                                         Long id, String symbol, boolean protection) {
                fixture.enter(id);
                var window = super.begin(event, owner, id, symbol, protection);
                return () -> {
                    try { window.close(); }
                    finally { fixture.leave(id); }
                };
            }
            @Override public void queue(String name, int active, int size, int capacity) {
                if ("single_entry".equals(name) && !fixture.registration && !fixture.protectionRound)
                    fixture.maxActive.accumulateAndGet(active, Math::max);
                super.queue(name, active, size, capacity);
            }
            @Override public void count(String code) {
                if (code.endsWith("_failed") || code.endsWith("_failure") || code.endsWith("_overflow"))
                    fixture.failure.set(code);
                super.count(code);
            }
        };
        SingleSymbolBenchmarkFixture.set(fixture.gateway, "pulse", pulse);
        SingleSymbolBenchmarkFixture.set(fixture.gateway,"accountLock",
                org.springframework.test.util.ReflectionTestUtils.getField(fixture.engine,"accountLock"));
        fixture.engine.configureDispatch(pulse, bindings);
    }

    @Override public void publish(MarketEvent event, long receivedNanos) {
        pulse.market(event, receivedNanos);
    }

    @Override public Map<String, Double> stages(SingleSymbolBenchmarkFixture.Account account) {
        return telemetry.snapshot(account.a.getUserName(), null).traces().stream()
                .filter(t -> account.a.getId().equals(t.agentId()) && "BOOK".equals(t.cause()))
                .findFirst().orElseThrow().stages();
    }

    @Override public void close() {
        fixture.engine.shutdownDispatch();
        telemetry.close();
    }
}
