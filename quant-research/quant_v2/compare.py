"""Reproduce the two offline runs and distinguish their evidence from execution parity."""
import argparse
from collections import Counter
from datetime import datetime, timedelta, timezone
from hashlib import sha256
import json
import math
import os
from pathlib import Path
import re
import subprocess
from tempfile import TemporaryDirectory

from .export import verify as verify_inputs
from .freeze import DATA, ROOT, compare_ledger, encode, pinned, record_sha, records
from .rows import HORIZONS


BEFORE = DATA / "20261222-v2-input"
SHADOW = DATA / "20261222-v2"
JAVA = "src/main/java/com/example/quant/"
RESEARCH = JAVA + "research/shadow/"
ENTRY = "com.example.quant.research.shadow.offline.ShadowReplay"
SOURCE = {
    RESEARCH+"math/ProbabilityEngine.java": "fe5c1c4bfaec662200336ba6f002f0aaa9ff6093db6e3275c8675fc216a7a121",
    RESEARCH+"math/EdgeEngine.java": "3755ac94f1ca796e7ae5e83572cc2ac4e193cc14c8ac65d3f3a9cae436cbcb2a",
    RESEARCH+"ShadowPortfolio.java": "a624e58e857ff28f094deabfaa76669fbba4806ba8712ea09f543d11e9d0d2b3",
    RESEARCH.replace("/main/", "/test/")+"offline/ShadowReplay.java":
        "9414ec15ab8dea427a3a02f43581aad2e3603ebc406cba731fac4cf562431f91",
}
# V2.1 fixed the overlap of BTC/ETH pair windows. Keep the exact older V2.0
# source outside both production and test compilation, only for the frozen replay.
PORTFOLIO = RESEARCH + "ShadowPortfolio.java"
FROZEN_PORTFOLIO = Path(__file__).parent / "reference" / "ShadowPortfolio.java.txt"
CURRENT_SOURCE = {**SOURCE, PORTFOLIO: "d48e94998cae82ed94ae9545cb127e838e783d04b430d9531cce0bceb42732f7"}

# Only these already cached artifacts are placed on the replay class path.
JACKSON = {
    "core/jackson-databind": "0f99ff7719eef3ee85608b3dee6ecf3c698003fe9d6e34eabbfabccdc9b5ac2c",
    "core/jackson-annotations": "f204ebbd552614a22b8531ffe350d47f8fd42c45bb60517c07974dc27a5a1dd3",
    "core/jackson-core": "8dc9210dd285db366f45f518dd1e6a9ccfeb0f1a8e184a899fe96d29edf1fd94",
    "datatype/jackson-datatype-jsr310": "472498cbba2726012ff82f86fc8feef9593663bda1a695a17db804a63fa733ff",
}
REPORT_SHA = "6db30342a8314f77094775bd199964be3f35ee3cfdcf5f34e4d89edd994b4ddb"
TRACE_SHA = "e5b31f1c927ee99c86f355dbaa72f3cf5ac819643a8727c92362387b61deb47a"
DAY = timedelta(days=1)


def content(path, expected):
    if path.is_symlink() or not path.is_file():
        raise ValueError("expected a regular file: " + path.name)
    data = path.read_bytes()
    if sha256(data).hexdigest() != expected:
        raise ValueError("reference changed: " + path.name)
    return data


def compare_sources(before, after):
    changed = {k: dict(before=before[k], after=after[k]) for k in before.keys() & after.keys()
               if before[k] != after[k]}
    return dict(frozen=len(before), current=len(after), beforeSha256=record_sha(before),
                afterSha256=record_sha(after), modified=changed, added=sorted(after.keys()-before.keys()),
                removed=sorted(before.keys()-after.keys()))


def allow_classes(classes):
    observed = {name.split("$", 1)[0] for name in classes}
    expected = {name.split("/java/", 1)[1][:-5].replace("/", ".") for name in SOURCE}
    if observed != expected:
        raise ValueError("unexpected application classes in replay")
    return sorted(observed)


def replay_sources():
    current = {p: content(ROOT / p, digest) for p, digest in CURRENT_SOURCE.items()}
    frozen = {p: content(FROZEN_PORTFOLIO if p == PORTFOLIO else ROOT / p, digest)
              for p, digest in SOURCE.items()}
    return frozen, current


def java_recheck():
    """Verify both compilations against the same prediction bytes and full report."""
    frozen, current = replay_sources()
    return _run_replay(frozen, SOURCE), _run_replay(current, CURRENT_SOURCE)


def _run_replay(sources, hashes):
    toolchain = Path("/usr/lib/jvm/java-17-openjdk-amd64/bin")
    cache = Path.home() / ".m2/repository/com/fasterxml/jackson"
    dependencies = []
    for key, digest in JACKSON.items():
        path = cache / key / "2.15.4" / (Path(key).name+"-2.15.4.jar")
        content(path, digest)
        dependencies.append(str(path))
    with TemporaryDirectory(prefix="quant-v2-") as isolated:
        root = Path(isolated)
        files = []
        for source in hashes:
            path = root / Path(source).name
            path.write_bytes(sources[source])
            files.append(path.name)
        env = {"LANG": "C.UTF-8", "PATH": str(toolchain)}
        subprocess.run([toolchain/"javac", "-proc:none", "-d", ".", "-cp", os.pathsep.join(dependencies),
                        *files], cwd=root, check=True, env=env)
        result = subprocess.run([toolchain/"java", "-Xmx512m", "-verbose:class", "-cp",
                                 os.pathsep.join([".", *dependencies]), ENTRY, "verify", BEFORE, SHADOW],
                                cwd=root, check=True, capture_output=True, text=True, env=env)
        loaded = re.findall(r"(com\.example\.quant\.[\w.$]+)(?:/0x\w+)? source:", result.stdout)
        allowed = allow_classes(loaded)
        if "reportSha256="+REPORT_SHA not in result.stdout or "predictionsSha256="+TRACE_SHA not in result.stdout:
            raise ValueError("Java shadow output changed")
    return dict(sourceSha256=hashes, cachedJackson2154Sha256=JACKSON, loadedApplicationClasses=allowed,
                runtime="isolated JDK 17", verifiedReportSha256=REPORT_SHA, verifiedPredictionsSha256=TRACE_SHA,
                productionExecutorLoaded=False, productionExecutionEquivalence="NOT_TESTED")


def timestamp(value):
    return datetime.fromisoformat(value.replace("Z", "+00:00"))


def audit_pair(source, prediction):
    entry = timestamp(prediction["at"])
    if (int(entry.timestamp()*1000) != source["entryMs"] or prediction["symbol"] != source["symbol"]
            or prediction["programSide"] != source["baseline"].upper()
            or prediction["regime"] != source["regime"].upper() or prediction["eligible"] != source["eligible"]
            or prediction["period"] != source["period"]):
        raise ValueError("shadow opportunity mismatch")
    for h in HORIZONS:
        point = prediction["windows"][str(h)]
        past = point["trainedThrough"]
        direction = point["direction"]
        expected = (direction if source["eligible"] and direction in ("LONG", "SHORT")
                    else source["baseline"].upper())
        outcome = point["outcome"]
        if (timestamp(point["availableAt"]) != entry + timedelta(minutes=h+1)
                or (past is not None and timestamp(past) >= entry) or point["retained"] != expected
                or outcome["moveBps"] != source[f"return{h}Bps"]
                or outcome["fundingBps"] != source[f"funding{h}Bps"]
                or (outcome["known"] is None) != (outcome["moveBps"] is None or outcome["fundingBps"] is None)
                or (outcome["noSettlement"] is None) != (outcome["moveBps"] is None)):
            raise ValueError("invalid visibility, funding or protected direction")


def _means(rows):
    paired = [(side, r) for side, r in rows if r["mathBps"] is not None]
    active = [r for side, r in paired if side != "FLAT"]
    full = [r for _, r in rows]
    model = [r for _, r in paired]

    def average(data, key):
        return math.fsum(r[key] for r in data)/len(data) if data else None

    return dict(scored=len(rows), paired=len(paired), flat=len(model)-len(active),
                programMeanBps=average(model, "programBps"), mathMeanBps=average(model, "mathBps"),
                mathStressMeanBps=average(model, "stressBps"), nonFlat=len(active),
                nonFlatMeanBps=average(active, "mathBps"), nonFlatProgramMeanBps=average(active, "programBps"),
                originalMeanBps=average(full, "programBps"), retainedMeanBps=average(full, "retainedBps"),
                changed=sum(r["retainedChanged"] for r in full),
                improved=sum(r["retainedBps"] > r["programBps"] for r in full),
                worsened=sum(r["retainedBps"] < r["programBps"] for r in full))


def stats(pairs, horizon, cutoff):
    immature = unpriced = unknown = 0
    known, scenario = [], []
    for _, audit in pairs:
        p = audit["windows"][str(horizon)]
        outcome = p["outcome"]
        if timestamp(p["availableAt"]) >= cutoff:
            immature += 1
        elif outcome["moveBps"] is None:
            unpriced += 1
        else:
            scenario.append((p["direction"], outcome["noSettlement"]))
            if outcome["known"] is None:
                unknown += 1
            else:
                known.append((p["direction"], outcome["known"]))
    return dict(immature=immature, missingPrice=unpriced, unknownFunding=unknown,
                known=_means(known), noSettlementScenario=_means(scenario))


def time_window(pairs, end, archive_end):
    start = end - 30*DAY
    right = min(end, archive_end)
    subset = [(r, p) for r, p in pairs if start <= timestamp(p["at"]) < right]
    days = max(0, (right-start).days)
    return dict(start=start.isoformat(), endExclusive=end.isoformat(), coveredDays=days, missingDays=30-days,
                opportunities=len(subset), activeDays=len({timestamp(p["at"]).date() for _, p in subset}),
                periods=dict(Counter(r["period"] for r, _ in subset)),
                windows={str(h): stats(subset, h, right) for h in HORIZONS})


def controls(report, comparison):
    from quant_lab.legacy import cfg, decide, simulate, verify_code
    audit = verify_code()
    frozen = json.loads((decide.V10/"freeze.json").read_text())
    before = dict(policy=frozen["plan"], risk=report["protocol"]["risk"],
                  sources=report["audit"]["sources"], regimes=report["protocol"]["activeRegimes"],
                  horizons=report["protocol"]["horizonsMinutes"])
    after = dict(policy=simulate.PLAN, risk=cfg(), sources=audit["sources"],
                 regimes=[decide.LABEL[index] for index in decide.TAGS], horizons=list(HORIZONS))
    if (before != after or comparison["risk"]["before"] != comparison["risk"]["after"]
            or comparison["risk"]["inputs"]["risk"] != after["risk"]):
        raise ValueError("risk, thresholds or historical inputs changed")
    return dict(beforeSha256=record_sha(before), afterSha256=record_sha(after),
                policy=after["policy"], historicalSources=after["sources"],
                effectiveRiskAndCost=comparison["risk"],
                v10ReportSha256=audit["v10ReportSha256"], v11ReportSha256=audit["v11ReportSha256"],
                legacyException=audit["pitDrift"])


def generate():
    # Recompute all nine accounts before inspecting exported fields, then recheck
    # the actual shadow program without the trading application on its class path.
    verify_inputs(BEFORE)
    baseline, report = pinned()
    comparison = json.loads((BEFORE/"comparison.json").read_bytes())
    isolated, current = java_recheck()
    shadow = json.loads(content(SHADOW/"report.json", REPORT_SHA))
    decisions = [json.loads(line) for line in content(BEFORE/"opportunities.jsonl",
                                                     shadow["sourceSha256"]).splitlines()]
    traces = [json.loads(line) for line in content(SHADOW/"predictions.jsonl", TRACE_SHA).splitlines()]
    pairs = list(zip(decisions, traces, strict=True))
    for row, trace in pairs:
        audit_pair(row, trace)
    ledger = records("A.rolling.ledger.jsonl.gz") + records("A.recent.ledger.jsonl.gz")
    fixed = compare_ledger(ledger, [row["ledger"] for row in decisions])
    before = {p: d for p, d in baseline["sources"].items() if p.startswith(JAVA) and p.endswith(".java")}
    after = {path.relative_to(ROOT).as_posix(): sha256(path.read_bytes()).hexdigest()
             for path in (ROOT/JAVA).rglob("*.java") if path.is_file() and not path.is_symlink()}
    if any(after.get(p) != digest for p, digest in CURRENT_SOURCE.items() if p.startswith(JAVA)):
        raise ValueError("research source changed during replay")
    archive_end = timestamp(report["periods"]["recent"]["endExclusive"])
    oos_end = timestamp(report["periods"]["outOfSample"]["endExclusive"])
    return dict(
        schema="shadow-frozen-comparison/v1", mode="SHADOW", ordersEnabled=False, autoPromote=False,
        sourceSha256=shadow["sourceSha256"], baselineSha256=comparison["baselineSha256"], inputManifestSha256=shadow["inputManifestSha256"],
        baselineGitReference=baseline["gitBase"], frozenControl=controls(report, comparison),
        protected=sum(not row["eligible"] for row in decisions), clockMatches=len(pairs),
        ledger=fixed, signedHorizonPairs=comparison["signedHorizonPairs"],
        independentAccountRestarts=shadow["baseline"]["accounts"],
        asOf="2026-12-22T00:00:00Z", priceArchiveEndExclusive=archive_end.isoformat(),
        fundingArchiveEndExclusive=oos_end.isoformat(),
        requested30d=time_window(pairs, datetime(2026, 12, 22, tzinfo=timezone.utc), archive_end),
        latestPrice30d=time_window(pairs, archive_end, archive_end),
        lastFullOos30d=time_window(pairs, oos_end, archive_end),
        javaSourceComparison=dict(compare_sources(before, after), currentResearchRun=current),
        isolatedResearchRun=isolated,
        evidence=dict(
            before="V1 A rolling and recent research accounts, no production fills.",
            after="Same A replay under pinned policy, before considering independent shadow forecasts.",
            historicalExecution=report["protocol"]["execution"],
            observable="32 V1 fields including timestamps, stops, targets, units, leverage and modeled costs.",
            unavailable="Order queue, actual latency, market impact, L2 sweeps and exchange fills.",
            model="Shadow directions are fixed-window counterfactuals only. No position or risk controls are changed.",
            split="Prequential OOS using only earlier mature labels. Last 30d end at the named exclusive UTC boundary.",
            funding="No-settlement scenario is separate. Unobserved funding is not a zero payment.",
            classes="Current Java source deltas are inventoried. The production executor and exchange are not replayed."),
        marketCoverage=dict(publicInputs=report["audit"]["publicInputs"],
                            candidateFeatures=report["audit"]["candidateFeatures"],
                            historicalL2=shadow["availability"]["historicalL2"],
                            historicalAi=shadow["availability"]["historicalAi"]))


def verify_snapshot(directory, current, snapshot_sha):
    """Strict by default. A trusted historic digest can attest the old Java inventory.

    The independently compiled research classes, inputs, history and outcomes
    must still reproduce byte for byte. Always disclose any later source drift.
    """
    data = encode(current)+b"\n"
    expected = sha256(data).hexdigest() if snapshot_sha is None else snapshot_sha
    original = content(directory/"compare.json", expected)
    content(directory/"compare.sha256", sha256((expected+"\n").encode()).hexdigest())
    if original == data:
        return True
    historic = json.loads(original)
    # Historical inventories created before dual compilation have no such field.
    # For newer snapshots only the Java file list may differ, never the replay proof.
    proof = "currentResearchRun"
    recorded = historic["javaSourceComparison"]
    if proof in recorded and recorded[proof] != current["javaSourceComparison"].get(proof):
        raise ValueError("current research replay evidence changed")
    if snapshot_sha is None or encode(dict(current, javaSourceComparison=recorded))+b"\n" != original:
        raise ValueError("historical replay evidence changed")
    return False


def main():
    parser = argparse.ArgumentParser(description="Recompute the pinned V1 and shadow V2 before/after comparison.")
    parser.add_argument("operation", choices=("export", "verify"))
    parser.add_argument("directory", type=Path)
    parser.add_argument("--snapshot-sha256", help="Trusted historical comparison SHA for verify only. "
                        "Disclose later Java source changes separately from the exact replay.")
    args = parser.parse_args()
    if args.snapshot_sha256 is not None and (args.operation != "verify" or not re.fullmatch("[0-9a-f]{64}", args.snapshot_sha256)):
        parser.error("--snapshot-sha256 requires verify and a trusted lowercase SHA-256")
    output = args.directory
    if output.is_symlink() or (output.exists() if args.operation == "export" else not output.is_dir()):
        parser.error("export requires a new directory, verify requires an existing directory")
    report = generate()
    payload = encode(report)+b"\n"
    digest = sha256(payload).hexdigest()
    match = True
    if args.operation == "export":
        files = {"compare.json": payload, "compare.sha256": (digest+"\n").encode()}
        output.mkdir(exist_ok=False)
        for name, data in files.items():
            with (output/name).open("xb") as stream:
                stream.write(data)
    else:
        match = verify_snapshot(output, report, args.snapshot_sha256)
    print(json.dumps(dict(sha256=args.snapshot_sha256 or digest, matched=report["clockMatches"], ordersEnabled=False,
                          currentJavaSourcesMatchSnapshot=match,
                          currentJavaModified=len(report["javaSourceComparison"]["modified"]))))


if __name__ == "__main__":
    main()
