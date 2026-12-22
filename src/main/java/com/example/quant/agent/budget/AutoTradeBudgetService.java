package com.example.quant.agent.budget;

import com.example.quant.account.OkxCredentialStore;
import com.example.quant.auth.AuthUserContext;
import com.example.quant.config.AgentProperties;
import com.example.quant.config.TradingProperties;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Supplier;
import java.util.stream.Stream;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

@Service
public class AutoTradeBudgetService {
    private final AgentProperties agentProperties;
    private final Map<UUID, BudgetReservation> reservations = new LinkedHashMap<>();
    private final Map<UUID, Long> reservationAgentIds = new LinkedHashMap<>();
    // Only the in-memory adapter keeps recent release receipts for idempotent callers.
    private final Map<UUID, BudgetReservation> receipts = new LinkedHashMap<>();
    private final BudgetReservationRepository repository;
    private final BudgetReservationTransactions transactions;
    private final String exchangeMode;

    public AutoTradeBudgetService(AgentProperties agentProperties) {
        this(agentProperties, null);
    }

    public AutoTradeBudgetService(AgentProperties agentProperties, BudgetReservationRepository repository) {
        this(agentProperties, repository, null);
    }

    public AutoTradeBudgetService(AgentProperties agentProperties, BudgetReservationRepository repository,
                                  TradingProperties trading) {
        this(agentProperties, repository, trading, null);
    }

    @Autowired
    AutoTradeBudgetService(AgentProperties agentProperties, BudgetReservationRepository repository,
                           TradingProperties trading, BudgetReservationTransactions transactions) {
        this.transactions = transactions;
        this.exchangeMode = trading == null ? "UNKNOWN" : trading.mode().name();
        this.agentProperties = agentProperties == null ? new AgentProperties() : agentProperties;
        this.repository = repository;
    }

    public BudgetAllocation allocate(BudgetAllocationRequest request) {
        AgentProperties.Budget config = agentProperties.budget();
        BigDecimal totalBudget = money(request.totalBudgetUsdt());
        BigDecimal target = pctAmount(totalBudget, config.targetUtilizationPct());
        BigDecimal minTarget = pctAmount(totalBudget, config.minTargetUtilizationPct());
        BigDecimal maxUtilization = pctAmount(totalBudget, config.maxUtilizationPct());
        List<BudgetReservation> active = activeReservations(null);
        BigDecimal usedBefore = sum(active, BudgetReservationStatus.USED);
        BigDecimal reservedBefore = config.reserveInflightBudget()
                ? sum(active, BudgetReservationStatus.RESERVED) : BigDecimal.ZERO;
        BigDecimal remaining = totalBudget.subtract(usedBefore).subtract(reservedBefore).max(BigDecimal.ZERO);
        BigDecimal slotWeight = config.slotWeight(request.slotIndex());
        BigDecimal slotBudget = totalBudget.multiply(slotWeight).setScale(8, RoundingMode.HALF_UP);
        BigDecimal scoreFactor = config.scoreFactor(request.score());
        BigDecimal qualityAdjusted = slotBudget.multiply(scoreFactor).setScale(8, RoundingMode.HALF_UP);
        BigDecimal riskBasedMax = positiveOrMax(request.riskBasedMaxMarginUsdt());
        BigDecimal maxSingle = pctAmount(totalBudget, config.maxSinglePositionBudgetPct());
        BigDecimal allocationBudget = "EQUAL_SPLIT".equalsIgnoreCase(config.allocationMode())
                ? slotBudget
                : qualityAdjusted;
        BigDecimal finalMargin = min(allocationBudget, riskBasedMax, remaining, maxSingle);
        if (scoreFactor.signum() <= 0) {
            finalMargin = BigDecimal.ZERO;
        }
        finalMargin = finalMargin.max(BigDecimal.ZERO).setScale(8, RoundingMode.DOWN).stripTrailingZeros();
        List<String> underReasons = allocationReasons(config, request, finalMargin, riskBasedMax, maxSingle);
        BigDecimal utilizationAfter = totalBudget.signum() <= 0
                ? BigDecimal.ZERO
                : usedBefore.add(reservedBefore).add(finalMargin)
                .multiply(BigDecimal.valueOf(100))
                .divide(totalBudget, 8, RoundingMode.HALF_UP);
        String status = finalMargin.compareTo(config.minOrderMarginUsdt()) < 0 ? "MIN_ORDER_MARGIN_LIMIT" : "OK";
        return new BudgetAllocation(
                totalBudget,
                target.stripTrailingZeros(),
                minTarget.stripTrailingZeros(),
                maxUtilization.stripTrailingZeros(),
                usedBefore.stripTrailingZeros(),
                reservedBefore.stripTrailingZeros(),
                remaining.stripTrailingZeros(),
                request.slotIndex(),
                slotWeight.stripTrailingZeros(),
                slotBudget.stripTrailingZeros(),
                scoreFactor.stripTrailingZeros(),
                qualityAdjusted.stripTrailingZeros(),
                riskBasedMax.stripTrailingZeros(),
                maxSingle.stripTrailingZeros(),
                BigDecimal.ZERO,
                finalMargin,
                utilizationAfter,
                config.allocationMode(),
                status,
                underReasons,
                "根据" + totalBudget.stripTrailingZeros().toPlainString() + "U总预算、第" + request.slotIndex()
                        + "仓" + slotWeight.stripTrailingZeros().toPlainString() + "、评分"
                        + request.score().stripTrailingZeros().toPlainString() + "，最终分配"
                        + finalMargin.toPlainString() + "U"
        );
    }

    public BudgetReservation reserveBudget(UUID planId, UUID pendingOrderId, String symbol,
                                           BigDecimal amount, BigDecimal totalBudgetUsdt) {
        return reserve(null, planId, pendingOrderId, symbol, amount, totalBudgetUsdt, Integer.MAX_VALUE);
    }

    public BudgetReservation reserveAgentBudget(Long agentId, UUID planId, UUID pendingOrderId,
                                                String symbol, BigDecimal amount, BigDecimal agentTotalBudgetUsdt) {
        return reserveAgentBudget(agentId, planId, pendingOrderId, symbol, amount, agentTotalBudgetUsdt, Integer.MAX_VALUE);
    }

    public BudgetReservation reserveAgentBudget(Long agentId, UUID planId, UUID pendingOrderId, String symbol,
                                                BigDecimal amount, BigDecimal agentTotalBudgetUsdt,
                                                int maxOpenPositions) {
        return reserve(agentId, planId, pendingOrderId, symbol, amount, agentTotalBudgetUsdt, maxOpenPositions);
    }

    private BudgetReservation reserve(Long agentId, UUID planId, UUID pendingOrderId, String symbol,
                                      BigDecimal amount, BigDecimal totalBudgetUsdt, int maxOpenPositions) {
        BigDecimal normalized = money(amount);
        if (normalized.signum() <= 0) {
            return rejected(planId, pendingOrderId, symbol, normalized, "BUDGET_ORDER_MARGIN_BELOW_MIN");
        }
        if (pendingOrderId == null) {
            return rejected(planId, null, symbol, normalized, "BUDGET_PENDING_ORDER_REQUIRED");
        }
        String owner = currentUserName();
        Supplier<BudgetReservation> claim = () -> {
            if (!byPending(pendingOrderId).isEmpty()) {
                return rejected(planId, pendingOrderId, symbol, normalized, "BUDGET_PENDING_ORDER_DUPLICATE");
            }
            List<BudgetReservation> active = activeReservations(agentId);
            BigDecimal remaining = money(totalBudgetUsdt).subtract(sum(active, null));
            if (remaining.compareTo(normalized) < 0) {
                return rejected(planId, pendingOrderId, symbol, normalized,
                        agentId == null ? "TOTAL_BUDGET_EXHAUSTED" : "AGENT_BUDGET_EXHAUSTED");
            }
            if (active.size() >= maxOpenPositions) {
                return rejected(planId, pendingOrderId, symbol, normalized, "AGENT_MAX_OPEN_POSITIONS");
            }
            Instant now = Instant.now();
            var reservation = new BudgetReservation(UUID.randomUUID(), planId, pendingOrderId, owner, symbol, normalized,
                    BudgetReservationStatus.RESERVED, now, now, agentId == null ? "RESERVED" : "AGENT_RESERVED");
            insert(reservation, agentId);
            return reservation;
        };
        if (transactions == null) return local(claim);
        BudgetReservation result = transactions.claim(owner, claim);
        return result != null ? result : rejected(planId, pendingOrderId, symbol, normalized, "BUDGET_ACCOUNT_BUSY");
    }

    public BigDecimal activeAgentBudget(Long agentId) {
        return sum(activeReservations(agentId), null);
    }

    public Optional<BudgetReservation> reservation(UUID reservationId) {
        if (reservationId == null) return Optional.empty();
        if (repository != null) return findEntity(reservationId).map(this::fromEntity);
        return local(() -> Optional.ofNullable(reservations.getOrDefault(reservationId, receipts.get(reservationId)))
                .filter(item -> currentUserName().equals(item.userName())));
    }

    public Optional<BudgetReservation> reservationByPendingOrder(UUID pendingOrderId) {
        if (pendingOrderId == null) return Optional.empty();
        List<BudgetReservation> found = byPending(pendingOrderId);
        return found.size() == 1 ? Optional.of(found.get(0)) : Optional.empty();
    }

    private List<BudgetReservation> byPending(UUID pendingOrderId) {
        String owner = currentUserName();
        if (repository == null) {
            return local(() -> Stream.concat(reservations.values().stream(), receipts.values().stream())
                    .filter(item -> owner.equals(item.userName()) && pendingOrderId.equals(item.pendingOrderId()))
                    .limit(2).toList());
        }
        if (transactions != null) {
            return transactions.byPending(owner, exchangeMode, pendingOrderId).stream().map(this::fromEntity).toList();
        }
        return repository.findFirstByUserNameAndPendingOrderId(owner, pendingOrderId.toString())
                .filter(this::inScope).filter(row -> pendingOrderId.toString().equals(row.getPendingOrderId()))
                .map(this::fromEntity).stream().toList();
    }

    public boolean isReserved(UUID reservationId, UUID pendingOrderId) {
        if (transactions != null && pendingOrderId != null) {
            return transactions.fresh(() -> reservationByPendingOrder(pendingOrderId)
                    .filter(BudgetReservation::reserved)
                    .filter(item -> item.reservationId().equals(reservationId)).isPresent());
        }
        return reservation(reservationId)
                .filter(BudgetReservation::reserved)
                .filter(item -> pendingOrderId == null || pendingOrderId.equals(item.pendingOrderId()))
                .isPresent();
    }

    /** Compare the original claim before an automatic send. The caller holds the account lock through submission. */
    public boolean matchesReserved(UUID reservationId, UUID pendingOrderId, Long agentId, String symbol,
                                   BigDecimal expectedBudget) {
        if (reservationId == null || pendingOrderId == null || symbol == null || symbol.isBlank()
                || expectedBudget == null || expectedBudget.signum() <= 0) return false;
        Supplier<Boolean> check = () -> {
            if (repository != null) {
                if (transactions != null) {
                    var rows = transactions.byPending(currentUserName(), exchangeMode, pendingOrderId);
                    return rows.size() == 1 && Objects.equals(agentId, rows.get(0).getAgentId())
                            && matches(fromEntity(rows.get(0)), reservationId, pendingOrderId, symbol, expectedBudget);
                }
                return findEntity(reservationId).filter(row -> Objects.equals(agentId, row.getAgentId()))
                        .map(this::fromEntity).filter(item -> matches(item, reservationId, pendingOrderId,
                                symbol, expectedBudget)).isPresent();
            }
            return Objects.equals(agentId, reservationAgentIds.get(reservationId)) && reservation(reservationId)
                    .filter(item -> matches(item, reservationId, pendingOrderId, symbol, expectedBudget)).isPresent();
        };
        return transactions == null ? local(check) : transactions.fresh(check);
    }

    private static boolean matches(BudgetReservation item, UUID reservationId, UUID pendingOrderId,
                                   String symbol, BigDecimal expectedBudget) {
        return item.reserved() && reservationId.equals(item.reservationId()) && pendingOrderId.equals(item.pendingOrderId())
                && symbol.equals(item.symbol()) && item.amount().compareTo(money(expectedBudget)) == 0;
    }

    public BudgetReservation markUsed(UUID reservationId) {
        return change(reservationId, BudgetReservationStatus.USED, "USED");
    }

    public BudgetReservation release(UUID reservationId, String reason) {
        return change(reservationId, BudgetReservationStatus.RELEASED,
                reason == null || reason.isBlank() ? "RELEASED" : reason);
    }

    /** A terminal order and a confirmed release are separate facts. Never report an unrelated receipt. */
    public boolean releaseForOrder(UUID reservationId, UUID pendingOrderId, String reason) {
        if (pendingOrderId == null || reservation(reservationId)
                .filter(row -> pendingOrderId.equals(row.pendingOrderId())).isEmpty()) return false;
        BudgetReservation receipt = release(reservationId, reason);
        return receipt != null && receipt.status() == BudgetReservationStatus.RELEASED
                && currentUserName().equals(receipt.userName()) && reservationId.equals(receipt.reservationId())
                && pendingOrderId.equals(receipt.pendingOrderId());
    }

    private BudgetReservation change(UUID id, BudgetReservationStatus target, String reason) {
        if (id == null) return null;
        if (transactions != null) {
            return transactions.change(currentUserName(), exchangeMode, id, target, reason)
                    .map(this::fromEntity).orElse(null);
        }
        return local(() -> {
            if (repository != null) {
                return findEntity(id).map(row -> {
                    var current = fromEntity(row);
                    if (current.status() == target || !active(current)) return current;
                    row.setStatus(target.name());
                    row.setReason(reason);
                    row.setUpdatedAt(Instant.now());
                    repository.save(row);
                    return fromEntity(row);
                }).orElse(null);
            }
            BudgetReservation current = reservation(id).orElse(null);
            if (current == null || current.status() == target || !active(current)) return current;
            BudgetReservation updated = withStatus(current, target, reason);
            if (target == BudgetReservationStatus.RELEASED) {
                reservations.remove(id);
                reservationAgentIds.remove(id);
                receipts.put(id, updated);
                if (receipts.size() > 128) receipts.remove(receipts.keySet().iterator().next());
            } else {
                reservations.put(id, updated);
            }
            return updated;
        });
    }

    private synchronized <T> T local(Supplier<T> work) {
        return work.get();
    }

    public BudgetStatusSnapshot snapshot(BigDecimal totalBudgetUsdt, int allowedSlots,
                                         List<String> underUtilizedReasons) {
        AgentProperties.Budget config = agentProperties.budget();
        BigDecimal totalBudget = money(totalBudgetUsdt);
        List<BudgetReservation> active = activeReservations(null);
        BigDecimal used = sum(active, BudgetReservationStatus.USED);
        BigDecimal reserved = sum(active, BudgetReservationStatus.RESERVED);
        BigDecimal remaining = totalBudget.subtract(used).subtract(reserved).max(BigDecimal.ZERO);
        BigDecimal utilization = totalBudget.signum() <= 0
                ? BigDecimal.ZERO
                : used.add(reserved).multiply(BigDecimal.valueOf(100)).divide(totalBudget, 8, RoundingMode.HALF_UP);
        String status;
        if (utilization.compareTo(config.maxUtilizationPct()) >= 0
                || remaining.compareTo(config.minOrderMarginUsdt()) < 0) {
            status = "FULL";
        } else if (utilization.compareTo(config.minTargetUtilizationPct()) >= 0) {
            status = "OK";
        } else if (active.size() >= allowedSlots) {
            status = "UNDER_UTILIZED";
        } else {
            status = "PARTIALLY_USED";
        }
        List<String> reasons = "UNDER_UTILIZED".equals(status)
                ? new ArrayList<>(underUtilizedReasons == null || underUtilizedReasons.isEmpty()
                ? List.of("NO_ENOUGH_QUALIFIED_CANDIDATES")
                : underUtilizedReasons)
                : List.of();
        return new BudgetStatusSnapshot(
                totalBudget,
                pctAmount(totalBudget, config.targetUtilizationPct()).stripTrailingZeros(),
                pctAmount(totalBudget, config.minTargetUtilizationPct()).stripTrailingZeros(),
                used.stripTrailingZeros(),
                reserved.stripTrailingZeros(),
                remaining.stripTrailingZeros(),
                utilization,
                status,
                reasons
        );
    }

    public BigDecimal reservedBudget() {
        return sum(activeReservations(null), BudgetReservationStatus.RESERVED);
    }

    public BigDecimal usedBudget() {
        return sum(activeReservations(null), BudgetReservationStatus.USED);
    }

    private static BigDecimal sum(List<BudgetReservation> rows, BudgetReservationStatus status) {
        return rows.stream().filter(item -> status == null || item.status() == status)
                .map(BudgetReservation::amount).reduce(BigDecimal.ZERO, BigDecimal::add);
    }

    private List<BudgetReservation> activeReservations(Long agentId) {
        String owner = currentUserName();
        if (repository == null) {
            return local(() -> reservations.values().stream()
                    .filter(item -> owner.equals(item.userName()))
                    .filter(item -> agentId == null || agentId.equals(reservationAgentIds.get(item.reservationId())))
                    .filter(AutoTradeBudgetService::active)
                    .toList());
        }
        List<String> statuses = List.of("RESERVED", "USED");
        List<BudgetReservationEntity> rows = agentId == null
                ? repository.findByUserNameAndStatusIn(owner, statuses)
                : repository.findByUserNameAndAgentIdAndStatusIn(owner, agentId, statuses);
        return rows.stream().filter(this::inScope)
                .filter(row -> agentId == null || agentId.equals(row.getAgentId()))
                .map(this::fromEntity).filter(AutoTradeBudgetService::active).toList();
    }

    private void insert(BudgetReservation reservation, Long agentId) {
        if (repository == null) {
            reservations.put(reservation.reservationId(), reservation);
            if (agentId != null) reservationAgentIds.put(reservation.reservationId(), agentId);
            return;
        }
        BudgetReservationEntity entity = new BudgetReservationEntity();
        entity.setExchangeMode(exchangeMode);
        entity.setReservationId(reservation.reservationId().toString());
        entity.setPlanId(reservation.planId() == null ? null : reservation.planId().toString());
        entity.setPendingOrderId(reservation.pendingOrderId() == null ? null : reservation.pendingOrderId().toString());
        entity.setUserName(reservation.userName());
        entity.setAgentId(agentId);
        entity.setSymbol(reservation.symbol());
        entity.setAmount(reservation.amount());
        entity.setStatus(reservation.status().name());
        entity.setReason(reservation.reason());
        entity.setCreatedAt(reservation.createdAt());
        entity.setUpdatedAt(reservation.updatedAt());
        repository.save(entity);
    }

    private Optional<BudgetReservationEntity> findEntity(UUID reservationId) {
        Optional<BudgetReservationEntity> row = repository.findByUserNameAndReservationId(
                currentUserName(), reservationId.toString());
        return row.filter(this::inScope).filter(item -> reservationId.toString().equals(item.getReservationId()));
    }

    private boolean inScope(BudgetReservationEntity row) {
        return currentUserName().equals(row.getUserName()) && exchangeMode.equals(row.getExchangeMode());
    }

    private BudgetReservation fromEntity(BudgetReservationEntity entity) {
        if (entity.getAmount() == null || entity.getAmount().signum() <= 0) {
            throw new IllegalStateException("BUDGET_INVALID_AMOUNT");
        }
        return new BudgetReservation(UUID.fromString(entity.getReservationId()), uuid(entity.getPlanId()),
                uuid(entity.getPendingOrderId()), entity.getUserName(), entity.getSymbol(), entity.getAmount(),
                BudgetReservationStatus.valueOf(entity.getStatus()), entity.getCreatedAt(), entity.getUpdatedAt(),
                entity.getReason());
    }

    private static UUID uuid(String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        return UUID.fromString(value);
    }

    private BudgetReservation rejected(UUID planId, UUID pendingOrderId, String symbol, BigDecimal amount, String reason) {
        Instant now = Instant.now();
        return new BudgetReservation(UUID.randomUUID(), planId, pendingOrderId, currentUserName(), symbol, amount,
                BudgetReservationStatus.RELEASED, now, now, reason);
    }

    private static BudgetReservation withStatus(BudgetReservation current, BudgetReservationStatus status, String reason) {
        return new BudgetReservation(current.reservationId(), current.planId(), current.pendingOrderId(), current.userName(),
                current.symbol(), current.amount(), status, current.createdAt(), Instant.now(), reason);
    }

    private static boolean active(BudgetReservation reservation) {
        return reservation.status() == BudgetReservationStatus.RESERVED
                || reservation.status() == BudgetReservationStatus.USED;
    }

    private static String currentUserName() {
        return AuthUserContext.currentUsername().orElse(OkxCredentialStore.SYSTEM_USER);
    }

    private static List<String> allocationReasons(AgentProperties.Budget config, BudgetAllocationRequest request,
                                                  BigDecimal finalMargin, BigDecimal riskBasedMax, BigDecimal maxSingle) {
        List<String> reasons = new ArrayList<>();
        if (config.scoreFactor(request.score()).signum() <= 0) {
            reasons.add("LOW_SIGNAL_SCORE");
        }
        if (riskBasedMax.compareTo(finalMargin) <= 0) {
            reasons.add("RISK_BASED_MARGIN_LIMIT");
        }
        if (maxSingle.compareTo(finalMargin) <= 0) {
            reasons.add("MAX_SINGLE_POSITION_LIMIT");
        }
        if (finalMargin.compareTo(config.minOrderMarginUsdt()) < 0) {
            reasons.add("MIN_ORDER_MARGIN_LIMIT");
        }
        return reasons;
    }

    private static BigDecimal pctAmount(BigDecimal amount, BigDecimal percent) {
        if (amount == null || percent == null) {
            return BigDecimal.ZERO;
        }
        return amount.multiply(percent).divide(BigDecimal.valueOf(100), 8, RoundingMode.HALF_UP);
    }

    private static BigDecimal positiveOrMax(BigDecimal value) {
        if (value == null || value.signum() <= 0) {
            return new BigDecimal("999999999");
        }
        return value;
    }

    private static BigDecimal min(BigDecimal first, BigDecimal... rest) {
        BigDecimal result = first;
        for (BigDecimal value : rest) {
            if (value.compareTo(result) < 0) {
                result = value;
            }
        }
        return result;
    }

    private static BigDecimal money(BigDecimal value) {
        if (value == null) {
            return BigDecimal.ZERO;
        }
        return value.max(BigDecimal.ZERO).setScale(8, RoundingMode.HALF_UP).stripTrailingZeros();
    }
}
