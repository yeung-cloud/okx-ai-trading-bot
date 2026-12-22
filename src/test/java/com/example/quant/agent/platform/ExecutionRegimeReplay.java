package com.example.quant.agent.platform;

import com.example.quant.account.dto.PositionSummary;
import com.example.quant.crypto.OkxMarketService;
import com.example.quant.okxtrade.OkxInstrumentRules;
import com.example.quant.realtime.event.MarketEvent;
import com.fasterxml.jackson.databind.JsonNode;
import java.math.BigDecimal;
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
 * Explicit main: V1|V2 PUBLIC_ARCHIVE_DIRECTORY. Run each against its own production build,
 * then compare the 'REPLAY ' JSON lines in order. No Spring application or network.
 * Only OHLCV is archival. Books, ticks, venue limits, funds, news, fills and fees are simulated.
 */
public final class ExecutionRegimeReplay {
    private enum Case {
        TREND_UP, TREND_DOWN, RANGE_UP, RANGE_DOWN, EXTREME, THIN, DAILY_LOSS, OTHER_LADDER,
        TWO_OWNERS, SAME_OWNER
    }

    // Frozen input end times. The selector used only closed candles from 11 Jan 00:00 UTC
    // through 31 Jan 15:45 UTC at a 15-minute stride. No subsequent PnL or fill filters.
    // Trend: first aligned 24h return >1% and HTF lead >=60, non-choppy, |15m extension|<1.8.
    // Range: first flat/RANGE bias with aligned 15m return >0.1%. Extreme: largest 15m (H-L)/O.
    private record Windows(String symbol, String up, String down, String rangeUp, String rangeDown, String extreme) {}
    private static final List<Windows> WINDOWS = List.of(
            new Windows(BTC,"12T02:15","16T16:15","11T16:30","11T19:45","30T01:45"),
            new Windows(ETH,"12T00:00","16T17:00","11T02:00","11T00:45","13T22:15"));
    private static Instant time(String dayTime) { return Instant.parse("2026-01-" + dayTime + ":00Z"); }

    public static void main(String[] args) throws Exception {
        if (args.length != 2 || !Set.of("V1","V2").contains(args[0]))
            throw new IllegalArgumentException("Use V1|V2 PUBLIC_ARCHIVE_DIRECTORY");
        boolean events = Arrays.stream(SingleSymbolRealtimeTradingEngine.class.getDeclaredMethods())
                .anyMatch(m -> m.getName().equals("configureDispatch"));
        assertThat(events).isEqualTo("V2".equals(args[0]));
        var data = new ExecutionRegimeReplayData(Path.of(args[1]));
        System.out.println("REPLAY " + json.writeValueAsString(data.checksums));
        try {
            for (var w : WINDOWS) {
                var up = replay(data,events,Case.TREND_UP,w.up,w.symbol);
                replay(data,events,Case.TREND_DOWN,w.down,w.symbol);
                replay(data,events,Case.RANGE_UP,w.rangeUp,w.symbol);
                replay(data,events,Case.RANGE_DOWN,w.rangeDown,w.symbol);
                replay(data,events,Case.EXTREME,w.extreme,w.symbol);
                replay(data,events,Case.THIN,w.up,w.symbol);
                replay(data,events,Case.DAILY_LOSS,w.up,w.symbol);
                var other = replay(data,events,Case.OTHER_LADDER,w.up,w.symbol);
                assertThat(other.getContractSize()).isNotEqualByComparingTo(up.getContractSize());
                assertThat(other.getTpPrice()).isNotEqualByComparingTo(up.getTpPrice());
            }
            replay(data,events,Case.TWO_OWNERS,"12T02:15",BTC,ETH);
            replay(data,events,Case.SAME_OWNER,"12T02:15",BTC,ETH);
        } finally {
            SingleSymbolBenchmarkFixture.shutdown();
        }
        System.out.println("REPLAY_COMPLETE " + args[0]);
    }

    private static SingleSymbolTradeRecordEntity replay(ExecutionRegimeReplayData data, boolean events, Case kind,
                                                         String time, String... symbols) throws Exception {
        try (var scenario = new Historical(data,events,kind,time(time),symbols)) {
            scenario.advance(true);
            scenario.advance(false);
            if (scenario.all.values().stream().anyMatch(a -> a.posts > 0)) {
                scenario.protectionRound = true;
                for (int i=0; i<4; i++) scenario.advance(false);
            }
            for (Account account : scenario.all.values()) scenario.check(account);
            return scenario.all.values().iterator().next().trade;
        }
    }

    private static final class Historical extends Scenario {
        final Case kind;
        final Instant cutoff;
        final Map<String,BigDecimal> prices = new HashMap<>();
        final BigDecimal depth;

        Historical(ExecutionRegimeReplayData data, boolean events, Case kind, Instant cutoff, String... contracts)
                throws Exception {
            // Zero default agents also prevents the shared fixture from seeding its flat 100-price data.
            super(0,"SINGLE",0,0,events);
            this.kind = kind;
            this.cutoff = cutoff;
            depth = kind == Case.THIN ? n(".01") : n("100");
            var candles = ReflectionTestUtils.getField(engine,"directionCandles");
            data.provide((OkxMarketService) ReflectionTestUtils.getField(candles,"market"),cutoff);
            for (String symbol : contracts) {
                long id = 100 + kind.ordinal()*10L + (BTC.equals(symbol) ? 1 : 2);
                String user = owner(kind == Case.SAME_OWNER ? 1 : id);
                var account = new Account(id,user,symbol) {
                    @Override List<PositionSummary> positions() {
                        if (entry == null) return List.of();
                        var px = n(entry.path("avgPx").asText());
                        var qty = n(entry.path("accFillSz").asText());
                        var signed = "sell".equals(entry.path("side").asText()) ? qty.negate() : qty;
                        var usd = qty.multiply(instrumentRules(symbol).contractValue()).multiply(px);
                        return List.of(new PositionSummary(symbol,"net",signed.toPlainString(),px,BigDecimal.ZERO,
                                null,null,"isolated",BigDecimal.valueOf(a.getMaxLeverage()),null,usd,null,
                                "OKX_DEMO","MANAGED","",prices.get(symbol),prices.get(symbol)));
                    }
                };
                var agent = account.a;
                agent.setDirectionPreference(TradingAgentDirection.BOTH);
                agent.setNextTradeAt(cutoff.plusSeconds(9));
                if (kind == Case.OTHER_LADDER) {
                    agent.setMaxLeverage(3);
                    agent.setAllocatedBudgetUsdt(n("600"));
                    new ExitPolicyResolver().setOverrides(agent,symbol,Map.of("rPct","2.5","tp1R","1.25",
                            "tp2R","2.00","tp3R","3.50","tp1Pct","40","tp2Pct","30"));
                }
                all.put(id,account);
                owners.computeIfAbsent(user,k -> new ArrayList<>()).add(account);
                symbols.add(symbol);
                var minutes = data.closed(symbol,"1m",cutoff,300);
                for (var m : minutes) {
                    Instant end = m.timestamp().plusSeconds(60);
                    assertThat(store.accept(new MarketEvent.CandleEvent(symbol,"1m",m.timestamp(),m.open(),m.high(),
                            m.low(),m.close(),m.volume(),true,end,end))).isTrue();
                }
                prices.put(symbol,minutes.get(minutes.size()-1).close());
            }
        }

        @Override Instant now() { return cutoff.plusSeconds(10).plusMillis(offset()); }

        @Override OkxInstrumentRules instrumentRules(String symbol) {
            boolean btc = BTC.equals(symbol);
            return new OkxInstrumentRules(symbol,btc ? n(".01") : n(".1"),btc ? "BTC" : "ETH",
                    n(".01"),n(".10"),btc ? n(".1") : n(".01"),100);
        }

        @Override AccountDayRisk.Snapshot ledgerSnapshot(String user) {
            return kind == Case.DAILY_LOSS ? new AccountDayRisk.Snapshot(n("-100"),Map.of()) : super.ledgerSnapshot(user);
        }

        private List<MarketEvent.BookLevel> levels(String symbol,int sign) {
            var tick = instrumentRules(symbol).tickSize();
            var levels = new ArrayList<MarketEvent.BookLevel>();
            for (int i=1; i<=5; i++) levels.add(new MarketEvent.BookLevel(
                    prices.get(symbol).add(tick.multiply(BigDecimal.valueOf((long) sign*i))),depth));
            return List.copyOf(levels);
        }

        private List<List<String>> quote(String symbol,int sign) {
            return levels(symbol,sign).stream().map(l -> List.of(l.price().toPlainString(),l.size().toPlainString())).toList();
        }

        @Override JsonNode get(String path) {
            var symbol = current().symbol;
            if (path.contains("market/books")) return row(Map.of("bids",quote(symbol,-1),"asks",quote(symbol,1),
                    "instId",symbol,"ts",System.currentTimeMillis()));
            if (path.contains("mark-price")) return row(Map.of("instId",symbol,"markPx",prices.get(symbol),
                    "ts",System.currentTimeMillis()));
            return super.get(path);
        }

        @Override JsonNode post(String path, Map<String,Object> payload) {
            var c = current();
            int before = c.posts;
            var ack = super.post(path,payload);
            if (c.posts > before && !c.entry.hasNonNull("px")) {
                int sign = "buy".equals(c.entry.path("side").asText()) ? 1 : -1;
                c.entry.put("avgPx",levels(c.symbol,sign).get(0).price().toPlainString());
            }
            return ack;
        }

        void advance(boolean register) throws InterruptedException {
            registration = register;
            baseMillis = register ? -2000 : protectionRound ? offset()+100 : 0;
            completions = new CountDownLatch(all.size());
            started = System.nanoTime();
            var at = cutoff.plusSeconds(10).plusMillis(baseMillis);
            if (!register) for (String s : symbols) {
                var bids = levels(s,-1);
                var asks = levels(s,1);
                var tick = at.minusMillis(1);
                assertThat(store.accept(new MarketEvent.TickEvent(s,prices.get(s),bids.get(0).price(),
                        asks.get(0).price(),BigDecimal.ONE,tick,tick))).isTrue();
                var book = new MarketEvent.BookEvent(s,bids,asks,null,at,at);
                assertThat(store.accept(book)).isTrue();
                if (events != null) events.publish(book,started);
            }
            if (events == null || register) engine.tick();
            assertThat(completions.await(15,TimeUnit.SECONDS)).as(kind+" "+failure.get()).isTrue();
            assertThat(failure.get()).isNull();
            assertThat(all.values()).allMatch(c -> c.error.isEmpty());
            if (register) assertThat(all.values()).allMatch(c -> c.plans == 0 && c.posts == 0);
        }

        void check(Account c) throws Exception {
            var out = new TreeMap<String,Object>();
            out.put("case",kind);
            out.put("symbol",c.symbol);
            out.put("closedThrough",cutoff.toString());
            out.put("price",prices.get(c.symbol));
            out.put("simulatedDepthPerLevel",depth);
            out.put("mode",c.a.getRunMode());
            out.put("preference",c.a.getDirectionPreference());
            out.put("signal",c.signal);
            out.put("riskChecks",c.checked);
            out.put("approved",c.approved != 0);
            out.put("riskRejection",c.risk);
            out.put("posts",c.posts);
            out.put("protectionChecks",c.protectedCount);
            out.put("result",c.semantics());
            System.out.println("REPLAY " + json.writeValueAsString(out));
            assertThat(c.plans).as(kind+" "+c.symbol).isOne();
            assertThat(c.a.getPendingEntryJson()).isNull();
            assertThat(c.a.getDirectionPreference()).isEqualTo(TradingAgentDirection.BOTH);
            assertThat(c.a.getRunMode()).isEqualTo(TradingAgentRunMode.AUTO);
            String[] signal = c.signal.split("/");
            assertThat(signal).hasSize(7);
            int lead = Double.compare(Double.parseDouble(signal[2]), Double.parseDouble(signal[3]));
            assertThat(lead).isNotZero();
            if (kind == Case.RANGE_UP || kind == Case.RANGE_DOWN) {
                assertThat(signal[4]).isEqualTo("RANGE");
                assertThat(lead).isEqualTo(kind == Case.RANGE_UP ? 1 : -1);
                assertThat(signal[1]).isEqualTo("SKIP_CHOP_REGIME");
            } else if (kind == Case.EXTREME) {
                assertThat(signal[1]).isEqualTo("SKIP_OVEREXTENDED");
            } else {
                assertThat(signal[4]).isEqualTo("TREND");
                assertThat(signal[0]).isEqualTo(kind == Case.TREND_DOWN ? "SHORT" : "LONG");
                assertThat(lead).isEqualTo(kind == Case.TREND_DOWN ? -1 : 1);
            }
            if (kind == Case.DAILY_LOSS) {
                assertThat(c.checked).isOne();
                assertThat(c.risk).contains("DAILY_LOSS");
            }
            if (kind == Case.THIN) assertThat(c.a.getLastSummary()).contains("ENTRY_MIN_SIZE");
            if (EnumSet.of(Case.THIN,Case.DAILY_LOSS,Case.EXTREME,Case.RANGE_UP,Case.RANGE_DOWN).contains(kind)) {
                assertThat(c.posts).isZero();
                assertThat(c.approved).isZero();
                assertThat(c.entry).isNull();
                assertThat(c.trade).isNull();
                assertThat(c.legs).isEmpty();
                return;
            }
            assertThat(c.checked).isOne();
            assertThat(c.approved).isPositive();
            assertThat(c.posts).isOne();
            assertThat(c.fillRead).isPositive();
            assertThat(c.entry.path("side").asText()).isEqualTo(lead > 0 ? "buy" : "sell");
            assertThat(c.protectedCount).isEqualTo(5);
            assertThat(c.trade.getProtectionStatus()).isIn("PROTECTION_CONFIRMED","SINGLE_TARGET_PROTECTED");
            assertThat(c.trade.getConfirmedStopSize()).isEqualByComparingTo(c.a.getActiveContractSize());
            assertThat(c.trade.getConfirmedStopPrice()).isEqualByComparingTo(c.trade.getSlPrice());
            assertThat(c.legs).isNotEmpty();
        }
    }
}
