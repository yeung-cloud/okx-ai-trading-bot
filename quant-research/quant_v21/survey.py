"""Point-in-time survey of pinned historical books. No private exchange, service or download.

The first actual book per 100 ms bin and each ideal 2 s timer tick are distinct clocks.
Every delta, including the intervening ones, contributes to the as-of depth. Each decision
has a fresh simulated account. Consecutive approvals are observations, never a cash ledger.
"""
import argparse
from collections import Counter
from concurrent.futures import ThreadPoolExecutor
from decimal import Decimal as D, localcontext
import gzip
from hashlib import sha256
import json
from pathlib import Path
from tempfile import TemporaryDirectory

from . import burst, depth, runner
from .archive_depth import WIDTH, CASES, unit
from .metrics import digest, require

BIN = 100
PERIOD = 2000
VERSIONS = ("V1","V2")


def calendar(folder,symbol,start,step=BIN):
    key = unit(symbol,start)
    end = start+WIDTH
    timer = start
    with gzip.open(folder/(key+".books.gz")) as raw, gzip.open(folder/(key+".trades.gz"),"rt") as trades:
        sides = [{},{}]
        seen = None
        print_row = None
        tape = (line.rstrip().split(",") for line in trades)
        tick = next(tape,None)

        def sample(at, event):
            nonlocal print_row,tick
            while tick and int(tick[5])<=at:
                require(tick[0]==symbol and (print_row is None or int(tick[5])>=int(print_row[5])),
                        "invalid tape chronology")
                print_row,tick = tick,next(tape,None)
            stamp = int(print_row[5]) if print_row else None
            missing = ("NO_BOOK" if seen is None else "NO_TRADE" if stamp is None
                       else "STALE_BOOK" if at-seen>10000 else "STALE_TRADE" if at-stamp>5000 else "")
            require((not event or seen==at) and (seen is None or seen<=at), "wrong as-of frame")
            sample_row = dict(symbol=symbol,start=start,at=at,event=event,timer=at==timer,missing=missing,
                              bookAt=seen,tradeAt=stamp)
            if missing:
                return sample_row
            sample_row.update(price=print_row[3],tradeId=print_row[1])
            for index,side in enumerate(("bids","asks")):
                levels = sides[index]
                require(len(levels)>=50,"insufficient observed depth")
                sample_row[side] = [[str(px),str(levels[px])] for px in sorted(levels,reverse=index==0)[:50]]
            require(D(sample_row["asks"][0][0])>D(sample_row["bids"][0][0]),"crossed observed book")
            return sample_row

        last_bin = -1
        for row in raw:
            data=json.loads(row)
            t=int(data["ts"])
            require(data["instId"]==symbol and t>=start and (seen is None or seen<t),"invalid book chronology")
            while timer<t and timer<end:
                yield sample(timer,False)
                timer+=PERIOD
            if t>=end:
                require(data["action"]=="snapshot" and seen is not None and not raw.readline(),
                        "expected exactly one closing snapshot")
                return
            require(data["action"]==("snapshot" if seen is None else "update"),"unexpected reset")
            seen=t
            for i,name in enumerate(("bids","asks")):
                levels=sides[i]
                for px,qty,_ in data[name]:
                    p,q=D(px),D(qty)
                    require(p>0 and q>=0,"invalid level")
                    if q:
                        levels[p]=q
                    else:
                        levels.pop(p,None)
                if len(levels)>400:
                    for p in sorted(levels,reverse=i==0)[400:]:
                        del levels[p]
            slot=(t-start)//step
            if last_bin!=slot:
                yield sample(t,True)
                last_bin=slot
                if t==timer:
                    timer+=PERIOD
        raise ValueError("missing closing archive snapshot")


def focus_periods(frames,start,runs):
    """Select whole 2 s periods around survey-only opportunities, including both timer ticks."""
    targets=set()
    for run in runs:
        if run["timerChecks"]:
            continue
        first=start+(run["firstAt"]-start)//PERIOD*PERIOD
        require(start<=first<run["firstAt"]<=run["lastAt"]<first+PERIOD,
                "incomplete surrounding period")
        targets.add(first)
    if not targets:
        return
    # A tick at a boundary belongs to both adjacent periods.
    stream=iter(frames)
    point=next(stream,None)
    for left in sorted(targets):
        right=left+PERIOD
        group=[]
        while point is not None and point["at"]<=right:
            if point["at"]>=left:
                group.append(point)
            if point["at"]==right:
                break
            point=next(stream,None)
        require(group and group[0]["at"]==left and group[-1]["at"]==right
                and group[0]["timer"] and group[-1]["timer"]
                and not any(p["missing"] for p in group),
                "incomplete surrounding period")
        yield left,group


def observations(rows):
    sides=burst.episodes(rows)
    index={p["at"]:k for k,p in enumerate(rows)}
    for run in sides:
        first=index[run["firstAt"]]
        last=index[run["lastAt"]]
        run["spanMs"]=run["lastAt"]-run["firstAt"]
        # An adjacent missing observation says nothing about the time at which eligibility changed.
        bounded=(first>0 and last+1<len(rows) and not rows[first-1].get("missing")
                 and not rows[last+1].get("missing"))
        run["bracketMs"]=rows[last+1]["at"]-rows[first-1]["at"] if bounded else None
    return sides


def normalized(rows):
    return b"".join(json.dumps(row,allow_nan=False,sort_keys=True,separators=(",",":")).encode()+b"\n"
                    for row in rows)


def compare_input(folder,destination=None):
    depth.intervals(folder)
    manifest={}
    for sym,t,_ in CASES:
        key=unit(sym,t)
        rows=list(calendar(folder,sym,t))
        require(sum(x["timer"] for x in rows)==WIDTH//PERIOD and all(x["event"] or x["timer"] for x in rows),
                "incomplete sampling clocks")
        raw=normalized(rows)
        manifest[key]=dict(sha256=sha256(raw).hexdigest(),rows=len(rows),
                           events=sum(x["event"] for x in rows),timers=sum(x["timer"] for x in rows),
                           unavailable=dict(Counter(x["missing"] for x in rows if x["missing"])))
        if destination is not None:
            with (destination/(key+".jsonl.gz")).open("xb") as output:
                output.write(gzip.compress(raw,compresslevel=1,mtime=0))
        print("FIXED_CALENDAR",key,len(rows),manifest[key]["unavailable"],flush=True)
        del rows,raw
    return dict(input=depth.INTERVALS,bin_ms=BIN,period_ms=PERIOD,windows=manifest)


def prepare(source,destination):
    result=compare_input(source,destination)
    depth.dump(destination/"calendar.json",result)
    print("CALENDAR_SHA256",digest(result),flush=True)


CALENDAR = "4d0a2f002e867eeeef76d1aaf3235d0d63eb33035c4c644cd0d03aeb95614731"
BATCH = 1000


def schedule(source):
    data=json.loads(runner.regular(source/"calendar.json"))
    require(digest(data)==CALENDAR, "unrecognized schedule")
    for symbol,start,regime in CASES:
        key=unit(symbol,start)
        expected=data["windows"][key]
        raw=gzip.decompress(runner.regular(source/(key+".jsonl.gz")))
        require(sha256(raw).hexdigest()==expected["sha256"],"calendar input mismatch")
        rows=[json.loads(line) for line in raw.splitlines()]
        require(len(rows)==expected["rows"],"missing archived observation")
        del raw
        yield key,regime,rows


def check(row,result):
    require(not row["missing"] and result["topology"]=="SINGLE"
            and all(row[k]==result[k] for k in ("at","symbol","bookAt","tradeAt")),
            "decision does not match the clock")
    require(result["posts"] in (0,1) and result["plans"]==1 and result["protection"]==5*result["posts"],
            f"missing evaluation or protection at {row['symbol']} {row['at']}")
    if not result["posts"]:
        return
    require(result["qualified"] and result["approved"] and result["checks"]==1 and not result["risk"]
            and result["type"] in ("market","post_only") and result["side"] in ("buy","sell")
            and all(D(result[k])>0 for k in ("margin","contracts","simulationPx","target","stop")),
            "missing risk decision or order attributes")
    if result["type"]=="market":
        ladder=row["asks" if result["side"]=="buy" else "bids"]
        with localcontext() as arithmetic:
            arithmetic.prec=34
            require(depth.vwap(ladder,D(result["contracts"]))==D(result["simulationPx"]),
                    "market price does not sweep the available depth")


def window_summary(rows,before,after):
    burst.aligned(before,after)
    matched=[]
    valid=[r for r in rows if not r["missing"]]
    require(len(valid)==len(before),"observation number mismatch")
    for row,decision in zip(valid,before,strict=True):
        check(row,decision)
    verified=iter(before)
    for row in rows:
        point={"posts":0} if row["missing"] else next(verified)
        matched.append(dict(**point,event=row["event"],timer=row["timer"],missing=row["missing"]))
    summary={}
    for clock in ("timer","event"):
        group=[x for x in matched if x[clock]]
        actual=[x for x in group if not x["missing"]]
        summary[clock]=dict(raw=len(group),unavailable=len(group)-len(actual),evaluated=len(actual),
                qualified=sum(int(x["qualified"]) for x in actual),
                rejectedByGate=sum(int(bool(x["risk"])) for x in actual),
                permitted=sum(x["posts"] for x in actual))
    # Include unavailable points with their actual time so that they break a run.
    for row,point in zip(rows,matched,strict=True):
        point["at"]=row["at"]
    runs=observations(matched)
    return dict(**summary,paired=len(before),approved=sum(x["posts"] for x in before),
                checks=sum(x["checks"] for x in before),protections=sum(x["protection"] for x in before),
                side=dict(Counter(x["side"] for x in before if x["posts"])),
                types=dict(Counter(x["type"] for x in before if x["posts"])),
                excluded=dict(Counter(x["signal"].split("/")[1] for x in before if not x["qualified"])),
                missing=dict(Counter(x["missing"] for x in rows if x["missing"])),
                runs=runs,semantics=digest(list(map(depth.fixed,before))))


def summarize(windows):
    totals={key:sum(w[key] for w in windows.values()) for key in ("paired","approved","checks","protections")}
    for field in ("timer","event","excluded","types","side","missing"):
        values=Counter()
        for w in windows.values():
            values.update(w[field])
        totals[field]=dict(values)
    all_runs=[p for w in windows.values() for p in w["runs"]]
    event_only=[r for r in all_runs if not r["timerChecks"]]
    bounds={str(t):sum(1 for r in event_only if r["bracketMs"] is not None and r["bracketMs"]<=t)
            for t in depth.WIDTHS}
    return dict(**totals,observedRuns=len(all_runs),both=sum(int(p["events"]>0 and p["timerChecks"]>0)
                for p in all_runs),eventOnly=len(event_only),timerOnly=sum(not r["events"] for r in all_runs),
                eventOnlyWithTwoBounds=sum(r["bracketMs"] is not None for r in event_only),
                eventOnlyBracketAtMostMs=bounds)


def chunk_name(key,version,batch):
    return f"{key}-{version}-{batch:02d}.jsonl.gz"


def read_chunk(path):
    raw=gzip.decompress(runner.regular(path))
    return [json.loads(x) for x in raw.splitlines()]


def engine(root,version):
    folder=root/version
    folder.mkdir()
    entry=runner.TEST+depth.EXECUTOR.replace(".","/")+".java"
    cp=runner.build(folder,runner.sources(version),{**runner.harness(),entry:depth.bundles()[entry]})
    return ":".join(str(folder/p) if not p.startswith("/") else p for p in cp.split(":"))


def simulate(root,cp,version,inputs,*,live_clock=False,sequence=False):
    require(not (live_clock and sequence),"stateful simulation uses a fixed event clock")
    mode="--sequence" if sequence else "--burst" if live_clock else "--survey"
    finish="SIMULATED_"+mode[2:].upper()+"_COMPLETE "+version
    with TemporaryDirectory(dir=root,prefix="simulation-") as tmp:
        path=Path(tmp)
        marker=b"SIMULATED_SEQUENCE " if sequence else b"SIMULATED_L2 "
        log=runner.execute(path,"observe",["java","-Djava.io.tmpdir="+tmp,"-Xmx768m","-XX:-UsePerfData",
                 "-XX:ActiveProcessorCount=2","-Djdk.attach.allowAttachSelf=true","-cp",cp,
                 runner.CLASSES+depth.EXECUTOR,version,str(inputs),mode])
        data=[]
        with log.open("rb") as lines:
            complete=False
            for row in lines:
                if row.startswith(marker):
                    data.append(json.loads(row[len(marker):]))
                elif row.rstrip()==finish.encode():
                    complete=True
        require(complete,"incomplete historical simulation")
        return data


def build_evidence(source,destination):
    origin=depth.build_identity()
    with TemporaryDirectory(prefix="quant-survey-") as tmp, ThreadPoolExecutor(max_workers=2) as workers:
        root=Path(tmp)
        inputs=root/"inputs"
        inputs.mkdir()
        for coin,code in runner.HISTORY.items():
            name=coin+"-USDT-SWAP-candlesticks-2026-01.zip"
            (inputs/name).write_bytes(runner.regular(runner.ROOT/".data/fund-scout"/name,code))
        paths={version:engine(root,version) for version in VERSIONS}
        for key,regime,rows in schedule(source):
            valid=[p for p in rows if not p["missing"]]
            for batch,subset in enumerate(chunks(valid)):
                (inputs/"burst.jsonl").write_bytes(normalized(subset))
                tasks=[workers.submit(simulate,root,paths[v],v,inputs) for v in VERSIONS]
                a,b=[task.result() for task in tasks]
                # Save both sets before the assertion. A failed trial remains diagnosable and never
                # obtains a completed report.
                for version,output in zip(VERSIONS,(a,b),strict=True):
                    with (destination/chunk_name(key,version,batch)).open("xb") as file:
                        file.write(gzip.compress(normalized(output),compresslevel=1,mtime=0))
                burst.aligned(a,b)
                for p,r in zip(subset,a,strict=True):
                    check(p,r)
                print("SIMULATED_SAMPLE",key,regime,batch,len(a),sum(r["posts"] for r in a),flush=True)
    result=report(source,destination)
    require(origin==result["inputs"],"source changed during survey")
    depth.dump(destination/"report.json",result)
    return result


def chunks(rows):
    count=(len(rows)+BATCH-1)//BATCH
    for i in range(count):
        yield rows[i*len(rows)//count:(i+1)*len(rows)//count]


def report(source,destination):
    windows={}
    expected=set()
    for key,regime,rows in schedule(source):
        pair={v:[] for v in VERSIONS}
        for i,subset in enumerate(chunks([r for r in rows if not r["missing"]])):
            for v,data in pair.items():
                name=chunk_name(key,v,i)
                expected.add(name)
                values=read_chunk(destination/name)
                require(len(values)==len(subset),"incomplete batch")
                data.extend(values)
        windows[key]=dict(labelAtStart=regime,**window_summary(rows,pair["V1"],pair["V2"]))
    files=depth.collected(destination)
    require(expected==files.keys(),"unknown or missing results")
    return dict(schema="okx-public-survey/1",simulated=True,ordersEnabled=False,calendar=CALENDAR,
                inputs=depth.build_identity(),files=files,windows=windows,summary=summarize(windows),
                restrictions=["independent simulated account per observation","market clock held at sample",
                       "as-of book with last print as proxy mark","no sub-bin or tape-only triggers tested",
                       "ideal two-second timer with zero evaluation time","post-only fills assumed for protection",
                       "no proof of live detection, liquidity at arrival, execution or measured latency"])


def main():
    p=argparse.ArgumentParser(description="Local deterministic sampling. No service or order connections.")
    p.add_argument("action",choices=("prepare","verify-input","run","verify"))
    p.add_argument("source")
    p.add_argument("destination")
    args=p.parse_args()
    source=depth.directory(args.source)
    if args.action=="prepare":
        prepare(source,runner.fresh(runner.LAB,args.destination))
        return
    if args.action=="verify-input":
        manifest=compare_input(source)
        require(CALENDAR==digest(manifest),"calendar does not match the archive")
        count=sum(len(rows) for _,_,rows in schedule(depth.directory(args.destination)))
        print("CALENDAR_VERIFIED",count,CALENDAR)
        return
    if args.action=="run":
        result=build_evidence(source,runner.fresh(runner.LAB,args.destination))
    else:
        folder=depth.directory(args.destination)
        result=report(source,folder)
        require(json.loads(runner.regular(folder/"report.json"))==json.loads(json.dumps(result,allow_nan=False)),
                "survey evidence changed")
    print("SIMULATED_SURVEY_VERIFIED",result["summary"],flush=True)


if __name__=="__main__":
    main()
