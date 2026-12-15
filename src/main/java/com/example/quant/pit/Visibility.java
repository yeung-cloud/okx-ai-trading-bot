package com.example.quant.pit;

import com.example.quant.realtime.event.MarketEvent;
import java.time.Instant;

public final class Visibility {
    private Visibility() {}

    public static boolean visibleBefore(Instant visibleAt, Instant asOf) {
        return visibleAt.isBefore(asOf);
    }

    public static Instant availableAt(MarketEvent event) {
        Instant received = event.receivedAt();
        return received != null && received.isAfter(event.eventTime()) ? received : event.eventTime();
    }
}
