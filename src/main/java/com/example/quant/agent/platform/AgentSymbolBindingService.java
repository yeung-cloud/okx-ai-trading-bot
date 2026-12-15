package com.example.quant.agent.platform;

import com.example.quant.account.ExchangePositionRepository;
import com.example.quant.agent.market.OrderBookLiquidityService;
import com.example.quant.agent.market.OrderBookLiquiditySnapshot;
import com.example.quant.config.SingleSymbolProperties;
import com.example.quant.observability.OpportunitySnapshotItemEntity;
import com.example.quant.observability.OpportunitySnapshotItemRepository;
import com.example.quant.order.OrderStatus;
import com.example.quant.order.PendingOrderEntity;
import com.example.quant.order.PendingOrderRepository;
import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * P3 单币 Agent 绑定服务：
 * <ul>
 *   <li>绑定/解绑/续期 + 审计日志 {@code agent_symbol_binding_log}</li>
 *   <li>绑定前强制流动性校验（24h 成交额、点差、深度）</li>
 *   <li>数据库唯一约束 {@code (user_name, active_symbol)} 兜底防并发双绑</li>
 *   <li>单币 Agent 固定 {@code maxOpenPositions = 1}</li>
 *   <li>解绑前检查持仓/挂单，有持仓时进入 {@code exitOnly = true}（只管理平仓）</li>
 * </ul>
 */
@Service
public class AgentSymbolBindingService {
    private String exchangeMode = "UNKNOWN";

    @org.springframework.beans.factory.annotation.Autowired
    void configureExchangeMode(com.example.quant.config.TradingProperties properties) {
        exchangeMode = properties.mode().name();
    }

    private static final Logger log = LoggerFactory.getLogger(AgentSymbolBindingService.class);
    private static final Set<String> ACTIVE_ORDER_STATUSES = Set.of(
            OrderStatus.PENDING_CONFIRM.name(),
            OrderStatus.BUDGET_RESERVED.name(),
            OrderStatus.CONFIRMING.name(),
            OrderStatus.SUBMITTING.name(),
            OrderStatus.UNKNOWN_SUBMIT_STATUS.name(),
            OrderStatus.SUBMITTED.name(),
            OrderStatus.PROTECTION_SUBMITTED.name(),
            OrderStatus.ACTIVE.name(),
            OrderStatus.ACTIVE_WITH_TP_WARNING.name(),
            OrderStatus.SIDEWAYS_TIMEOUT_TP_ADJUSTED.name()
    );

    public interface BindingChangeListener {
        void onBindingsChanged(Set<String> activeSymbols);
    }

    public record LiquiditySnapshot(BigDecimal volume24hUsdt, BigDecimal spreadBps, BigDecimal depthUsdt, String error) {
        public static LiquiditySnapshot ok(BigDecimal vol, BigDecimal spread, BigDecimal depth) {
            return new LiquiditySnapshot(vol, spread, depth, null);
        }

        public static LiquiditySnapshot unavailable(String reason) {
            return new LiquiditySnapshot(null, null, null, reason);
        }
    }

    @FunctionalInterface
    public interface LiquidityProvider {
        LiquiditySnapshot fetch(String symbol);
    }

    public record BindRequest(
            String symbol,
            Integer ttlMinutes,
            String source,
            Long snapshotId,
            BigDecimal volume24hUsdt,
            BigDecimal tpPct,
            BigDecimal tpAtrMult,
            BigDecimal slPct,
            BigDecimal slAtrMult,
            Integer maxHoldMinutes,
            Integer cooldownSeconds,
            Integer signalTtlSeconds
    ) {
    }

    public record BindResult(
            boolean success,
            String status,
            String reason,
            TradingAgentEntity agent
    ) {
        public static BindResult ok(String status, TradingAgentEntity agent) {
            return new BindResult(true, status, null, agent);
        }

        public static BindResult rejected(String reason) {
            return new BindResult(false, "REJECTED", reason, null);
        }
    }

    @Autowired
    private ExitPolicyResolver exitPolicies = new ExitPolicyResolver();
    private final TradingAgentRepository agentRepository;
    private final AgentSymbolBindingLogRepository logRepository;
    private final SingleSymbolProperties properties;
    private final ExchangePositionRepository exchangePositionRepository;
    private final PendingOrderRepository pendingOrderRepository;
    private final OpportunitySnapshotItemRepository snapshotItemRepository;
    private final OrderBookLiquidityService orderBookLiquidityService;
    private final List<BindingChangeListener> listeners = new CopyOnWriteArrayList<>();
    private volatile LiquidityProvider customLiquidityProvider;

    @Autowired
    public AgentSymbolBindingService(
            TradingAgentRepository agentRepository,
            AgentSymbolBindingLogRepository logRepository,
            SingleSymbolProperties properties,
            @Autowired(required = false) ExchangePositionRepository exchangePositionRepository,
            @Autowired(required = false) PendingOrderRepository pendingOrderRepository,
            @Autowired(required = false) OpportunitySnapshotItemRepository snapshotItemRepository,
            @Autowired(required = false) OrderBookLiquidityService orderBookLiquidityService
    ) {
        this.agentRepository = agentRepository;
        this.logRepository = logRepository;
        this.properties = properties == null ? new SingleSymbolProperties() : properties;
        this.exchangePositionRepository = exchangePositionRepository;
        this.pendingOrderRepository = pendingOrderRepository;
        this.snapshotItemRepository = snapshotItemRepository;
        this.orderBookLiquidityService = orderBookLiquidityService;
    }

    public void addBindingChangeListener(BindingChangeListener listener) {
        if (listener != null) {
            listeners.add(listener);
        }
    }

    public void notifyBindingsChanged() {
        notifyListeners();
    }

    void setCustomLiquidityProvider(LiquidityProvider provider) {
        this.customLiquidityProvider = provider;
    }

    public BindResult bind(String userName, Long agentId, BindRequest req) {
        if (req == null || req.symbol() == null || req.symbol().isBlank()) {
            return BindResult.rejected("SYMBOL_REQUIRED");
        }
        String symbol = req.symbol().trim().toUpperCase(Locale.ROOT);
        if (!symbol.endsWith("-USDT-SWAP")) {
            return BindResult.rejected("UNSUPPORTED_SYMBOL:" + symbol);
        }

        TradingAgentEntity agent = agentRepository.findByIdAndUserName(agentId, userName)
                .orElse(null);
        if (agent == null) {
            return BindResult.rejected("AGENT_NOT_FOUND");
        }

        if ((agent.getActivePositionSide() != null || agent.getPendingEntryJson() != null)
                && !symbol.equalsIgnoreCase(agent.getActiveSymbol())) {
            return BindResult.rejected("ACTIVE_TRADE_EXISTS");
        }
        // 检查同账户最大活跃单币 Agent 数量
        boolean alreadyActive = agent.getMode() == TradingAgentMode.SINGLE_SYMBOL && agent.getActiveSymbol() != null;
        if (!alreadyActive) {
            long currentActive = agentRepository.countByUserNameAndModeAndActiveSymbolIsNotNull(
                    userName, TradingAgentMode.SINGLE_SYMBOL);
            if (currentActive >= properties.maxActiveAgents()) {
                return BindResult.rejected("MAX_ACTIVE_SINGLE_SYMBOL_AGENTS_REACHED:" + properties.maxActiveAgents());
            }
        }

        // 绑定前流动性硬校验
        String liqDeny = checkLiquidity(symbol, req.volume24hUsdt());
        if (liqDeny != null) {
            recordLog(agentId, userName, symbol, "BIND_REJECTED", req.source(), req.snapshotId(), liqDeny, null);
            return BindResult.rejected(liqDeny);
        }

        // 检查同账户唯一性（先软查，再由 DB 唯一约束 uk_trading_agent_user_active_symbol 并发兜底）
        Optional<TradingAgentEntity> existingOwner = agentRepository.findByUserNameAndActiveSymbol(userName, symbol);
        if (existingOwner.isPresent() && !existingOwner.get().getId().equals(agentId)) {
            String reason = "SYMBOL_ALREADY_BOUND_TO_AGENT:" + existingOwner.get().getId();
            recordLog(agentId, userName, symbol, "BIND_REJECTED", req.source(), req.snapshotId(), reason, null);
            return BindResult.rejected(reason);
        }

        Integer snapshotRank = resolveSnapshotRank(req.snapshotId(), symbol);
        Instant now = Instant.now();
        Instant expiresAt;
        if (req.ttlMinutes() != null && req.ttlMinutes() <= 0) {
            expiresAt = null; // 实时常驻单币模式：不设过期时间
        } else {
            int ttl = req.ttlMinutes() != null && req.ttlMinutes() > 0
                    ? req.ttlMinutes() : properties.bindDefaultTtlMinutes();
            expiresAt = ttl > 0 ? now.plus(Duration.ofMinutes(ttl)) : null;
        }

        agent.setMode(TradingAgentMode.SINGLE_SYMBOL);
        agent.setSymbol(symbol);
        agent.setActiveSymbol(symbol);
        agent.setMaxOpenPositions(1); // 单币模式固定为 1
        agent.setBoundAt(now);
        agent.setBindExpiresAt(expiresAt);
        agent.setBindSource(req.source() == null || req.source().isBlank() ? "MANUAL" : req.source().trim().toUpperCase(Locale.ROOT));
        agent.setBindSnapshotId(req.snapshotId());
        agent.setBindSnapshotRank(snapshotRank);
        if (req.tpPct() != null) agent.setTpPct(req.tpPct());
        if (req.tpAtrMult() != null) agent.setTpAtrMult(req.tpAtrMult());
        if (req.slPct() != null) {
            agent.setSlPct(req.slPct());
            if (agent.getRunMode() == TradingAgentRunMode.AUTO && req.slPct().signum() > 0) {
                exitPolicies.setLegacyRisk(agent, symbol, req.slPct());
            }
        }
        if (req.slAtrMult() != null) agent.setSlAtrMult(req.slAtrMult());
        if (req.maxHoldMinutes() != null && req.maxHoldMinutes() > 0) agent.setMaxHoldMinutes(req.maxHoldMinutes());
        if (req.cooldownSeconds() != null && req.cooldownSeconds() >= 0) agent.setCooldownSeconds(req.cooldownSeconds());
        if (req.signalTtlSeconds() != null && req.signalTtlSeconds() > 0) agent.setSignalTtlSeconds(req.signalTtlSeconds());
        agent.setExitOnly(false);
        agent.setStatus(TradingAgentStatus.RUNNING);
        agent.setUpdatedAt(now);

        try {
            agentRepository.saveAndFlush(agent);
        } catch (DataIntegrityViolationException ex) {
            return BindResult.rejected("SYMBOL_CONCURRENT_BIND_CONFLICT:" + symbol);
        }

        recordLog(agentId, userName, symbol, "BOUND", agent.getBindSource(), req.snapshotId(), "OK", expiresAt);
        notifyListeners();
        return BindResult.ok("BOUND", agent);
    }

    @Transactional
    public BindResult renew(String userName, Long agentId, int additionalMinutes) {
        TradingAgentEntity agent = agentRepository.findByIdAndUserName(agentId, userName).orElse(null);
        if (agent == null || agent.getMode() != TradingAgentMode.SINGLE_SYMBOL || agent.getActiveSymbol() == null) {
            return BindResult.rejected("AGENT_NOT_BOUND");
        }
        Instant now = Instant.now();
        Instant base = agent.getBindExpiresAt() != null && agent.getBindExpiresAt().isAfter(now)
                ? agent.getBindExpiresAt() : now;
        Instant nextExpiry = base.plus(Duration.ofMinutes(Math.max(5, additionalMinutes)));
        agent.setBindExpiresAt(nextExpiry);
        agent.setExitOnly(false);
        agent.setUpdatedAt(now);
        agentRepository.save(agent);
        recordLog(agentId, userName, agent.getActiveSymbol(), "RENEWED", agent.getBindSource(),
                agent.getBindSnapshotId(), "RENEWED_BY_" + additionalMinutes + "M", nextExpiry);
        return BindResult.ok("RENEWED", agent);
    }

    @Transactional
    public BindResult unbind(String userName, Long agentId, String reason) {
        TradingAgentEntity agent = agentRepository.findByIdAndUserName(agentId, userName).orElse(null);
        if (agent == null || agent.getActiveSymbol() == null) {
            return BindResult.rejected("AGENT_NOT_BOUND");
        }
        String symbol = agent.getActiveSymbol();
        Instant now = Instant.now();

        // 若当前仍有持仓或未完结订单，不得直接丢弃，进入只管理平仓状态
        if (agent.getActivePositionSide() != null || agent.getPendingEntryJson() != null || hasOpenPositionOrActiveOrder(userName, symbol)) {
            agent.setExitOnly(true);
            agent.setUpdatedAt(now);
            agentRepository.save(agent);
            recordLog(agentId, userName, symbol, "UNBIND_DEFERRED_EXIT_ONLY", agent.getBindSource(),
                    agent.getBindSnapshotId(), reason == null ? "OPEN_POSITION_EXISTS" : reason, agent.getBindExpiresAt());
            return BindResult.ok("EXIT_ONLY", agent);
        }

        agent.setActiveSymbol(null);
        agent.setExitOnly(false);
        agent.setStatus(TradingAgentStatus.PAUSED);
        agent.setUpdatedAt(now);
        agentRepository.saveAndFlush(agent);
        recordLog(agentId, userName, symbol, "UNBOUND", agent.getBindSource(),
                agent.getBindSnapshotId(), reason == null ? "MANUAL_UNBIND" : reason, null);
        notifyListeners();
        return BindResult.ok("UNBOUND", agent);
    }

    @Scheduled(fixedDelay = 30_000L, initialDelay = 30_000L)
    public void scheduledAutoUnbindCheck() {
        if (!properties.enabled()) {
            return;
        }
        processAutoUnbinds(Instant.now());
    }

    @Transactional
    public int processAutoUnbinds(Instant now) {
        List<TradingAgentEntity> boundAgents = agentRepository.findByModeAndActiveSymbolIsNotNull(
                TradingAgentMode.SINGLE_SYMBOL);
        int processed = 0;
        Duration noSignalLimit = Duration.ofHours(properties.autoUnbind().noSignalHours());
        for (TradingAgentEntity agent : boundAgents) {
            String autoReason = null;
            if (agent.isExitOnly()) {
                autoReason = "EXIT_ONLY_CLEANUP";
            } else if ("AGENT_FORM".equals(agent.getBindSource()) && agent.getBindExpiresAt() == null) {
                continue;
            } else if (agent.getBindExpiresAt() != null && !agent.getBindExpiresAt().isAfter(now)) {
                autoReason = "BIND_TTL_EXPIRED";
            } else {
                Instant activityBase = agent.getLastRunAt() != null ? agent.getLastRunAt() : agent.getBoundAt();
                if (activityBase != null && Duration.between(activityBase, now).compareTo(noSignalLimit) >= 0) {
                    autoReason = "NO_SIGNAL_TIMEOUT_" + properties.autoUnbind().noSignalHours() + "H";
                }
            }
            if (autoReason != null) {
                BindResult res = unbind(agent.getUserName(), agent.getId(), autoReason);
                if (res.success()) {
                    processed++;
                }
            }
        }
        return processed;
    }

    public Set<String> activeBoundSymbols() {
        return agentRepository.findByModeAndActiveSymbolIsNotNull(TradingAgentMode.SINGLE_SYMBOL).stream()
                .map(TradingAgentEntity::getActiveSymbol)
                .filter(s -> s != null && !s.isBlank())
                .collect(java.util.stream.Collectors.toSet());
    }

    public List<AgentSymbolBindingLogEntity> bindingLogs(Long agentId) {
        return logRepository.findByAgentIdOrderByCreatedAtDesc(agentId);
    }

    private String checkLiquidity(String symbol, BigDecimal providedVolume24h) {
        SingleSymbolProperties.BindLiquidityCheck cfg = properties.bindLiquidityCheck();
        LiquiditySnapshot snap = fetchLiquidity(symbol, providedVolume24h);
        if (snap == null || snap.error() != null) {
            return "LIQUIDITY_UNAVAILABLE:" + (snap == null ? "NULL" : snap.error());
        }
        if (snap.volume24hUsdt() != null && cfg.min24hVolumeUsdt() != null
                && snap.volume24hUsdt().compareTo(cfg.min24hVolumeUsdt()) < 0) {
            return "LIQUIDITY_VOLUME_24H_BELOW_" + cfg.min24hVolumeUsdt().toPlainString();
        }
        if (snap.spreadBps() == null || (cfg.maxSpreadBps() != null && snap.spreadBps().compareTo(cfg.maxSpreadBps()) > 0)) {
            return "LIQUIDITY_SPREAD_ABOVE_" + (cfg.maxSpreadBps() == null ? "LIMIT" : cfg.maxSpreadBps().toPlainString());
        }
        if (snap.depthUsdt() == null || (cfg.minDepthUsdt() != null && snap.depthUsdt().compareTo(cfg.minDepthUsdt()) < 0)) {
            return "LIQUIDITY_DEPTH_BELOW_" + (cfg.minDepthUsdt() == null ? "LIMIT" : cfg.minDepthUsdt().toPlainString());
        }
        return null;
    }

    private LiquiditySnapshot fetchLiquidity(String symbol, BigDecimal providedVolume24h) {
        if (customLiquidityProvider != null) {
            return customLiquidityProvider.fetch(symbol);
        }
        if (orderBookLiquidityService == null) {
            return LiquiditySnapshot.unavailable("ORDER_BOOK_SERVICE_MISSING");
        }
        try {
            OrderBookLiquiditySnapshot book = orderBookLiquidityService.snapshot(symbol);
            if (book == null || !book.tradable()) {
                return LiquiditySnapshot.unavailable(book == null ? "EMPTY_BOOK" : book.denyReason());
            }
            BigDecimal minDepth = book.bidDepthUsdt() == null || book.askDepthUsdt() == null
                    ? BigDecimal.ZERO : book.bidDepthUsdt().min(book.askDepthUsdt());
            return LiquiditySnapshot.ok(providedVolume24h, book.spreadBps(), minDepth);
        } catch (RuntimeException ex) {
            return LiquiditySnapshot.unavailable(ex.getMessage());
        }
    }

    private boolean hasOpenPositionOrActiveOrder(String userName, String symbol) {
        if (exchangePositionRepository != null) {
            boolean hasPos = exchangePositionRepository.findByUserName(userName).stream()
                    .filter(p -> exchangeMode.equals(p.getExchangeMode()))
                    .anyMatch(p -> symbol.equalsIgnoreCase(p.getInstId())
                            && !"CLOSED".equalsIgnoreCase(p.getOwnership())
                            && p.getSize() != null && p.getSize().signum() != 0);
            if (hasPos) {
                return true;
            }
        }
        if (pendingOrderRepository != null) {
            List<PendingOrderEntity> active = pendingOrderRepository.findByStatusIn(ACTIVE_ORDER_STATUSES);
            return active.stream().anyMatch(o -> exchangeMode.equals(o.getExchangeMode()) && userName.equals(o.getUserName())
                    && symbol.equalsIgnoreCase(o.getInstId()));
        }
        return false;
    }

    private Integer resolveSnapshotRank(Long snapshotId, String symbol) {
        if (snapshotId == null || snapshotItemRepository == null) {
            return null;
        }
        return snapshotItemRepository.findBySnapshotIdOrderByRankNoAsc(snapshotId).stream()
                .filter(i -> symbol.equalsIgnoreCase(i.getInstId()))
                .map(OpportunitySnapshotItemEntity::getRankNo)
                .findFirst()
                .orElse(null);
    }

    private void recordLog(Long agentId, String userName, String symbol, String action,
                           String source, Long snapshotId, String reason, Instant expiresAt) {
        AgentSymbolBindingLogEntity entry = new AgentSymbolBindingLogEntity();
        entry.setAgentId(agentId);
        entry.setUserName(userName);
        entry.setSymbol(symbol);
        entry.setAction(action);
        entry.setSource(source);
        entry.setSnapshotId(snapshotId);
        entry.setReason(reason);
        entry.setBindExpiresAt(expiresAt);
        entry.setCreatedAt(Instant.now());
        logRepository.save(entry);
    }

    private void notifyListeners() {
        if (listeners.isEmpty()) {
            return;
        }
        Set<String> active = activeBoundSymbols();
        for (BindingChangeListener listener : listeners) {
            try {
                listener.onBindingsChanged(active);
            } catch (RuntimeException ex) {
                log.warn("BindingChangeListener failed: {}", ex.getMessage());
            }
        }
    }
}
