package com.example.quant.agent.lifecycle;

import com.example.quant.okxtrade.OkxOrderGateway;
import com.example.quant.order.PendingOrder;
import com.fasterxml.jackson.databind.JsonNode;
import java.math.BigDecimal;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;

/** Only a complete listing or a positive identity-bound detail is evidence about a protection. */
final class ProtectionEvidence {
    private static final int PAGE = 100;
    private final OkxOrderGateway gateway;

    ProtectionEvidence(OkxOrderGateway gateway) {
        this.gateway = gateway;
    }

    Map<String,JsonNode> pending(PendingOrder order) {
        var request = new LinkedHashMap<String,String>();
        request.put("instType", "SWAP");
        request.put("instId", order.instId());
        request.put("ordType", "conditional");
        request.put("limit", Integer.toString(PAGE));
        Map<String,JsonNode> result = new LinkedHashMap<>();
        var cursors = new HashSet<String>();
        var algoIds = new HashSet<String>();
        for (int page = 0; page < 20; page++) {
            JsonNode rows = data(gateway.currentAlgoOrders(Map.copyOf(request)));
            if (rows.size() > PAGE) throw unresolved();
            boolean matchingSymbol = false;
            for (JsonNode row : rows) {
                String symbol = required(row,"instId");
                if (!order.instId().equals(symbol)) continue;
                matchingSymbol = true;
                required(row,"state");
                var id = row.path("algoId").asText("");
                if (!id.isBlank() && !algoIds.add(id)) throw unresolved();
                var clientId = row.path("algoClOrdId").asText("");
                if (id.isBlank() && clientId.isBlank()) throw unresolved();
                if (!clientId.isBlank() && result.putIfAbsent(clientId, row) != null) throw unresolved();
            }
            if (!rows.isEmpty() && !matchingSymbol) throw unresolved();
            if (rows.size() < PAGE) return result;
            String after = required(rows.get(PAGE - 1), "algoId");
            if (!cursors.add(after)) throw unresolved();
            request.put("after", after);
        }
        throw unresolved();
    }

    JsonNode detail(PendingOrder order, String clientId) {
        var item = find(order, clientId);
        if (item == null) throw unresolved();
        return item;
    }

    /** Only a never-observed entry attachment can be missing. Durable attempts need positive proof. */
    JsonNode find(PendingOrder order, String clientId) {
        JsonNode rows = data(gateway.queryAlgoOrder(Map.of("algoClOrdId", clientId)));
        if (rows.isEmpty()) return null;
        if (rows.size() != 1) throw unresolved();
        JsonNode item = rows.get(0);
        identity(order, clientId, item);
        return item;
    }

    static void identity(PendingOrder order, String clientId, JsonNode item) {
        String side = "buy".equalsIgnoreCase(order.side()) ? "sell" : "buy";
        String position = required(item,"posSide");
        if (!order.instId().equals(required(item,"instId")) || !clientId.equals(required(item,"algoClOrdId"))
                || !side.equalsIgnoreCase(required(item,"side"))
                || !(position.equalsIgnoreCase(order.posSide()) || "net".equalsIgnoreCase(position))
                || "net".equalsIgnoreCase(position) && item.has("reduceOnly") && !item.path("reduceOnly").asBoolean(false)
                || item.has("ordType") && !"conditional".equals(required(item,"ordType"))
                || item.has("tdMode") && !order.tdMode().equalsIgnoreCase(required(item,"tdMode"))) {
            throw unresolved();
        }
    }

    static void requireUntouched(JsonNode item) {
        if (!untouched(item)) throw unresolved();
    }

    static boolean untouched(JsonNode item) {
        String actual = item.path("actualSz").asText("");
        if (!actual.isBlank() && new BigDecimal(actual).signum() != 0) return false;
        if (!item.path("ordId").asText("").isBlank()) return false;
        for (String field : Set.of("ordIdList", "subAlgoIdList")) {
            if (item.has(field) && (!item.path(field).isArray() || !item.path(field).isEmpty())) return false;
        }
        return true;
    }

    static boolean terminalWithoutTrigger(JsonNode item) {
        String state = required(item, "state");
        if (!"canceled".equals(state) && !"order_failed".equals(state)) return false;
        required(item, "algoId");
        if (item.path("actualSz").asText("").isBlank() && !item.path("ordIdList").isArray()) throw unresolved();
        requireUntouched(item);
        return true;
    }

    static String acceptedId(JsonNode response, String clientId) {
        if (response == null || !"0".equals(response.path("code").asText())) return null;
        JsonNode data = response.path("data");
        if (!data.isArray() || data.size() != 1) return null;
        JsonNode item = data.get(0);
        if (!"0".equals(item.path("sCode").asText())) return null;
        String id = item.path("algoClOrdId").asText("");
        return id.isBlank() || clientId.equals(id) ? item.path("algoId").asText("") : null;
    }

    static BigDecimal positive(JsonNode row, String field) {
        var amount = new BigDecimal(required(row,field));
        if (amount.signum() <= 0) throw unresolved();
        return amount;
    }

    private static JsonNode data(JsonNode response) {
        if (response == null || !"0".equals(response.path("code").asText("")) || !response.path("data").isArray())
            throw unresolved();
        return response.path("data");
    }

    private static String required(JsonNode row, String field) {
        String value = row.path(field).asText("");
        if (value.isBlank()) throw unresolved();
        return value;
    }

    static IllegalStateException unresolved() {
        return new IllegalStateException("PROTECTION_EXCHANGE_STATE_UNRESOLVED");
    }
}
