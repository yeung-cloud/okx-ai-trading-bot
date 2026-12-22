"""Pinned before/after checks. Only the original A policy is replayed here."""
from datetime import datetime
import gzip
from hashlib import sha256
import json
from pathlib import Path

from .rows import HORIZONS, move

ROOT = Path(__file__).resolve().parents[2]
DATA = ROOT / ".data" / "quant-lab"
V1 = DATA / "20261222-v1"
BASELINE = DATA / "20261222-v1-baseline" / "baseline.json"
BASE_SHA = "115e1f1a5b8efe29746b983b8c3f68e21002f4feb9159019b618fa4be6eb4124"
MANIFEST_SHA = "b67a87661c8c76f1a86a2d9def0c1bba1a7fe05a212307ee0562fdeaa1258edc"
SPLITS = ("training", "validation", "outOfSample", "recent")


def encode(value):
    return json.dumps(value, sort_keys=True, ensure_ascii=False, separators=(",", ":"),
                      allow_nan=False, default=lambda obj: obj.item()).encode("utf-8")


def record_sha(value):
    return sha256(encode(value)).hexdigest()


def checked(path, expected):
    if path.is_symlink() or not path.is_file():
        raise ValueError("expected a regular file: " + path.name)
    data = path.read_bytes()
    if sha256(data).hexdigest() != expected:
        raise ValueError("fingerprint mismatch: " + path.name)
    return json.loads(data)


def records(name):
    with gzip.open(V1 / name, "rt", encoding="utf-8") as stream:
        return [json.loads(line) for line in stream]


def pinned():
    baseline = checked(BASELINE, BASE_SHA)
    manifest = checked(V1 / "manifest.json", MANIFEST_SHA)
    files = {key: value for key, value in baseline["sources"].items()
             if key.startswith("quant-research/quant_lab/")}
    for name, expected in files.items():
        path = ROOT / name
        if path.is_symlink() or sha256(path.read_bytes()).hexdigest() != expected:
            raise ValueError("V1 Python source changed: " + name)
    from quant_lab.study import verify
    if (baseline["schema"] != "okx-v1-before-shadow/1" or verify(V1) != baseline["report"]
            or len(files) != 13 or baseline["fixedDecisions"] != 9487 or baseline["horizonSlots"] != 28461
            or len(baseline["originalLedgersSha256"]) != 9
            or any(manifest.get(k) != h for k, h in baseline["originalLedgersSha256"].items())):
        raise ValueError("baseline and research manifest disagree")
    report = checked(V1 / "report.json", baseline["report"]["reportSha256"])
    return baseline, report


def compare_ledger(before, after):
    """Use ordered, typed values for each field, including the entire risk bracket."""
    if len(before) != len(after) or not before:
        raise ValueError("ledger row count changed")
    names = sorted(before[0])
    if any(sorted(row) != names for rows in (before, after) for row in rows):
        raise ValueError("ledger fields changed")
    fields = {}
    for name in names:
        prior = record_sha([r[name] for r in before])
        current = record_sha([r[name] for r in after])
        if prior != current:
            raise ValueError("ledger changed: " + name)
        fields[name] = dict(before=prior, after=current)
    return dict(matched=len(before), beforeSha256=record_sha(before), afterSha256=record_sha(after),
                fields=fields)


def compare_labels(locked, rows):
    """V1 stores signed moves only. Pair every slot, including flats and missing labels."""
    def key(row, label):
        return int(row["entryIndex"]), row["symbol"], row["baseline"], label

    proof = {}
    for h in HORIZONS:
        prior = record_sha([key(r, r[f"move{h}"]) for r in locked])
        current = record_sha([key(r, move(r[f"return{h}Bps"])) for r in rows])
        if prior != current:
            raise ValueError(f"changed {h}m horizon pairing")
        proof[str(h)] = dict(matched=len(rows), before=prior, after=current)
    return proof


def compare_risk(before, after):
    for field in ("risk", "feePerSide", "slippagePerSide"):
        if record_sha(before[field]) != record_sha(after[field]):
            raise ValueError("changed risk policy: " + field)
    return dict(before=record_sha(before), after=record_sha(after), inputs=before)


def _minute(stamp, origin):
    value = datetime.fromisoformat(stamp)
    if value.utcoffset() is None:
        raise ValueError("missing timezone in archive")
    return (int(value.timestamp()*1000) - origin)//60_000


def reproduce(inputs, report, baseline):
    from quant_lab.legacy import e
    from quant_lab.replay import replay, stats

    policy = report["protocol"]
    rates = {market.symbol: market.slip for market in inputs["markets"]}
    prior_risk = {key: policy[key] for key in ("risk", "feePerSide", "slippagePerSide")}
    current = dict(risk=inputs["config"], feePerSide=.0005, slippagePerSide=rates)
    risk = compare_risk(prior_risk, current)
    paths = {key: tuple(_minute(window[k], e.START) for k in ("start", "endExclusive"))
             for key, window in report["periods"].items()}
    control, = [group["portfolio"] for group in report["groups"] if group["id"] == "A"]
    comparisons = {}
    fixed = {}
    for name, expected in control.items():
        stress = name == "stress" or name.endswith("Stress")
        period = "rolling" if name == "stress" else name.removesuffix("Stress")
        scale = 2 if stress else 1
        left, right = paths[period]
        run = replay(**inputs, chosen=inputs["early"], left=left, right=right, scale=scale)
        filename = f"A.{name}.ledger.jsonl.gz"
        original = records(filename)
        proof = compare_ledger(original, run["ledger"])
        actual = stats(run, inputs["config"]["capital"], scale)
        if record_sha(expected) != record_sha(actual):
            raise ValueError("V1 expense, path or risk metrics changed: " + name)
        proof.update(originalGzipSha256=baseline["originalLedgersSha256"][filename],
                     statsSha256=record_sha(expected), returnPct=actual["returnPct"],
                     drawdownPct=actual["drawdownPct"], scale=scale)
        comparisons[name] = proof
        if name in ("rolling", "recent"):
            fixed[name] = original
    if len(comparisons) != 9:
        raise ValueError("missing V1 account window")
    # Independent reset accounts can have different trade times. Only these
    # two non-overlapping source runs correspond to the fixed decision clock.
    ledger = fixed["rolling"] + fixed["recent"]
    windows = {period: paths[period] for period in SPLITS}
    return ledger, windows, dict(risk=risk, accounts=comparisons)
