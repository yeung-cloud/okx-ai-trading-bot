"""Independent minute-accurate path, expense and benchmark checks. No network."""
import argparse
import csv
import hashlib
import json
from pathlib import Path
from statistics import median

import numpy as np

from check import check_folder, compare, require, timestamp, MINUTE

ROOT = Path(__file__).resolve().parents[2]/'.data'
CACHE = ROOT/'fund'/'challenge'
SWAPS = ['BTC-USDT-SWAP','ETH-USDT-SWAP']
SPOTS = ['BTC-USDT','ETH-USDT']


def original(name):
    p = ROOT/'fund-scout'/(name+'.csv')
    meta = json.loads(p.with_suffix('.quality.json').read_text())
    with p.open('rb') as f:
        require(hashlib.file_digest(f,'sha256').hexdigest() == meta['sha256'], name)
    return np.loadtxt(p,skiprows=1,delimiter=',',usecols=(0,1,2,3,4,5))


def supplementary(meta):
    start=int(timestamp(meta['start']).timestamp())*1000
    end=int(timestamp(meta['endExclusive']).timestamp())*1000
    chunk=[]
    checksum=hashlib.sha256()
    for t in reversed(range(end,start,-300*60000)):
        raw=(CACHE/'raw'/meta['symbol']/'1m'/f'{t}.json').read_bytes()
        checksum.update(raw)
        for r in reversed(json.loads(raw)['data']):
            if int(r[0])>=start:
                require(r[8]=='1','unfinished minute')
                chunk.append(r[:6])
    require(checksum.hexdigest()==meta['sha256'],'supplementary checksum')
    return np.array(chunk,dtype=float)


def validate_path(period,folder,capital,assets):
    start=timestamp(period['start'])
    end=timestamp(period['endExclusive'])
    n=(end-start)//MINUTE
    key=period['key']
    bars={}
    for symbol,data in assets.items():
        idx=np.searchsorted(data[:,0],start.timestamp()*1000)
        bars[symbol]=data[idx:idx+n]
        require(np.array_equal(bars[symbol][:,0],start.timestamp()*1000+60000*np.arange(n)),
                'missing '+symbol)
    scale=period['scale']
    # Spot share count is set once; sales are charged only at the end.
    share=[.5/(bars[s][0,1]*(1+.0005*scale)*(1+.001*scale)) for s in SPOTS]
    spot=sum(bars[s][:,4]*q for s,q in zip(SPOTS,share))
    spot[-1]*=(1-.0005*scale)*(1-.001*scale)
    benchmark=period['benchmark']
    compare(benchmark['returnPct'],100*(spot[-1]-1),key+' benchmark return')
    peak=np.maximum(1,np.maximum.accumulate(spot))
    compare(benchmark['drawdownPct'],100*np.max((peak-spot)/peak),key+' benchmark drawdown')
    day=np.r_[1.,spot[1439::1440]]
    increments=np.diff(day)/day[:-1]
    ratio=increments.mean()*365**.5/increments.std(ddof=1)
    compare(benchmark['sharpe'],ratio,key+' benchmark Sharpe')
    cash=peak=capital
    maxdd=gross=fees=slippage=funding=0.
    timestamps=set()
    with (folder/(key+'.csv')).open() as f:
        for row in csv.DictReader(f):
            symbol=row['symbol']
            i=(timestamp(row['entry'])-start)//MINUTE
            j=(timestamp(row['exit'])-start)//MINUTE
            t=bars[symbol]
            d=1 if row['side']=='long' else -1
            slip=(.0001 if symbol==SWAPS[0] else .0005)*scale
            q=float(row['units'])
            entry=float(row['entryEstimate'])
            exit_price=float(row['exitEstimate'])
            ref=exit_price/(1-d*slip)
            require(t[i,5]>0 and t[j,5]>0 and t[j,3]-1e-7<=ref<=t[j,2]+1e-7,key+' exit range')
            compare(entry,t[i,1]*(1+d*slip),key+' entry')
            edge=q*d*(ref-t[i,1])
            gross+=edge
            slippage+=edge-q*d*(exit_price-entry)
            fees+=q*(entry+exit_price)*.0005*scale
            funding+=float(row['funding'])
            # No expected scheduled settlements in these particular replay paths.
            require(float(row['funding'])==0 and i//480==j//480,key+' needs funding reconstruction')
            for c in t[i:j,4]:
                mark=cash+q*d*(c-entry)-q*entry*.0005*scale
                peak=max(peak,mark)
                maxdd=max(maxdd,1-mark/peak)
            cash+=q*d*(exit_price-entry)-q*(entry+exit_price)*.0005*scale
            peak=max(peak,cash)
            maxdd=max(maxdd,1-cash/peak)
            timestamps.add(row['entry'][:7])
    compare(period['strategy']['drawdownPct'],100*maxdd,key+' minute risk')
    compare(cash-capital,gross-slippage-fees-funding,key+' costs')
    require(period['activeMonths']==len(timestamps),key+' activity')
    return dict(gross=gross,slippage=slippage,fees=fees,net=cash-capital,
                activeMonths=sorted(timestamps),minuteDrawdownPct=maxdd*100)


def run(folder):
    audit=check_folder(folder)
    report=json.loads((folder/'report.json').read_text())
    data={sym:original(sym) for sym in SWAPS+SPOTS}
    outside={sym:np.concatenate([supplementary(m) for m in report['outside'] if m['symbol']==sym])
             for sym in SWAPS+SPOTS}
    for part in report['metrics']:
        k=part['key']
        details=validate_path(part,folder,report['config']['capital'],
                              outside if k in ('earlier','recent') else data)
        audit['periods'][k].update(details)
    audit['independentMonthly']={}
    for policy in ('impulse','retest','exhaustion'):
        observations=[m['diagnostic'][policy] for m in report['monthlyRestarts']]
        audit['independentMonthly'][policy]=dict(
            active=sum(bool(x['trades']) for x in observations),
            positive=sum(x['returnPct']>0 for x in observations),
            medianPct=median(x['returnPct'] for x in observations))
    return audit


if __name__=='__main__':
    p=argparse.ArgumentParser()
    p.add_argument('folder',type=Path)
    print(json.dumps(run(p.parse_args().folder),indent=2,allow_nan=False))
