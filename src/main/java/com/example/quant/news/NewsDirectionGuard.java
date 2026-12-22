package com.example.quant.news;

import com.example.quant.pit.Visibility;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.springframework.stereotype.Service;

@Service
public class NewsDirectionGuard {
    private final MacroCalendarProvider calendar;
    private final MarketNewsStore store;
    private final CryptoNewsFetcher fetcher;

    public NewsDirectionGuard(MacroCalendarProvider calendar, MarketNewsStore store, CryptoNewsFetcher fetcher) {
        this.calendar = calendar;
        this.store = store;
        this.fetcher = fetcher;
    }

    public record Event(String source, String title, String url, Instant publishedAt, String sentiment, int impact,
                        String scope, List<String> symbols, int decayMinutes, String summary) {
        boolean covers(String symbol) {
            return "GLOBAL".equals(scope) || symbols.stream()
                    .map(NewsSentimentClassifier::base).anyMatch(NewsSentimentClassifier.base(symbol)::equals);
        }

        boolean activeAt(Instant now) {
            return Visibility.visibleBefore(publishedAt, now) && publishedAt.plus(decayMinutes, ChronoUnit.MINUTES).isAfter(now);
        }
    }

    public record Status(boolean macroWindow, MacroCalendarProvider.Release macroEvent,
                         List<Event> recentHighImpact, Map<String,String> sources) {}

    public record Comparison(NewsGateResult longSide, NewsGateResult shortSide, String strictSkip) {}

    /** Score both sides against the same news snapshot, including during a macro or BTC shock window. */
    public Comparison compare(String symbol, Instant now, double btc5mRange, double btc1mRange) {
        return compare(symbol, now, btc5mRange, btc1mRange, false);
    }

    private Comparison compare(String symbol, Instant now, double btc5mRange, double btc1mRange, boolean highImpactOnly) {
        var macro = calendar.quietWindow(now);
        List<Event> matching = store.tradingEvents(now).stream().filter(e -> e.covers(symbol)).toList();
        String latest = recentSummary(matching, now);
        String strictSkip = null;
        if (macro.isPresent()) {
            latest = macro.get().name() + " 静默窗；" + latest;
            strictSkip = "SKIP_MACRO_WINDOW";
        } else if (btc5mRange > 0.015 || btc1mRange > 0.008) {
            latest = "BTC 短时振幅超过阈值；" + latest;
            strictSkip = "SKIP_NEWS_VETO";
        }
        var active = matching.stream().filter(e -> e.activeAt(now) && (!highImpactOnly || e.impact() >= 4)).toList();
        var bullish = strongest(active, "BULLISH");
        var bearish = strongest(active, "BEARISH");
        return new Comparison(sentiment("LONG", bullish, bearish, latest), sentiment("SHORT", bearish, bullish, latest),
                strictSkip);
    }

    private static NewsGateResult sentiment(String side, Optional<Event> favorable, Optional<Event> adverse, String latest) {
        if (adverse.isPresent() && adverse.get().impact() >= 4) {
            return decision("VETO_" + side, 0, adverse.get(), latest);
        }
        if (favorable.isPresent()) return decision("BOOST_" + side, 20, favorable.get(), latest);
        return new NewsGateResult("NEUTRAL", 10, latest, false);
    }

    /** Legacy high-impact news gate. BTC candle ranges are fractions (0.015 = 1.5%). */
    public NewsGateResult evaluate(String symbol, String direction, Instant now, double btc5mRange, double btc1mRange) {
        var comparison = compare(symbol, now, btc5mRange, btc1mRange, true);
        var side = "SHORT".equalsIgnoreCase(direction) ? comparison.shortSide() : comparison.longSide();
        if (comparison.strictSkip() != null) {
            return new NewsGateResult("BLOCK_ALL", 0, side.summary(), "SKIP_MACRO_WINDOW".equals(comparison.strictSkip()));
        }
        if (!"LONG".equalsIgnoreCase(direction) && !"SHORT".equalsIgnoreCase(direction)) {
            return new NewsGateResult("NEUTRAL", 10, side.summary(), false);
        }
        return side;
    }

    private static Optional<Event> strongest(List<Event> events, String sentiment) {
        return events.stream().filter(e -> sentiment.equals(e.sentiment()))
                .max(Comparator.comparingInt(Event::impact).thenComparing(Event::publishedAt));
    }

    private static NewsGateResult decision(String state, int score, Event event, String latest) {
        String summary = NewsHeadline.text(event.summary(), 120);
        return new NewsGateResult(state, score, latest.contains(summary) ? latest : summary + "；" + latest, false);
    }

    private static String recentSummary(List<Event> matching, Instant now) {
        var headlines = matching.stream().filter(e -> inRecentWindow(e, now))
                .sorted(Comparator.comparingInt(Event::impact).reversed().thenComparing(Event::publishedAt, Comparator.reverseOrder()))
                .limit(3).map(e -> NewsHeadline.text(e.summary(), 80) + (e.activeAt(now) ? "" : "（已过有效期）")).toList();
        return headlines.isEmpty() ? "近2小时无相关新闻" : "近2小时新闻：" + String.join(" / ", headlines);
    }

    private static boolean recentHigh(Event event, Instant now) {
        return event.impact() >= 4 && inRecentWindow(event, now);
    }

    private static boolean inRecentWindow(Event event, Instant now) {
        return Visibility.visibleBefore(event.publishedAt(), now)
                && !event.publishedAt().isBefore(now.minus(2, ChronoUnit.HOURS));
    }

    public Status status(String symbol, Instant now) {
        var macro = calendar.quietWindow(now);
        var events = store.tradingEvents(now).stream().filter(e -> recentHigh(e, now))
                .filter(e -> symbol == null || symbol.isBlank() || e.covers(symbol)).toList();
        return new Status(macro.isPresent(), macro.orElse(null), events, fetcher.sourceStatus());
    }
}
