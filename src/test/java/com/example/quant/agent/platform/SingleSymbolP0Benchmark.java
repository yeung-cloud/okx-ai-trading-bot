package com.example.quant.agent.platform;

import com.example.quant.agent.platform.SingleSymbolBenchmarkFixture.Account;
import com.example.quant.agent.platform.SingleSymbolBenchmarkFixture.Scenario;
import java.io.IOException;
import java.io.PrintWriter;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.TimeUnit;
import org.springframework.scheduling.annotation.Scheduled;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Explicit main only. Run in an isolated test classpath with arguments [V1|V2] [smoke|load|full] NEW_DIRECTORY.
 * Copy this class and SingleSymbolBenchmarkFixture into the frozen V1 test tree to run the same inputs.
 * V2 additionally uses SingleSymbolBenchmarkEvents. No Spring context, private APIs or non-test databases.
 * Raw timings use System.nanoTime. The virtual phase to the next fixed-delay tick is reported separately.
 */
public final class SingleSymbolP0Benchmark implements AutoCloseable {
    private final boolean events;
    private final boolean smoke;
    private final PrintWriter samples, timing, stages, totals, orders, inputs, protections, references;
    private final Map<String, Map<Long, Boolean>> eligibility = new HashMap<>();

    private SingleSymbolP0Benchmark(boolean events, boolean smoke, Path dir) throws IOException {
        this.events = events;
        this.smoke = smoke;
        Files.createDirectory(dir);
        samples = table(dir, "samples", "case agents rest_ms window_ms trial agent symbol phase_ms virtual_wait_ms "
                + "start_ms eval_ms post_ms outcome decision risk_check posts peak_workers eligible detected_ms");
        timing = table(dir, "timing", "case agents rest_ms window_ms trial agent stage elapsed_ns");
        stages = table(dir, "stages", "case agents rest_ms window_ms stage n mean_ms p50_ms p90_ms p95_ms p99_ms max_ms");
        totals = table(dir, "counts", "case agents rest_ms window_ms raw_book_events legal detected evaluated "
                + "valid_decisions allowed_on_time posted_late missed risk_rejected expired_rejected market_rejected "
                + "post_window_evaluations peak_workers");
        orders = table(dir, "semantics", "case agents rest_ms window_ms trial agent symbol actual_decision_and_order");
        inputs = table(dir, "events", "case agents rest_ms window_ms trial phase_ms symbol event_ms bid ask last");
        protections = table(dir, "protection", "case agents rest_ms window_ms trial agent symbol checks state size "
                + "stop_price stop_size target_price target_size final_trade_and_legs");
        references = table(dir, "reference", "topology agents bid ask agent symbol signal risk_checks risk_reason posts eligible");
    }

    private static PrintWriter table(Path dir, String name, String columns) throws IOException {
        var file = new PrintWriter(Files.newBufferedWriter(dir.resolve(name + ".tsv")));
        file.println(columns.replace(' ', '\t'));
        return file;
    }

    @Override public void close() {
        for (var file : List.of(samples, timing, stages, totals, orders, inputs, protections, references)) {
            file.close();
            if (file.checkError()) throw new IllegalStateException("Cannot write benchmark output");
        }
    }

    public static void main(String[] args) throws Exception {
        if (args.length != 3 || !List.of("V1", "V2").contains(args[0]) || !List.of("smoke", "load", "full").contains(args[1]))
            throw new IllegalArgumentException("V1|V2 smoke|load|full NEW_DIRECTORY");
        boolean eventBuild = Arrays.stream(SingleSymbolRealtimeTradingEngine.class.getDeclaredMethods())
                .anyMatch(m -> m.getName().equals("configureDispatch"));
        assertThat(eventBuild).as("engine version").isEqualTo("V2".equals(args[0]));
        long period = SingleSymbolRealtimeTradingEngine.class.getMethod("tick").getAnnotation(Scheduled.class).fixedDelay();
        assertThat(period).isEqualTo(2000);
        try (var runner = new SingleSymbolP0Benchmark(eventBuild, "smoke".equals(args[1]), Path.of(args[2]))) {
            runner.run("load".equals(args[1]));
        } finally {
            SingleSymbolBenchmarkFixture.shutdown();
        }
    }

    private void run(boolean loadOnly) throws Exception {
        int[] sizes = smoke ? new int[]{1, 5} : new int[]{1, 5, 10, 20, 50};
        // Warm JIT, journal, clocks, order and protection paths. Discard all warm-up timings.
        for (int n : sizes) {
            try (var s = new Scenario(n, "SINGLE", 0, 0, events)) {
                s.prepare();
                s.execute(0);
                s.reconcile();
            }
        }
        // The denominator of short opportunities is valid only when both controls succeed.
        batch("LEGAL_CONTROL", 1, 0, 0, 1);
        batch("DRIFT_CONTROL", 1, 0, 0, 1);
        for (int n : sizes) batch("SINGLE", n, 0, 0, smoke ? 1 : Math.max(3, 60 / n));
        batch("MULTI", smoke ? 5 : 50, 0, 0, smoke ? 1 : 3);
        batch("SHARED", 5, 0, 0, smoke ? 1 : 10);
        if (loadOnly) return;
        for (int width : smoke ? new int[]{100, 250} : new int[]{100, 250, 500, 1000, 2000, 5000})
            batch("WINDOW", 1, 0, width, smoke ? 6 : 40);
        for (int delay : smoke ? new int[]{100} : new int[]{100, 500, 1000, 3000}) {
            for (int n : sizes) batch("SLOW_FIRST", n, delay, 0, 1);
            batch("REST_EACH", 1, delay, 0, smoke ? 1 : 5);
        }
        batch("STALE_CONTROL", 1, 5100, 0, 1);
    }

    /**
     * Replay each distinct input at the instant it becomes visible, with the real timer and strategy.
     * Identical book, bar, tick and account inputs share this reference. Phase and injected latency
     * are deliberately applied only to the timed runs. Compare reference.tsv to the frozen V1 output.
     */
    private Map<Long, Boolean> reference(int agents, String topology, boolean drift) throws Exception {
        String key = row(topology, agents, drift ? "101.99" : "99.99", drift ? "102.01" : "100.01");
        if (eligibility.containsKey(key)) return eligibility.get(key);
        var result = new LinkedHashMap<Long, Boolean>();
        try (var ref = new Scenario(agents, topology, 0, 0, false)) {
            ref.referenceOnly = true;
            ref.prepare();
            ref.expired = drift;
            ref.execute(0);
            for (var c : ref.all.values()) {
                // Reaching the real guard proves executable book and strategy eligibility. An account
                // rejection (e.g. a correlated fourth position) is distinct from an invalid opportunity.
                boolean legal = c.detectedAt != 0 && c.validDecision && c.checked == 1 && c.riskDone >= c.guard;
                assertThat(c.evalMs).isZero();
                if (legal) assertThat(c.posts == 1 || "ALTS_CORRELATION_GROUP_CAP".equals(c.risk)).isTrue();
                else assertThat(c.a.getLastSummary()).startsWith("ENTRY_SIGNAL_DRIFT");
                references.println(row(key, c.a.getId(), c.symbol, c.signal, c.checked, c.risk, c.posts, legal));
                result.put(c.a.getId(), legal);
            }
        }
        eligibility.put(key, Map.copyOf(result));
        return eligibility.get(key);
    }

    private void batch(String kind, int agents, int delay, int width, int rounds) throws Exception {
        String group = row(kind, agents, delay, width);
        var summary = new Summary(group);
        for (int trial = 0; trial < rounds; trial++) {
            String topology = switch (kind) {
                case "SHARED", "MULTI" -> kind;
                default -> "SINGLE";
            };
            var original = reference(agents, topology, "DRIFT_CONTROL".equals(kind));
            long phase = width > 0 ? 25L + 50L * trial : 0L;
            try (var s = new Scenario(agents, topology, delay, width, events)) {
                s.prepare();
                s.expired = "DRIFT_CONTROL".equals(kind);
                long began = s.execute(phase);
                int peak = s.maxActive.get();
                assertThat(peak).isBetween(1, "SHARED".equals(kind) || !events ? 1 : 4);
                summary.peak = Math.max(peak, summary.peak);
                for (String symbol : s.symbols) {
                    inputs.println(row(group, trial, phase, symbol, 0, s.expired ? "101.99" : "99.99",
                            s.expired ? "102.01" : "100.01", 100));
                    summary.raw++;
                    if (width > 0) {
                        inputs.println(row(group, trial, phase, symbol, width, "101.99", "102.01", 100));
                        summary.raw++;
                    }
                }
                int sends = 0;
                long finalDone = 0;
                for (var c : s.all.values()) {
                    var id = row(group, trial, c.a.getId());
                    var outcome = classify(c, width);
                    boolean eligible = original.get(c.a.getId());
                    summary.add(c, outcome, width, eligible);
                    samples.println(row(id, c.symbol, phase, events ? 0 : phase, c.scheduledMs, c.evalMs, c.postMs,
                            outcome, c.a.getLastDecision(), c.checked, c.posts, peak, eligible, c.detectedMs));
                    orders.println(row(id, c.symbol, c.semantics()));
                    summary.measure(id, "worker_wait", began, c.start);
                    if (eligible) summary.measure(id, "event_detection", began, c.detectedAt);
                    if (c.featureTime > 0) summary.record(id, "decision_snapshot", c.featureTime);
                    summary.measure(id, "first_balance_read", c.firstRead, c.readDone);
                    summary.measure(id, "post_to_mock_ack", c.allowed, c.ack);
                    summary.measure(id, "mock_ack_to_fill_read", c.ack, c.fillRead);
                    summary.measure(id, "trigger_evaluation", began, c.eval);
                    summary.measure(id, "strategy", c.eval, c.decided);
                    summary.measure(id, "decision_to_guard", c.decided, c.guard);
                    summary.measure(id, "pre_trade_risk", c.guard, c.riskDone);
                    summary.measure(id, c.approved > 0 ? "pre_trade_risk_approved" : "pre_trade_risk_rejected",
                            c.guard, c.riskDone);
                    if (events) {
                        var telemetry = s.events.stages(c);
                        for (String stage : List.of("features", "risk_local", "commit", "database", "queue_wait")) {
                            Double millis = telemetry.get(stage);
                            if (millis != null) summary.record(id, "production_" + stage, Math.round(millis * 1e6));
                        }
                        if (c.checked > 0) assertThat(telemetry).containsKeys("features", "risk_local", "commit");
                    }
                    summary.measure(id, "approval_to_post", c.approved, c.allowed);
                    summary.measure(id, "trigger_to_post", began, c.allowed);
                    summary.measure(id, "trigger_to_done", began, c.done);
                    summary.measure(id, "post_to_protection", c.allowed, c.protectedAt);
                    summary.measure(id, "initial_protection", c.protectedAt, c.protectedDone);
                    if (c.slowRead > 0) summary.record(id, "injected_rest", c.slowRead);
                    if (width > 0 && c.eval > 0 && c.evalMs < width)
                        summary.record(id, "evaluation_including_virtual_phase",
                                c.eval - began + TimeUnit.MILLISECONDS.toNanos(events ? 0 : phase));
                    if (width > 0 && c.posts > 0)
                        summary.record(id, "post_including_virtual_phase",
                                c.allowed - began + TimeUnit.MILLISECONDS.toNanos(events ? 0 : phase));
                    assertThat(c.posts).isBetween(0, 1);
                    if (c.posts > 0) {
                        assertThat(eligible).isTrue();
                        assertThat(c.detectedAt).isPositive();
                        assertThat(c.validDecision).isTrue();
                        assertThat(c.checked).isEqualTo(1);
                        assertThat(c.approved).isPositive();
                        assertThat(c.ack).isGreaterThanOrEqualTo(c.allowed);
                        assertThat(c.fillRead).isGreaterThanOrEqualTo(c.ack);
                        assertThat(c.protectedCount).isEqualTo(1);
                        assertThat(c.protectedDone).isGreaterThanOrEqualTo(c.protectedAt);
                        assertThat(c.trade.getConfirmedStopSize()).isEqualByComparingTo(c.a.getActiveContractSize());
                    }
                    if (width > 0 && c.scheduledMs >= width) assertThat(c.posts).isZero();
                    if ("SHARED".equals(kind) && c.posts == 0)
                        assertThat(c.risk).isEqualTo("ALTS_CORRELATION_GROUP_CAP");
                    if ("DRIFT_CONTROL".equals(kind)) assertThat(outcome).isEqualTo("MARKET_REJECTED");
                    if ("STALE_CONTROL".equals(kind)) assertThat(outcome).isEqualTo("EXPIRED_REJECTED");
                    sends += c.posts;
                    finalDone = Math.max(finalDone, c.done);
                }
                summary.measure(row(group, trial, "all"), "batch_complete", began, finalDone);
                if (width > 0) {
                    s.endWindow();
                    assertThat(s.all.get(1L).posts).as("no extra order on end").isEqualTo(sends);
                } else if ("SHARED".equals(kind)) {
                    assertThat(sends).isEqualTo(3);
                } else if (!s.expired && !"STALE_CONTROL".equals(kind)) {
                    assertThat(sends).isEqualTo(agents);
                }
                if (sends > 0) {
                    s.reconcile();
                    for (var c : s.all.values()) {
                        if (c.posts == 0) continue;
                        String id = row(group, trial, c.a.getId());
                        var targets = c.legs.stream().filter(l -> "T".equals(l.role) && !l.terminal).toList();
                        assertThat(targets).hasSize(1);
                        var target = targets.get(0);
                        assertThat(target.requestedPrice).isEqualByComparingTo(c.trade.getTp3Price());
                        assertThat(target.requestedSize).isEqualByComparingTo(c.a.getActiveContractSize());
                        assertThat(c.trade.getConfirmedStopSize()).isEqualByComparingTo(c.a.getActiveContractSize());
                        assertThat(c.trade.getConfirmedStopPrice()).isEqualByComparingTo(c.trade.getSlPrice());
                        protections.println(row(id, c.symbol, c.protectedCount, c.trade.getProtectionStatus(),
                                c.a.getActiveContractSize(), c.trade.getConfirmedStopPrice(), c.trade.getConfirmedStopSize(),
                                target.requestedPrice, target.requestedSize, c.semantics()));
                        for (int i = 1; i <= 4; i++) {
                            summary.record(id, "position_protection_wait", c.protectionWait[i]);
                            summary.record(id, "position_protection_work", c.protectionWork[i]);
                        }
                    }
                }
            }
        }
        summary.write();
    }

    private static String classify(Account c, int width) {
        if (c.posts == 1) return width > 0 && c.postMs >= width ? "POSTED_LATE" : "ALLOWED";
        if (width > 0 && (c.detectedAt == 0 || c.detectedMs >= width || c.evalMs >= width)) return "MISSED";
        if (!c.risk.isEmpty()) return "RISK_REJECTED";
        String reason = Objects.toString(c.a.getLastSummary(), "");
        if (reason.startsWith("ENTRY_SIGNAL_DRIFT")) return "MARKET_REJECTED";
        // V1 returns directly at window.fresh() without recording a decision after the slow balance read.
        if (reason.startsWith("ENTRY_SIGNAL_STALE") || c.slowRead >= TimeUnit.SECONDS.toNanos(5)
                && c.validDecision && c.a.getLastDecision() == null && c.reads == 1 && c.checked == 0)
            return "EXPIRED_REJECTED";
        throw new AssertionError("unclassified decision " + c.a.getLastDecision() + " " + reason);
    }

    private static String row(Object... cells) {
        var text = new StringJoiner("\t");
        for (Object cell : cells) text.add(Objects.toString(cell, ""));
        return text.toString();
    }

    private final class Summary {
        final String group;
        final Map<String, List<Long>> byStage = new LinkedHashMap<>();
        int peak, raw, legal, detected, evaluated, decisions, allowed, late, missed, risk, expired, market, outside;

        Summary(String group) { this.group = group; }

        void add(Account c, String outcome, int width, boolean eligible) {
            if (eligible) legal++;
            boolean observed = eligible && c.detectedAt > 0 && (width == 0 || c.detectedMs < width);
            if (observed) detected++;
            if (observed && c.eval > 0 && (width == 0 || c.evalMs < width)) {
                evaluated++;
                if (c.validDecision) decisions++;
            } else if (width > 0 && c.eval > 0) outside++;
            switch (outcome) {
                case "ALLOWED" -> allowed++;
                case "POSTED_LATE" -> late++;
                case "MISSED" -> missed++;
                case "RISK_REJECTED" -> risk++;
                case "EXPIRED_REJECTED" -> expired++;
                case "MARKET_REJECTED" -> market++;
                default -> throw new AssertionError(outcome);
            }
        }

        void measure(String id, String stage, long from, long until) {
            if (from > 0 && until > 0) record(id, stage, until - from);
        }

        void record(String id, String stage, long ns) {
            assertThat(ns).isNotNegative();
            timing.println(row(id, stage, ns));
            byStage.computeIfAbsent(stage, ignored -> new ArrayList<>()).add(ns);
        }

        void write() {
            totals.println(row(group, raw, legal, detected, evaluated, decisions, allowed, late, missed, risk, expired, market, outside, peak));
            byStage.forEach((stage, times) -> {
                times.sort(Long::compare);
                var mean = times.stream().mapToLong(Long::longValue).average().orElseThrow();
                stages.println(row(group, stage, times.size(), ms(mean), percentile(times, 50), percentile(times, 90),
                        percentile(times, 95), percentile(times, 99), percentile(times, 100)));
            });
            for (var file : List.of(samples, timing, stages, totals, orders, inputs, protections, references)) file.flush();
            System.out.println(row("SUMMARY", group, allowed, late, missed, risk, expired, market));
        }
    }

    private static String percentile(List<Long> sorted, int p) {
        return ms(sorted.get((sorted.size() * p - 1) / 100));
    }

    private static String ms(double nanos) { return String.format(Locale.ROOT, "%.6f", nanos / 1e6); }
}
