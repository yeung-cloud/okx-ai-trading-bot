package com.example.quant.news;

import com.example.quant.pit.PointInTimeClock;
import jakarta.annotation.PreDestroy;
import java.time.Instant;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

@Component
@EnableConfigurationProperties(MarketNewsSettings.class)
public class CryptoNewsFetcher {
    private static final Logger log = LoggerFactory.getLogger(CryptoNewsFetcher.class);
    private final PointInTimeClock clock;
    private final MarketNewsSettings settings;
    private final NewsFeeds feeds;
    private final MacroCalendarProvider calendar;
    private final MarketNewsStore store;
    private final NewsSentimentClassifier classifier;
    private final Map<String, String> lastState = new ConcurrentHashMap<>();
    private final AtomicBoolean running = new AtomicBoolean();
    private final ExecutorService worker = Executors.newSingleThreadExecutor(r -> {
        Thread thread = new Thread(r, "market-news-refresh");
        thread.setDaemon(true);
        return thread;
    });

    @Autowired
    CryptoNewsFetcher(MarketNewsSettings settings, NewsFeeds feeds, MacroCalendarProvider calendar,
                      MarketNewsStore store, NewsSentimentClassifier classifier) {
        this(settings, feeds, calendar, store, classifier, Instant::now);
    }

    CryptoNewsFetcher(MarketNewsSettings settings, NewsFeeds feeds, MacroCalendarProvider calendar,
                      MarketNewsStore store, NewsSentimentClassifier classifier, PointInTimeClock clock) {
        this.clock = clock;
        this.settings = settings;
        this.feeds = feeds;
        this.calendar = calendar;
        this.store = store;
        this.classifier = classifier;
    }

    @Scheduled(fixedDelayString = "${quant.news.refresh-ms:60000}", initialDelayString = "${quant.news.initial-delay-ms:10000}")
    public void schedule() {
        if (!settings.enabled() || !running.compareAndSet(false, true)) return;
        worker.execute(() -> {
            try {
                refresh();
            } catch (RuntimeException ex) {
                log.debug("News refresh unavailable ({})", ex.getClass().getSimpleName());
            } finally {
                running.set(false);
            }
        });
    }

    void refresh() {
        Instant now = clock.now();
        if (settings.hasFinnhub()) {
            try {
                calendar.refresh(now);
                lastState.put("FINNHUB_CALENDAR", "OK");
            } catch (Exception ex) {
                lastState.put("FINNHUB_CALENDAR", "UNAVAILABLE");
            }
        }
        ingest("OKX", feeds::okx);
        boolean rssOk = true;
        for (String feed : settings.rssFeeds()) {
            rssOk &= ingest("RSS", () -> feeds.rss(feed));
        }
        if (!rssOk) lastState.put("RSS", "UNAVAILABLE");
        if (settings.hasCryptoPanic()) ingest("CRYPTOPANIC", () -> feeds.cryptoPanic(settings.cryptopanicApiKey(), settings.cryptopanicPlan()));
        if (settings.hasFinnhub()) ingest("FINNHUB", () -> feeds.finnhub(settings.finnhubApiKey()));
        store.refresh(clock.now());
    }

    private boolean ingest(String source, Callable<List<NewsHeadline>> request) {
        try {
            List<NewsHeadline> response = request.call();
            Instant fetchedAt = clock.now();
            List<NewsHeadline> headlines = response.stream()
                    .filter(h -> !h.publishedAt().isAfter(fetchedAt) && h.publishedAt().isAfter(fetchedAt.minusSeconds(86400)))
                    .sorted(Comparator.comparing(NewsHeadline::publishedAt).reversed()).toList();
            var existing = store.existingIds(headlines);
            boolean changed = false;
            for (NewsHeadline headline : headlines) {
                if (Thread.currentThread().isInterrupted()) return false;
                if (existing.add(headline.externalId())) {
                    store.insert(headline, classifier.classify(headline), fetchedAt);
                    changed = true;
                }
            }
            if (changed) store.refresh(clock.now());
            lastState.put(source, "OK");
            return true;
        } catch (Exception ex) {
            lastState.put(source, "UNAVAILABLE");
            log.debug("Market news source {} unavailable ({})", source, ex.getClass().getSimpleName());
            return false;
        }
    }

    Map<String,String> sourceStatus() {
        return Map.of("OKX", state("OKX", true), "RSS", state("RSS", !settings.rssFeeds().isEmpty()),
                "CRYPTOPANIC", state("CRYPTOPANIC", settings.hasCryptoPanic()), "FINNHUB", state("FINNHUB", settings.hasFinnhub()),
                "FINNHUB_CALENDAR", state("FINNHUB_CALENDAR", settings.hasFinnhub()),
                "CONFIGURED_CALENDAR", settings.macroEvents().isEmpty() ? "NOT_CONFIGURED" : "CONFIGURED");
    }

    private String state(String source, boolean configured) {
        if (!configured) return "NOT_CONFIGURED";
        if (!settings.enabled()) return "DISABLED";
        return lastState.getOrDefault(source, "CONFIGURED");
    }

    @PreDestroy
    void close() { worker.shutdownNow(); }
}
