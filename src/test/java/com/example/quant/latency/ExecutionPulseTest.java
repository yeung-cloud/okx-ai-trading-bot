package com.example.quant.latency;

import com.example.quant.realtime.event.MarketEvent;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.ArrayList;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.assertThat;

class ExecutionPulseTest {
    @Test void failedDiagnosticObserverCannotLoseMarketEventsOrTurnAnOrderReplyIntoAFailure() {
        var pulse = new ExecutionPulse();
        var seen = new ArrayList<ExecutionPulse.Trigger>();
        pulse.subscribe(seen::add);
        var now = Instant.now();
        pulse.observe(new ExecutionPulse.Observer() {
            @Override public void measure(String name, long nanos) { throw new IllegalStateException(); }
            @Override public void marketTime(Instant at, Instant local) { throw new IllegalStateException(); }
            @Override public void count(String name) { throw new IllegalStateException(); }
            @Override public void queue(String name,int active,int size,int max) { throw new IllegalStateException(); }
            @Override public ExecutionPulse.Window begin(ExecutionPulse.Trigger trigger,String owner,Long agent,
                                                           String symbol,boolean protective) {
                if (!protective) throw new IllegalStateException();
                return () -> { throw new IllegalStateException(); };
            }
        });
        pulse.market(new MarketEvent.TradeEvent("BTC-USDT-SWAP", "43","buy",BigDecimal.ONE,BigDecimal.ONE,now,now));
        pulse.count("api_timeout");
        pulse.measure("api_request",100);
        pulse.queue("single_entry",0,1,32);
        try (var entry = pulse.begin(null,"alice",1L,"BTC-USDT-SWAP",false);
             var holding = pulse.begin(null,"alice",1L,"BTC-USDT-SWAP",true)) {
            pulse.account("alice","BTC-USDT-SWAP","FILL",now,now);
        }
        assertThat(seen).hasSize(2);
        assertThat(pulse.diagnosticFailures()).isEqualTo(6);
        assertThat(pulse.accountVersion("alice")).isOne();
        assertThat(pulse.trusted("BTC-USDT-SWAP")).isTrue();
    }

    @Test void broadcastsEveryTransientMoveAndIsolatesListenerFailuresAndMarkets() throws Exception {
        var pulse = new ExecutionPulse();
        var other = new ExecutionPulse();
        var now = Instant.now();
        var events = new ArrayList<ExecutionPulse.Trigger>();
        pulse.subscribe(ignored -> { throw new IllegalStateException("injected"); });
        try (var sub = pulse.subscribe(events::add)) {
            for (int n : new int[]{100,101,100}) {
                pulse.market(new MarketEvent.TradeEvent("BTC-USDT-SWAP", "i"+n, "buy",
                        BigDecimal.valueOf(n), BigDecimal.ONE, now, now), 99L);
            }
            pulse.account("alice","BTC-USDT-SWAP","FILL",now,now);
            other.account("bob","BTC-USDT-SWAP","FILL",now,now);
        }
        pulse.account("alice","BTC-USDT-SWAP","FILL",now,now);
        assertThat(events).hasSize(4);
        assertThat(events.get(0).receivedNanos()).isEqualTo(99L);
        assertThat(events.get(3).owner()).isEqualTo("alice");
        assertThat(events.get(3).event()).isNull();
        assertThat(pulse.marketVersion("BTC-USDT-SWAP")).isZero();
        pulse.marketTrust("BTC-USDT-SWAP",false,"GAP");
        pulse.marketTrust("BTC-USDT-SWAP",false,"DUPLICATE");
        assertThat(pulse.marketVersion("BTC-USDT-SWAP")).isOne();
        assertThat(pulse.trusted("BTC-USDT-SWAP")).isFalse();
        assertThat(pulse.trusted("ETH-USDT-SWAP")).isTrue();
        assertThat(other.trusted("BTC-USDT-SWAP")).isTrue();
        pulse.marketTrust("BTC-USDT-SWAP",true,"BACKFILLED");
        assertThat(pulse.marketVersion("BTC-USDT-SWAP")).isEqualTo(2);
        assertThat(other.marketVersion("BTC-USDT-SWAP")).isZero();
        assertThat(pulse.trusted("BTC-USDT-SWAP")).isTrue();
    }
}
