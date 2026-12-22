package com.example.quant.okxtrade;

import com.fasterxml.jackson.databind.JsonNode;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.Map;

/** Receipts, complete orders and individual fills carry different evidence. */
public final class OrderEvidence {
    private OrderEvidence() {}

    /** Must precede transport error classification as well as ACK processing. Otherwise
     * a rejection for a different client may allow a retry or release a valid reservation. */
    public static void requireConsistentIdentity(JsonNode response, String client, String symbol) {
        if (response == null || !response.isObject()) throw new IllegalStateException("MISSING_ORDER_ACK");
        var rows = response.path("data");
        if (rows.isMissingNode()) return; // e.g. a request-level rate error
        if (!rows.isArray() || rows.size() > 1) throw new IllegalStateException("AMBIGUOUS_ORDER_RECEIPT");
        if (rows.isEmpty()) return;
        var row = rows.get(0);
        if (!row.isObject() || conflict(row.path("clOrdId"), client) || conflict(row.path("instId"), symbol))
            throw new IllegalStateException("ORDER_ACK_IDENTITY_CONFLICT");
    }

    private static boolean conflict(JsonNode value, String expected) {
        if (value.isMissingNode() || value.isNull()) return false;
        return !value.isTextual() || !value.asText().isBlank() && !value.asText().equals(expected);
    }

    /** Only a single, explicitly successful order receipt can acknowledge an entry.
     * Any missing or contradictory identity must be reconciled by the original client id. */
    static String acknowledged(JsonNode response, Map<String, ?> request) {
        if (response == null || !response.isObject()) throw new IllegalStateException("MISSING_ORDER_ACK");
        var rows = response.path("data");
        var row = rows.path(0);
        String top = response.path("code").asText("");
        String code = row.path("sCode").asText("");
        String reason = "OKX order response: code=" + top + ", sCode=" + code;
        if (rows.size() > 1 || top.isBlank()) throw new IllegalStateException(reason);
        if (request != null) {
            requireConsistentIdentity(response, (String) request.get("clOrdId"), (String) request.get("instId"));
        }
        if (!"0".equals(top)) throw OkxApiRejectedException.fromResponse(response, reason);
        if (!rows.isArray() || rows.size() != 1 || !row.isObject() || code.isBlank())
            throw new IllegalStateException(reason);
        if (!"0".equals(code)) throw OkxApiRejectedException.fromResponse(code, reason);
        var id = row.path("ordId");
        if (!id.isTextual() || !id.asText().matches("[a-zA-Z0-9_-]{1,128}"))
            throw new IllegalStateException("ORDER_ACK_MISSING_ID");
        if (request != null && (!(request.get("clOrdId") instanceof String client) || client.isBlank()
                || !row.path("clOrdId").isTextual() || !client.equals(row.path("clOrdId").asText())))
            throw new IllegalStateException("ORDER_ACK_MISSING_CLIENT");
        return id.asText();
    }

    /** The archive is a list, not a lookup by client id. Never assume its first row is ours. */
    static JsonNode matching(JsonNode response, String symbol, String ordId, String client) {
        if (symbol == null || symbol.isBlank() || (empty(ordId) && empty(client))) return null;
        if (response == null || !"0".equals(response.path("code").asText()) || !response.path("data").isArray())
            return null;
        JsonNode found = null;
        for (var item : response.path("data")) {
            if (!symbol.equals(item.path("instId").asText())) continue;
            if (!empty(client) && !client.equals(item.path("clOrdId").asText())) continue;
            if (!empty(ordId) && !ordId.equals(item.path("ordId").asText())) continue;
            if (found != null) throw new IllegalStateException("AMBIGUOUS_ORDER_RECEIPT");
            found = item;
        }
        return found;
    }

    static String conflict(JsonNode item, Map<String,Object> expected, Instant createdAt) {
        if (item == null) return "NOT_FOUND";
        if (item.path("ordId").asText("").isBlank()) return "MISSING_ORD_ID";
        for (String key : List.of("instId","clOrdId","side","posSide","tdMode","ordType")) {
            String wanted = String.valueOf(expected.getOrDefault(key, "posSide".equals(key) ? "net" : ""));
            if (wanted.isBlank() || !wanted.equals(item.path(key).asText(""))) return "CONFLICT field=" + key;
        }
        if (!"false".equalsIgnoreCase(item.path("reduceOnly").asText(""))) return "CONFLICT field=reduceOnly";
        for (String key : List.of("sz","px")) {
            if ("px".equals(key) && !expected.containsKey(key)) continue;
            var value = number(item, key);
            if (value == null || value.signum() <= 0 || value.compareTo(new BigDecimal(expected.get(key).toString())) != 0)
                return "CONFLICT field=" + key;
        }
        // Some snapshots omit cTime. When supplied, an earlier, reused id may not be adopted.
        if (item.hasNonNull("cTime")) {
            long millis = item.path("cTime").asLong(-1);
            if (millis <= 0 || createdAt != null && millis < createdAt.toEpochMilli() - 5000L) return "CONFLICT field=cTime";
        }
        var total = number(item,"sz");
        var filled = number(item,"accFillSz");
        if (filled == null || filled.signum() < 0 || filled.compareTo(total) > 0) return "CONFLICT field=accFillSz";
        boolean consistent = switch (item.path("state").asText("")) {
            case "live" -> filled.signum() == 0;
            case "partially_filled" -> filled.signum() > 0 && filled.compareTo(total) < 0;
            case "filled" -> filled.compareTo(total) == 0;
            case "canceled", "mmp_canceled" -> filled.compareTo(total) < 0;
            default -> false;
        };
        return consistent ? null : "CONFLICT field=state";
    }

    private static BigDecimal number(JsonNode node, String field) {
        try { return new BigDecimal(node.path(field).asText("")); }
        catch (NumberFormatException ex) { return null; }
    }

    private static boolean empty(String s) { return s == null || s.isBlank(); }
}
