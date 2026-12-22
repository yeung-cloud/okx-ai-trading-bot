package com.example.quant.okxtrade;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.Map;

public final class OkxTestReceipts {
    private OkxTestReceipts() {}

    public static ObjectNode accepted(Map<String,?> sent, String ordId) {
        var root = new ObjectMapper().createObjectNode().put("code","0");
        root.putArray("data").addObject().put("ordId",ordId).put("sCode","0")
                .put("clOrdId",(String) sent.get("clOrdId"));
        return root;
    }

    public static ObjectNode leverage(Map<String,String> sent) {
        var root = new ObjectMapper().createObjectNode().put("code","0");
        root.putArray("data").addObject().put("instId", sent.get("instId")).put("mgnMode", sent.get("mgnMode"))
                .put("lever", sent.get("lever")).put("posSide", sent.getOrDefault("posSide", "net"));
        return root;
    }
}
