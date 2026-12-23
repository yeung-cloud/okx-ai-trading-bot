package com.example.quant.agent.journal;

import com.example.quant.latency.ExecutionTelemetry.Trace;
import com.example.quant.agent.journal.DecisionJournal.Event;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.assertThat;

class ExecutionReceiptsTest {
    private static final Instant AT = Instant.parse("2026-12-01T01:02:03.000Z");

    private Trace trace(Long offset) {
        return new Trace("s","d",1L,"BTC-USDT-SWAP","DEMO","TRADE","ACK",null,"DEMO",
                Map.of(),Map.of("orderSubmittedAt",AT),1.5,null,offset,offset==null ? null : 3L);
    }

    private Event event(String stage,long at,String qty,String price,String id) {
        var data = "AUTHORIZED".equals(stage)
                ? Map.of("submittedOrder",Map.of("sz","3","side","buy","clOrdId","d"))
                : Map.of("level","ENTRY","exchangeOrderId","ord","side","buy","expectedPrice","100",
                    "executedAt",AT.plusMillis(at).toString(),"size",qty,"exchangeTradeId",id);
        return new Event(at,"d",null,1L,"BTC-USDT-SWAP","LONG",stage,null,new BigDecimal(price),
                "risk",AT.plusMillis(at),new ObjectMapper().valueToTree(data));
    }

    private final Event approval = event("AUTHORIZED",0,"3","100","a");
    private final Event part = event("FILL",150,"1","100.04","p");
    private final Event remainder = event("FILL",270,"2","100.01","q");

    @Test void unverifiableOrSimulatedSourcesCannotBorrowExchangeReceipts() {
        var observed = trace(50L);
        for (var source : java.util.Arrays.asList(null, "DISABLED","UNKNOWN","LIVE","SIMULATED")) {
            var other = new Trace(observed.signalId(), observed.decisionId(), 1L, observed.symbol(), "DEMO",
                    "TRADE", "ACK", null, source, observed.stages(), observed.timestamps(), 1.5,null,50L,3L);
            var receipts = List.of(approval,part,remainder);
            assertThat(ExecutionReceipts.attach(other,receipts)).isSameAs(other);
            assertThat(ExecutionReceipts.duplicateOrders(List.of(other),receipts)).isEmpty();
        }
    }
    @Test void aWithdrawnPreSendApprovalIsNotAnotherFillAndConflictingOrderIdsInvalidateSlippage() {
        var mapper = new ObjectMapper();
        var rejected = event("REJECTED",1,"3","100","r");
        var withdrawn = event("AUTHORIZED",0,"3","100","a");
        ((com.fasterxml.jackson.databind.node.ObjectNode)withdrawn.facts()).put("attempt","abandoned");
        ((com.fasterxml.jackson.databind.node.ObjectNode)rejected.facts()).put("attempt","abandoned").put("sent",false);
        var items = List.of(withdrawn,rejected,approval,part,remainder);
        assertThat(ExecutionReceipts.attach(trace(50L),items).actualBps()).isEqualTo(2.0);
        var ack = new Event(1,"d",null,1L,"BTC-USDT-SWAP","LONG","ACK",null,null,
                "risk", AT, mapper.valueToTree(Map.of("exchangeOrderId","other")));
        assertThat(ExecutionReceipts.attach(trace(50L),List.of(approval,ack,part,remainder)).actualBps()).isNull();
    }

    @Test void partialIsNeverReportedAsFinalAndClockUncertaintyNeverBecomesZeroLatency() {
        var partial = ExecutionReceipts.attach(trace(50L),List.of(approval,part));
        assertThat(partial.timestamps()).containsEntry("firstFillAt",AT.plusMillis(150)).doesNotContainKey("finalFillAt");
        assertThat(partial.stages()).containsEntry("first_fill",100.0).doesNotContainKey("final_fill");
        assertThat(partial.actualBps()).isNull();
        var uncertain = ExecutionReceipts.attach(trace(null),List.of(part,remainder,approval));
        assertThat(uncertain.timestamps()).containsEntry("finalFillAt",AT.plusMillis(270));
        assertThat(uncertain.stages()).isEmpty();
        assertThat(ExecutionReceipts.attach(trace(149L),List.of(approval,part)).stages()).isEmpty();
    }

    @Test void onlyMatchedCompleteEntryUsesVwapAndExchangeOffset() {
        var t = ExecutionReceipts.attach(trace(50L),List.of(remainder,part,approval));
        assertThat(t.timestamps()).containsEntry("firstFillAt",AT.plusMillis(150)).containsEntry("finalFillAt",AT.plusMillis(270));
        assertThat(t.stages()).containsEntry("first_fill",100.0).containsEntry("final_fill",220.0);
        assertThat(t.actualBps()).isEqualTo(2.0);
        assertThat(ExecutionReceipts.attach(trace(null),List.of(part,part,part,approval)).actualBps()).isNull();
        assertThat(ExecutionReceipts.attach(trace(null),List.of(part,remainder)).actualBps()).isNull();
    }
}
