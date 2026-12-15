package com.example.quant.replay;

import com.example.quant.realtime.event.MarketEvent;
import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

@SpringBootTest
@ActiveProfiles("test")
class P2ReplayAndPostHocTest {

    @Autowired
    private MarketCandle1mService candleService;

    @Autowired
    private MarketCandle1mRepository candleRepository;

    @Test
    void upserts1mCandlesIdempotentlyAndReplaysInStrictChronologicalOrder() {
        Instant t0 = Instant.parse("2026-11-30T00:00:00Z");
        MarketCandle1mEntity c1 = candle("BTC-USDT-SWAP", t0.plus(1, ChronoUnit.MINUTES), "101");
        MarketCandle1mEntity c0 = candle("BTC-USDT-SWAP", t0, "100");
        MarketCandle1mEntity c0Updated = candle("BTC-USDT-SWAP", t0, "100.5");

        assertEquals(2, candleService.upsertCandles("BTC-USDT-SWAP", List.of(c1, c0)));
        assertEquals(1, candleService.upsertCandles("BTC-USDT-SWAP", List.of(c0Updated)));

        ReplayMarketEventSource replay = ReplayMarketEventSource.fromDatabase(
                candleRepository, t0, t0.plus(5, ChronoUnit.MINUTES));
        List<MarketEvent.CandleEvent> received = new ArrayList<>();
        replay.subscribe("BTC-USDT-SWAP", event -> {
            if (event instanceof MarketEvent.CandleEvent ce) {
                received.add(ce);
            }
        });
        replay.start();

        assertEquals(2, received.size());
        // 旧测试只核对开盘索引，开盘即派发终值也能通过。现保留索引并独立核对收盘时间。
        assertEquals(t0.plusSeconds(60), received.get(0).eventTime());
        assertEquals(t0.plusSeconds(60), received.get(0).receivedAt());
        assertEquals(t0.plusSeconds(120), received.get(1).eventTime());
        assertEquals(t0, received.get(0).openTime());
        assertEquals(0, new BigDecimal("100.5").compareTo(received.get(0).close()));
        assertEquals(t0.plus(1, ChronoUnit.MINUTES), received.get(1).openTime());
    }

    @Test
    void databaseWindowIsInclusiveOnCloseAndExcludesUnconfirmed() {
        String symbol = "PIT-USDT-SWAP";
        Instant open = Instant.parse("2025-01-01T12:00:00Z");
        var partial = candle(symbol, open.plusSeconds(60), "102");
        partial.setConfirmed(false);
        candleService.upsertCandles(symbol, List.of(candle(symbol, open, "101"), partial,
                candle(symbol, open.plusSeconds(120), "103")));
        var source = ReplayMarketEventSource.fromDatabase(candleRepository,
                Instant.parse("2025-01-01T12:01:00Z"), Instant.parse("2025-01-01T12:02:00Z"));
        List<MarketEvent> events = new ArrayList<>();
        source.subscribe(symbol, events::add);
        source.start();
        assertEquals(1, events.size());
        assertEquals(open, ((MarketEvent.CandleEvent) events.get(0)).openTime());
        assertEquals(open.plusSeconds(60), events.get(0).eventTime());
    }

    @Test
    void evaluatesPostHocReturnsWithCostDeductionLiquidityTiersAndCsvExport(@TempDir Path tempDir) throws Exception {
        Instant t0 = Instant.parse("2026-11-30T01:00:00Z");
        List<MarketCandle1mEntity> candles = List.of(
                candle("BTC-USDT-SWAP", t0.plus(1, ChronoUnit.MINUTES), "100.30"), // +30 bps
                candle("BTC-USDT-SWAP", t0.plus(3, ChronoUnit.MINUTES), "100.50"), // +50 bps
                candle("BTC-USDT-SWAP", t0.plus(5, ChronoUnit.MINUTES), "100.80"), // +80 bps
                candle("BTC-USDT-SWAP", t0.plus(10, ChronoUnit.MINUTES), "101.00"), // +100 bps
                candle("ALT-USDT-SWAP", t0.plus(1, ChronoUnit.MINUTES), "99.70"),  // -30 bps
                candle("ALT-USDT-SWAP", t0.plus(3, ChronoUnit.MINUTES), "99.40"),  // -60 bps
                candle("ALT-USDT-SWAP", t0.plus(5, ChronoUnit.MINUTES), "99.20"),  // -80 bps
                candle("ALT-USDT-SWAP", t0.plus(10, ChronoUnit.MINUTES), "99.00")  // -100 bps
        );

        List<PostHocOpportunityEvaluator.SnapshotPoint> points = List.of(
                new PostHocOpportunityEvaluator.SnapshotPoint(
                        t0, "BTC-USDT-SWAP", new BigDecimal("100.00"),
                        BigDecimal.valueOf(250_000_000L), new BigDecimal("2.5"), new BigDecimal("3.0"),
                        new BigDecimal("1.8"), 1),
                new PostHocOpportunityEvaluator.SnapshotPoint(
                        t0, "ALT-USDT-SWAP", new BigDecimal("100.00"),
                        BigDecimal.valueOf(5_000_000L), new BigDecimal("4.0"), new BigDecimal("5.0"),
                        new BigDecimal("2.2"), 2)
        );

        PostHocOpportunityEvaluator evaluator = new PostHocOpportunityEvaluator();
        PostHocOpportunityEvaluator.EvalConfig config = new PostHocOpportunityEvaluator.EvalConfig(
                2, PostHocOpportunityEvaluator.RankingMode.CHANGE_5M,
                new BigDecimal("10"), new BigDecimal("6"), List.of(1, 3, 5, 10));

        PostHocOpportunityEvaluator.EvaluationReport report = evaluator.evaluate(points, candles, config);
        assertEquals(2, report.samples().size());

        // BTC HIGH tier at 5m: gross +80 bps - 16 bps cost = +64 bps LONG
        var btc5mLong = report.stats().stream()
                .filter(s -> s.horizonMinutes() == 5
                        && "LONG".equals(s.direction())
                        && s.tier() == PostHocOpportunityEvaluator.LiquidityTier.HIGH)
                .findFirst()
                .orElseThrow();
        assertEquals(1, btc5mLong.sampleCount());
        assertEquals(0, new BigDecimal("64.0000").compareTo(btc5mLong.meanNetBps()));
        assertEquals(0, BigDecimal.ONE.compareTo(btc5mLong.winRate()));

        // ALT LOW tier at 5m: SHORT gross +80 bps - 16 bps cost = +64 bps
        var alt5mShort = report.stats().stream()
                .filter(s -> s.horizonMinutes() == 5
                        && "SHORT".equals(s.direction())
                        && s.tier() == PostHocOpportunityEvaluator.LiquidityTier.LOW)
                .findFirst()
                .orElseThrow();
        assertEquals(0, new BigDecimal("64.0000").compareTo(alt5mShort.meanNetBps()));

        Path csv = tempDir.resolve("posthoc.csv");
        PostHocCsvExporter.exportSamples(report, csv);
        List<String> lines = Files.readAllLines(csv);
        assertEquals(3, lines.size());
        assertTrue(lines.get(0).contains("long_net_1m_bps,short_net_1m_bps"));
        assertTrue(lines.get(0).contains("long_net_10m_bps,short_net_10m_bps"));
    }

    private static MarketCandle1mEntity candle(String symbol, Instant openTime, String close) {
        MarketCandle1mEntity e = new MarketCandle1mEntity();
        e.setSymbol(symbol);
        e.setOpenTime(openTime);
        BigDecimal px = new BigDecimal(close);
        e.setOpenPrice(px);
        e.setHighPrice(px);
        e.setLowPrice(px);
        e.setClosePrice(px);
        e.setVolume(BigDecimal.TEN);
        e.setConfirmed(true);
        e.setSource("TEST");
        e.setCreatedAt(openTime.plusSeconds(63));
        return e;
    }
}
