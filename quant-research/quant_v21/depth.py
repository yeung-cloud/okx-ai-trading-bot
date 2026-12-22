"""Public order book and tape replay against isolated, independently built executors.

Use python -m quant_v21.depth --help. Only local, pinned files are accepted. No subscriptions,
production sessions, network calls or account data. Timestamped exchange data are observed
inputs. Account state, local delivery, mark, submission, protection and fills are simulated.
"""
import argparse
from collections import Counter
from decimal import Decimal as D
import gzip
from hashlib import sha256
import json
from pathlib import Path
import re
from tempfile import TemporaryDirectory

from . import burst, runner
from .archive_depth import CASES, PINNED, check_file, extract, unit
from .metrics import WIDTHS, digest, latency, require

INTERVALS = "0867152ba6e49e151271bf817402778a280a00928f45eed3752baf18058f1d7d"
OFFSETS = (0, *WIDTHS)
ORDER = ("V1","V2","V2","V1")
EXECUTOR = "agent.platform.ArchiveExecution"
FLOW = "research.shadow.flow.ArchiveDepthFlow"


def directory(name):
    require(re.fullmatch(r"[A-Za-z0-9][A-Za-z0-9_.-]{0,79}",name), "use a simple offline run name")
    folder = runner.LAB/name
    require(folder.is_dir() and folder.resolve()==folder.absolute(),"invalid local run directory")
    return folder


def intervals(folder):
    data = json.loads(runner.regular(folder/"archive.json", INTERVALS))
    expected = {unit(s,t)+"."+part+".gz" for s,t,_ in CASES for part in ("books","trades")}
    require(data["sources"]==PINNED and [tuple(r) for r in data["windows"]]==list(CASES)
            and expected==data["intervals"].keys(), "unexpected replay sources")
    for name, code in data["intervals"].items():
        check_file(folder/name,code)


def check_point(sample, trade, observed, sides):
    at = sample["at"]
    require(trade and int(sample["tradeAt"])<=at and sample["bookAt"]<=at
            and (sample["tradeAt"],sample["tradeId"],sample["price"])==trade
            and sample["bookAt"]==observed, "wrong or future print / book")
    for label, levels in zip(("bids","asks"),sides,strict=True):
        reference = sorted(levels.items(),reverse=label=="bids")[:50]
        require([(D(px),D(qty)) for px,qty in sample[label]]==reference,"independent top 50 mismatch")


def points(source, quotes, bursts=None):
    """Second implementation for the decision inputs. Parse whole rows using Decimal."""
    index = {(p["symbol"],p["at"]):p for p in quotes}
    require(len(index)==len(quotes)==len(CASES)*len(OFFSETS),"duplicate or missing sample")
    for symbol, start, regime in CASES:
        key = unit(symbol,start)
        with gzip.open(source/(key+".books.gz")) as depth, gzip.open(source/(key+".trades.gz"),"rt") as tape:
            last, observed = None, None
            frame = json.loads(next(depth))
            tick = next(tape).rstrip().split(",")
            sides = [{},{}]
            frames={}
            timer={0,2000,4000}
            if bursts is not None:
                # The real frame grid and the ideal 2 s grid are separate populations.
                # Consume prints only up to each decision, even if the book did not change.
                with gzip.open(source/(key+".books.gz")) as raw:
                    for line in raw:
                        at=int(json.loads(line)["ts"])
                        delta=at-start-10000
                        if delta>=5000:
                            break
                        if delta>=0:
                            require(delta not in frames,"two archived books at the same time")
                            frames[delta]=True
                bursts[key]=[]
            offsets=set(OFFSETS) if bursts is None else set(OFFSETS)|timer|set(frames)
            for offset in sorted(offsets):
                at = start+10000+offset
                while frame and int(frame["ts"])<=at:
                    require(frame["instId"]==symbol and
                            frame["action"]==("snapshot" if observed is None else "update"),"unexpected frame")
                    observed = int(frame["ts"])
                    for side, levels in zip(("bids","asks"),sides,strict=True):
                        for p,q,_ in frame[side]:
                            px, qty = D(p),D(q)
                            if qty:
                                levels[px]=qty
                            else:
                                levels.pop(px,None)
                        if len(levels)>400:
                            for price in sorted(levels,reverse=side=="bids")[400:]:
                                del levels[price]
                    frame = json.loads(next(depth))
                while tick and int(tick[5])<=at:
                    require(tick[0]==symbol,"foreign trade")
                    last = (int(tick[5]),tick[1],tick[3])
                    line = next(tape,None)
                    tick = line.rstrip().split(",") if line else None
                require(all(len(side)>=50 for side in sides),"insufficient book")
                if offset in OFFSETS:
                    point = index[(symbol,at)]
                    require((point["start"],point["offset"],point["regime"])==(start,offset,regime),"wrong phase")
                    check_point(point,last,observed,sides)
                if bursts is not None and (offset in timer or offset in frames):
                    require(last is not None and last[0]<=at and observed<=at,"missing as-of data")
                    sample=dict(symbol=symbol,start=start,regime=regime,at=at,bookAt=observed,
                                tradeAt=last[0],tradeId=last[1],price=last[2],event=offset in frames,timer=offset in timer)
                    for i,side in enumerate(("bids","asks")):
                        levels=sorted(sides[i].items(),reverse=i==0)[:50]
                        sample[side]=[[str(px),str(sz)] for px,sz in levels]
                    bursts[key].append(sample)
    return index


def vwap(levels, size):
    require(size>0,"size must be positive")
    missing, value = size,D(0)
    for price, available in levels:
        px, qty = D(price),D(available)
        require(px>0 and qty>0,"invalid quoted level")
        take = min(missing,qty)
        value += px*take
        missing -= take
        if missing==0:
            return value/size
    return None


def impact(point, side, size, mid):
    require(side in ("buy","sell") and mid>0,"invalid direction or midpoint")
    fill = vwap(point["asks" if side=="buy" else "bids"],size)
    return None if fill is None else float((fill-mid)/mid*(10000 if side=="buy" else -10000))


def fixed(row):
    return {k:v for k,v in row.items() if k!="localNs"}


def elapsed(rows, field):
    return latency(r["localNs"][field]/1e6 for r in rows if field in r["localNs"])


def summarize_motion(decisions, index):
    """Measure instant book sweep cost for a fixed side/size, including the spread.
    Never assume a queue position or repurpose post-only instructions as a market order.
    """
    shocks = {}
    focus = [r for r in decisions if r["topology"]=="SINGLE" and r["posts"]==1
             and index[r["symbol"],r["at"]]["offset"]==0]
    for factor in (1,100):
        by_delay = {}
        for delay in OFFSETS:
            costs = []
            for r in focus:
                first=index[r["symbol"],r["at"]]
                later=index[r["symbol"],r["at"]+delay]
                mid=(D(first["bids"][0][0])+D(first["asks"][0][0]))/2
                cost=impact(later,r["side"],D(r["contracts"])*factor,mid)
                if cost is not None:
                    costs.append(cost)
            by_delay[str(delay)]=dict(n=len(costs), unavailable=len(focus)-len(costs),
                    meanBps=sum(costs)/len(costs) if costs else None,
                    minBps=min(costs,default=None), maxBps=max(costs,default=None))
        shocks[str(factor)] = by_delay
    return shocks


def accounting(rows, index):
    expected = {(s,t,"SINGLE") for s,t in index}
    for s,t in index:
        if (("BTC" if s.startswith("ETH") else "ETH")+"-USDT-SWAP",t) in index:
            expected.update((s,t,label) for label in ("SEPARATE","SHARED"))
    require(len(rows)==len(expected)==105 and
            {(r["symbol"],r["at"],r["topology"]) for r in rows}==expected, "wrong execution population")
    counts = Counter()
    for r in rows:
        quote = index[(r["symbol"],r["at"])]
        require(all(quote[k]==r[k] for k in ("tradeAt","bookAt")) and r["plans"]==1
                and r["posts"] in (0,1) and r["protection"]==5*r["posts"], "unexpected decision or receipt")
        timing = r["localNs"]
        require(set(timing)==({"evaluation","strategy","submission","initialProtection"} if r["posts"]
                              else {"evaluation","strategy"}) and all(v>=0 for v in timing.values()),"timing fields")
        if r["posts"]:
            require(r["qualified"] and r["checks"]==1 and r["approved"] and not r["risk"]
                    and r["type"] in ("market","post_only"), "risk gate")
            require(r["side"] in ("buy","sell") and D(r["contracts"])>0 and D(r["margin"])>0
                    and D(r["stop"])>0 and D(r["target"])>0,"position fields")
            if r["type"]=="market":
                ladder = quote["asks" if r["side"]=="buy" else "bids"]
                require(vwap(ladder,D(r["contracts"]))==D(r["simulationPx"]),"simulated sweep mismatch")
            counts[r["type"]]+=1
        counts["qualified"]+=int(r["qualified"])
        counts["submitted"]+=r["posts"]
        counts["riskChecks"]+=r["checks"]
        counts["protections"]+=r["protection"]
        counts["rejections"]+=int(bool(r["risk"]))
    return dict(counts)

def dump(path, payload):
    with path.open("xb") as out:
        out.write(json.dumps(payload,allow_nan=False,sort_keys=True,indent=2).encode()+b"\n")


def load_jsonl(path):
    return [json.loads(x) for x in runner.regular(path).splitlines()]


def bundles():
    helpers = {}
    for entry in (EXECUTOR,FLOW):
        name = entry.split(".")[-1]+".java"
        helpers[runner.TEST+entry.replace(".","/")+".java"] = runner.regular(Path(__file__).parent/"offline"/name)
    return helpers


def build_identity():
    files = {p.name:runner.regular(p) for p in Path(__file__).parent.glob("*.py")}
    return dict(frozen_sources=digest(runner.hashes(runner.sources("V1"))),
                current_sources=digest(runner.hashes(runner.sources("V2"))),
                harness=digest(runner.hashes({**runner.harness(),**bundles(),**files})),
                input_manifest=INTERVALS, candle_zips=runner.HISTORY)


def collected(folder):
    return {p.name:sha256(runner.regular(p)).hexdigest() for p in folder.iterdir() if p.name!="report.json"}


def flow_latency(path, counts):
    out = {}
    for source,kind in (("B","books"),("T","trades")):
        with gzip.open(path,"rt",encoding="ascii") as stream:
            value = latency(int(line[2:])/1e6 for line in stream if line.startswith(source+" "))
        require(value and value["n"]==counts[kind],"missing event timing")
        out[kind]=value
    return out


def report(source, destination):
    intervals(source)
    series={}
    index=points(source,load_jsonl(destination/"asof.jsonl"),series)
    checks=[]
    for key, quotes in series.items():
        old,new=(load_jsonl(destination/f"{key}-{v}.jsonl") for v in ("V1","V2"))
        checks.append(burst.compare(old,new,quotes))
    flows=load_jsonl(destination/"flows.jsonl")
    require([(r["symbol"],r["start"],r["regime"]) for r in flows]==list(CASES),"different flow intervals")
    totals = Counter()
    for z in flows:
        require(z["seconds"]==900 and z["books"]>0 and z["trades"]>0 and
                0 < z["ofi"]==z["multi"]<=900 and 0<z["normalized"]<=z["ofi"] and
                0 < z["bothZ"]<=min(z["cvd"],z["ofi"]) and 0<=z["matchingEndLevels"]<=800,
                "incomplete rolling evidence")
        totals.update({k:z[k] for k in ("books","trades","seconds","ofi","normalized","multi","cvd",
                "bothZ","alertWindows","tapeGaps","invalidationEvents","gapWindows","matchingEndLevels","sameEndBbo")})
    samples = {v:[] for v in set(ORDER)}
    fixed_rows = None
    groups = None
    for i,v in enumerate(ORDER):
        rows=load_jsonl(destination/f"{v}-{i}.jsonl")
        stats=accounting(rows,index)
        facts=list(map(fixed,rows))
        if fixed_rows is None:
            fixed_rows=facts
            groups=stats
        require(groups==stats and fixed_rows==facts,"execution drift between same-input trials")
        samples[v].extend(rows)
    cases = {}
    for key in ("SINGLE","SHARED","SEPARATE"):
        items=[x for x in fixed_rows if x["topology"]==key]
        cases[key]=dict(evaluations=len(items),posts=sum(r["posts"] for r in items),
                        approved=sum(r["approved"] for r in items))
    stages = {v:{k:elapsed(items,k) for k in ("evaluation","strategy","submission","initialProtection")}
              for v,items in samples.items()}
    return dict(schema="okx-depth-execution/1",simulated=True,ordersEnabled=False,inputs=build_identity(),
                files=collected(destination),timingOrder=ORDER,flowCounts=totals,
                maximumBookGapMs=max(z["maxGapMs"] for z in flows),
                maxBookAgeMs=max(p["at"]-p["bookAt"] for p in index.values()),
                maxTradeAgeMs=max(p["at"]-p["tradeAt"] for p in index.values()),
                rawFlowCallbackMs=flow_latency(destination/"callback.gz",totals),
                points=len(index),pairedDecisions=len(fixed_rows),pairedSha256=digest(fixed_rows),
                counts=groups,topology=cases,localMs=stages,burst=burst.summarize(checks),
                hypotheticalMarketSweep=summarize_motion(fixed_rows,index),
                observed=["daily OKX L2 frame order","exchange stamps","individual prints","closed minute bars"],
                simulation=["receipt at replay time","last print as proxy mark","isolated budgets and limits",
                            "mock post-only fills at limit","mock market fills checked against top fifty",
                            "protection callbacks","size shocks in separate cost analysis"],
                unavailable=["exchange sequence","live receipt and transport","queue position","exchange acceptance",
                             "real order execution","real fees","realized slippage"])


def collect(log, tag, target):
    with log.open("rb") as incoming, target.open("xb") as out:
        for row in incoming:
            if row.startswith(tag):
                out.write(row[len(tag):])


def java(root,cp,label,entry,*args):
    return runner.execute(root,label,["java","-Djava.io.tmpdir="+str(root),"-Xmx768m","-XX:-UsePerfData",
                                      "-Djdk.attach.allowAttachSelf=true","-cp",cp,runner.CLASSES+entry,*args])


def run(source,destination):
    intervals(source)
    identity = build_identity()
    with TemporaryDirectory(prefix="quant-depth-") as tmp:
        root = Path(tmp)
        inputs = root/"candles"
        inputs.mkdir()
        for coin, code in runner.HISTORY.items():
            name=coin+"-USDT-SWAP-candlesticks-2026-01.zip"
            (inputs/name).write_bytes(runner.regular(runner.ROOT/".data/fund-scout"/name,code))
        engines={}
        for version in ("V1","V2"):
            print("ISOLATED_BUILD", version, flush=True)
            path = root/version
            path.mkdir()
            adapters = {k:v for k,v in bundles().items() if version=="V2" or k.endswith("ArchiveExecution.java")}
            engines[version]=path,runner.build(path,runner.sources(version),{**runner.harness(),**adapters})
        current, cp=engines["V2"]
        (current/"intervals.tsv").write_text("".join(f"{s}\t{t}\t{case}\n" for s,t,case in CASES))
        log=java(current,cp,"flow",FLOW,str(source))
        collect(log,b"PUBLIC_FLOW ",destination/"flows.jsonl")
        collect(log,b"ASOF_BOOK ",destination/"asof.jsonl")
        (inputs/"asof.jsonl").write_bytes(runner.regular(destination/"asof.jsonl"))
        series={}
        index=points(source,load_jsonl(destination/"asof.jsonl"),series)
        print("ARCHIVED_QUOTES",len(index),flush=True)
        with (destination/"callback.gz").open("xb") as output:
            output.write(gzip.compress(runner.regular(current/"flow-nanos.txt"),compresslevel=1,mtime=0))
        for i,version in enumerate(ORDER):
            print("SIMULATED",version,i,flush=True)
            path,cp=engines[version]
            log=java(path,cp,"simulated-"+str(i),EXECUTOR,version,str(inputs))
            require(("SIMULATED_L2_COMPLETE "+version) in log.read_text().splitlines(),"incomplete replay")
            collect(log,b"SIMULATED_L2 ",destination/f"{version}-{i}.jsonl")
        for sequence,(key,quotes) in enumerate(series.items()):
            print("ISOLATED_BURST",key,len(quotes),flush=True)
            with (inputs/"burst.jsonl").open("w") as rows:
                for q in quotes:
                    rows.write(json.dumps(q,separators=(",",":"))+"\n")
            for v in (("V1","V2") if sequence%2==0 else ("V2","V1")):
                path,cp=engines[v]
                log=java(path,cp,"burst-"+key,EXECUTOR,v,str(inputs),"--burst")
                require(("SIMULATED_BURST_COMPLETE "+v) in log.read_text().splitlines(),"incomplete burst")
                collect(log,b"SIMULATED_L2 ",destination/f"{key}-{v}.jsonl")
        del series
    result = report(source,destination)
    require(identity==result["inputs"],"source changed during replay")
    dump(destination/"report.json",result)
    return result


def main():
    parser = argparse.ArgumentParser(description="Offline public L2 data. No transport or account connections.")
    parser.add_argument("action",choices=("extract","run","verify"))
    parser.add_argument("input",help="Existing input under .data/quant-lab")
    parser.add_argument("output",help="New folder for extract/run, completed replay folder for verify")
    args = parser.parse_args()
    source = directory(args.input)
    if args.action=="extract":
        dst = runner.fresh(runner.LAB,args.output)
        extract(source,dst)
        intervals(dst)
        print("PUBLIC_INPUT_VERIFIED",dst)
        return
    if args.action=="run":
        dst=runner.fresh(runner.LAB,args.output)
        result=run(source,dst)
    else:
        dst=directory(args.output)
        result=report(source,dst)
        require(json.loads(runner.regular(dst/"report.json"))==json.loads(json.dumps(result,allow_nan=False)),
                "archived replay evidence changed")
    print("SIMULATED_DEPTH_VERIFIED",result["points"],result["pairedDecisions"],result["counts"],dst)


if __name__=="__main__":
    main()
