package com.example.quant.research.shadow.offline;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;

import static com.example.quant.research.shadow.offline.ShadowReplay.*;
import static org.junit.jupiter.api.Assertions.*;

class ShadowReplayTest {
    private static final Instant START = Instant.parse("2022-01-01T00:00:00Z");
    private static final ObjectMapper JSON = new ObjectMapper();

    private static ObjectNode row(int minute) {
        var node = JSON.createObjectNode();
        node.put("entryMs", START.plusSeconds(60L * minute).toEpochMilli())
                .put("period", "training").put("symbol", "BTC-USDT-SWAP").put("regime", "trend")
                .put("baseline", "long").put("eligible", true).put("feeBps", 5).put("slippageBps", 1)
                .put("extremeVolatility", false).put("simultaneousSignal", false).put("lowLiquidityProxy", false);
        node.putObject("features").put("rvol", 2).put("return5Bps", -1);
        return node;
    }

    private static Signal signal(int minute) { return Signal.read(row(minute)); }

    private static Window warmed(double up, double down) {
        var window = new Window(30);
        for (int i = 0; i < 90; i++) {
            Signal s = signal(i * 60);
            window.predict(s);
            window.queue(s, i % 2 == 0 ? up : down);
        }
        return window;
    }

    @Test void eachHorizonUsesOnlyEarlierFullyClosedEndpointMinutes() {
        for (int horizon : new int[]{15, 30, 60}) {
            var window = new Window(horizon);
            var first = signal(0);
            window.predict(first);
            window.queue(first, 70.);
            assertEquals(0, window.predict(signal(horizon)).forecast().samples());
            assertEquals(0, window.predict(signal(horizon + 1)).forecast().samples());
            var seen = window.predict(signal(horizon + 2)).forecast();
            assertEquals(1, seen.samples());
            assertEquals(signal(horizon + 1).at(), seen.trainedThrough());
            assertThrows(IllegalArgumentException.class, () -> window.predict(signal(horizon + 2)));
            assertThrows(IllegalArgumentException.class, () -> window.predict(first));
        }
    }

    @Test void predictionsCannotSeeFutureLedgerFundingOrReturnsAndDoNotInventFlow() {
        var now = row(5400);
        var before = Signal.read(now);
        now.put("funding30Bps", 900).put("return30Bps", -999).putObject("ledger").put("net", 20);
        assertEquals(before, Signal.read(now));
        assertEquals("RVOL_HIGH_DOWN", before.condition().flowBucket());
        now.putNull("features");
        assertEquals("", Signal.read(now).condition().flowBucket());
        var a = warmed(80, -10);
        var b = warmed(80, -10);
        var first = a.predict(before);
        assertEquals(first, b.predict(before));
        assertEquals("MODELED", first.edge().source());
        assertEquals(0., first.edge().longSide().fundingBps());
        assertEquals(12., first.edge().longSide().totalCostBps());
        assertEquals("LONG", first.edge().direction());
        a.queue(before, 1000.);
        b.queue(before, -1000.);
        assertEquals(a.predict(signal(5431)), b.predict(signal(5431)));
        assertNotEquals(a.predict(signal(5432)), b.predict(signal(5432)));
    }

    @Test void protectedDirectionsCannotFlipAndFlatDoesNotCancelOriginalOpportunity() {
        var signal = Signal.read(row(5400).put("regime","transition").put("eligible",false));
        var opposite = warmed(10,-80).predict(signal);
        assertEquals("SHORT", opposite.edge().direction());
        assertEquals("LONG", opposite.retained());
        assertEquals("SHORT", warmed(10,-80).predict(signal(5400)).retained());
        var flat = warmed(5,-5).predict(signal(5400));
        assertEquals("FLAT", flat.edge().direction());
        assertEquals("LONG", flat.retained());
        assertEquals("LONG", new Window(30).predict(signal(0)).retained());
    }

    @Test void costsAreSignedAndStressDoesNotRetrainOrReselectTheDecision() {
        var s = signal(5400);
        var prediction = warmed(10, -80).predict(s);
        var score = score(s, prediction, 40., 3.);
        assertEquals(25., score.known().longBps());
        assertEquals(-49., score.known().shortBps());
        assertEquals(0., score.known().flatBps());
        assertEquals(25., score.known().programBps());
        assertEquals(-49., score.known().mathBps());
        assertEquals(-61., score.known().stressBps());
        assertEquals(-52., score.noSettlement().mathBps());
        assertNull(score(s,prediction,null,3.).known());
        assertNull(score(s,prediction,null,3.).noSettlement());
        var missing = score(s,prediction,40.,null);
        assertNull(missing.known());
        assertEquals(-52.,missing.noSettlement().mathBps());
    }

    @Test void missingFundingRetainsTheOpportunityOnlyInTheExplicitScenario() {
        var s = signal(5400);
        var prediction = warmed(10,-10).predict(s);
        var group = new Group();
        group.add(prediction, score(s,prediction,3.,null));
        group.add(prediction, score(s,prediction,null,null));
        var unavailable = group.finish();
        assertEquals(2, unavailable.get("total").intValue());
        assertEquals(0, unavailable.get("scored").intValue());
        assertEquals(0, unavailable.get("paired").intValue());
        assertTrue(unavailable.get("programMeanBps").isNull());
        assertTrue(unavailable.get("mathMeanBps").isNull());
        assertTrue(unavailable.get("brier").isNull());
        assertEquals(1, unavailable.at("/noSettlementScenario/paired").intValue());
        assertEquals(0, unavailable.at("/noSettlementScenario/mathMeanBps").doubleValue());
    }

    @Test void pairedMeansAndMulticlassCalibrationShareOneDenominatorIncludingFlat() {
        var group = new Group();
        var s = signal(5400);
        var p = warmed(10,-10).predict(s);
        var cold = new Window(30).predict(signal(0));
        group.add(cold, score(signal(0),cold,200.,0.));
        group.add(p, score(s,p,20.,0.));
        group.add(p, score(s,p,0.,0.));
        JsonNode g = group.finish();
        assertEquals(3,g.get("scored").intValue());
        assertEquals(2,g.get("mathScored").intValue());
        assertEquals(2,g.get("paired").intValue());
        assertEquals(-2.,g.get("programMeanBps").doubleValue());
        assertEquals(0.,g.get("mathMeanBps").doubleValue());
        assertEquals(0.,g.get("stressMeanBps").doubleValue());
        assertEquals(1.,g.get("rawBrier").doubleValue(),1e-12);
        assertEquals(1.,g.get("brier").doubleValue(),1e-12);
        assertEquals(0.,g.get("ece").doubleValue(),1e-12);
        assertEquals(0, g.at("/nonFlat/paired").intValue());
        assertTrue(g.at("/nonFlat/mathMeanBps").isNull());
        assertEquals(0, g.at("/sideOnly/changed").intValue());
        JsonNode summary = group.summary();
        assertEquals(0,summary.get("paired").intValue());
        assertEquals(0,summary.get("aiScored").intValue());
        for (String key : new String[]{"programMeanBps","mathMeanBps","aiMeanBps"})
            assertTrue(summary.get(key).isNull());
    }

    @Test void countRetainedFlipsEvenOnEqualOutcomesAndSeparateNonFlatMathPairs() {
        var group = new Group();
        var s = signal(5400);
        var shortMath = warmed(5,-90).predict(s);
        var flat = warmed(5,-5).predict(s);
        group.add(shortMath, score(s,shortMath,0.,0.));
        group.add(shortMath, score(s,shortMath,-30.,0.));
        group.add(flat, score(s,flat,-30.,0.));
        JsonNode g = group.finish();
        assertEquals(3,g.get("paired").intValue());
        assertEquals(1,g.get("flat").intValue());
        assertEquals(2,g.at("/nonFlat/paired").intValue());
        assertEquals(2,g.at("/nonFlat/short").intValue());
        assertEquals(3.,g.at("/nonFlat/mathMeanBps").doubleValue());
        assertEquals(-27.,g.at("/nonFlat/programMeanBps").doubleValue());
        assertEquals(-9.,g.at("/nonFlat/stressMeanBps").doubleValue());
        assertEquals(2,g.at("/sideOnly/changed").intValue());
        assertEquals(1,g.at("/sideOnly/improved").intValue());
        assertEquals(0,g.at("/sideOnly/worsened").intValue());
        assertEquals(20.,g.at("/sideOnly/deltaMeanBps").doubleValue());
    }

    @Test void untrustedInputAndExistingDestinationsAreRejectedWithoutWrites(@TempDir Path tmp) throws Exception {
        Path input = Files.createDirectory(tmp.resolve("input"));
        Path output = tmp.resolve("out");
        Files.writeString(input.resolve("opportunities.jsonl"), "{}\n");
        Files.writeString(input.resolve("manifest.json"), "{}\n");
        Files.writeString(input.resolve("comparison.json"), "{}\n");
        String[] args = {"export",input.toString(),output.toString()};
        assertThrows(IOException.class, () -> ShadowReplay.main(args));
        assertFalse(Files.exists(output));
        Files.createDirectory(output);
        Files.writeString(output.resolve("report.json"), "keep");
        assertThrows(IOException.class, () -> ShadowReplay.main(args));
        assertEquals("keep",Files.readString(output.resolve("report.json")));
    }
}
