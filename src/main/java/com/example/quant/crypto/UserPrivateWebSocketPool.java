package com.example.quant.crypto;

import com.example.quant.account.OkxAccountBindingService;
import com.example.quant.agent.platform.TradingAgentEntity;
import com.example.quant.agent.platform.TradingAgentRepository;
import com.example.quant.agent.platform.TradingAgentRunMode;
import com.example.quant.agent.platform.TradingAgentStatus;
import com.example.quant.account.OkxAccountBoundEvent;
import com.example.quant.account.OkxAccountUnboundEvent;
import com.example.quant.account.ClosePositionRecordRepository;
import com.example.quant.account.ExchangePositionRepository;
import com.example.quant.agent.platform.TradingAgentMode;
import com.example.quant.order.PendingOrderRepository;
import com.example.quant.realtime.live.PrivateAccountSnapshots;
import com.example.quant.realtime.live.PrivateSocketWorkers;
import com.example.quant.system.SystemControlService;
import com.example.quant.config.OkxProperties;
import com.example.quant.config.TradingMode;
import com.example.quant.config.TradingProperties;
import com.example.quant.okxtrade.OkxOrderEventService;
import com.example.quant.system.OkxRuntimeReconciliationService;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Clock;
import java.time.Instant;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Collectors;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

/**
 * Multi-user dynamic private WebSocket connection pool.
 * Maintains isolated private WS sessions for active non-PAPER users and unresolved exchange exposure.
 * A failure or credential revocation on one user's session never impacts any other user.
 */
@Service
public class UserPrivateWebSocketPool {
    private static final List<String> PENDING = List.of("BUDGET_RESERVED","CONFIRMING","SUBMITTING",
            "UNKNOWN_SUBMIT_STATUS","SUBMITTED","ENTRY_FILLED","PROTECTION_PENDING","PROTECTION_FAILED",
            "PROTECTION_REPLAN_REQUIRED","PROTECTION_RULES_STALE","CLOSE_SUBMITTED","CLOSED_RECONCILING",
            "SIDEWAYS_TIMEOUT","MAX_HOLD_TIMEOUT","EMERGENCY_ATTENTION_REQUIRED","PROTECTION_SUBMITTED",
            "ACTIVE","ACTIVE_WITH_TP_WARNING","SIDEWAYS_TIMEOUT_TP_ADJUSTED");
    private final OkxPrivateSession.Services services;
    private final TradingAgentRepository agentRepository;
    private final Map<String, OkxPrivateSession> sessions = new ConcurrentHashMap<>();
    private PrivateSocketWorkers workers;
    private PrivateAccountSnapshots snapshots;
    private SystemControlService control;
    private OkxWebSocketService primaryConnection;
    private volatile String sharedOwner;
    private ExchangePositionRepository positions;
    private PendingOrderRepository pending;
    private ClosePositionRecordRepository closes;

    @Autowired
    void configureLive(PrivateSocketWorkers workers, PrivateAccountSnapshots snapshots, SystemControlService control,
                       ExchangePositionRepository positions, PendingOrderRepository pending, ClosePositionRecordRepository closes,
                       OkxWebSocketService primaryConnection) {
        this.workers = workers;
        this.snapshots = snapshots;
        this.control = control;
        this.positions = positions;
        this.pending = pending;
        this.closes = closes;
        this.primaryConnection = primaryConnection;
    }

    @Autowired
    public UserPrivateWebSocketPool(
            TradingProperties tradingProperties,
            OkxProperties properties,
            OkxAccountBindingService binding,
            OkxSigner signer,
            ObjectMapper objectMapper,
            OkxOrderEventService orderEvents,
            OkxRuntimeReconciliationService reconciliation,
            TradingAgentRepository agentRepository
    ) {
        this(
                tradingProperties,
                properties,
                binding,
                signer,
                objectMapper,
                orderEvents,
                reconciliation,
                agentRepository,
                OkxWebSocketService::openPrivate,
                Clock.systemUTC()
        );
    }

    UserPrivateWebSocketPool(
            TradingProperties tradingProperties,
            OkxProperties properties,
            OkxAccountBindingService binding,
            OkxSigner signer,
            ObjectMapper objectMapper,
            OkxOrderEventService orderEvents,
            OkxRuntimeReconciliationService reconciliation,
            TradingAgentRepository agentRepository,
            OkxWebSocketService.Connector connector,
            Clock clock
    ) {
        this.services = new OkxPrivateSession.Services(tradingProperties == null ? TradingMode.DISABLED
                : tradingProperties.mode(), properties,binding,signer,objectMapper,orderEvents,reconciliation,connector,clock);
        this.agentRepository = agentRepository;
    }

    @Scheduled(fixedDelay = 2000L, initialDelay = 6000L)
    public void maintainPool() {
        if (!services.mode().writesEnabled()) {
            stop();
            return;
        }
        Set<String> desired = agentRepository.findByStatusOrderByUpdatedAtAsc(TradingAgentStatus.RUNNING).stream()
                .filter(agent -> agent.getRunMode() != TradingAgentRunMode.PAPER)
                .map(TradingAgentEntity::getUserName)
                .filter(u -> u != null && !u.isBlank())
                .collect(Collectors.toSet());
        for (var agent : agentRepository.findByModeAndActiveSymbolIsNotNull(TradingAgentMode.SINGLE_SYMBOL)) {
            if (agent.getRunMode() != TradingAgentRunMode.PAPER
                    && (agent.getActivePositionSide() != null || agent.getPendingEntryJson() != null))
                desired.add(agent.getUserName());
        }
        if (positions != null) {
            String mode = services.mode().name();
            positions.findByOwnershipNot("CLOSED").stream()
                    .filter(p -> mode.equals(p.getExchangeMode()) && p.getSize() != null && p.getSize().signum() != 0)
                    .forEach(p -> desired.add(p.getUserName()));
            pending.findByStatusIn(PENDING).stream().filter(p -> mode.equals(p.getExchangeMode()))
                    .forEach(p -> desired.add(p.getUserName()));
            for (String state : List.of("CLOSE_SUBMITTING","CLOSE_SUBMIT_UNKNOWN","CLOSE_SUBMITTED"))
                closes.findByStatus(state).stream().filter(c -> mode.equals(c.getExchangeMode()))
                        .forEach(c -> desired.add(c.getUserName()));
        }
        desired.removeIf(u -> u == null || u.isBlank());
        sharedOwner = desired.stream().filter(this::primary).findFirst().orElse(null);
        desired.removeIf(this::primary);
        sessions.keySet().stream().filter(user -> !desired.contains(user)).toList().forEach(this::remove);
        for (String owner : desired) {
            sessions.computeIfAbsent(owner, name -> new OkxPrivateSession(name,services,
                    () -> !primary(name),null,workers,snapshots)).maintain();
        }
    }

    private boolean primary(String user) {
        if (control == null) return false;
        var primary = control.autoTradeOwnerUsername();
        return user.equals(primary == null || primary.isBlank() ? "local-admin" : primary);
    }

    @org.springframework.context.event.EventListener
    void rebound(OkxAccountBoundEvent event) { remove(event.username()); }

    @org.springframework.context.event.EventListener
    void unbound(OkxAccountUnboundEvent event) { remove(event.username()); }

    private void remove(String user) {
        var session = sessions.remove(user);
        if (session != null) session.retire("PRIVATE_WS_RETIRED");
    }

    @jakarta.annotation.PreDestroy
    void stop() { List.copyOf(sessions.keySet()).forEach(this::remove); }

    public UserWsStatus statusForUser(String username) {
        if (username == null || username.isBlank()) {
            return new UserWsStatus("", OkxPrivateWebSocketState.DISCONNECTED.name(), "NO_USER", null);
        }
        OkxPrivateSession session = sessions.get(username.trim());
        if (session == null) {
            var primary = primaryConnection == null ? null : primaryConnection.primarySession();
            if (primary != null && primary.username().equals(username.trim())) return primary;
            return new UserWsStatus(
                    username.trim(),
                    OkxPrivateWebSocketState.DISCONNECTED.name(),
                    services.mode().writesEnabled() ? "IDLE_NO_ACTIVE_AGENT" : "TRADING_MODE_DISABLED",
                    null
            );
        }
        return session.snapshot();
    }

    public List<UserWsStatus> poolSnapshot() {
        var shared = primaryConnection == null ? null : primaryConnection.primarySession();
        return java.util.stream.Stream.concat(sessions.values().stream().filter(s -> !primary(s.owner))
                        .map(OkxPrivateSession::snapshot),
                java.util.stream.Stream.ofNullable(shared).filter(s -> s.username().equals(sharedOwner)))
                .sorted(Comparator.comparing(UserWsStatus::username))
                .toList();
    }

    public record UserWsStatus(
            String username,
            String state,
            String reason,
            Instant lastReconciliationAt
    ) {
    }

}
