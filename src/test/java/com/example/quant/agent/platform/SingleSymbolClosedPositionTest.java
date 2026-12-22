package com.example.quant.agent.platform;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import com.example.quant.account.PositionSnapshotService;
import com.example.quant.config.TradingMode;
import com.example.quant.crypto.OkxRestClient;
import com.example.quant.okxtrade.OkxOrderGateway;
import java.util.Map;
import java.util.Optional;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.math.BigDecimal;
import java.time.Instant;
import org.junit.jupiter.api.Test;

class SingleSymbolClosedPositionTest {
    @Test
    void archiveSettlesOriginalRoundTripOnceWithoutReadingOrOperatingTheCurrentPosition() throws Exception {
        var agents = mock(TradingAgentRepository.class);
        var trades = mock(SingleSymbolTradeRecordRepository.class);
        var positions = mock(PositionSnapshotService.class);
        var orders = mock(OkxOrderGateway.class);
        var rest = mock(OkxRestClient.class);
        var mapper = new ObjectMapper();
        var engine = new SingleSymbolRealtimeTradingEngine(agents, null, null, orders, null, null,
                positions, rest, null, null, mapper, new ExitPolicyResolver());
        engine.configureLedger(trades);
        var agent = new TradingAgentEntity();
        agent.setId(12L);
        agent.setUserName("owner");
        agent.setRunMode(TradingAgentRunMode.AUTO);
        agent.setActiveOrderId("42");
        agent.setActivePositionSide("long");
        agent.setActiveContractSize(BigDecimal.ONE);
        agent.setArchivedAt(Instant.ofEpochMilli(30_000));
        agent.setArchivedExchangeMode("DEMO");
        var trade = new SingleSymbolTradeRecordEntity();
        trade.setUserName("owner");
        trade.setOrderId("42");
        trade.setSymbol("BTC-USDT-SWAP");
        trade.setDirection("LONG");
        trade.setStatus("OPEN");
        trade.setOpenedAt(Instant.ofEpochMilli(10_000));
        when(trades.findFirstByAgentIdAndStatusOrderByOpenedAtDesc(12L, "OPEN")).thenReturn(Optional.of(trade));
        when(rest.tradingMode()).thenReturn(TradingMode.DEMO);
        when(orders.queryOrder(Map.of("instId", trade.getSymbol(), "ordId", "42"))).thenReturn(mapper.readTree("""
                {"code":"0","data":[{"ordId":"42","instId":"BTC-USDT-SWAP","side":"buy","cTime":"10000","fillTime":"10000"}]}
                """));
        when(rest.privateGet(startsWith("/api/v5/account/positions-history"))).thenReturn(mapper.readTree("""
                {"code":"0","data":[{"instId":"BTC-USDT-SWAP","posSide":"long","mgnMode":"isolated","type":"2",
                 "cTime":"10000","uTime":"20000","closeTotalPos":"1","closeAvgPx":"110","realizedPnl":"8","fee":"-2"}]}
                """));
        engine.settleArchivedTrade(agent);
        engine.settleArchivedTrade(agent);
        assertEquals("CLOSED", trade.getStatus());
        assertEquals(0, new BigDecimal("8").compareTo(trade.getRealizedPnlUsdt()));
        assertEquals(0, new BigDecimal("2").compareTo(trade.getFeeUsdt()));
        assertNull(agent.getActiveSymbol());
        assertNull(agent.getActivePositionSide());
        verify(trades, times(1)).save(trade);
        verify(orders).queryOrder(any());
        verifyNoMoreInteractions(orders);
        verifyNoInteractions(positions);
    }

    @Test
    void settleOnlyOwnedCompletedCycleUsingNetPnlTotalFeeAndActualClosePriceAndTime() {
        TradingAgentEntity agent = new TradingAgentEntity();
        agent.setActiveSymbol("ETH-USDT-SWAP");
        agent.setActivePositionSide("long");
        var mapper = new ObjectMapper();
        ObjectNode root = mapper.createObjectNode();
        var rows = root.put("code", "0").putArray("data");
        var valid = mapper.createObjectNode().put("instId", "ETH-USDT-SWAP").put("mgnMode", "isolated")
                .put("posSide", "net").put("direction", "long").put("type", "2").put("cTime", 10000)
                .put("uTime", 20000).put("closeTotalPos", "1186.46").put("closeAvgPx", "3100.25")
                .put("realizedPnl", "-12.3").put("fee", "-1.5");
        rows.add(valid.deepCopy().put("direction", "short"));
        rows.add(valid.deepCopy().put("mgnMode", "cross"));
        rows.add(valid.deepCopy().put("cTime", 8000));
        rows.add(valid.deepCopy().put("closeTotalPos", "1"));
        rows.add(valid.deepCopy().put("type", "1"));
        var size = new BigDecimal("1186.46");
        assertNull(SingleSymbolClosedPosition.fromHistory(root, agent, size, 9000, 11000, null));
        rows.add(valid);
        var settlement = SingleSymbolClosedPosition.fromHistory(root, agent, size, 9000, 11000, null);
        assertEquals(new BigDecimal("-12.3"), settlement.realizedPnl());
        assertEquals(new BigDecimal("1.5"), settlement.totalFeeUsdt());
        assertEquals(new BigDecimal("3100.25"), settlement.closePrice());
        assertEquals(Instant.ofEpochMilli(20000), settlement.closedAt());
        agent.setActiveSymbol(null);
        agent.setArchivedAt(Instant.ofEpochMilli(19999));
        assertNull(SingleSymbolClosedPosition.fromHistory(root, agent, "ETH-USDT-SWAP", size, 9000, 11000, null));
        agent.setArchivedAt(Instant.ofEpochMilli(20000));
        assertNotNull(SingleSymbolClosedPosition.fromHistory(root, agent, "ETH-USDT-SWAP", size, 9000, 11000, null));
        agent.setActiveSymbol("ETH-USDT-SWAP");
        rows.add(valid.deepCopy());
        assertNull(SingleSymbolClosedPosition.fromHistory(root, agent, size, 9000, 11000, null));
    }
}
