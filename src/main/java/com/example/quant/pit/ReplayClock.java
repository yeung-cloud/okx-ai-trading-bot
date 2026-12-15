package com.example.quant.pit;

import java.time.Instant;
import java.util.Objects;

/** 单写者回放时钟。同刻允许多次派发，每轮回放单独创建。 */
public final class ReplayClock implements PointInTimeClock {
    private volatile Instant current;

    public ReplayClock(Instant start) {
        current = Objects.requireNonNull(start);
    }

    public void advanceTo(Instant time) {
        if (time.isBefore(current)) {
            throw new IllegalArgumentException("Replay cannot move backwards");
        }
        current = time;
    }

    @Override
    public Instant now() {
        return current;
    }
}
