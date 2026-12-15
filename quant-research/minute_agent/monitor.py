"""Once-per-minute research observation. There is no broker, order or model client."""
import argparse
import fcntl
import json
from pathlib import Path
from tempfile import TemporaryDirectory
import time
import numpy as np

from signals_v10 import DAY, LABEL, base as e, identify, select
from simulate import MINUTE, PLAN, capped, replay
import observe

STORE = e.ROOT/'minute-agent/paced/monitor'
ORIGIN = observe.ORIGIN
FIRST = observe.FIRST


def window(arrays,cutoff):
    if cutoff%MINUTE or cutoff<FIRST or len(arrays)!=2:
        raise ValueError('invalid window')
    i = (cutoff-ORIGIN)//MINUTE
    n = (i//DAY+2)*DAY
    rules = json.loads((e.HOME/'instruments.json').read_text())
    markets = []
    for sym,raw in zip(e.SWAPS,arrays,strict=True):
        if raw.shape!=(i,5) or not np.isfinite(raw).all() or raw[-1,4]<=0:
            raise ValueError('stale or incomplete input')
        # Empty future indices are never used as observations or fill prices.
        bars = np.full((n,5),np.nan)
        bars[:i] = raw
        markets.append(e.Market.build(sym,e.aggregate(bars,5),bars,rules[sym],{}))
    return markets,e.day_ids(ORIGIN,n//5),i


def inspect(arrays,cutoff):
    markets,days,i = window(arrays,cutoff)
    pools = [identify(m,days) for m in markets]
    first = [select(p,PLAN['pace']) for p in pools]
    later = [select(p,PLAN['latePace']) for p in pools]
    left = (FIRST-ORIGIN)//MINUTE
    # Reconstruct only fully observable 60-minute holding windows. No forced
    # close on restart, and do not treat a possible intervening trade as flat.
    until = max(left,i-60)
    history = replay(markets,days,pools,[s for s,_ in first],capped(e.CFG),ORIGIN,left,i,
                     entry_end=until,late_sides=[s for s,_ in later])
    count = sum(row['entryIndex']//DAY==i//DAY for row in history['ledger'])
    unconfirmed = any(s[until:i].any() for s,_ in first)
    low,high = PLAN['dailyGoal']
    latest = []
    for market,pool,(side,cuts) in zip(markets,pools,later if count>=low else first,strict=True):
        tag = int(pool.regime[i])
        if tag==0:
            raise ValueError('not warmed up')
        candidate = 'NONE'
        if market.feature.blocked[i//5]:
            reason = '状态禁开'
        elif count>=high:
            reason = '已达到当日研究上限'
        elif not pool.eligible[i]:
            reason = '结算、跨日或行情检查未通过'
        elif not pool.side[i]:
            reason = '形态未满足'
        elif not side[i]:
            reason = '未达到本状态的历史门槛'
        elif unconfirmed:
            reason = '上一小时仍有待核算信号，暂不推断可开仓'
        else:
            reason = '仅为研究候选，尚未核算本次仓位、冷却和风险'
            candidate = {1:'LONG',-1:'SHORT'}[int(side[i])]
        threshold = cuts[i//DAY,tag]
        latest.append(dict(symbol=market.symbol,regime=LABEL[tag],reason=reason,
                           score=pool.score[i],threshold=threshold if np.isfinite(threshold) else None,
                           candidate=candidate))
    return dict(status='RESEARCH_ONLY',ordersEnabled=False,latest=latest,
                pendingWindow=unconfirmed,completedToday=count,
                cutoff=e.iso(cutoff),expiresAt=e.iso(cutoff+MINUTE),
                historyStart=e.iso(FIRST),entryCutoffExclusive=e.iso(ORIGIN+until*MINUTE),
                closedEstimates=history['ledger'],brakes=history['locks'],
                estimatedBalance=history['ending'],rejections=history['rejected'],
                source='OKX public minute archive and history-candles')


def once(seed,store):
    before = observe.exchange_time()
    cutoff = before//MINUTE*MINUTE
    cursor = ORIGIN+len(seed[0])*MINUTE
    if cursor>cutoff:
        raise ValueError('clock regression')
    if cursor<cutoff:
        with TemporaryDirectory(dir=store) as temp:
            tail = observe.block(cursor,cutoff,Path(temp))
        seed = [np.concatenate(pair) for pair in zip(seed,tail,strict=True)]
    result = inspect(seed,cutoff)
    checked = observe.exchange_time()
    if checked<before or checked//MINUTE*MINUTE!=cutoff:
        raise ValueError('clock changed during scan')
    result['checkedAt'] = e.iso(checked)
    observe.publish(store/'status.json',result)
    print(result['cutoff'],result['latest'],len(result['closedEstimates']),'historical estimates',flush=True)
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
                if seed is None:
                    seed = observe.load_seed()
                seed = once(seed,STORE)
            except (ValueError,IndexError,KeyError,TypeError,OSError,observe.requests.RequestException) as exc:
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
