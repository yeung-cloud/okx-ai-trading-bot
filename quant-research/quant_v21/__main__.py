"""Examples in the root README. All outputs are local, simulated and create-only."""
import argparse
from .runner import PROFILES, EXTRA, run


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    commands = parser.add_subparsers(dest="action",required=True)
    for key in ("baseline","current"):
        job = commands.add_parser(key)
        job.add_argument("name",help="new folder name inside .data/quant-lab")
        job.add_argument("--profiles",nargs="+",choices=PROFILES+(EXTRA if key == "current" else ()),
                         default=PROFILES if key == "baseline" else PROFILES+("unknown","stall"))
    compare = commands.add_parser("compare")
    compare.add_argument("before")
    compare.add_argument("after")
    compare.add_argument("name")
    verify = commands.add_parser("verify")
    verify.add_argument("name")
    options = parser.parse_args()
    if options.action in ("baseline","current"):
        run("V1" if options.action == "baseline" else "V2",options.name,options.profiles)
    else:
        from .report import export, verify_report
        if options.action == "compare":
            export(options.before,options.after,options.name)
        verify_report(options.name)


if __name__ == "__main__":
    main()
