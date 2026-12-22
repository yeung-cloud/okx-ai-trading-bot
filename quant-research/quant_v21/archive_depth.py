"""Extract public OKX file-order data for the fixed January replay cases.

No downloader, credentials or portfolio state. Book files start at UTC midnight,
trade archives at UTC+08 midnight. The last book snapshot verifies reconstruction
and must never be used to make an earlier trading decision.
"""
from collections import defaultdict
from contextlib import ExitStack
from datetime import datetime, timedelta, timezone
from hashlib import sha256
import gzip
import json
import re
import tarfile
import zipfile

from .metrics import require

WIDTH = 900_000
# Decisions between 10s and 15s after these frozen candle closes.
CASES = tuple((coin+"-USDT-SWAP", int(datetime.fromisoformat("2026-01-"+w+":00+00:00").timestamp())*1000, name)
              for coin, times in (
                  ("BTC", ("12T02:15","16T16:15","11T16:30","11T19:45","30T01:45")),
                  ("ETH", ("12T00:00","16T17:00","11T02:00","11T00:45","13T22:15","12T02:15")))
              for w,name in zip(times,("TREND_UP","TREND_DOWN","RANGE_UP","RANGE_DOWN","EXTREME","SIMULTANEOUS")))

# Fingerprints of the exact public daily files used here. Repacking requires new evidence.
PINNED = {
    "BTC-USDT-SWAP-L2orderbook-400lv-2026-01-11.tar.gz":
        "e3affbd86e0103215694d4dbf1773077df416148ab0f5da0d981249dccd44cdf",
    "BTC-USDT-SWAP-L2orderbook-400lv-2026-01-12.tar.gz":
        "2d4cf9a13293bbbe0639a77ebe08e27af242e2683ea150bee945cf90ce17fc26",
    "BTC-USDT-SWAP-L2orderbook-400lv-2026-01-16.tar.gz":
        "fabc91816409d5a306b017eae2fef5954469ec7029e41dd078f9d4e3f49a71d6",
    "BTC-USDT-SWAP-L2orderbook-400lv-2026-01-30.tar.gz":
        "62b34e835af8f2e15211b929376b00340f07356833ea64e754ce0686239c8599",
    "BTC-USDT-SWAP-trades-2026-01-12.zip":
        "71020a229ab3111a5d63147f8ba9f52dcca5ae535d340b181b12926f499e6268",
    "BTC-USDT-SWAP-trades-2026-01-17.zip":
        "f1737f0a02f0e8591421e08ef6f3c780d6868dffcc0f58682bb97affc80960fb",
    "BTC-USDT-SWAP-trades-2026-01-30.zip":
        "483d81ccde55b228bc3dd97bb40f8a57469ba7a895d20e3798aec247d0804da8",
    "ETH-USDT-SWAP-L2orderbook-400lv-2026-01-11.tar.gz":
        "711bc46ddf682a9f2c5c63072da636d44cee7cda7e55731a1ff3273b810c8cea",
    "ETH-USDT-SWAP-L2orderbook-400lv-2026-01-12.tar.gz":
        "990f9d35d08c6ed4b954825ec53adf8620f44916c54299d44d8bf7d6a8bbd8d0",
    "ETH-USDT-SWAP-L2orderbook-400lv-2026-01-13.tar.gz":
        "900570157d514a0b94ab91a19a73469b54d4b9d66c84ee1bef7acd7896ff9a46",
    "ETH-USDT-SWAP-L2orderbook-400lv-2026-01-16.tar.gz":
        "97b47a8b7f318cda02a2ae76e786efc4eb9f7403261559dd5457f853ad06d1e2",
    "ETH-USDT-SWAP-trades-2026-01-11.zip":
        "55ddfa07ffe62e608a5442f6296274eed326febd1a237910f12417b4d7620858",
    "ETH-USDT-SWAP-trades-2026-01-12.zip":
        "892923070893eb6247b76dcfe2d259adb245ff265749689501c1719c942dfee3",
    "ETH-USDT-SWAP-trades-2026-01-14.zip":
        "e726c1f7a55d92fa9fbb530193e237ea2bdc9ab2aee47bf3acdae77795fd7b38",
    "ETH-USDT-SWAP-trades-2026-01-17.zip":
        "6630ea4aa7430f56c68220581c6cc6ab8d953c7220dd8dae8045ce7388128393",
}


def source_groups():
    rows = defaultdict(list)
    for symbol, start, _ in CASES:
        day = datetime.fromtimestamp(start/1000,timezone.utc)
        rows[symbol+"-L2orderbook-400lv-"+day.date().isoformat()+".tar.gz"].append(start)
        rows[symbol+"-trades-"+(day+timedelta(hours=8)).date().isoformat()+".zip"].append(start)
    return dict(rows)


def fingerprint(path):
    h = sha256()
    with path.open("rb") as f:
        for block in iter(lambda: f.read(1 << 20), b""):
            h.update(block)
    return h.hexdigest()


def check_file(path, expected):
    require(not path.is_symlink() and path.is_file() and 0 < path.stat().st_size < 800_000_000
            and fingerprint(path)==expected, "unrecognized archive " + path.name)


def cut_books(lines, symbol, sinks):
    """Stream whole raw intervals, starting and ending with an exchange snapshot."""
    base = b'{"instId":"' + symbol.encode("ascii") + b'","action":"'
    snap = base + b'snapshot"'
    delta = base + b'update"'
    ts = re.compile(rb'"ts":"(\d{13})"')
    active, done, previous = None, set(), -1
    # Daily archive and hash have already been validated. Parse every selected record.
    for raw in lines:
        start = raw.startswith(snap)
        if not start and active is None:
            continue
        require(start or raw.startswith(delta), "unexpected symbol or update in book window")
        obs = ts.search(raw, 0, 128)
        require(obs and len(raw) < 262144 and raw.endswith(b"\n"), "missing book timestamp or invalid frame")
        at = int(obs[1])
        require(at >= previous, "out-of-order depth frame")
        previous = at
        if start:
            if active is not None:
                require(active+WIDTH <= at < active+WIDTH+1000, "missing closing snapshot")
                sinks[active].write(raw)
                done.add(active)
                active = None
            slot = at//WIDTH*WIDTH
            if slot in sinks:
                require(slot not in done and 0 <= at-slot < 1000, "duplicate or late opening snapshot")
                active = slot
        if active is not None:
            require(at < active+WIDTH+1000, "closing snapshot missing")
            sinks[active].write(raw)
    require(done == sinks.keys(), "missing public depth interval")


def cut_trades(lines, symbol, sinks):
    header = lines.readline(256).rstrip(b"\r\n")
    keys = b"instrument_name,trade_id,side,price,size,created_time"
    require(header in (keys,keys+b",source"), "unknown trade archive columns")
    columns = len(header.split(b","))
    prior = -1
    ids = {t:set() for t in sinks}
    sym = symbol.encode("ascii")
    for line in lines:
        fields = line.rstrip(b"\r\n").split(b",")
        require(len(fields)==columns and fields[0]==sym and fields[5].isdigit(), "malformed public trade")
        at = int(fields[5])
        slot = at//WIDTH*WIDTH
        if slot not in sinks:
            continue
        require(at>=prior and fields[1].isdigit() and fields[1] not in ids[slot]
                and len(line)<512 and fields[2] in (b"buy",b"sell"), "out-of-order or repeated trade")
        prior = at
        ids[slot].add(fields[1])
        sinks[slot].write(line)
    require(all(ids.values()), "empty trade interval")


def unit(symbol, at):
    return symbol[:3]+"-"+str(at)


def extract(source, destination):
    require(source.resolve()==source.absolute() and source.is_dir() and not any(destination.iterdir()),
            "use an isolated input and a fresh output directory")
    groups = source_groups()
    require(set(groups)==set(PINNED), "unverified source inventory")
    for name, times in sorted(groups.items()):
        path = source/name
        symbol = name.split('-L2orderbook')[0].split('-trades')[0]
        check_file(path,PINNED[name])
        part = "trades" if name.endswith(".zip") else "books"
        with ExitStack() as stack:
            sinks = {}
            for ts in times:
                target = stack.enter_context((destination/(unit(symbol,ts)+"."+part+".gz")).open("xb"))
                sinks[ts] = stack.enter_context(gzip.GzipFile(filename="",mode="wb",fileobj=target,compresslevel=1,mtime=0))
            if part == "trades":
                with zipfile.ZipFile(path) as z:
                    files = z.infolist()
                    require(len(files)==1 and files[0].filename==name[:-4]+".csv"
                            and 0<files[0].file_size<750_000_000, "unexpected trade member")
                    with z.open(files[0]) as rows:
                        cut_trades(rows,symbol,sinks)
            else:
                with gzip.open(path) as src, tarfile.open(fileobj=src,mode="r|",bufsize=1<<18) as tar:
                    item = tar.next()
                    require(item is not None and item.isfile() and item.name==name[:-7]+".data"
                            and 0<item.size<8_000_000_000, "unexpected book member")
                    with tar.extractfile(item) as frames:
                        cut_books(frames,symbol,sinks)
                    require(tar.next() is None and not src.read(1<<20).strip(b"\0"),"unexpected extra archive data")
        print("OKX_ARCHIVE",name,len(times),flush=True)
    report = dict(schema="okx-public-depth/1",sources=PINNED,windows=CASES,
                  intervals={p.name:fingerprint(p) for p in sorted(destination.iterdir())},
                  order="archive file order",exchangeSequenceAvailable=False,ordersEnabled=False)
    with (destination/"archive.json").open("x") as out:
        json.dump(report,out,sort_keys=True,indent=2)
        out.write("\n")
