package com.example.quant.research.shadow.flow;

import com.example.quant.crypto.scout.MarketScout;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

import static com.example.quant.research.shadow.flow.FlowWindowTest.*;
import static org.assertj.core.api.Assertions.*;

class FlowFeedTest {
    static final String ETH = "ETH-USDT-SWAP";
    static final ObjectMapper JSON = new ObjectMapper();
    static MarketScout.Signal signal(String symbol, String stage, Integer rank) {
        return new MarketScout.Signal(symbol, stage, List.of(), null, "", List.of(), Map.of(),
                null, null, null, rank, null, null, null);
    }

    static MarketScout.Frame frame(String venue, Instant now, int others) {
        var rows = new ArrayList<MarketScout.Signal>();
        rows.add(signal(BTC, "REJECTED", null));
        rows.add(signal(ETH, "MISSING", null));
        rows.add(signal("BTC-USD-SWAP", "CANDIDATE", 1));
        rows.add(signal("BTC-USDT", "CANDIDATE", 2));
        for (int i = 0; i < others; i++)
            rows.add(signal("ALT" + i + "-USDT-SWAP", i < 10 ? "CANDIDATE" : "ROTATING", i + 1));
        return new MarketScout.Frame("scan", venue, now, "COMPLETED", "v1", rows);
    }

    @Test void eligibleUSDTPerpetualsRotateWithoutStarvingTheTailOrUsingFutureAndForeignFrames() {
        var catalog = new FlowCatalog("DEMO");
        assertThat(catalog.update(frame("LIVE", T, 100), T).symbols()).isEmpty();
        assertThat(catalog.update(frame("DEMO", T.plusSeconds(1), 100), T).symbols()).isEmpty();
        var ready = catalog.update(frame("DEMO", T, 100), T);
        assertThat(ready.symbols()).hasSize(102).doesNotContain("BTC-USD-SWAP", "BTC-USDT");
        assertThat(ready.active()).hasSize(24).contains(BTC, ETH, "ALT0-USDT-SWAP", "ALT5-USDT-SWAP");
        assertThat(catalog.update(frame("DEMO", T, 100), T.plusSeconds(55)).active()).isEqualTo(ready.active());
        var coverage = new HashSet<>(ready.active());
        for (int i = 1; i <= 6; i++) {
            var stamp = T.plusSeconds(i * 60);
            var batch = catalog.update(frame("DEMO", stamp, 100), stamp);
            assertThat(batch.active()).hasSize(24).contains(BTC, ETH, "ALT0-USDT-SWAP", "ALT5-USDT-SWAP");
            coverage.addAll(batch.active());
        }
        assertThat(coverage).containsExactlyInAnyOrderElementsOf(ready.symbols());
        var stale = catalog.update(null, T.plusSeconds(1000));
        assertThat(stale.status()).isEqualTo("STALE");
        assertThat(stale.active()).isEmpty();
    }

    @Test void parseContractCountsNotCurrencyAndUseCurrentFundingSettlement() throws Exception {
        var history = new ArrayList<FlowSnapshot>();
        var window = new FlowWindow(BTC, "DEMO", T, history::add);
        for (int s = 0; s <= 5; s++) {
            var observed = T.plusSeconds(s).plusMillis(50);
            var received = observed.plusMillis(3);
            FlowFeed.push(window, BTC, "books5", JSON.readTree(book(s, observed, 12 + s)), received);
            FlowFeed.push(window, BTC, "trades", JSON.readTree(trade(s, observed, s % 2 == 0 ? "sell" : "buy", 5)), received);
            FlowFeed.push(window, BTC, "open-interest", JSON.readTree("""
                    {"instType":"SWAP","instId":"BTC-USDT-SWAP","oi":"123.5","oiCcy":"5123","oiUsd":"900","ts":"%s"}
                    """.formatted(observed.toEpochMilli())), received);
            FlowFeed.push(window, BTC, "funding-rate", JSON.readTree("""
                    {"instType":"SWAP","instId":"BTC-USDT-SWAP","fundingRate":"-0.0003","nextFundingRate":"0.005",
                     "ts":"%s","fundingTime":"%s","nextFundingTime":"%s"}
                    """.formatted(observed.toEpochMilli(), T.plusSeconds(90).toEpochMilli(), T.plusSeconds(4000).toEpochMilli())), received);
        }
        window.advance(T.plusSeconds(6));
        var s = history.get(history.size() - 1);
        assertThat(s.nextFundingAt()).isEqualTo(T.plusSeconds(90));
        assertThat(s.fundingRate()).isEqualTo(-0.0003);
        assertThat(s.openInterest()).isEqualTo(123.5);
        assertThat(s.cvd()).isEqualTo(5.0);
        assertThat(s.ofi()).isEqualTo(5.0);
        assertThat(s.bids().get(0).size()).isEqualTo(17.0);
        assertThat(s.tradeSamples()).isEqualTo(5);
    }

    @Test void mismatchedInstrumentMalformedValuesAndPartialBooksNeverBecomeGoodEvidence() throws Exception {
        var history = new ArrayList<FlowSnapshot>();
        var flow = new FlowWindow(BTC, "DEMO", T, history::add);
        FlowFeed.push(flow, BTC, "open-interest", JSON.readTree("""
                {"instId":"ETH-USDT-SWAP","oi":"123.5","ts":"%s"}
                """.formatted(T.toEpochMilli())), T);
        FlowFeed.push(flow, BTC, "funding-rate", JSON.readTree("""
                {"instId":"BTC-USDT-SWAP","fundingRate":"NaN","ts":"%s","fundingTime":"%s"}
                """.formatted(T.toEpochMilli(), T.plusSeconds(90).toEpochMilli())), T);
        flow.advance(T.plusSeconds(1));
        assertThat(history.get(0).quality()).containsEntry("open-interest", "INVALID").containsEntry("funding-rate", "INVALID");
        FlowFeed.push(flow, BTC, "trades", JSON.readTree(trade(2, T.plusSeconds(1), "unknown", 3)), T.plusSeconds(1));
        assertThat(history.get(history.size() - 1).status()).isEqualTo("INVALID");
        FlowFeed.push(flow, BTC, "books5", JSON.readTree("""
                {"ts":"%s","bids":[["101","2"]],"asks":[["102","3"]]}
                """.formatted(T.plusSeconds(2).toEpochMilli())), T.plusSeconds(2));
        assertThat(history.get(history.size() - 1).status()).isEqualTo("TRUNCATED");
    }

    @Test void malformedVenueDepthIsNotTheMissingBookScenario() throws Exception {
        for (int count : List.of(0,4)) {
            var history = new ArrayList<FlowSnapshot>();
            var window = new FlowWindow(BTC,"DEMO",T,history::add);
            var input = JSON.readTree(book(4,T,2));
            var asks = (com.fasterxml.jackson.databind.node.ArrayNode)input.path("asks");
            while (asks.size()>count) asks.remove(asks.size()-1);
            FlowFeed.push(window,BTC,"books5",input,T);
            var snapshot=history.get(history.size()-1);
            assertThat(snapshot.quality().get("books5")).isIn("TRUNCATED","INVALID");
            var in = new com.example.quant.research.shadow.ShadowAnalysis.Input(
                    1,"d",BTC,"PREPARED","LONG","TREND",T,100,snapshot);
            var p=com.example.quant.research.shadow.ShadowAnalysis.predict(
                    com.example.quant.research.shadow.ShadowAnalysis.model(),in,T);
            var row=com.example.quant.research.shadow.ShadowAnalysis.row(in,p,null,List.of(
                    new com.example.quant.research.shadow.ShadowAnalysis.Label(30,"AVAILABLE",T.plusSeconds(1800),80.)));
            assertThat(p.edge().source()).isEqualTo("NONE");
            assertThat(row.comparisons().get(1).programBps()).isNull();
            assertThat(row.comparisons().get(1).mathBps()).isNull();
        }
    }

    static String book(int sequence, Instant time, int size) {
        return """
               {"ts":"%s","seqId":%s,"bids":[["100","%s","0","3"],["99","5"],["98","8"],["97","3"],["96","3"]],
                "asks":[["101","3"],["102","1"],["103","9"],["104","8"],["105","3"]]}
               """.formatted(time.toEpochMilli(), sequence, size);
    }

    @Test void nonDecimalContractsAndInvalidTradeIdentifiersAreNotPrints() throws Exception {
        for (String row : List.of(
                trade(2, T, "buy", 5).replace("\"5\"", "\"0x1.0p2\""),
                trade(2, T, "buy", 5).replace("\"2\"", "true"))) {
            var history = new ArrayList<FlowSnapshot>();
            var window = new FlowWindow(BTC, "DEMO", T, history::add);
            FlowFeed.push(window, BTC, "trades", JSON.readTree(row), T);
            window.advance(T.plusSeconds(1));
            assertThat(history.get(history.size() - 1).status()).isEqualTo("INVALID");
            assertThat(history.get(history.size() - 1).tradeSamples()).isZero();
        }
    }

    static String trade(int id, Instant time, String side, int size) {
        return """
                {"instId":"BTC-USDT-SWAP","tradeId":"%s","ts":"%s","side":"%s","px":"100.2","sz":"%s","count":"6"}
                """.formatted(id, time.toEpochMilli(), side, size);
    }
}
