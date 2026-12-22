package com.example.quant.system;

import com.example.quant.account.OkxCredentialStore;
import com.example.quant.auth.AuthUserContext;
import com.example.quant.config.TradingProperties;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Instant;
import java.util.concurrent.atomic.AtomicBoolean;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

@Service
public class SystemControlService {
    private static final Logger log = LoggerFactory.getLogger(SystemControlService.class);
    private static final String CONTROL_ID = "GLOBAL";
    private static final int DEFAULT_NO_RISK_MIN_SCORE = 70;
    private static final int MIN_NO_RISK_SCORE = 60;
    private static final int MAX_NO_RISK_SCORE = 100;
    private static final int DEFAULT_AUTO_TRADE_MIN_LEVERAGE = 1;
    private static final int MIN_AUTO_TRADE_MIN_LEVERAGE = 1;
    private static final int MAX_AUTO_TRADE_MIN_LEVERAGE = 20;

    private final AtomicBoolean emergencyStop;
    private final AtomicBoolean autoTradeEnabled = new AtomicBoolean(false);
    private volatile BigDecimal autoTradeMarginUsdt = BigDecimal.ZERO;
    private volatile AutoTradeBudgetMode autoTradeBudgetMode = AutoTradeBudgetMode.FIXED_USDT;
    private volatile BigDecimal autoTradeMarginPct = BigDecimal.ZERO;
    private volatile AutoTradeRiskMode autoTradeRiskMode = AutoTradeRiskMode.STRICT;
    private volatile int noRiskMinScore = DEFAULT_NO_RISK_MIN_SCORE;
    private volatile int autoTradeMinLeverage = DEFAULT_AUTO_TRADE_MIN_LEVERAGE;
    private volatile String autoTradeOwnerUsername = OkxCredentialStore.SYSTEM_USER;
    private volatile Instant updatedAt = Instant.now();
    private final SystemControlRepository repository;
    private Long persistedVersion;

    /** The ordinary auto-trader has its own switch. Manual entries and independent agents
     * are outside this scope. A round never acquires a newly enabled operator's authority. */
    public final class AutoEntryPermit {
        private final SystemStatus settings = status();
        private final Long version = persistedVersion;

        private SystemControlService control() { return SystemControlService.this; }

        public String owner() { return settings.autoTradeOwnerUsername(); }

        public boolean unchanged() {
            synchronized (SystemControlService.this) {
                return settings.equals(status()) && java.util.Objects.equals(version, persistedVersion);
            }
        }

        public AutoScope activate() {
            var previous = ACTIVE_AUTO.get();
            if (previous != null && previous != this) throw new IllegalStateException("AUTO_SCOPE_CONFLICT");
            ACTIVE_AUTO.set(this);
            return () -> {
                if (previous == null) ACTIVE_AUTO.remove();
                else ACTIVE_AUTO.set(previous);
            };
        }

        private void verify() {
            if (!settings.autoTradeEnabled() || settings.emergencyStop()
                    || settings.autoTradeRiskMode() != AutoTradeRiskMode.STRICT || !unchanged()
                    || !owner().equals(AuthUserContext.currentUsername().orElse(OkxCredentialStore.SYSTEM_USER))
                    || (repository != null && (version == null
                        || repository.automaticEntryVersion(owner()).filter(version::equals).isEmpty()))
                    || !unchanged()) throw new IllegalStateException("AUTO_TRADE_AUTHORIZATION_CHANGED");
        }
    }

    @FunctionalInterface public interface AutoScope extends AutoCloseable {
        @Override void close();
    }

    private static final ThreadLocal<AutoEntryPermit> ACTIVE_AUTO = new ThreadLocal<>();

    public synchronized AutoEntryPermit autoEntryPermit() {
        var active = ACTIVE_AUTO.get();
        if (active != null && active.control() != this) throw new IllegalStateException("AUTO_SCOPE_CONFLICT");
        return active == null ? new AutoEntryPermit() : active;
    }

    public static void requireCurrentAutoEntry() {
        var active = ACTIVE_AUTO.get();
        if (active != null) active.verify();
    }

    public SystemControlService(TradingProperties tradingProperties) {
        this(tradingProperties, null);
    }

    @Autowired
    public SystemControlService(TradingProperties tradingProperties, SystemControlRepository repository) {
        this.repository = repository;
        this.emergencyStop = new AtomicBoolean(tradingProperties.emergencyStop());
        loadPersistedState();
    }

    public synchronized SystemStatus status() {
        return new SystemStatus(emergencyStop.get(), autoTradeEnabled.get(), autoTradeMarginUsdt,
                autoTradeBudgetMode, autoTradeMarginPct, autoTradeRiskMode, noRiskMinScore,
                autoTradeMinLeverage, autoTradeOwnerUsername, updatedAt);
    }

    public boolean emergencyStopEnabled() {
        return emergencyStop.get();
    }

    public boolean emergencyStopAtSubmission() {
        return emergencyStop.get() || (repository != null && repository.findById(CONTROL_ID)
                .map(SystemControlEntity::isEmergencyStop).orElse(false));
    }

    public boolean autoTradeEnabled() {
        if (emergencyStop.get() || !autoTradeEnabled.get()) return false;
        return repository == null || repository.findById(CONTROL_ID)
                .filter(row -> !row.isEmergencyStop() && row.isAutoTradeEnabled())
                .filter(row -> autoTradeOwnerUsername.equals(row.getAutoTradeOwnerUsername())).isPresent();
    }

    public BigDecimal autoTradeMarginUsdt() {
        return autoTradeMarginUsdt;
    }

    public AutoTradeBudgetMode autoTradeBudgetMode() {
        return autoTradeBudgetMode;
    }

    public BigDecimal autoTradeMarginPct() {
        return autoTradeMarginPct;
    }

    public BigDecimal resolveAutoTradeTotalBudget(BigDecimal availableBalance) {
        if (autoTradeBudgetMode == AutoTradeBudgetMode.AVAILABLE_BALANCE_PERCENT) {
            if (availableBalance == null || availableBalance.signum() <= 0 || autoTradeMarginPct.signum() <= 0) {
                return BigDecimal.ZERO;
            }
            return availableBalance.multiply(autoTradeMarginPct)
                    .divide(BigDecimal.valueOf(100), 8, RoundingMode.DOWN)
                    .max(BigDecimal.ZERO)
                    .stripTrailingZeros();
        }
        return autoTradeMarginUsdt == null ? BigDecimal.ZERO : autoTradeMarginUsdt.max(BigDecimal.ZERO);
    }

    public AutoTradeRiskMode autoTradeRiskMode() {
        return autoTradeRiskMode;
    }

    public int noRiskMinScore() {
        return noRiskMinScore;
    }

    public int autoTradeMinLeverage() {
        return autoTradeMinLeverage;
    }

    public String autoTradeOwnerUsername() {
        return autoTradeOwnerUsername;
    }

    public synchronized SystemStatus selectTradingOwner(String username) {
        if (username == null || username.isBlank()) {
            throw new IllegalArgumentException("交易账户用户不能为空");
        }
        // Binding an exchange account never transfers permission from the prior account.
        autoTradeEnabled.set(false);
        autoTradeOwnerUsername = username.trim();
        updatedAt = Instant.now();
        persist();
        return status();
    }

    public synchronized SystemStatus emergencyStop() {
        emergencyStop.set(true);
        autoTradeEnabled.set(false);
        updatedAt = Instant.now();
        persist();
        log.warn("System emergency stop enabled; auto trade disabled");
        return status();
    }

    public synchronized SystemStatus resume() {
        updatedAt = Instant.now();
        try {
            persist(true, false);
            emergencyStop.set(false);
        } catch (RuntimeException ex) {
            emergencyStop.set(true);
            throw ex;
        }
        log.info("System emergency stop cleared");
        return status();
    }

    public synchronized SystemStatus enableAutoTrade() {
        validateEnable(AutoTradeRiskMode.STRICT, null, null);
        return finishEnable(AutoTradeRiskMode.STRICT, null, null);
    }

    public SystemStatus enableAutoTrade(BigDecimal marginUsdt) {
        return enableAutoTrade(marginUsdt, AutoTradeRiskMode.STRICT);
    }

    public SystemStatus enableAutoTrade(BigDecimal marginUsdt, AutoTradeRiskMode riskMode) {
        return enableAutoTrade(marginUsdt, riskMode, null);
    }

    public SystemStatus enableAutoTrade(BigDecimal marginUsdt, AutoTradeRiskMode riskMode, Integer requestedNoRiskMinScore) {
        return enableAutoTrade(marginUsdt, riskMode, requestedNoRiskMinScore, null);
    }

    public synchronized SystemStatus enableAutoTrade(BigDecimal marginUsdt, AutoTradeRiskMode riskMode, Integer requestedNoRiskMinScore,
                                        Integer requestedAutoTradeMinLeverage) {
        if (marginUsdt == null || marginUsdt.signum() <= 0) {
            throw new IllegalArgumentException("自动交易总保证金目标预算必须大于0");
        }
        validateEnable(riskMode, requestedNoRiskMinScore, requestedAutoTradeMinLeverage);
        autoTradeBudgetMode = AutoTradeBudgetMode.FIXED_USDT;
        autoTradeMarginUsdt = marginUsdt;
        autoTradeMarginPct = BigDecimal.ZERO;
        return finishEnable(riskMode, requestedNoRiskMinScore, requestedAutoTradeMinLeverage);
    }

    public SystemStatus enableAutoTradePercent(BigDecimal marginPct, AutoTradeRiskMode riskMode) {
        return enableAutoTradePercent(marginPct, riskMode, null, null);
    }

    public synchronized SystemStatus enableAutoTradePercent(BigDecimal marginPct, AutoTradeRiskMode riskMode,
                                               Integer requestedNoRiskMinScore, Integer requestedAutoTradeMinLeverage) {
        if (marginPct == null || marginPct.signum() <= 0 || marginPct.compareTo(BigDecimal.valueOf(100)) > 0) {
            throw new IllegalArgumentException("可用余额百分比必须在0到100之间");
        }
        validateEnable(riskMode, requestedNoRiskMinScore, requestedAutoTradeMinLeverage);
        autoTradeBudgetMode = AutoTradeBudgetMode.AVAILABLE_BALANCE_PERCENT;
        autoTradeMarginPct = marginPct.stripTrailingZeros();
        autoTradeMarginUsdt = BigDecimal.ZERO;
        return finishEnable(riskMode, requestedNoRiskMinScore, requestedAutoTradeMinLeverage);
    }

    private void validateEnable(AutoTradeRiskMode riskMode, Integer requestedNoRiskMinScore,
                                      Integer requestedAutoTradeMinLeverage) {
        if (emergencyStop.get()) {
            throw new IllegalArgumentException("紧急停止状态下不能开启自动交易");
        }
        if (riskMode == null) {
            throw new IllegalArgumentException("自动交易风险模式不能为空");
        }
        if (requestedNoRiskMinScore != null) {
            if (requestedNoRiskMinScore < MIN_NO_RISK_SCORE || requestedNoRiskMinScore > MAX_NO_RISK_SCORE) {
                throw new IllegalArgumentException("Shadow 最低观察分数必须在60到100之间");
            }
        }
        if (requestedAutoTradeMinLeverage != null) {
            if (requestedAutoTradeMinLeverage < MIN_AUTO_TRADE_MIN_LEVERAGE
                    || requestedAutoTradeMinLeverage > MAX_AUTO_TRADE_MIN_LEVERAGE) {
                throw new IllegalArgumentException("自动交易最低杠杆倍数必须在1到20之间");
            }
        }
    }

    private SystemStatus finishEnable(AutoTradeRiskMode riskMode, Integer requestedNoRiskMinScore,
                                      Integer requestedAutoTradeMinLeverage) {
        if (requestedNoRiskMinScore != null) noRiskMinScore = requestedNoRiskMinScore;
        if (requestedAutoTradeMinLeverage != null) autoTradeMinLeverage = requestedAutoTradeMinLeverage;
        autoTradeRiskMode = riskMode;
        autoTradeOwnerUsername = AuthUserContext.currentUsername().orElse(OkxCredentialStore.SYSTEM_USER);
        autoTradeEnabled.set(true);
        updatedAt = Instant.now();
        try {
            persist(false, true);
        } catch (RuntimeException failure) {
            autoTradeEnabled.set(false);
            throw failure;
        }
        log.warn("Auto trade runtime switch enabled by user action, fixedBudgetUsdt={}, balancePercent={}, budgetMode={}, riskMode={}, noRiskMinScore={}, minLeverage={}",
                autoTradeMarginUsdt, autoTradeMarginPct, autoTradeBudgetMode, autoTradeRiskMode, noRiskMinScore, autoTradeMinLeverage);
        return status();
    }

    public synchronized SystemStatus disableAutoTrade() {
        autoTradeEnabled.set(false);
        updatedAt = Instant.now();
        persist();
        log.info("Auto trade runtime switch disabled by user action");
        return status();
    }

    private void loadPersistedState() {
        if (repository == null) {
            return;
        }
        repository.findById(CONTROL_ID).ifPresent(entity -> {
            persistedVersion = entity.stateVersion();
            emergencyStop.set(entity.isEmergencyStop());
            autoTradeEnabled.set(entity.isAutoTradeEnabled());
            autoTradeOwnerUsername = hasText(entity.getAutoTradeOwnerUsername())
                    ? entity.getAutoTradeOwnerUsername()
                    : OkxCredentialStore.SYSTEM_USER;
            autoTradeRiskMode = parseRiskMode(entity.getAutoTradeRiskMode());
            autoTradeMarginUsdt = entity.getAutoTradeMarginUsdt() == null
                    ? BigDecimal.ZERO
                    : entity.getAutoTradeMarginUsdt();
            autoTradeBudgetMode = parseBudgetMode(entity.getAutoTradeBudgetMode());
            autoTradeMarginPct = entity.getAutoTradeMarginPct() == null
                    ? BigDecimal.ZERO
                    : entity.getAutoTradeMarginPct();
            noRiskMinScore = entity.getNoRiskMinScore() <= 0
                    ? DEFAULT_NO_RISK_MIN_SCORE
                    : entity.getNoRiskMinScore();
            autoTradeMinLeverage = entity.getAutoTradeMinLeverage() <= 0
                    ? DEFAULT_AUTO_TRADE_MIN_LEVERAGE
                    : entity.getAutoTradeMinLeverage();
            updatedAt = entity.getUpdatedAt() == null ? Instant.now() : entity.getUpdatedAt();
        });
    }

    private void persist() {
        persist(false, false);
    }

    private synchronized void persist(boolean explicitResume, boolean explicitEnable) {
        if (repository == null) {
            return;
        }
        for (int attempt = 1; ; attempt++) {
            try {
                saveCurrentState(explicitResume, explicitEnable);
                return;
            } catch (org.springframework.dao.OptimisticLockingFailureException
                     | org.springframework.dao.DataIntegrityViolationException conflict) {
                // Re-read on a concurrent update or initial insert. Never replay a resume over a newer stop.
                if (explicitResume || explicitEnable || attempt >= 3) {
                    emergencyStop.set(true);
                    autoTradeEnabled.set(false);
                    throw conflict;
                }
            }
        }
    }

    private void saveCurrentState(boolean explicitResume, boolean explicitEnable) {
        SystemControlEntity entity = repository.findById(CONTROL_ID).orElseGet(SystemControlEntity::new);
        entity.setId(CONTROL_ID);
        if (entity.isEmergencyStop()) {
            if (!explicitResume) emergencyStop.set(true);
            autoTradeEnabled.set(false);
        }
        if (!explicitEnable && !entity.isAutoTradeEnabled()) autoTradeEnabled.set(false);
        entity.setEmergencyStop(!explicitResume && emergencyStop.get());
        entity.setAutoTradeEnabled(autoTradeEnabled.get());
        entity.setAutoTradeOwnerUsername(autoTradeOwnerUsername);
        entity.setAutoTradeRiskMode(autoTradeRiskMode.name());
        entity.setAutoTradeMarginUsdt(autoTradeMarginUsdt);
        entity.setAutoTradeBudgetMode(autoTradeBudgetMode.name());
        entity.setAutoTradeMarginPct(autoTradeMarginPct);
        entity.setNoRiskMinScore(noRiskMinScore);
        entity.setAutoTradeMinLeverage(autoTradeMinLeverage);
        entity.setUpdatedAt(updatedAt);
        var stored = repository.save(entity);
        persistedVersion = stored == null ? null : stored.stateVersion();
    }

    private static AutoTradeRiskMode parseRiskMode(String value) {
        if (!hasText(value)) {
            return AutoTradeRiskMode.STRICT;
        }
        try {
            return AutoTradeRiskMode.valueOf(value.trim());
        } catch (IllegalArgumentException ex) {
            return AutoTradeRiskMode.STRICT;
        }
    }

    private static AutoTradeBudgetMode parseBudgetMode(String value) {
        if (!hasText(value)) {
            return AutoTradeBudgetMode.FIXED_USDT;
        }
        try {
            return AutoTradeBudgetMode.valueOf(value.trim());
        } catch (IllegalArgumentException ex) {
            return AutoTradeBudgetMode.FIXED_USDT;
        }
    }

    private static boolean hasText(String value) {
        return value != null && !value.trim().isEmpty();
    }

    public record SystemStatus(
            boolean emergencyStop,
            boolean autoTradeEnabled,
            BigDecimal autoTradeMarginUsdt,
            AutoTradeBudgetMode autoTradeBudgetMode,
            BigDecimal autoTradeMarginPct,
            AutoTradeRiskMode autoTradeRiskMode,
            int noRiskMinScore,
            int autoTradeMinLeverage,
            String autoTradeOwnerUsername,
            Instant updatedAt
    ) {
    }
}
