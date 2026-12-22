package com.example.quant.agent.execution;

import com.example.quant.account.ClosePositionRecordEntity;
import com.example.quant.account.ClosePositionRecordRepository;
import com.example.quant.agent.platform.SingleSymbolTradeRecordRepository;
import com.example.quant.auth.AuthUserContext;
import com.example.quant.common.TradingDayResolver;
import com.example.quant.ledger.TradeFillEntity;
import com.example.quant.ledger.FillAttribution;
import com.example.quant.ledger.TradeFillRepository;
import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

@Service
public class SettledProfitService {
    private String exchangeMode = "UNKNOWN";

    @org.springframework.beans.factory.annotation.Autowired
    void configureExchangeMode(com.example.quant.config.TradingProperties properties) {
        exchangeMode = properties.mode().name();
    }

    private final SingleSymbolTradeRecordRepository fixedTrades;
    private final ClosePositionRecordRepository closes;
    private final TradeFillRepository fills;

    public SettledProfitService(SingleSymbolTradeRecordRepository fixedTrades, ClosePositionRecordRepository closes,
                                TradeFillRepository fills) {
        this.fixedTrades = fixedTrades;
        this.closes = closes;
        this.fills = fills;
    }

    public record Summary(LocalDate today, BigDecimal todayNetUsdt, BigDecimal totalNetUsdt,
                          Map<LocalDate, BigDecimal> dailyNetUsdt, int awaitingSettlement) {}

    private record OrderKey(String instrument, String orderId) {}

    @Transactional(readOnly = true)
    public Summary summary() {
        String owner = AuthUserContext.currentUsername()
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.UNAUTHORIZED, "需要登录"));
        LocalDate today = LocalDate.now(TradingDayResolver.BUSINESS_ZONE);
        Map<LocalDate, BigDecimal> days = new TreeMap<>();
        Set<OrderKey> fixedEntries = new HashSet<>();
        for (var row : fixedTrades.findSettledExchangeTrades(owner, exchangeMode)) {
            if (fixedEntries.add(new OrderKey(row.getSymbol(), row.getOrderId()))) {
                add(days, row.getClosedAt(), row.getRealizedPnlUsdt());
            }
        }

        // A fixed-symbol manual close has its own receipt. The final net is on the trade record.
        Map<String, ClosePositionRecordEntity> lifecycles = new HashMap<>();
        Map<OrderKey, String> receiptOwners = new HashMap<>();
        for (var receipt : closes.findByUserNameAndStatus(owner, "CLOSED")) {
            if (!exchangeMode.equals(receipt.getExchangeMode())) continue;
            String pending = receipt.getPendingOrderId();
            if (receipt.getSingleSymbolAgentId() != null || pending == null || pending.isBlank()) continue;
            lifecycles.put(pending, receipt); // Unique by (user_name, pending_order_id).
            if (receipt.getCloseOrderId() != null) {
                OrderKey order = new OrderKey(receipt.getInstId(), receipt.getCloseOrderId());
                // A shared order ID cannot safely attribute an anonymous fill to either lifecycle.
                receiptOwners.merge(order, pending, (a, b) -> a.equals(b) ? a : "");
            }
        }
        Map<String, List<TradeFillEntity>> lifecycleFills = new HashMap<>();
        Set<String> overlappingFixed = new HashSet<>();
        if (!lifecycles.isEmpty()) {
            for (var fill : FillAttribution.settled(fills, owner, exchangeMode)) {
                OrderKey order = new OrderKey(fill.getInstId(), fill.getOrdId());
                String pending = fill.getPendingOrderId();
                // Reconciliation may adopt a manual close whose fills were saved before binding.
                if (pending == null || pending.isBlank()) pending = receiptOwners.get(order);
                if (!lifecycles.containsKey(pending)) continue;
                if (fixedEntries.contains(order)) overlappingFixed.add(pending);
                lifecycleFills.computeIfAbsent(pending, key -> new ArrayList<>()).add(fill);
            }
        }

        int pendingCount = 0;
        for (var lifecycle : lifecycles.entrySet()) {
            if (overlappingFixed.contains(lifecycle.getKey())) continue;
            var receipt = lifecycle.getValue();
            var facts = lifecycleFills.getOrDefault(lifecycle.getKey(), List.of());
            Settlement settlement = settlement(receipt, facts);
            if (settlement == null) {
                pendingCount++;
            } else {
                add(days, settlement.closedAt(), settlement.net());
            }
        }
        BigDecimal total = days.values().stream().reduce(BigDecimal.ZERO, BigDecimal::add);
        return new Summary(today, days.getOrDefault(today, BigDecimal.ZERO), total, days, pendingCount);
    }

    private record Settlement(Instant closedAt, BigDecimal net) {}

    public static boolean completeLifecycle(ClosePositionRecordEntity receipt, List<TradeFillEntity> fills) {
        return settlement(receipt, fills) != null;
    }

    private static Settlement settlement(ClosePositionRecordEntity receipt, List<TradeFillEntity> fills) {
        BigDecimal funding = receipt.getFundingFee();
        BigDecimal confirmedSize = receipt.getSize();
        String instrument = receipt.getInstId();
        // Unknown funding, a one-sided receipt, or an unfinished round trip is not a settled net.
        if (!"COMPLETE".equals(receipt.getPnlCompleteness()) || funding == null
                || confirmedSize == null || confirmedSize.signum() <= 0) return null;
        BigDecimal bought = BigDecimal.ZERO;
        BigDecimal sold = BigDecimal.ZERO;
        BigDecimal net = funding;
        Instant latest = null;
        for (var fill : fills) {
            if (!instrument.equals(fill.getInstId()) || fill.getFillSize() == null || fill.getFillSize().signum() <= 0
                    || fill.getFillTime() == null || fill.getFee() == null || fill.getFillPnl() == null
                    || !"USDT".equalsIgnoreCase(fill.getFeeCurrency())) return null;
            if ("buy".equalsIgnoreCase(fill.getSide())) bought = bought.add(fill.getFillSize());
            else if ("sell".equalsIgnoreCase(fill.getSide())) sold = sold.add(fill.getFillSize());
            else return null;
            net = net.add(fill.getFillPnl()).add(fill.getFee());
            if (latest == null || latest.isBefore(fill.getFillTime())) latest = fill.getFillTime();
        }
        if (bought.compareTo(confirmedSize) < 0 || bought.compareTo(sold) != 0) return null;
        return new Settlement(latest, net);
    }

    private static void add(Map<LocalDate, BigDecimal> days, Instant closeTime, BigDecimal net) {
        days.merge(LocalDate.ofInstant(closeTime, TradingDayResolver.BUSINESS_ZONE), net, BigDecimal::add);
    }
}
