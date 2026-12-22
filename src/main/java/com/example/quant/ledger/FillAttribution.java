package com.example.quant.ledger;

import com.example.quant.agent.execution.TradeOrderEntity;
import java.util.HashMap;
import java.util.List;
import java.util.Objects;

/** Resolve fills that arrived before the order was bound, without rewriting the historical row. */
public final class FillAttribution {
    private FillAttribution() {}

    private record Order(String symbol, String id) {}

    public static List<TradeFillEntity> forOwner(TradeFillRepository repo, String owner, String mode) {
        return resolve(repo, owner, mode, repo.findByUserNameAndExchangeMode(owner, mode));
    }

    public static List<TradeFillEntity> settled(TradeFillRepository repo, String owner, String mode) {
        return resolve(repo, owner, mode, repo.findSettledLifecycleFills(owner, mode));
    }

    private static List<TradeFillEntity> resolve(TradeFillRepository repo, String owner, String mode,
                                                 List<TradeFillEntity> raw) {
        // SQL collation can ignore differences between account names or client ids.
        var scoped = raw.stream().filter(f -> owner.equals(f.getUserName())
                && mode.equals(f.getExchangeMode())).toList();
        if (scoped.stream().noneMatch(f -> f.getPendingOrderId() == null)) return scoped;
        var orders = new HashMap<Order, TradeOrderEntity>();
        for (var order : repo.lateBindings(owner, mode)) {
            if (owner.equals(order.getUserName()) && mode.equals(order.getExchangeMode()))
                orders.put(new Order(order.getInstId(), order.getOkxOrdId()), order);
        }
        return scoped.stream().map(f -> {
            if (f.getPendingOrderId() != null || !owner.equals(f.getUserName())) return f;
            var order = orders.get(new Order(f.getInstId(), f.getOrdId()));
            if (order == null || !Objects.equals(order.getSide(), f.getSide())
                    || !order.isReduceOnly() && !Objects.equals(order.getClOrdId(), f.getClOrdId())
                    || nonempty(order.getPosSide()) && nonempty(f.getPosSide())
                            && !order.getPosSide().equals(f.getPosSide())) return f;
            return f.attributedTo(order.getPendingOrderId());
        }).toList();
    }

    private static boolean nonempty(String s) { return s != null && !s.isBlank(); }
}
