package com.example.quant.okxtrade;

import com.fasterxml.jackson.databind.JsonNode;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.stream.StreamSupport;
import org.springframework.stereotype.Service;

@Service
public class OkxCurrentOrderService {
    private final OkxOrderGateway okxOrderGateway;

    public OkxCurrentOrderService(OkxOrderGateway okxOrderGateway) {
        this.okxOrderGateway = okxOrderGateway;
    }

    public boolean hasCredentials() {
        return okxOrderGateway.hasCredentials();
    }

    public List<OkxCurrentOrderView> currentOrders() {
        Map<String, String> payload = new LinkedHashMap<>();
        payload.put("instType", "SWAP");
        JsonNode data = data(okxOrderGateway.currentOrders(payload));
        return StreamSupport.stream(data.spliterator(), false)
                .map(this::normalOrder)
                .toList();
    }

    /** A display page cannot establish that there are no orders on later pages. */
    public java.util.Set<String> verifiedOpenSymbols() {
        var request=new LinkedHashMap<String,String>();
        request.put("instType","SWAP");
        request.put("limit","100");
        var result=new LinkedHashSet<String>();
        var seen=new LinkedHashSet<String>();
        for (;;) {
            var response=okxOrderGateway.currentOrders(Map.copyOf(request));
            if (response==null || !"0".equals(response.path("code").asText()) || !response.path("data").isArray())
                throw new IllegalStateException("ENTRY_ORDER_PAGE_UNAVAILABLE");
            var page=response.path("data");
            if (page.size()>100) throw new IllegalStateException("ENTRY_ORDER_PAGE_INVALID");
            for (var order:page) {
                String symbol=order.path("instId").asText("").trim();
                String id=order.path("ordId").asText("");
                if (symbol.isBlank() || id.isBlank() || !seen.add(id))
                    throw new IllegalStateException("ENTRY_ORDER_PAGE_INVALID");
                result.add(symbol.toUpperCase(java.util.Locale.ROOT));
            }
            if (page.size()<100) return java.util.Set.copyOf(result);
            if (seen.size()>=10_000) throw new IllegalStateException("ENTRY_ORDER_PAGINATION_INCOMPLETE");
            request.put("after",page.get(page.size()-1).path("ordId").asText());
        }
    }

    public List<OkxCurrentOrderView> currentAlgoOrders() {
        Map<String, OkxCurrentOrderView> merged = new LinkedHashMap<>();
        for (String ordType : List.of("oco", "conditional")) {
            try {
                Map<String, String> payload = new LinkedHashMap<>();
                payload.put("instType", "SWAP");
                payload.put("ordType", ordType);
                JsonNode data = data(okxOrderGateway.currentAlgoOrders(payload));
                for (JsonNode item : data) {
                    OkxCurrentOrderView view = algoOrder(item);
                    String key = view.algoId() != null && !view.algoId().isBlank()
                            ? view.algoId()
                            : view.instId() + ":" + view.ordType() + ":" + merged.size();
                    merged.putIfAbsent(key, view);
                }
            } catch (RuntimeException ex) {
                if ("conditional".equals(ordType) && merged.isEmpty()) {
                    throw ex;
                }
            }
        }
        return List.copyOf(merged.values());
    }

    /** Strict readback for a fixed agent. Display-list fallbacks cannot prove absence. */
    public boolean hasPendingFixedOrder(String symbol, String side, Long agentId, boolean includeUnattributed, java.util.Set<String> ownedIds) {
        for (String type : List.of("normal", "conditional", "oco")) {
            boolean normal = "normal".equals(type);
            Map<String,String> query = new LinkedHashMap<>();
            query.put("instType", "SWAP");
            if (symbol != null) query.put("instId", symbol);
            if (!normal) query.put("ordType", type);
            query.put("limit", "100");
            var cursors = new LinkedHashSet<String>();
            while (true) {
                JsonNode reply = normal ? okxOrderGateway.currentOrders(query) : okxOrderGateway.currentAlgoOrders(query);
                if (reply == null || !"0".equals(reply.path("code").asText()) || !reply.path("data").isArray())
                    throw new IllegalStateException("无法确认交易所当前委托");
                JsonNode page = reply.path("data");
                for (JsonNode row : page) {
                    if (row.path("instId").asText().isBlank() || symbol != null && !symbol.equals(row.path("instId").asText()))
                        throw new IllegalStateException("交易所委托合约无法核对");
                    String client = row.path(normal ? "clOrdId" : "algoClOrdId").asText("");
                    if (ownedIds.contains(client) || ownedIds.contains(row.path(normal ? "ordId" : "algoId").asText(""))
                            || client.startsWith("SS" + agentId + "T") || client.startsWith("ASS" + agentId + "T")) return true;
                    String positionSide = row.path("posSide").asText("");
                    if (includeUnattributed && !"cross".equalsIgnoreCase(row.path("tdMode").asText())
                            && (side == null || !List.of("long", "short").contains(positionSide) || side.equalsIgnoreCase(positionSide)))
                        return true;
                }
                if (page.size() < 100) break;
                String cursor = page.get(page.size() - 1).path(normal ? "ordId" : "algoId").asText("");
                if (cursor.isBlank() || !cursors.add(cursor)) throw new IllegalStateException("交易所当前委托分页未完成");
                query.put("after", cursor);
            }
        }
        return false;
    }

    private OkxCurrentOrderView normalOrder(JsonNode item) {
        return new OkxCurrentOrderView(
                item.path("instId").asText(""),
                item.path("ordId").asText(""),
                null,
                item.path("clOrdId").asText(""),
                null,
                item.path("reduceOnly").asBoolean(false) ? "REDUCE_ONLY" : "ENTRY",
                item.path("side").asText(""),
                item.path("posSide").asText(""),
                item.path("ordType").asText(""),
                bool(item, "reduceOnly"),
                decimal(item, "sz"),
                decimal(item, "accFillSz"),
                decimal(item, "px"),
                decimal(item, "avgPx"),
                BigDecimal.ZERO,
                item.path("state").asText(""),
                time(item.path("cTime").asText("")),
                time(item.path("uTime").asText(""))
        );
    }

    private OkxCurrentOrderView algoOrder(JsonNode item) {
        BigDecimal tp = decimal(item, "tpTriggerPx");
        BigDecimal sl = decimal(item, "slTriggerPx");
        return new OkxCurrentOrderView(
                item.path("instId").asText(""),
                null,
                item.path("algoId").asText(""),
                null,
                item.path("algoClOrdId").asText(""),
                algoRole(item),
                item.path("side").asText(""),
                item.path("posSide").asText(""),
                item.path("ordType").asText(""),
                true,
                decimal(item, "sz"),
                BigDecimal.ZERO,
                BigDecimal.ZERO,
                BigDecimal.ZERO,
                triggerPrice(item),
                tp.signum() > 0 ? tp : null,
                sl.signum() > 0 ? sl : null,
                item.path("state").asText(""),
                time(item.path("cTime").asText("")),
                time(item.path("uTime").asText(""))
        );
    }

    public OrderDetail orderDetail(String instId, String ordId, String clOrdId) {
        Map<String, String> payload = new LinkedHashMap<>();
        payload.put("instId", instId);
        payload.put("ordId", ordId == null ? "" : ordId);
        payload.put("clOrdId", clOrdId == null ? "" : clOrdId);
        var item = OrderEvidence.matching(okxOrderGateway.queryOrder(payload), instId, ordId, clOrdId);
        return item == null ? null : orderDetail(item);
    }

    public OrderDetail orderHistory(String instId, String ordId, String clOrdId) {
        Map<String, String> payload = new LinkedHashMap<>();
        payload.put("instType", "SWAP");
        payload.put("instId", instId);
        payload.put("ordId", ordId == null ? "" : ordId);
        payload.put("clOrdId", clOrdId == null ? "" : clOrdId);
        var item = OrderEvidence.matching(okxOrderGateway.queryOrderHistory(payload), instId, ordId, clOrdId);
        return item == null ? null : orderDetail(item);
    }

    static OrderDetail orderDetail(JsonNode item) {
        return new OrderDetail(
                item.path("ordId").asText(""),
                item.path("clOrdId").asText(""),
                item.path("state").asText(""),
                nullableDecimal(item, "sz"),
                nullableDecimal(item, "accFillSz"),
                nullableDecimal(item, "avgPx"),
                time(item.path("uTime").asText("")),
                new OrderIdentity(item.path("instId").asText(""),item.path("side").asText(""),
                        item.path("posSide").asText(""),item.path("reduceOnly").asText(""))
        );
    }

    public AlgoOrderDetail algoOrderDetail(String algoId, String algoClOrdId) {
        Map<String, String> payload = new LinkedHashMap<>();
        payload.put("algoId", algoId == null ? "" : algoId);
        payload.put("algoClOrdId", algoClOrdId == null ? "" : algoClOrdId);
        var response = okxOrderGateway.queryAlgoOrder(payload);
        if (response == null || !"0".equals(response.path("code").asText()) || data(response).size()!=1) return null;
        JsonNode item = data(response).get(0);
        if (hasText(algoId) && !algoId.equals(item.path("algoId").asText())
                || hasText(algoClOrdId) && !algoClOrdId.equals(item.path("algoClOrdId").asText())) return null;
        var requested = nullableDecimal(item,"sz");
        var actual = nullableDecimal(item,"actualSz");
        if (requested==null || requested.signum()<=0 || actual==null || actual.signum()<0
                || actual.compareTo(requested)>0) return null;
        return new AlgoOrderDetail(
                item.path("algoId").asText(""),
                item.path("state").asText(""),
                requested,
                actual,
                decimal(item, "actualPx"),
                time(item.path("uTime").asText("")),
                item.path("failCode").asText(""),
                childOrderIds(item),
                new AlgoIdentity(item.path("instId").asText(""),item.path("algoClOrdId").asText(""),
                        item.path("side").asText(""),item.path("posSide").asText(""))
        );
    }

    public List<Fill> fills(String instId, String ordId) {
        Map<String, String> payload = new LinkedHashMap<>();
        payload.put("instType", "SWAP");
        payload.put("instId", instId);
        payload.put("ordId", ordId);
        return StreamSupport.stream(data(okxOrderGateway.fills(payload)).spliterator(), false)
                .filter(item -> !hasText(instId) || instId.equals(item.path("instId").asText("")))
                .filter(item -> !hasText(ordId) || ordId.equals(item.path("ordId").asText("")))
                .map(item -> new Fill(
                        item.path("tradeId").asText(""),
                        item.path("side").asText(""),
                        item.path("posSide").asText(""),
                        decimal(item, "fillPx"),
                        decimal(item, "fillSz"),
                        nullableDecimal(item, "fee"),
                        item.path("feeCcy").asText(""),
                        nullableDecimal(item, "fillPnl"),
                        fillTime(item), time(item.path("fillTime").asText(""))))
                .toList();
    }

    private static Instant fillTime(JsonNode item) {
        String executedAt = item.path("fillTime").asText("");
        return time(hasText(executedAt) ? executedAt : item.path("ts").asText(""));
    }

    public record OrderIdentity(String symbol, String side, String posSide, String reduceOnly) {}

    public record OrderDetail(String ordId, String clOrdId, String state, BigDecimal requestedSize, BigDecimal filledSize,
                              BigDecimal averageFillPrice, Instant updatedAt, OrderIdentity identity) {
        public OrderDetail(String ordId, String clOrdId, String state, BigDecimal requestedSize, BigDecimal filledSize,
                           BigDecimal averageFillPrice, Instant updatedAt) {
            this(ordId, clOrdId, state, requestedSize, filledSize, averageFillPrice, updatedAt, null);
        }
    }

    public record AlgoOrderDetail(String algoId, String state, BigDecimal requestedSize, BigDecimal actualSize,
                                  BigDecimal actualPrice, Instant updatedAt, String failCode,
                                  List<String> childOrderIds, AlgoIdentity identity) {
        public AlgoOrderDetail(String id,String state,BigDecimal requested,BigDecimal actual,BigDecimal price,
                               Instant updatedAt,String failCode,List<String> children) {
            this(id,state,requested,actual,price,updatedAt,failCode,children,null);
        }
    }
    public record AlgoIdentity(String symbol,String client,String side,String positionSide) {}

    public record Fill(String tradeId, String side, String posSide, BigDecimal fillPrice,
                       BigDecimal fillSize, BigDecimal fee, String feeCurrency,
                       BigDecimal fillPnl, Instant timestamp, Instant executionTime) {
        public Fill(String tradeId, String side, String posSide, BigDecimal fillPrice, BigDecimal fillSize,
                    BigDecimal fee, String feeCurrency, BigDecimal fillPnl, Instant executionTime) {
            this(tradeId, side, posSide, fillPrice, fillSize, fee, feeCurrency, fillPnl, executionTime, executionTime);
        }

        /** timestamp may fall back to the exchange's record time for display only. */
        public boolean complete() {
            return hasText(tradeId) && ("buy".equalsIgnoreCase(side) || "sell".equalsIgnoreCase(side))
                    && fillPrice != null && fillPrice.signum() > 0 && fillSize != null && fillSize.signum() > 0
                    && fee != null && hasText(feeCurrency) && fillPnl != null
                    && executionTime != null && executionTime.isAfter(Instant.EPOCH);
        }
    }

    private static String algoRole(JsonNode item) {
        String clOrdId = item.path("algoClOrdId").asText("").toLowerCase();
        if (hasText(item.path("slTriggerPx").asText("")) || clOrdId.endsWith("sl")) {
            return "STOP_LOSS";
        }
        if (clOrdId.endsWith("tp1")) {
            return "TP1";
        }
        if (clOrdId.endsWith("tp2")) {
            return "TP2";
        }
        if (clOrdId.endsWith("tp3")) {
            return "TP3";
        }
        return "TAKE_PROFIT";
    }

    private static BigDecimal triggerPrice(JsonNode item) {
        BigDecimal sl = decimal(item, "slTriggerPx");
        return sl.signum() > 0 ? sl : decimal(item, "tpTriggerPx");
    }

    private static List<String> childOrderIds(JsonNode item) {
        LinkedHashSet<String> ids = new LinkedHashSet<>();
        addText(ids, item.path("ordId").asText(""));
        JsonNode list = item.path("ordIdList");
        if (list.isArray()) {
            for (JsonNode child : list) {
                if (child.isTextual() || child.isNumber()) {
                    addText(ids, child.asText(""));
                } else {
                    addText(ids, child.path("ordId").asText(""));
                }
            }
        }
        return List.copyOf(ids);
    }

    private static void addText(LinkedHashSet<String> values, String value) {
        if (hasText(value)) {
            values.add(value.trim());
        }
    }

    private static JsonNode data(JsonNode root) {
        JsonNode data = root == null ? null : root.path("data");
        return data != null && data.isArray() ? data : com.fasterxml.jackson.databind.node.JsonNodeFactory.instance.arrayNode();
    }

    private static BigDecimal decimal(JsonNode node, String field) {
        String value = node.path(field).asText("");
        if (!hasText(value)) {
            return BigDecimal.ZERO;
        }
        try {
            return new BigDecimal(value);
        } catch (NumberFormatException ex) {
            return BigDecimal.ZERO;
        }
    }

    private static BigDecimal nullableDecimal(JsonNode node, String field) {
        String value = node.path(field).asText("");
        if (!hasText(value)) {
            return null;
        }
        try {
            return new BigDecimal(value);
        } catch (NumberFormatException ex) {
            return null;
        }
    }

    private static boolean bool(JsonNode node, String field) {
        String value = node.path(field).asText("");
        return "true".equalsIgnoreCase(value) || "1".equals(value);
    }

    private static Instant time(String epochMillis) {
        if (!hasText(epochMillis)) {
            return null;
        }
        try {
            return Instant.ofEpochMilli(Long.parseLong(epochMillis));
        } catch (NumberFormatException ex) {
            return null;
        }
    }

    private static boolean hasText(String value) {
        return value != null && !value.trim().isEmpty();
    }
}
