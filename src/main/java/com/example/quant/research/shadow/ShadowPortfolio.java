package com.example.quant.research.shadow;

import java.time.Instant;
import java.util.*;

/**
 * A unit-notional research basket, independent of wallet leverage and risk permissions.
 * Historical returns average simultaneous decisions only, using non-overlapping 30 minute windows.
 * No missing asset is silently assumed to have had a zero return.
 */
public final class ShadowPortfolio {
    private ShadowPortfolio() {}
    public record Sample(String symbol,String side,Instant at,Double moveBps) {}
    public record Result(String status, Instant asOf, int positions, Double grossPct, Double netPct, Double hhi,
                         Double btcEthCorrelation, int pairedSamples, Double var95Bps, Double es95Bps,
                         Double drawdownBps, Double stressDownBps, Double stressUpBps,
                         Map<String,Double> weights, int returnWindows) {}

    public static Result calculate(List<Sample> samples,Instant asOf) {
        var timeline = new TreeMap<Instant,Map<String,Sample>>();
        for (var s : samples) {
            if (s == null || s.symbol()==null || !s.symbol().endsWith("-USDT-SWAP") || s.at()==null
                    || s.at().isAfter(asOf) || !("LONG".equals(s.side()) || "SHORT".equals(s.side()))) continue;
            timeline.computeIfAbsent(s.at(),k->new TreeMap<>()).putIfAbsent(s.symbol(),s);
        }
        var latest = new TreeMap<String,Sample>();
        var pairs = new ArrayList<double[]>();
        var losses = new ArrayList<Double>();
        double equity=1,peak=1,drawdown=0;
        Instant next=null, nextPair=null;
        for (var row : timeline.entrySet()) {
            var bucket=row.getValue();
            latest.putAll(bucket);
            if (row.getKey().isAfter(asOf.minusSeconds(1800))
                    || bucket.values().stream().anyMatch(s->s.moveBps()==null || !Double.isFinite(s.moveBps()))) continue;
            var btc=bucket.get("BTC-USDT-SWAP");
            var eth=bucket.get("ETH-USDT-SWAP");
            if (btc!=null && eth!=null && (nextPair==null || !row.getKey().isBefore(nextPair))) {
                pairs.add(new double[]{btc.moveBps(),eth.moveBps()});
                nextPair=row.getKey().plusSeconds(1800);
            }
            if (next!=null && row.getKey().isBefore(next)) continue;
            double move=bucket.values().stream().mapToDouble(s->sign(s)*s.moveBps()).average().orElseThrow();
            losses.add(-move);
            equity *= Math.max(0,1+move/10_000);
            peak=Math.max(equity,peak);
            drawdown=Math.max(drawdown,1-equity/peak);
            next=row.getKey().plusSeconds(1800);
        }
        if (latest.isEmpty()) return new Result("UNAVAILABLE",asOf,0,null,null,null,null,0,null,null,null,null,null,Map.of(),0);
        var weights=new TreeMap<String,Double>();
        latest.forEach((symbol,s)->weights.put(symbol,sign(s)/latest.size()));
        double net=weights.values().stream().mapToDouble(Double::doubleValue).sum();
        Double var=null, es=null;
        if (losses.size()>=20) {
            losses.sort(Comparator.reverseOrder());
            int tail=(losses.size()+19)/20;
            var=Math.max(0,losses.get(tail-1));
            es=Math.max(0,losses.subList(0,tail).stream().mapToDouble(Double::doubleValue).average().orElseThrow());
        }
        Double rho=correlation(pairs);
        return new Result(var==null || rho==null ? "PARTIAL":"OK",asOf,latest.size(),100.,100*net,
                1.0/latest.size(),rho,pairs.size(),var,es,losses.isEmpty()?null:drawdown*10_000,
                -500*net,500*net,Collections.unmodifiableMap(weights),losses.size());
    }
    private static double sign(Sample s) { return "LONG".equals(s.side())?1.0:-1.0; }

    private static Double correlation(List<double[]> pairs) {
        if (pairs.size()<10) return null;
        double a=0,b=0,xx=0,xy=0,yy=0;
        int n=0;
        for (var p:pairs) {
            double x=p[0]-a,y=p[1]-b;
            a+=x/++n;
            b+=y/n;
            xx+=x*(p[0]-a);
            xy+=x*(p[1]-b);
            yy+=y*(p[1]-b);
        }
        return xx<=0 || yy<=0 ? null : Math.max(-1,Math.min(1,xy/Math.sqrt(xx*yy)));
    }
}
