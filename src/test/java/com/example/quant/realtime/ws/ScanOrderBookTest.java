package com.example.quant.realtime.ws;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.Random;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.assertj.core.api.Assertions.*;

class ScanOrderBookTest {
    static final ObjectMapper JSON = new ObjectMapper();
    static final Instant NOW = Instant.parse("2026-12-22T07:01:02Z");
    static final String SYMBOL = "ETH-USDT-SWAP";

    static ObjectNode row(long previous,long sequence,Instant at) {
        var node = JSON.createObjectNode().put("prevSeqId",previous).put("seqId",sequence)
                .put("ts",Long.toString(at.toEpochMilli())).put("checksum",0);
        node.putArray("asks");
        node.putArray("bids");
        return node;
    }

    static void change(ObjectNode node,String side,int cents,int quantity) {
        ((ArrayNode) node.get(side)).addArray().add(BigDecimal.valueOf(cents,2).toPlainString())
                .add(Integer.toString(quantity)).add("0").add("1");
    }

    static ObjectNode snapshot(int n,long sequence,Instant at) {
        var node = row(-1,sequence,at);
        for (int i=1;i<=n;i++) {
            change(node,"bids",10000-i,i);
            change(node,"asks",10000+i,i);
        }
        return node;
    }

    @Test void stampedMarketDataIsPublicBoundToVenueAndExpiresAgainstBothClocks() {
        var ladder = new ScanOrderBook(SYMBOL, NOW, "DEMO", () -> NOW.plusMillis(25));
        assertThat(ladder.metadata()).isNull();
        assertThat(ladder.apply("snapshot",snapshot(50,724,NOW),NOW.plusMillis(20))).isTrue();
        var data = ladder.metadata();
        assertThat(data.source()).isEqualTo("WS/books");
        assertThat(data.exchange()).isEqualTo("OKX");
        assertThat(data.account()).isEqualTo("PUBLIC");
        assertThat(data.symbol()).isEqualTo(SYMBOL);
        assertThat(data.environment()).isEqualTo("DEMO");
        assertThat(data.version()).isEqualTo(724);
        assertThat(data.observedAt()).isEqualTo(NOW);
        assertThat(data.receivedAt()).isEqualTo(NOW.plusMillis(20));
        assertThat(data.updatedAt()).isEqualTo(NOW.plusMillis(25));
        assertThat(data.validUntil()).isEqualTo(NOW.plusMillis(250));
        assertThat(data.freshAt(NOW.plusMillis(24))).isFalse();
        assertThat(ladder.quote(NOW.plusMillis(24))).isNull();
        assertThat(data.freshAt(NOW.plusMillis(250))).isTrue();
        assertThat(data.freshAt(NOW.plusMillis(251))).isFalse();
        assertThat(ladder.apply("update",row(724,724,NOW.plusMillis(200)),NOW.plusMillis(210))).isTrue();
        assertThat(ladder.metadata()).isEqualTo(data);
        assertThat(ladder.apply("update",row(725,726,NOW.plusMillis(213)),NOW.plusMillis(215))).isFalse();
        assertThat(ladder.metadata()).isNull();
    }

    @Test void forwardedFutureObservationCannotExtendExpiry() {
        var ladder = new ScanOrderBook(SYMBOL, NOW, "LIVE", () -> NOW.plusMillis(1));
        assertThat(ladder.apply("snapshot",snapshot(50,9,NOW.plusMillis(10)),NOW)).isTrue();
        assertThat(ladder.metadata().validUntil()).isEqualTo(NOW.plusMillis(250));
        assertThat(ladder.quote(NOW.plusMillis(9))).isNull();
        assertThat(ladder.quote(NOW.plusMillis(10))).isNotNull();
        assertThat(ladder.quote(NOW.plusMillis(251))).isNull();
    }

    @Test void oneCompleteSnapshotAndEveryDeltaProduceExactlyFiftyImmutableLevels() {
        var ladder = new ScanOrderBook(SYMBOL, NOW, "DEMO", () -> NOW);
        assertThat(ladder.apply("snapshot",snapshot(400,7,NOW),NOW)).isTrue();
        var a = ladder.quote(NOW);
        assertThat(a.bids()).hasSize(50);
        assertThat(a.asks()).hasSize(50);
        assertThat(ladder.quote(NOW.plusMillis(250))).isSameAs(a);
        assertThat(ladder.quote(NOW.plusMillis(251))).isNull();
        assertThat(ladder.quote(NOW.minusMillis(1))).isNull();
        assertThatThrownBy(() -> a.bids().clear()).isInstanceOf(UnsupportedOperationException.class);
        var delta = row(7,13,NOW.plusMillis(100));
        change(delta,"asks",10001,0);
        change(delta,"asks",10002,721);
        change(delta,"bids",9999,0);
        change(delta,"bids",9998,21);
        assertThat(ladder.apply("update",delta,NOW.plusMillis(102))).isTrue();
        var b = ladder.quote(NOW.plusMillis(102));
        assertThat(b).isNotSameAs(a);
        assertThat(a.asks().get(0).size()).isEqualByComparingTo("1");
        assertThat(b.asks().get(0).size()).isEqualByComparingTo("721");
        assertThat(b.bids().get(0).size()).isEqualByComparingTo("21");
        assertThat(b.bids().get(49).price()).isEqualByComparingTo("99.49");
        assertThat(b.asks().get(49).price()).isEqualByComparingTo("100.51");
        assertThat(b.receivedAt()).isEqualTo(NOW.plusMillis(102));
        assertThat(b.eventTime()).isEqualTo(NOW.plusMillis(100));
    }

    @ParameterizedTest
    @ValueSource(strings={"gap","older","duplicateLevel","badTime","missing","negative","crossed","reset","badSide",
            "duplicateChange","badShape","zeroPrice","decimalBomb","fractionalSequence","malformed","notUpdate"})
    void invalidSequenceOrDataInvalidatesTheWholeLadderUntilANewSnapshot(String error) {
        var ladder = new ScanOrderBook(SYMBOL, NOW, "DEMO", () -> NOW);
        assertThat(ladder.apply("snapshot",snapshot(100,20,NOW),NOW)).isTrue();
        var delta = row(20,21,NOW.plusMillis(1));
        change(delta,"asks",10001,12);
        switch (error) {
            case "gap" -> delta.put("prevSeqId",19);
            case "older" -> delta.put("ts",Long.toString(NOW.minusMillis(1).toEpochMilli()));
            case "duplicateLevel" -> change(delta,"asks",10001,23);
            case "badTime" -> delta.put("ts","-2");
            case "missing" -> delta.remove("prevSeqId");
            case "negative" -> change(delta,"bids",9999,-1);
            case "crossed" -> change(delta,"bids",10001,2);
            case "reset" -> delta.put("seqId",3);
            case "badSide" -> delta.putNull("bids");
            case "duplicateChange" -> delta.put("seqId",20);
            case "badShape" -> ((ArrayNode)delta.get("asks")).addArray().add("113");
            case "zeroPrice" -> change(delta,"bids",0,12);
            case "decimalBomb" -> ((ArrayNode)delta.get("asks").get(0)).set(0,JSON.getNodeFactory().textNode("1E+9999999"));
            case "fractionalSequence" -> delta.put("seqId",22.2);
            case "malformed" -> delta.put("seqId","00021oops");
        }
        assertThat(ladder.apply(error.equals("notUpdate") ? "patch":"update",delta,NOW.plusMillis(2))).isFalse();
        assertThat(ladder.quote(NOW.plusMillis(2))).isNull();
        assertThat(ladder.apply("update",row(21,22,NOW),NOW.plusMillis(3))).isFalse();
        assertThat(ladder.apply("snapshot",snapshot(50,3,NOW.plusMillis(5)),NOW.plusMillis(6))).isTrue();
        assertThat(ladder.quote(NOW.plusMillis(6))).isNotNull();
    }

    @Test void snapshotsRejectMissingOrDuplicateLevelsAndNeverFillSparseBooksWithEstimates() {
        var ladder = new ScanOrderBook(SYMBOL, NOW, "DEMO", () -> NOW);
        assertThat(ladder.apply("snapshot",snapshot(49,5,NOW),NOW)).isTrue();
        assertThat(ladder.quote(NOW)).isNull();
        var repeated = snapshot(50,7,NOW);
        change(repeated,"bids",9999,1000);
        assertThat(ladder.apply("snapshot",repeated,NOW)).isFalse();
        assertThat(ladder.apply("snapshot",snapshot(401,7,NOW),NOW)).isFalse();
        assertThat(ladder.apply("snapshot",snapshot(50,7,NOW).put("prevSeqId",6),NOW)).isFalse();
        assertThat(ladder.quote(NOW)).isNull();
    }

    @Test void heartbeatDoesNotRefreshTheUnderlyingPriceOrExtendItsLifetime() {
        var ladder = new ScanOrderBook(SYMBOL, NOW, "DEMO", () -> NOW);
        assertThat(ladder.apply("snapshot",snapshot(75,5,NOW),NOW)).isTrue();
        var original = ladder.quote(NOW);
        assertThat(ladder.apply("update",row(5,5,NOW.plusMillis(190)),NOW.plusMillis(190))).isTrue();
        assertThat(ladder.quote(NOW.plusMillis(198))).isSameAs(original);
        assertThat(ladder.quote(NOW.plusMillis(251))).isNull();
        assertThat(ladder.apply("update",row(5,6,NOW.plusMillis(400)),NOW.plusMillis(400))).isTrue();
        assertThat(ladder.quote(NOW.plusMillis(400))).isNull();
    }

    @Test void randomizedUpdatesMatchAnIndependentFullSortWithoutReplayingAStaleTail() {
        var ladder = new ScanOrderBook(SYMBOL, NOW, "DEMO", () -> NOW);
        var random = new Random(734);
        assertThat(ladder.apply("snapshot",snapshot(400,0,NOW),NOW)).isTrue();
        int[] expected = new int[400];
        for (int i=0;i<400;i++) expected[i]=i+1;
        for (int i=1;i<=1200;i++) {
            int index = random.nextInt(400);
            int size = random.nextInt(6);
            expected[index] = size;
            var now = NOW.plusMillis(100*i);
            var d = row(i-1,i,now);
            change(d,"asks",10001+index,size);
            assertThat(ladder.apply("update",d,now)).isTrue();
            var book = ladder.quote(now);
            int rank = 0;
            for (int k=0;k<400 && rank<50;k++) {
                if (expected[k] == 0) continue;
                var level = book.asks().get(rank++);
                if (level.price().compareTo(BigDecimal.valueOf(10001+k,2))!=0
                        || level.size().compareTo(BigDecimal.valueOf(expected[k]))!=0)
                    fail("mismatch at step "+i+" rank "+rank);
            }
            assertThat(rank).isEqualTo(50);
        }
    }
}
