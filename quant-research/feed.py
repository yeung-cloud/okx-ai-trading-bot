"""Public data only. Cache unchanged OKX replies separately from derived series."""
import argparse
from concurrent.futures import ThreadPoolExecutor, as_completed
from datetime import datetime, timezone
from hashlib import sha256
import json
from pathlib import Path
from threading import Lock, local
import time

import numpy as np
import requests

ROOT = Path(__file__).resolve().parents[1] / '.data' / 'fund'
API = 'https://www.okx.com/api/v5/market/history-candles'
SWAPS = ('BTC-USDT-SWAP', 'ETH-USDT-SWAP')
SPOTS = ('BTC-USDT', 'ETH-USDT')
BAR = {'5m': 300000, '1H': 3600000, '1Dutc': 86400000, '1m': 60000}
_local = local()
_lock = Lock()
_next = 0.0


def utc(s):
    return int(datetime.fromisoformat(s).replace(tzinfo=timezone.utc).timestamp()*1000)


def iso(ms):
    return datetime.fromtimestamp(int(ms)/1000, timezone.utc).isoformat()


def page(symbol, bar, end, dest):
    global _next
    path = dest / symbol / bar / f'{end}.json'
    if path.exists():
        return path
    path.parent.mkdir(parents=True, exist_ok=True)
    if not hasattr(_local, 'http'):
        _local.http = requests.Session()
    for attempt in range(6):
        try:
            with _lock:
                time.sleep(max(0, _next-time.monotonic()))
                _next = time.monotonic()+0.111
            r = _local.http.get(API, params=dict(instId=symbol, bar=bar, after=end, limit=300),
                                timeout=(6, 16))
            r.raise_for_status()
            obj = r.json()
            if obj.get('code') != '0' or not obj.get('data'):
                raise ValueError(f'empty or error code {obj.get("code")}')
            tmp = path.with_suffix('.part')
            tmp.write_bytes(r.content)
            tmp.replace(path)
            return path
        except (requests.RequestException, ValueError):
            if attempt == 5:
                raise
            time.sleep(2**attempt)


def pages(start, end, bar):
    return range(end, start, -300 * BAR[bar])


def collect(start, end, sources, dest=ROOT):
    jobs = [(s,b,t) for s,b in sources for t in pages(start,end,b)]
    misses = 0
    with ThreadPoolExecutor(max_workers=8) as pool:
        futures = {pool.submit(page,*args,dest):args for args in jobs}
        for n,f in enumerate(as_completed(futures),1):
            try:
                f.result()
            except Exception as e:
                print('Missing', *futures[f], str(e)[:180],flush=True)
                misses += 1
            if n%200==0 or n==len(jobs):
                print(n,'/',len(jobs),'missing',misses,flush=True)
    return misses


def read(symbol, bar, start, end, dest=ROOT):
    records = {}
    h = sha256()
    for t in reversed(pages(start,end,bar)):
        path = dest / symbol / bar / f'{t}.json'
        raw = path.read_bytes()
        h.update(raw)
        for row in json.loads(raw)['data']:
            ts = int(row[0])
            if ts >= t or ts % BAR[bar] or row[8] != '1':
                raise ValueError(f'invalid or unconfirmed {symbol} {bar} {ts} from {path}')
            if ts < start:
                continue
            values = tuple(map(float,row[1:6]))
            if ts in records and records[ts] != values:
                raise ValueError(f'conflicting {symbol} {ts}')
            records[ts] = values
    index = np.arange(start,end,BAR[bar],dtype=np.int64)
    missing = [i for i in index if i not in records]
    if missing:
        raise ValueError(f'{symbol} {bar}: {len(missing)} gaps, first {iso(missing[0])}')
    a = np.array([records[i] for i in index])
    o,hi,lo,c,v = a.T
    if not (np.isfinite(a).all() and (lo>0).all() and (v>=0).all()
            and (lo<=np.minimum(o,c)).all() and (hi>=np.maximum(o,c)).all()):
        raise ValueError(f'{symbol}: invalid OHLCV')
    return a, dict(symbol=symbol, bar=bar, start=iso(start), endExclusive=iso(end),
                   count=len(a), endpoint=API, sha256=h.hexdigest())


if __name__ == '__main__':
    p=argparse.ArgumentParser()
    p.add_argument('--start',default='2021-09-01')
    p.add_argument('--end',default='2026-12-01')
    p.add_argument('--bar',choices=BAR,default='5m')
    p.add_argument('--spot',action='store_true')
    args=p.parse_args()
    start,end=utc(args.start),utc(args.end)
    if start>=end or end>time.time()*1000:
        p.error('use a completed UTC range')
    sources=[(s,args.bar) for s in (SPOTS if args.spot else SWAPS)]
    if collect(start,end,sources):
        raise SystemExit('Incomplete download. Rerun to resume.')
    for sym,bar in sources:
        print(read(sym,bar,start,end)[1])
