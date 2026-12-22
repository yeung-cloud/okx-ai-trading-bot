package com.example.quant.agent.platform;

import com.example.quant.account.OkxCredentialStore;
import com.example.quant.ai.UserLlmProfileService;
import com.example.quant.auth.AuthUserContext;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class TradingAgentService {
    public static final int MAX_AGENTS_PER_USER = 5;
    public static final int PLATFORM_HARD_MAX_LEVERAGE = 100;
    public static final int PLATFORM_HARD_MAX_POSITIONS = 3;
    public static final BigDecimal PLATFORM_HARD_MAX_DAILY_LOSS_PCT = new BigDecimal("5.0");
    public static final BigDecimal PLATFORM_MIN_BUDGET_USDT = new BigDecimal("10");

    private static final TypeReference<List<AgentRunStep>> STEP_LIST_TYPE = new TypeReference<>() {};

    private final TradingAgentRepository agentRepository;
    private final AgentRunRepository runRepository;
    private final UserLlmProfileService llmProfileService;
    private final OkxCredentialStore okxCredentialStore;
    private final ObjectMapper objectMapper;
    private AgentSymbolBindingService bindingService;
    @Autowired private com.example.quant.config.TradingProperties tradingSettings;
    private SingleSymbolTradeRecordRepository tradeRecords;
    private SingleSymbolProtectionLegRepository protectionLegs;
    private ExitPolicyResolver exitPolicies = new ExitPolicyResolver();

    @org.springframework.beans.factory.annotation.Autowired
    void configureExitPolicies(ExitPolicyResolver exitPolicies) {
        this.exitPolicies = exitPolicies;
    }

    @Autowired
    void configurePositionRepositories(SingleSymbolTradeRecordRepository tradeRecords,
                                       SingleSymbolProtectionLegRepository protectionLegs) {
        this.tradeRecords = tradeRecords;
        this.protectionLegs = protectionLegs;
    }

    private TradingAgentView toView(TradingAgentEntity entity) {
        String side = entity.getActivePositionSide();
        if (side == null || side.isBlank() || tradeRecords == null || protectionLegs == null) {
            return TradingAgentView.from(entity, exitPolicies);
        }
        return tradeRecords.findFirstByAgentIdAndStatusOrderByOpenedAtDesc(entity.getId(), "OPEN")
                .map(trade -> TradingAgentView.from(entity, exitPolicies, trade,
                        protectionLegs.findByTradeIdOrderByGenerationAsc(trade.getId())))
                .orElseGet(() -> TradingAgentView.from(entity, exitPolicies));
    }

    public ExitPolicyResolver.Resolved exitPolicyDefaults(String symbol) {
        return exitPolicies.describe(Map.of(), normalizeSingleSymbol(symbol));
    }

    public ExitCostMigrationReport exitCostReportForCurrentUser() {
        String owner = AuthUserContext.currentUsername()
                .orElseThrow(() -> new IllegalStateException("Authenticated account required"));
        var agents = agentRepository.findByUserNameOrderByUpdatedAtDesc(owner);
        return ExitCostMigrationReport.forAgents(agents, exitPolicies);
    }

    @org.springframework.beans.factory.annotation.Autowired
    private SingleSymbolManualClose singleSymbolManualClose;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void configureBindingService(AgentSymbolBindingService bindingService) {
        this.bindingService = bindingService;
    }

    public TradingAgentService(
            TradingAgentRepository agentRepository,
            AgentRunRepository runRepository,
            UserLlmProfileService llmProfileService,
            OkxCredentialStore okxCredentialStore,
            ObjectMapper objectMapper
    ) {
        this.agentRepository = agentRepository;
        this.runRepository = runRepository;
        this.llmProfileService = llmProfileService;
        this.okxCredentialStore = okxCredentialStore;
        this.objectMapper = objectMapper;
    }

    public List<AgentTemplateView> listTemplates() {
        return Arrays.stream(TradingAgentTemplate.values())
                .map(AgentTemplateView::from)
                .toList();
    }

    @Transactional(readOnly = true)
    public List<TradingAgentView> listForCurrentUser() {
        return listForUser(currentUsername());
    }

    @Transactional(readOnly = true)
    public List<TradingAgentView> listForUser(String username) {
        return agentRepository.findByUserNameOrderByUpdatedAtDesc(normalizeUsername(username)).stream()
                .map(this::toView)
                .toList();
    }

    @Transactional(readOnly = true)
    public TradingAgentView getForCurrentUser(Long id) {
        return toView(requireOwned(currentUsername(), id));
    }

    @Transactional
    public TradingAgentView saveForCurrentUser(SaveTradingAgentRequest request) {
        return saveForUser(currentUsername(), request);
    }

    @Transactional
    public TradingAgentView saveForUser(String username, SaveTradingAgentRequest request) {
        if (request == null) {
            throw new IllegalArgumentException("Agent 配置不能为空");
        }
        String owner = normalizeUsername(username);
        String name = requireText(request.name(), "Agent 名称不能为空", 128);
        boolean hasExplicitTemplate = request.templateCode() != null && !request.templateCode().isBlank();
        TradingAgentTemplate template = hasExplicitTemplate
                ? TradingAgentTemplate.parse(request.templateCode())
                : TradingAgentTemplate.TREND_BALANCED;
        String effectiveTemplateCode = hasExplicitTemplate ? template.name() : "SINGLE_SYMBOL_REALTIME";
        TradingAgentRunMode runMode = parseRunMode(request.runMode());
        TradingAgentDirection direction = parseDirection(request.directionPreference(), TradingAgentDirection.BOTH);

        BigDecimal budget = request.allocatedBudgetUsdt() != null ? request.allocatedBudgetUsdt() : new BigDecimal("50");
        if (budget.compareTo(PLATFORM_MIN_BUDGET_USDT) < 0) {
            throw new IllegalArgumentException("固定保证金不能低于 10 USDT");
        }
        String singleSymbol = normalizeSingleSymbol(request.symbol());
        int maxPositions = singleSymbol != null ? 1 : clamp(
                request.maxOpenPositions() != null ? request.maxOpenPositions() : 1,
                1, PLATFORM_HARD_MAX_POSITIONS
        );
        int maxLeverage = clamp(
                request.maxLeverage() != null ? request.maxLeverage() : 5,
                1, PLATFORM_HARD_MAX_LEVERAGE
        );
        int minTotalScore = clamp(
                request.minTotalScore() != null ? request.minTotalScore() : 60,
                40, 95
        );
        int minFinalRankScore = clamp(
                request.minFinalRankScore() != null ? request.minFinalRankScore() : 60,
                40, 95
        );
        BigDecimal maxDailyLoss = clampDecimal(
                request.maxDailyLossPct() != null ? request.maxDailyLossPct() : new BigDecimal("4.0"),
                new BigDecimal("0.5"), PLATFORM_HARD_MAX_DAILY_LOSS_PCT
        );

        Instant now = Instant.now();
        TradingAgentEntity entity;
        if (request.id() != null) {
            entity = requireOwned(owner, request.id());
            if (entity.getActivePositionSide() != null || entity.getPendingEntryJson() != null) {
                if (entity.getRunMode() != runMode || !java.util.Objects.equals(entity.getActiveSymbol(), singleSymbol)) {
                    throw new IllegalArgumentException("持仓或开仓委托处理中，暂不能更改绑定合约和运行模式");
                }
            }
        } else {
            if (agentRepository.countByUserName(owner) >= MAX_AGENTS_PER_USER) {
                throw new IllegalArgumentException("每个账号最多创建 " + MAX_AGENTS_PER_USER + " 个交易 Agent");
            }
            entity = new TradingAgentEntity();
            entity.setUserName(owner);
            entity.setStatus(TradingAgentStatus.PAUSED);
            entity.setVersionNo(1);
            entity.setCreatedAt(now);
        }

        // 只有主动新建或更换研究绑定时才校验归属。已保存的历史绑定不参与启停或交易决策。
        if (request.llmProfileId() != null && !request.llmProfileId().equals(entity.getLlmProfileId())
                && !llmProfileService.ownsProfile(owner, request.llmProfileId())) {
            throw new IllegalArgumentException("所选大模型 API 配置不存在");
        }
        if (request.id() != null) entity.setVersionNo(entity.getVersionNo() + 1);
        entity.setName(name);
        entity.setTemplateCode(effectiveTemplateCode);
        entity.setRunMode(runMode);
        entity.setLlmProfileId(request.llmProfileId());
        entity.setAllocatedBudgetUsdt(budget);
        entity.setMaxOpenPositions(maxPositions);
        entity.setMaxLeverage(maxLeverage);
        entity.setMinTotalScore(minTotalScore);
        entity.setMinFinalRankScore(minFinalRankScore);
        entity.setMaxDailyLossPct(maxDailyLoss);
        entity.setDirectionPreference(direction);
        if (request.entryDirection() != null) entity.setEntryDirection(request.entryDirection());
        entity.setSymbolWhitelist(singleSymbol != null ? singleSymbol : normalizeSymbolList(request.symbolWhitelist()));
        entity.setSymbolBlacklist(normalizeSymbolList(request.symbolBlacklist()));
        String prompt = request.systemPrompt() == null || request.systemPrompt().isBlank()
                ? (hasExplicitTemplate ? template.defaultSystemPrompt() : "")
                : request.systemPrompt().trim();
        entity.setSystemPrompt(prompt);
        entity.setToolCallingEnabled(request.toolCallingEnabled() == null || request.toolCallingEnabled());
        entity.setEvalIntervalMinutes(clamp(
                request.evalIntervalMinutes() != null ? request.evalIntervalMinutes() : 1, 1, 1440
        ));
        if (singleSymbol != null) {
            if (request.exitPolicyOverrides() != null) {
                exitPolicies.setOverrides(entity, singleSymbol, request.exitPolicyOverrides());
            } else if (request.slPct() != null && request.slPct().signum() > 0 && runMode == TradingAgentRunMode.AUTO) {
                exitPolicies.setLegacyRisk(entity, singleSymbol, request.slPct());
            } else if (runMode == TradingAgentRunMode.AUTO) {
                exitPolicies.describe(entity, singleSymbol);
            }
            entity.setMode(TradingAgentMode.SINGLE_SYMBOL);
            entity.setSymbol(singleSymbol);
            entity.setActiveSymbol(singleSymbol);
            entity.setBoundAt(entity.getBoundAt() == null ? now : entity.getBoundAt());
            entity.setBindExpiresAt(null); // 实时常驻，不设过期时间
            entity.setBindSource("AGENT_FORM");
            entity.setCooldownSeconds(0);
            entity.setExitOnly(false);
            entity.setTpPct(request.tpPct() != null && request.tpPct().signum() > 0
                    ? request.tpPct() : (entity.getTpPct() != null ? entity.getTpPct() : new BigDecimal("0.80")));
            entity.setSlPct(request.slPct() != null && request.slPct().signum() > 0
                    ? request.slPct() : (entity.getSlPct() != null ? entity.getSlPct() : new BigDecimal("0.40")));
        }
        entity.setUpdatedAt(now);

        TradingAgentEntity saved = agentRepository.save(entity);
        if (bindingService != null && saved.getMode() == TradingAgentMode.SINGLE_SYMBOL) {
            bindingService.notifyBindingsChanged();
        }
        return toView(saved);
    }

    private static String normalizeSingleSymbol(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String sym = raw.trim().toUpperCase();
        if (!sym.contains("-")) {
            sym = sym + "-USDT-SWAP";
        }
        return sym;
    }

    @Transactional
    public TradingAgentView startForCurrentUser(Long id) {
        return startForUser(currentUsername(), id);
    }

    @Transactional
    public TradingAgentView startForUser(String username, Long id) {
        String owner = normalizeUsername(username);
        TradingAgentEntity entity = requireOwned(owner, id);
        boolean isSingleSymbol = entity.getMode() == TradingAgentMode.SINGLE_SYMBOL;
        if (entity.getRunMode() != TradingAgentRunMode.PAPER && okxCredentialStore.findActive(owner).isEmpty()) {
            throw new IllegalArgumentException("非 PAPER 模拟模式需先在「账号绑定」页面绑定你自己的 OKX 密钥");
        }
        Instant now = Instant.now();
        if (isSingleSymbol) {
            // 累计值用于历史展示。启动门槛与新开仓读取同一用户、Agent 和当前环境的结算账本。
            BigDecimal equity = SingleSymbolEntryRisk.venueEquity(entity, tradeRecords,
                    tradingSettings == null ? null : tradingSettings.mode());
            if (equity.signum() <= 0) {
                throw new IllegalArgumentException("当前剩余保证金已耗尽，请调整保证金后再启动");
            }
            if (entity.isExitOnly()) throw new IllegalArgumentException("当前 Agent 正在处理退出，请等待平仓及委托对账");
            if (entity.getActiveSymbol() == null || entity.getActiveSymbol().isBlank()) {
                String symbol = entity.getSymbol();
                if (!"AGENT_FORM".equals(entity.getBindSource()) || symbol == null || symbol.isBlank()) {
                    throw new IllegalArgumentException("请先绑定合约再启动 Agent");
                }
                if (entity.getActivePositionSide() != null || entity.getPendingEntryJson() != null) {
                    throw new IllegalArgumentException("历史持仓或委托仍待核对，请先完成对账");
                }
                if (agentRepository.findByUserNameAndActiveSymbol(owner, symbol).isPresent()) {
                    throw new IllegalArgumentException("该合约已绑定其他 Agent");
                }
                entity.setActiveSymbol(symbol);
                entity.setBoundAt(now);
            }
        }
        entity.setStatus(TradingAgentStatus.RUNNING);
        entity.setLastErrorCode(null);
        entity.setStartedAt(now);
        if (isSingleSymbol && (entity.getActivePositionSide() == null || entity.getActivePositionSide().isBlank())) {
            Instant warmupEnd = now.plusSeconds(60);
            if (entity.getNextTradeAt() == null || entity.getNextTradeAt().isBefore(warmupEnd)) {
                entity.setNextTradeAt(warmupEnd);
            }
        }
        entity.setUpdatedAt(now);
        TradingAgentEntity saved = agentRepository.save(entity);
        if (bindingService != null && isSingleSymbol) {
            bindingService.notifyBindingsChanged();
        }
        return toView(saved);
    }

    @Transactional
    public TradingAgentView pauseForCurrentUser(Long id) {
        return pauseForUser(currentUsername(), id);
    }

    @Transactional
    public TradingAgentView pauseForUser(String username, Long id) {
        String owner = normalizeUsername(username);
        TradingAgentEntity entity = requireOwned(owner, id);
        entity.setStatus(TradingAgentStatus.PAUSED);
        entity.setUpdatedAt(Instant.now());
        return toView(agentRepository.save(entity));
    }

    public void deleteForCurrentUser(Long id) {
        deleteForUser(currentUsername(), id);
    }

    public void deleteForUser(String username, Long id) {
        String owner = normalizeUsername(username);
        TradingAgentEntity initial = requireOwned(owner, id);
        if (initial.getMode() == TradingAgentMode.SINGLE_SYMBOL && initial.getRunMode() == TradingAgentRunMode.AUTO) {
            if (singleSymbolManualClose == null) throw new IllegalStateException("交易所持仓核验服务不可用");
            singleSymbolManualClose.withAccount(owner, () -> {
                TradingAgentEntity current = requireOwned(owner, id);
                boolean pendingSettlement = singleSymbolManualClose.verifyDeletion(current);
                if (pendingSettlement) {
                    Instant now = Instant.now();
                    current.setArchivedAt(now);
                    current.setUpdatedAt(now);
                    current.setStatus(TradingAgentStatus.PAUSED);
                    current.setActiveSymbol(null);
                    agentRepository.saveAndFlush(current);
                    if (bindingService != null) bindingService.notifyBindingsChanged();
                } else {
                    deleteAgent(current);
                }
                return true;
            });
            return;
        }
        deleteAgent(initial);
    }

    private void deleteAgent(TradingAgentEntity entity) {
        if (entity.getActivePositionSide() != null && !entity.getActivePositionSide().isBlank()) {
            throw new IllegalArgumentException("该 Agent 当前仍有活跃持仓(" + entity.getActiveSymbol()
                    + " " + entity.getActivePositionSide() + ")，请先在「当前持仓」平仓后再删除");
        }
        if (entity.getPendingEntryJson() != null) {
            throw new IllegalArgumentException("仍有待对账的开仓委托");
        }
        agentRepository.delete(entity);
        if (bindingService != null && entity.getMode() == TradingAgentMode.SINGLE_SYMBOL) {
            bindingService.notifyBindingsChanged();
        }
    }

    @Transactional(readOnly = true)
    public AdminAgentOverview adminOverview(
            boolean emergencyStopped,
            List<com.example.quant.crypto.UserPrivateWebSocketPool.UserWsStatus> wsSessions
    ) {
        List<TradingAgentEntity> all = agentRepository.findByArchivedAtIsNull();
        int running = (int) all.stream().filter(a -> a.getStatus() == TradingAgentStatus.RUNNING).count();
        int activeUsers = (int) all.stream()
                .filter(a -> a.getStatus() == TradingAgentStatus.RUNNING)
                .map(TradingAgentEntity::getUserName)
                .distinct()
                .count();
        List<AdminAgentOverview.AdminAgentSummary> summaries = all.stream()
                .map(AdminAgentOverview.AdminAgentSummary::from)
                .toList();
        return new AdminAgentOverview(
                all.size(),
                running,
                activeUsers,
                emergencyStopped,
                wsSessions == null ? List.of() : wsSessions,
                summaries
        );
    }

    @Transactional
    public int pauseAllRunningAgents() {
        List<TradingAgentEntity> running = agentRepository.findByStatusOrderByUpdatedAtAsc(TradingAgentStatus.RUNNING);
        Instant now = Instant.now();
        for (TradingAgentEntity agent : running) {
            agent.setStatus(TradingAgentStatus.PAUSED);
            agent.setLastSummary("管理员触发平台全局紧急暂停");
            agent.setUpdatedAt(now);
            agentRepository.save(agent);
        }
        return running.size();
    }

    @Transactional(readOnly = true)
    public List<AgentRunView> listRunsForCurrentUser(Long agentId, int limit) {
        return listRunsForUser(currentUsername(), agentId, limit);
    }

    @Transactional(readOnly = true)
    public List<AgentRunView> listRunsForUser(String username, Long agentId, int limit) {
        String owner = normalizeUsername(username);
        requireOwned(owner, agentId);
        int safeLimit = clamp(limit, 1, 100);
        return runRepository.findByAgentIdAndUserNameOrderByCreatedAtDesc(agentId, owner, PageRequest.of(0, safeLimit))
                .stream()
                .map(this::toRunView)
                .toList();
    }

    public TradingAgentEntity requireOwned(String username, Long id) {
        return agentRepository.findByIdAndUserName(id, normalizeUsername(username))
                .orElseThrow(() -> new IllegalArgumentException("交易 Agent 不存在"));
    }

    public AgentRunView toRunView(AgentRunEntity entity) {
        List<AgentRunStep> steps = List.of();
        if (entity.getStepsJson() != null && !entity.getStepsJson().isBlank()) {
            try {
                steps = objectMapper.readValue(entity.getStepsJson(), STEP_LIST_TYPE);
            } catch (Exception ignored) {
                steps = List.of();
            }
        }
        return new AgentRunView(
                entity.getId(),
                entity.getAgentId(),
                entity.getAgentVersionNo(),
                entity.getScanRunId(),
                entity.getRunMode(),
                entity.getDecision(),
                entity.getSelectedInstId(),
                entity.getSelectedDirection(),
                entity.getLlmModel(),
                entity.getSummaryReason(),
                steps,
                entity.getElapsedMs(),
                entity.getCreatedAt()
        );
    }

    private static TradingAgentRunMode parseRunMode(String raw) {
        if (raw == null || raw.isBlank()) {
            return TradingAgentRunMode.PAPER;
        }
        try {
            return TradingAgentRunMode.valueOf(raw.trim().toUpperCase());
        } catch (IllegalArgumentException ex) {
            throw new IllegalArgumentException("不支持的运行模式: " + raw);
        }
    }

    private static TradingAgentDirection parseDirection(String raw, TradingAgentDirection fallback) {
        if (raw == null || raw.isBlank()) {
            return fallback;
        }
        try {
            return TradingAgentDirection.valueOf(raw.trim().toUpperCase());
        } catch (IllegalArgumentException ex) {
            throw new IllegalArgumentException("不支持的方向偏好: " + raw);
        }
    }

    private static String normalizeSymbolList(String raw) {
        if (raw == null || raw.isBlank()) {
            return "";
        }
        return Arrays.stream(raw.split("[,\\s;]+"))
                .map(String::trim)
                .filter(s -> !s.isEmpty())
                .map(String::toUpperCase)
                .distinct()
                .reduce((a, b) -> a + "," + b)
                .orElse("");
    }

    private static String requireText(String value, String message, int maxLength) {
        if (value == null || value.trim().isEmpty()) {
            throw new IllegalArgumentException(message);
        }
        String trimmed = value.trim();
        if (trimmed.length() > maxLength) {
            throw new IllegalArgumentException(message + "（长度超限）");
        }
        return trimmed;
    }

    private static int clamp(int value, int min, int max) {
        return Math.max(min, Math.min(max, value));
    }

    private static BigDecimal clampDecimal(BigDecimal value, BigDecimal min, BigDecimal max) {
        if (value.compareTo(min) < 0) return min;
        if (value.compareTo(max) > 0) return max;
        return value;
    }

    private static String currentUsername() {
        return AuthUserContext.currentUsername().orElse(OkxCredentialStore.SYSTEM_USER);
    }

    private static String normalizeUsername(String username) {
        if (username == null || username.isBlank()) {
            return OkxCredentialStore.SYSTEM_USER;
        }
        return username.trim();
    }
}
