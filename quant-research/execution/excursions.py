"""Stress test minute-close risk sampling without assuming same-bar high/low order."""
import csv
import json
from pathlib import Path
import sys

HERE=Path(__file__).resolve().parent
sys.path.insert(0,str(HERE.parent/'challenge'))
from reconcile import original, SWAPS, ROOT


def scenario(rows,prices,extremes):
    peak=1000.
    maxdd=0.
    breach=None
    for num,r in enumerate(rows,1):
        symbol=r['symbol']
        data=prices[symbol]
        start=int(r['entryIndex'])
        end=int(r['exitIndex'])
        units=float(r['units'])
        entry=float(r['entryEstimate'])
        before=float(r['equityBefore'])-units*entry*.0005
        side=1 if r['side']=='long' else -1
        if float(r['funding'])!=0:
            raise ValueError('funding must be applied at the observed settlement minute')
        for k in range(start,end+1):
            if k==end:
                worst=best=float(r['equityAfter'])
            else:
                _,o,h,l,c,_=data[k]
                def nav(p):
                    return before+(p-entry)*units*side
                worst,best=sorted([nav(h),nav(l)]) if extremes else (nav(c),nav(c))
            # Compare only against *prior* peaks; exit minutes use the book value.
            dd=1-worst/peak
            maxdd=max(maxdd,dd)
            if dd>=.15 and breach is None:
                breach=dict(trade=num,barOpenMs=int(data[k,0]),priorPeak=float(peak),
                            equity=float(worst),drawdownPct=float(dd*100))
            peak=max(peak,best)
    return dict(fixedPathMaxPct=float(100*maxdd),firstBreach=breach,peak=float(peak))


if __name__=='__main__':
    with (ROOT/'fund/results/trades.csv').open() as f:
        trades=list(csv.DictReader(f))
    raw={k:original(k) for k in SWAPS}
    base=scenario(trades,raw,False)
    expected=json.loads((ROOT/'fund/results/audit.json').read_text())['pathDrawdownPct']
    if abs(expected-base['fixedPathMaxPct'])>1e-8:
        raise ValueError('close-path verification failed')
    print(json.dumps(dict(close=base,highLow=scenario(trades,raw,True),ordersEnabled=False),indent=2))
