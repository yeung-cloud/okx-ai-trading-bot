"""Observe the original signal time and the side decision without any broker connection."""
import argparse
import fcntl
import json
import time
from pathlib import Path
from tempfile import TemporaryDirectory

import numpy as np
from decide import e,DAY,LABEL,MINUTE,PLAN,POLICY,HOME,decide,capped
from book import replay
import observe

# Enough prehistory for the 180-day fits, 28-day screening and weekly alignment.
ORIGIN = e.utc('2026-04-01')
FIRST = observe.FIRST
STORE = HOME/'monitor'


def archive():
    data = []
    for sym in e.SWAPS:
        past,_ = e.minutes(sym)
        extra,_ = e.read(sym,'1m',FIRST,observe.FORWARD,e.ROOT/'challenge/raw')
        data.append(np.concatenate([past[(ORIGIN-e.START)//MINUTE:],extra]))
    return data


def window(arrays,cutoff):
    if cutoff%MINUTE or cutoff<FIRST or len(arrays)!=2:
        raise ValueError('invalid window')
    i = (cutoff-ORIGIN)//MINUTE
    n = (i//DAY+2)*DAY
    markets = []
    rules = json.loads((e.HOME/'instruments.json').read_text())
    for sym,raw in zip(e.SWAPS,arrays,strict=True):
        if raw.shape!=(i,5) or not np.isfinite(raw).all() or raw[-1,4]<=0:
            raise ValueError('stale input')
        bars = np.full((n,5),np.nan)
        bars[:i] = raw
        markets.append(e.Market.build(sym,e.aggregate(bars,5),bars,rules[sym],{}))
    return markets,e.day_ids(ORIGIN,n//5),i


def inspect(arrays,cutoff):
    markets,days,i = window(arrays,cutoff)
    pools,first,late,choices,_ = decide(markets,days,ORIGIN,i)
    selected = choices[POLICY['primary']]
    left = (FIRST-ORIGIN)//MINUTE
    until = max(left,i-60)
    history = replay(markets,days,pools,first,late,selected,capped(e.CFG),ORIGIN,left,i,entry_end=until)
    count = sum(r['entryIndex']//DAY==i//DAY for r in history['ledger'])
    pending = any(s[until:i].any() for s in first)
    low,high = PLAN['dailyGoal']
    latest = []
    for m,p,active,side in zip(markets,pools,late if count>=low else first,selected,strict=True):
        tag = int(p.regime[i])
        if tag==0:
            raise ValueError('state unavailable')
        original = proposed = 'NONE'
        if m.feature.blocked[i//5]:
            reason = '状态禁开'
        elif count>=high:
            reason = '到达原有当日上限'
        elif not active[i]:
            reason = '原规则没有入场信号'
        elif pending:
            reason = '上个小时的仓位尚未完成核算'
        else:
            original = 'LONG' if active[i]>0 else 'SHORT'
            proposed = 'LONG' if side[i]>0 else 'SHORT'
            reason = '仅显示方向，尚未经过完整仓位和风险检查'
        latest.append(dict(symbol=m.symbol,regime=LABEL[tag],original=original,
                           proposed=proposed,reason=reason))
    return dict(status='RESEARCH_ONLY',ordersEnabled=False,latest=latest,cutoff=e.iso(cutoff),
                expiresAt=e.iso(cutoff+MINUTE),entryCutoffExclusive=e.iso(ORIGIN+until*MINUTE),
                closedEstimates=history['ledger'],estimatedBalance=history['ending'],
                rejections=history['rejected'],brakes=history['locks'])


def once(seed,store):
    before = observe.exchange_time()
    cutoff = before//MINUTE*MINUTE
    cursor = ORIGIN+len(seed[0])*MINUTE
    if cursor>cutoff:
        raise ValueError('clock regression')
    if cursor<cutoff:
        with TemporaryDirectory(dir=store) as tmp:
            tail = observe.block(cursor,cutoff,Path(tmp))
        seed = [np.concatenate(pair) for pair in zip(seed,tail,strict=True)]
    result = inspect(seed,cutoff)
    after = observe.exchange_time()
    if after<before or after//MINUTE*MINUTE!=cutoff:
        raise ValueError('bar changed during scan')
    result['checkedAt'] = e.iso(after)
    observe.publish(store/'status.json',result)
    print(result['cutoff'],result['latest'],len(result['closedEstimates']),flush=True)
    return seed


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument('--watch',action='store_true')
    args = parser.parse_args()
    STORE.mkdir(parents=True,exist_ok=True)
    with (STORE/'lock').open('a') as lock:
        fcntl.flock(lock,fcntl.LOCK_EX|fcntl.LOCK_NB)
        seed = None
        while True:
            try:
                seed = once(archive() if seed is None else seed,STORE)
            except (ValueError,KeyError,IndexError,TypeError,OSError,observe.requests.RequestException) as exc:
                observe.publish(STORE/'status.json',dict(status='BLOCKED',ordersEnabled=False,error=type(exc).__name__))
                if not args.watch:
                    raise
                time.sleep(10)
                continue
            if not args.watch:
                break
            time.sleep(63-time.time()%60)


if __name__=='__main__':
    main()
