package com.example.quant.agent.lifecycle;

import com.example.quant.agent.execution.TradeOrderEntity;
import com.example.quant.agent.execution.TradeOrderRepository;
import com.example.quant.order.PendingOrder;
import java.time.Instant;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.IntFunction;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionOperations;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * The same trade_order row is both the send claim and the exchange reconciliation record.
 * V84 enforces uniqueness of (exchange_mode, cl_ord_id). A failed insert never grants send rights.
 * No transaction spans a private request. Concurrent updates use TradeOrderEntity's @Version.
 */
final class ProtectionIntents {
    static final String SENDING = "PROTECTION_SUBMITTING";
    static final String CANCELING = "PROTECTION_CANCEL_PENDING";
    private final TradeOrderRepository repository;
    private TransactionOperations tx = TransactionOperations.withoutTransaction();
    // The repository-free constructor is for standalone use only. A configured venue requires storage.
    private final Map<String, TradeOrderEntity> standalone = new ConcurrentHashMap<>();

    ProtectionIntents(TradeOrderRepository repository) {
        this.repository = repository;
    }

    void transactions(PlatformTransactionManager manager) {
        var independent = new TransactionTemplate(manager);
        independent.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        tx = independent;
    }

    List<TradeOrderEntity> rows(String owner, String venue, PendingOrder order) {
        return tx.execute(status -> scoped(owner, venue, order));
    }

    private List<TradeOrderEntity> scoped(String owner, String venue, PendingOrder order) {
        String id = order.id().toString();
        if (repository == null && !"UNKNOWN".equals(venue))
            throw new IllegalStateException("PROTECTION_STORE_UNAVAILABLE");
        var candidates = repository == null ? standalone.values()
                : repository.findByUserNameAndPendingOrderIdOrderByCreatedAtAsc(owner, id);
        return candidates.stream().filter(r -> owner.equals(r.getUserName()) && venue.equals(r.getExchangeMode()))
                .filter(r -> id.equals(r.getPendingOrderId()) && order.instId().equalsIgnoreCase(r.getInstId()))
                .filter(r -> r.isReduceOnly() && r.getClOrdId() != null && !r.getClOrdId().isBlank())
                .filter(r -> r.getParentAlgoId() == null || r.getParentAlgoId().isBlank())
                .filter(r -> r.getOrdType() == null || "conditional".equalsIgnoreCase(r.getOrdType()))
                .filter(r -> ("buy".equalsIgnoreCase(order.side()) ? "sell" : "buy").equalsIgnoreCase(r.getSide()))
                .filter(r -> order.posSide().equalsIgnoreCase(r.getPosSide()) || "net".equalsIgnoreCase(r.getPosSide()))
                .toList();
    }

    void claim(PendingOrder order, TradeOrderEntity row, Set<String> observedLegs, IntFunction<String> clientId) {
        tx.executeWithoutResult(status -> {
            // In a configured venue, generation depends only on the durable attempts. Two
            // workers can observe different exchange pages while contending for the same leg.
            Set<String> preceding = repository == null ? new HashSet<>(observedLegs) : new HashSet<>();
            for (var previous : scoped(row.getUserName(), row.getExchangeMode(), order)) {
                if (!row.getOrderRole().equals(previous.getOrderRole())) continue;
                if (!settled(previous) && (!observedLegs.contains(previous.getClOrdId())
                        || CANCELING.equals(previous.getOkxState()) || SENDING.equals(previous.getOkxState()))) {
                    throw new IllegalStateException("PROTECTION_PRIOR_ATTEMPT_UNRESOLVED");
                }
                preceding.add(previous.getClOrdId());
            }
            // Independent of price and quantity: two workers seeing different fills compete
            // for exactly one generation of the same logical leg.
            row.setClOrdId(clientId.apply(preceding.size()));
            row.setOkxState(SENDING);
            row.setStatus("RECONCILING");
            if (repository != null) repository.saveAndFlush(row);
            else if (standalone.putIfAbsent(row.getClOrdId(), row) != null)
                throw new IllegalStateException("PROTECTION_ALREADY_CLAIMED");
        });
    }

    static boolean settled(TradeOrderEntity row) {
        if (row.isFillFactsPending()) return false;
        if ("ALGO_EFFECTIVE".equals(row.getStatus()))
            return "COMPLETE".equals(row.getPnlCompleteness()) && row.getFilledSize() != null
                    && row.getFilledSize().signum() > 0;
        if ("REJECTED".equals(row.getStatus()) && "NOT_SENT".equals(row.getOkxState())) return true;
        return ("CANCELED".equals(row.getStatus()) || "REJECTED".equals(row.getStatus()))
                && ("canceled".equals(row.getOkxState()) || "order_failed".equals(row.getOkxState()))
                && row.getFilledSize() != null && row.getFilledSize().signum() == 0;
    }

    TradeOrderEntity mark(TradeOrderEntity row, String state, String status, String algoId) {
        if ("CANCELED".equals(status)) {
            if (row.isFillFactsPending() || row.getFilledSize() != null && row.getFilledSize().signum() != 0)
                throw ProtectionEvidence.unresolved();
            row.setFilledSize(java.math.BigDecimal.ZERO);
        }
        if (algoId != null && !algoId.isBlank()) row.setOkxOrdId(algoId);
        row.setOkxState(state);
        row.setStatus(status);
        row.setErrorMessage(null);
        row.setUpdatedAt(Instant.now());
        if (repository != null) {
            TradeOrderEntity saved = tx.execute(ignored -> repository.save(row));
            return saved == null ? row : saved;
        }
        if (!"RECONCILING".equals(status)) standalone.remove(row.getClOrdId(), row);
        return row;
    }
}
