package com.example.quant.news;

import com.example.quant.config.AiProperties;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class NewsDirectionGuardTest {
    private static final Instant NOW = Instant.parse("2026-12-01T12:00:00Z");
    private static final String BTC = "BTC-USDT-SWAP";
    private final MarketNewsStore store = mock(MarketNewsStore.class);
    private final CryptoNewsFetcher sources = mock(CryptoNewsFetcher.class);
    private final NewsDirectionGuard guard = guard(List.of());

    private NewsDirectionGuard guard(List<Instant> releases) {
        return new NewsDirectionGuard(new MacroCalendarProvider(
                new MarketNewsSettings(true, releases, List.of(), null, "developer", null), null), store, sources);
    }

    @Test
    void includesBothMacroBoundariesAndDistinguishesMacroFromPriceShocks() {
        var macro = guard(List.of(NOW));
        for (int seconds : new int[]{-900, 0, 1200}) {
            var gate = macro.evaluate(BTC, "LONG", NOW.plusSeconds(seconds), 0.05, 0.02);
            assertThat(gate.state()).isEqualTo("BLOCK_ALL");
            assertThat(gate.score()).isZero();
            assertThat(gate.macroWindow()).isTrue();
        }
        for (int seconds : new int[]{-901, 1201}) {
            assertThat(macro.evaluate(BTC, "LONG", NOW.plusSeconds(seconds), 0, 0).state()).isEqualTo("NEUTRAL");
        }
    }

    @ParameterizedTest
    @CsvSource({"0.015001,0,BLOCK_ALL", "0,0.008001,BLOCK_ALL", "0.015,0.008,NEUTRAL"})
    void respectsStrictBtcShockThresholdsForBothSides(double five, double one, String state) {
        for (String side : List.of("LONG","SHORT")) {
            NewsGateResult result = guard.evaluate(BTC, side, NOW, five, one);
            assertThat(result.state()).isEqualTo(state);
            assertThat(result.macroWindow()).isFalse();
        }
    }

    @ParameterizedTest
    @CsvSource({"BULLISH,LONG,BOOST_LONG,20","BULLISH,SHORT,VETO_SHORT,0","BEARISH,LONG,VETO_LONG,0",
            "BEARISH,SHORT,BOOST_SHORT,20","NEUTRAL,LONG,NEUTRAL,10"})
    void appliesHighImpactToCandidateSide(String sentiment, String side, String state, int score) {
        when(store.tradingEvents(NOW)).thenReturn(List.of(event(sentiment, 4, NOW.minusSeconds(1), 60, "SYMBOL", List.of("BTC"))));
        var result = guard.evaluate(BTC, side, NOW, 0, 0);
        assertThat(result.state()).isEqualTo(state);
        assertThat(result.score()).isEqualTo(score);
        assertThat(result.summary()).contains("近2小时", sentiment);
    }

    @Test
    void bothSidesKeepDirectionalNewsDuringMacroAndBtcShockWindows() {
        when(store.tradingEvents(NOW)).thenReturn(List.of(event("BEARISH", 5, NOW.minusSeconds(1), 60, "GLOBAL", List.of())));
        var macro = guard(List.of(NOW)).compare(BTC, NOW, 0, 0);
        var shock = guard.compare(BTC, NOW, .02, 0);
        assertThat(macro.strictSkip()).isEqualTo("SKIP_MACRO_WINDOW");
        assertThat(shock.strictSkip()).isEqualTo("SKIP_NEWS_VETO");
        for (var result : List.of(macro, shock)) {
            assertThat(result.longSide().score()).isZero();
            assertThat(result.shortSide().score()).isEqualTo(20);
            assertThat(result.shortSide().summary()).contains("近2小时", "BEARISH");
        }
    }

    @Test
    void lowImpactFavorableNewsAddsPointsWithoutVetoingTheOtherSide() {
        when(store.tradingEvents(NOW)).thenReturn(List.of(event("BULLISH", 3, NOW.minusSeconds(1), 60, "GLOBAL", List.of())));
        var result = guard.compare(BTC, NOW, 0, 0);
        assertThat(result.longSide().score()).isEqualTo(20);
        assertThat(result.shortSide().score()).isEqualTo(10);
        assertThat(result.strictSkip()).isNull();
    }

    @Test
    void dropsExpiredFutureUnrelatedAndLowImpactEventsFromDirectionalGate() {
        when(store.tradingEvents(NOW)).thenReturn(List.of(
                event("BEARISH",5,NOW.minusSeconds(3600),60,"GLOBAL",List.of()),
                event("BULLISH",5,NOW.plusSeconds(1),60,"GLOBAL",List.of()),
                event("BEARISH",5,NOW.minusSeconds(1),60,"SYMBOL",List.of("WBTC")),
                event("BULLISH",3,NOW.minusSeconds(1),60,"SYMBOL",List.of("BTC"))));
        assertThat(guard.evaluate(BTC,"LONG", NOW, 0, 0).state()).isEqualTo("NEUTRAL");
        assertThat(guard.evaluate(BTC,"SHORT", NOW, 0, 0).score()).isEqualTo(10);
    }

    @Test
    void vetoTakesPriorityWhenBothDirectionsHaveMaterialEvents() {
        when(store.tradingEvents(NOW)).thenReturn(List.of(event("BULLISH",5,NOW.minusSeconds(1),60,"GLOBAL",List.of()),
                event("BEARISH",4,NOW.minusSeconds(1),60,"SYMBOL",List.of("BTC-USDT-SWAP"))));
        assertThat(guard.evaluate(BTC,"LONG", NOW, 0, 0).state()).isEqualTo("VETO_LONG");
        assertThat(guard.evaluate(BTC,"SHORT", NOW, 0, 0).state()).isEqualTo("VETO_SHORT");
        assertThat(guard.evaluate("ETH-USDT-SWAP","LONG", NOW, 0, 0).state()).isEqualTo("BOOST_LONG");
    }

    @Test
    void statusHasTwoHourHighImpactWindowIndependentOfDecay() {
        var macro = guard(List.of(NOW));
        when(sources.sourceStatus()).thenReturn(Map.of("CRYPTOPANIC","NOT_CONFIGURED"));
        when(store.tradingEvents(NOW)).thenReturn(List.of(event("BEARISH",4,NOW.minusSeconds(7200),5,"GLOBAL",List.of()),
                event("BULLISH",5,NOW.minusSeconds(7201),300,"GLOBAL",List.of()),
                event("BULLISH",3,NOW.minusSeconds(1),300,"GLOBAL",List.of()), event("BULLISH",4,NOW.minusSeconds(1),60,"SYMBOL",List.of("ETH"))));
        assertThat(macro.status(BTC, NOW).macroWindow()).isTrue();
        assertThat(macro.status(BTC, NOW).recentHighImpact()).extracting(NewsDirectionGuard.Event::sentiment)
                .containsExactly("BEARISH");
        assertThat(macro.status(null, NOW).recentHighImpact()).hasSize(2);
        assertThat(macro.status(null, NOW).sources()).containsEntry("CRYPTOPANIC","NOT_CONFIGURED");
        assertThat(guard.evaluate(BTC,"LONG",NOW,0,0).state()).isEqualTo("BOOST_LONG");
    }

    @ParameterizedTest
    @CsvSource({"BTC ETF 获批,BULLISH","Ethereum ETF approved,BULLISH","宣布降息,BULLISH","Fed cuts interest rates,BULLISH",
            "机构增持 SOL,BULLISH","Institutions buy BTC,BULLISH","BTC 暴涨,BULLISH","Bitcoin surges,BULLISH",
            "SEC 起诉交易平台,BEARISH","SEC sues exchange,BEARISH","钱包遭黑客被盗,BEARISH","Exchange hacked,BEARISH",
            "交易所暂停提币,BEARISH","Exchange suspends withdrawals,BEARISH","宣布加息,BEARISH","Fed raises rates,BEARISH",
            "CPI 高于预期,BEARISH","US CPI above forecast,BEARISH","资金盘暴雷,BEARISH","Routine update,NEUTRAL","BTC ETF approval denied,NEUTRAL",
            "BTC hackathon opens,NEUTRAL","Will ETH ETF be approved?,NEUTRAL","US CPI ABOVE FORECAST,BEARISH"})
    void worksWithoutKeysUsingChineseAndEnglishRules(String headline, String direction) {
        var label = NewsSentimentClassifier.rules(NewsHeadline.of("RSS","item",headline,"",NOW,List.of()));
        assertThat(label.sentiment()).isEqualTo(direction);
        assertThat(label.impact()).isBetween(1,5);
        if (headline.startsWith("Ethereum")) assertThat(label.symbols()).containsExactly("ETH");
        if (headline.contains("CPI")) assertThat(label.scope()).isEqualTo("GLOBAL");
    }

    @Test
    void takesValidatedModelOutputAndFallsBackOnMalformedOrUnavailableResponses() throws Exception {
        MarketNewsHttp http = mock(MarketNewsHttp.class);
        ObjectMapper json = new ObjectMapper();
        var classifier = new NewsSentimentResearch(new AiProperties(true,"OPENAI_COMPATIBLE","model","key",
                "https://provider.invalid/v1",20,0,null,null,null),http,json);
        var item = NewsHeadline.of("RSS","item","BTC 暴涨","",NOW,List.of());
        var response = json.createObjectNode();
        response.putArray("choices").addObject().putObject("message").put("content", """
                {"sentiment":"BULLISH","impact":5,"scope":"SYMBOL","symbols":["BTC"],"decayMinutes":35,"summary":"现货需求增加"}
                """);
        when(http.post(anyString(), anyString(), any())).thenReturn(response)
                .thenReturn(json.createObjectNode()).thenThrow(new java.io.IOException("unavailable"));
        assertThat(new NewsSentimentClassifier().classify(item)).isEqualTo(NewsSentimentClassifier.rules(item));
        org.mockito.Mockito.verifyNoInteractions(http);
        assertThat(classifier.classify(item).decayMinutes()).isEqualTo(35);
        assertThat(classifier.classify(item)).isEqualTo(NewsSentimentClassifier.rules(item));
        assertThat(classifier.classify(item)).isEqualTo(NewsSentimentClassifier.rules(item));
    }

    @Test
    void mergesStaticAndHighImpactFinnhubReleasesAndPreservesLastSuccessOnFailure() throws Exception {
        var http = mock(MarketNewsHttp.class);
        var calendar = new MacroCalendarProvider(new MarketNewsSettings(true,List.of(NOW.minusSeconds(7200)),List.of(),null,"developer","key"),http, () -> NOW.minusSeconds(3999));
        when(http.json(anyString(),anyMap())).thenReturn(new ObjectMapper().readTree("""
                {"economicCalendar":[{"time":"2026-12-01 12:00:00","event":"CPI","impact":"high"},
                 {"time":"2026-12-02 12:00:00","event":"Other","impact":"low"}]}
                """)).thenThrow(new java.io.IOException("unavailable"));
        calendar.refresh(NOW.minusSeconds(4000));
        assertThatThrownBy(() -> calendar.refresh(NOW)).isInstanceOf(java.io.IOException.class);
        assertThat(calendar.quietWindow(NOW)).get().extracting(MacroCalendarProvider.Release::name).isEqualTo("CPI");
        assertThat(calendar.quietWindow(NOW.minusSeconds(7200))).isPresent();
        assertThat(calendar.quietWindow(NOW.plusSeconds(86400))).isEmpty();
    }

    @Test
    void parsesRssAndAtomAndRejectsDoctypes() throws Exception {
        var rss = NewsFeeds.parseFeed("feed", """
              <rss><channel><item><title>BTC ETF 获批</title><link>https://example.invalid/1</link>
              <guid>one</guid><pubDate>Tue, 1 Dec 2026 12:00:00 GMT</pubDate></item></channel></rss>
              """.getBytes(StandardCharsets.UTF_8));
        var atom = NewsFeeds.parseFeed("feed", """
              <feed xmlns="http://www.w3.org/2005/Atom"><entry><id>abc</id><title>宏观新闻</title>
              <link href="https://example.invalid/2"/><published>2026-12-01T12:00:00Z</published></entry></feed>
              """.getBytes(StandardCharsets.UTF_8));
        assertThat(rss).singleElement().extracting(NewsHeadline::publishedAt).isEqualTo(NOW);
        assertThat(atom).singleElement().extracting(NewsHeadline::url).isEqualTo("https://example.invalid/2");
        assertThatThrownBy(() -> NewsFeeds.parseFeed("feed", "<!DOCTYPE rss><rss/>".getBytes(StandardCharsets.UTF_8)))
                .isInstanceOf(org.xml.sax.SAXException.class);
    }

    @Test
    void parsesOfficialOkxFinnhubAndCryptoPanicEnvelopes() throws Exception {
        var http = mock(MarketNewsHttp.class);
        var json = new ObjectMapper();
        when(http.json("https://www.okx.com/api/v5/support/announcements", Map.of())).thenReturn(json.readTree("""
              {"code":"0","data":[{"details":[{"annType":"announcements-delistings","title":"OKX to delist ABC",
              "url":"https://example.invalid/delist","pTime":"1796126400000"}],"totalPage":"20"}]}
              """));
        when(http.json("https://finnhub.io/api/v1/news?category=crypto", Map.of("X-Finnhub-Token", "test")))
                .thenReturn(json.readTree("""
                [{"id":1,"headline":"ETH ETF approved","related":"ETH","datetime":1796126400,
                  "url":"https://example.invalid/news"}]
                """));
        when(http.json("https://cryptopanic.com/api/developer/v2/posts/?public=true&auth_token=test", Map.of()))
                .thenReturn(json.readTree("""
                {"results":[{"id":1,"title":"SOL surges","published_at":"2026-12-01T12:00:00+00:00",
                  "instruments":[{"code":"SOL"}],"original_url":"https://example.invalid/news"}]}
                """));
        var feeds = new NewsFeeds(http);
        var okx = feeds.okx().get(0);
        var finnhub = feeds.finnhub("test").get(0);
        var panic = feeds.cryptoPanic("test", "developer").get(0);
        assertThat(okx.publishedAt()).isEqualTo(NOW);
        assertThat(finnhub.publishedAt()).isEqualTo(NOW);
        assertThat(panic.publishedAt()).isEqualTo(NOW);
        assertThat(finnhub.symbols()).containsExactly("ETH");
        assertThat(panic.symbols()).containsExactly("SOL");
        assertThat(panic.externalId()).isNotEqualTo(finnhub.externalId());
    }

    @Test
    void refreshWithNoKeysPersistsOneCopyAndPreservesItDuringFeedOutage() throws Exception {
        var settings = new MarketNewsSettings(true, List.of(), List.of("https://example.invalid/feed"),
                null, "developer", null);
        var calendar = new MacroCalendarProvider(settings, null);
        var ds = new DriverManagerDataSource("jdbc:h2:mem:news_ingestion;MODE=MySQL;DB_CLOSE_DELAY=-1");
        new ResourceDatabasePopulator(new ClassPathResource("db/migration/V80__direction_engine_audit_and_news.sql")).execute(ds);
        var realStore = new MarketNewsStore(new JdbcTemplate(ds), () -> NOW);
        var feeds = mock(NewsFeeds.class);
        var item = NewsHeadline.of("RSS","stable","ETH 暴涨","",NOW.minusSeconds(300),List.of());
        when(feeds.okx()).thenReturn(List.of());
        when(feeds.rss("https://example.invalid/feed")).thenReturn(List.of(item, item))
                .thenReturn(List.of(item)).thenThrow(new java.io.IOException("test source down"));
        var classifier = mock(NewsSentimentClassifier.class);
        when(classifier.classify(item)).thenReturn(NewsSentimentClassifier.rules(item));
        var fetcher = new CryptoNewsFetcher(settings, feeds, calendar, realStore, classifier, () -> NOW);
        try {
            fetcher.refresh();
            fetcher.refresh();
            fetcher.refresh();
            org.mockito.Mockito.verify(classifier, org.mockito.Mockito.times(1)).classify(item);
            org.mockito.Mockito.verify(feeds, org.mockito.Mockito.never()).cryptoPanic(anyString(), anyString());
            org.mockito.Mockito.verify(feeds, org.mockito.Mockito.never()).finnhub(anyString());
            assertThat(realStore.recent(NOW.plusSeconds(1))).hasSize(1);
            assertThat(fetcher.sourceStatus()).containsEntry("CRYPTOPANIC","NOT_CONFIGURED")
                    .containsEntry("FINNHUB","NOT_CONFIGURED").containsEntry("RSS","UNAVAILABLE");
            assertThat(new NewsDirectionGuard(calendar, realStore, fetcher)
                    .evaluate("ETH-USDT-SWAP","LONG",NOW.plusSeconds(1),0,0).state()).isEqualTo("BOOST_LONG");
        } finally {
            fetcher.close();
        }
    }

    @Test
    void startupToleratesNewsTableTemporarilyUnavailable() {
        var ds = new DriverManagerDataSource("jdbc:h2:mem:missing_news_table");
        var empty = new MarketNewsStore(new JdbcTemplate(ds), () -> NOW);
        empty.load();
        assertThat(empty.recent(NOW)).isEmpty();
    }

    @Test
    void duplicateInsertDoesNotRenewPublishedTimeOrClassification() {
        var ds = new DriverManagerDataSource("jdbc:h2:mem:news_guard;MODE=MySQL;DB_CLOSE_DELAY=-1");
        new ResourceDatabasePopulator(new ClassPathResource("db/migration/V80__direction_engine_audit_and_news.sql")).execute(ds);
        var realStore = new MarketNewsStore(new JdbcTemplate(ds), () -> NOW);
        var item = NewsHeadline.of("RSS","stable","BTC 暴涨","",NOW.minusSeconds(1800),List.of());
        realStore.insert(item, NewsSentimentClassifier.rules(item), NOW);
        realStore.insert(item, new NewsSentimentClassifier.Label("NEUTRAL",1,"GLOBAL",List.of(),1,"duplicate"),NOW);
        assertThat(realStore.existingIds(List.of(item))).containsExactly(item.externalId());
        realStore.refresh(NOW);
        assertThat(realStore.recent(NOW.plusSeconds(1))).singleElement().satisfies(e -> {
            assertThat(e.sentiment()).isEqualTo("BULLISH");
            assertThat(e.publishedAt()).isEqualTo(NOW.minusSeconds(1800));
        });
    }

    private static NewsDirectionGuard.Event event(String sentiment, int impact, Instant time, int decay,
                                                 String scope, List<String> symbols) {
        return new NewsDirectionGuard.Event("RSS", "headline", "", time, sentiment, impact, scope, symbols, decay, sentiment);
    }
}
