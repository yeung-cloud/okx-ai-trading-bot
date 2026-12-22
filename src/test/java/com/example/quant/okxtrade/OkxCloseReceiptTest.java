package com.example.quant.okxtrade;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class OkxCloseReceiptTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Map<String,String> REQUEST = Map.of(
            "instId", "BTC-USDT-SWAP", "posSide", "long", "clOrdId", "CLOSE1");

    private static ObjectNode success() {
        var response = JSON.createObjectNode().put("code", "0");
        response.putArray("data").addObject().put("instId", "BTC-USDT-SWAP").put("posSide", "long")
                .put("clOrdId", "CLOSE1").put("tag", "");
        return response;
    }

    @Test void documentedAcknowledgementDoesNotInventAnOrderIdOrImplyAFill() {
        var response = success();
        assertThat(OkxCloseReceipt.require(response, REQUEST)).isNull();
        ((ObjectNode) response.path("data").get(0)).put("posSide", "net");
        var net = Map.of("instId", "BTC-USDT-SWAP", "clOrdId", "CLOSE1");
        assertThat(OkxCloseReceipt.require(response, net)).isNull();
    }

    @ParameterizedTest
    @ValueSource(strings = {"code", "instId", "posSide", "clOrdId", "wrong-id", "duplicate", "malformed",
            "conflicting-reject", "conflicting-top", "wrong-side", "wrong-symbol", "missing-item-status",
            "partial-status", "invalid-code", "empty-code", "with-id-only"})
    void fragmentsWithAnOrderNumberCannotAuthorizeASuccessOrTerminalRejection(String issue) {
        var response = success();
        var item = (ObjectNode) response.path("data").get(0);
        item.put("ordId", "12345");
        switch (issue) {
            case "code" -> response.remove("code");
            case "empty-code" -> response.put("code", "");
            case "invalid-code" -> response.put("code", "not-a-code");
            case "instId", "posSide", "clOrdId" -> item.remove(issue);
            case "wrong-id" -> item.put("clOrdId", "SOMEOTHER");
            case "duplicate" -> response.withArray("data").add(item.deepCopy());
            case "malformed" -> item.put("sCode", "garbled");
            case "conflicting-reject" -> item.put("sCode", "51008");
            case "conflicting-top" -> response.put("code", "51008");
            case "wrong-side" -> item.put("posSide", "short");
            case "wrong-symbol" -> item.put("instId", "ETH-USDT-SWAP");
            case "missing-item-status" -> item.putNull("sCode");
            case "partial-status" -> item.put("state", "partially_filled").put("accFillSz", "1");
            case "with-id-only" -> item.removeAll().put("ordId", "12345");
        }
        assertThatThrownBy(() -> OkxCloseReceipt.require(response, REQUEST))
                .isInstanceOf(IllegalStateException.class).isNotInstanceOf(OkxApiRejectedException.class);
    }

    @Test void anExplicitRejectionIsDistinctFromADuplicateOrTimeout() {
        var response = success();
        var item = (ObjectNode) response.path("data").get(0);
        item.put("sCode", "51008");
        assertThatThrownBy(() -> OkxCloseReceipt.require(response, REQUEST)).isInstanceOf(OkxApiRejectedException.class);
        for (var code : java.util.List.of("51016", "50004")) {
            item.put("sCode", code);
            assertThatThrownBy(() -> OkxCloseReceipt.require(response, REQUEST))
                    .isInstanceOf(IllegalStateException.class).isNotInstanceOf(OkxApiRejectedException.class);
        }
    }
}
