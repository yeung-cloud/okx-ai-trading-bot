"""Read-only research observer. Network access and Telegram are opt-in."""
import argparse
from datetime import datetime, timezone
import fcntl
import json
from pathlib import Path
import sys
import time

# Execute directly as python3 -B quant-research/observer --once.
sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
from feed import ROOT
from snapshot import snapshot
from watcher import Observer
from delivery import process, telegram


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    mode = parser.add_mutually_exclusive_group(required=True)
    mode.add_argument('--once', action='store_true', help='Validate hourly data and render due notes once.')
    mode.add_argument('--watch', action='store_true', help='Stay in the foreground until interrupted.')
    inputs = parser.add_mutually_exclusive_group()
    inputs.add_argument('--public', action='store_true', help='Explicitly use OKX public time and hourly candles.')
    inputs.add_argument('--snapshot-file', type=Path, default=ROOT/'current.json', help='Offline mode, no network.')
    parser.add_argument('--telegram', action='store_true', help='Opt in to private research notices with --public.')
    parser.add_argument('--results', type=Path, default=ROOT/'results')
    parser.add_argument('--out', type=Path, default=ROOT/'observer')
    options = parser.parse_args()
    if options.telegram and not options.public:
        parser.error('--telegram requires --public')
    if options.out.resolve() == options.results.resolve():
        parser.error('use a separate observer output directory to preserve evidence')
    options.out.mkdir(exist_ok=True, parents=True)
    with (options.out/'.observer.lock').open('a') as lock:
        try:
            fcntl.flock(lock, fcntl.LOCK_EX | fcntl.LOCK_NB)
        except BlockingIOError:
            parser.error('another observer holds this output directory')
        observer = Observer(options.results, options.out, lambda: datetime.now(timezone.utc),
                            live_source=snapshot if options.public else None, file=options.snapshot_file)
        last = None
        while True:
            result = observer.tick()
            try:
                result['delivery'] = process(options.out, result, observer.clock, telegram if options.telegram else None)
            except Exception as exc:
                result['delivery'] = {'ERROR': type(exc).__name__}
            key = (result['delivery'], result['status'], result.get('error'), result.get('cutoff'), result['written'])
            if key != last:
                print(json.dumps(result, ensure_ascii=False), flush=True)
                last = key
            if options.once:
                if result['status'] != 'OBSERVATION' or 'ERROR' in result['delivery']:
                    return 1
                if options.telegram and any(k in result['delivery'] for k in
                                            ('UNCONFIGURED', 'RETRY', 'UNKNOWN', 'EXHAUSTED', 'REJECTED')):
                    return 2
                return 0
            # Wake at minute boundaries. Local dates and report times are determined in Dublin.
            time.sleep(60 - (time.time() % 60))


if __name__ == '__main__':
    try:
        raise SystemExit(main())
    except KeyboardInterrupt:
        pass
