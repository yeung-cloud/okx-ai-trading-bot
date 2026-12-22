package com.example.quant.observability;

import com.example.quant.agent.scan.ScanDiagnostics;
import com.example.quant.agent.scan.ScanRunReport;
import com.example.quant.agent.scan.ScanStatisticsCalculator;
import com.example.quant.crypto.dto.ContractCandidate;
import com.example.quant.crypto.selection.V2SelectionScoreResult;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.DistributionSummary;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

/**
 * P1 可观测与数据记录统一服务：
 * <ul>
 *   <li>落库每轮 {@code scan_funnel}（四段漏斗 + 分数分布 + 因子均分 + 拒绝榜）</li>
 *   <li>落库完整推荐榜 {@code opportunity_snapshot} / {@code opportunity_snapshot_item}（含 Top N 之外）</li>
 *   <li>落库每笔 {@code trade_attribution}（信号/发单/ack/成交延迟、滑点、费用、MFE/MAE、退出原因）</li>
 *   <li>暴露 Micrometer / Prometheus 核心指标</li>
 * </ul>
 */
@Service
public class QuantObservabilityService {
    private static final Logger log = LoggerFactory.getLogger(QuantObservabilityService.class);
    private static final BigDecimal TEN_THOUSAND = BigDecimal.valueOf(10_000L);
    private static final Duration[] LATENCY_SLOS = new Duration[]{
            Duration.ofMillis(10),
            Duration.ofMillis(50),
            Duration.ofMillis(100),
            Duration.ofMillis(300),
            Duration.ofMillis(600),
            Duration.ofMillis(1000),
            Duration.ofMillis(3000)
    };

    private final ScanFunnelRepository scanFunnelRepository;
    private final OpportunitySnapshotRepository snapshotRepository;
    private final OpportunitySnapshotItemRepository snapshotItemRepository;
    private final TradeAttributionRepository attributionRepository;
    private final MeterRegistry meterRegistry;
    private final ObjectMapper objectMapper;
    private final int snapshotMaxItems;

    private final AtomicInteger latestUniverseCount = new AtomicInteger(0);
    private final AtomicInteger latestHardFilterPassed = new AtomicInteger(0);
    private final AtomicInteger latestScoredCount = new AtomicInteger(0);
    private final AtomicInteger latestRiskPassedCount = new AtomicInteger(0);
    private final Timer scanDurationTimer;
    private final Timer orderSubmitLatencyTimer;
    private final DistributionSummary orderSlippageBpsSummary;

    @Autowired
    public QuantObservabilityService(
            ScanFunnelRepository scanFunnelRepository,
            OpportunitySnapshotRepository snapshotRepository,
            OpportunitySnapshotItemRepository snapshotItemRepository,
            TradeAttributionRepository attributionRepository,
            MeterRegistry meterRegistry,
            ObjectMapper objectMapper,
            @Value("${quant.observability.snapshot-max-items:50}") int snapshotMaxItems
    ) {
        this.scanFunnelRepository = scanFunnelRepository;
        this.snapshotRepository = snapshotRepository;
        this.snapshotItemRepository = snapshotItemRepository;
        this.attributionRepository = attributionRepository;
        this.meterRegistry = meterRegistry;
        this.objectMapper = objectMapper == null ? new ObjectMapper() : objectMapper;
        this.snapshotMaxItems = Math.max(10, snapshotMaxItems);

        Gauge.builder("quant.scan.funnel", latestUniverseCount, AtomicInteger::get)
                .tag("stage", "universe")
                .register(meterRegistry);
        Gauge.builder("quant.scan.funnel", latestHardFilterPassed, AtomicInteger::get)
                .tag("stage", "hard_filter_passed")
                .register(meterRegistry);
        Gauge.builder("quant.scan.funnel", latestScoredCount, AtomicInteger::get)
                .tag("stage", "scored")
                .register(meterRegistry);
        Gauge.builder("quant.scan.funnel", latestRiskPassedCount, AtomicInteger::get)
                .tag("stage", "risk_passed")
                .register(meterRegistry);

        this.scanDurationTimer = Timer.builder("quant.scan.duration")
                .description("Contract market scan round duration")
                .publishPercentileHistogram()
                .register(meterRegistry);
        this.orderSubmitLatencyTimer = Timer.builder("quant.order.submit.latency")
                .description("Latency from order submit start to exchange ack")
                .serviceLevelObjectives(LATENCY_SLOS)
                .publishPercentileHistogram()
                .register(meterRegistry);
        this.orderSlippageBpsSummary = DistributionSummary.builder("quant.order.slippage.bps")
                .description("Directional entry slippage in bps")
                .register(meterRegistry);
    }

    public void recordScanFunnelAndSnapshot(
            ScanRunReport report,
            List<ContractCandidate> published,
            List<ContractCandidate> overflow,
            Map<String, V2SelectionScoreResult> v2Scores,
            long durationMs
    ) {
        recordScanFunnelAndSnapshot(report, published, overflow, v2Scores, durationMs, null);
    }

    public void recordScanFunnelAndSnapshot(
            ScanRunReport report, List<ContractCandidate> published, List<ContractCandidate> overflow,
            Map<String, V2SelectionScoreResult> v2Scores, long durationMs, ScanResearchWriter archive
    ) {
        if (report == null || report.scanId() == null || report.scanId().isBlank()) {
            return;
        }
        Instant now = Instant.now();
        ScanDiagnostics diag = report.diagnostics();
        int universe = diag != null ? diag.universeTickers() : report.universeCount();
        int hardPassed = diag != null ? diag.passedCount() : report.hardFilterPassed();
        int scored = diag != null ? diag.scoredCount() : (published == null ? 0 : published.size());
        int delivered = published == null ? 0 : published.size();
        Map<String, BigDecimal> scoreDist = diag == null ? Map.of() : diag.scoreDistribution();
        Map<String, BigDecimal> factorAvgs = diag == null ? Map.of() : diag.factorAverages();
        Map<String, Integer> rejects = diag == null ? Map.of() : diag.rejectReasonCounts();

        latestUniverseCount.set(universe);
        latestHardFilterPassed.set(hardPassed);
        latestScoredCount.set(scored);
        latestRiskPassedCount.set(0);
        scanDurationTimer.record(Math.max(0L, durationMs), TimeUnit.MILLISECONDS);
        recordRejectionMetrics(rejects);

        List<ContractCandidate> rows = freezeCandidates(published);
        List<ContractCandidate> reserve = freezeCandidates(overflow);
        Map<String, V2SelectionScoreResult> scores = v2Scores == null ? Map.of() : Map.copyOf(v2Scores);
        archive(archive, report.scanId(), ScanResearchWriter.Stage.FUNNEL, () -> {
            ScanFunnelEntity funnel = scanFunnelRepository.findByScanId(report.scanId())
                    .orElseGet(ScanFunnelEntity::new);
            if (funnel.getCreatedAt() == null) {
                funnel.setCreatedAt(now);
            }
            funnel.setScanId(report.scanId());
            funnel.setStatus(report.status() == null ? "UNKNOWN" : report.status().name());
            funnel.setUniverseCount(universe);
            funnel.setHardFilterPassed(hardPassed);
            funnel.setScoredCount(scored);
            funnel.setDeliveredCount(delivered);
            funnel.setDurationMs(Math.max(0L, durationMs));
            funnel.setScoreStatsJson(toJson(scoreDist));
            funnel.setFactorAvgJson(toJson(factorAvgs));
            funnel.setRejectReasonCountsJson(toJson(rejects));
            funnel.setUpdatedAt(now);
            scanFunnelRepository.save(funnel);
            persistOpportunitySnapshot(report, rows, reserve, scores, now);
        });
    }

    private static List<ContractCandidate> freezeCandidates(List<ContractCandidate> source) {
        return source == null ? List.of() : source.stream().filter(java.util.Objects::nonNull).toList();
    }

    private static void archive(ScanResearchWriter writer, String scanId, ScanResearchWriter.Stage stage, Runnable task) {
        try {
            if (writer == null) task.run();
            else writer.submit(scanId, stage, task);
        } catch (RuntimeException unavailable) {
            log.warn("Scan archive unavailable scanId={} stage={} failure={}", scanId, stage,
                    unavailable.getClass().getSimpleName());
        }
    }

    public void recordRiskFunnelOutcome(String scanId, int riskPassedCount, Map<String, Integer> riskRejectCounts) {
        recordRiskFunnelOutcome(scanId, riskPassedCount, riskRejectCounts, null);
    }

    public void recordRiskFunnelOutcome(String scanId, int riskPassedCount, Map<String, Integer> riskRejectCounts,
                                        ScanResearchWriter archive) {
        if (scanId == null || scanId.isBlank()) {
            return;
        }
        latestRiskPassedCount.set(Math.max(0, riskPassedCount));
        if (riskRejectCounts != null && !riskRejectCounts.isEmpty()) {
            recordRejectionMetrics(riskRejectCounts);
        }
        Map<String, Integer> rejects = riskRejectCounts == null ? Map.of() : Map.copyOf(riskRejectCounts);
        Instant observedAt = Instant.now();
        archive(archive, scanId, ScanResearchWriter.Stage.RISK_SUMMARY, () -> {
            ScanFunnelEntity funnel = scanFunnelRepository.findByScanId(scanId).orElseThrow();
            funnel.setRiskPassedCount(Math.max(0, riskPassedCount));
            if (!rejects.isEmpty()) {
                Map<String, Integer> merged = parseIntMap(funnel.getRejectReasonCountsJson());
                rejects.forEach((k, v) -> merged.merge(k, v, Integer::sum));
                funnel.setRejectReasonCountsJson(toJson(ScanStatisticsCalculator.sortByCountDesc(merged)));
            }
            funnel.setUpdatedAt(observedAt);
            scanFunnelRepository.save(funnel);
            log.info("scan_funnel_4stage scanId={} universe={} hardFilterPassed={} scored={} riskPassed={}",
                    scanId, funnel.getUniverseCount(), funnel.getHardFilterPassed(),
                    funnel.getScoredCount(), funnel.getRiskPassedCount());
        });
    }

    public void recordOrderSubmission(
            String orderId,
            String scanId,
            String userName,
            Long agentId,
            String symbol,
            String direction,
            String ruleId,
            String ruleVersion,
            Instant signalTime,
            BigDecimal signalPrice,
            Instant orderSentTime,
            Instant ackTime,
            BigDecimal fillPrice,
            Instant fillTime
    ) {
        if (orderId == null || orderId.isBlank()) {
            return;
        }
        if (orderSentTime != null && ackTime != null && !ackTime.isBefore(orderSentTime)) {
            long latencyMs = Duration.between(orderSentTime, ackTime).toMillis();
            orderSubmitLatencyTimer.record(latencyMs, TimeUnit.MILLISECONDS);
        }
        BigDecimal slippageBps = computeDirectionalSlippageBps(direction, signalPrice, fillPrice);
        if (slippageBps != null) {
            orderSlippageBpsSummary.record(slippageBps.doubleValue());
        }
        try {
            Instant now = Instant.now();
            TradeAttributionEntity entity = attributionRepository.findByOrderId(orderId)
                    .orElseGet(TradeAttributionEntity::new);
            if (entity.getCreatedAt() == null) {
                entity.setCreatedAt(now);
            }
            entity.setOrderId(orderId);
            if (scanId != null && !scanId.isBlank()) {
                entity.setScanId(scanId);
            }
            entity.setUserName(userName == null || userName.isBlank() ? "system" : userName);
            if (agentId != null) {
                entity.setAgentId(agentId);
            }
            entity.setSymbol(symbol == null ? "" : symbol);
            entity.setDirection(direction);
            entity.setRuleId(ruleId);
            entity.setRuleVersion(ruleVersion);
            entity.setSignalTime(signalTime);
            entity.setSignalPrice(signalPrice);
            entity.setOrderSentTime(orderSentTime);
            entity.setAckTime(ackTime);
            if (fillPrice != null) {
                entity.setFillPrice(fillPrice);
            }
            if (fillTime != null) {
                entity.setFillTime(fillTime);
            }
            if (slippageBps != null) {
                entity.setSlippageBps(slippageBps);
            }
            entity.setUpdatedAt(now);
            attributionRepository.save(entity);
        } catch (RuntimeException ex) {
            log.warn("Failed to persist trade_attribution orderId={}: {}", orderId, ex.getMessage());
        }
    }

    public void recordOrderExit(
            String orderId,
            String exitReason,
            BigDecimal fee,
            BigDecimal mfe,
            BigDecimal mae,
            Long holdSeconds
    ) {
        if (orderId == null || orderId.isBlank()) {
            return;
        }
        try {
            attributionRepository.findByOrderId(orderId).ifPresent(entity -> {
                if (exitReason != null && !exitReason.isBlank()) {
                    entity.setExitReason(exitReason);
                }
                if (fee != null) {
                    entity.setFee(fee);
                }
                if (mfe != null) {
                    entity.setMfe(mfe);
                }
                if (mae != null) {
                    entity.setMae(mae);
                }
                if (holdSeconds != null) {
                    entity.setHoldSeconds(Math.max(0L, holdSeconds));
                }
                entity.setUpdatedAt(Instant.now());
                attributionRepository.save(entity);
            });
        } catch (RuntimeException ex) {
            log.warn("Failed to update trade_attribution exit orderId={}: {}", orderId, ex.getMessage());
        }
    }

    public static BigDecimal computeDirectionalSlippageBps(String direction, BigDecimal signalPrice, BigDecimal fillPrice) {
        if (signalPrice == null || fillPrice == null || signalPrice.signum() <= 0 || fillPrice.signum() <= 0) {
            return null;
        }
        boolean isShort = "SHORT".equalsIgnoreCase(direction) || "sell".equalsIgnoreCase(direction);
        BigDecimal diff = isShort ? signalPrice.subtract(fillPrice) : fillPrice.subtract(signalPrice);
        return diff.multiply(TEN_THOUSAND).divide(signalPrice, 4, RoundingMode.HALF_UP);
    }

    private void persistOpportunitySnapshot(
            ScanRunReport report,
            List<ContractCandidate> published,
            List<ContractCandidate> overflow,
            Map<String, V2SelectionScoreResult> v2Scores,
            Instant now
    ) {
        List<ContractCandidate> safePublished = published == null ? List.of() : published;
        List<ContractCandidate> safeOverflow = overflow == null ? List.of() : overflow;
        int totalScored = safePublished.size() + safeOverflow.size();
        if (totalScored == 0) {
            return;
        }
        OpportunitySnapshotEntity snapshot = new OpportunitySnapshotEntity();
        snapshot.setScanId(report.scanId());
        snapshot.setMarketRisk(safePublished.isEmpty() || safePublished.get(0).marketRiskLevel() == null
                ? null : safePublished.get(0).marketRiskLevel().name());
        snapshot.setTotalScored(totalScored);
        snapshot.setPublishedCount(safePublished.size());
        int captureLimit = Math.min(totalScored, snapshotMaxItems);
        snapshot.setCapturedCount(captureLimit);
        snapshot.setCreatedAt(now);
        OpportunitySnapshotEntity saved = snapshotRepository.save(snapshot);

        List<OpportunitySnapshotItemEntity> items = new ArrayList<>(captureLimit);
        int rank = 1;
        for (ContractCandidate c : safePublished) {
            if (rank > captureLimit) break;
            items.add(toSnapshotItem(saved.getId(), report.scanId(), c, v2Scores, rank++, true, now));
        }
        for (ContractCandidate c : safeOverflow) {
            if (rank > captureLimit) break;
            items.add(toSnapshotItem(saved.getId(), report.scanId(), c, v2Scores, rank++, false, now));
        }
        snapshotItemRepository.saveAll(items);
    }

    private OpportunitySnapshotItemEntity toSnapshotItem(
            Long snapshotId,
            String scanId,
            ContractCandidate c,
            Map<String, V2SelectionScoreResult> v2Scores,
            int rankNo,
            boolean published,
            Instant now
    ) {
        OpportunitySnapshotItemEntity item = new OpportunitySnapshotItemEntity();
        item.setSnapshotId(snapshotId);
        item.setScanId(scanId);
        item.setInstId(c.instId());
        item.setRankNo(rankNo);
        item.setPublished(published);
        item.setV1Score(c.score());
        item.setFinalRankScore(c.finalRankScore());
        if (v2Scores != null) {
            V2SelectionScoreResult res = v2Scores.get(c.instId());
            if (res != null) {
                item.setV2RankingScore(res.rankingScore());
                item.setV2NormalizedScore(res.normalizedScore());
                item.setV2CoverageRatio(res.coverageRatio());
            }
        }
        item.setLastPrice(c.lastPrice());
        item.setVolume24h(c.volume24h());
        item.setSpreadBps(c.spreadBps());
        item.setDirection(c.trendDirection() == null ? null : c.trendDirection().name());
        item.setSignalType(c.signalType() == null ? null : c.signalType().name());
        item.setScanAction(c.action());
        item.setDenyReason(c.riskTagList() == null || c.riskTagList().isEmpty()
                ? null : truncate(String.join(",", c.riskTagList()), 500));
        item.setCreatedAt(now);
        return item;
    }

    private void recordRejectionMetrics(Map<String, Integer> rejects) {
        if (rejects == null || rejects.isEmpty()) {
            return;
        }
        rejects.forEach((reason, count) -> {
            if (count != null && count > 0) {
                Counter.builder("quant.scan.rejections")
                        .tag("reason", truncate(reason, 64))
                        .register(meterRegistry)
                        .increment(count);
            }
        });
    }

    private String toJson(Object value) {
        try {
            return objectMapper.writeValueAsString(value);
        } catch (Exception ex) {
            return "{}";
        }
    }

    private Map<String, Integer> parseIntMap(String json) {
        if (json == null || json.isBlank()) {
            return new LinkedHashMap<>();
        }
        try {
            Map<String, Integer> parsed = objectMapper.readValue(json, new TypeReference<>() {});
            return parsed == null ? new LinkedHashMap<>() : new LinkedHashMap<>(parsed);
        } catch (Exception ex) {
            return new LinkedHashMap<>();
        }
    }

    private static String truncate(String value, int maxLen) {
        if (value == null) return "";
        return value.length() <= maxLen ? value : value.substring(0, maxLen);
    }
}
