package com.example.quant.realtime.ws;

import com.example.quant.agent.market.OrderBookLiquidityService;
import com.example.quant.agent.scan.ScanContext;
import com.example.quant.config.AgentProperties;
import com.example.quant.config.RealtimeProperties;
import com.example.quant.config.TradingMode;
import com.example.quant.config.TradingProperties;
import com.example.quant.crypto.OkxMarketService;
import com.example.quant.crypto.OkxRestClient;
import com.example.quant.crypto.filter.FilterContext;
import com.example.quant.crypto.filter.FilterFunnel;
import com.example.quant.crypto.filter.FilterOutcome;
import com.example.quant.crypto.filter.OrderBookPrefilter;
import com.example.quant.latency.ExecutionPulse;
import com.example.quant.okxtrade.OkxInstrumentRules;
import com.example.quant.okxtrade.OkxInstrumentRulesProvider;
import com.example.quant.realtime.state.InMemoryMarketStateStore;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.math.BigDecimal;
import java.net.http.WebSocket;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.test.util.ReflectionTestUtils;

import static com.example.quant.realtime.ws.ScanOrderBookTest.*;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

/** Inert public connector, fake exchange timestamps, real throttling, real JSON frames and local timing. */
class ScanDepthIntegrationTest {
    static final int COUNT = 40;
    final AtomicReference<Instant> current = new AtomicReference<>(NOW);
    volatile long started;
    final AtomicInteger reads = new AtomicInteger(), callbacks = new AtomicInteger();
    final List<WebSocket> sockets = new ArrayList<>();
    final List<WebSocket.Listener> listeners = new ArrayList<>();
    final List<FilterContext> contracts = new ArrayList<>();
    final Map<String,ObjectNode> remote = new HashMap<>();
    final SimpleMeterRegistry registry = new SimpleMeterRegistry();
    final OkxRealtimeMarketWebSocketClient stream;
    final OrderBookPrefilter wsGate, restGate;
    final OrderBookLiquidityService execution;
    final long[] deltas = new long[COUNT*611];

    @SuppressWarnings("unchecked")
    ScanDepthIntegrationTest() {
        var clock = mock(Clock.class,withSettings().stubOnly());
        when(clock.instant()).thenAnswer(call -> started==0 ? current.get() :
                NOW.plusSeconds(2).plusNanos(System.nanoTime()-started));
        var settings = new RealtimeProperties();
        settings.ws().setEnabled(true);
        stream = new OkxRealtimeMarketWebSocketClient(settings,new TradingProperties(TradingMode.DEMO,false,120,false),
                new InMemoryMarketStateStore(current::get),null,JSON,registry,(uri,listener) -> {
            var ws = mock(WebSocket.class,withSettings().stubOnly());
            when(ws.sendText(any(),eq(true))).thenReturn(CompletableFuture.completedFuture(ws));
            sockets.add(ws);
            listeners.add(listener);
            listener.onOpen(ws);
            return CompletableFuture.completedFuture(ws);
        },clock);
        var bus = new ExecutionPulse();
        bus.subscribe(e -> callbacks.incrementAndGet());
        stream.configureTrading(bus,mock(OkxMarketService.class));
        var rest = mock(OkxRestClient.class,withSettings().stubOnly());
        var specs = mock(OkxInstrumentRulesProvider.class);
        for (int i=0;i<COUNT;i++) {
            String token = "TEST"+i;
            String symbol = token+"-USDT-SWAP";
            contracts.add(new FilterContext(symbol,token,BigDecimal.valueOf(100),BigDecimal.TEN,null,null,null,null,null));
            var rule = new OkxInstrumentRules(symbol,BigDecimal.ONE,token,BigDecimal.ONE,
                    BigDecimal.ONE,new BigDecimal(".0001"));
            when(specs.rules(symbol)).thenReturn(rule);
            when(specs.cachedRules(symbol)).thenReturn(rule);
            var url = "/api/v5/market/books?instId="+symbol+"&sz=50";
            when(rest.publicGet(eq(url),any())).thenAnswer(call -> response(symbol));
            when(rest.publicGet(url)).thenAnswer(call -> response(symbol));
        }
        var config = new AgentProperties();
        execution = new OrderBookLiquidityService(rest,config,specs);
        var source = (ObjectProvider<OkxRealtimeMarketWebSocketClient>)mock(ObjectProvider.class);
        when(source.getIfAvailable()).thenReturn(stream);
        ReflectionTestUtils.invokeMethod(execution,"tradingSource",source,bus);
        wsGate = new OrderBookPrefilter(execution);
        restGate = new OrderBookPrefilter(new OrderBookLiquidityService(rest,config,specs));
    }

    ObjectNode response(String symbol) {
        reads.incrementAndGet();
        var r = JSON.createObjectNode().put("code","0");
        r.putArray("data").add(remote.get(symbol));
        return r;
    }

    String symbol(int index) { return contracts.get(index).instId(); }

    void frame(int i,String text) {
        listeners.get(i/20).onText(sockets.get(i/20),text,true);
    }

    void connect(int count) {
        stream.prepareScanBooks(contracts.subList(0,count).stream().map(FilterContext::instId).toList());
        stream.maintainConnections();
        current.set(NOW.plusSeconds(2));
        stream.maintainConnections();
        assertThat(sockets.size()).isEqualTo((count+19)/20);
        for (int i=0;i<count;i++) {
            var arg = JSON.createObjectNode().put("instId",symbol(i)).put("channel","books");
            frame(i,JSON.createObjectNode().put("event","subscribe").set("arg",arg).toString());
            var snapshot = row(-1,1,current.get());
            var ref = row(-1,1,current.get());
            for (String side:List.of("bids","asks")) {
                for (int k=1;k<=400;k++) {
                    int offset = side.equals("asks") ? k : -k;
                    var level = JSON.createArrayNode().add(BigDecimal.valueOf(1000000+offset,4).toPlainString())
                            .add(i%4==0 ? "0.001":"500").add("0").add("1");
                    ((ArrayNode)snapshot.get(side)).add(level);
                    if (k<=50) ((ArrayNode)ref.get(side)).add(level.deepCopy());
                }
            }
            remote.put(symbol(i),ref);
            frame(i,message(i,"snapshot",snapshot));
        }
    }

    String message(int index,String action,ObjectNode row) {
        var envelope = JSON.createObjectNode().put("action",action);
        envelope.putObject("arg").put("instId",symbol(index)).put("channel","books");
        envelope.putArray("data").add(row);
        return envelope.toString();
    }

    void update(int count,int step,Instant at) {
        current.set(at);
        for (int i=0;i<count;i++) {
            var d = row(step,step+1,at);
            String side = step%2==0 ? "asks" : "bids";
            var ref = remote.get(symbol(i));
            ref.put("ts",Long.toString(at.toEpochMilli()));
            for (int j=0;j<8;j++) {
                int index = (step*7+j)%50;
                var level = (ArrayNode)ref.get(side).get(index);
                String size = i%4==0 ? "0.002":Integer.toString(500 + (step+j)%9);
                level.set(1,JSON.getNodeFactory().textNode(size));
                ((ArrayNode)d.get(side)).add(level);
            }
            String json = message(i,"update",d);
            long start = System.nanoTime();
            frame(i,json);
            deltas[(step-1)*count+i] = System.nanoTime()-start;
        }
    }

    FilterOutcome run(OrderBookPrefilter gate,int count) {
        return gate.apply(new FilterOutcome(contracts.subList(0,count),List.of(),new FilterFunnel()),
                ScanContext.unbounded("SIMULATED_DEPTH"));
    }

    static void same(FilterOutcome a,FilterOutcome b,int total) {
        assertThat(a.books()).hasSize(total).isEqualTo(b.books());
        assertThat(a.passed()).isNotEmpty().isEqualTo(b.passed());
        assertThat(a.rejected()).isNotEmpty().isEqualTo(b.rejected());
    }

    void close() {
        stream.stop();
        registry.close();
    }

    @Test void aMissingSequenceRestoresTheOriginalReadAndAllFiftyLevelDecisionsAreIdentical() {
        try {
            connect(8);
            update(8,1,current.get().plusMillis(100));
            var screen = run(wsGate,8);
            assertThat(reads).hasValue(0);
            var control = run(restGate,8);
            same(screen,control,8);
            assertThat(reads).hasValue(8);
            assertThat(execution.snapshot(symbol(1))).isEqualTo(screen.books().get(symbol(1)));
            assertThat(reads).hasValue(9);
            frame(1,message(1,"update",row(4,5,current.get())));
            same(run(wsGate,8),control,8);
            assertThat(reads).hasValue(17);
            assertThat(callbacks).hasValue(0);
        } finally { close(); }
    }

    // Optional elapsed-time profile. Neither a remote endpoint nor an account is available.
    public static void main(String[] args) throws Exception {
        try {
            new ScanDepthIntegrationTest().profile();
        } finally { System.out.flush(); }
    }

    void profile() throws InterruptedException {
        try {
            connect(COUNT);
            started = System.nanoTime();
            update(COUNT,1,NOW.plusSeconds(2).plusNanos(System.nanoTime()-started));
            var local = run(wsGate,COUNT);
            assertThat(reads).hasValue(0);
            same(local,run(restGate,COUNT),COUNT);
            for (int trial=0;trial<10;trial++) {
                update(COUNT,trial+2,NOW.plusSeconds(2).plusNanos(System.nanoTime()-started));
                stream.maintainConnections();
                int before = reads.get();
                long start = System.nanoTime();
                var prepared = run(wsGate,COUNT);
                long wsNs = System.nanoTime()-start;
                assertThat(reads.get()).isEqualTo(before);
                start = System.nanoTime();
                var original = run(restGate,COUNT);
                long restNs = System.nanoTime()-start;
                same(prepared,original,COUNT);
                assertThat(reads.get()-before).isEqualTo(COUNT);
                assertThat(reads).hasValue(COUNT*(trial+2));
                System.out.printf("DEPTH_PAIR restNs=%d wsNs=%d allowed=%d denied=%d%n",restNs,wsNs,
                        prepared.passed().size(),prepared.rejected().size());
            }
            long start = System.nanoTime();
            int scanned = 0;
            for (int i=1;i<=600;i++) {
                var remain = start + i*100_000_000L-System.nanoTime();
                if (remain>0) java.util.concurrent.TimeUnit.NANOSECONDS.sleep(remain);
                update(COUNT,i+11,NOW.plusSeconds(2).plusNanos(System.nanoTime()-started));
                if (i%10==0) {
                    stream.maintainConnections();
                    var result = run(wsGate,COUNT);
                    assertThat(result.books()).hasSize(COUNT);
                    assertThat(result.passed()).hasSize(local.passed().size());
                    assertThat(result.rejected()).hasSize(local.rejected().size());
                    for (int j=0;j<COUNT;j++) {
                        var id = symbol(j);
                        assertThat(result.books().get(id)).isEqualTo(execution.snapshot(id));
                    }
                    scanned++;
                }
            }
            long elapsed = System.nanoTime()-start;
            assertThat(reads).hasValue(COUNT*(11+scanned));
            assertThat(callbacks).hasValue(0);
            var sorted = Arrays.copyOfRange(deltas,11*COUNT,611*COUNT);
            Arrays.sort(sorted);
            int n = sorted.length;
            System.out.printf("DEPTH_STREAM count=%d cycles=%d elapsedNs=%d p50Ns=%d p95Ns=%d p99Ns=%d maxNs=%d%n",
                    n,scanned,elapsed,sorted[n/2-1],sorted[n*95/100-1],sorted[n*99/100-1],sorted[n-1]);
        } finally { close(); }
    }
}
