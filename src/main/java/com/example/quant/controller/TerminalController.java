package com.example.quant.controller;

import com.example.quant.account.OkxAccountBindingService;
import com.example.quant.agent.platform.TradingAgentRepository;
import com.example.quant.agent.platform.SingleSymbolTradeRecordRepository;
import com.example.quant.agent.platform.TradingAgentRunMode;
import com.example.quant.agent.platform.TradingAgentStatus;
import com.example.quant.auth.AuthUserContext;
import com.example.quant.config.TerminalEnvironment;
import com.example.quant.config.TradingMode;
import com.example.quant.system.TradingReadinessService;
import com.example.quant.order.PendingOrderRepository;
import java.util.Set;
import java.util.ArrayList;
import java.util.List;
import com.example.quant.agent.execution.TradeOrderRepository;
import com.example.quant.account.ExchangePositionRepository;
import com.example.quant.risk.AccountRiskGuardService;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

/** Local-only status. Switching never starts an agent or touches an exchange account. */
@RestController
public class TerminalController {
    private static final Set<String> PENDING = Set.of("PENDING_CONFIRM", "CONFIRMING", "BUDGET_RESERVED",
            "CONFIRMED", "SUBMITTING", "SUBMITTED", "UNKNOWN_SUBMIT_STATUS", "CLOSED_RECONCILING");
    private static final Set<String> MANAGED = Set.of("ENTRY_FILLED", "PROTECTION_PENDING", "PROTECTION_SUBMITTED",
            "ACTIVE", "ACTIVE_WITH_TP_WARNING", "SIDEWAYS_TIMEOUT", "SIDEWAYS_TIMEOUT_TP_ADJUSTED", "MAX_HOLD_TIMEOUT",
            "CLOSE_SUBMITTED", "PROTECTION_FAILED", "PROTECTION_REPLAN_REQUIRED", "PROTECTION_RULES_STALE",
            "EMERGENCY_ATTENTION_REQUIRED");
    private static final Set<String> ATTENTION = Set.of("PROTECTION_FAILED", "EMERGENCY_ATTENTION_REQUIRED",
            "PROTECTION_REPLAN_REQUIRED", "PROTECTION_RULES_STALE", "ACTIVE_WITH_TP_WARNING");
    private static final Set<String> UNVERIFIED = Set.of("ENTRY_FILLED", "PROTECTION_PENDING", "PROTECTION_SUBMITTED");
    private static final Set<String> UNKNOWN = Set.of("UNKNOWN_SUBMIT_STATUS", "RECONCILING", "CLOSE_SUBMIT_UNKNOWN");
    private final AccountRiskGuardService guard;
    private final TradeOrderRepository exchangeOrders;
    private final ExchangePositionRepository positions;
    private final TerminalEnvironment environment;
    private final TradingAgentRepository agents;
    private final PendingOrderRepository orders;
    private final SingleSymbolTradeRecordRepository trades;
    private final OkxAccountBindingService binding;
    private final TradingReadinessService readiness;
    @org.springframework.beans.factory.annotation.Autowired
    private com.example.quant.latency.ProtectionHeartbeat heartbeats;


    public TerminalController(TerminalEnvironment environment, TradingAgentRepository agents,
                              PendingOrderRepository orders, SingleSymbolTradeRecordRepository trades,
                              OkxAccountBindingService binding, TradingReadinessService readiness,
                              AccountRiskGuardService guard, TradeOrderRepository exchangeOrders, ExchangePositionRepository positions) {
        this.guard = guard;
        this.exchangeOrders = exchangeOrders;
        this.positions = positions;
        this.environment = environment;
        this.agents = agents;
        this.orders = orders;
        this.trades = trades;
        this.binding = binding;
        this.readiness = readiness;
    }

    public record Status(String username, TradingMode mode, boolean paired, boolean bound, String engine,
                         long running, long holding, long pending, List<String> alerts) {}

    @GetMapping("/api/quant/terminal")
    public Status status() {
        String owner = AuthUserContext.currentUsername().orElseThrow();
        String mode = environment.mode().name();
        var list = agents.findByUserNameOrderByUpdatedAtDesc(owner).stream()
                .filter(a -> a.getRunMode() != TradingAgentRunMode.PAPER).toList();
        boolean halted = guard.entriesHalted();
        var alerts = new ArrayList<String>();
        if (halted) alerts.add("EMERGENCY_STOP");
        if (orders.countByUserNameAndExchangeModeAndStatusIn(owner, mode, ATTENTION) > 0)
            alerts.add("PROTECTION_ATTENTION");
        if (trades.countProtectionUnverified(owner, mode) > 0
                || orders.countByUserNameAndExchangeModeAndStatusIn(owner, mode, UNVERIFIED) > 0)
            alerts.add("PROTECTION_UNVERIFIED");
        if (exchangeOrders.countByUserNameAndStatusInAndExchangeMode(owner, UNKNOWN, mode) > 0
                || orders.countByUserNameAndExchangeModeAndStatusIn(owner, mode, UNKNOWN) > 0)
            alerts.add("UNKNOWN_ORDER");
        if (positions.countByUserNameAndOwnershipAndExchangeMode(owner, "UNMANAGED", mode) > 0)
            alerts.add("UNMANAGED");
        if (list.stream().anyMatch(a -> a.getStatus() == TradingAgentStatus.ERROR_STOPPED))
            alerts.add("AGENT_ERROR");
        long ordinary = orders.countByUserNameAndExchangeModeAndStatusIn(owner, mode, MANAGED);
        long fixed;
        if (heartbeats == null) fixed = trades.countOpenPositions(owner, mode);
        else {
            var ids = trades.openPositionIds(owner,mode);
            fixed = ids.size();
            String health = heartbeats.status(owner,mode,ids,ordinary > 0);
            if ("UNKNOWN".equals(health) || "STALE".equals(health)) alerts.add("PROTECTION_" + health);
        }
        return new Status(owner, environment.mode(), environment.paired(), binding.status().bound(),
                halted ? "EMERGENCY_STOP" : readiness.snapshot().state().name(),
                list.stream().filter(a -> a.getStatus() == TradingAgentStatus.RUNNING).count(),
                fixed + ordinary,
                orders.countByUserNameAndExchangeModeAndStatusIn(owner, mode, PENDING)
                        + list.stream().filter(a -> a.getPendingEntryJson() != null && !a.getPendingEntryJson().isBlank()).count(), List.copyOf(alerts));
    }
}
