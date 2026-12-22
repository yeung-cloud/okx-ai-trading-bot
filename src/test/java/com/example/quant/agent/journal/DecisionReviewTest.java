package com.example.quant.agent.journal;

import com.example.quant.agent.journal.DecisionJournal.Event;
import com.example.quant.auth.AuthUserContext;
import com.example.quant.config.TradingMode;
import com.example.quant.config.TradingProperties;
import com.example.quant.replay.MarketCandle1mEntity;
import com.example.quant.replay.MarketCandle1mRepository;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.math.BigDecimal;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.*;
import org.junit.jupiter.api.*;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class DecisionReviewTest {
    private final String btc = "BTC-USDT-SWAP";
    private final Instant at = Instant.parse("2026-10-31T11:00:15Z");
    private final Instant now = at.plusSeconds(3900);
    private final ReviewSource storage = new ReviewSource();
    private final ObjectMapper json = new ObjectMapper().findAndRegisterModules();
    private final MarketCandle1mRepository candles = mock(MarketCandle1mRepository.class);
    private final JournalReportSource reports = mock(JournalReportSource.class);
    private DecisionJournal journal;
    private DecisionReview review;

    private static class ReviewSource extends DriverManagerDataSource {
        ReviewSource() { super("jdbc:h2:mem:review_" + UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1", "sa", ""); }
    }

    @BeforeEach void start() {
        var db = new JdbcTemplate(storage);
        new ResourceDatabasePopulator(new ClassPathResource("db/migration/V87__decision_journal.sql")).execute(storage);
        journal = new DecisionJournal(db, new DataSourceTransactionManager(storage), json,
                new TradingProperties(TradingMode.DEMO, true, 60, false));
        review = new DecisionReview(journal, candles, reports);
        AuthUserContext.setCurrentUsername("ann");
    }
    @AfterEach void clear() { AuthUserContext.clear(); journal.shutdown(); }

    private Event event(long id, String stage, String price, Map<String, ?> facts) {
        return new Event(id, "decision", "s", 9L, btc, "SHORT", stage, null,
                price == null ? null : new BigDecimal(price), "v1", at, json.valueToTree(facts));
    }
    private List<MarketCandle1mEntity> bars() {
        var rows = new ArrayList<MarketCandle1mEntity>();
        for (int i = -1; i < 60; i++) {
            var bar = new MarketCandle1mEntity();
            bar.setOpenTime(at.truncatedTo(ChronoUnit.MINUTES).plusSeconds(i * 60L));
            bar.setCreatedAt(bar.getOpenTime().plusSeconds(61));
            bar.setValueAvailableAt(bar.getCreatedAt());
            bar.setSymbol(btc);
            bar.setOpenPrice(BigDecimal.valueOf(100));
            bar.setHighPrice(BigDecimal.valueOf(102));
            bar.setLowPrice(BigDecimal.valueOf(96));
            bar.setClosePrice(BigDecimal.valueOf(i == 14 ? 101 : 97));
            bar.setVolume(BigDecimal.TEN);
            rows.add(bar);
        }
        return rows;
    }

    @Test void drawdownRequiresActualCloseTimesInOrderIndependentOfDelayedIngestion() {
        var exits = new ArrayList<Event>();
        for (int index : List.of(1, 3, 2, 4)) {
            exits.add(new Event(exits.size() + 1L, "order-" + index, "s", 8L, btc, "LONG", "EXIT", null,
                    null, "v1", at.plusSeconds(100 + exits.size()), json.valueToTree(Map.of(
                            "closedAt", at.plusSeconds(index).toString(), "netPnl", index % 2 == 1 ? 100 : -100))));
        }
        var review1 = review.summarize(exits, now, false).trading();
        assertThat(review1.maxDrawdownUsdt()).isEqualByComparingTo("100");
        assertThat(review1.wins()).isEqualTo(2);
        exits.add(event(20, "EXIT", null, Map.of("netPnl", -30)));
        var unknownTime = review.summarize(exits, now, false).trading();
        assertThat(unknownTime.maxDrawdownUsdt()).isNull();
        assertThat(unknownTime.net()).isEqualByComparingTo("-30");
    }

    @Test void rejectedSignalsKeepTheirSideAndAreNeverIncludedInRealizedPnl() {
        var e = event(10, "REJECTED", "100", Map.of("signal", Map.of("regime", "RANGE")));
        var dissent = json.valueToTree(Map.of("ai", Map.of("status", "VALID", "direction", "LONG"),
                "generatedAt", at.plusSeconds(10).toString()));
        when(reports.forEvents(anyList())).thenReturn(Map.of(10L, dissent));
        when(candles.findBySymbolAndOpenTimeBetweenOrderByOpenTimeAsc(eq(btc), any(), any())).thenReturn(bars());
        var summary = review.summarize(List.of(e), now, false);
        var sample = summary.samples().get(0);
        assertThat(sample.regime()).isEqualTo("RANGE");
        assertThat(sample.return15Pct()).isEqualByComparingTo("-1");
        assertThat(sample.return30Pct()).isEqualByComparingTo("3");
        assertThat(sample.aiDirection()).isEqualTo("LONG");
        assertThat(summary.byGroup().get("DISSENT").correct30()).isEqualTo(1);
        assertThat(summary.byGroup().get("DISSENT").aiCorrect30()).isZero();
        assertThat(summary.byGroup().get("REJECTED").scored30()).isEqualTo(1);
        assertThat(summary.trading().closed()).isZero();
        assertThat(summary.trading().net()).isNull();
    }

    @Test void incompleteLateUnconfirmedOrFutureMinutesStayMissingAndNoEarlyAdviceIsInvented() {
        var e = event(1, "PREPARED", "100", Map.of());
        var bars = bars();
        bars.get(18).setCreatedAt(now.plusSeconds(3));
        assertThat(DecisionReview.horizon(e, bars, now, 15)).isEqualByComparingTo("-1");
        assertThat(DecisionReview.horizon(e, bars, now, 30)).isNull();
        bars.get(7).setConfirmed(false);
        assertThat(DecisionReview.horizon(e, bars, now, 15)).isNull();
        bars.get(7).setConfirmed(true);
        assertThat(DecisionReview.horizon(e, bars, at.plusSeconds(899), 15)).isNull();
        bars.remove(12);
        assertThat(DecisionReview.horizon(e, bars, now, 15)).isNull();
        when(reports.forEvents(anyList())).thenReturn(Map.of(1L, json.valueToTree(Map.of(
                "ai", Map.of("status", "VALID", "direction", "LONG"), "generatedAt", now.toString()))));
        when(candles.findBySymbolAndOpenTimeBetweenOrderByOpenTimeAsc(eq(btc), any(), any())).thenReturn(bars());
        assertThat(review.summarize(List.of(e), now, false).samples().get(0).aiDirection()).isNull();
    }

    @Test void deadlinesAreAnchoredToTheObservationAndLateBackfillsDoNotChangeTheScore() {
        var hold = event(7,"HOLD_REVIEW","100", Map.of("at",at.minusSeconds(5).toString(),"pnlR","-1.3"));
        var values = bars();
        var cutoff = at.minusSeconds(5);
        var end15 = cutoff.plusSeconds(900);
        values.get(15).setCreatedAt(end15.plusMillis(1));
        assertThat(DecisionReview.horizon(hold,values,now,15)).isNull();
        values.get(15).setCreatedAt(end15);
        assertThat(DecisionReview.horizon(hold,values,now,15)).isEqualByComparingTo("-1");
        values.get(9).setVolume(BigDecimal.ZERO);
        assertThat(DecisionReview.horizon(hold,values,now,15)).isNull();
        when(candles.findBySymbolAndOpenTimeBetweenOrderByOpenTimeAsc(eq(btc),any(),any())).thenReturn(bars());
        when(reports.forEvents(anyList())).thenReturn(Map.of(7L,json.valueToTree(Map.of(
                "ai",Map.of("status","VALID","direction","LONG"),"generatedAt",cutoff.plusSeconds(61).toString()))));
        var sample = review.summarize(List.of(hold),now,false).samples().get(0);
        assertThat(sample.at()).isEqualTo(cutoff);
        assertThat(sample.aiDirection()).isNull();
    }

    @Test void malformedHistoricalBarsDoNotAppearOnTheChartOrInTheScore() {
        var values = bars();
        var signal = event(1,"PREPARED","100",Map.of());
        journal.observe("ann","decision","s",9L,btc,"SHORT","PREPARED",null,BigDecimal.valueOf(100),Map.of());
        new JdbcTemplate(storage).update("UPDATE quant_decision_event SET observed_at=?",java.sql.Timestamp.from(at));
        when(candles.findBySymbolAndOpenTimeBetweenOrderByOpenTimeAsc(eq(btc),any(),any())).thenReturn(values);
        for (var high : List.of(BigDecimal.ZERO,BigDecimal.valueOf(100))) {
            values.get(15).setHighPrice(high);
            assertThat(DecisionReview.horizon(signal,values,now,15)).isNull();
            assertThat(review.replay("decision",now).candles()).hasSize(values.size()-1);
        }
    }

    @Test void laterRevisionAndUnknownValueTimeAreNotVisibleAtDecision() {
        var e = event(1,"PREPARED","100",Map.of());
        var bars = bars();
        bars.get(12).setValueAvailableAt(at.plusSeconds(901));
        assertThat(DecisionReview.horizon(e,bars,now,15)).isNull();
        assertThat(DecisionReview.horizon(e,bars,now,30)).isEqualByComparingTo("3");
        bars.get(12).setValueAvailableAt(null);
        assertThat(DecisionReview.horizon(e,bars,now,30)).isNull();
    }

    @Test void badFutureSignalTimeCannotGenerateAComparison() {
        for (String invalid : List.of("invalid",at.plusMillis(1).toString())) {
            var e = event(1,"REJECTED","100",Map.of("signal",Map.of("at",invalid,"price",102)));
            assertThat(review.summarize(List.of(e),now,false).samples()).isEmpty();
            assertThat(DecisionReview.horizon(e,bars(),now,15)).isNull();
        }
    }

    @Test void replaySeparatesDecisionQuoteFromLaterOrderPriceAndOnlyShowsKnownCandles() {
        journal.observe("ann","decision","s",9L,btc,"SHORT","AUTHORIZED",null,BigDecimal.valueOf(105),Map.of());
        journal.observe("ann","decision","s",9L,btc,"SHORT","PREPARED",null,BigDecimal.valueOf(103),
                Map.of("signal", Map.of("at", at.minusSeconds(2).toString(), "price", 100)));
        assertThat(new JdbcTemplate(storage).update("UPDATE quant_decision_event SET observed_at=?",
                java.sql.Timestamp.from(at))).isEqualTo(2);
        var values = bars();
        // The original close was visible, its revised value only became known at the time of authorization.
        values.get(0).setValueAvailableAt(at);
        when(candles.findBySymbolAndOpenTimeBetweenOrderByOpenTimeAsc(eq(btc), any(), any())).thenReturn(values);
        var replay = review.replay("decision", now);
        assertThat(replay.sample().at()).isEqualTo(at.minusSeconds(2));
        assertThat(replay.sample().reference()).isEqualByComparingTo("100");
        assertThat(replay.sample().return15Pct()).isEqualByComparingTo("-1");
        assertThat(replay.candles().get(0).receivedAt()).isEqualTo(at);
        assertThat(replay.candles()).noneMatch(DecisionReview.Candle::knownAtDecision);
        values.get(0).setValueAvailableAt(null);
        assertThat(review.replay("decision", now).candles())
                .noneMatch(DecisionReview.Candle::knownAtDecision);
    }

    @Test void oneOrderWithTwoPartialFillsIsOneWeightedObservationAndNeverMixesFeeUnits() {
        var fill1 = event(2, "FILL", "99", Map.of("size","3","fee","-0.1","feeCurrency","USDT",
                "level","ENTRY","side","sell","exchangeOrderId","x","expectedPrice","100","latencyMs",45));
        var fill2 = event(3, "FILL", "101", Map.of("size","1","fee","-0.4","feeCurrency","BTC",
                "level","ENTRY","side","sell","exchangeOrderId","x","expectedPrice","100","latencyMs",130));
        var s = review.summarize(List.of(fill2, fill1, event(1,"AUTHORIZED","100",Map.of())), now, false);
        assertThat(s.executions()).hasSize(1);
        var order = s.executions().get(0);
        assertThat(order.vwap()).isEqualByComparingTo("99.5");
        assertThat(order.adverseBps()).isEqualByComparingTo("50");
        assertThat(order.firstFillLatencyMs()).isEqualTo(45L);
        assertThat(order.lastFillLatencyMs()).isEqualTo(130L);
        assertThat(order.feeUsdt()).isNull();
        assertThat(s.samples()).hasSize(1);
        assertThat(s.trading().closed()).isZero();
    }

    @Test void paginationIsOwnerBoundAndDoesNotEnumerateUnrelatedMarketsOrDecisions() {
        for (int i = 1; i <= 3; i++) journal.observe("ann", "d" + i, "scan", 1L, btc, "SHORT", "REJECTED",
                "GUARD", BigDecimal.TEN, Map.of());
        journal.observe("bob", "d1", "scan", 2L, btc, "LONG", "PASSED", "OK", BigDecimal.TEN, Map.of());
        var page = journal.search(null, btc, "REJECTED", null, 2);
        assertThat(page).extracting(Event::decisionId).containsExactly("d3", "d2");
        assertThat(journal.search(null, btc, null, page.get(1).id(), 5)).extracting(Event::decisionId).containsExactly("d1");
        assertThat(journal.search("d1", btc, "PASSED", null, 5)).isEmpty();
        assertThat(review.replay("unknown", now).events()).isEmpty();
        verifyNoInteractions(candles);
        AuthUserContext.clear();
        assertThatThrownBy(() -> journal.search(null, null, null, null, 50)).hasMessageContaining("OWNER");
    }
}
