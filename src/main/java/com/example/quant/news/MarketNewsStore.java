package com.example.quant.news;

import com.example.quant.pit.PointInTimeClock;
import com.example.quant.pit.Visibility;
import jakarta.annotation.PostConstruct;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Stream;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.sql.init.dependency.DependsOnDatabaseInitialization;
import org.springframework.dao.DataAccessException;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;

@Repository
@DependsOnDatabaseInitialization
class MarketNewsStore {
    private static final Logger log = LoggerFactory.getLogger(MarketNewsStore.class);
    private final PointInTimeClock clock;
    private final JdbcTemplate db;
    private final NamedParameterJdbcTemplate named;

    private record Snapshot(Instant refreshedAt, Instant nextPublication, List<Row> rows) {
        boolean covers(Instant asOf) {
            return !asOf.isBefore(refreshedAt) && (nextPublication == null || !asOf.isAfter(nextPublication));
        }
    }
    private volatile Snapshot snapshot;

    // 不把尚不可见的分类字段（包括由分类推断的 symbols）暴露给原文读者。
    record Article(String source, String title, String url, Instant publishedAt, Instant fetchedAt) {
        boolean visibleAt(Instant asOf) {
            return Visibility.visibleBefore(publishedAt, asOf) && Visibility.visibleBefore(fetchedAt, asOf);
        }
    }

    private record Row(Article article, Instant classifiedAt, NewsDirectionGuard.Event event) {}

    @Autowired
    MarketNewsStore(JdbcTemplate db) {
        this(db, Instant::now);
    }

    MarketNewsStore(JdbcTemplate db, PointInTimeClock clock) {
        this.clock = clock;
        this.db = db;
        this.named = new NamedParameterJdbcTemplate(db);
    }

    List<Article> articles(Instant asOf) {
        return visibleRows(asOf).map(Row::article).toList();
    }

    List<NewsDirectionGuard.Event> recent(Instant asOf) {
        return visibleRows(asOf)
                .filter(row -> row.classifiedAt() != null && Visibility.visibleBefore(row.classifiedAt(), asOf))
                .map(Row::event).toList();
    }

    private Stream<Row> visibleRows(Instant asOf) {
        Snapshot current = snapshot;
        // 早于缓存窗口的查询独立查库，不能用最新 24h 代替历史窗口，也不回写实盘缓存。
        List<Row> rows = current != null && current.covers(asOf) ? current.rows() : read(asOf);
        Instant from = windowStart(asOf);
        return rows.stream().filter(row -> !row.article().publishedAt().isBefore(from) && row.article().visibleAt(asOf));
    }

    private static Instant windowStart(Instant asOf) {
        return asOf.minus(NewsSentimentClassifier.MAX_DECAY_MINUTES, ChronoUnit.MINUTES);
    }

    @PostConstruct
    void load() {
        try {
            refresh(clock.now());
        } catch (DataAccessException ex) {
            snapshot = new Snapshot(clock.now(), null, List.of());
            log.debug("Initial news snapshot unavailable ({})", ex.getClass().getSimpleName());
        }
    }

    void refresh(Instant now) {
        // 历史库中可能已有下一条发布记录。越过它后缓存不再覆盖完整窗口。
        Timestamp next = db.queryForObject("SELECT MIN(published_at) FROM market_news_event WHERE published_at > ?",
                Timestamp.class, Timestamp.from(now));
        snapshot = new Snapshot(now, next == null ? null : next.toInstant(), read(now));
    }

    private List<Row> read(Instant asOf) {
        return List.copyOf(db.query("""
                SELECT source, title, url, published_at, fetched_at, classified_at,
                       sentiment, impact, scope, symbols_csv, decay_minutes, summary
                FROM market_news_event WHERE published_at BETWEEN ? AND ? AND fetched_at IS NOT NULL
                ORDER BY published_at DESC, id DESC
                """, (rs, index) -> {
            var article = new Article(rs.getString("source"), rs.getString("title"), rs.getString("url"),
                    rs.getTimestamp("published_at").toInstant(), rs.getTimestamp("fetched_at").toInstant());
            Timestamp classified = rs.getTimestamp("classified_at");
            if (classified == null) return new Row(article, null, null);
            var event = new NewsDirectionGuard.Event(article.source(), article.title(), article.url(), article.publishedAt(),
                    rs.getString("sentiment"), rs.getInt("impact"), rs.getString("scope"),
                    Arrays.stream(rs.getString("symbols_csv").split(",")).filter(s -> !s.isBlank()).toList(),
                    rs.getInt("decay_minutes"), rs.getString("summary"));
            return new Row(article, classified.toInstant(), event);
        }, Timestamp.from(windowStart(asOf)), Timestamp.from(asOf)));
    }

    Set<String> existingIds(List<NewsHeadline> headlines) {
        Set<String> existing = new HashSet<>();
        if (!headlines.isEmpty()) {
            List<String> ids = headlines.stream().map(NewsHeadline::externalId).distinct().toList();
            existing.addAll(named.queryForList("SELECT external_id FROM market_news_event WHERE external_id IN (:ids)",
                    Map.of("ids", ids), String.class));
        }
        return existing;
    }

    // V80 的 TIMESTAMP(6) 可能把纳秒向下舍入。只对新写入的时间向上取整，避免提前可见。
    private static Timestamp storedTime(Instant time) {
        Instant micros = time.truncatedTo(ChronoUnit.MICROS);
        return Timestamp.from(time.equals(micros) ? time : micros.plus(1, ChronoUnit.MICROS));
    }

    void insert(NewsHeadline h, NewsSentimentClassifier.Label c, Instant fetchedAt) {
        try {
            db.update("""
                    INSERT INTO market_news_event (source,external_id,title,url,published_at,fetched_at,
                        sentiment,impact,scope,symbols_csv,decay_minutes,summary,classified_at)
                    VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?)
                    """, h.source(), h.externalId(), h.title(), h.url(), storedTime(h.publishedAt()),
                    storedTime(fetchedAt), c.sentiment(), c.impact(), c.scope(), String.join(",", c.symbols()),
                    c.decayMinutes(), c.summary(), storedTime(clock.now()));
        } catch (DuplicateKeyException ignored) {
            // Another scheduler instance persisted this source event after the existence check.
        }
    }
}
