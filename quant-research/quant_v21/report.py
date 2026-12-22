"""Join the same-input comparison separately from extra time-sensitive opportunities."""
from collections import Counter
import json
import re

from .metrics import (GROUP, WIDTHS, check_against_stages, checked_tsv, compare_records, count_check,
                      digest, fields, group_by, latency, require, transport, unique, window)
from .runner import (LAB, PROFILES, EXTRA, TABLES, fresh, hashes, jobs, regular, sources, harness)


def read_manifest(path, engine):
    info = json.loads(regular(path/"manifest.json"))
    require(info.get("schema") == "okx-execution/1" and info.get("engine") == engine and
            info.get("simulated") is True and info.get("live_fills") is None and
            info.get("exchange_processing_ms") is None, "wrong evidence scope")
    profiles = info.get("profiles") or []
    required = set(PROFILES)
    permitted = required | (set(EXTRA) if engine == "V2" else set())
    require(required <= set(profiles) <= permitted and len(profiles)==len(set(profiles)),
            "missing or unknown comparisons")
    expected = {k+".tsv" for k in TABLES} | {k+".txt" for k in profiles if k != "load"}
    require({p.name for p in path.iterdir()} == expected | {"manifest.json"}, "changed evidence directory")
    files = hashes({name:regular(path/name) for name in expected})
    require(info.get("files") == files and info.get("file_set_sha256") == digest(files),
            "evidence changed")
    require(info.get("source_sha256") == digest(hashes(sources(engine))) and
            info.get("harness_sha256") == digest(hashes(harness())), "code no longer matches measurement")
    require(info.get("commands") == {k:["com.example.quant."+jobs(engine)[k][0],*jobs(engine)[k][1]]
                                     for k in profiles},"unexpected commands")
    return info


def parsed_wall(rows):
    groups = group_by(rows,("width",))
    require(groups.keys() == {(str(x),) for x in WIDTHS}, "missing window")
    for group in groups.values():
        require(sorted(int(r["phase"]) for r in group) == list(range(35,2000,100)), "invalid elapsed phases")
    return {width: window(group) for (width,),group in groups.items()}


def summarize_soak(rows):
    require(len(rows) >= 32 and rows[-1].get("phase") == "COMPLETE" and rows[-1].get("poolClosed") is True and
            rows[-2].get("phase") == "DRAINED" and rows[-2].get("elapsedMs",0) >= 1800000,
            "incomplete 30-minute soak")
    last = rows[-2]
    minutes = [r for r in rows if r["phase"] == "MINUTE"]
    require([r["targetSec"] for r in minutes] == list(range(60,1801,60)),"missing minute observations")
    require(last["writersEmpty"] and last["pendingIntents"] == 0 and
            not any(last["ordinaryRisk"].values()) and last["resources"]["db"]["active"]==0,
            "outstanding risk or resources")
    errors = ("account_change_bypass","concurrent_owner","duplicate_algo","duplicate_entry","duplicate_maker",
              "duplicate_order","journal_missing","risk_bypass","stale_evaluation","stale_submit","unreleased_budget",
              "veto_bypass","wrong_owner","wrong_venue")
    counts = last["counts"]
    require(all(counts[k] == 0 for k in errors) and counts["public_reconnect"] == counts["public_disconnect"] > 0
            and min(counts[k] for k in ("entry_posts","lost_ack_filled","ordinary_claim_release",
                                         "protection_during_outage","expired_blocked")) > 0, "soak invariant")
    resources = [r["resources"] for r in minutes]
    require(not any(r["deadlocked"] for r in resources), "deadlock")
    peaks = Counter()
    for row in rows:
        peaks |= Counter(row.get("interval",{}).get("peaks",{}))
    # Only minute aggregates exist. Never take a mean of percentiles or call a minute p95 a whole-run p95.
    stats = {}
    for key in ("journal_prepare","market_processing","single_protection_wait","protection","lock_acquire",
                "lock_held","evaluation_market","submit_mock_venue"):
        slices = [m["interval"]["elapsedMs"][key] for m in minutes if key in m["interval"]["elapsedMs"]]
        if slices:
            stats[key] = dict(minutes=len(slices), n=sum(s["count"] for s in slices),
                              firstMinuteP95=slices[0]["p95"],lastMinuteP95=slices[-1]["p95"],
                              worstMinuteP95=max(s["p95"] for s in slices),maximum=max(s["max"] for s in slices))
    return dict(elapsed_ms=last["elapsedMs"],counts=counts,minutes=len(minutes),peaks=dict(peaks),
                resources={k:dict(first=resources[0][k],last=resources[-1][k],peak=max(r[k] for r in resources))
                           for k in ("heapUsed","lastGcOldUsed","threads","threadsStarted","gcCount","gcMs")},
                closed=rows[-1]["poolClosed"],drained=last["resources"],minute_measurements_ms=stats)


def lines(path,name,prefix):
    return [line[len(prefix):] for line in regular(path/(name+".txt")).decode().splitlines()
            if line.startswith(prefix)]


def quota_summary(rows,verified):
    indexed = unique(rows,("agents","trial","id"))
    expected = {("1",str(i),"1") for i in range(15)} | {
        ("5",str(i),str(j)) for i in range(3) for j in range(1,6)}
    require(indexed.keys() == expected and all(r["uid"] == ("VERIFIED" if verified else "UNKNOWN") for r in rows),
            "different quota scenarios")
    times = ("evaluation","decision","post","protection")
    groups = {}
    for key in ("1","5","repeated"):
        group = [r for r in rows if ("repeated" if int(r["trial"])>=10 else r["agents"]) == key]
        for r in group:
            require((r["status"]=="SENT") == (r["post"]!="NA") == (r["protection"]!="NA"),
                    "wrong quota outcome")
        groups[key] = dict(n=len(group),outcomes=dict(Counter(r["status"] for r in group)),
                           **{k+"_ms":latency(r[k] for r in group if r[k]!="NA") for k in times})
    return groups


def side(path, info):
    def tagged(profile,prefix):
        return [fields(line) for line in lines(path,profile,prefix+" ")]
    engine = info["engine"]
    rows = {k:checked_tsv(path/(k+".tsv")) for k in TABLES}
    for name,n in (("reference",142),("events",687),("samples",1197),("counts",40),("semantics",1197)):
        require(len(rows[name]) == n,"unexpected "+name+" count")
    counts = count_check(rows["samples"],rows["events"],rows["counts"])
    check_against_stages(rows["timing"],rows["stages"])
    keys = GROUP+("trial","agent")
    samples = unique(rows["samples"],keys)
    require(samples.keys()==unique(rows["semantics"],keys).keys(),"missing decision")
    submitted = {k for k,r in samples.items() if r["posts"] == "1"}
    require(submitted == unique(rows["protection"],keys).keys(), "missing protection")
    for name in ("trigger_to_post","post_to_mock_ack","initial_protection"):
        timed = unique([r for r in rows["timing"] if r["stage"] == name],keys)
        require(timed.keys()==submitted, "missing "+name+" observations")
    grouped = group_by(rows["timing"],GROUP+("stage",))
    batch = {}
    for key, raw in counts.items():
        stage = {k[-1]:latency(int(x["elapsed_ns"])/1e6 for x in group)
                 for k,group in grouped.items() if k[:-1] == key}
        if key[0] == "SINGLE":
            mandatory = ["strategy","trigger_evaluation","trigger_to_post","pre_trade_risk"]
            if engine == "V2":
                mandatory.extend(["production_commit","production_risk_local","production_features"])
            require(all(stage.get(k,{}).get("n")==int(raw["legal"]) for k in mandatory), "incomplete stage")
        batch["/".join(key)] = dict(counts={k:int(v) for k,v in raw.items() if k not in GROUP},stages_ms=stage)
    replay = [json.loads(line) for line in lines(path,"history","REPLAY ")]
    require(len(replay)==21 and lines(path,"history","REPLAY_COMPLETE ")==[engine], "incomplete history")
    network = group_by(tagged("transport","TRANSPORT"),("ms",))
    require({int(k[0]):len(v) for k,v in network.items()} == {10:20,25:20,50:5,100:5,500:1,1000:1,3000:1},
            "missing REST latency samples")
    permits = tagged("permits","PERMIT")
    require(len(permits)==3 and all(int(r["first_window"])<=int(r["ordinary"])==50 for r in permits),
            "invalid permit samples")
    books = group_by(tagged("books","PREFILTER_SAMPLE"),("local",))
    outputs = unique(tagged("books","PREFILTER_SYNTHETIC"),("local",))
    require(books.keys()==outputs.keys()==({("0",)} if engine=="V1" else {(str(n),) for n in (0,2,20,40)})
            and all(len(v)==10 for v in books.values()),"incomplete book coverage")
    stats = dict(batch=batch,wall_ms=parsed_wall(tagged("windows","WALL")),
                 transport={k:transport(v) for (k,),v in network.items()},
                 permits=dict(close_ms=latency(row["close_ms"] for row in permits),
                              ahead=[int(r["before_close"]) for r in permits]),
                 quota=quota_summary(tagged("quota","QUOTA"),True),
                 books_ms={k:latency(int(r["elapsed_ns"])/1e6 for r in v) for (k,),v in books.items()})
    if "unknown" in info["profiles"]:
        stats["unknown_uid"]=quota_summary(tagged("unknown","QUOTA"),False)
    if "stall" in info["profiles"]:
        fault = tagged("stall","FAULT_SHADOW")
        require(len(fault)==1 and float(fault[0]["provider_ms"])>=30000 and
                fault[0]["late_ai"]=="discarded" and fault[0]["news"]==fault[0]["chain"]=="blocked",
                "missing slow provider evidence")
        stats["fault"] = fault[0]
    if "soak" in info["profiles"]:
        stats["soak"] = summarize_soak([json.loads(r) for r in lines(path,"soak","SOAK ")])
    return stats,rows,replay,{r["input_output_sha"] for r in outputs.values()}


def folder(name):
    require(re.fullmatch(r"[A-Za-z0-9][A-Za-z0-9_.-]{0,79}",name), "invalid run name")
    directory = LAB/name
    require(directory.is_dir() and directory.absolute() == directory.resolve(),"invalid run directory")
    return directory


def join(before, after):
    old_dir, new_dir = folder(before), folder(after)
    control = read_manifest(old_dir,"V1")
    current = read_manifest(new_dir,"V2")
    require(control["harness_sha256"] == current["harness_sha256"], "different test harness")
    a, first, h1, b1 = side(old_dir,control)
    b, second, h2, b2 = side(new_dir,current)
    require(h1 == h2 and b1 == b2 and len(b1)==1,"history or book output mismatch")
    parity = dict(history=dict(input_crc=h1[0], records=len(h1)-1,sha256=digest(h1),
                               posts=sum(r["posts"] for r in h1[1:])),book_sha256=next(iter(b1)))
    for field in ("events","reference"):
        require(first[field] == second[field],"changed "+field)
        parity[field] = dict(records=len(first[field]),sha256=digest(first[field]))
    for field in ("semantics","protection"):
        parity[field] = compare_records(first[field],second[field])
    chosen = ("case","agents","rest_ms","window_ms","trial","agent","symbol","phase_ms",
              "outcome","decision","risk_check","posts","eligible")
    parity["risk"] = compare_records(*[[{k:r[k] for k in chosen} for r in run["samples"]]
                                       for run in (first,second)])
    for field in ("semantics","protection"):
        original, event = [unique([r for r in run[field] if r["case"] == "WINDOW" and r["agent"]],
                                   GROUP+("trial","agent")) for run in (first,second)]
        shared = {key for key in original if key in event}
        if field=="semantics":
            # The actual risk and order state must also agree on the signals both engines acted on.
            shared &= {k for k,r in unique(first["samples"],GROUP+("trial","agent")).items() if r["posts"]=="1"}
            shared &= {k for k,r in unique(second["samples"],GROUP+("trial","agent")).items() if r["posts"]=="1"}
        require(shared and all(original[key]==event[key] for key in shared),"common window semantics differ")
        parity["shared_window_"+field] = len(shared)
        if field=="protection":
            parity["new_window_posts"] = len(event.keys()-original.keys())
            parity["lost_window_posts"] = len(original.keys()-event.keys())
    report = dict(schema="okx-execution-compare/1",simulated=True,exchange_processing_ms=None,live_fills=None,
                  frozen=before,current=after,manifest_sha256=[digest(control),digest(current)],parity=parity,
                  V1=a,V2=b)
    return json.dumps(report,sort_keys=True,ensure_ascii=False,allow_nan=False,indent=2)+"\n"


def export(before, after, name):
    text = join(before,after)
    directory = fresh(LAB,name)
    (directory/"report.json").write_text(text,encoding="utf-8")
    (directory/"report.sha256").write_text(hashes({"report":text.encode()})["report"]+"\n")


def verify_report(name):
    path = folder(name)
    content = regular(path/"report.json",regular(path/"report.sha256").decode().strip())
    report = json.loads(content)
    require(content == join(report["frozen"],report["current"]).encode(), "recomputed output differs")
    print("OFFLINE_VERIFIED", path, report["parity"]["risk"]["records"], "fixed",
          report["parity"]["protection"]["records"], "protected",
          report["parity"]["history"]["records"],"historical")

