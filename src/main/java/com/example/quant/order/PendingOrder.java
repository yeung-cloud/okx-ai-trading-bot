package com.example.quant.order;

import com.example.quant.market.MarketType;
import com.example.quant.tradeplan.CanonicalExecutablePlan;
import com.example.quant.tradeplan.CanonicalPlanJsonCodec;
import com.example.quant.tradeplan.TradePlanType;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Instant;
import java.util.UUID;

public class PendingOrder {
    private transient Runnable changeListener = () -> {};
    private final UUID id;
    private final MarketType marketType;
    private final String instId;
    private final TradePlanType action;
    private final String side;
    private final String posSide;
    private final String orderType;
    private final BigDecimal price;
    private BigDecimal size;
    private int leverage;
    private final String tdMode;
    private final BigDecimal stopLossPrice;
    private final BigDecimal takeProfitPrice;
    private BigDecimal maxLossAmount;
    /** Base quantity after risk sizing but before exchange lot normalization. */
    private BigDecimal intendedBaseQuantity;
    private BigDecimal executableStopLossAmount;
    private BigDecimal executableContractQuantity;
    private CanonicalExecutablePlan canonicalExecutablePlan;
    private String canonicalPlanJson;
    private BigDecimal marginAmount;
    private UUID budgetReservationId;
    private String budgetAllocationJson;
    private String clientOrderId;
    private final BigDecimal riskRewardRatio;
    private final int signalScore;
    private final BigDecimal fundingRate;
    private final BigDecimal volatility;
    private final BigDecimal volume24h;
    private final UUID tradePlanId;
    private final String confirmToken;
    private volatile OrderStatus status;
    private volatile Long persistedVersion;
    private volatile Instant confirmationUntil;
    Instant confirmationUntil() { return confirmationUntil; }
    void confirmationUntil(Instant until) { confirmationUntil = until; }
    Long persistedVersion() { return persistedVersion; }
    void persistedVersion(Long version) { persistedVersion = version; }
    private boolean userConfirmed;
    private Instant confirmedAt;
    private Instant submittedAt;
    private Instant executedAt;
    private String externalOrderId;
    private String rejectReason;
    private final Instant createdAt;
    private final Instant expireAt;

    public PendingOrder(UUID id, MarketType marketType, String instId, TradePlanType action, String side, String posSide,
                        String orderType, BigDecimal price, BigDecimal size, int leverage, String tdMode,
                        BigDecimal stopLossPrice, BigDecimal takeProfitPrice, BigDecimal maxLossAmount,
                        BigDecimal riskRewardRatio, int signalScore, BigDecimal fundingRate, BigDecimal volatility,
                        BigDecimal volume24h, UUID tradePlanId, String confirmToken, Instant createdAt, Instant expireAt) {
        this.id = id;
        this.marketType = marketType;
        this.instId = instId;
        this.action = action;
        this.side = side;
        this.posSide = posSide;
        this.orderType = orderType;
        this.price = price;
        this.size = size;
        this.leverage = leverage;
        this.tdMode = tdMode;
        this.stopLossPrice = stopLossPrice;
        this.takeProfitPrice = takeProfitPrice;
        this.maxLossAmount = maxLossAmount;
        this.intendedBaseQuantity = size;
        this.riskRewardRatio = riskRewardRatio;
        this.signalScore = signalScore;
        this.fundingRate = fundingRate;
        this.volatility = volatility;
        this.volume24h = volume24h;
        this.tradePlanId = tradePlanId;
        this.confirmToken = confirmToken;
        this.createdAt = createdAt;
        this.expireAt = expireAt;
        this.status = OrderStatus.PENDING_CONFIRM;
    }

    public UUID id() { return id; }
    public MarketType marketType() { return marketType; }
    public String instId() { return instId; }
    public TradePlanType action() { return action; }
    public String side() { return side; }
    public String posSide() { return posSide; }
    public String orderType() { return orderType; }
    public BigDecimal price() { return price; }
    public BigDecimal size() { return size; }
    public synchronized void replaceExecutableSize(BigDecimal normalizedBaseSize) {
        if (normalizedBaseSize == null || normalizedBaseSize.signum() <= 0) {
            throw new IllegalArgumentException("最终可执行数量无效");
        }
        this.size = normalizedBaseSize;
        this.executableStopLossAmount = price.subtract(stopLossPrice).abs().multiply(normalizedBaseSize)
                .setScale(4, RoundingMode.HALF_UP);
        changed();
    }
    public int leverage() { return leverage; }
    public String tdMode() { return tdMode; }
    public BigDecimal stopLossPrice() { return stopLossPrice; }
    public BigDecimal takeProfitPrice() { return takeProfitPrice; }
    public BigDecimal maxLossAmount() { return maxLossAmount; }
    public BigDecimal intendedBaseQuantity() {
        return intendedBaseQuantity == null ? size : intendedBaseQuantity;
    }
    public synchronized void captureIntendedBaseQuantity() {
        this.intendedBaseQuantity = this.size;
    }
    public BigDecimal executableStopLossAmount() { return executableStopLossAmount; }

    /**
     * Overwrites the pre-canonical risk estimate with the value computed by the
     * canonical plan compiler. The canonical plan is the single executable
     * truth, so downstream consumers must read this value rather than the one
     * derived in {@link #replaceExecutableSize} from raw prices.
     */
    public synchronized void setExecutableStopLossAmount(BigDecimal value) {
        this.executableStopLossAmount = value;
        changed();
    }
    public BigDecimal executableContractQuantity() { return executableContractQuantity; }
    public synchronized void setExecutableContractQuantity(BigDecimal value) {
        this.executableContractQuantity = value;
        changed();
    }
    public CanonicalExecutablePlan canonicalExecutablePlan() {
        if (canonicalExecutablePlan == null && canonicalPlanJson != null && !canonicalPlanJson.isBlank()) {
            try {
                canonicalExecutablePlan = CanonicalPlanJsonCodec.read(canonicalPlanJson);
            } catch (IllegalStateException ex) {
                // Closed historical records remain queryable even after a
                // future schema is introduced. Active lifecycles fail closed.
                if (status == OrderStatus.CLOSED || status == OrderStatus.CLOSED_RECONCILING) {
                    return null;
                }
                throw ex;
            }
        }
        return canonicalExecutablePlan;
    }
    public String canonicalPlanJson() { return canonicalPlanJson; }
    public synchronized void setCanonicalExecutablePlan(CanonicalExecutablePlan plan) {
        if (plan == null || !plan.accepted()) {
            throw new IllegalArgumentException("只能绑定已接受的 canonical executable plan");
        }
        setCanonicalPlanSnapshot(plan);
    }

    /**
     * Persist a compiler result for audit. Rejected results are intentionally
     * not executable; consumers must still check {@link CanonicalExecutablePlan#accepted()}.
     */
    public synchronized void setCanonicalPlanSnapshot(CanonicalExecutablePlan plan) {
        if (plan == null) {
            throw new IllegalArgumentException("canonical executable plan 不能为空");
        }
        this.canonicalExecutablePlan = plan;
        this.canonicalPlanJson = CanonicalPlanJsonCodec.write(plan);
        changed();
    }

    synchronized void bindCanonicalExecution(CanonicalExecutablePlan plan, BigDecimal baseSize) {
        bindCanonicalExecution(plan, baseSize, marginAmount);
    }

    synchronized void bindCanonicalExecution(CanonicalExecutablePlan plan, BigDecimal baseSize, BigDecimal margin) {
        String snapshot = CanonicalPlanJsonCodec.write(plan);
        this.size = baseSize;
        this.marginAmount = margin;
        this.executableContractQuantity = plan.entry().executableContractQuantity();
        this.executableStopLossAmount = plan.risk().executableStopLossAmount();
        this.canonicalExecutablePlan = plan;
        this.canonicalPlanJson = snapshot;
        changed();
    }

    public BigDecimal marginAmount() { return marginAmount; }
    public UUID budgetReservationId() { return budgetReservationId; }
    public String budgetAllocationJson() { return budgetAllocationJson; }
    public String clientOrderId() { return clientOrderId; }
    public BigDecimal riskRewardRatio() { return riskRewardRatio; }
    public int signalScore() { return signalScore; }
    public BigDecimal fundingRate() { return fundingRate; }
    public BigDecimal volatility() { return volatility; }
    public BigDecimal volume24h() { return volume24h; }
    public UUID tradePlanId() { return tradePlanId; }
    public String confirmToken() { return confirmToken; }
    public OrderStatus status() { return status; }
    public boolean userConfirmed() { return userConfirmed; }
    public Instant confirmedAt() { return confirmedAt; }
    public Instant submittedAt() { return submittedAt; }
    public Instant executedAt() { return executedAt; }
    public String externalOrderId() { return externalOrderId; }
    public String rejectReason() { return rejectReason; }
    public Instant createdAt() { return createdAt; }
    public Instant expireAt() { return expireAt; }

    void onChange(Runnable changeListener) {
        this.changeListener = changeListener == null ? () -> {} : changeListener;
    }

    void restoreState(BigDecimal size, BigDecimal maxLossAmount, BigDecimal marginAmount,
                      UUID budgetReservationId, String budgetAllocationJson, String clientOrderId,
                      OrderStatus status, boolean userConfirmed, Instant confirmedAt, Instant submittedAt,
                      Instant executedAt, String externalOrderId, String rejectReason) {
        this.size = size;
        this.maxLossAmount = maxLossAmount;
        this.marginAmount = marginAmount;
        this.budgetReservationId = budgetReservationId;
        this.budgetAllocationJson = budgetAllocationJson;
        this.clientOrderId = clientOrderId;
        this.status = status == null ? OrderStatus.PENDING_CONFIRM : status;
        this.userConfirmed = userConfirmed;
        this.confirmedAt = confirmedAt;
        this.submittedAt = submittedAt;
        this.executedAt = executedAt;
        this.externalOrderId = externalOrderId;
        this.rejectReason = rejectReason;
    }

    void restoreExecutableRiskFacts(BigDecimal executableContractQuantity,
                                    BigDecimal executableStopLossAmount) {
        this.executableContractQuantity = executableContractQuantity;
        this.executableStopLossAmount = executableStopLossAmount;
    }

    void restoreCanonicalPlanJson(String canonicalPlanJson) {
        this.canonicalPlanJson = canonicalPlanJson;
        this.canonicalExecutablePlan = null;
    }

    public boolean isExpired(Instant now) {
        return now.isAfter(expireAt);
    }

    public void markExpired() {
        this.status = OrderStatus.EXPIRED;
        this.rejectReason = "订单已过期";
        changed();
    }

    public void markConfirmed(Instant now) {
        this.status = OrderStatus.CONFIRMED;
        this.userConfirmed = true;
        this.confirmedAt = now;
        changed();
    }

    public void applyMarginAmount(BigDecimal amount) {
        if (amount == null || amount.signum() <= 0) {
            throw new IllegalArgumentException("确认金额必须大于0");
        }
        if (price == null || price.signum() <= 0) {
            throw new IllegalArgumentException("计划入场价无效，不能换算下单数量");
        }
        this.marginAmount = amount.setScale(4, RoundingMode.DOWN);
        this.size = amount.multiply(BigDecimal.valueOf(leverage))
                .divide(price, 8, RoundingMode.DOWN);
        this.intendedBaseQuantity = this.size;
        this.maxLossAmount = price.subtract(stopLossPrice).abs()
                .multiply(size)
                .setScale(4, RoundingMode.HALF_UP);
        changed();
    }

    public synchronized void applyBudgetReservation(BigDecimal orderMarginUsdt, UUID reservationId,
                                                    String allocationJson, String clientOrderId) {
        applyMarginAmount(orderMarginUsdt);
        this.budgetReservationId = reservationId;
        this.budgetAllocationJson = allocationJson;
        // Preserve the stable ID assigned by PendingOrderService when no custom ID was requested.
        if (clientOrderId != null && !clientOrderId.isBlank()) this.clientOrderId = clientOrderId;
        this.status = OrderStatus.BUDGET_RESERVED;
        changed();
    }

    synchronized void assignClientOrderId(String clientOrderId) {
        if (clientOrderId == null || clientOrderId.isBlank() || clientOrderId.length() > 32) {
            throw new IllegalArgumentException("客户端订单号必须为1到32个字符");
        }
        this.clientOrderId = clientOrderId;
        changed();
    }

    public synchronized boolean transition(OrderStatus expectedStatus, OrderStatus newStatus) {
        if (this.status != expectedStatus) {
            return false;
        }
        this.status = newStatus;
        changed();
        return true;
    }

    public synchronized boolean transitionFromAny(OrderStatus newStatus, OrderStatus... expectedStatuses) {
        for (OrderStatus expectedStatus : expectedStatuses) {
            if (this.status == expectedStatus) {
                this.status = newStatus;
                changed();
                return true;
            }
        }
        return false;
    }

    public void adjustLeverage(int leverage) {
        if (leverage <= 0) {
            throw new IllegalArgumentException("杠杆必须大于0");
        }
        this.leverage = leverage;
        if (marginAmount != null && marginAmount.signum() > 0) {
            applyMarginAmount(marginAmount);
        } else {
            changed();
        }
    }

    public void markExecuted(Instant now) {
        this.status = OrderStatus.EXECUTED;
        this.executedAt = now;
        changed();
    }

    public void markSubmitted(Instant now, String externalOrderId) {
        this.status = OrderStatus.SUBMITTED;
        this.submittedAt = now;
        this.externalOrderId = externalOrderId;
        this.rejectReason = null;
        changed();
    }

    public void markUnknownSubmitStatus(String reason) {
        this.status = OrderStatus.UNKNOWN_SUBMIT_STATUS;
        this.rejectReason = reason;
        changed();
    }

    public boolean requiresLegacyAccountingReconciliation() {
        return rejectReason != null && rejectReason.startsWith("LEGACY_ACK_ACCOUNTING_RECONCILIATION_REQUIRED");
    }

    public void markProtectionFailed(String reason) {
        this.status = OrderStatus.PROTECTION_FAILED;
        this.rejectReason = reason;
        changed();
    }

    public void markProtectionReplanRequired(String reason) {
        this.status = OrderStatus.PROTECTION_REPLAN_REQUIRED;
        this.rejectReason = reason;
        changed();
    }

    public void markProtectionRulesStale(String reason) {
        this.status = OrderStatus.PROTECTION_RULES_STALE;
        this.rejectReason = reason;
        changed();
    }

    public void markEntryTimeoutCancelled(String reason) {
        this.status = OrderStatus.ENTRY_TIMEOUT_CANCELLED;
        this.rejectReason = reason;
        changed();
    }

    public void markProtectionSubmitted(String reason) {
        this.status = OrderStatus.PROTECTION_SUBMITTED;
        this.rejectReason = reason;
        changed();
    }

    public void markSidewaysTimeoutTpAdjusted(String reason) {
        this.status = OrderStatus.SIDEWAYS_TIMEOUT_TP_ADJUSTED;
        this.rejectReason = reason;
        changed();
    }

    public void markMaxHoldTimeout(String reason) {
        this.status = OrderStatus.MAX_HOLD_TIMEOUT;
        this.rejectReason = reason;
        changed();
    }

    public void markCloseSubmitted(String externalOrderId, String reason) {
        this.status = OrderStatus.CLOSE_SUBMITTED;
        this.externalOrderId = externalOrderId;
        this.rejectReason = reason;
        changed();
    }

    public void markEmergencyAttentionRequired(String reason) {
        this.status = OrderStatus.EMERGENCY_ATTENTION_REQUIRED;
        this.rejectReason = reason;
        changed();
    }

    public void markClosed(String reason) {
        this.status = OrderStatus.CLOSED;
        this.rejectReason = reason;
        changed();
    }

    public void markClosedReconciling(String reason) {
        this.status = OrderStatus.CLOSED_RECONCILING;
        this.rejectReason = reason;
        changed();
    }

    public void markRejected(String reason) {
        this.status = OrderStatus.REJECTED;
        this.rejectReason = reason;
        changed();
    }

    public void markRetryableRejected(String reason) {
        this.status = OrderStatus.PENDING_CONFIRM;
        this.userConfirmed = false;
        this.confirmedAt = null;
        this.rejectReason = reason;
        changed();
    }

    public void markCancelled(String reason) {
        this.status = OrderStatus.CANCELLED;
        this.rejectReason = reason;
        changed();
    }

    private void changed() {
        changeListener.run();
    }
}
