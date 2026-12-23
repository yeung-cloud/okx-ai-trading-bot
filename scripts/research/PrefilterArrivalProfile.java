package com.example.quant.agent.market;

import com.example.quant.agent.scan.ScanContext;
import com.example.quant.agent.scan.ScanRunStatus;
import com.example.quant.config.AgentProperties;
import com.example.quant.crypto.filter.FilterContext;
import com.example.quant.crypto.filter.FilterFunnel;
import com.example.quant.crypto.filter.FilterOutcome;
import com.example.quant.crypto.filter.OrderBookPrefilter;
import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.IntStream;

/**
 * Replay only the measured public availability bits, with deterministic books and simulated REST.
 * Every trial starts with the same empty request window. No sockets, credentials or private state.
 */
public final class PrefilterArrivalProfile {
    private record Sample(long at, long mask) {}
    private static final int SIZE=40;
    private static final long SECOND=1_000_000_000L;
    private static final long DELAY_MS=180;

    private static class Observations extends OrderBookLiquidityService {
        final List<Sample> tape;
        final AtomicInteger calls=new AtomicInteger();
        final AtomicInteger active=new AtomicInteger();
        final AtomicInteger peak=new AtomicInteger();
        long start;
        long offset;

        Observations(List<Sample> tape) {
            super(null,new AgentProperties(),null);
            this.tape=tape;
        }

        private static int id(String s) {
            return Integer.parseInt(s.substring(1,s.indexOf('-')));
        }

        private static OrderBookLiquiditySnapshot quote(String id) {
            boolean pass=id(id)%4!=0;
            return new OrderBookLiquiditySnapshot(id,BigDecimal.TEN,BigDecimal.TEN,BigDecimal.TEN,BigDecimal.ONE,
                    BigDecimal.TEN,BigDecimal.TEN,BigDecimal.ZERO,pass,pass?null:"LOW_DEPTH",Instant.EPOCH);
        }

        @Override public OrderBookLiquiditySnapshot prefilter(String id) {
            long at=offset+(System.nanoTime()-start);
            int l=0,r=tape.size();
            while (l<r) {
                int mid=(l+r)>>>1;
                if (tape.get(mid).at()<=at) l=mid+1;
                else r=mid;
            }
            if (l==0 || at>tape.get(tape.size()-1).at()) throw new AssertionError("sample outside tape");
            return (tape.get(l-1).mask() & 1L<<id(id))!=0 ? quote(id) : null;
        }

        @Override public OrderBookLiquiditySnapshot snapshot(String id,Duration ignored) {
            calls.incrementAndGet();
            peak.accumulateAndGet(active.incrementAndGet(),Math::max);
            try {
                Thread.sleep(DELAY_MS);
                return quote(id);
            } catch (InterruptedException stopped) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException("interrupted",stopped);
            } finally { active.decrementAndGet(); }
        }
    }

    private static List<Sample> load(Path log) throws Exception {
        var times = new ArrayList<Sample>();
        int checks=0;
        boolean ok=false;
        if (!Files.isRegularFile(log) || Files.size(log)>64L*1024*1024)
            throw new IllegalArgumentException("expected a local public scan log");
        for (String row:Files.readAllLines(log)) {
            if (row.startsWith("SWEEP ")) {
                String[] cols=row.split(" ");
                if (ok || cols.length!=6) throw new IllegalArgumentException("unexpected scan");
                int n=Integer.parseInt(cols[1]);
                long duration=Long.parseLong(cols[3]);
                long start=Long.parseLong(cols[4]);
                long mask=Long.parseLong(cols[5]);
                if (n!=times.size() || Long.bitCount(mask)!=Integer.parseInt(cols[2])
                        || mask>>>SIZE!=0 || duration<=0 || start<0 || duration>Long.MAX_VALUE-start
                        || n>0 && start<times.get(n-1).at())
                    throw new IllegalArgumentException("invalid observations");
                // The mask is only fully known once the last symbol has been checked.
                times.add(new Sample(start+duration,mask));
                checks+=Long.bitCount(mask);
            } else if (row.startsWith("PUBLIC_SCAN ")) {
                String[] cols=row.split(" ");
                if (ok || cols.length!=4 || times.isEmpty() || Integer.parseInt(cols[1])!=times.size()
                        || Long.parseLong(cols[2])<times.get(times.size()-1).at() || !"0".equals(cols[3]))
                    throw new IllegalArgumentException("invalid scan completion");
                ok=true;
            }
        }
        if (!ok || checks==0 || times.get(0).at()>8*SECOND
                || times.get(times.size()-1).at()<=8*SECOND+31*3_500_000_000L)
            throw new IllegalArgumentException("incomplete measurements");
        return List.copyOf(times);
    }

    public static void main(String[] args) throws Exception {
        if (args.length!=1) throw new IllegalArgumentException("supply a completed --public-scan log");
        var tape=load(Path.of(args[0]));
        var input=IntStream.range(0,SIZE).mapToObj(i -> new FilterContext("A"+i+"-USDT-SWAP",
                "A"+i,BigDecimal.TEN,BigDecimal.TEN,null,null,null,null,null)).toList();
        var passed=input.stream().filter(v -> Observations.quote(v.instId()).tradable()).toList();
        var denied=input.stream().filter(v -> !Observations.quote(v.instId()).tradable()).toList();
        for (int trial=-2;trial<32;trial++) {
            var market=new Observations(tape);
            var gate=new OrderBookPrefilter(market);
            var ctx=ScanContext.unbounded("ISOLATED");
            var candidates=new FilterOutcome(input,List.of(),new FilterFunnel());
            market.offset=8*SECOND + Math.max(0,trial)*3_500_000_000L;
            market.start=System.nanoTime();
            var result=gate.apply(candidates,ctx);
            long elapsed=System.nanoTime()-market.start;
            if (!result.passed().equals(passed) || !result.rejected().stream()
                    .map(FilterOutcome.RejectedCandidate::context).toList().equals(denied)
                    || result.books().size()!=SIZE || input.stream().anyMatch(v ->
                            !Observations.quote(v.instId()).equals(result.books().get(v.instId())))
                    || ctx.status()!=ScanRunStatus.COMPLETED || market.peak.get()>4 || market.active.get()!=0)
                throw new AssertionError("scan parity failed "+trial);
            System.out.println("SIMULATED_WAIT "+trial+" "+market.offset+" "+market.calls+" "+market.peak+" "
                    +result.passed().size()+" "+result.rejected().size()+" "+elapsed);
        }
    }
}
