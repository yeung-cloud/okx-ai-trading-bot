package com.example.quant.research.shadow.offline;

import com.example.quant.research.shadow.ShadowPortfolio;
import com.example.quant.research.shadow.math.EdgeEngine;
import com.example.quant.research.shadow.math.ProbabilityEngine;
import com.example.quant.research.shadow.math.ProbabilityEngine.Condition;
import com.example.quant.research.shadow.math.ProbabilityEngine.Distribution;
import com.example.quant.research.shadow.math.ProbabilityEngine.Forecast;
import com.example.quant.research.shadow.math.ProbabilityEngine.Observation;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/** Standalone, immutable V1 snapshot replay. No Spring application or external clients. */
public final class ShadowReplay {
    private static final String SOURCE_SHA = "3fd3745213616877a7e911364639904c251db9f80bc1af5ac841a87c67a73cd6";
    private static final String MANIFEST_SHA = "8677dae558acd46b991eb6cf1f2f71e294853d8bfc2f5a74e4abbb6233d59807";
    private static final String COMPARISON_SHA = "018e6d3e5656fc4d31a82e0fc93b2775923d7b1e295c9b9e3e32053345ab7f1a";
    private static final ObjectMapper JSON = new ObjectMapper().registerModule(new JavaTimeModule())
            .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS)
            .enable(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS);
    private static final int PRIMARY = 30;
    private static final int COUNT = 9487;
    private ShadowReplay() {}

    // The forecaster receives only the fields available at entry. The bucket is a closed-bar
    // research condition. Never represent it as order flow observed on the exchange.
    record Signal(Instant at, Condition condition, String period, boolean eligible, double fee, double slip) {
        static Signal read(JsonNode row) {
            var feature = row.required("features");
            String bucket = "";
            if (!feature.isNull()) {
                double rvol = feature.required("rvol").doubleValue();
                double change = feature.required("return5Bps").doubleValue();
                bucket = (rvol >= 1 ? "RVOL_HIGH_" : "RVOL_LOW_")
                        + (change > 0 ? "UP" : change < 0 ? "DOWN" : "FLAT");
            }
            var condition = new Condition(row.required("symbol").textValue(),
                    row.required("regime").textValue(), row.required("baseline").textValue(), bucket);
            return new Signal(Instant.ofEpochMilli(row.required("entryMs").longValue()), condition,
                    row.required("period").textValue(), row.required("eligible").booleanValue(),
                    row.required("feeBps").doubleValue(), row.required("slippageBps").doubleValue());
        }
        String side() { return condition.programSide(); }
    }

    record Prediction(Forecast forecast, EdgeEngine.Result edge, String retained) {}

    /** Independent clock and training history per horizon; neither gets to see the other labels. */
    static final class Window {
        final int minutes;
        final ProbabilityEngine engine;
        final EdgeEngine edge = new EdgeEngine();
        final ArrayDeque<Observation> pending = new ArrayDeque<>();
        Instant last;

        Window(int minutes) {
            this.minutes = minutes;
            engine = new ProbabilityEngine(minutes);
        }

        Instant maturity(Signal s) {
            // V1 checks the endpoint minute's positive volume even though the return uses its open.
            return s.at().plusSeconds(60L * (minutes + 1));
        }

        Prediction predict(Signal s) {
            if (last != null && !s.at().isAfter(last)) throw new IllegalArgumentException("Unsorted opportunity");
            last = s.at();
            while (!pending.isEmpty() && pending.getFirst().availableAt().isBefore(last)) {
                if (!engine.observe(pending.removeFirst())) throw new IllegalStateException("Invalid mature label");
            }
            var forecast = engine.forecast(s.condition(), s.at());
            if (forecast.trainedThrough() != null && !forecast.trainedThrough().isBefore(s.at()))
                throw new IllegalStateException("Look-ahead in forecast");
            // Unit notional and one contract are normalization constants for modeled bps.
            // No fill or actual latency is claimed. Future funding is not a forecast input.
            var costs = new EdgeEngine.Costs(s.fee(), 0., 0., 2 * s.slip());
            var result = edge.evaluate(forecast, null, 1., 1., costs);
            String retained = s.eligible() && result.available() && !"FLAT".equals(result.direction())
                    ? result.direction() : s.side();
            return new Prediction(forecast, result, retained);
        }

        void queue(Signal signal, Double move) {
            if (move != null) pending.addLast(new Observation(signal.condition(), signal.at(), maturity(signal), move));
        }
    }

    record Returns(double longBps, double shortBps, double flatBps, double programBps, Double mathBps,
                   Double stressBps, double retainedBps, double programStressBps, boolean retainedChanged) {}
    record Score(Double moveBps, Double fundingBps, Returns known, Returns noSettlement) {}

    static Score score(Signal s, Prediction p, Double move, Double actualFunding) {
        var scenario = move == null ? null : settle(s, p, move, 0);
        var known = move == null || actualFunding == null ? null : settle(s, p, move, actualFunding);
        return new Score(move, actualFunding, known, scenario);
    }

    private static Returns settle(Signal s, Prediction p, double move, double funding) {
        double cost = 2 * (s.fee() + s.slip());
        double buy = move - funding - cost;
        double sell = -move + funding - cost;
        double program = "LONG".equals(s.side()) ? buy : sell;
        Double model = switch (p.edge().direction()) {
            case "LONG" -> buy;
            case "SHORT" -> sell;
            case "FLAT" -> 0.;
            default -> null;
        };
        // Same direction at twice the original two-way fee and slippage; never reselect ex post.
        Double stress = null;
        if (model != null) stress = "FLAT".equals(p.edge().direction()) ? 0. : model - cost;
        return new Returns(buy, sell, 0, program, model, stress,
                "LONG".equals(p.retained()) ? buy : sell, program - cost, !s.side().equals(p.retained()));
    }

    private static Double mean(double sum, int n) { return n == 0 ? null : sum / n; }

    /** Score the prediction that was actually made, not the engine's trailing diagnostics. */
    private static final class Calibration {
        final int[] counts = new int[10], hits = new int[10];
        final double[] confidence = new double[10];
        double brier;

        void add(Distribution p, double move) {
            int label = move > 0 ? 0 : move < 0 ? 1 : 2;
            int top = p.pUp() >= p.pDown() && p.pUp() >= p.pFlat() ? 0 : p.pDown() >= p.pFlat() ? 1 : 2;
            double probability = Math.max(p.pUp(), Math.max(p.pDown(), p.pFlat()));
            int bin = Math.min(9, (int) (10 * probability));
            counts[bin]++;
            if (top == label) hits[bin]++;
            confidence[bin] += probability;
            brier += square(p.pUp() - (label == 0 ? 1 : 0)) + square(p.pDown() - (label == 1 ? 1 : 0))
                    + square(p.pFlat() - (label == 2 ? 1 : 0));
        }
        private static double square(double value) { return value * value; }

        Double ece(int n) {
            double sum = 0;
            for (int i = 0; i < counts.length; i++) sum += Math.abs(hits[i] - confidence[i]);
            return mean(sum, n);
        }

        List<ProbabilityEngine.ReliabilityBin> bins() {
            var result = new ArrayList<ProbabilityEngine.ReliabilityBin>();
            for (int i = 0; i < counts.length; i++)
                result.add(new ProbabilityEngine.ReliabilityBin(i, counts[i],
                        mean(confidence[i], counts[i]), mean(hits[i], counts[i])));
            return result;
        }
    }

    private static final class SampleMeans {
        int scored, paired, changed, improved, worsened, longPairs, shortPairs;
        double program, model, stress, programStress, buy, sell, original, retained;
        double nonFlatProgram, nonFlatModel, nonFlatStress;
        void add(Returns values, String direction) {
            if (values == null) return;
            scored++;
            buy += values.longBps();
            sell += values.shortBps();
            original += values.programBps();
            retained += values.retainedBps();
            if (values.retainedChanged()) changed++;
            if (values.retainedBps() > values.programBps()) improved++;
            if (values.retainedBps() < values.programBps()) worsened++;
            if (values.mathBps() == null) return;
            paired++;
            program += values.programBps();
            programStress += values.programStressBps();
            model += values.mathBps();
            stress += values.stressBps();
            if (!"FLAT".equals(direction)) {
                if ("LONG".equals(direction)) longPairs++;
                else shortPairs++;
                nonFlatProgram += values.programBps();
                nonFlatModel += values.mathBps();
                nonFlatStress += values.stressBps();
            }
        }

        ObjectNode finish() {
            var node = JSON.createObjectNode().put("scored", scored).put("paired", paired)
                    .put("mathScored", paired).put("programMeanBps", mean(program, paired))
                    .put("mathMeanBps", mean(model, paired)).put("stressMeanBps", mean(stress, paired))
                    .put("programStressMeanBps", mean(programStress, paired));
            node.putObject("counterfactual").put("samples", scored).put("longMeanBps", mean(buy, scored))
                    .put("shortMeanBps", mean(sell, scored)).put("flatMeanBps", mean(0, scored));
            node.putObject("sideOnly").put("samples", scored).put("originalMeanBps", mean(original, scored))
                    .put("retainedMeanBps", mean(retained, scored)).put("changed", changed)
                    .put("improved", improved).put("worsened", worsened)
                    .put("deltaMeanBps", mean(retained - original, scored));
            int nonFlat = longPairs + shortPairs;
            node.putObject("nonFlat").put("paired", nonFlat).put("long", longPairs).put("short", shortPairs)
                    .put("programMeanBps", mean(nonFlatProgram, nonFlat)).put("mathMeanBps", mean(nonFlatModel, nonFlat))
                    .put("stressMeanBps", mean(nonFlatStress, nonFlat));
            return node;
        }
    }

    static final class Group {
        final SampleMeans known = new SampleMeans(), scenario = new SampleMeans();
        final Calibration raw = new Calibration(), adjusted = new Calibration();
        final Map<String, Integer> modelCoverage = new TreeMap<>();
        int total, available, missingPrice, unknownFunding, flat, avoided, missed;
        double longEv, shortEv;

        void add(Prediction prediction, Score score) {
            total++;
            var f = prediction.forecast();
            var e = prediction.edge();
            if (e.available()) available++;
            modelCoverage.merge(e.available() ? f.group() : e.reason(), 1, Integer::sum);
            scenario.add(score.noSettlement(), e.direction());
            if (score.moveBps() == null) { missingPrice++; return; }
            if (score.fundingBps() == null) { unknownFunding++; return; }
            known.add(score.known(), e.direction());
            if (!e.available()) return;
            raw.add(f.raw(), score.moveBps());
            adjusted.add(f.calibrated(), score.moveBps());
            longEv += e.longSide().netEvBps();
            shortEv += e.shortSide().netEvBps();
            if ("FLAT".equals(e.direction())) {
                flat++;
                if (score.known().programBps() < 0) avoided++;
                if (score.known().programBps() > 0) missed++;
            }
        }

        ObjectNode finish() {
            int pairs = known.paired;
            var node = known.finish().put("total", total).put("available", available)
                    .put("missingPrice", missingPrice).put("unknownFunding", unknownFunding)
                    .put("rawBrier", mean(raw.brier, pairs)).put("brier", mean(adjusted.brier, pairs))
                    .put("rawEce", raw.ece(pairs)).put("ece", adjusted.ece(pairs))
                    .put("longNetEvMeanBps", mean(longEv, pairs)).put("shortNetEvMeanBps", mean(shortEv, pairs))
                    .put("flat", flat).put("flatAvoidedLosses", avoided).put("flatMissedGains", missed);
            node.set("reliability", JSON.valueToTree(adjusted.bins()));
            node.set("modelCoverage", JSON.valueToTree(modelCoverage));
            node.set("noSettlementScenario", scenario.finish());
            return node;
        }

        ObjectNode summary() {
            // No archived AI response or rejected order exists in this frozen opportunity set.
            return JSON.createObjectNode().put("samples", total).put("scored", known.scored)
                    .put("mathScored", known.paired).put("aiScored", 0).put("disagreements", 0)
                    .put("paired", 0).putNull("programMeanBps").putNull("mathMeanBps")
                    .putNull("aiMeanBps").put("rejected", 0).put("avoidedLosses", 0).put("missedGains", 0);
        }
    }

    private static final class Breakdown {
        final Map<String, Group> groups = new TreeMap<>();
        final Map<String, Group> periods = new TreeMap<>(), years = new TreeMap<>();

        Breakdown() {
            // Depth is unknown for the entire archive. The zero-volume proxy has its own group.
            groups.put("LOW_LIQUIDITY", new Group());
        }

        void add(Signal s, JsonNode row, Prediction p, Score score) {
            var labels = new ArrayList<>(List.of("ALL", s.condition().symbol(), s.condition().regime(),
                    s.side(), s.eligible() ? "ELIGIBLE" : "PROTECTED"));
            if (row.required("extremeVolatility").booleanValue()) labels.add("EXTREME");
            if (row.required("simultaneousSignal").booleanValue()) labels.add("SIMULTANEOUS");
            if (row.required("lowLiquidityProxy").booleanValue()) labels.add("LOW_LIQUIDITY_PROXY");
            for (String label : labels) groups.computeIfAbsent(label, key -> new Group()).add(p, score);
            periods.computeIfAbsent(s.period(), key -> new Group()).add(p, score);
            String year = String.valueOf(s.at().atZone(ZoneOffset.UTC).getYear());
            years.computeIfAbsent(year, key -> new Group()).add(p, score);
        }

        static ObjectNode table(Map<String, Group> groups) {
            var result = JSON.createObjectNode();
            groups.forEach((key, value) -> result.set(key, value.finish()));
            return result;
        }
        ObjectNode finish() {
            var result = JSON.createObjectNode();
            result.set("byGroup", table(groups));
            result.set("byPeriod", table(periods));
            result.set("byYearUtc", table(years));
            return result;
        }
    }

    private static final class Ledger {
        int rows, eligible, longs, flips, protectedCount;
        double maxPlannedLoss, maxLeverage;
        final Map<String, Integer> funding = new TreeMap<>(), features = new TreeMap<>();

        void add(JsonNode row, Signal s, Prediction p) {
            JsonNode trade = row.required("ledger");
            if (!s.side().equalsIgnoreCase(trade.required("side").textValue())
                    || !s.side().equalsIgnoreCase(trade.required("originalSide").textValue())
                    || !s.condition().symbol().equals(trade.required("symbol").textValue())
                    || !s.at().equals(Instant.parse(trade.required("entry").textValue()))
                    || trade.required("units").doubleValue() <= 0 || trade.required("stop").doubleValue() <= 0
                    || trade.required("target").doubleValue() <= 0 || trade.required("finalStop").doubleValue() <= 0
                    || (!s.eligible() && !s.side().equals(p.retained())))
                throw new IllegalStateException("Frozen ledger mismatch");
            rows++;
            if (s.eligible()) eligible++;
            else protectedCount++;
            if ("LONG".equals(s.side())) longs++;
            if (!s.side().equals(p.retained())) flips++;
            maxLeverage = Math.max(maxLeverage, trade.required("leverage").doubleValue());
            maxPlannedLoss = Math.max(maxPlannedLoss, trade.required("plannedLoss").doubleValue());
            funding.merge(row.required("fundingStatus").textValue(), 1, Integer::sum);
            features.merge(row.required("featureStatus").textValue(), 1, Integer::sum);
        }

        ObjectNode finish(JsonNode comparison) {
            var result = JSON.createObjectNode().put("comparisonSha256", COMPARISON_SHA)
                    .put("originalOpportunities", rows).put("retainedOpportunities", rows)
                    .put("originalLong", longs).put("originalShort", rows-longs)
                    .put("eligible", eligible).put("protected", protectedCount).put("retainedSideFlips", flips)
                    .put("entriesWithSizeAndBrackets", rows).put("maxLeverageObserved", maxLeverage)
                    .put("maxPlannedLossUsdt", maxPlannedLoss).put("policy", "FROZEN_V1_A_ONLY");
            result.set("risk", comparison.required("risk"));
            result.set("signedHorizonPairs", comparison.required("signedHorizonPairs"));
            var accounts = result.putObject("accounts");
            comparison.required("accounts").fields().forEachRemaining(entry -> {
                var fields = entry.getValue().deepCopy();
                // The complete per-field comparison is retained in the pinned input packet.
                ((ObjectNode) fields).remove("fields");
                accounts.set(entry.getKey(), fields);
            });
            return result;
        }
    }

    // One audit line per opportunity with one independent prediction per horizon. Never
    // present the model or side-only counterfactual as a second continuous account.
    private record Trace(Instant availableAt, Instant trainedThrough, String group, int samples,
                         Distribution raw, Distribution calibrated, ProbabilityEngine.Interval upInterval,
                         ProbabilityEngine.Interval downInterval, Double longNetEvBps, Double shortNetEvBps,
                         String direction, String retained, List<String> missing, Score outcome) {}
    private record Audit(Instant at, String symbol, String regime, String programSide, String bucket,
                         boolean eligible, String period, Map<Integer, Trace> windows) {}
    private record Packet(byte[] report, byte[] predictions) {}

    private static Double number(JsonNode source, String key) {
        var value = source.required(key);
        if (value.isNull()) return null;
        if (!value.isNumber() || !Double.isFinite(value.doubleValue())) throw new IllegalArgumentException(key);
        return value.doubleValue();
    }

    private static Packet replay(byte[] content, JsonNode manifest, JsonNode comparison) throws IOException {
        var windows = List.of(new Window(15), new Window(PRIMARY), new Window(60));
        var tables = new TreeMap<Integer, Breakdown>();
        var basket = new ArrayList<ShadowPortfolio.Sample>();
        var ledger = new Ledger();
        var audit = new ByteArrayOutputStream();
        Instant last = null;
        for (String line : new String(content, StandardCharsets.UTF_8).lines().toList()) {
            var row = JSON.readValue(line, JsonNode.class);
            var s = Signal.read(row);
            last = s.at();
            var traces = new TreeMap<Integer, Trace>();
            for (var window : windows) {
                int h = window.minutes;
                var p = window.predict(s);
                var f = p.forecast();
                var edge = p.edge();
                // The future label is read only after the prediction has been finalized.
                Double move = number(row, "return" + h + "Bps");
                var values = score(s, p, move, number(row, "funding" + h + "Bps"));
                tables.computeIfAbsent(h, key -> new Breakdown()).add(s, row, p, values);
                traces.put(h, new Trace(window.maturity(s), f.trainedThrough(), f.group(), f.samples(),
                        f.raw(), f.calibrated(), f.upInterval(), f.downInterval(), edge.longSide().netEvBps(),
                        edge.shortSide().netEvBps(), edge.direction(), p.retained(), edge.missing(), values));
                window.queue(s, move);
                if (h == PRIMARY) {
                    ledger.add(row, s, p);
                    if (move != null) basket.add(new ShadowPortfolio.Sample(s.condition().symbol(), s.side(), last, move));
                }
            }
            var condition = s.condition();
            audit.write(JSON.writeValueAsBytes(new Audit(last, condition.symbol(), condition.regime(), s.side(),
                    condition.flowBucket(), s.eligible(), s.period(), traces)));
            audit.write('\n');
        }
        if (last == null || ledger.rows != COUNT) throw new IOException("Opportunity count mismatch");
        byte[] predictions = audit.toByteArray();
        var primary = tables.get(PRIMARY);
        var output = JSON.createObjectNode().put("schema", "shadow-replay/v2").put("mode", "SHADOW")
                .put("ordersEnabled", false).put("autoPromote", false).put("opportunities", ledger.rows)
                .put("sourceSha256", SOURCE_SHA).put("inputManifestSha256", MANIFEST_SHA)
                .put("predictionsSha256", sha(predictions)).put("primaryMinutes", PRIMARY)
                .put("asOf", last.plusSeconds(61 * 60L).toString());
        output.set("byGroup", Breakdown.table(primary.groups));
        output.set("summary", primary.groups.get("ALL").summary());
        output.set("portfolio", JSON.valueToTree(ShadowPortfolio.calculate(basket, last.plusSeconds(3600))));
        output.set("baseline", ledger.finish(comparison));
        output.set("periods", manifest.required("periods"));
        var horizons = output.putObject("horizons");
        tables.forEach((h, table) -> horizons.set(h.toString(), table.finish()));
        var availability = output.putObject("availability").put("historicalL2", false).put("historicalAi", false)
                .put("observedFlow", false).put("archivedRejections", false)
                .put("lowLiquidity", "UNKNOWN").put("costSource", "MODELED");
        availability.set("featureStatus", JSON.valueToTree(ledger.features));
        availability.set("fundingCoverage60m", JSON.valueToTree(ledger.funding));
        output.putObject("protocol")
                .put("timing", "Strictly earlier receipts. Each endpoint minute closes at entry + horizon + 1 minute.")
                .put("training", "Sequential by symbol and horizon, including only mature prices. No resets or selection by period.")
                .put("bucket", "Research proxy only: closed RVOL >= 1 and sign of closed 5m return. Missing falls back to broader groups.")
                .put("lowLiquidityProxy", "At least one zero-volume bar in the prior 61 closed minutes. L2 is unavailable.")
                .put("forecast", "Zero settlement and zero extra latency scenarios. Normalize to unit notional. No fill claim.")
                .put("cost", "Per-side 5 bps fee plus modeled 1 BTC or 5 ETH bps slippage. Both sides charged.")
                .put("stress", "Same decision with doubled fees and slippage. Signed settlement unchanged.")
                .put("scored", "Known price and historical funding coverage. Unknown funding excluded and counted separately.")
                .put("noSettlementScenario", "All priced outcomes assuming no settlement. Separate from known coverage.")
                .put("paired", "Group means and calibration share program/math pairs. FLAT scores zero. Summary needs AI too.")
                .put("sideOnly", "Fixed times only. Keep program side outside trend/range and for FLAT or unavailable math.")
                .put("accounts", "Independent V1 A starts. Overlapping fixed windows are not a compounded account.")
                .put("portfolio", "Equal notional program directions, raw non-overlapping 30m moves. No imputed same-time pairs.");
        return new Packet(JSON.writeValueAsBytes(output), predictions);
    }

    private static String sha(byte[] data) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(data));
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException(ex);
        }
    }

    private static byte[] checked(Path file, String digest) throws IOException {
        if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS) || Files.size(file) > 16_000_000)
            throw new IOException("Invalid input: " + file.getFileName());
        byte[] data = Files.readAllBytes(file);
        if (!sha(data).equals(digest)) throw new IOException("SHA-256 mismatch: " + file.getFileName());
        return data;
    }

    private static void match(Path path, byte[] bytes) throws IOException {
        if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS) || Files.size(path) != bytes.length
                || !Arrays.equals(Files.readAllBytes(path), bytes))
            throw new IOException("Replay differs: " + path.getFileName());
    }

    public static void main(String[] args) throws IOException {
        if (args.length != 3 || !List.of("export", "verify").contains(args[0]))
            throw new IllegalArgumentException("ShadowReplay <export|verify> <v2-input-dir> <replay-dir>");
        Path input = Path.of(args[1]), output = Path.of(args[2]);
        boolean verify = args[0].equals("verify");
        if (!Files.isDirectory(input, LinkOption.NOFOLLOW_LINKS)
                || (verify ? !Files.isDirectory(output, LinkOption.NOFOLLOW_LINKS)
                           : Files.exists(output, LinkOption.NOFOLLOW_LINKS)))
            throw new IOException("Expected existing input and " + (verify ? "existing" : "fresh") + " output directory");
        var packet = replay(checked(input.resolve("opportunities.jsonl"), SOURCE_SHA),
                JSON.readValue(checked(input.resolve("manifest.json"), MANIFEST_SHA), JsonNode.class),
                JSON.readValue(checked(input.resolve("comparison.json"), COMPARISON_SHA), JsonNode.class));
        var report = output.resolve("report.json");
        var predictions = output.resolve("predictions.jsonl");
        if (verify) {
            match(report, packet.report());
            match(predictions, packet.predictions());
        } else {
            Files.createDirectory(output);
            Files.write(predictions, packet.predictions(), StandardOpenOption.CREATE_NEW);
            Files.write(report, packet.report(), StandardOpenOption.CREATE_NEW);
        }
        System.out.println("opportunities=" + COUNT + " reportSha256=" + sha(packet.report())
                + " predictionsSha256=" + sha(packet.predictions()));
    }
}
