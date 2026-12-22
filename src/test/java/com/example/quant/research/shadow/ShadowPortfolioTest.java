package com.example.quant.research.shadow;
import static org.assertj.core.api.Assertions.assertThat;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import com.example.quant.research.shadow.ShadowPortfolio.Sample;
class ShadowPortfolioTest {
    private final Instant start = Instant.parse("2025-01-01T00:00:00Z");
    @Test void exactCrossSectionAndNoHindsightOrDoubleCounting() {
        var data = new ArrayList<Sample>();
        for (int i=1; i<=25; i++) {
            Instant at=start.plusSeconds(1800*i);
            data.add(new Sample("BTC-USDT-SWAP","LONG",at,(double)i));
            data.add(new Sample("BTC-USDT-SWAP","LONG",at,(double)i));
            data.add(new Sample("ETH-USDT-SWAP","SHORT",at,3.0*i));
        }
        var asOf=start.plusSeconds(1800*26);
        var result=ShadowPortfolio.calculate(data,asOf);
        assertThat(result.pairedSamples()).isEqualTo(25);
        assertThat(result.btcEthCorrelation()).isCloseTo(1.0,org.assertj.core.data.Offset.offset(1e-9));
        assertThat(result.positions()).isEqualTo(2);
        assertThat(result.hhi()).isEqualTo(0.5);
        assertThat(result.netPct()).isZero();
        assertThat(result.grossPct()).isEqualTo(100.0);
        assertThat(result.var95Bps()).isEqualTo(24.0);
        assertThat(result.es95Bps()).isEqualTo(24.5);
        assertThat(result.drawdownBps()).isGreaterThan(300.0);
        var late=new Sample("BTC-USDT-SWAP","SHORT",asOf.plusSeconds(1),2000.);
        data.add(late);
        assertThat(ShadowPortfolio.calculate(data,asOf)).isEqualTo(result);
    }
    @Test void overlappingLabelsConstituteOneObservationNotTenIndependentPairs() {
        var points = new java.util.ArrayList<Sample>();
        for (int i=0;i<10;i++) {
            points.add(new Sample("BTC-USDT-SWAP","LONG",start.plusSeconds(i*60),i*1.0));
            points.add(new Sample("ETH-USDT-SWAP","SHORT",start.plusSeconds(i*60),i*2.0));
        }
        var result = ShadowPortfolio.calculate(points,start.plusSeconds(3000));
        assertThat(result.pairedSamples()).isOne();
        assertThat(result.returnWindows()).isOne();
        assertThat(result.btcEthCorrelation()).isNull();
    }

    @Test void unmatchedWindowsNeverCreateCorrelationAndNoSyntheticRisk() {
        var r=ShadowPortfolio.calculate(List.of(new Sample("BTC-USDT-SWAP","SHORT",start,1.),
                new Sample("ETH-USDT-SWAP","SHORT",start.plusSeconds(60),1.)),start.plusSeconds(2000));
        assertThat(r.btcEthCorrelation()).isNull();
        assertThat(r.var95Bps()).isNull();
        assertThat(r.stressUpBps()).isEqualTo(-500.);
        assertThat(ShadowPortfolio.calculate(List.of(),start).hhi()).isNull();
    }
}
