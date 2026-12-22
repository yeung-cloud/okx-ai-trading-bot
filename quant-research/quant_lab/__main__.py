"""Run from quant-research with python3 -B -m quant_lab --help."""
import argparse
import json
from pathlib import Path

from .public import SOURCES, ingest


def main(argv=None):
    parser = argparse.ArgumentParser(description="Offline public-data research only. No trading or downloads.")
    commands = parser.add_subparsers(dest="command", required=True)
    inputs = commands.add_parser("ingest", help="Import a Binance UM ZIP or CCXT/OpenBB public JSONL export.")
    inputs.add_argument("--source", choices=sorted(SOURCES), required=True)
    inputs.add_argument("--symbol", required=True, help="OKX USDT swap ID or OpenBB economic series ID")
    inputs.add_argument("--kind", required=True, choices=sorted(set.union(*SOURCES.values())))
    inputs.add_argument("--file", type=Path, required=True)
    inputs.add_argument("--out", type=Path, required=True)
    inputs.add_argument("--sha256", help="Official source digest, e.g. first column of Binance .CHECKSUM")
    timing = inputs.add_mutually_exclusive_group()
    timing.add_argument("--received-ms", type=int, help="Observed Binance ZIP arrival, UTC milliseconds")
    timing.add_argument("--modeled-delay-ms", type=int, help="Explicit historical Binance latency assumption")
    commands.add_parser("audit", help="Reconcile existing V10/V11 ledgers and archived minute prices read-only")
    study_parser = commands.add_parser("study", help="Recompute A-H and preserve the original V10 entry clock")
    study_parser.add_argument("--archive", action="append", type=Path, default=[], help="Archive from ingest")
    study_parser.add_argument("--counterfactuals", type=Path, help="Anonymized historical observations JSONL")
    study_parser.add_argument("--out", type=Path, required=True, help="Fresh output directory")
    check = commands.add_parser("verify", help="Validate an exported research report and all its fingerprints")
    check.add_argument("directory", type=Path)
    args = parser.parse_args(argv)
    if args.command == "ingest":
        metadata = ingest(args.file, args.out, args.source, args.symbol, args.kind, received_ms=args.received_ms,
                          modeled_delay_ms=args.modeled_delay_ms, expected_sha256=args.sha256)
        print(json.dumps({k: v for k, v in metadata.items() if k != "files"}, sort_keys=True))
        return
    from .legacy import audit_direction, verify_code
    from .study import publish, study, verify
    if args.command == "audit":
        audit = verify_code()
        checked = audit_direction.audit()["results"]
        print(json.dumps(dict(status="BLOCKED", ordersEnabled=False, checks=checked["pairChecks"],
                              ledgers=len(checked["periods"]), pitDrift=audit["pitDrift"]), sort_keys=True))
    elif args.command == "verify":
        print(json.dumps(verify(args.directory), sort_keys=True))
    else:
        report = publish(args.out, lambda d: study(d, archives=args.archive, decisions=args.counterfactuals))
        print(json.dumps(dict(path=str(args.out.resolve() / "report.json"), status=report["status"],
                              groups={g["id"]: g["status"] for g in report["groups"]}), sort_keys=True))


if __name__ == "__main__":
    main()
