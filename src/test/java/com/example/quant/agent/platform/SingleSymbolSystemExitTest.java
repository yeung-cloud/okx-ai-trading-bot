package com.example.quant.agent.platform;

import com.example.quant.config.TradingMode;
import com.example.quant.okxtrade.*;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class SingleSymbolSystemExitTest {
    private final OkxOrderGateway gateway = mock(OkxOrderGateway.class);
    private final SingleSymbolProtectionLegRepository legs = mock(SingleSymbolProtectionLegRepository.class);
    private final List<SingleSymbolProtectionLeg> history = new ArrayList<>();
    private final TradingAgentEntity agent = new TradingAgentEntity();
    private final SingleSymbolTradeRecordEntity trade = new SingleSymbolTradeRecordEntity();

    @BeforeEach void setup() {
        agent.setUserName("fixture");
        agent.setId(7L);
        agent.setActivePositionSide("long");
        agent.setActiveSymbol("BTC-USDT-SWAP");
        agent.setRunMode(TradingAgentRunMode.AUTO);
        trade.setId(900L);
        trade.setUserName(agent.getUserName());
        trade.setSymbol(agent.getActiveSymbol());
        trade.setDirection("LONG");
        trade.setAgentId(agent.getId());
        trade.setExchangeMode("DEMO");
        trade.setContractSize(new BigDecimal("5"));
        trade.setStatus("OPEN");
        trade.setEntryPrice(BigDecimal.TEN);
        when(legs.findByTradeIdOrderByGenerationAsc(900L)).thenReturn(history);
        when(legs.saveAndFlush(any())).thenAnswer(call -> {
            SingleSymbolProtectionLeg row = call.getArgument(0);
            if (!history.contains(row)) history.add(row);
            return row;
        });
    }

    private boolean close() {
        return new SingleSymbolSystemExit(legs, gateway, TradingMode.DEMO)
                .submit(agent, trade, OkxPositionMode.LONG_SHORT, BigDecimal.ONE, "TIME_STOP");
    }

    @Test void lostResponseSurvivesRestartAndUsesTheProtectionReconciler() {
        doThrow(new IllegalStateException("timeout")).when(gateway).closePosition(any(), any());
        assertThatThrownBy(this::close).hasMessage("timeout");
        assertThat(history).hasSize(1);
        var claim = history.get(0);
        assertThat(claim.role).isEqualTo("E");
        assertThat(claim.market).isTrue();
        assertThat(claim.terminal).isFalse();
        assertThat(close()).isFalse();
        var actions = inOrder(legs, gateway);
        actions.verify(legs).saveAndFlush(claim);
        var context = ArgumentCaptor.forClass(TradingOperationContext.class);
        actions.verify(gateway).closePosition(eq(Map.of("instId", "BTC-USDT-SWAP", "posSide", "long",
                "mgnMode", "isolated", "autoCxl", "true", "clOrdId", claim.clientId)), context.capture());
        assertThat(context.getValue().tradePlanId()).isNotEqualTo("MANUAL_CLOSE");
        assertThat(context.getValue().owner()).isEqualTo("fixture");
        verifyNoMoreInteractions(gateway);
    }

    @Test void explicitCloseRefusalIsTerminalAndOnlyADifferentClaimCanRetry() {
        var rejected = new com.fasterxml.jackson.databind.ObjectMapper().createObjectNode().put("code", "0");
        rejected.putArray("data").addObject().put("sCode", "51008");
        var ok = new com.fasterxml.jackson.databind.ObjectMapper().createObjectNode().put("code","0");
        ok.putArray("data").addObject().put("instId","BTC-USDT-SWAP").put("posSide","long");
        when(gateway.closePosition(any(), any())).thenReturn(rejected).thenAnswer(call -> {
            Map<String,String> request = call.getArgument(0);
            ((com.fasterxml.jackson.databind.node.ObjectNode) ok.path("data").get(0))
                    .put("clOrdId", request.get("clOrdId"));
            return ok;
        });
        assertThatThrownBy(this::close).isInstanceOf(OkxApiRejectedException.class);
        assertThat(history.get(0).terminal).isTrue();
        assertThat(close()).isTrue();
        assertThat(history.get(1).clientId).isNotEqualTo(history.get(0).clientId);
        assertThat(close()).isFalse();
        verify(gateway, times(2)).closePosition(any(), any());
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"[]", "[{}]", "[{\"sCode\":\"50004\"}]",
            "[{\"sCode\":\"51016\"}]", "[{\"instId\":\"ETH-USDT-SWAP\"}]",
            "[{\"instId\":\"BTC-USDT-SWAP\",\"clOrdId\":\"wrong\"}]"})
    void unknownOrMismatchedCloseReplyNeedsReconciliation(String body) throws Exception {
        var data = new com.fasterxml.jackson.databind.ObjectMapper().readTree("{\"code\":\"0\",\"data\":" + body + "}");
        when(gateway.closePosition(any(), any())).thenReturn(data);
        assertThatThrownBy(this::close).isInstanceOf(IllegalStateException.class).isNotInstanceOf(OkxApiRejectedException.class);
        assertThat(history.get(0).terminal).isFalse();
        assertThat(close()).isFalse();
        verify(gateway).closePosition(any(), any());
    }

    @Test void mismatchedIdentityOrExistingExitNeverCreatesAnotherClose() {
        trade.setExchangeMode("LIVE");
        assertThatThrownBy(this::close).isInstanceOf(IllegalStateException.class);
        trade.setExchangeMode("DEMO");
        trade.setUserName("other");
        assertThatThrownBy(this::close).isInstanceOf(IllegalStateException.class);
        trade.setUserName("fixture");
        trade.setProtectionStatus("EXIT_EXECUTION_PENDING");
        assertThat(close()).isFalse();
        trade.setProtectionStatus("ACTIVE");
        var stop = new SingleSymbolProtectionLeg(900L, "S", 1);
        stop.childOrderIds = "12";
        history.add(stop);
        assertThat(close()).isFalse();
        verifyNoInteractions(gateway);
    }
}
