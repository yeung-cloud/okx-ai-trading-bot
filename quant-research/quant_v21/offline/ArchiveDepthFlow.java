package com.example.quant.research.shadow.flow;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.*;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.time.Instant;
import java.util.*;
import java.util.zip.GZIPInputStream;

/**
 * Offline archive adapter, compiled only inside a temporary replay directory.
 * OKX public L2 archives have no WS seqId or local receipt clock. Use file order
 * and simulated receipt at exchange time. Keep the next snapshot out of the flow window.
 */
public final class ArchiveDepthFlow {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final long WIDTH = 900_000;
    private static final int[] OFFSETS = {0,100,250,500,1000,2000,5000};
    private final String symbol;
    private final long start;
    private final String regime;
    private final FlowWindow flow;
    private final NavigableMap<BigDecimal,BigDecimal> bids = new TreeMap<>(Comparator.reverseOrder());
    private final NavigableMap<BigDecimal,BigDecimal> asks = new TreeMap<>();
    private long bookAt = -1, tradeAt = -1;
    private String lastPrice, lastId;
    private long expectedGapAt = -1;
    private int tapeGaps, gapNotifications, recovering;
    private int updates, prints, maxGap, closed, validBook, validTape, validZ, validNorm, validMulti, alerts;
    private final double[][] reference = new double[900][4];
    private List<Level> previousBids, previousAsks;
    private final List<ObjectNode> samples = new ArrayList<>();
    private final BufferedWriter metrics;

    private ArchiveDepthFlow(String symbol, long start, String regime, BufferedWriter metrics) {
        check(Set.of("BTC-USDT-SWAP","ETH-USDT-SWAP").contains(symbol),"symbol");
        this.symbol = symbol;
        this.start = start;
        this.regime = regime;
        this.metrics = metrics;
        flow = new FlowWindow(symbol,"SIMULATED_ARCHIVE",Instant.ofEpochMilli(start),this::review);
    }

    private static void check(boolean ok, String what) {
        if (!ok) throw new IllegalArgumentException("Archive check failed: " + what);
    }

    private static BufferedReader reader(Path file) throws IOException {
        return new BufferedReader(new InputStreamReader(new GZIPInputStream(
                Files.newInputStream(file),65536), StandardCharsets.UTF_8));
    }

    private static BigDecimal decimal(String s) {
        check(!s.isBlank() && s.length()<=40 && s.indexOf('e')<0 && s.indexOf('E')<0, "decimal");
        var v = new BigDecimal(s);
        check(v.signum()>=0 && v.scale()<=18, "quantity");
        return v;
    }

    private static void merge(NavigableMap<BigDecimal,BigDecimal> levels,JsonNode changes,boolean full) {
        check(changes!=null && changes.isArray() && (full ? changes.size()==400 : changes.size()<=800),"depth");
        var seen = new HashSet<BigDecimal>();
        for (var p : changes) {
            check(p.isArray() && p.size()==3,"row format");
            var price = decimal(p.get(0).asText());
            var size = decimal(p.get(1).asText());
            check(price.signum()>0 && seen.add(price.stripTrailingZeros()), "duplicate price");
            if (size.signum()==0) {
                check(!full,"empty snapshot level");
                levels.remove(price);
            } else levels.put(price,size);
        }
        while (levels.size()>400) levels.pollLastEntry();
        check(levels.size()>=50,"missing top fifty");
    }

    private static List<Level> five(NavigableMap<BigDecimal,BigDecimal> side) {
        var levels = new ArrayList<Level>(5);
        for (var p:side.entrySet()) {
            levels.add(new Level(p.getKey().doubleValue(),p.getValue().doubleValue()));
            if (levels.size()==5) break;
        }
        return levels;
    }

    private static List<List<String>> fifty(NavigableMap<BigDecimal,BigDecimal> side) {
        var levels = new ArrayList<List<String>>(50);
        for (var p:side.entrySet()) {
            levels.add(List.of(p.getKey().toPlainString(),p.getValue().toPlainString()));
            if (levels.size()==50) break;
        }
        return levels;
    }

    // Independently sum the signed contributions in fixed seconds and verify every
    // available rolling result. Missing features stay missing, never scored as zero.
    private static double contribution(Level current, Level earlier, int side) {
        double distance = side*(current.price()-earlier.price());
        return (distance>=0 ? current.size() : 0) - (distance<=0 ? earlier.size() : 0);
    }

    private static void closeEnough(double observed, double expected, String field) {
        check(Double.isFinite(observed) && Math.abs(observed-expected) < 1e-7*Math.max(1,Math.abs(expected)),field);
    }

    private void review(FlowSnapshot point) {
        if (point.asOf().toEpochMilli()!=start+(closed+1)*1000L) {
            // A feed gap also emits one immediate invalidation, outside the scheduled second.
            check("GAP".equals(point.status()) && point.asOf().toEpochMilli()==expectedGapAt
                    && point.ofi()==null && point.cvd()==null,"unexpected invalidation");
            gapNotifications++;
            expectedGapAt=-1;
            return;
        }
        closed++;
        check(point.asOf().equals(Instant.ofEpochMilli(start+closed*1000L)),"flow clock");
        if ("GAP".equals(point.status())) recovering++;
        double[] total = new double[4];
        for (int sec = Math.max(0,closed-5);sec<closed;sec++)
            for (int k=0;k<4;k++) total[k] += reference[sec][k];
        if (point.ofi()!=null) {
            closeEnough(point.ofi(),total[0],"OFI");
            validBook++;
        }
        if (point.normalizedOfi()!=null) {
            closeEnough(point.normalizedOfi(),total[0]/total[1],"normalized OFI");
            validNorm++;
        }
        if (point.multiOfi()!=null) {
            closeEnough(point.multiOfi(),total[2],"multi OFI");
            validMulti++;
        }
        if (point.cvd()!=null) {
            closeEnough(point.cvd(),total[3],"CVD");
            validTape++;
        }
        if (point.ofiZ()!=null && point.cvdZ()!=null) validZ++;
        if (!point.alerts().isEmpty()) alerts++;
    }

    private void book(JsonNode frame,long at) throws IOException {
        check(symbol.equals(frame.path("instId").asText()) && at>=start && at<start+WIDTH && at>bookAt, "book order");
        boolean full = updates==0;
        check((full ? "snapshot" : "update").equals(frame.path("action").asText()), "unexpected reset");
        if (!full) maxGap = Math.max(maxGap,Math.toIntExact(at-bookAt));
        merge(bids,frame.get("bids"),full);
        merge(asks,frame.get("asks"),full);
        check(bids.firstKey().compareTo(asks.firstKey())<0,"crossed book");
        var b=five(bids);
        var a=five(asks);
        double[] bucket = reference[(int)((at-start)/1000)];
        if (!full) for (int i=0;i<5;i++) {
            double x = contribution(b.get(i),previousBids.get(i),1);
            double y = contribution(a.get(i),previousAsks.get(i),-1);
            if (i==0) {
                bucket[0] += x-y;
                bucket[1] += Math.abs(x)+Math.abs(y);
            }
            bucket[2] += (x-y)/(1+i);
        }
        previousBids=b;
        previousAsks=a;
        if (bookAt>=0 && at-bookAt>3000) expectedGapAt=at;
        bookAt = at;
        var stamp = Instant.ofEpochMilli(at);
        long begin=System.nanoTime();
        flow.book(stamp,stamp,-1,b,a);
        record("B",begin);
        updates++;
    }

    private void record(String type,long begin) throws IOException {
        long elapsed=System.nanoTime()-begin;
        metrics.write(type+" "+elapsed+"\n");
    }

    private void print(String[] row,long at) throws IOException {
        check(symbol.equals(row[0]) && at>=start && at<start+WIDTH && at>=tradeAt,"trade order");
        check(row[2].equals("buy") || row[2].equals("sell"),"side");
        var size=decimal(row[4]);
        check(size.signum()>0 && decimal(row[3]).signum()>0,"positive print");
        lastPrice=row[3];
        lastId=row[1];
        if (tradeAt>=0 && at-tradeAt>5000) {
            expectedGapAt=at;
            tapeGaps++;
        }
        tradeAt=at;
        var stamp=Instant.ofEpochMilli(at);
        double signed = size.doubleValue()*(row[2].equals("buy") ? 1 : -1);
        reference[(int)((at-start)/1000)][3]+=signed;
        long begin=System.nanoTime();
        flow.trade(stamp,stamp,lastId,signed);
        record("T",begin);
        prints++;
    }

    private void checkpoint(int offset) {
        long at=start+10000+offset;
        check(tradeAt>=start && tradeAt<=at && bookAt>=start && bookAt<=at, "as-of data");
        var point = JSON.createObjectNode().put("start",start).put("at",at).put("offset",offset)
                .put("symbol",symbol).put("regime",regime).put("bookAt",bookAt)
                .put("price",lastPrice).put("tradeAt",tradeAt).put("tradeId",lastId);
        point.set("bids",JSON.valueToTree(fifty(bids)));
        point.set("asks",JSON.valueToTree(fifty(asks)));
        samples.add(point);
    }

    private static JsonNode nextFrame(BufferedReader input) throws IOException {
        var raw=input.readLine();
        check(raw!=null && raw.length()<=262144,"expected depth frame");
        return JSON.readTree(raw);
    }

    private static String[] nextTrade(BufferedReader input) throws IOException {
        String line = input.readLine();
        if (line==null) return null;
        var values=line.split(",",-1);
        check(values.length==6 || values.length==7,"trade schema");
        return values;
    }

    private static int matching(NavigableMap<BigDecimal,BigDecimal> data,
                                NavigableMap<BigDecimal,BigDecimal> closing) {
        int same = 0;
        for (var level:closing.entrySet()) {
            var v = data.get(level.getKey());
            if (v!=null && level.getValue().compareTo(v)==0) same++;
        }
        return same;
    }

    private void run(Path root) throws Exception {
        var key = symbol.substring(0,3)+"-"+start;
        try (var input = reader(root.resolve(key+".books.gz"));var trades = reader(root.resolve(key+".trades.gz"))) {
            var frame=nextFrame(input);
            var trade=nextTrade(trades);
            int next=0;
            while (true) {
                long t = trade==null ? Long.MAX_VALUE : Long.parseLong(trade[5]);
                long b = Long.parseLong(frame.path("ts").asText());
                long first=Math.min(t,b);
                while (next<OFFSETS.length && first>start+10000+OFFSETS[next]) checkpoint(OFFSETS[next++]);
                if (first>=start+WIDTH) {
                    // The closing snapshot starts the next file interval. Any change since
                    // the last delta is an observation, not a proof of packet loss or integrity.
                    check(b<start+WIDTH+1000 && symbol.equals(frame.path("instId").asText())
                            && "snapshot".equals(frame.path("action").asText()) && trade==null && input.readLine()==null,
                            "missing or extra closing frame");
                    break;
                }
                if (b<=t) {
                    book(frame,b);
                    frame=nextFrame(input);
                } else {
                    print(trade,t);
                    trade=nextTrade(trades);
                }
            }
            flow.advance(Instant.ofEpochMilli(start+WIDTH));
            check(closed==900 && samples.size()==OFFSETS.length && validTape>0 && validBook>0, "incomplete replay");
            NavigableMap<BigDecimal,BigDecimal> bidEnd=new TreeMap<>(Comparator.reverseOrder());
            NavigableMap<BigDecimal,BigDecimal> askEnd=new TreeMap<>();
            merge(bidEnd,frame.get("bids"),true);
            merge(askEnd,frame.get("asks"),true);
            var info = JSON.createObjectNode().put("symbol",symbol).put("start",start).put("regime",regime)
                    .put("books",updates).put("trades",prints).put("maxGapMs",maxGap).put("seconds",closed)
                    .put("ofi",validBook).put("normalized",validNorm).put("multi",validMulti)
                    .put("cvd",validTape).put("bothZ",validZ).put("alertWindows",alerts)
                    .put("tapeGaps",tapeGaps).put("invalidationEvents",gapNotifications).put("gapWindows",recovering)
                    .put("nextSnapshotGapMs",frame.path("ts").asLong()-bookAt)
                    .put("matchingEndLevels",matching(bids,bidEnd)+matching(asks,askEnd))
                    .put("sameEndBbo",bids.firstKey().compareTo(bidEnd.firstKey())==0
                            && asks.firstKey().compareTo(askEnd.firstKey())==0);
            System.out.println("PUBLIC_FLOW "+info);
            for (var sample:samples) System.out.println("ASOF_BOOK "+sample);
        }
    }

    public static void main(String[] args) throws Exception {
        check(args.length==1,"expected isolated archives directory");
        try (var elapsed=Files.newBufferedWriter(Path.of("flow-nanos.txt"),StandardOpenOption.CREATE_NEW)) {
            for (var line: Files.readAllLines(Path.of("intervals.tsv"))) {
                var parts=line.split("\\t");
                new ArchiveDepthFlow(parts[0], Long.parseLong(parts[1]), parts[2],elapsed).run(Path.of(args[0]));
            }
        }
    }
}
