package com.example.quant.crypto.scout;

import com.example.quant.config.TradingMode;
import com.example.quant.config.TradingProperties;
import com.example.quant.crypto.dto.ContractCandidate;
import com.example.quant.crypto.provider.dto.FundingHistorySnapshot;
import com.example.quant.crypto.provider.dto.FundingTrend;
import com.example.quant.crypto.filter.FilterContext;
import com.example.quant.crypto.filter.FilterOutcome;
import com.example.quant.crypto.filter.FilterResult;
import com.example.quant.realtime.state.InMemoryMarketStateStore;
import com.example.quant.realtime.ws.OkxRealtimeMarketWebSocketClient;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.*;
import org.junit.jupiter.api.*;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

class MarketScoutTest {
    private final DriverManagerDataSource source = new DriverManagerDataSource(
            "jdbc:h2:mem:scout_" + UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1", "sa", "");
    private final JdbcTemplate db = new JdbcTemplate(source);
    private final Instant now = Instant.parse("2026-01-10T08:31:15Z");
    private final OkxRealtimeMarketWebSocketClient ws = mock(OkxRealtimeMarketWebSocketClient.class);
    private final FilterContext btc = ticker("BTC"), eth = ticker("ETH"), sol = ticker("SOL");
    private final FilterOutcome outcome = new FilterOutcome(List.of(btc,eth,btc),
            List.of(new FilterOutcome.RejectedCandidate(sol, FilterResult.reject("spread","SPREAD_TOO_WIDE"))), null);
    private final Map<String, Instant> times = Map.of(btc.instId(), now.minusSeconds(1), eth.instId(), now.plusMillis(1));
    private MarketScout scout;

    private MarketScout scout(TradingMode mode) {
        return new MarketScout(db, new TradingProperties(mode, true, 60, false),
                new ObjectMapper().findAndRegisterModules(), ws);
    }
    private FilterContext ticker(String base) {
        return new FilterContext(base + "-USDT-SWAP", base, BigDecimal.TEN, new BigDecimal(100000),
                BigDecimal.ONE, BigDecimal.ONE, new BigDecimal(5000), null, null);
    }

    @BeforeEach void setup() {
        new ResourceDatabasePopulator(new ClassPathResource("db/migration/V88__scout_snapshot.sql")).execute(source);
        scout = scout(TradingMode.DEMO);
    }
    @AfterEach void stop() { scout.close(); }

    @Test void retainedOncePerScanAndVenueIncludingRejectionsAndUnobserved() {
        var frame = scout.build("s1", now, "COMPLETED", outcome, times, Set.of("BTC-USDT-SWAP"), Map.of());
        assertThat(frame.signals()).hasSize(3);
        var rows = frame.bySymbol();
        assertThat(rows.get(sol.instId()).reasons()).containsExactly("SPREAD_TOO_WIDE");
        assertThat(rows.get(btc.instId()).stage()).isEqualTo("DEEP_FAILED");
        assertThat(rows.get(eth.instId()).stage()).isEqualTo("ROTATING");
        assertThat(rows.get(eth.instId()).metrics().get("price").status()).isEqualTo("FUTURE");
        assertThat(rows.get(eth.instId()).metrics().get("price").value()).isNull();
        assertThat(rows.get(sol.instId()).metrics().get("price").status()).isEqualTo("MISSING");
        assertThat(rows.get(btc.instId()).metrics().get("cvd60s").status()).isEqualTo("MISSING");
        scout.insert(frame);
        scout.insert(frame);
        assertThat(scout.recent(5)).hasSize(1);
        assertThat(scout.frame("s1").bySymbol().keySet()).containsExactlyInAnyOrderElementsOf(rows.keySet());
        assertThat(scout.frame(null).scanId()).isEqualTo("s1");
        try (var live = scout(TradingMode.LIVE)) {
            assertThat(live.frame("s1")).isNull();
        }
    }

    @Test void rejectionNeverCopiesProviderTextOrUnexpectedObjectsToPublicResearch() {
        var filtered = new FilterOutcome(List.of(), List.of(
                new FilterOutcome.RejectedCandidate(sol, FilterResult.reject("market_cap",
                        "FILTER_EXCEPTION:private-debug-body", "private-debug-body", "private-debug-body", null)),
                new FilterOutcome.RejectedCandidate(eth, FilterResult.reject("private-debug-body", "private-debug-body")),
                new FilterOutcome.RejectedCandidate(btc, FilterResult.reject("liquidity", "SPREAD_TOO_WIDE",
                        BigDecimal.TEN, BigDecimal.ONE, null))), null);
        var frame = scout.build("public", now, "COMPLETED", filtered, times, Set.of(), Map.of());
        assertThat(frame.toString()).doesNotContain("private-debug-body");
        assertThat(frame.bySymbol().get(sol.instId()).reasons()).containsExactly("FILTER_EXCEPTION");
        assertThat(frame.bySymbol().get(btc.instId()).rejection().actualValue()).isEqualTo(BigDecimal.TEN);
        scout.insert(frame);
        assertThat(scout.frame("public").toString()).doesNotContain("private-debug-body");
    }

    @Test void researchBarWatchKeepsBenchmarksAndRecentCandidatesWithoutRotatingAwayTheHorizon() {
        var focus = new LinkedHashMap<String,MarketScout.Assessment>();
        var tickers = new LinkedHashMap<>(times);
        List<FilterContext> all = new ArrayList<>(List.of(btc,eth));
        for (int i=1;i<=96;i++) {
            var item = ticker("FOCUS"+i);
            all.add(item);
            tickers.put(item.instId(),now.minusSeconds(1));
            focus.put(item.instId(),new MarketScout.Assessment(null,i<=2 ? "CANDIDATE" : "WAIT",List.of(),null,i));
        }
        var batch = new FilterOutcome(all,List.of(),null);
        var picked = scout.watch(scout.build("active",now,"COMPLETED",batch,tickers,Set.of(),focus));
        assertThat(picked).hasSize(64).contains(eth.instId(),btc.instId(),"FOCUS1-USDT-SWAP","FOCUS2-USDT-SWAP");
        assertThat(scout.watch(scout.build("next",now.plusSeconds(3660),"COMPLETED",batch,tickers,Set.of(),Map.of())))
                .contains("FOCUS1-USDT-SWAP");
        assertThat(scout.watch(scout.build("elapsed",now.plusSeconds(4500),"COMPLETED",batch,tickers,Set.of(),Map.of())))
                .containsExactlyInAnyOrder(eth.instId(),btc.instId());
    }

    @Test void publicRejectionContainsOnlyKnownBookDiagnosticsWithoutUpstreamBody() {
        var failure = FilterResult.reject("order_book", "OKX订单簿或合约规则获取失败：private-debug-body",
                "private-debug-body", "private-debug-body", null);
        var filtered = new FilterOutcome(List.of(), List.of(
                new FilterOutcome.RejectedCandidate(sol, failure),
                new FilterOutcome.RejectedCandidate(eth, FilterResult.reject("order_book", "depth_usdt_below_1000.5"))), null);
        var frame = scout.build("public", now, "COMPLETED", filtered, times, Set.of(), Map.of());
        assertThat(frame.toString()).doesNotContain("private-debug-body");
        assertThat(frame.bySymbol().get(sol.instId()).reasons()).containsExactly("BOOK_UNAVAILABLE");
        assertThat(frame.bySymbol().get(eth.instId()).reasons()).containsExactly("depth_usdt_below_1000.5");
        scout.insert(frame);
        assertThat(scout.frame("public").bySymbol().get(sol.instId()).rejection().reason()).isEqualTo("BOOK_UNAVAILABLE");
    }

    @Test void timestampedFundingCannotInheritDecisionTimeOrMislabelAnOlderSettlement() {
        var settled = now.minusSeconds(600);
        var candidate = new ContractCandidate(null, btc.instId(), "BTC", "USDT", BigDecimal.TEN, BigDecimal.ONE,
                null, null, null, new BigDecimal("0.005"), null, null, null, null, 90, null, null, null, null, 3,
                null, null, null, null, null, null, null, null, List.of(), List.of(), now,
                null, "AUTO_TRADE_ALLOWED", "MARKET", null, null, null, null, null, null, null)
                .withDerivatives(null, new FundingHistorySnapshot(
                btc.instId(), new BigDecimal("0.0002"), new BigDecimal("-0.02"), 0.0, FundingTrend.STABLE,
                false, List.of(), FundingHistorySnapshot.DataQuality.FRESH, settled, now.minusSeconds(20), "okx"));
        var results = Map.of(btc.instId(), new MarketScout.Assessment(candidate, "WAIT", List.of(), null, 1));
        var without = scout.build("s", now, "COMPLETED", outcome, times, Set.of(), results).bySymbol().get(btc.instId());
        assertThat(without.metrics().get("funding").status()).isEqualTo("MISSING");
        assertThat(without.alerts()).doesNotContain("FUNDING_EXTREME");
        assertThat(without.metrics()).doesNotContainKey("funding24h");
        var latest = without.metrics().get("fundingLast");
        assertThat(latest.value()).isEqualByComparingTo("0.0002");
        assertThat(latest.observedAt()).isEqualTo(settled);
        var inputs = new MarketScout.Inputs(times, Set.of(), Map.of(
                btc.instId(), new MarketScout.Rate(new BigDecimal("0.005"), now.minusSeconds(13), now.minusSeconds(4)),
                eth.instId(), new MarketScout.Rate(new BigDecimal("-0.002"), now.plusSeconds(1), now)));
        var with = scout.build("s", now, "COMPLETED", outcome, inputs, Set.of(), results).bySymbol();
        assertThat(with.get(btc.instId()).alerts()).contains("FUNDING_EXTREME");
        assertThat(with.get(btc.instId()).metrics().get("funding").observedAt()).isEqualTo(now.minusSeconds(13));
        assertThat(with.get(btc.instId()).metrics().get("funding").availableAt()).isEqualTo(now.minusSeconds(4));
        assertThat(with.get(eth.instId()).metrics().get("funding").status()).isEqualTo("FUTURE");
        assertThat(with.get(eth.instId()).alerts()).doesNotContain("FUNDING_EXTREME");
    }

    @Test void flowEvidenceIsSizedInContractsClusteredAndCannotTurnIntoWalletIdentity() {
        var tape = new InMemoryMarketStateStore.Flow(40, new BigDecimal(100), new BigDecimal(35),
                new BigDecimal(50), "buy", now.minusSeconds(57), now, false, "print-77", now.minusSeconds(5));
        when(ws.scoutFlow(eq(btc.instId()), any())).thenReturn(tape);
        var first = scout.build("s1", now, "COMPLETED", outcome, times, Set.of(), Map.of()).bySymbol().get(btc.instId());
        var follow = scout.build("s2", now.plusSeconds(2), "PARTIAL_TIMEOUT", outcome, times, Set.of(), Map.of())
                .bySymbol().get(btc.instId());
        assertThat(follow.stage()).isEqualTo("TIMEOUT");
        assertThat(first.alertId()).isEqualTo(follow.alertId());
        assertThat(first.alerts()).containsOnlyOnce("LARGE_PRINT_BUY");
        assertThat(first.metrics().get("largest").observedAt()).isEqualTo(now.minusSeconds(5));
        assertThat(first.alertId()).endsWith("/print-77");
        assertThat(scout.build("s4", now.plusSeconds(47), "COMPLETED", outcome, times, Set.of(), Map.of())
                .bySymbol().get(btc.instId()).alertId()).isEqualTo(first.alertId());
        assertThat(first.metrics().get("cvd60s").unit()).isEqualTo("contracts");
        assertThat(first.metrics().get("cvd60s").value()).isEqualByComparingTo("65");
        assertThat(first.metrics().get("cvd60s").observedAt()).isEqualTo(now);
        assertThat(scout.build("s3", now.plusSeconds(99), "COMPLETED", outcome, times, Set.of(), Map.of())
                .bySymbol().get(btc.instId()).alerts()).doesNotContain("LARGE_PRINT_BUY");
        when(ws.scoutFlow(eq(btc.instId()), any())).thenReturn(new InMemoryMarketStateStore.Flow(
                40, new BigDecimal(100), new BigDecimal(35), new BigDecimal(50), "buy", now.minusSeconds(57),
                now, false,"print-78",now.minusSeconds(3)));
        assertThat(scout.build("s5", now.plusSeconds(4), "COMPLETED", outcome, times, Set.of(), Map.of())
                .bySymbol().get(btc.instId()).alertId()).isNotEqualTo(first.alertId());
    }

    @Test void rotatingPublicTapeCoversEveryEligibleSymbolAndNeverSharesPrivateBindings() {
        var names = java.util.stream.IntStream.range(0, 39).mapToObj(i -> "COIN" + i + "-USDT-SWAP").toList();
        var all = new ArrayList<>(names);
        all.add(btc.instId());
        all.add(eth.instId());
        var observed = new HashSet<String>();
        for (int n = 0; n < 8; n++) {
            var sample = scout.rotate(all);
            assertThat(sample).hasSizeLessThanOrEqualTo(12).contains(btc.instId(),eth.instId());
            observed.addAll(sample);
        }
        assertThat(observed).containsExactlyInAnyOrderElementsOf(all);
    }
}
