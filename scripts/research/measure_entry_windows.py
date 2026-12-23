"""Pair real elapsed windows and simulated per-call delays without contacting a venue.

Run from the repo with PYTHONPATH=quant-research. The test helper uses precompiled copies
of the two engines and a shared simulated broker. Only fixed, isolated entry points run.
"""
import argparse
from concurrent.futures import ThreadPoolExecutor
import itertools
import json
from pathlib import Path
import tempfile

from quant_v21 import runner
from quant_v21.metrics import WIDTHS, digest, latency, require

PHASES = (35, 435, 935, 1435, 1935)
DELAYS = (10, 25, 50, 100)
GRID = set(itertools.product(WIDTHS, PHASES, DELAYS))
VERSIONS = ("V1", "V2")
NS = 1_000_000
FIELDS = set("""version width phase delay closedNs evalNs bookNs postNs finishNs protectedNs
checks approved posts calls signal order reason protected simulation withdrawnAtSend delayNs""".split())
OUTCOMES = ("IN_TIME", "TIMER_MISS", "QUOTE_CHANGED", "EXPIRED", "AFTER_WITHDRAWAL", "LATE_DELIVERY")


def key(item):
    return item["width"], item["phase"], item["delay"]


def sample(item):
    require(set(item) == FIELDS and item["version"] in VERSIONS, "unexpected fields or version")
    require(all(type(item[k]) is int and item[k] >= 0 for k in
                ("width", "phase", "delay", "closedNs", "evalNs", "finishNs", "checks", "posts", "calls", "delayNs"))
            and key(item) in GRID, "invalid inputs or timer")
    require(all(type(item[k]) is bool for k in ("protected", "simulation", "withdrawnAtSend", "approved"))
            and item["simulation"], "expected simulated results")
    width = item["width"] * NS
    require(width <= item["closedNs"] and 0 < item["evalNs"] < item["finishNs"]
            and item["calls"] > 0 and item["delayNs"] >= item["calls"] * item["delay"] * NS,
            "invalid timing or missing delay")
    require(isinstance(item["signal"], str) and item["signal"] and item["checks"] in (0, 1)
            and (not item["approved"] or item["checks"] == 1), "invalid evaluation")
    book, post, protected = (item[k] for k in ("bookNs", "postNs", "protectedNs"))
    require(book is None or type(book) is int and item["evalNs"] <= book <= item["finishNs"], "book timing")
    if item["posts"] == 1:
        require(item["reason"] == "SENT" and item["approved"] and item["protected"]
                and isinstance(item["order"], str) and item["order"] and type(post) is int
                and type(protected) is int and book is not None and book <= post <= protected <= item["finishNs"],
                "unapproved or unprotected post")
        require(item["withdrawnAtSend"] == (post >= item["closedNs"]), "ambiguous send and withdrawal")
        if item["withdrawnAtSend"]:
            require(item["version"] == "V1", "new transport sent a withdrawn signal")
            return "AFTER_WITHDRAWAL"
        return "IN_TIME" if post < width else "LATE_DELIVERY"
    require(item["posts"] == 0 and post is None and protected is None and item["order"] is None
            and not item["withdrawnAtSend"] and not item["protected"], "inconsistent blocked attempt")
    require(item["reason"] in ("ENTRY_SIGNAL_STALE", "ENTRY_SIGNAL_DRIFT"), "unexpected rejection " + item["reason"])
    if item["evalNs"] >= width:
        return "TIMER_MISS"
    return "EXPIRED" if item["reason"] == "ENTRY_SIGNAL_STALE" else "QUOTE_CHANGED"


def summarize(rows):
    results = [sample(row) for row in rows]
    stat = {k: results.count(k) for k in OUTCOMES}
    stat.update(n=len(rows), posted=sum(r["posts"] for r in rows),
                evaluatedInTime=sum(r["evalNs"] < r["width"] * NS for r in rows),
                approved=sum(r["approved"] for r in rows),
                closeLag=latency(r["closedNs"] / NS - r["width"] for r in rows))
    for name in ("evalNs", "bookNs", "postNs", "finishNs", "protectedNs", "delayNs"):
        stat[name[:-2] + "Ms"] = latency(r[name] / NS for r in rows if r[name] is not None)
    return stat


def compare(before, after, grid=GRID):
    tables = {}
    orders = set()
    for v, rows in zip(VERSIONS, (before, after)):
        for row in rows:
            sample(row)
            require(row["version"] == v, "mislabeled trial")
            if row["order"]:
                orders.add(row["order"])
        data = {key(row): row for row in rows}
        require(set(data) == grid and len(data) == len(rows), "unpaired or duplicated trial")
        tables[v] = data
    require(len(orders) == 1, "orders differ or no successful control")
    require(all(tables["V1"][k]["signal"] == tables["V2"][k]["signal"] for k in grid), "decision mismatch")
    return {v: dict(totals=summarize(rows),
                    widths={str(w): summarize([r for r in rows if r["width"] == w]) for w in WIDTHS},
                    delays={str(d): summarize([r for r in rows if r["delay"] == d]) for d in DELAYS},
                    cells={f"{w}-{d}": summarize([r for r in rows if r["width"] == w and r["delay"] == d])
                           for w, d in itertools.product(WIDTHS, DELAYS)})
            for v, rows in zip(VERSIONS, (before, after))}


def inputs():
    script = Path(__file__).absolute()
    java = script.with_name("TimedEntryWindow.java")
    helpers = {**runner.harness(), runner.TEST + "agent/platform/" + java.name: runner.regular(java)}
    code = {v: runner.sources(v) for v in VERSIONS}
    report = dict(frozen=runner.FROZEN, engines={v: digest(runner.hashes(src)) for v, src in code.items()},
                  helpers=runner.hashes(helpers), tools=runner.hashes({f.name: runner.regular(f)
                  for f in (script, Path(runner.__file__), Path(runner.__file__).with_name("metrics.py"))}))
    return code, helpers, report


def measure(version, directory, code, helpers):
    with tempfile.TemporaryDirectory(prefix="simulated-windows-") as folder:
        root = Path(folder).resolve()
        cp = runner.build(root, code, helpers)
        log = runner.execute(root, "windows", ["java", "-Xmx512m", "-XX:ActiveProcessorCount=2",
                             "-Djdk.attach.allowAttachSelf=true", "-Djava.io.tmpdir=" + str(root),
                             "-cp", cp, runner.CLASSES + "agent.platform.TimedEntryWindow", version, "full"], 1100)
        lines = log.read_text().splitlines()
        require(lines.count("CROSS_WINDOW_COMPLETE " + version) == 1, "incomplete test")
        rows = [line[len("CROSS_WINDOW "):] for line in lines if line.startswith("CROSS_WINDOW ")]
        with (directory / (version + ".jsonl")).open("x") as handle:
            handle.writelines(row + "\n" for row in rows)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("action", choices=("run", "verify"))
    parser.add_argument("name")
    args = parser.parse_args()
    run = args.action == "run"
    code, helpers, manifest = inputs()
    if run:
        directory = runner.fresh(runner.LAB, args.name)
        with ThreadPoolExecutor(max_workers=2) as pool:
            work = [pool.submit(measure, v, directory, code[v], helpers) for v in VERSIONS]
            for task in work:
                task.result()
        require(manifest == inputs()[2], "engine or runner changed during execution")
    else:
        require(Path(args.name).name == args.name and args.name not in ("", ".", ".."), "invalid directory")
        directory = runner.LAB / args.name
    files = {v: runner.regular(directory / (v + ".jsonl")) for v in VERSIONS}
    analysis = compare(*([json.loads(r) for r in files[v].splitlines()] for v in VERSIONS))
    report = dict(simulation=True, inputs=manifest, files=runner.hashes(files), analysis=analysis)
    path = directory / "report.json"
    if run:
        with path.open("x") as out:
            json.dump(report, out, indent=2, sort_keys=True, allow_nan=False)
    require(json.loads(runner.regular(path)) == report, "changed measurements")
    for v in VERSIONS:
        print("SIMULATED", v, json.dumps(analysis[v]["totals"], sort_keys=True))
    print("VERIFIED", digest(report))


if __name__ == "__main__":
    main()
