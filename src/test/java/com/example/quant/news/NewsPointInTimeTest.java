package com.example.quant.news;

import com.example.quant.crypto.OkxRestClient;
import com.example.quant.config.AgentProperties;
import com.example.quant.crypto.ContractNewsAnalysisService;
import com.example.quant.market.MarketType;
import com.example.quant.pit.ReplayClock;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class NewsPointInTimeTest {
    private static final Instant T = Instant.parse("2025-01-01T12:00:00Z");
    private final ReplayClock clock = new ReplayClock(T);
    private final MarketNewsSettings settings = new MarketNewsSettings(true, List.of(), List.of(), null, null, null);
    private final MacroCalendarProvider calendar = new MacroCalendarProvider(settings, null);
    private final DriverManagerDataSource ds = new DriverManagerDataSource("jdbc:h2:mem:news_pit;MODE=MySQL;DB_CLOSE_DELAY=-1");
    private final JdbcTemplate db = new JdbcTemplate(ds);
    private final MarketNewsStore store = new MarketNewsStore(db, clock);
    private final NewsDirectionGuard guard = new NewsDirectionGuard(calendar, store, mock(CryptoNewsFetcher.class));

    @BeforeEach void schema() {
        db.execute("DROP ALL OBJECTS");
        new ResourceDatabasePopulator(new ClassPathResource("db/migration/V80__direction_engine_audit_and_news.sql")).execute(ds);
    }

    private void add(String id, long published, long fetched, long classified) {
        add(id, id, published, fetched, classified);
    }

    private void add(String id, String title, long published, long fetched, long classified) {
        db.update("""
                INSERT INTO market_news_event (external_id,source,title,url,published_at,fetched_at,classified_at,
                    sentiment,impact,scope,symbols_csv,decay_minutes,summary)
                VALUES (?, 'RSS', ?, '', ?, ?, ?, 'BEARISH',5,'GLOBAL','',60,?)
                """, id, title, Timestamp.from(T.plusSeconds(published)), Timestamp.from(T.plusSeconds(fetched)),
                Timestamp.from(T.plusSeconds(classified)), "label-" + id);
    }

    @Test void validatedFeedPreservesExistingGlobalVetoForHeadlinesWithoutATicker() {
        var item = NewsHeadline.of("RSS", "rate", "突发加息", "", T.minusSeconds(30), List.of());
        store.insert(item, NewsSentimentClassifier.rules(item), T.minusSeconds(1));
        var asOf = T.plusSeconds(1);
        store.refresh(asOf);
        assertEquals("GLOBAL", store.recent(asOf).get(0).scope());
        assertEquals("VETO_LONG", guard.compare("BTC", asOf, 0, 0).longSide().state());
        assertEquals("VETO_LONG", guard.compare("ETH", asOf, 0, 0).longSide().state());
    }

    @Test void rawFeedSymbolsSurviveRulePersistenceWithoutExpandingToOtherInstruments() {
        var item = NewsHeadline.of("CRYPTOPANIC", "protocol", "Protocol hacked", "", T.minusSeconds(30),
                List.of("SOL-USDT-SWAP", "SOL", "not a ticker", "TOOLONG1234567890123456"));
        store.insert(item, NewsSentimentClassifier.rules(item), T.minusSeconds(1));
        var asOf = T.plusSeconds(1);
        store.refresh(asOf);
        assertEquals(List.of("SOL"), store.recent(asOf).get(0).symbols());
        assertEquals("SYMBOL", store.recent(asOf).get(0).scope());
        var sol = guard.compare("SOL", asOf, 0, 0);
        assertEquals("VETO_LONG", sol.longSide().state());
        assertEquals("BOOST_SHORT", sol.shortSide().state());
        for (String symbol : List.of("BTC", "ETH")) {
            assertEquals("NEUTRAL", guard.compare(symbol, asOf, 0, 0).longSide().state());
            assertEquals("NEUTRAL", guard.compare(symbol, asOf, 0, 0).shortSide().state());
        }
        // 重建缓存也只能使用规则来源的标的，不能采信已存方向、摘要或影响等级。
        db.update("update market_news_event set sentiment='BULLISH', impact=1, summary='poison'");
        var replay = new MarketNewsStore(db, clock);
        var reloaded = new NewsDirectionGuard(calendar, replay, mock(CryptoNewsFetcher.class));
        assertEquals(sol, reloaded.compare("SOL", asOf, 0, 0));
        assertEquals("NEUTRAL", reloaded.compare("ETH", asOf, 0, 0).shortSide().state());
    }

    @Test void unprovenLegacyScopeIsNeverWidenedToGlobalAndRealMacroNewsStillApplies() {
        add("legacy", "Protocol hacked", -120, -90, -60);
        db.update("update market_news_event set scope='SYMBOL', symbols_csv='SOL'");
        store.refresh(T);
        for (String symbol : List.of("BTC", "ETH", "SOL")) {
            assertEquals("NEUTRAL", guard.compare(symbol, T, 0, 0).longSide().state());
            assertEquals("NEUTRAL", guard.compare(symbol, T, 0, 0).shortSide().state());
        }
        add("macro", "US CPI hotter than expected", -30, -10, -5);
        store.refresh(T);
        assertEquals("VETO_LONG", guard.compare("ETH", T, 0, 0).longSide().state());
        assertEquals("VETO_LONG", guard.compare("BTC", T, 0, 0).longSide().state());
    }

    @Test void historicalModelFieldsCannotChangeOrSuppressTradingNews() {
        add("BTC 被盗", -500, -200, -100);
        store.refresh(T);
        var original = guard.compare("BTC", T, 0, 0);
        assertEquals("VETO_LONG", original.longSide().state());
        db.update("""
                UPDATE market_news_event SET sentiment='BULLISH', impact=1, scope='SYMBOL',
                    symbols_csv='ETH', decay_minutes=1, summary='poison'
                """);
        store.refresh(T);
        assertEquals("poison", store.recent(T).get(0).summary());
        assertEquals(original, guard.compare("BTC", T, 0, 0));
        assertEquals("NEUTRAL", guard.compare("ETH", T, 0, 0).longSide().state());
        assertEquals("BTC 被盗", guard.status("BTC", T).recentHighImpact().get(0).summary());
    }

    @ParameterizedTest
    @CsvSource({"0,-10,-5","1,-10,-5","-600,0,-5","-600,60,-5","-600,-60,0","-600,-60,120"})
    void strictBoundariesBeforeScoringAndStatus(long published, long fetched, long classified) {
        add("late", "BTC 被盗 label-late", published, fetched, classified);
        Instant visible = T.plusSeconds(Math.max(published, Math.max(fetched, classified)));
        store.refresh(visible.plusSeconds(1));
        for (Instant asOf : List.of(T, visible)) {
            assertEquals("NEUTRAL", guard.compare("BTC", asOf, 0, 0).longSide().state());
            assertFalse(guard.evaluate("BTC", "LONG", asOf, 0, 0).summary().contains("label-"));
            assertTrue(guard.status("BTC", asOf).recentHighImpact().isEmpty());
        }
        assertEquals("VETO_LONG", guard.compare("BTC", visible.plusNanos(1), 0, 0).longSide().state());
    }

    @Test void historicalDecisionDoesNotUseAnUnrelatedLatestWindow() {
        add("old", "BTC 被盗 label-old", -600, -60, -30);
        store.refresh(T.plusSeconds(172800));
        assertEquals("VETO_LONG", guard.compare("BTC", T, 0, 0).longSide().state());
        assertTrue(guard.status("BTC", T.plusSeconds(172800)).recentHighImpact().isEmpty());
    }

    @Test void timestampsFollowResponseAndClassification() throws Exception {
        var feeds = mock(NewsFeeds.class);
        var classifier = mock(NewsSentimentClassifier.class);
        var item = NewsHeadline.of("OKX", "late", "BTC 暴涨", "", T.minusSeconds(60), List.of());
        when(feeds.okx()).thenAnswer(call -> {
            clock.advanceTo(T.plusSeconds(10));
            return List.of(item);
        });
        when(classifier.classify(item)).thenAnswer(call -> {
            clock.advanceTo(T.plusSeconds(20));
            return NewsSentimentClassifier.rules(item);
        });
        var fetcher = new CryptoNewsFetcher(settings, feeds, calendar, store, classifier, clock);
        try {
            fetcher.refresh();
            assertEquals(T.plusSeconds(10), db.queryForObject("select fetched_at from market_news_event", Timestamp.class).toInstant());
            assertEquals(T.plusSeconds(20), db.queryForObject("select classified_at from market_news_event", Timestamp.class).toInstant());
        } finally {
            fetcher.close();
        }
    }

    @Test void announcementRequiresKnownPastPublicationAndCompletedFetch() throws Exception {
        var client = mock(OkxRestClient.class);
        var response = new ObjectMapper().readTree("""
                {"code":"0","data":[{"details":[{"title":"BTC broken","pTime":"bad"},
                {"title":"BTC future","pTime":"%d"},{"title":"BTC valid","pTime":"%d"}]}]}
                """.formatted(T.plusSeconds(20).toEpochMilli(), T.minusSeconds(100).toEpochMilli()));
        when(client.publicGet(anyString())).thenAnswer(call -> {
            clock.advanceTo(T.plusSeconds(10));
            return response;
        });
        var adapter = new OkxAnnouncementNewsSourceAdapter(client, clock);
        assertTrue(adapter.search(MarketType.OKX_SWAP, "BTC", "", List.of(), 1, 24).isEmpty());
        assertTrue(adapter.searchAsOf(MarketType.OKX_SWAP, "BTC", "", List.of(), 10, 24, T).isEmpty());
        clock.advanceTo(T.plusSeconds(20));
        var result = adapter.search(MarketType.OKX_SWAP, "BTC", "", List.of(), 10, 24);
        assertEquals(List.of("BTC valid"), result.stream().map(i -> i.title()).toList());
    }

    @Test void lateCalendarCannotBlockEarlierDecision() throws Exception {
        var http = mock(MarketNewsHttp.class);
        var response = new ObjectMapper().readTree("""
                {"economicCalendar":[{"time":"2025-01-01T12:00:00Z","event":"CPI","impact":"high"}]}
                """);
        when(http.json(anyString(), anyMap())).thenAnswer(call -> {
            clock.advanceTo(T.plusSeconds(10));
            return response;
        });
        var provider = new MacroCalendarProvider(new MarketNewsSettings(true, List.of(), List.of(), null, null, "fixture"), http, clock);
        provider.refresh(T.minusSeconds(10));
        assertTrue(provider.quietWindow(T).isEmpty());
        assertTrue(provider.quietWindow(T.plusSeconds(10)).isEmpty());
        assertTrue(provider.quietWindow(T.plusSeconds(11)).isPresent());
    }

    @Test void riskSearchMustDistinguishUncertainCoverageFromNoMatch() throws Exception {
        var client = mock(OkxRestClient.class);
        var response = new ObjectMapper().readTree("""
                {"code":"0","data":[{"details":[
                  {"title":"OKX to delist BTC","pTime":"invalid"},
                  {"url":"https://www.okx.com/help/delist-doge","pTime":"invalid"},
                  {"title":"OKX to delist ETH","pTime":"%d"},
                  {"title":"OKX to delist SOL","pTime":"%d"}]}]}
                """.formatted(T.minusSeconds(30).toEpochMilli(), T.plusSeconds(10).toEpochMilli()));
        when(client.publicGet(anyString())).thenReturn(response);
        var source = new OkxAnnouncementNewsSourceAdapter(client, clock);
        var service = new ContractNewsAnalysisService(new NewsSearchService(source), new AgentProperties());
        assertEquals("UNKNOWN", service.analyze("ETH-USDT-SWAP").newsRiskLevel());
        clock.advanceTo(T.plusSeconds(1));
        var invalid = service.analyze("BTC-USDT-SWAP");
        assertEquals("UNKNOWN", invalid.newsRiskLevel());
        assertFalse(invalid.decision().allowTrade());
        assertTrue(invalid.decision().downgradeToWait());
        assertEquals("UNKNOWN", service.analyze("SOL-USDT-SWAP").newsRiskLevel());
        assertEquals("UNKNOWN", service.analyze("DOGE-USDT-SWAP").newsRiskLevel());
        assertEquals("CRITICAL", service.analyze("ETH-USDT-SWAP").newsRiskLevel());
        assertEquals("LOW", service.analyze("XRP-USDT-SWAP").newsRiskLevel());
        assertTrue(source.searchAsOf(MarketType.OKX_SWAP, "BTC", "", List.of(), 10, 24, clock.now()).isEmpty());
        verify(client, times(1)).publicGet(anyString());
    }

    @Test void rawArticleCanPrecedeItsLabelEvenInTheLiveCache() {
        add("pending", -600, -20, 120);
        add("late", -600, 0, -1);
        store.refresh(T);
        assertEquals(List.of("pending"), store.articles(T).stream().map(MarketNewsStore.Article::title).toList());
        assertTrue(store.recent(T).isEmpty());
        assertEquals(2, store.articles(T.plusNanos(1)).size());
        assertEquals(List.of("late"), store.recent(T.plusSeconds(120)).stream().map(NewsDirectionGuard.Event::title).toList());
        assertEquals(2, store.recent(T.plusSeconds(120).plusNanos(1)).size());
    }

    private List<String> publishedOnly() {
        // 负对照：故意省略 fetched_at 和 classified_at 的上界。
        return db.queryForList("select summary from market_news_event where published_at < ? order by id",
                String.class, Timestamp.from(T));
    }

    @ParameterizedTest @CsvSource({"60,120","-60,120"})
    void detectsLateNewsAndLabels(long fetched, long classified) {
        add("known", "BTC 被盗 label-known", -800, -700, -600);
        add("late", -300, fetched, classified);
        store.refresh(T);
        var leaky = publishedOnly();
        var originals = store.articles(T);
        var labels = store.recent(T);
        var decision = guard.compare("BTC", T, 0, 0);
        var status = guard.status("BTC", T);
        assertEquals(1, labels.size());
        assertEquals(fetched < 0 ? 2 : 1, originals.size());
        assertTrue(decision.longSide().summary().contains("label-known"));
        db.update("""
                update market_news_event set title = case when fetched_at >= ? then 'future' else title end,
                   sentiment = 'BULLISH', impact = 4, scope = 'SYMBOL', symbols_csv = 'BTC', summary = 'poison'
                where external_id = 'late'
                """, Timestamp.from(T));
        store.refresh(T.plusSeconds(180));
        var changed = publishedOnly();
        var error = assertThrows(org.opentest4j.AssertionFailedError.class, () -> assertIterableEquals(leaky, changed));
        assertTrue(error.getMessage().contains("index [1]"), error::getMessage);
        assertIterableEquals(originals, store.articles(T));
        assertIterableEquals(labels, store.recent(T));
        assertEquals(decision, guard.compare("BTC", T, 0, 0));
        assertEquals(status, guard.status("BTC", T));
        assertEquals("poison", store.recent(T.plusSeconds(180)).get(0).summary());
    }

    @Test void advancingPastPublicationDoesNotRequireAnotherHistoricalRefresh() {
        add("scheduled", 60, 70, 80);
        store.refresh(T);
        assertTrue(store.articles(T.plusSeconds(70)).isEmpty());
        assertEquals(1, store.articles(T.plusSeconds(71)).size());
        assertTrue(store.recent(T.plusSeconds(80)).isEmpty());
        assertEquals(1, store.recent(T.plusSeconds(81)).size());
    }

    @Test void databasePrecisionCannotMoveVisibilityEarlier() {
        var item = NewsHeadline.of("RSS", "precision", "BTC 暴涨", "", T.minusSeconds(100), List.of());
        Instant received = T.plusNanos(101);
        Instant classified = T.plusSeconds(1).plusNanos(202);
        clock.advanceTo(classified);
        store.insert(item, NewsSentimentClassifier.rules(item), received);
        assertTrue(store.articles(received).isEmpty());
        assertTrue(store.recent(classified).isEmpty());
        assertEquals(1, store.recent(classified.plusNanos(1000)).size());
    }
}
