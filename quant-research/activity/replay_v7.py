"""Independent offline activity study using the unchanged portfolio/risk simulator."""
import argparse
from collections import Counter
import csv
from datetime import date, timedelta
import json
from pathlib import Path
import sys
from tempfile import TemporaryDirectory

import numpy as np

HERE = Path(__file__).resolve().parent
sys.path[:0] = [str(HERE.parent), str(HERE.parent/'challenge')]
from backtest import day_ids, replay, STEP, Market
from exam import START, TEST, END, COUNT, HOME, DATA, checked, minutes, periods, digest, metrics, benchmark
from feed import ROOT, SWAPS, SPOTS, read, iso, utc
from regime import aggregate
from risk import load_config
from study import COLUMNS, write, stamp, save_frozen
from pace import scan, walk

BASE = ROOT/'activity'
PLAN = json.loads((HERE/'plan.json').read_text())
RECENT_END = utc('2026-12-14')
CFG = load_config(HOME/'fund-config.json')


def capped(cfg):
    trade = cfg['trade']
    limit = min(PLAN['riskCapPercent'], trade.get('percent') or 1)
    return dict(cfg,trade=dict(trade,percent=limit))


def inputs():
    path = DATA/'funding.csv'
    source = [checked(path)]
    rules = json.loads((HOME/'instruments.json').read_text())
    funding = {sym:{} for sym in SWAPS}
    with path.open() as f:
        for row in csv.DictReader(f):
            i = (int(row['timestamp_ms'])-START)//60000
            rates = funding[row['symbol']]
            if i in rates or not np.isfinite(float(row['rate'])):
                raise ValueError('invalid settlement')
            rates[i] = float(row['rate'])
    markets, spots = [], []
    for sym in SWAPS+SPOTS:
        main, meta = minutes(sym)
        extra, recent = read(sym,'1m',END,RECENT_END,ROOT/'challenge/raw')
        source.extend([meta,recent])
        bars = np.concatenate((main,extra))
        if sym in SWAPS:
            markets.append(Market.build(sym,aggregate(bars,5),bars,rules[sym],funding[sym]))
        else:
            spots.append(bars[:,[0,3]])
    return markets, spots, day_ids(START,len(spots[0])//5), source


def activity(rows, a, b):
    start, end = date.fromisoformat(a[:10]), date.fromisoformat(b[:10])
    dates = [date.fromisoformat(r['entry'][:10]) for r in rows]
    count = Counter(d.isoformat()[:7] for d in dates)
    months = sorted({(start+timedelta(days=i)).isoformat()[:7] for i in range((end-start).days)})
    breaks = [start-timedelta(days=1), *dates, end]
    return dict(activeMonths=len(count), activeDays=len(set(dates)),
                longestQuietDays=max((y-x).days-1 for x,y in zip(breaks,breaks[1:])),
                monthly={k:count[k] for k in months})


def run(folder, key, title, m, spot, days, signal, left, right, cfg, scale=1):
    result = replay(m,cfg,days,START,left,right,signal,scale)
    rows = result['ledger']
    first, end = iso(START+STEP*left),iso(START+STEP*right)
    path = folder/(key+'.csv')
    with path.open('w',newline='') as f:
        w = csv.DictWriter(f,fieldnames=COLUMNS)
        w.writeheader()
        for row in rows:
            w.writerow(dict(policy=key,**row))
    capital = cfg['capital']
    perf = metrics(result['curve'],capital,1440,len(rows))
    ref = benchmark(spot,left,right,capital,1440,scale)
    output = dict(key=key,period=title,origin=iso(START),start=first,endExclusive=end,
                  strategy=perf,benchmark=ref,config=cfg,scale=scale,
                  **activity(rows,first,end),ledgerSha256=digest(path),
                  perRegime=dict(Counter(r['regime'] for r in rows)),
                  bySymbol=dict(Counter(r['symbol'] for r in rows)),
                  brakes=result['locks'],rejected=result['rejectReasons'],
                  stopOverruns=sum(-r['net']>r['plannedLoss']+1e-8 for r in rows),
                  signalTimes=int(((signal[0]>=left)&(signal[0]<right)).sum()),
                  fees=sum(r['fee'] for r in rows),funding=sum(r['funding'] for r in rows))
    print(key,perf,output['activeMonths'],output['longestQuietDays'],output['rejected'],flush=True)
    return output


def reasons(runs):
    blocked = []
    target = PLAN['coverage']
    for r in runs[:4]:
        s, b = r['strategy'], r['benchmark']
        if s['returnPct']<=0:
            blocked.append(r['period']+' 扣费后未盈利')
        if s['sharpe'] is None or b['sharpe'] is None or s['sharpe']<=b['sharpe']:
            blocked.append(r['period']+' 夏普未胜出')
        if s['drawdownPct']>=b['drawdownPct'] or r['brakes'] or r['stopOverruns']:
            blocked.append(r['period']+' 风险检验未通过')
    main = runs[0]
    if (main['activeMonths']<target['minActiveMonths'] or main['longestQuietDays']>target['maxQuietDays']
        or main['strategy']['trades']<target['minTrades']):
        blocked.append('开仓活跃度未达到本轮研究目标')
    return blocked+['重复使用历史数据，资金费和成交条件有待核实','离线研究，无下单权限']


def idx(s):
    return (utc(s)-START)//STEP


def study(folder):
    m,spot,days,src = inputs()
    pools = [scan(market,days) for market in m]
    folds = [*periods(),(idx('2026-08-01'),COUNT,len(days))]
    target = PLAN['targetPerAssetPerMonth']
    paths,records = {},{}
    for rate in [target,*PLAN['controls']]:
        paths[rate],records[str(rate)] = walk(pools,folds,rate)
    files = ('pace.py','replay_v7.py','plan.json')
    save_frozen(BASE/'freeze.json',dict(plan=PLAN,config=CFG,training=records,original=stamp(),
                code={k:digest(HERE/k) for k in files},sources=[s['sha256'] for s in src]))
    print('Frozen',digest(BASE/'freeze.json'),flush=True)
    signal = paths[target]
    start = (TEST-START)//STEP
    reduced = capped(CFG)
    runs = []
    for key,label,a,b,scale in [
        ('rolling','五年连续',start,COUNT,1),
        ('bear','2022 年',idx('2022-01-01'),idx('2023-01-01'),1),
        ('stress','双倍交易成本',start,COUNT,2),
        ('later','2023 年起',idx('2023-01-01'),COUNT,1),
        ('recent','2026 年 12 月 1 至 13 日',COUNT,len(days),1),
        ('configured','原配置风险',start,COUNT,1)
    ]:
        runs.append(run(folder,key,label,m,spot,days,signal,a,b,CFG if key=='configured' else reduced,scale))
    for rate in PLAN['controls']:
        runs.append(run(folder,'pace'+str(rate),f'频率对照 {rate}',m,spot,days,paths[rate],start,COUNT,reduced))
    funnel = {}
    for sym,p,side in zip(SWAPS,pools,signal[1],strict=True):
        funnel[sym] = {k:int(np.count_nonzero(x[start:COUNT])) for k,x in [
            ('setups',p.raw),('safe',p.qualified),('time',p.side),('selected',side)]}
    write(folder/'report.json',dict(status='BLOCKED',ordersEnabled=False,metrics=runs,
          reasons=reasons(runs),config=reduced,funnel=funnel,freezeSha256=digest(BASE/'freeze.json')))


if __name__ == '__main__':
    parser = argparse.ArgumentParser()
    parser.add_argument('--out',type=Path,default=BASE/'results')
    dest = parser.parse_args().out
    if dest.exists():
        raise SystemExit('Choose a fresh output path')
    dest.parent.mkdir(parents=True,exist_ok=True)
    with TemporaryDirectory(dir=dest.parent) as tmp:
        folder = Path(tmp)/'results'
        folder.mkdir()
        study(folder)
        folder.rename(dest)
