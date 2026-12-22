package com.example.quant.observability;

import com.example.quant.agent.scan.ScanDiagnostics;
import com.example.quant.agent.scan.ScanRunReport;
import com.example.quant.agent.scan.ScanRunStatus;
import com.example.quant.agent.scan.ScanStatisticsCalculator;
import com.example.quant.crypto.dto.ContractCandidate;
import com.example.quant.crypto.dto.ContractFactorScore;
import com.example.quant.crypto.dto.ContractKlineAnalysis;
import com.example.quant.crypto.dto.ContractNewsRiskAnalysis;
import com.example.quant.crypto.dto.ContractScoreBreakdown;
import com.example.quant.crypto.dto.ContractSignalType;
import com.example.quant.crypto.filter.FilterContext;
import com.example.quant.crypto.filter.FilterFunnel;
import com.example.quant.crypto.filter.FilterOutcome;
import com.example.quant.crypto.filter.FilterResult;
import com.example.quant.crypto.selection.V2ScoreDimension;
import com.example.quant.crypto.selection.V2SelectionScoreResult;
import com.example.quant.market.DirectionBias;
import com.example.quant.market.MarketType;
import com.example.quant.risk.RiskLevel;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.prometheus.PrometheusMeterRegistry;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.actuate.observability.AutoConfigureObservability;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest
@AutoConfigureMockMvc
@AutoConfigureObservability
@ActiveProfiles("test")
class P1ObservabilityIntegrationTest {

    @Autowired
    private QuantObservabilityService observabilityService;

    @Autowired
    private ScanFunnelRepository scanFunnelRepository;

    @Autowired
    private OpportunitySnapshotRepository snapshotRepository;

    @Autowired
    private OpportunitySnapshotItemRepository snapshotItemRepository;

    @Autowired
    private TradeAttributionRepository attributionRepository;

    @Autowired
    private MeterRegistry meterRegistry;

    @Autowired
    private MockMvc mockMvc;

    @Autowired private ScanResearchWriter archive;
    @Autowired private org.springframework.jdbc.core.JdbcTemplate db;

    @Test void backgroundScanHistoryKeepsObservationTimeAndSingleRiskCountAcrossRetries() throws Exception {
        String scan = "async-" + UUID.randomUUID();
        var rows = new java.util.ArrayList<>(List.of(
                candidate("ETH-USDT-SWAP", 83, 80, 90, "AUTO_TRADE_ALLOWED", ContractSignalType.STRONG_LONG)));
        var rejects = new java.util.LinkedHashMap<>(Map.of("risk:test", 1));
        var report = new ScanRunReport(scan, ScanRunStatus.COMPLETED, Instant.now().minusSeconds(1),
                Instant.now(), 1000, "done", 1, 1, 1, 1, 1, 0, 0, null);
        var hold = new java.util.concurrent.CountDownLatch(1);
        var completed = new java.util.concurrent.CountDownLatch(1);
        archive.submit(scan, ScanResearchWriter.Stage.SCORE, () -> {
            try {
                if (!hold.await(5, java.util.concurrent.TimeUnit.SECONDS)) throw new IllegalStateException("HOLD_TIMEOUT");
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException(interrupted);
            }
        });
        Instant dispatched;
        try {
            observabilityService.recordScanFunnelAndSnapshot(report, rows, List.of(), Map.of(), 1000, archive);
            observabilityService.recordRiskFunnelOutcome(scan, 0, rejects, archive);
            observabilityService.recordRiskFunnelOutcome(scan, 0, rejects, archive);
            dispatched = Instant.now();
            rows.clear();
            rejects.clear();
            archive.submit(scan + "-end", ScanResearchWriter.Stage.SCORE, completed::countDown);
            assertTrue(scanFunnelRepository.findByScanId(scan).isEmpty());
            Thread.sleep(30);
        } finally {
            hold.countDown();
        }
        assertTrue(completed.await(5, java.util.concurrent.TimeUnit.SECONDS));
        var result = scanFunnelRepository.findByScanId(scan).orElseThrow();
        assertEquals("{\"risk:test\":1}", result.getRejectReasonCountsJson());
        assertFalse(result.getUpdatedAt().isAfter(dispatched.plusMillis(1)));
        var snap = snapshotRepository.findFirstByScanIdOrderByCreatedAtDesc(scan).orElseThrow();
        assertFalse(snap.getCreatedAt().isAfter(dispatched.plusMillis(1)));
        assertEquals(1, snapshotItemRepository.findBySnapshotIdOrderByRankNoAsc(snap.getId()).size());
        assertEquals(3, db.queryForObject("SELECT COUNT(*) FROM quant_scan_delivery WHERE scan_id=?",Integer.class,scan));
    }

    @Test
    void persistsScanFunnelFullOpportunitySnapshotIncludingOverflowAndUpdatesRiskStage() {
        String scanId = "p1-scan-" + UUID.randomUUID().toString().substring(0, 8);
        ContractCandidate c1 = candidate("BTC-USDT-SWAP", 84, 80, 90, "AUTO_TRADE_ALLOWED", ContractSignalType.STRONG_LONG);
        ContractCandidate c2 = candidate("ETH-USDT-SWAP", 68, 60, 70, "WATCH", ContractSignalType.WAIT_OVERHEATED);
        ContractCandidate overflow = candidate("SOL-USDT-SWAP", 52, 50, 50, "NO_TRADE", ContractSignalType.NO_TRADE);

        Map<String, V2SelectionScoreResult> v2Scores = Map.of(
                "BTC-USDT-SWAP", new V2SelectionScoreResult(
                        new BigDecimal("85.00"), new BigDecimal("78.00"), BigDecimal.valueOf(40), new BigDecimal("0.40"),
                        Map.of(V2ScoreDimension.CAPITAL_FLOW, BigDecimal.valueOf(88),
                                V2ScoreDimension.MARKET_STRUCTURE, BigDecimal.valueOf(82)),
                        List.of()),
                "ETH-USDT-SWAP", new V2SelectionScoreResult(
                        new BigDecimal("67.00"), new BigDecimal("62.00"), BigDecimal.valueOf(40), new BigDecimal("0.40"),
                        Map.of(V2ScoreDimension.CAPITAL_FLOW, BigDecimal.valueOf(64),
                                V2ScoreDimension.MARKET_STRUCTURE, BigDecimal.valueOf(70)),
                        List.of()),
                "SOL-USDT-SWAP", new V2SelectionScoreResult(
                        new BigDecimal("48.00"), new BigDecimal("44.00"), BigDecimal.valueOf(25), new BigDecimal("0.25"),
                        Map.of(V2ScoreDimension.CAPITAL_FLOW, BigDecimal.valueOf(48)),
                        List.of())
        );

        FilterContext rejCtx = new FilterContext("MEME-USDT-SWAP", "MEME", BigDecimal.ONE, BigDecimal.TEN,
                null, null, null, null, null);
        FilterOutcome outcome = new FilterOutcome(
                List.of(),
                List.of(new FilterOutcome.RejectedCandidate(rejCtx, FilterResult.reject("market_cap", "BELOW_20M"))),
                new FilterFunnel());

        List<ContractCandidate> allScored = List.of(c1, c2, overflow);
        Map<String, BigDecimal> scoreDist = ScanStatisticsCalculator.scoreDistribution(allScored, v2Scores);
        Map<String, BigDecimal> factorAvgs = ScanStatisticsCalculator.factorAverages(allScored, v2Scores);
        Map<String, Integer> rejects = ScanStatisticsCalculator.rejectReasonCounts(outcome, allScored);

        ScanDiagnostics diag = ScanDiagnostics.fromV2(
                outcome, 200, Map.of(), 30, 3, 30, 1, 1, 2, 3, scoreDist, factorAvgs, rejects);
        ScanRunReport report = new ScanRunReport(
                scanId, ScanRunStatus.COMPLETED, Instant.now().minusSeconds(5), Instant.now(),
                5000L, "done", 200, 120, 30, 3, 3, 0, 0, diag);

        observabilityService.recordScanFunnelAndSnapshot(report, List.of(c1, c2), List.of(overflow), v2Scores, 5000L);
        observabilityService.recordRiskFunnelOutcome(scanId, 1, Map.of("risk:spread_too_wide", 1));

        ScanFunnelEntity funnel = scanFunnelRepository.findByScanId(scanId).orElseThrow();
        assertEquals(200, funnel.getUniverseCount());
        assertEquals(3, funnel.getScoredCount());
        assertEquals(1, funnel.getRiskPassedCount());
        assertTrue(funnel.getScoreStatsJson().contains("v1_median"));
        assertTrue(funnel.getFactorAvgJson().contains("v1_trend"));
        assertTrue(funnel.getFactorAvgJson().contains("v2_capital_flow"));
        assertTrue(funnel.getRejectReasonCountsJson().contains("market_cap:BELOW_20M"));
        assertTrue(funnel.getRejectReasonCountsJson().contains("risk:spread_too_wide"));

        OpportunitySnapshotEntity snap = snapshotRepository.findFirstByScanIdOrderByCreatedAtDesc(scanId).orElseThrow();
        assertEquals(3, snap.getTotalScored());
        assertEquals(2, snap.getPublishedCount());
        assertEquals(3, snap.getCapturedCount());

        List<OpportunitySnapshotItemEntity> items = snapshotItemRepository.findBySnapshotIdOrderByRankNoAsc(snap.getId());
        assertEquals(3, items.size());
        assertTrue(items.get(0).isPublished());
        assertTrue(items.get(1).isPublished());
        assertFalse(items.get(2).isPublished());
        assertEquals("SOL-USDT-SWAP", items.get(2).getInstId());
    }

    @Test
    void persistsTradeAttributionWithDirectionalSlippageAndExposesPrometheusMetrics() throws Exception {
        assertInstanceOf(PrometheusMeterRegistry.class, meterRegistry);

        String orderId = "ord-" + UUID.randomUUID().toString().substring(0, 8);
        Instant t0 = Instant.now().minusSeconds(2);
        Instant tSent = t0.plusMillis(20);
        Instant tAck = tSent.plusMillis(145);

        observabilityService.recordOrderSubmission(
                orderId, "scan-attr-1", "alice", 7L, "BTC-USDT-SWAP", "LONG",
                "AUTO_TRADE_V1", "v1", t0, new BigDecimal("10000"),
                tSent, tAck, new BigDecimal("10005"), tAck);
        observabilityService.recordOrderExit(
                orderId, "TP_HIT", new BigDecimal("0.12"), new BigDecimal("1.80"), new BigDecimal("-0.35"), 95L);

        TradeAttributionEntity attr = attributionRepository.findByOrderId(orderId).orElseThrow();
        assertEquals("BTC-USDT-SWAP", attr.getSymbol());
        assertEquals(0, new BigDecimal("5.0000").compareTo(attr.getSlippageBps()));
        assertEquals("TP_HIT", attr.getExitReason());
        assertEquals(95L, attr.getHoldSeconds());

        // Short slippage check: fill below signal is adverse (+5 bps)
        BigDecimal shortSlip = QuantObservabilityService.computeDirectionalSlippageBps(
                "SHORT", new BigDecimal("10000"), new BigDecimal("9995"));
        assertNotNull(shortSlip);
        assertEquals(0, new BigDecimal("5.0000").compareTo(shortSlip));

        String body = mockMvc.perform(get("/actuator/prometheus"))
                .andExpect(status().isOk())
                .andReturn()
                .getResponse()
                .getContentAsString();
        assertTrue(body.contains("quant_scan_funnel"));
        assertTrue(body.contains("quant_order_submit_latency_seconds"));
        assertTrue(body.contains("quant_order_slippage_bps"));
    }

    private static ContractCandidate candidate(String instId, int score, int trend, int volume,
                                               String action, ContractSignalType signalType) {
        return new ContractCandidate(
                MarketType.OKX_SWAP, instId, instId.split("-")[0], "USDT",
                new BigDecimal("100"), BigDecimal.ONE, BigDecimal.ONE,
                BigDecimal.valueOf(50_000_000), BigDecimal.ONE, BigDecimal.ZERO,
                BigDecimal.valueOf(1_000_000), BigDecimal.ZERO, DirectionBias.BULLISH,
                new BigDecimal("0.01"), score, new ContractFactorScore(20, 15, 15, 8, 8, 5, 5),
                new BigDecimal("100"), new BigDecimal("98"), new BigDecimal("105"),
                5, new BigDecimal("2.5"), BigDecimal.ONE, BigDecimal.valueOf(50_000),
                BigDecimal.valueOf(50_000), new BigDecimal("2"),
                DirectionBias.BULLISH, DirectionBias.BULLISH, RiskLevel.LOW, List.of(), List.of(), Instant.now(),
                signalType, action, "MARKET", BigDecimal.ONE,
                BigDecimal.ONE, new BigDecimal("2"), BigDecimal.valueOf(score),
                new ContractScoreBreakdown(trend, volume, 70, 80, 65, 75, 70),
                new ContractKlineAnalysis("UP", "UP", "UP", "BULLISH", "STRENGTHENING",
                        BigDecimal.valueOf(60), BigDecimal.valueOf(30), "TREND", "READY",
                        BigDecimal.ONE, BigDecimal.ONE, BigDecimal.ONE, true, Instant.now()),
                ContractNewsRiskAnalysis.low()
        );
    }
}
