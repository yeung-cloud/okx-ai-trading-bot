package com.example.quant.okxtrade;

import com.example.quant.order.PendingOrder;
import com.fasterxml.jackson.databind.JsonNode;
import java.math.BigDecimal;
import java.util.Map;
import java.util.Set;

public final class EntryOrderReconciliation {
    private EntryOrderReconciliation() {}

    public record Observed(String orderId, String state, BigDecimal filled, BigDecimal average) {
        boolean terminal() { return "filled".equals(state) || "canceled".equals(state); }
    }

    /** The single-order endpoint must identify this exact entry and explicitly report cumulative size. */
    public static Observed verified(JsonNode response, PendingOrder order, String exchangeId) {
        if (response == null || response.path("data").size()!=1) return null;
        JsonNode row = OrderEvidence.matching(response,order.instId(),exchangeId,order.clientOrderId());
        if (row==null || row.path("ordId").asText("").isBlank()
                || row.has("sCode") && !"0".equals(row.path("sCode").asText())) return null;
        String state=row.path("state").asText("");
        if (!Set.of("live","partially_filled","filled","canceled").contains(state)) return null;
        try {
            BigDecimal filled = new BigDecimal(row.path("accFillSz").asText(""));
            if (filled.signum()<0 || "live".equals(state) && filled.signum()!=0
                    || ("filled".equals(state) || "partially_filled".equals(state)) && filled.signum()==0) return null;
            if (row.has("sz")) {
                BigDecimal size=new BigDecimal(row.path("sz").asText(""));
                if (size.signum()<=0 || filled.compareTo(size)>0
                        || "filled".equals(state) && filled.compareTo(size)!=0
                        || "partially_filled".equals(state) && filled.compareTo(size)>=0
                        || order.executableContractQuantity()!=null && size.compareTo(order.executableContractQuantity())!=0)
                    return null;
            }
            if (order.executableContractQuantity()!=null && filled.compareTo(order.executableContractQuantity())>0)
                return null;
            BigDecimal average=filled.signum()>0 ? new BigDecimal(row.path("avgPx").asText("")) : BigDecimal.ZERO;
            if (filled.signum()>0 && average.signum()<=0) return null;
            return new Observed(row.path("ordId").asText(),state,filled,average);
        } catch (NumberFormatException malformed) {
            return null;
        }
    }

    /** A cancel acknowledgement alone cannot establish the final filled quantity. */
    public static boolean ensureTerminal(OkxOrderGateway gateway, PendingOrder order) {
        // externalOrderId is reused for the close ACK after markCloseSubmitted.
        String id = order.clientOrderId();
        if (id == null || id.isBlank()) return false;
        Map<String, String> key = Map.of("instId", order.instId(), "clOrdId", id);
        Observed before = verified(gateway.queryOrder(key),order,null);
        if (before == null) return false;
        if (before.terminal()) return true;
        OkxCancelAcknowledgement.requireSuccess(gateway.cancelOrder(key));
        Observed after = verified(gateway.queryOrder(key),order,before.orderId());
        return after != null && after.terminal() && after.filled().compareTo(before.filled())>=0;
    }
}
