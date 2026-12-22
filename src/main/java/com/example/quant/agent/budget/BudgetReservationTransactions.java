package com.example.quant.agent.budget;

import com.example.quant.agent.platform.SingleSymbolAccountLock;
import jakarta.persistence.EntityManager;
import jakarta.persistence.LockModeType;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.Supplier;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

/** Serialize a new claim through its commit. Closing a position and freeing its budget commit together. */
@Component
class BudgetReservationTransactions {
    private static final Set<String> UNSENT_TERMINAL = Set.of("CANCELLED", "EXPIRED", "REJECTED", "FAILED");
    private static final Set<String> CREATION_FAILURE = Set.of("AGENT_ORDER_CREATE_FAILED", "PLAN_OR_CONFIRM_FAILED");
    private static final Set<String> BEFORE_ACK = Set.of("CREATED", "PENDING_CONFIRM", "BUDGET_RESERVED",
            "CONFIRMING", "CONFIRMED", "SUBMITTING", "UNKNOWN_SUBMIT_STATUS");

    private final SingleSymbolAccountLock accounts;
    private final TransactionTemplate independent;
    private final TransactionTemplate joined;
    private final EntityManager entities;
    private final NamedParameterJdbcTemplate jdbc;

    BudgetReservationTransactions(SingleSymbolAccountLock accounts, PlatformTransactionManager manager,
                                  EntityManager entities, JdbcTemplate jdbc) {
        this.accounts = accounts;
        this.entities = entities;
        this.jdbc = new NamedParameterJdbcTemplate(jdbc);
        this.joined = new TransactionTemplate(manager);
        this.independent = new TransactionTemplate(manager);
        independent.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    }

    BudgetReservation claim(String owner, Supplier<BudgetReservation> work) {
        // Queue only new claims before opening a transaction. Never join a wait queue holding an outer transaction.
        int waitSeconds = TransactionSynchronizationManager.isActualTransactionActive() ? 0 : 1;
        return accounts.runWaiting(owner, waitSeconds, () -> fresh(work));
    }

    <T> T fresh(Supplier<T> work) {
        return independent.execute(status -> work.get());
    }

    List<BudgetReservationEntity> byPending(String owner, String mode, UUID pending) {
        return entities.createQuery("""
                select b from BudgetReservationEntity b
                where b.userName=:owner and b.exchangeMode=:mode and b.pendingOrderId=:pending
                """, BudgetReservationEntity.class)
                .setParameter("owner", owner).setParameter("mode", mode).setParameter("pending", pending.toString())
                .getResultList().stream().filter(row -> owner.equals(row.getUserName()) && mode.equals(row.getExchangeMode())
                        && pending.toString().equals(row.getPendingOrderId())).toList();
    }

    Optional<BudgetReservationEntity> change(String owner, String mode, UUID id,
                                              BudgetReservationStatus target, String reason) {
        return joined.execute(status -> {
            var row = entities.find(BudgetReservationEntity.class, id.toString());
            if (row == null || !owner.equals(row.getUserName()) || !mode.equals(row.getExchangeMode())) {
                return Optional.empty();
            }
            // PendingOrderService flushes the order before changing its budget. Always take locks in that order.
            var orders = jdbc.query("""
                    select id, user_name, exchange_mode, trade_plan_id, inst_id, budget_reservation_id, status,
                           submitted_at, external_order_id
                    from pending_order_state where user_name=:owner and exchange_mode=:mode
                        and (id=:pending or budget_reservation_id=:id) for update
                    """, Map.of("owner", owner, "mode", mode, "pending", Objects.toString(row.getPendingOrderId(), ""),
                    "id", id.toString()), (rs, n) -> new Pending(rs.getString("id"), rs.getString("user_name"), rs.getString("exchange_mode"),
                    rs.getString("trade_plan_id"), rs.getString("inst_id"), rs.getString("budget_reservation_id"),
                    rs.getString("status"), rs.getTimestamp("submitted_at") != null,
                    Objects.toString(rs.getString("external_order_id"), "")));
            // Discard the persistence context's earlier snapshot after another worker commits.
            entities.refresh(row, LockModeType.PESSIMISTIC_WRITE);
            if (!owner.equals(row.getUserName()) || !mode.equals(row.getExchangeMode())) return Optional.empty();
            var current = BudgetReservationStatus.valueOf(row.getStatus());
            if (current == BudgetReservationStatus.RELEASED || current == target) return Optional.of(row);
            Pending order = orders.isEmpty() ? null : orders.get(0);
            boolean mismatched = row.getPendingOrderId() == null || orders.size() > 1
                    || (order != null && !order.matches(row));
            if (target == BudgetReservationStatus.USED && (mismatched || order == null || BEFORE_ACK.contains(order.status())
                    || UNSENT_TERMINAL.contains(order.status()) || "CLOSED".equals(order.status()))) {
                // Keep the full claim. A local discrepancy must not stop a caller from protecting a real fill.
                return Optional.empty();
            }
            if (mismatched || (target == BudgetReservationStatus.RELEASED && !canRelease(row, order, current, reason))) {
                return Optional.of(row);
            }
            row.setStatus(target.name());
            row.setReason(reason);
            row.setUpdatedAt(Instant.now());
            return Optional.of(row);
        });
    }

    private boolean canRelease(BudgetReservationEntity row, Pending order,
                               BudgetReservationStatus current, String reason) {
        if (order != null && "CLOSED".equals(order.status())) return true;
        boolean creationFailed = CREATION_FAILURE.contains(reason) && (order == null
                || ("BUDGET_RESERVED".equals(order.status()) && !order.acknowledged()));
        boolean cancelled = order != null && ("ENTRY_TIMEOUT_CANCELLED".equals(order.status())
                || (UNSENT_TERMINAL.contains(order.status()) && !order.acknowledged()));
        return current == BudgetReservationStatus.RESERVED && (creationFailed || cancelled) && !hasExposure(row, order);
    }

    private boolean hasExposure(BudgetReservationEntity row, Pending order) {
        // A zero-fill cancel can precede the order synchronizer. It supersedes only the ACK for that exact order.
        String external = order == null ? "" : order.externalId();
        boolean confirmedCancel = order != null && "ENTRY_TIMEOUT_CANCELLED".equals(order.status())
                && !external.isBlank();
        var scope = Map.of("owner", row.getUserName(), "mode", row.getExchangeMode(),
                "pending", row.getPendingOrderId(), "symbol", row.getSymbol(), "external", external,
                "confirmedCancel", confirmedCancel);
        return Boolean.TRUE.equals(jdbc.queryForObject("""
                select exists (select 1 from trade_order
                               where user_name=:owner and exchange_mode=:mode and order_role='ENTRY'
                                 and (pending_order_id=:pending
                                      or (:external<>'' and inst_id=:symbol and okx_ord_id=:external))
                                 and (filled_size>0 or fill_facts_pending=true
                                      or (status not in ('CANCELED','CANCELLED','REJECTED','FAILED','EXPIRED','INVALID','CLOSED')
                                          and not (:confirmedCancel and status in ('SUBMITTED','OPEN','LIVE')
                                                   and inst_id=:symbol and coalesce(okx_ord_id,'')=:external))))
                    or exists (select 1 from trade_fill
                               where user_name=:owner and exchange_mode=:mode and fill_sz>0
                                 and (pending_order_id=:pending
                                      or (:external<>'' and inst_id=:symbol and ord_id=:external)))
                """, scope, Boolean.class));
    }

    private record Pending(String id, String owner, String mode, String plan, String symbol,
                           String reservationId, String status, boolean submitted, String externalId) {
        boolean acknowledged() {
            return submitted || !externalId.isBlank();
        }

        boolean matches(BudgetReservationEntity row) {
            return id.equals(row.getPendingOrderId()) && owner.equals(row.getUserName())
                    && mode.equals(row.getExchangeMode()) && Objects.equals(plan, row.getPlanId())
                    && symbol.equals(row.getSymbol()) && row.getReservationId().equals(reservationId);
        }
    }
}
