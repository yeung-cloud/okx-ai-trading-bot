package com.example.quant.okxtrade;

import com.fasterxml.jackson.databind.JsonNode;

/** An explicit OKX response rejected the operation, rather than a transport failure. */
public class OkxApiRejectedException extends IllegalStateException {
    public OkxApiRejectedException(String message) {
        super(message);
    }

    /** Only an unambiguous exchange throttling rejection permits a POST retry. */
    public static final class RateLimit extends OkxApiRejectedException {
        private RateLimit(String message) { super(message); }
    }

    public static IllegalStateException fromResponse(String code, String message) {
        if ("50011".equals(code)) return new RateLimit(message);
        if (code == null || code.isBlank()) return new IllegalStateException(message);
        if ("51016".equals(code)) {
            return new DuplicateClientOrderIdException(message);
        }
        // OKX explicitly states that 50004 does not establish success or failure.
        // Service/system failures also remain uncertain until read back.
        if (java.util.Set.of("50001", "50004", "50013", "50026", "51149").contains(code)) {
            return new IllegalStateException("OKX_RESPONSE_OUTCOME_UNKNOWN: code=" + code + "; " + message);
        }
        return new OkxApiRejectedException(message);
    }

    public static IllegalStateException fromResponse(JsonNode response, String message) {
        String code = response.path("code").asText("");
        var top = fromResponse(code, message);
        if (top instanceof DuplicateClientOrderIdException) return top;
        JsonNode data = response.path("data");
        boolean onlyThrottled = data.isMissingNode() || data.isArray();
        if (data.isArray()) {
            for (JsonNode item : data) {
                String subcode = item.path("sCode").asText("");
                if (!"50011".equals(subcode) || !item.path("ordId").asText("").isBlank()
                        || !item.path("algoId").asText("").isBlank()) onlyThrottled = false;
                if (subcode.isBlank()) continue;
                var failure = fromResponse(subcode, message);
                if (!(failure instanceof OkxApiRejectedException)) return failure;
            }
        }
        if (top instanceof RateLimit) return onlyThrottled ? top : new IllegalStateException(message);
        if ("1".equals(code) || "2".equals(code)) {
            // An aggregate error alone does not prove every requested item failed.
            if (!data.isArray() || data.isEmpty()) return new IllegalStateException(message);
            for (JsonNode item : data) {
                String itemCode = item.path("sCode").asText("");
                if (itemCode.isBlank() || "0".equals(itemCode)) return new IllegalStateException(message);
            }
            if (onlyThrottled) return new RateLimit(message);
        }
        return top;
    }

    public static final class DuplicateClientOrderIdException extends IllegalStateException {
        private DuplicateClientOrderIdException(String message) {
            super(message);
        }
    }
}
