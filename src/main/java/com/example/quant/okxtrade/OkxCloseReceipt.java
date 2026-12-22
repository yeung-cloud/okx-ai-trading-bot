package com.example.quant.okxtrade;

import com.fasterxml.jackson.databind.JsonNode;
import java.util.Map;

/** A close-position acknowledgement does not prove a fill. A non-verifiable outcome needs reconciliation. */
public final class OkxCloseReceipt {
    private OkxCloseReceipt() {}

    /** Returns an actual exchange order id if supplied. The documented success body normally has none. */
    public static String require(JsonNode response, Map<String, String> request) {
        if (response == null) throw new IllegalStateException("CLOSE_RESPONSE_MISSING");
        var data = response.path("data");
        var code = response.path("code").asText("");
        if (!code.matches("0|1|2|[1-9][0-9]{4}") || !data.isMissingNode() && !data.isArray() || data.size() > 1)
            throw unknown();
        if (data.isEmpty()) {
            if ("0".equals(code)) throw unknown();
            throw OkxApiRejectedException.fromResponse(response, "OKX close-position response: code=" + code);
        }
        var item = data.get(0);
        if (!item.isObject()) throw unknown();
        String instrument = item.path("instId").asText("");
        String client = item.path("clOrdId").asText("");
        String side = item.path("posSide").asText("");
        String expectedSide = request.getOrDefault("posSide", "net");
        if (!instrument.isBlank() && !instrument.equals(request.get("instId"))
                || !side.isBlank() && !side.equals(expectedSide)
                || !client.isBlank() && !client.equals(request.get("clOrdId"))) {
            throw new IllegalStateException("CLOSE_IDENTITY_MISMATCH");
        }
        var status = item.path("sCode").asText("");
        String order = item.path("ordId").asText("");
        if (item.has("sCode") && !status.matches("0|[1-9][0-9]{4}")) throw unknown();
        if (item.has("state") && !"live".equals(item.path("state").asText())) throw unknown();
        if (!"0".equals(code) || !status.isBlank() && !"0".equals(status)) {
            if (!order.isBlank() || item.has("state") || "0".equals(status)) throw unknown();
            if (!"0".equals(code))
                throw OkxApiRejectedException.fromResponse(response, "OKX close-position response: code=" + code);
            throw OkxApiRejectedException.fromResponse(status, "OKX close-position response: sCode=" + status);
        }
        if (instrument.isBlank() || side.isBlank() || !client.equals(request.getOrDefault("clOrdId", "")))
            throw unknown();
        return order.isBlank() ? null : order;
    }

    private static IllegalStateException unknown() {
        return new IllegalStateException("CLOSE_RESULT_UNKNOWN");
    }
}
