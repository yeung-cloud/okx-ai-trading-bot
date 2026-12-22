"""Run offline from the repo root with PYTHONPATH=quant-research python3 -B -m quant_v2."""
import argparse
import json
from pathlib import Path

from .export import export, verify


def main():
    parser = argparse.ArgumentParser(description="Export or recheck the frozen V1 opportunity set. No orders.")
    commands = parser.add_subparsers(dest="action", required=True)
    write = commands.add_parser("export", help="Replay all nine frozen controls and export into a fresh directory")
    write.add_argument("--out", required=True, type=Path)
    check = commands.add_parser("verify", help="Recompute and compare every file read-only")
    check.add_argument("directory", type=Path)
    options = parser.parse_args()
    result = export(options.out) if options.action == "export" else verify(options.directory)
    print(json.dumps(result, sort_keys=True))


if __name__ == "__main__":
    main()
