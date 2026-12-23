package com.example.quant.agent.platform;

import com.example.quant.account.dto.PositionSummary;
import com.example.quant.crypto.OkxMarketService;
import com.example.quant.okxtrade.OkxInstrumentRules;
import com.example.quant.realtime.event.MarketEvent;
import com.fasterxml.jackson.databind.JsonNode;
import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.springframework.test.util.ReflectionTestUtils;

import static com.example.quant.agent.platform.ExecutionRegimeReplayData.BTC;
import static com.example.quant.agent.platform.SingleSymbolBenchmarkFixture.*;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * Isolated point-in-time execution comparison. L2 and last print are archival.
 * Local receipt clock, mark, balances, order status, fees and fills are simulated.
 * Every point starts from the same independent account and closed history.
 */
public final class ArchiveExecution {
    private record Quote(String symbol, long at, long start, long tradeTime, long bookTime, BigDecimal price,
                         List<MarketEvent.BookLevel> bids, List<MarketEvent.BookLevel> asks) {
        static List<MarketEvent.BookLevel> levels(JsonNode rows) {
            var levels = new ArrayList<MarketEvent.BookLevel>();
            for (var p:rows) levels.add(new MarketEvent.BookLevel(n(p.get(0).asText()),n(p.get(1).asText())));
            assertThat(levels).hasSize(50);
            return List.copyOf(levels);
        }
        static Quote read(JsonNode v) {
            long at = v.required("at").longValue();
            long trade = v.required("tradeAt").longValue(), book = v.required("bookAt").longValue();
            long start = v.required("start").longValue();
            assertThat(trade).isBetween(start,at);
            assertThat(book).isBetween(start,at);
            return new Quote(v.required("symbol").asText(),at,start,trade,book,n(v.required("price").asText()),
                    levels(v.required("bids")),levels(v.required("asks")));
        }
        static List<List<String>> levels(List<MarketEvent.BookLevel> side) {
            return side.stream().map(l -> List.of(l.price().toPlainString(),l.size().toPlainString())).toList();
        }
    }

    private static final class Window extends Scenario {
        final Map<String,Quote> quotes = Collections.synchronizedMap(new LinkedHashMap<>());
        volatile java.util.concurrent.Semaphore completed;

        @Override void leave(long id) {
            var drain=completed;
            super.leave(id);
            if (drain!=null) drain.release();
        }
        final Instant asOf;
        final String topology;

        Window(boolean dispatch, ExecutionRegimeReplayData data, String topology,List<Quote> snapshot) throws Exception {
            super(0,"SINGLE",0,0,dispatch);
            this.topology = topology;
            var first=snapshot.get(0);
            asOf=Instant.ofEpochMilli(first.at);
            Instant cutoff=asOf.truncatedTo(java.time.temporal.ChronoUnit.MINUTES);
            var candles = ReflectionTestUtils.getField(engine,"directionCandles");
            data.provide((OkxMarketService) ReflectionTestUtils.getField(candles,"market"),cutoff);
            for (var quote:snapshot) {
                assertThat(quote.at).isEqualTo(first.at);
                assertThat(quote.start).isEqualTo(first.start);
                quotes.put(quote.symbol,quote);
                long id=quote.symbol.equals(BTC) ? 101 : 102;
                String user=owner("SHARED".equals(topology)?1:id);
                var account = new Account(id,user,quote.symbol) {
                    @Override List<PositionSummary> positions() {
                        if (entry==null) return List.of();
                        var px=n(entry.path("avgPx").asText());
                        var qty=n(entry.path("accFillSz").asText());
                        var signed="sell".equals(entry.path("side").asText()) ? qty.negate() : qty;
                        var usd=qty.multiply(instrumentRules(symbol).contractValue()).multiply(px);
                        return List.of(new PositionSummary(symbol,"net",signed.toPlainString(),px,BigDecimal.ZERO,
                                null,null,"isolated",BigDecimal.valueOf(a.getMaxLeverage()),null,usd,null,
                                "OKX_DEMO","MANAGED","",quotes.get(symbol).price,quotes.get(symbol).price));
                    }
                };
                account.a.setDirectionPreference(TradingAgentDirection.BOTH);
                account.a.setNextTradeAt(asOf.minusSeconds(1));
                all.put(id,account);
                owners.computeIfAbsent(user,key -> new ArrayList<>()).add(account);
                symbols.add(quote.symbol);
                for (var bar:data.closed(quote.symbol,"1m",cutoff,300)) {
                    var end=bar.timestamp().plusSeconds(60);
                    assertThat(store.accept(new MarketEvent.CandleEvent(quote.symbol,"1m",bar.timestamp(),bar.open(),
                            bar.high(),bar.low(),bar.close(),bar.volume(),true,end,end))).isTrue();
                }
            }
        }

        @Override Instant now() { return asOf.plusMillis(offset()); }

        @Override OkxInstrumentRules instrumentRules(String symbol) {
            boolean btc=BTC.equals(symbol);
            return new OkxInstrumentRules(symbol,btc?n(".01"):n(".1"),btc?"BTC":"ETH",
                    n(".01"),n(".10"),btc?n(".1"):n(".01"),100);
        }

        @Override JsonNode get(String path) {
            var symbol=current().symbol;
            var q=quotes.get(symbol);
            if (path.contains("market/books")) {
                // Preserve the observed book age when crossing into the mock REST wall clock.
                long age=now().toEpochMilli()-q.bookTime;
                assertThat(age).isGreaterThanOrEqualTo(0);
                return row(Map.of("bids",Quote.levels(q.bids),"asks",Quote.levels(q.asks),"instId",symbol,
                        "ts",System.currentTimeMillis()-age));
            }
            if (path.contains("mark-price")) return row(Map.of("instId",symbol,"markPx",q.price,
                    "ts",System.currentTimeMillis()-(now().toEpochMilli()-q.tradeTime)));
            return super.get(path);
        }

        @Override JsonNode post(String path,Map<String,Object> payload) {
            var c=current();
            int before=c.posts;
            var ack=super.post(path,payload);
            if (c.posts>before && !c.entry.hasNonNull("px")) {
                var q=quotes.get(c.symbol);
                var side="buy".equals(c.entry.path("side").asText()) ? q.asks : q.bids;
                // Never fill the whole size at level one when that level is too thin.
                BigDecimal size=n(c.entry.path("accFillSz").asText());
                BigDecimal left=size, gross=BigDecimal.ZERO;
                for (var level:side) {
                    BigDecimal take=left.min(level.size());
                    gross=gross.add(level.price().multiply(take));
                    left=left.subtract(take);
                    if (left.signum()==0) break;
                }
                assertThat(left.signum()).isZero();
                c.entry.put("avgPx",gross.divide(size,java.math.MathContext.DECIMAL128).toPlainString());
            }
            return ack;
        }

        void cycle() throws InterruptedException {
            baseMillis=protectionRound ? offset()+100 : 0;
            int size=(int) all.values().stream().filter(c -> !holdsOnly || c.posts>0).count();
            completions=new CountDownLatch(size);
            started=System.nanoTime();
            if (!protectionRound) for (var q:quotes.values()) {
                var tick=Instant.ofEpochMilli(q.tradeTime);
                var bookTime=Instant.ofEpochMilli(q.bookTime);
                assertThat(store.accept(new MarketEvent.TickEvent(q.symbol,q.price,q.bids.get(0).price(),
                        q.asks.get(0).price(),null,tick,asOf))).isTrue();
                var book=new MarketEvent.BookEvent(q.symbol,q.bids.subList(0,5),q.asks.subList(0,5),null,bookTime,asOf);
                assertThat(store.accept(book)).isTrue();
                if (events!=null) events.publish(book,started);
            }
            if (events==null || protectionRound) engine.tick();
            assertThat(completions.await(15,TimeUnit.SECONDS)).as(topology+" "+failure.get()).isTrue();
            assertThat(failure.get()).isNull();
            assertThat(all.values()).allMatch(c -> c.error.isEmpty());
        }

        void evaluate(boolean output) throws Exception {
            prepare();
            cycle();
            long trigger=started;
            if (all.values().stream().anyMatch(c -> c.posts>0)) {
                holdsOnly=true;
                protectionRound=true;
                for (int i=0;i<4;i++) cycle();
            }
            for (var c:all.values()) {
                assertThat(c.posts).isBetween(0,1);
                var q=quotes.get(c.symbol);
                var result=json.createObjectNode().put("symbol",c.symbol).put("topology",topology)
                        .put("at",q.at).put("tradeAt",q.tradeTime).put("bookAt",q.bookTime)
                        .put("plans",c.plans).put("signal",c.signal).put("qualified",c.validDecision)
                        .put("checks",c.checked).put("approved",c.approved>0).put("risk",c.risk)
                        .put("posts",c.posts).put("protection",c.protectedCount).put("semantics",c.semantics());
                var timing=result.putObject("localNs");
                if (c.eval>0) timing.put("evaluation",c.eval-trigger).put("strategy",c.decided-c.eval);
                if (c.posts>0) {
                    assertThat(c.plans).isOne();
                    assertThat(c.validDecision).isTrue();
                    assertThat(c.approved).isPositive();
                    assertThat(c.checked).isOne();
                    assertThat(c.postMs).isBetween(0L,5000L);
                    assertThat(c.protectedCount).isEqualTo(5);
                    assertThat(c.trade.getProtectionStatus()).isIn("PROTECTION_CONFIRMED","SINGLE_TARGET_PROTECTED");
                    assertThat(c.trade.getConfirmedStopSize()).isEqualByComparingTo(c.a.getActiveContractSize());
                    assertThat(c.trade.getConfirmedStopPrice()).isEqualByComparingTo(c.trade.getSlPrice());
                    assertThat(c.legs).isNotEmpty();
                    result.put("side",c.entry.path("side").asText()).put("type",c.entry.path("ordType").asText())
                            .put("contracts",c.a.getActiveContractSize().toPlainString())
                            .put("simulationPx",c.entry.path("avgPx").asText())
                            .put("margin",c.a.getActiveMarginUsdt().toPlainString())
                            .put("stop",c.trade.getSlPrice().toPlainString()).put("target",c.trade.getTpPrice().toPlainString());
                    timing.put("submission",c.allowed-trigger).put("initialProtection",c.protectedDone-c.allowed);
                } else {
                    assertThat(c.trade).isNull();
                    assertThat(c.entry).isNull();
                    assertThat(c.legs).isEmpty();
                }
                if (output) System.out.println("SIMULATED_L2 "+result);
            }
        }
    }

    private static void burst(boolean events,ExecutionRegimeReplayData data,Path file,boolean survey) throws Exception {
        int n=0;
        try (var input=Files.newBufferedReader(file)) {
            String line;
            while ((line=input.readLine())!=null) {
                var q=Quote.read(json.readTree(line));
                if (n==0) for (int i=0;i<6;i++) try (var w=new Window(events,data,"SINGLE",List.of(q))) {
                    w.referenceOnly=survey;
                    w.evaluate(false);
                }
                try (var w=new Window(events,data,"SINGLE",List.of(q))) {
                    // The survey holds exchange time fixed at the as-of event. It measures scope and
                    // decision parity only. The separate burst mode keeps real elapsed scheduling time.
                    w.referenceOnly=survey;
                    w.evaluate(true);
                }
                n++;
            }
        }
        assertThat(n).isGreaterThan(3);
    }

    /**
     * Feed at the observed inter-frame intervals without waiting for the previous worker.
     * This measures local handling, not a live exchange or a fill. Stop at the first
     * submission or the right timer and account for every admitted wake-up.
     */
    private static JsonNode paced(boolean events, ExecutionRegimeReplayData data, List<JsonNode> source,
                                  long due) throws Exception {
        var frames=source.stream().map(Quote::read).toList();
        var left=frames.get(0);
        try (var w=new Window(events,data,"SINGLE",List.of(left))) {
            var c=w.all.values().iterator().next();
            simulateRevision(w);
            c.a.setNextTradeAt(Instant.ofEpochMilli(due));
            w.prepare();
            var done=new java.util.concurrent.Semaphore(0);
            w.completed=done;
            w.baseMillis=0;
            long start=System.nanoTime();
            w.started=start;
            var receipts=json.createArrayNode();
            int admitted=0;
            for (int i=0;i<frames.size();i++) {
                var q=frames.get(i);
                long target=start+TimeUnit.MILLISECONDS.toNanos(q.at-left.at);
                long wait;
                while ((wait=target-System.nanoTime())>0) TimeUnit.NANOSECONDS.sleep(wait);
                if (c.posts>0) break;
                long received=System.nanoTime();
                Instant local=w.now();
                var book=observe(w,q,local);
                receipts.add(received-start);
                if (source.get(i).required("timer").asBoolean()) {
                    w.engine.tick();
                } else if (events) {
                    w.events.publish(book,received);
                } else continue;
                admitted++;
            }
            assertThat(done.tryAcquire(admitted,15,TimeUnit.SECONDS)).as("draining all paced frames").isTrue();
            assertThat(w.failure.get()).isNull();
            assertThat(c.error).isEmpty();
            assertThat(c.posts).isBetween(0,1);
            assertThat(done.availablePermits()).isZero();
            w.completed=null;
            var output=json.createObjectNode().put("admitted",admitted).put("plans",c.plans)
                    .put("posts",c.posts).put("checks",c.checked).put("initialChecks",c.protectedCount)
                    .put("signal",c.signal).put("decision",c.a.getLastDecision()).put("risk",c.risk)
                    .put("initialSemantics",c.semantics());
            output.set("receiptNs",receipts);
            if (c.eval>0) output.put("lastEvalNs",c.eval-start).put("lastDecisionNs",c.decided-start);
            if (c.posts>0) {
                assertThat(c.checked).isOne();
                assertThat(c.approved).isPositive();
                assertThat(c.protectedCount).isBetween(1,5);
                assertThat(c.trade.getConfirmedStopSize()).isEqualByComparingTo(c.a.getActiveContractSize());
                assertThat(c.trade.getConfirmedStopPrice()).isEqualByComparingTo(c.trade.getSlPrice());
                output.put("postNs",c.allowed-start).put("protectedNs",c.protectedDone-start)
                        .put("side",c.entry.path("side").asText()).put("type",c.entry.path("ordType").asText());
                // The initial attached stop is checked above. Compare split targets with
                // the fixed reference only after both have completed five reconciliations.
                w.holdsOnly=true;
                w.protectionRound=true;
                for (int i=c.protectedCount; i<5; i++) w.cycle();
                assertThat(c.protectedCount).isEqualTo(5);
                assertThat(c.trade.getProtectionStatus()).isIn("PROTECTION_CONFIRMED","SINGLE_TARGET_PROTECTED");
                assertThat(c.trade.getConfirmedStopSize()).isEqualByComparingTo(c.a.getActiveContractSize());
                assertThat(c.trade.getConfirmedStopPrice()).isEqualByComparingTo(c.trade.getSlPrice());
            }
            output.put("protection",c.protectedCount).put("semantics",c.semantics());
            return output;
        }
    }

    private static MarketEvent.BookEvent observe(Window w, Quote q, Instant received) {
        w.quotes.put(q.symbol,q);
        var tick=new MarketEvent.TickEvent(q.symbol,q.price,q.bids.get(0).price(),q.asks.get(0).price(),
                null,Instant.ofEpochMilli(q.tradeTime),received);
        var book=new MarketEvent.BookEvent(q.symbol,q.bids.subList(0,5),q.asks.subList(0,5),null,
                Instant.ofEpochMilli(q.bookTime),received);
        // A print or depth already present in a previous observation can be a duplicate.
        w.store.accept(tick);
        w.store.accept(book);
        return book;
    }

    private static void simulateRevision(Window w) {
        org.mockito.Mockito.when(w.agents.save(org.mockito.Mockito.any(TradingAgentEntity.class)))
                .thenAnswer(call -> {
                    TradingAgentEntity saved=call.getArgument(0);
                    saved.setRevision(saved.getRevision()+1);
                    return saved;
                });
    }

    // A point-in-time opportunity does not necessarily survive a previous skip. Carry
    // one agent and its real cooldown state across the two timers and all intervening
    // book observations. The simulated clock is deterministic; this is not a speed test.
    private static void sequence(boolean events, ExecutionRegimeReplayData data, Path file) throws Exception {
        var input = Files.readAllLines(file).stream().map(line -> {
            try { return json.readTree(line); }
            catch (java.io.IOException invalid) { throw new IllegalArgumentException(invalid); }
        }).toList();
        var left = Quote.read(input.get(0));
        var right = Quote.read(input.get(input.size()-1));
        assertThat(right.at - left.at).isEqualTo(2000);
        assertThat(left.at / 60_000).isEqualTo(right.at / 60_000);
        var ready = input.get(0).required("ready").longValue();
        assertThat(ready).isBetween(left.at + 1, right.at - 1);
        long[] clocks = {left.at, left.at + (ready - left.at) / 2, ready, right.at};
        for (long due : clocks) try (var w = new Window(events, data, "SINGLE", List.of(left))) {
            w.referenceOnly = true;
            var c = w.all.values().iterator().next();
            var agent = c.a;
            agent.setNextTradeAt(Instant.ofEpochMilli(due));
            simulateRevision(w);
            w.prepare();
            var results = json.createObjectNode().put("due", due).put("from", left.at).put("to", right.at);
            var evaluations = results.putArray("evaluations");
            int delivered = 0;
            for (JsonNode row : input) {
                var q = Quote.read(row);
                assertThat(q.symbol).isEqualTo(left.symbol);
                var now = Instant.ofEpochMilli(q.at);
                w.baseMillis = q.at - left.at;
                w.started = System.nanoTime();
                var book=observe(w,q,now);
                boolean timer = row.required("timer").asBoolean();
                if (!timer && !events) continue;
                int previous = c.plans;
                var before = agent.getNextTradeAt();
                w.completions = new CountDownLatch(1);
                if (timer) w.engine.tick(); else w.events.publish(book,w.started);
                assertThat(w.completions.await(10,TimeUnit.SECONDS)).isTrue();
                assertThat(w.failure.get()).isNull();
                assertThat(c.error).isEmpty();
                assertThat(c.plans - previous).isBetween(0,1);
                delivered++;
                if (c.plans > previous) {
                    assertThat(now).isAfterOrEqualTo(before);
                    evaluations.addObject().put("at",q.at).put("timer",timer).put("signal",c.signal)
                            .put("decision",agent.getLastDecision()).put("posts",c.posts)
                            .put("nextAt",agent.getNextTradeAt().toEpochMilli());
                }
                assertThat(c.posts).isBetween(0,1);
                if (c.posts > 0) break;
            }
            if (c.posts > 0) {
                assertThat(c.checked).isOne();
                assertThat(c.approved).isPositive();
                w.holdsOnly = true;
                w.protectionRound = true;
                for (int i=0; i<4; i++) w.cycle();
                assertThat(c.protectedCount).isEqualTo(5);
                assertThat(c.trade.getConfirmedStopSize()).isEqualByComparingTo(agent.getActiveContractSize());
                assertThat(c.trade.getConfirmedStopPrice()).isEqualByComparingTo(c.trade.getSlPrice());
            }
            results.put("delivered",delivered).put("plans",c.plans).put("posts",c.posts).put("checks",c.checked)
                    .put("protection",c.protectedCount).put("semantics",c.semantics());
            results.set("paced",paced(events,data,input,due));
            System.out.println("SIMULATED_SEQUENCE "+results);
        }
    }

    public static void main(String[] args) throws Exception {
        boolean survey=args.length==3 && "--survey".equals(args[2]);
        boolean burst=survey || args.length==3 && "--burst".equals(args[2]);
        boolean sequence=args.length==3 && "--sequence".equals(args[2]);
        if ((!burst && !sequence && args.length!=2) || !Set.of("V1","V2").contains(args[0]))
            throw new IllegalArgumentException("version, data, optional --burst, --survey or --sequence");
        boolean events=Arrays.stream(SingleSymbolRealtimeTradingEngine.class.getDeclaredMethods())
                .anyMatch(m -> m.getName().equals("configureDispatch"));
        assertThat(events).isEqualTo("V2".equals(args[0]));
        var root=Path.of(args[1]);
        var data=new ExecutionRegimeReplayData(root);
        if (sequence) {
            try { sequence(events, data, root.resolve("burst.jsonl")); }
            finally { SingleSymbolBenchmarkFixture.shutdown(); }
            System.out.println("SIMULATED_SEQUENCE_COMPLETE "+args[0]);
            return;
        }
        if (burst) {
            try {
                burst(events,data,root.resolve("burst.jsonl"),survey);
            } finally {
                SingleSymbolBenchmarkFixture.shutdown();
            }
            System.out.println((survey?"SIMULATED_SURVEY_COMPLETE ":"SIMULATED_BURST_COMPLETE ")+args[0]);
            return;
        }
        var groups=new TreeMap<Long,List<Quote>>();
        try {
            int n=0;
            for (var line:Files.readAllLines(root.resolve("asof.jsonl"))) {
                var q=Quote.read(json.readTree(line));
                groups.computeIfAbsent(q.at,t -> new ArrayList<>()).add(q);
                if (n==0) for (int i=0;i<6;i++) try (var w=new Window(events,data,"SINGLE",List.of(q))) {
                    w.evaluate(false);
                }
                try (var w=new Window(events,data,"SINGLE",List.of(q))) { w.evaluate(true); }
                n++;
            }
            assertThat(n).isEqualTo(77);
            assertThat(groups.values().stream().filter(g -> g.size()>1)).hasSize(7);
            for (var pair:groups.values()) {
                if (pair.size()==1) continue;
                assertThat(pair).hasSize(2);
                for (var name:List.of("SEPARATE","SHARED")) {
                    try (var w=new Window(events,data,name,pair)) { w.evaluate(true); }
                }
            }
        } finally {
            SingleSymbolBenchmarkFixture.shutdown();
        }
        System.out.println("SIMULATED_L2_COMPLETE "+args[0]);
    }
}
