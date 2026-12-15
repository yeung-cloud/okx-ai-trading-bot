"""Five-minute V8 research monitor. Append confirmed public bars, never call an account."""
import argparse
import fcntl
import json
from pathlib import Path
from tempfile import TemporaryDirectory, NamedTemporaryFile
import time

import numpy as np
import requests
from rolling import signals, v7
from backtest import day_ids, Market, replay
from feed import SWAPS, utc, iso, ROOT, read, collect
from regime import aggregate, NAMES, UNKNOWN
from snapshot import CLOCK, _public, clock, HOUR

ORIGIN = utc('2026-10-01')
FIRST = utc('2026-12-01')
FORWARD = utc('2026-12-14')
MINUTE = 60000
DAY = 1440*MINUTE
STEP = 5*MINUTE
STORE = v7.BASE/'monitor'


def exchange_time():
    start = time.monotonic()
    with requests.Session() as s:
        now = int(_public(s,CLOCK)[0]['ts'])
    clock(now//HOUR*HOUR,now,int(time.time()*1000),(time.monotonic()-start)*1000)
    return now


def publish(path, result):
    def scalar(value):
        if isinstance(value,np.generic):
            return value.item()
        raise TypeError('invalid status field')
    data = json.dumps(result,ensure_ascii=False,indent=2,allow_nan=False,default=scalar)
    with NamedTemporaryFile('w',dir=path.parent,delete=False) as f:
        f.write(data)
    Path(f.name).replace(path)


def load_seed():
    result = []
    for symbol in SWAPS:
        archive,_ = v7.minutes(symbol)
        extra,_ = read(symbol,'1m',FIRST,FORWARD,ROOT/'challenge/raw')
        result.append(np.concatenate([archive[(ORIGIN-v7.START)//MINUTE:],extra]))
    return result


def block(a,b,folder):
    if collect(a,b,[(s,'1m') for s in SWAPS],folder):
        raise ValueError('missing public candles')
    return [read(s,'1m',a,b,folder)[0] for s in SWAPS]


def update(seed, cutoff, store):
    if cutoff < FORWARD or cutoff%STEP:
        raise ValueError('bad cutoff')
    arrays = [[a] for a in seed]
    for day in range(FORWARD,cutoff,DAY):
        end = min(cutoff,day+DAY)
        if end == day+DAY:
            pair = block(day,end,store/'minutes')
        else:
            # Partial pages are ephemeral so a changing cursor cannot grow the cache indefinitely.
            with TemporaryDirectory(dir=store) as tmp:
                pair = block(day,end,Path(tmp))
        for arr,values in zip(arrays,pair,strict=True):
            arr.append(values)
    return [np.concatenate(a) for a in arrays]


def window(arrays, cutoff):
    # Pad only missing future indices with NaN. No value beyond cutoff can become a price.
    i = (cutoff-ORIGIN)//STEP
    if cutoff%STEP or cutoff<FIRST or len(arrays)!=2:
        raise ValueError('ineligible period')
    n = (i//288+2)*288
    days = day_ids(ORIGIN,n)
    markets = []
    rules = json.loads((v7.HOME/'instruments.json').read_text())
    for symbol,raw in zip(SWAPS,arrays,strict=True):
        if raw.shape!=(i*5,5) or not np.isfinite(raw).all() or raw[-1,4]<=0:
            raise ValueError('stale or incomplete minute stream')
        values = np.full((n*5,5),np.nan)
        values[:len(raw)] = raw
        markets.append(Market.build(symbol,aggregate(values,5),values,rules[symbol],{}))
    return markets, days, i


def inspect(arrays, cutoff):
    markets, days, i = window(arrays, cutoff)
    (idx,sides),_ = signals(markets,days)
    latest = []
    for m,side in zip(markets,sides):
        f = m.feature
        if f.regime[i]==UNKNOWN or not np.isfinite(f.atr[i]):
            raise ValueError('state unavailable')
        latest.append(dict(symbol=m.symbol,regime=NAMES[f.regime[i]],blocked=bool(f.blocked[i]),
                           candidate={0:'NONE',1:'LONG',-1:'SHORT'}[int(side[i])]))
    # Accept only historical entries with all 60 possible holding minutes and the exit bar.
    # Reconstruct the continuous path from December 1; no fake close at a moving window end.
    left = (FIRST-ORIGIN)//STEP
    matured = idx[idx+12<i]
    result = replay(markets,v7.capped(v7.CFG),days,ORIGIN,left,i,(matured,sides))
    return dict(status='RESEARCH_ONLY',ordersEnabled=False,cutoff=iso(cutoff),expiresAt=iso(cutoff+STEP),
                latest=latest,historyStart=iso(FIRST),entryCutoffExclusive=iso(cutoff-12*STEP),
                closedEstimates=result['ledger'],brakes=result['locks'],rejections=result['rejectReasons'],
                estimatedBalance=result['ending'],source='OKX public minute archive and history-candles')


def once(seed, store, inspector=inspect):
    cutoff = exchange_time()//STEP*STEP
    result = inspector(update(seed,cutoff,store),cutoff)
    checked = exchange_time()
    if checked//STEP*STEP!=cutoff:
        raise ValueError('new bar during scan')
    result['checkedAt'] = iso(checked)
    publish(store/'status.json',result)
    print(result['cutoff'],result['latest'],len(result['closedEstimates']),'historical estimates',flush=True)


def main(store=STORE, inspector=inspect):
    parser = argparse.ArgumentParser()
    parser.add_argument('--watch',action='store_true')
    args = parser.parse_args()
    store.mkdir(parents=True,exist_ok=True)
    with (store/'lock').open('a') as lock:
        fcntl.flock(lock,fcntl.LOCK_EX|fcntl.LOCK_NB)
        seed = None
        while True:
            try:
                if seed is None:
                    seed = load_seed()
                once(seed,store,inspector)
            except (ValueError,KeyError,TypeError,IndexError,OSError,requests.RequestException) as e:
                publish(store/'status.json',dict(status='BLOCKED',ordersEnabled=False,error=type(e).__name__))
                if not args.watch:
                    raise
                time.sleep(30)
                continue
            if not args.watch:
                break
            time.sleep(305-time.time()%300)


if __name__ == '__main__':
    main()
