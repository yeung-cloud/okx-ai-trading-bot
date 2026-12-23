"""Re-evaluate every archived book between the two timers around each survey-only run.

Selection is retrospective and exhaustive within those periods. First evaluate each
point independently with elapsed local time. Then hold the simulated clock at each
frame and carry one agent through the period until its first order. These separate
views cannot establish a continuous portfolio, real fills or trade-only triggers.
"""
import argparse
import gzip
import json
from pathlib import Path
from tempfile import TemporaryDirectory

from . import depth, runner, survey
from .metrics import digest, require


def analyze(group,before,after):
    report=survey.window_summary(group,before,after)
    times={}
    for version,observed in zip(survey.VERSIONS,(before,after),strict=True):
        for row in observed:
            t=row["localNs"]
            require("evaluation" in t and "strategy" in t and
                    bool(row["posts"])==("submission" in t)==("initialProtection" in t)
                    and (not row["posts"] or t["submission"]>=t["evaluation"]+t["strategy"]),
                    "missing or inconsistent timings")
        times[version]={field:depth.elapsed(observed,field) for field in
                        ("evaluation","strategy","submission","initialProtection")}
    return dict(**report,points=digest(group),localMs=times)


def groups(source,discovery):
    for symbol,start,_ in survey.CASES:
        key=survey.unit(symbol,start)
        runs=discovery["windows"][key]["runs"]
        stream=survey.calendar(source,symbol,start,step=1)
        try:
            for first,group in survey.focus_periods(stream,start,runs):
                yield key+"-"+str(first),group
        finally:
            stream.close()


def clocks(group,points):
    """Select four starting cooldowns after the independent replay, never inside a decision."""
    require(len(group)==len(points) and len(group)>2 and group[0]["timer"] and group[-1]["timer"]
            and sum(r["timer"] for r in group)==2 and all(r["at"]==x["at"] for r,x in zip(group,points))
            and all(r["at"]<x["at"] for r,x in zip(group,group[1:])), "invalid period")
    left,right=group[0]["at"],group[-1]["at"]
    ready=next((row["at"] for row,decision in zip(group,points)
                if row["event"] and not row["timer"] and decision["posts"]), None)
    require(right-left==survey.PERIOD and ready is not None and left+1 < ready < right,
            "no isolated approval to test")
    return dict(left=left,midpoint=left+(ready-left)//2,ready=ready,right=right)


def check_trial(group,points,version,due,trial):
    left,right=group[0]["at"],group[-1]["at"]
    require((trial["from"],trial["to"],trial["due"])==(left,right,due),"wrong simulated clock")
    # Reconstruct every expected evaluation from the *frozen* point-in-time decisions.
    # The selected archive periods contain only overextension skips or approvals.
    # Refuse to silently give another reason the same retry policy.
    expected=[]
    final_semantics=None
    next_at=due
    delivered=0
    for row,decision in zip(group,points,strict=True):
        at=row["at"]
        if version=="V1" and not row["timer"]:
            continue
        delivered+=1
        if at<next_at:
            continue
        final_semantics=decision["semantics"]
        action=final_semantics.split("|")[2]
        if not decision["posts"]:
            require(action=="SKIP_OVEREXTENDED","unexpected skip in focused replay")
            if row["timer"]:
                next_at=at+60000
        expected.append(dict(at=at,timer=row["timer"],signal=decision["signal"],
                             decision=action,posts=decision["posts"],nextAt=next_at))
        if decision["posts"]:
            break
    require(expected and trial["evaluations"]==expected and trial["plans"]==len(expected)
            and trial["delivered"]==delivered, "different direction, cooldown or trigger sequence")
    posted=expected[-1]["posts"]
    require(trial["posts"]==trial["checks"]==posted and trial["protection"]==5*posted
            and trial["semantics"]==final_semantics,"different authorization, order or protection")
    return dict(delivered=delivered,plans=len(expected),checks=posted,posts=posted,
                postAt=expected[-1]["at"] if posted else None,protection=trial["protection"])


def series(group,points,samples):
    times=clocks(group,points)
    require(set(samples)==set(survey.VERSIONS) and all(len(x)==len(times) for x in samples.values()),
            "missing cooldown trial")
    profiles={}
    preserved=additional=0
    for i,(name,due) in enumerate(times.items()):
        step={v:check_trial(group,points,v,due,samples[v][i]) for v in survey.VERSIONS}
        old,new=step["V1"]["posts"],step["V2"]["posts"]
        require(new>=old,"timer opportunity lost")
        preserved+=old
        additional+=new-old
        profiles[name]=dict(due=due,**step)
    return dict(profiles=profiles,preserved=preserved,additional=additional)


def check_paced(group,points,version,due,run):
    """Use actual arrivals and submission times, without assuming a fill or a continuous book."""
    timeline=run["receiptNs"]
    left=group[0]["at"]
    require(0<len(timeline)<=len(group) and all(type(x) is int for x in timeline)
            and all(x<=y for x,y in zip(timeline,timeline[1:])), "invalid receipt order")
    observed=group[:len(timeline)]
    lag=[ns-(row["at"]-left)*1000000 for ns,row in zip(timeline,observed,strict=True)]
    require(min(lag)>=0 and run["admitted"]==sum(r["timer"] or version=="V2" for r in observed)
            and 0<=run["plans"]<=run["admitted"], "receipt before source, or invalid wake-up count")
    posted=run["posts"]
    require(posted in (0,1) and run["checks"]>=posted and
            (posted or len(observed)==len(group)),"truncated or unapproved playback")
    if run["plans"]:
        require((due-left)*1000000<=run["lastEvalNs"]<=run["lastDecisionNs"],
                "strategy before readiness")
    ready=clocks(group,points)["ready"]
    index=next(i for i,r in enumerate(group) if r["at"]==ready)
    last=index
    while (last+1<len(group) and points[last+1]["posts"]
           and points[last+1]["side"]==points[index]["side"]):
        last+=1
    result=dict(admitted=run["admitted"],plans=run["plans"],posts=posted,protection=run["protection"],
                decision=run["decision"],maxFeedLagMs=max(lag)/1e6,postMs=None,
                inFirstRun=False,readyToPostMs=None,firstProtectionMs=None,
                sameAsFirst=None,matchedInputAt=None)
    if not posted:
        require("postNs" not in run and "protectedNs" not in run and run["protection"]==run["initialChecks"]==0,
                "submission recorded without order")
        return result
    post=run["postNs"]
    require(run["plans"] and 1<=run["initialChecks"]<=run["protection"]==5
            and run["checks"]==1 and not run["risk"]
            and run["lastDecisionNs"]<=post<=run["protectedNs"] and run["type"] in ("post_only","market")
            and run["side"] in ("buy","sell"),"missing protection or invalid timing")
    # The last independent approval is a measured bound, not an assumed persistence interval.
    start=timeline[index] if index<len(timeline) else None
    same=run["semantics"]==points[index]["semantics"]
    evaluated=[i for i,t in enumerate(timeline) if t<=run["lastEvalNs"]]
    require(evaluated,"evaluation without a received quote")
    observed_point=points[evaluated[-1]]
    matched=(observed_point["at"] if run["semantics"]==observed_point["semantics"] else None)
    in_run=(start is not None and start<=post<=(group[last]["at"]-left)*1000000
            and run["side"]==points[index]["side"])
    result.update(postMs=post/1e6,firstProtectionMs=(run["protectedNs"]-post)/1e6,
                  inFirstRun=in_run,sameAsFirst=same,matchedInputAt=matched,
                  readyToPostMs=(post-start)/1e6 if start is not None and post>=start else None)
    return result


def paced_profiles(group,points,samples):
    return {name:{v:check_paced(group,points,v,due,samples[v][i]["paced"]) for v in survey.VERSIONS}
            for i,(name,due) in enumerate(clocks(group,points).items())}


def store(folder,name,rows):
    with (folder/name).open("xb") as file:
        file.write(gzip.compress(survey.normalized(rows),compresslevel=1,mtime=0))


def replay(source,discovery,folder):
    with TemporaryDirectory(prefix="quant-focus-") as work:
        root=Path(work)
        inputs=root/"inputs"
        inputs.mkdir()
        for coin,code in runner.HISTORY.items():
            name=coin+"-USDT-SWAP-candlesticks-2026-01.zip"
            (inputs/name).write_bytes(runner.regular(runner.ROOT/".data/fund-scout"/name,code))
        engines={v:survey.engine(root,v) for v in survey.VERSIONS}
        for key,group in groups(source,discovery):
            data=inputs/"burst.jsonl"
            data.write_bytes(survey.normalized(group))
            points={v:survey.simulate(root,cp,v,inputs,live_clock=True) for v,cp in engines.items()}
            analyze(group,points["V1"],points["V2"])
            ready=clocks(group,points["V1"])["ready"]
            data.write_bytes(survey.normalized([dict(group[0],ready=ready),*group[1:]]))
            for version,cp in engines.items():
                rows=points[version]
                store(folder,survey.chunk_name(key,version,0),rows)
                runs=survey.simulate(root,cp,version,inputs,sequence=True)
                store(folder,survey.chunk_name(key+"-sequence",version,0),runs)
                print("SIMULATED_FOCUS",key,version,len(rows),sum(r["posts"] for r in rows),
                      "stateful",len(runs),sum(r["posts"] for r in runs),flush=True)


def report(source,discovery,folder):
    windows={}
    expected=set()
    for key,group in groups(source,discovery):
        rows=[]
        samples={}
        for version in survey.VERSIONS:
            name=survey.chunk_name(key,version,0)
            expected.add(name)
            rows.append(survey.read_chunk(folder/name))
            sequence=survey.chunk_name(key+"-sequence",version,0)
            expected.add(sequence)
            samples[version]=survey.read_chunk(folder/sequence)
        windows[key]=analyze(group,*rows)
        windows[key]["continuous"]=series(group,rows[0],samples)
        windows[key]["paced"]=paced_profiles(group,rows[0],samples)
    files=depth.collected(folder)
    require(expected==files.keys(),"unknown or missing focus results")
    identity=depth.build_identity()
    require(identity==discovery["inputs"],"source changed after the survey")
    return dict(schema="okx-public-focus/2",simulated=True,ordersEnabled=False,inputs=identity,
                survey=digest(discovery),windows=windows,files=files,summary=survey.summarize(windows),
                restrictions=["period selection uses survey results","all book frames with as-of last print",
                              "no tape-only trigger","independent simulated account per point",
                              "stateful trials stop at first order with fixed and elapsed clocks",
                              "paced trials use two ideal timer boundaries and no real network",
                              "no proof of live latency or actual fills"])


def main():
    parser=argparse.ArgumentParser(description=__doc__)
    parser.add_argument("action",choices=("run","verify"))
    parser.add_argument("archives")
    parser.add_argument("calendar")
    parser.add_argument("survey")
    parser.add_argument("destination")
    args=parser.parse_args()
    source=depth.directory(args.archives)
    depth.intervals(source)
    prior=depth.directory(args.survey)
    discovery=survey.report(depth.directory(args.calendar),prior)
    require(json.loads(runner.regular(prior/"report.json"))==json.loads(json.dumps(discovery,allow_nan=False)),
            "survey evidence changed")
    if args.action=="run":
        folder=runner.fresh(runner.LAB,args.destination)
        replay(source,discovery,folder)
        result=report(source,discovery,folder)
        depth.dump(folder/"report.json",result)
    else:
        folder=depth.directory(args.destination)
        result=report(source,discovery,folder)
        require(json.loads(runner.regular(folder/"report.json"))==json.loads(json.dumps(result,allow_nan=False)),
                "focus evidence changed")
    print("SIMULATED_FOCUS_VERIFIED",result["summary"])


if __name__=="__main__":
    main()
