package com.example.quant.realtime.ws;

import com.example.quant.config.OkxProperties;
import com.example.quant.config.RealtimeProperties;
import com.example.quant.config.TradingMode;
import com.example.quant.config.TradingProperties;
import com.example.quant.crypto.OkxMarketService;
import com.example.quant.crypto.OkxRestClient;
import com.example.quant.crypto.OkxRestResilience;
import com.example.quant.latency.ExecutionPulse;
import com.example.quant.realtime.state.InMemoryMarketStateStore;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.LongAdder;
import org.springframework.test.util.ReflectionTestUtils;

/** Manually requested, anonymous public observations. No application context, private API or orders. */
public final class PublicFeedProfile {
    private static final List<String> SYMBOLS = List.of("BTC-USDT-SWAP","ETH-USDT-SWAP");
    private static final String INSTRUMENTS = "/api/v5/public/instruments?instType=SWAP";
    private static final String TICKERS = "/api/v5/market/tickers?instType=SWAP";
    private static final String TIME = "/api/v5/public/time";
    private static final ObjectMapper JSON = new ObjectMapper();

    private PublicFeedProfile() {}

    private static final class PublicData extends OkxRestClient {
        private final OkxRestClient delegate;

        PublicData() {
            var props = new OkxProperties(new OkxProperties.Api("https://www.okx.com", "", "", ""),
                    new OkxProperties.Websocket("", "", 0, 0, 0));
            delegate = new OkxRestClient(props,null,null,JSON);
            ReflectionTestUtils.setField(delegate,"resilience",OkxRestResilience.defaultInstance());
            if (delegate.tradingMode()!=TradingMode.DISABLED) throw new AssertionError();
        }

        @Override public JsonNode publicGet(String path, Duration timeout) {
            if (!TIME.equals(path) && !INSTRUMENTS.equals(path) && !TICKERS.equals(path)
                    && SYMBOLS.stream().noneMatch(s ->
                    ("/api/v5/market/candles?instId="+s+"&bar=1m&limit=30").equals(path)))
                throw new AssertionError("unapproved public request");
            return delegate.publicGet(path,timeout);
        }

        @Override public JsonNode privateGet(String route) { throw new AssertionError("no private API"); }

        void clock(String phase) throws Exception {
            for (int i=0; i<5; i++) {
                long startMs=System.currentTimeMillis(), start=System.nanoTime();
                var time=publicGet(TIME,Duration.ofSeconds(5));
                long elapsed=System.nanoTime()-start;
                long endMs=System.currentTimeMillis();
                long stamp=time.path("data").path(0).path("ts").asLong();
                if (stamp<=0 || !"0".equals(time.path("code").asText())) throw new AssertionError("invalid clock");
                System.out.println("CLOCK "+phase+" "+startMs+" "+stamp+" "+endMs+" "+elapsed);
                Thread.sleep(270);
            }
        }
    }

    private static final class Samples implements ExecutionPulse.Observer {
        private final Map<String,LongAdder> counts = new ConcurrentHashMap<>();
        private final long[] values = new long[300_000];
        private final String[] labels = new String[values.length];
        private int size;
        private boolean overflow;

        @Override public synchronized void measure(String label,long nanos) {
            if (size>=values.length) { overflow=true; return; }
            values[size]=nanos;
            labels[size++]=label;
        }
        @Override public void count(String label) {
            counts.computeIfAbsent(label,k -> new LongAdder()).increment();
        }
        void market(ExecutionPulse.Trigger event) {
            long now=System.nanoTime();
            if (event.owner()!=null || !SYMBOLS.contains(event.symbol()))
                throw new AssertionError("unexpected data");
            String key=event.symbol().substring(0,3)+"_"+event.cause();
            measure(key+"_local",now-event.receivedNanos());
            if (event.event() instanceof com.example.quant.realtime.event.MarketEvent.CandleEvent candle
                    && candle.confirmed()) {
                measure(key+"_since_minute_end",Duration.between(candle.openTime().plusSeconds(60),
                        candle.receivedAt()).toNanos());
            }
            if (!"CANDLE".equals(event.cause()))
                measure(key+"_age",(event.receivedAt().toEpochMilli()-event.exchangeAt().toEpochMilli())*1_000_000);
        }
        synchronized void output() {
            if (overflow) throw new IllegalStateException("sample overflow");
            for (int i=0;i<size;i++) System.out.println("SAMPLE "+labels[i]+" "+values[i]);
            counts.forEach((k,v) -> System.out.println("COUNT "+k+" "+v));
        }
    }
    // Sample a fixed, relatively liquid set. This measures cache availability, not agent admission.
    private static List<String> candidates(PublicData rest, Set<String> ids) {
        var values = new java.util.TreeMap<String,java.math.BigDecimal>();
        var root = rest.publicGet(TICKERS,Duration.ofSeconds(8));
        if (!"0".equals(root.path("code").asText())) throw new IllegalStateException("invalid ticker response");
        for (JsonNode t : root.required("data")) {
            String name = t.path("instId").asText();
            if (!ids.contains(name) || !name.matches("[A-Z0-9]{1,24}-USDT-SWAP")) continue;
            if (t.path("volCcy24h").asText().isBlank() || t.path("last").asText().isBlank()) continue;
            var price = new java.math.BigDecimal(t.required("last").asText());
            var volume = new java.math.BigDecimal(t.required("volCcy24h").asText());
            if (price.signum()>0 && volume.signum()>0) values.put(name,price.multiply(volume));
        }
        var list = values.entrySet().stream().sorted(Map.Entry.<String,java.math.BigDecimal>comparingByValue()
                .reversed().thenComparing(Map.Entry::getKey)).limit(40).map(Map.Entry::getKey).toList();
        if (list.size()!=40) throw new IllegalStateException("insufficient public observations");
        System.out.println("SELECTION "+Instant.now()+" "+ids.size()+" "+values.size()+" "+String.join(",",list));
        return list;
    }

    @SuppressWarnings("unchecked")
    private static Map<String,ScanOrderBook> lane(OkxRealtimeMarketWebSocketClient client, String name) {
        Object session = ReflectionTestUtils.getField(client,name);
        return (Map<String,ScanOrderBook>)ReflectionTestUtils.getField(session,"depth");
    }

    private static void scan(OkxRealtimeMarketWebSocketClient client, PublicData rest,
                             ExecutionPulse pulse, Samples stats) throws Exception {
        try (var rules = new com.example.quant.okxtrade.OkxInstrumentRulesService(rest)) {
            var ids = candidates(rest,rules.liveCryptoUsdtSwapIds(Duration.ofSeconds(8)));
            var screens = new com.example.quant.agent.market.OrderBookLiquidityService(rest,
                    new com.example.quant.config.AgentProperties(),rules);
            var beans = new org.springframework.beans.factory.support.StaticListableBeanFactory();
            beans.addBean("obs",client);
            ReflectionTestUtils.invokeMethod(screens,"tradingSource",beans.getBeanProvider(client.getClass()),pulse);
            var first = lane(client,"depthOne");
            var second = lane(client,"depthTwo");
            screens.preparePrefilter(ids);
            long origin = System.nanoTime(), next=origin, nextSample=origin+5_000_000_000L;
            int rounds=0;
            while (System.nanoTime()-origin<125_000_000_000L) {
                long now = System.nanoTime();
                if (now>=next) {
                    client.maintainConnections();
                    next=now+1_000_000_000L;
                }
                if (now>=nextSample) {
                    int usable=0;
                    long started=System.nanoTime();
                    long mask=0;
                    for (int i=0;i<ids.size();i++) {
                        String symbol=ids.get(i);
                        var value=screens.prefilter(symbol);
                        if (value==null) {
                            // No fallback traffic. This diagnostic is a second observation immediately after a miss.
                            var ladder=first.getOrDefault(symbol,second.get(symbol));
                            var meta=ladder==null ? null : ladder.metadata();
                            var at=Instant.now();
                            if (meta==null) stats.count("absent");
                            else if (meta.receivedAt().isBefore(at.minusMillis(250))) stats.count("receipt_old");
                            else if (meta.observedAt().isBefore(at.minusMillis(250))) stats.count("observed_old");
                            else stats.count("other_miss");
                            continue;
                        }
                        stats.count(symbol+"_usable");
                        mask|=1L<<i;
                        usable++;
                    }
                    System.out.println("SWEEP "+rounds+" "+usable+" "+(System.nanoTime()-started)
                            +" "+(started-origin)+" "+mask);
                    nextSample=now+25_000_000L;
                    rounds++;
                }
                Thread.sleep(2);
            }
            System.out.println("PUBLIC_SCAN "+rounds+" "+(System.nanoTime()-origin)+" "+pulse.diagnosticFailures());
            if (rounds==0 || !stats.counts.containsKey("prefilter_depth") || pulse.diagnosticFailures()!=0)
                throw new AssertionError("no usable depth observations");
        } finally {
            client.stop();
            stats.output();
        }
    }

    public static void main(String[] args) throws Exception {
        if (args.length!=1 || !Set.of("--public-only","--public-smoke","--public-scan").contains(args[0]))
            throw new IllegalArgumentException("explicit public observation flag required");
        boolean shortRun=args[0].equals("--public-smoke");
        var settings=new RealtimeProperties();
        settings.ws().setEnabled(true);
        // Only anonymous market channels. TradingMode.DISABLED never resolves an account.
        settings.ws().setDemoPublicUrl("wss://ws.okx.com/ws/v5/public");
        settings.ws().setDemoBusinessUrl("wss://ws.okx.com/ws/v5/business");
        var disabled=new TradingProperties(TradingMode.DISABLED,true,60,true);
        var reg=new SimpleMeterRegistry();
        var client=new OkxRealtimeMarketWebSocketClient(settings,disabled,
                new InMemoryMarketStateStore(Instant::now),null,null,JSON,reg);
        var rest=new PublicData();
        var pulse=new ExecutionPulse();
        var stats=new Samples();
        pulse.observe(stats);
        pulse.subscribe(stats::market);
        client.configureTrading(pulse,new OkxMarketService(rest));
        if (args[0].equals("--public-scan")) {
            try { scan(client,rest,pulse,stats); }
            finally { reg.close(); }
            return;
        }
        long origin;
        int polls=0, healthy=0;
        try {
            rest.clock("before");
            origin=System.nanoTime();
            long next=origin;
            client.onBindingsChanged(Set.copyOf(SYMBOLS));
            client.prepareScanBooks(SYMBOLS);
            while (System.nanoTime()-origin<(shortRun?12:185)*1_000_000_000L) {
                long now=System.nanoTime();
                if (now>=next) {
                    client.maintainConnections();
                    next+=1_000_000_000L;
                    System.out.println("STATUS "+Instant.now()+" "+client.tradingStatus()+" "+pulse.unavailable());
                }
                if (now-origin>=5_000_000_000L) {
                    polls++;
                    if ("CONNECTED".equals(client.tradingStatus())) healthy++;
                    for (String s:SYMBOLS) {
                        String id=s.substring(0,3);
                        if (pulse.trusted(s)) stats.count(id+"_trusted");
                        if (client.prefilterBook(s)!=null) stats.count(id+"_books5_usable");
                        long read=System.nanoTime();
                        var book=client.scanBook(s);
                        stats.measure(id+"_scan_lookup",System.nanoTime()-read);
                        if (book!=null) {
                            if (book.bids().size()!=50 || book.asks().size()!=50 || !s.equals(book.symbol()))
                                throw new AssertionError("incomplete book");
                            stats.count(id+"_usable");
                        }
                    }
                }
                Thread.sleep(50);
            }
        } finally { client.stop(); }
        var end=System.nanoTime();
        rest.clock("after");
        stats.output();
        System.out.println("DROPPED "+reg.get("quant.ws.messages.dropped").counter().count());
        System.out.println("DISCONNECTS "+reg.get("quant.ws.disconnects").counter().count());
        System.out.println("PUBLIC_FEED "+polls+" "+healthy+" "+(end-origin)+" "+pulse.diagnosticFailures());
        reg.close();
        if (healthy==0 || pulse.diagnosticFailures()!=0) throw new AssertionError("no healthy observations");
    }
}
