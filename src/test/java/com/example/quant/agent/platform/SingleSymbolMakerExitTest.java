package com.example.quant.agent.platform;

import com.example.quant.account.PositionSnapshotService;
import com.example.quant.account.dto.PositionSummary;
import com.example.quant.config.*;
import com.example.quant.crypto.OkxRestClient;
import com.example.quant.okxtrade.*;
import com.example.quant.realtime.state.InMemoryMarketStateStore;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.math.BigDecimal;
import java.util.*;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

/** A maker can trade again between a stop and the confirmation of its cancellation. */
class SingleSymbolMakerExitTest {
    private static final String SYMBOL = "ETH-USDT-SWAP";
    private static final String CLIENT = "SSowned";
    private static final BigDecimal PRICE = new BigDecimal("100");
    private final ObjectMapper json = new ObjectMapper();
    private final TradingAgentEntity agent = new TradingAgentEntity();
    private final List<SingleSymbolProtectionLeg> legs = new ArrayList<>();
    private final Venue venue = new Venue();
    private SingleSymbolRealtimeTradingEngine engine;
    private SingleSymbolTradeRecordEntity trade;

    @BeforeEach void setup() throws Exception {
        var agents = mock(TradingAgentRepository.class);
        var runs = mock(AgentRunRepository.class);
        var records = mock(SingleSymbolTradeRecordRepository.class);
        var orders = mock(SingleSymbolProtectionLegRepository.class);
        var positions = mock(PositionSnapshotService.class);
        var rest = mock(OkxRestClient.class);
        var settings = new SingleSymbolProperties();
        settings.setEnabled(true);
        settings.setAllowedTradingMode(TradingMode.DEMO);
        when(rest.tradingMode()).thenReturn(TradingMode.DEMO);
        when(agents.findById(1L)).thenReturn(Optional.of(agent));
        when(agents.flushRevision(agent)).thenAnswer(i -> agent.getRevision()+1);
        when(runs.save(any())).thenAnswer(i -> i.getArgument(0));
        when(records.findFirstByAgentIdAndStatusOrderByOpenedAtDesc(1L,"OPEN"))
                .thenAnswer(i -> Optional.ofNullable(trade));
        when(records.save(any())).thenAnswer(i -> {
            trade = i.getArgument(0);
            trade.setId(41L);
            return trade;
        });
        when(orders.findByTradeIdOrderByGenerationAsc(41L)).thenAnswer(i -> List.copyOf(legs));
        when(orders.saveAndFlush(any())).thenAnswer(i -> {
            SingleSymbolProtectionLeg leg = i.getArgument(0);
            if (!legs.contains(leg)) legs.add(leg);
            return leg;
        });
        when(positions.verifiedPositions()).thenAnswer(i -> venue.positions());
        OkxInstrumentRulesProvider rules = s -> new OkxInstrumentRules(s,BigDecimal.ONE,"ETH",
                new BigDecimal(".01"),new BigDecimal(".01"),new BigDecimal(".01"),100);
        var resolver = new ExitPolicyResolver();
        engine = new SingleSymbolRealtimeTradingEngine(agents,runs,new InMemoryMarketStateStore(),venue,
                rules,() -> OkxPositionMode.NET,positions,rest,settings,null,json,resolver);
        engine.configureLedger(records);
        engine.configureProtection(new SingleSymbolProtectionService(records,orders,positions,rules,venue,
                new TradingProperties(TradingMode.DEMO,true,60,false)), null,null);
        agent.setId(1L);
        agent.setUserName("maker-owner");
        agent.setActiveSymbol(SYMBOL);
        agent.setRunMode(TradingAgentRunMode.AUTO);
        agent.setMode(TradingAgentMode.SINGLE_SYMBOL);
        agent.setStatus(TradingAgentStatus.PAUSED);
        agent.setMaxLeverage(5);
        agent.setAllocatedBudgetUsdt(PRICE);
        long book = System.currentTimeMillis();
        var intent = new SingleSymbolLiveEntry.Intent(CLIENT,SYMBOL,"long",5,BigDecimal.TEN,PRICE,
                new BigDecimal("102"),new BigDecimal("98"),null,"rule",null,
                resolver.resolve(agent,SYMBOL).toJson(),"DEMO",book,book,PRICE);
        agent.setPendingEntryJson(json.writeValueAsString(intent));
    }

    private void arm() {
        engine.processAgent(1L,false);
        assertThat(agent.getActiveContractSize()).isEqualByComparingTo("2");
        assertThat(agent.getPendingEntryJson()).isNotNull();
        assertThat(venue.stop.path("sz").asText()).isEqualTo("2");
        assertThat(venue.cancels).isZero();
    }

    private void assertExited() {
        assertThat(venue.cancels).isOne();
        assertThat(venue.entryState).isEqualTo("canceled");
        assertThat(venue.readAfterCancel).isTrue();
        assertThat(venue.open).isZero();
        assertThat(agent.getPendingEntryJson()).isNull();
        assertThat(agent.getActiveContractSize()).isEqualByComparingTo("3");
        assertThat(trade.getContractSize()).isEqualByComparingTo("3");
        assertThat(agent.getStatus()).isEqualTo(TradingAgentStatus.PAUSED);
    }

    @Test void triggeredStopLeavesFlatThenAnotherContractTradesDuringLostCancelAck() {
        arm();
        venue.stop.put("state","effective").put("ordId","stop-child");
        venue.open = 0;
        venue.loseCancelAck = true;
        engine.processAgent(1L,false);
        assertExited();
        assertThat(venue.reductions).containsExactly(1);
    }

    @Test void markCrossesStopBeforeMakerExpiresAndCancellationRacesAnotherFill() {
        arm();
        venue.mark = new BigDecimal("97");
        engine.processAgent(1L,false);
        assertExited();
        assertThat(venue.reductions.stream().mapToInt(Integer::intValue).sum()).isEqualTo(3);
    }

    private final class Venue implements OkxOrderGateway {
        int filled = 2, open = 2, cancels;
        BigDecimal mark = PRICE;
        String entryState = "partially_filled";
        boolean loseCancelAck, readAfterCancel;
        ObjectNode stop;
        final Map<String,ObjectNode> closes = new HashMap<>();
        final List<Integer> reductions = new ArrayList<>();

        List<PositionSummary> positions() {
            return open == 0 ? List.of() : List.of(new PositionSummary(SYMBOL,"net",Integer.toString(open),PRICE,
                    BigDecimal.ZERO,null,null,"isolated",BigDecimal.valueOf(5),null,null,null,
                    "OKX_DEMO","MANAGED","",mark,mark));
        }

        JsonNode row(Object item) { return json.valueToTree(Map.of("code","0","data",List.of(item))); }

        @Override public JsonNode queryOrder(Map<String,String> key) {
            String id = key.getOrDefault("clOrdId",key.get("ordId"));
            if (id.equals("stop-child")) return row(close("stop-child","stop-child",2));
            if (closes.containsKey(id)) return row(closes.get(id));
            assertThat(id).isIn(CLIENT,"entry");
            if (cancels > 0 && id.equals(CLIENT)) readAfterCancel = true;
            return row(json.createObjectNode().put("instId",SYMBOL).put("clOrdId",CLIENT).put("ordId","entry")
                    .put("side","buy").put("posSide","net").put("tdMode","isolated").put("reduceOnly",false)
                    .put("ordType","post_only").put("sz","10").put("avgPx","100").put("state",entryState)
                    .put("accFillSz",Integer.toString(filled)).put("fee","-0.05").put("feeCcy","USDT"));
        }

        @Override public JsonNode cancelOrder(Map<String,String> key) {
            assertThat(key).containsExactlyInAnyOrderEntriesOf(Map.of("instId",SYMBOL,"clOrdId",CLIENT));
            assertThat(entryState).isEqualTo("partially_filled");
            cancels++;
            filled++;
            open++;
            entryState = "canceled";
            if (loseCancelAck) throw new IllegalStateException("lost cancel reply");
            return row(Map.of("sCode","0","clOrdId",CLIENT,"ordId","entry"));
        }

        @Override public JsonNode currentAlgoOrders(Map<String,String> key) {
            if (stop != null && "live".equals(stop.path("state").asText()) && key.get("ordType").equals("conditional"))
                return row(stop);
            return json.valueToTree(Map.of("code","0","data",List.of()));
        }

        @Override public JsonNode queryAlgoOrder(Map<String,String> key) { return row(stop); }

        @Override public JsonNode placeAlgoOrder(Map<String,String> order) {
            assertThat(order).containsEntry("reduceOnly","true").containsKey("slTriggerPx");
            assertThat(stop).isNull();
            stop = json.valueToTree(order);
            stop.put("state","live").put("algoId","stop");
            return row(Map.of("sCode","0","algoId","stop"));
        }

        ObjectNode close(String id,String client,int size) {
            return json.createObjectNode().put("instId",SYMBOL).put("clOrdId",client).put("ordId",id)
                    .put("posSide","net").put("side","sell").put("state","filled").put("ordType","market")
                    .put("accFillSz",Integer.toString(size)).put("avgPx","97").put("fee","-0.05").put("feeCcy","USDT");
        }

        @Override public JsonNode placeOrder(Map<String,Object> order) {
            assertThat(order).containsEntry("reduceOnly","true").containsEntry("side","sell")
                    .containsEntry("ordType","market");
            int size = new BigDecimal(order.get("sz").toString()).intValueExact();
            assertThat(size).isBetween(1,open);
            open -= size;
            reductions.add(size);
            String id = order.get("clOrdId").toString();
            assertThat(closes.put(id,close(id+"ord",id,size))).isNull();
            return row(Map.of("sCode","0","ordId",id+"ord","clOrdId",id));
        }
    }
}
