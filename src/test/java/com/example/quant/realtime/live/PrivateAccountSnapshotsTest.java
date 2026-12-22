package com.example.quant.realtime.live;

import com.example.quant.auth.AuthUserContext;
import com.example.quant.config.TradingMode;
import com.example.quant.latency.ExecutionPulse;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

class PrivateAccountSnapshotsTest {
    private static final Instant NOW = Instant.parse("2026-12-22T07:01:00Z");
    private static final String SYMBOL = "BTC-USDT-SWAP";
    private final Clock clock = mock(Clock.class);
    private final ExecutionPulse pulse = new ExecutionPulse();
    private final PrivateAccountSnapshots snapshots = new PrivateAccountSnapshots(pulse);
    private final ArrayList<ExecutionPulse.Trigger> events = new ArrayList<>();

    PrivateAccountSnapshotsTest() {
        when(clock.instant()).thenReturn(NOW);
        pulse.subscribe(events::add);
    }

    private PrivateAccountSnapshots.Snapshot read() {
        return AuthUserContext.callAs("alice", () -> snapshots.snapshot("alice",TradingMode.DEMO).orElseThrow());
    }

    private static JsonNode rows(String content) throws Exception {
        return new ObjectMapper().readTree("[" + content.replace("NOW",String.valueOf(NOW.toEpochMilli())) + "]");
    }

    @Test void replacementWithoutCloseFencesOnlyTheSupersededFeedAndDoesNotInventAnEconomicUpdate() {
        var old = snapshots.begin("alice",TradingMode.DEMO,clock);
        var other = snapshots.begin("bob",TradingMode.DEMO,clock);
        long before = pulse.accountVersion("alice");
        long bob = pulse.accountVersion("bob");
        var replacement = snapshots.begin("alice",TradingMode.DEMO,clock);
        long next = pulse.accountVersion("alice");
        assertThat(next).isGreaterThan(before);
        old.release();
        old.invalidate();
        old.disconnect();
        assertThat(pulse.accountVersion("alice")).isEqualTo(next);
        assertThat(pulse.accountVersion("bob")).isEqualTo(bob);
        assertThat(other.active()).isTrue();
        assertThat(replacement.active()).isTrue();
        assertThat(read().status()).isEqualTo("INITIALIZING");
        assertThat(events).isEmpty();
    }

    @Test void immutableAccountFactsNeverCrossOwnerVenueOrConnectionAndReconciliationCannotClearANewerChange() throws Exception {
        var stream = snapshots.begin("alice", TradingMode.DEMO, clock);
        long initial = stream.version();
        var row = rows("""
                {"instId":"BTC-USDT-SWAP","instType":"SWAP","pos":"2","posSide":"long","mgnMode":"isolated","uTime":"NOW"}
                """);
        stream.receive("positions", row, NOW);
        stream.receive("positions", row, NOW);
        assertThat(events).extracting(ExecutionPulse.Trigger::cause).containsExactly("POSITION");
        assertThat(events.get(0).symbol()).isEqualTo(SYMBOL);
        var before = read();
        assertThat(before.positions()).hasSize(1);
        assertThat(before.source()).isEqualTo("PRIVATE_WS");
        assertThat(before.venue()).isEqualTo("OKX");
        assertThat(before.mode()).isEqualTo(TradingMode.DEMO);
        assertThat(before.reconciliationRequired()).isTrue();
        stream.reconciled(initial,true);
        assertThat(read().reconciliationRequired()).isTrue();
        stream.reconciled(stream.version(),true);
        assertThat(read().status()).isEqualTo("RECONCILED");
        assertThat(snapshots.snapshot("alice",TradingMode.DEMO)).isEmpty();
        AuthUserContext.runAs("bob", () -> assertThat(snapshots.snapshot("alice",TradingMode.DEMO)).isEmpty());
        AuthUserContext.runAs("alice", () -> assertThat(snapshots.snapshot("alice",TradingMode.LIVE)).isEmpty());
        when(clock.instant()).thenReturn(NOW.plusSeconds(90));
        assertThat(read().status()).isEqualTo("STALE");
        assertThat(read().reconciliationRequired()).isTrue();
        var next = snapshots.begin("alice", TradingMode.DEMO, clock);
        stream.receive("positions", row, NOW);
        stream.disconnect();
        assertThat(read().generation()).isGreaterThan(before.generation());
        assertThat(read().positions()).isEmpty();
        assertThat(before.positions()).hasSize(1);
        next.disconnect();
        assertThat(read().status()).isEqualTo("DISCONNECTED");
    }

    @Test void duplicateOlderAndRegressingFillsDoNotReplaceTerminalFactsOrWakeTwice() throws Exception {
        var stream = snapshots.begin("alice",TradingMode.DEMO,clock);
        var order = """
               {"instId":"BTC-USDT-SWAP","ordId":"23","clOrdId":"SS23","side":"buy","posSide":"long",
                "state":"filled","sz":"3","accFillSz":"3","fillSz":"1","tradeId":"49","uTime":"NOW"}
               """;
        stream.receive("orders",rows(order),NOW);
        stream.receive("orders",rows(order),NOW);
        stream.receive("orders",rows(order.replace("NOW",String.valueOf(NOW.minusMillis(1).toEpochMilli()))),NOW);
        assertThat(events).extracting(ExecutionPulse.Trigger::cause).containsExactly("FILL");
        assertThat(events.get(0).owner()).isEqualTo("alice");
        assertThat(events.get(0).exchangeAt()).isEqualTo(NOW);
        var before = read();
        assertThat(before.fills()).hasSize(1);
        stream.receive("orders",rows(order.replace("filled","live").replace("\"accFillSz\":\"3\"","\"accFillSz\":\"0\"")),NOW);
        assertThat(read().orders()).isEqualTo(before.orders());
        assertThat(read().reconciliationRequired()).isTrue();
        assertThat(events).filteredOn(t -> t.cause().equals("FILL")).hasSize(1);
    }

    @Test void aSecondFillHasItsOwnIdentityAndUnchangedAcknowledgementsDoNotInvalidateTheAccount() throws Exception {
        var stream = snapshots.begin("alice",TradingMode.DEMO,clock);
        var one = """
            {"instId":"BTC-USDT-SWAP","ordId":"21","clOrdId":"SS21","side":"buy","posSide":"long",
             "state":"partially_filled","sz":"2","accFillSz":"1","fillSz":"1","tradeId":"7","fillPx":"100","uTime":"NOW"}
            """;
        var two = one.replace("partially_filled","filled").replace("\"accFillSz\":\"1\"","\"accFillSz\":\"2\"")
                .replace("\"tradeId\":\"7\"","\"tradeId\":\"8\"");
        stream.receive("orders",rows(one + "," + two), NOW);
        stream.receive("orders",rows(two.replace("\"tradeId\":\"8\"","\"tradeId\":\"\"")),NOW);
        assertThat(read().fills()).hasSize(2);
        assertThat(events).extracting(ExecutionPulse.Trigger::cause).containsExactly("FILL","FILL");
        assertThat(pulse.accountVersion("alice")).isEqualTo(2);
    }

    @Test void accountBatchSendsOneWakeAndPositionDeltasDoNotEraseOtherSymbols() throws Exception {
        var stream = snapshots.begin("alice", TradingMode.LIVE, clock);
        var balances = rows("""
            {"uTime":"NOW","details":[{"ccy":"USDT","availBal":"10"},{"ccy":"BTC","availBal":"0.5"}]}
            """);
        stream.receive("account", balances,NOW);
        stream.receive("account", balances,NOW);
        stream.receive("account", rows("""
            {"uTime":"NOW","details":[{"ccy":"USDT","availBal":"10.0000"},{"ccy":"BTC","availBal":"0.500"}]}
            """),NOW);
        assertThat(events).extracting(ExecutionPulse.Trigger::cause).containsExactly("BALANCE");
        assertThat(events.get(0).symbol()).isNull();
        for (String symbol : java.util.List.of("BTC","ETH")) {
            stream.receive("positions",rows("""
                 {"instId":"SYMBOL-USDT-SWAP","posSide":"net","pos":"-3","mgnMode":"cross","uTime":"NOW"}
                 """.replace("SYMBOL",symbol)), NOW);
        }
        var s = AuthUserContext.callAs("alice", () -> snapshots.snapshot("alice",TradingMode.LIVE).orElseThrow());
        assertThat(s.positions()).hasSize(2);
        assertThat(s.balances()).hasSize(2);
        assertThat(s.receivedAt()).isEqualTo(NOW);
    }
}
