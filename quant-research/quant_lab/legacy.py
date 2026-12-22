"""Read only frozen V10/V11 inputs. Never invoke their export or download CLIs."""
import csv
import json
from pathlib import Path
import sys

import numpy as np

from .public import digest, MINUTE


ROOT = Path(__file__).resolve().parents[1]
_paths = sys.path.copy()
try:
    # The frozen scripts use sibling imports. Do not leave those directories
    # on a caller's module search path.
    sys.path.insert(0, str(ROOT / "direction_only"))
    import decide
    import book
    import simulate
    import signals_v10
    import risk
    import audit_direction
finally:
    sys.path[:] = _paths


e = decide.e
RESULTS = decide.HOME / "results"
BASE = decide.V10 / "results"
FIRST = (e.TEST - e.START) // MINUTE
END = e.COUNT * 5
PAIR_DIGESTS = {
    "rolling": "b9aa82576790cdc030c366a4e7675f4fe329dd56d429539e3e705cb2f828e197",
    "recent": "cf40ccf3f539614df8fe1647f6d09bfdcd32933be02e12a175c284d02eb93102",
}


def cfg():
    return simulate.capped(e.CFG)


def _read_checked(path, expected):
    if digest(path) != expected:
        raise ValueError("frozen input changed: " + path.name)
    return json.loads(path.read_text())


def check_dependencies(frozen, pit, current):
    drift = {}
    for key, original in frozen.items():
        if current[key] == original:
            continue
        if key not in {"backtest.py", "challenge/study.py"} or pit.get(key) != current[key]:
            raise ValueError("unrecognized dependency change: " + key)
        drift[key] = {"frozen": original, "pit": current[key]}
    return drift


def verify_code():
    lock = _read_checked(decide.HOME / "freeze.json",
                         "c3d9a67657e57bb409bafc294ce0e1d94ce13f6bb4dca7babe338a5c62e92bab")
    old = _read_checked(BASE / "report.json", lock["reference"])
    base = _read_checked(decide.V10 / "freeze.json", old["freezeSha256"])
    pit = _read_checked(e.ROOT / "challenge/pit-v1/frozen.json",
                        "0f9112c7e500f7fae59058fd44978b1da48f4507e4485a1c95136162e9427994")
    report = _read_checked(RESULTS / "report.json",
                           "4af339ddbe33853972e01dd40e495b17e0b8705ea37ed9bdf9d5d91c71149265")
    if (lock["config"] != cfg() or base["sources"] != lock["sources"]
            or any(r["ordersEnabled"] is not False for r in [old, report, lock["plan"], base["plan"]])
            or any(r["status"] != "BLOCKED" for r in (report, old))):
        raise ValueError("changed research controls")
    for folder, contents in (("minute_agent", base), ("direction_only", lock)):
        for name, expected in contents["code"].items():
            if digest(ROOT / folder / name) != expected:
                raise ValueError("changed frozen strategy " + name)
    current = {name: digest(ROOT / name) for name in base["original"]}
    drift = check_dependencies(base["original"], pit["fingerprints"], current)
    if digest(RESULTS / "training.json") != lock["training"]:
        raise ValueError("training record changed")
    for item in json.loads((RESULTS / "training.json").read_text()):
        last = item["lastLabelMinute"]
        if last is not None and last >= item["testMinute"]:
            raise ValueError("unpurged legacy label")
    for part in report["metrics"]:
        if digest(RESULTS / (part["key"] + ".csv")) != part["ledgerSha256"]:
            raise ValueError("V11 result drift")
    for part in old["metrics"]:
        if part["key"] in {"rolling", "stress", "recent"}:
            if digest(BASE / (part["key"] + ".csv")) != part["ledgerSha256"]:
                raise ValueError("changed V10 ledger")
    return dict(pitDrift=drift, sources=lock["sources"], v10ReportSha256=lock["reference"],
                v11ReportSha256=digest(RESULTS / "report.json"), legacyLedgers=len(report["metrics"]))


def read_rows(path):
    with path.open(newline="") as lines:
        return list(csv.DictReader(lines))


def load():
    audit = verify_code()
    markets, spots, days, sources = e.inputs()
    if [s["sha256"] for s in sources] != audit["sources"]:
        raise ValueError("price source drift")
    del spots
    report = json.loads((RESULTS / "report.json").read_text())
    assets = {m.symbol: np.column_stack((e.START + np.arange(len(m.bars))*MINUTE, m.bars)) for m in markets}
    for period, expected in PAIR_DIGESTS.items():
        pair = audit_direction.paired(RESULTS, period, report, assets)
        if pair["sha256"] != expected:
            raise ValueError("frozen opportunity clock drift")
        audit[period] = pair
    del assets
    pairs = {p: read_rows(RESULTS / ("pairs_" + p + ".csv")) for p in PAIR_DIGESTS}
    pools = [signals_v10.identify(m, days) for m in markets]
    early = [signals_v10.select(p, simulate.PLAN["pace"])[0] for p in pools]
    late = [signals_v10.select(p, simulate.PLAN["latePace"])[0] for p in pools]
    for records in pairs.values():
        for row in records:
            n = e.SWAPS.index(row["symbol"])
            i = int(row["entryIndex"])
            if (row["entry"] != e.iso(e.START + i*MINUTE)
                    or row["regime"] != decide.LABEL[pools[n].regime[i]]
                    or early[n][i] != (1 if row["baseline"] == "long" else -1)):
                raise ValueError("regenerated trigger differs")
    audit["funding"] = {
        symbol: dict(observed=v["observed"], gaps=v["observedGapBoundaries"],
                     irregular=len(v["offEightHourGrid"]), last=v["last"])
        for symbol, v in sources[0]["metrics"].items()}
    audit["minuteBars"] = {m.symbol: {"records": len(m.bars), "zeroVolume": int(np.sum(m.bars[:, 4] == 0))}
                           for m in markets}
    audit["legacyExecution"] = "V11_CURRENT_BAR_VOLUME_GATE"
    inputs = dict(markets=markets, days=days, pools=pools, early=early, late=late, config=cfg())
    return inputs, pairs, audit
