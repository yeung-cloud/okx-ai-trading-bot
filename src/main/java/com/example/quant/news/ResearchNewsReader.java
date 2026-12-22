package com.example.quant.news;

import java.time.Instant;
import java.util.List;
import org.springframework.stereotype.Component;

/** Read-only projection of headlines visible at the decision. Do not use later model tags. */
@Component
public class ResearchNewsReader {
    public record Article(String source, String title, String url, Instant publishedAt, Instant fetchedAt,
                          String sentiment) {}

    private final MarketNewsStore store;

    ResearchNewsReader(MarketNewsStore store) { this.store = store; }

    public List<Article> articles(String symbol, Instant asOf) {
        String base = NewsSentimentClassifier.base(symbol);
        var articles = new java.util.ArrayList<Article>();
        for (var row : store.articles(asOf)) {
            if (row.title() == null || row.title().isBlank()) continue;
            var label = NewsSentimentClassifier.rules(new NewsHeadline(row.source(), "", row.title(), row.url(),
                    row.publishedAt(), List.of()));
            if (!label.symbols().contains(base)) continue;
            articles.add(new Article(row.source(), row.title(), row.url(), row.publishedAt(),
                    row.fetchedAt(), label.sentiment()));
            if (articles.size() == 257) break; // One extra record lets the report flag a truncated window.
        }
        return List.copyOf(articles);
    }
}
