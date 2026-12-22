"""Count observed runs in an archived L2 burst. No assumptions about unseen ticks."""
from .metrics import require, digest, latency


def aligned(before, after):
    require(len(before)==len(after) and before, "missing observed frame")
    for a,b in zip(before,after,strict=True):
        left = {k:v for k,v in a.items() if k!="localNs"}
        right = {k:v for k,v in b.items() if k!="localNs"}
        require(left==right, f"execution mismatch for {a['symbol']} at {a['at']}")
    return len(before)


def episodes(samples):
    """An eligible episode continues only across consecutive same-side approvals.

    Record first and last observations, never interpolate duration between frames.
    A timer simulation and a depth event at the same millisecond share one evaluation.
    """
    prior, active, runs = None, None, []
    for index, point in enumerate(samples):
        at=point["at"]
        require(prior is None or at>prior,"duplicate or out-of-order observation")
        prior=at
        if not point["posts"]:
            active=None
            continue
        if active is None or active["side"]!=point["side"]:
            active=dict(side=point["side"],firstAt=at,lastAt=at,openLeft=index==0,
                        openRight=False,events=0,timerChecks=0)
            runs.append(active)
        active["events"]+=int(point["event"])
        active["timerChecks"]+=int(point["timer"])
        active["lastAt"]=at
    if active:
        active["openRight"]=True
    return runs


def compare(before,after,inputs):
    n=aligned(before,after)
    require(n==len(inputs),"incomplete L2 replay")
    combined=[]
    for old,sample in zip(before,inputs,strict=True):
        require(old["topology"]=="SINGLE" and old["plans"]==1
                and all(sample[k]==old[k] for k in ("symbol","at","bookAt","tradeAt")), "wrong input")
        require(old["posts"] in (0,1) and old["protection"]==5*old["posts"] and
                (not old["posts"] or (old["qualified"] and old["approved"] and old["checks"]==1
                                       and not old["risk"] and old["side"] in ("buy","sell"))),
                "order without corresponding decision")
        combined.append(dict(old,event=sample["event"],timer=sample["timer"]))
    groups=episodes(combined)
    stats={}
    for name, label, data in (("V1","timer",before),("V2","event",after)):
        chosen=[r for r,x in zip(data,inputs,strict=True) if x[label]]
        require(len(chosen)>0 and (label=="event" or len(chosen)==3),"missing sample")
        stats[name]=dict(frames=len(chosen),qualified=sum(int(r["qualified"]) for r in chosen),
                         submissions=sum(r["posts"] for r in chosen),
                         rejections=sum(int(bool(r["risk"])) for r in chosen),
                         localEvaluationMs=latency(r["localNs"]["evaluation"]/1e6 for r in chosen),
                         localSubmissionMs=latency(r["localNs"]["submission"]/1e6 for r in chosen if r["posts"]))
    return dict(symbol=inputs[0]["symbol"],start=inputs[0]["start"],regime=inputs[0]["regime"],
                samples=n,inputsSha256=digest(inputs),episodes=groups,**stats)


def summarize(windows):
    result={}
    for name in ("V1","V2"):
        result[name]={k:sum(win[name][k] for win in windows)
                      for k in ("frames","qualified","submissions","rejections")}
    all_episodes=[entry for win in windows for entry in win["episodes"]]
    return dict(samples=sum(win["samples"] for win in windows),windows=windows,
                episodes=len(all_episodes),eventOnly=sum(r["timerChecks"]==0 for r in all_episodes),
                timerOnly=sum(r["events"]==0 for r in all_episodes),
                both=sum(r["timerChecks"]>0 and r["events"]>0 for r in all_episodes),**result)
