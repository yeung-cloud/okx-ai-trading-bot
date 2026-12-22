package com.example.quant.agent.market;

import com.example.quant.agent.scan.ScanContext;
import com.example.quant.config.AgentProperties;
import com.example.quant.crypto.OkxRestClient;
import com.example.quant.crypto.filter.FilterContext;
import com.example.quant.crypto.filter.FilterFunnel;
import com.example.quant.crypto.filter.FilterOutcome;
import com.example.quant.crypto.filter.OrderBookPrefilter;
import com.example.quant.okxtrade.OkxInstrumentRules;
import com.example.quant.okxtrade.OkxInstrumentRulesProvider;
import com.example.quant.realtime.event.MarketEvent.BookEvent;
import com.example.quant.realtime.event.MarketEvent.BookLevel;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.mockito.ArgumentMatchers.*;

class BookPrefilterParityTest {
    private static final String SYMBOL = "ETH-USDT-SWAP";
    private static final Instant AT = Instant.parse("2026-12-22T07:01:02Z");

    static class Fixture implements OkxInstrumentRulesProvider {
        final OkxRestClient rest = mock(OkxRestClient.class,withSettings().stubOnly());
        final AtomicInteger requests = new AtomicInteger();
        final AgentProperties properties = new AgentProperties();
        final JsonNode remote;
        final List<BookLevel> bids, asks;
        boolean warm = true;
        String currency = "ETH";

        Fixture(String bidPrice, String askPrice, String size) {
            bids = prices(bidPrice,size,-1);
            asks = prices(askPrice,size,1);
            remote = new ObjectMapper().valueToTree(Map.of("code","0","data",List.of(Map.of(
                    "ts", AT.toEpochMilli(),"bids",levels(bids,-1),"asks",levels(asks,1)))));
        }
        private List<BookLevel> prices(String start, String size, int sign) {
            var result = new ArrayList<BookLevel>();
            for (int i=0; i<5; i++) result.add(new BookLevel(new BigDecimal(start)
                    .add(BigDecimal.valueOf(sign*3L*i,2)),new BigDecimal(size)));
            return List.copyOf(result);
        }
        private List<List<String>> levels(List<BookLevel> input,int direction) {
            var levels = new ArrayList<List<String>>();
            for (var r:input) levels.add(List.of(r.price().toPlainString(),r.size().toPlainString()));
            for (int i=1; i<=45; i++) levels.add(List.of(
                    input.get(4).price().add(BigDecimal.valueOf(i*direction)).toPlainString(),"5000"));
            return levels;
        }
        final Map<String,BookEvent> events = new java.util.concurrent.ConcurrentHashMap<>();
        BookEvent event(String id) { return events.computeIfAbsent(id,s -> new BookEvent(s,bids,asks,null,AT,AT)); }
        @Override public OkxInstrumentRules rules(String id) {
            return new OkxInstrumentRules(id,BigDecimal.ONE,currency,BigDecimal.ONE,BigDecimal.ONE,new BigDecimal(".01"));
        }
        public OkxInstrumentRules cachedRules(String id) { return warm ? rules(id) : null; }
        OrderBookLiquidityService service(Function<String,BookEvent> source) {
            org.mockito.stubbing.Answer<JsonNode> load = call -> { requests.incrementAndGet(); return remote; };
            doAnswer(load).when(rest).publicGet(anyString());
            doAnswer(load).when(rest).publicGet(anyString(),nullable(Duration.class));
            var service = new OrderBookLiquidityService(rest,properties,this);
            // The very same fixture also compiles against V1. That build only runs the REST arm.
            if (source != null) org.springframework.test.util.ReflectionTestUtils
                    .invokeMethod(service, "selectFrom", source);
            return service;
        }
    }

    static FilterOutcome run(OrderBookPrefilter gate,int n) {
        var input = java.util.stream.IntStream.range(0,n).mapToObj(i -> {
            var base=i==0 ? "ETH" : i==1 ? "BTC" : "FIX"+i;
            return new FilterContext(base+"-USDT-SWAP",base,new BigDecimal("100"),BigDecimal.TEN,null,null,null,null,null);
        }).toList();
        return gate.apply(new FilterOutcome(input,List.of(),new FilterFunnel()),ScanContext.unbounded("isolated"));
    }

    @ParameterizedTest
    @CsvSource({"99.99,100.01,100,ETH,true","99.99,100.01,5000,USDT,true","99.99,100.01,1,ETH,false",
            "99.95,100.05,5000,USDT,false","99.96,100.04,25,ETH,false"})
    void fullPriceBandMatchesRestForBothSidesAndAllDecimals(String bid,String ask,String size,String ccy,boolean tradable) {
        var f = new Fixture(bid,ask,size);
        f.currency = ccy;
        var service = f.service(f::event);
        var filtered = run(new OrderBookPrefilter(service),1);
        assertThat(f.requests).hasValue(0);
        assertThat(filtered.books().get(SYMBOL).tradable()).isEqualTo(tradable);
        assertThat(filtered.books().get(SYMBOL)).isEqualTo(service.snapshot(SYMBOL));
        assertThat(f.requests).hasValue(1); // The final approval path still makes a separate observation.
    }

    @Test void incompleteBandMalformedOrUnverifiedEvidenceAlwaysUsesTheOriginalRestGate() {
        var f = new Fixture("99.99","100.01","100");
        var duplicate = new ArrayList<>(f.bids);
        duplicate.set(2,f.bids.get(1));
        var shallow = f.bids.stream().map(b -> new BookLevel(b.price().movePointLeft(1).add(new BigDecimal("90")),b.size())).toList();
        for (var bad : Arrays.asList(null, f.event("BTC-USDT-SWAP"),
                new BookEvent(SYMBOL,duplicate,f.asks,null,AT,AT),
                new BookEvent(SYMBOL,shallow,f.asks,null,AT,AT),
                new BookEvent(SYMBOL,f.bids.subList(0,4),f.asks,null,AT,AT))) {
            var snapshot = run(new OrderBookPrefilter(f.service(ignored -> bad)),1);
            assertThat(snapshot.passed()).hasSize(1);
        }
        f.warm = false;
        run(new OrderBookPrefilter(f.service(f::event)),1);
        assertThat(f.requests).hasValue(6);
    }

    @Test void mixedCoverageKeepsEveryCandidateInInputOrderAndDoesNotSpendPublicSlotsOnLocalReads() {
        var f = new Fixture("99.99","100.01","100");
        var reference = run(new OrderBookPrefilter(f.service(null)),12);
        f.requests.set(0);
        var mixed = run(new OrderBookPrefilter(f.service(symbol -> symbol.startsWith("FIX") ? f.event(symbol) : null)),12);
        assertThat(f.requests).hasValue(2);
        assertThat(mixed.passed()).containsExactlyElementsOf(reference.passed());
        assertThat(mixed.rejected()).isEqualTo(reference.rejected());
        assertThat(mixed.books()).isEqualTo(reference.books());
    }
}
