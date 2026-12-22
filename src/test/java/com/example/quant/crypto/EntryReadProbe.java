package com.example.quant.crypto;

import java.time.Duration;

/** Asserts propagation at selected boundaries without sharing a transport or exposing production hooks. */
public final class EntryReadProbe {
    private EntryReadProbe() {}

    public static Duration remaining() {
        if (!OkxEntryRead.limited("/api/v5/account/balance", "GET")) return null;
        if (OkxEntryRead.limited("/api/v5/trade/order", "POST")) throw new AssertionError("post restricted");
        if (OkxEntryRead.limited("/api/v5/public/time", "GET")) throw new AssertionError("server clock restricted");
        return Duration.ofNanos(OkxEntryRead.nanos());
    }
}
