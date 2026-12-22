package com.example.quant.agent.platform;

import com.example.quant.auth.AuthUserContext;
import com.example.quant.okxtrade.OkxRestOrderGateway;
import com.fasterxml.jackson.databind.JsonNode;
import java.math.BigDecimal;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.*;
import java.util.stream.Collectors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

/** Reconciles observed ordinary order IDs only. Protection never waits for the execution archive. */
@Service
public class SingleSymbolExecutionFillService {
    private static final Logger log = LoggerFactory.getLogger(SingleSymbolExecutionFillService.class);
    private static final int MAX_ORDER_READS = 4;
    private final SingleSymbolExecutionFillRepository fills;
    private final SingleSymbolTradeRecordRepository trades;
    private final SingleSymbolProtectionLegRepository legs;
    private final OkxRestOrderGateway gateway;

    public SingleSymbolExecutionFillService(SingleSymbolExecutionFillRepository fills,
            SingleSymbolTradeRecordRepository trades, SingleSymbolProtectionLegRepository legs, OkxRestOrderGateway gateway) {
        this.fills = fills;
        this.trades = trades;
        this.legs = legs;
        this.gateway = gateway;
    }

    /** The caller already fetched these records with its authorized owner filter. This method reads local rows only. */
    public void populate(List<SingleSymbolTradeRecordEntity> records) {
        var ids = records.stream().filter(t -> t.getExitPolicyJson() != null).map(SingleSymbolTradeRecordEntity::getId).toList();
        if (ids.isEmpty()) return;
        var grouped = fills.findByTradeRecordIdInOrderByExecutedAtAscIdAsc(ids).stream()
                .collect(Collectors.groupingBy(SingleSymbolExecutionFill::getTradeRecordId));
        records.forEach(t -> t.setExecutionFills(grouped.getOrDefault(t.getId(), List.of())));
    }

    @Scheduled(fixedDelay = 30_000, initialDelay = 30_000)
    public void refresh() {
        for (var item : fills.due(Instant.now())) {
            Instant now = Instant.now().truncatedTo(ChronoUnit.MILLIS);
            Instant lease = now.plusSeconds(300);
            if (fills.claim(item.getId(), now, lease) == 0) continue;
            boolean complete = false;
            Instant next = now.plusSeconds(60);
            try {
                var trade = trades.findById(item.getId()).orElseThrow();
                if (trade.getUserName() == null || trade.getUserName().isBlank() || trade.getExitPolicyJson() == null) continue;
                complete = AuthUserContext.callAs(trade.getUserName(), () -> reconcile(trade, item.getCursorIndex()));
                if (trade.getClosedAt() != null && trade.getClosedAt().isBefore(now.minus(3, ChronoUnit.DAYS)))
                    next = now.plus(1, ChronoUnit.HOURS);
            } catch (RuntimeException ex) {
                log.warn("Fixed-symbol fill reconciliation deferred tradeId={} cause={}", item.getId(), ex.getClass().getSimpleName());
            } finally {
                fills.finish(item.getId(), lease, next, complete);
            }
        }
    }

    record Order(String level, String id, BigDecimal expected, BigDecimal reference, BigDecimal trigger) {}

    boolean reconcile(SingleSymbolTradeRecordEntity trade, long cursor) {
        if (!AuthUserContext.currentUsername().filter(trade.getUserName()::equals).isPresent())
            throw new IllegalStateException("Fill audit owner mismatch");
        FixedSymbolExchangeScope.requireMatch(trade.getExitPolicyJson(), trade.getExchangeMode(), gateway.tradingMode());
        var orders = orders(trade, legs.findByTradeIdOrderByGenerationAsc(trade.getId()));
        var stored = fills.findByTradeRecordIdInOrderByExecutedAtAscIdAsc(List.of(trade.getId())).stream()
                .collect(Collectors.groupingBy(SingleSymbolExecutionFill::getOrderId));
        var pending = orders.stream().filter(o -> sum(stored.getOrDefault(o.id(), List.of())).compareTo(o.expected()) != 0).toList();
        int readCount = Math.min(MAX_ORDER_READS, pending.size());
        for (int i = 0; i < readCount; i++) {
            var order = pending.get((Math.floorMod(cursor, pending.size()) + i) % pending.size());
            try {
                stored.put(order.id(), reconcileOrder(trade, order, stored.getOrDefault(order.id(), List.of())));
            } catch (RuntimeException ex) {
                log.warn("Execution evidence pending tradeId={} orderId={} cause={}", trade.getId(), order.id(), ex.getClass().getSimpleName());
            }
        }
        if (!"CLOSED".equals(trade.getStatus())) return false;
        BigDecimal exitSize = BigDecimal.ZERO;
        for (var order : orders) {
            if (sum(stored.getOrDefault(order.id(), List.of())).compareTo(order.expected()) != 0) return false;
            if (!"ENTRY".equals(order.level())) exitSize = exitSize.add(order.expected());
        }
        return exitSize.compareTo(trade.getContractSize()) == 0;
    }

    private static List<Order> orders(SingleSymbolTradeRecordEntity trade, List<SingleSymbolProtectionLeg> legs) {
        var result = new LinkedHashMap<String, Order>();
        add(result, new Order("ENTRY", trade.getOrderId(), trade.getContractSize(), trade.getReferenceEntryPrice(), null));
        for (var leg : legs) {
            if (leg.confirmedFill == null || leg.confirmedFill.signum() <= 0) continue;
            String level = switch (leg.role) {
                case "P" -> "TP1";
                case "Q" -> "TP2";
                case "T" -> "FINAL_TP";
                case "S", "A" -> "SL";
                case "E" -> "MARKET_EXIT";
                default -> throw new IllegalStateException("Unrecognized exit role");
            };
            boolean conditional = "conditional".equals(leg.orderType);
            BigDecimal reference = leg.referencePrice != null ? leg.referencePrice : leg.requestedPrice;
            if (!conditional) {
                add(result, new Order(level, leg.exchangeOrderId, leg.confirmedFill, reference, null));
                continue;
            }
            // Never query /fills using the parent algoId, which is a different identity.
            if (leg.childOrderIds == null || leg.childOrderIds.isBlank())
                throw new IllegalStateException("Missing child order IDs");
            var ids = Arrays.stream(leg.childOrderIds.split(",")).map(String::trim).distinct().toList();
            JsonNode sizes = null;
            if (leg.childFillSizes != null) {
                try {
                    sizes = ExitPolicy.JSON.readTree(leg.childFillSizes);
                } catch (Exception ex) {
                    throw new IllegalStateException("Invalid child order quantities", ex);
                }
            }
            BigDecimal total = BigDecimal.ZERO;
            for (String id : ids) {
                BigDecimal expected = sizes != null ? decimal(sizes, id) : ids.size() == 1 ? leg.confirmedFill : null;
                if (expected == null || expected.signum() < 0) throw new IllegalStateException("Missing child fill size");
                total = total.add(expected);
                if (expected.signum() > 0) add(result, new Order(level, id, expected, reference, reference));
            }
            if (total.compareTo(leg.confirmedFill) != 0) throw new IllegalStateException("Child quantity mismatch");
        }
        return List.copyOf(result.values());
    }

    private static void add(Map<String, Order> orders, Order order) {
        if (order.id() == null || order.id().isBlank() || order.reference() == null || order.reference().signum() <= 0
                || order.expected() == null || order.expected().signum() <= 0 || orders.putIfAbsent(order.id(), order) != null)
            throw new IllegalStateException("Missing or ambiguous execution reference");
    }

    private List<SingleSymbolExecutionFill> reconcileOrder(SingleSymbolTradeRecordEntity trade, Order order,
                                                           List<SingleSymbolExecutionFill> stored) {
        var response = gateway.executionFillsForBoundAccount(trade.getSymbol(), order.id());
        if (response == null || !"0".equals(response.path("code").asText()) || !response.path("data").isArray())
            throw new IllegalStateException("Fill archive unavailable");
        var known = stored.stream().collect(Collectors.toMap(SingleSymbolExecutionFill::getExchangeTradeId, fill -> fill));
        var inserted = new ArrayList<SingleSymbolExecutionFill>();
        String position = trade.getDirection().toLowerCase(Locale.ROOT);
        if (!Set.of("long", "short").contains(position)) throw new IllegalStateException("Invalid position side");
        String side = ("long".equals(position) == "ENTRY".equals(order.level())) ? "buy" : "sell";
        for (var row : response.path("data")) {
            if (!trade.getSymbol().equals(row.path("instId").asText()) || !order.id().equals(row.path("ordId").asText())
                    || !side.equals(row.path("side").asText()) || !Set.of("net", position).contains(row.path("posSide").asText()))
                throw new IllegalStateException("Fill instrument, order or side mismatch");
            String id = row.path("tradeId").asText("");
            String ccy = row.path("feeCcy").asText("");
            BigDecimal price = decimal(row, "fillPx"), size = decimal(row, "fillSz");
            long millis = row.path("fillTime").asLong(0);
            if (id.isBlank() || ccy.isBlank() || price.signum() <= 0 || size.signum() <= 0 || millis <= 0)
                throw new IllegalStateException("Incomplete execution facts");
            var fill = new SingleSymbolExecutionFill(trade.getId(), order.level(), order.id(), id, side, price, size,
                    decimal(row, "fee"), ccy, Instant.ofEpochMilli(millis), order.reference(), order.trigger());
            var prior = known.putIfAbsent(id, fill);
            if (prior == null) inserted.add(fill);
            else if (!prior.sameExchangeFacts(fill)) throw new IllegalStateException("Conflicting execution ID");
        }
        if (sum(known.values()).compareTo(order.expected()) > 0)
            throw new IllegalStateException("Fill archive ahead of confirmed order quantity");
        if (!inserted.isEmpty()) {
            fills.saveAllAndFlush(inserted);
        }
        return List.copyOf(known.values());
    }

    private static BigDecimal decimal(JsonNode row, String field) {
        return new BigDecimal(row.path(field).asText(""));
    }

    private static BigDecimal sum(Collection<SingleSymbolExecutionFill> rows) {
        return rows.stream().map(SingleSymbolExecutionFill::getSize).reduce(BigDecimal.ZERO, BigDecimal::add);
    }
}
