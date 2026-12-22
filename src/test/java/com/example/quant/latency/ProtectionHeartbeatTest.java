package com.example.quant.latency;

import com.example.quant.account.OkxAccountBoundEvent;
import com.example.quant.account.OkxAccountUnboundEvent;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class ProtectionHeartbeatTest {
    private final AtomicLong clock = new AtomicLong();
    private final ProtectionHeartbeat heartbeats = new ProtectionHeartbeat(30,clock::get);

    @Test void everyOpenTradeAndTheOrdinaryRecoveryLaneMustBeCurrent() {
        var both = List.of(3L,4L);
        assertThat(heartbeats.status("a","DEMO",both,true)).isEqualTo("UNKNOWN");
        heartbeats.fixed("a","DEMO",3L);
        heartbeats.fixed("a","DEMO",4L);
        heartbeats.ordinary("b","DEMO");
        heartbeats.ordinary("a","LIVE");
        assertThat(heartbeats.status("a","DEMO",both,true)).isEqualTo("UNKNOWN");
        assertThat(heartbeats.status("a","DEMO",both,false)).isEqualTo("ACTIVE");
        assertThat(heartbeats.status("a","DEMO",List.of(7L),false)).isEqualTo("UNKNOWN");
        heartbeats.ordinary("a","DEMO");
        assertThat(heartbeats.status("a","DEMO",both,true)).isEqualTo("ACTIVE");
        clock.addAndGet(TimeUnit.SECONDS.toNanos(11));
        heartbeats.fixed("a","DEMO",3L);
        assertThat(heartbeats.status("a","DEMO",both,true)).isEqualTo("STALE");
        assertThat(heartbeats.status("a","DEMO",List.of(3L),true)).isEqualTo("ACTIVE");
        clock.addAndGet(TimeUnit.SECONDS.toNanos(60));
        assertThat(heartbeats.status("a","DEMO",List.of(),true)).isEqualTo("STALE");
        assertThat(heartbeats.status("a","DEMO",List.of(),false)).isEqualTo("READY");
    }

    @Test void bindingChangesDropOnlyThatOwnersEvidence() {
        heartbeats.fixed("a","DEMO",3L);
        heartbeats.ordinary("a","DEMO");
        heartbeats.fixed("b","DEMO",5L);
        heartbeats.reset(new OkxAccountUnboundEvent("a"));
        assertThat(heartbeats.status("a","DEMO",List.of(3L),true)).isEqualTo("UNKNOWN");
        assertThat(heartbeats.status("b","DEMO",List.of(5L),false)).isEqualTo("ACTIVE");
        heartbeats.ordinary("a","DEMO");
        heartbeats.reset(new OkxAccountBoundEvent("a"));
        assertThat(heartbeats.status("a","DEMO",List.of(),true)).isEqualTo("UNKNOWN");
    }
}
