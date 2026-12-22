package com.example.quant.research.shadow.math;

import com.example.quant.research.shadow.math.EdgeEngine.Book;
import com.example.quant.research.shadow.math.EdgeEngine.Costs;
import com.example.quant.research.shadow.math.EdgeEngine.Level;
import com.example.quant.research.shadow.math.ProbabilityEngine.Condition;
import com.example.quant.research.shadow.math.ProbabilityEngine.Observation;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.assertThat;

/** Synthetic long stream, deliberately no time threshold on shared build workers. */
class ShadowMathThroughputTest {
    @Test void manyWindowsRetainBoundedSamplesAndProduceUsableDecisions() {
        var engine = new ProbabilityEngine();
        var edge = new EdgeEngine();
        var condition = new Condition("SYNTH-USDT-SWAP", "TREND", "LONG", "BUY");
        Instant origin = Instant.parse("2020-01-01T00:00:00Z");
        var book = new Book(List.of(new Level(9999, 2), new Level(9997, 3)),
                List.of(new Level(10001, 3), new Level(10002, 4)));
        var costs = new Costs(2d, 1d, 0d, null);
        int count = 16_384;
        long start = 0;
        int accepted = 0, ready = 0, executions = 0;
        for (int i=-2048; i<count; i++) {
            if (i==0) start = System.nanoTime();
            Instant at = origin.plusSeconds(60L*i);
            Instant receipt = at.plusSeconds(1800);
            boolean trained = engine.observe(new Observation(condition,at,receipt,i%3==0 ? -25 : 50));
            var forecast = engine.forecast(condition,receipt.plusNanos(1));
            if (i>=0 && trained) accepted++;
            if (i>=0 && forecast.available() && forecast.samples()==512) ready++;
            if (i%8==0 && edge.evaluate(forecast,book,10_000,5,costs).available() && i>=0) executions++;
        }
        long elapsed = System.nanoTime() - start;
        assertThat(accepted).isEqualTo(count);
        assertThat(ready).isEqualTo(count);
        assertThat(executions).isEqualTo(count/8);
        System.out.printf("Synthetic shadow math: observations=%d forecasts=%d edgeEvaluations=%d elapsedMs=%d%n",
                accepted,ready,executions,elapsed/1_000_000);
    }
}
