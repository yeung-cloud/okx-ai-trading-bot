package com.example.quant.news;

import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;

import static org.assertj.core.api.Assertions.assertThat;

class ResearchNewsReaderTest {
    @Test void onlyVisibleRawHeadlinesCanIdentifyTheSymbol() {
        var source = new DriverManagerDataSource("jdbc:h2:mem:news_" + UUID.randomUUID()
                + ";MODE=MySQL;DB_CLOSE_DELAY=-1", "sa", "");
        new ResourceDatabasePopulator(new ClassPathResource(
                "db/migration/V80__direction_engine_audit_and_news.sql")).execute(source);
        var t = Instant.parse("2026-12-22T12:00:00Z");
        var store = new MarketNewsStore(new JdbcTemplate(source), () -> t.plusSeconds(10));
        var reader = new ResearchNewsReader(store);
        for (String title : List.of("Bitcoin ETF approved", "ETH rally", "BTC delayed", "BTC future")) {
            var h = NewsHeadline.of("RSS", title, title, "https://example.org/info",
                    title.endsWith("future") ? t : t.minusSeconds(20), List.of("BTC"));
            store.insert(h, NewsSentimentClassifier.rules(h), title.endsWith("delayed") ? t : t.minusSeconds(5));
        }
        assertThat(reader.articles("BTC-USDT-SWAP", t)).singleElement().satisfies(a -> {
            assertThat(a.title()).isEqualTo("Bitcoin ETF approved");
            assertThat(a.sentiment()).isEqualTo("BULLISH");
            assertThat(a.fetchedAt()).isEqualTo(t.minusSeconds(5));
        });
    }
}
