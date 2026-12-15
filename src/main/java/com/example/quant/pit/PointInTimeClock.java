package com.example.quant.pit;

import java.time.Instant;

/** 只向决策方暴露读时钟能力，固定时钟可传入 clock::instant。 */
@FunctionalInterface
public interface PointInTimeClock {
    Instant now();
}
