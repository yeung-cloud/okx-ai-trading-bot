"""Fail-closed independent research. Run "freeze" first. No order or model client."""
import argparse
from collections import Counter
import csv
import json
from pathlib import Path
import sys
from tempfile import TemporaryDirectory

import numpy as np

HERE=Path(__file__).resolve().parent
sys.path.insert(0,str(HERE.parent))
from exam import (START, END, COUNT, TEST, DATA, HOME, ROOT, periods, load,
                  digest, load_config, benchmark, metrics)
from feed import read, collect, utc, iso, SWAPS, SPOTS
from regime import aggregate
from backtest import Market, STEP, day_ids, replay
from rules import generate, combine

RAW=ROOT/'challenge'/'raw'
# Keep the pre-PIT ledger and its original fingerprints intact.
BASE=ROOT/'challenge'/'pit-v1'
SCHEMA=json.loads((HERE/'protocol.json').read_text())
RULES=tuple(SCHEMA['candidates'])
CFG=load_config(HOME/'fund-config.json')
COLUMNS=['policy','symbol','entry','exit','side','regime','entryIndex','exitIndex','entryEstimate',
         'exitEstimate','stop','units','leverage','plannedLoss','equityBefore','equityAfter','fee',
         'funding','net','reason','minutes','ambiguous']


def write(path, data):
    path.write_text(json.dumps(data,ensure_ascii=False,indent=2,allow_nan=False,
                               default=lambda x:x.item())+'\n')


def stamp():
    files=[HERE/'protocol.json',HERE/'rules.py',HERE/'study.py',HOME/'fund-config.json',
           HOME/'instruments.json',*(HOME/x for x in ['regime.py','backtest.py','feed.py','exam.py','risk.py']),
           *sorted((HOME/'strategies').glob('*.py'))]
    return {str(f.relative_to(HOME)):digest(f) for f in files}


def save_frozen(path, content):
    if path.exists():
        if json.loads(path.read_text())!=content:
            raise ValueError(f'Frozen record differs: {path}. Preserve this run and use a new protocol.')
        return
    path.parent.mkdir(parents=True,exist_ok=True)
    with path.open('x') as f:
        json.dump(content,f,indent=2,ensure_ascii=False)


def candidates(markets,days):
    sides=[generate(m,days) for m in markets]
    return {key:combine([a[key] for a in sides]) for key in RULES}


def fit(markets,days,signals):
    folds=[]
    for left,split,end in periods():
        results={}
        for key in RULES:
            run=replay(markets,CFG,days,START,left,split,signals[key])
            results[key]={'trades':len(run['ledger']),'score':run['score']}
        ranked=sorted(RULES,key=lambda k:-results[k]['score'])
        choice=next((k for k in ranked if results[k]['score']>0 and results[k]['trades']>=8),'cash')
        folds.append(dict(train=iso(START+left*STEP),test=iso(START+split*STEP),
                          endExclusive=iso(START+end*STEP),selected=choice,best=ranked[0],training=results))
    return folds


def frozen(markets,days,signals,inputs):
    folds=fit(markets,days,signals)
    first=folds[0]
    # Only the first training window may select the fixed outside diagnostic.
    key=first['selected'] if first['selected']!='cash' else first['best']
    plan=dict(protocol=SCHEMA,config=CFG,fingerprints=stamp(),folds=folds,diagnostic=key,
              data=[s['sha256'] for s in inputs])
    save_frozen(BASE/'frozen.json',plan)
    return plan


def walk(folds,signals):
    out=[np.zeros(COUNT,dtype=np.int8) for _ in SWAPS]
    for row,(_,split,end) in zip(folds,periods(),strict=True):
        if row['selected']=='cash':
            continue
        for asset in range(2):
            out[asset][split:end]=signals[row['selected']][1][asset][split:end]
    return combine(out)


def additional(start,end,previous,recent):
    markets=[]
    spots=[]
    records=[]
    rules=json.loads((HOME/'instruments.json').read_text())
    # Use seven previous days strictly as indicator warmup in the recent test.
    warmup=7*1440 if recent else 0
    origin=start-warmup*60000
    for k,sym in enumerate(SWAPS+SPOTS):
        data,meta=read(sym,'1m',start,end,RAW)
        records.append(meta)
        if sym in SWAPS:
            if recent:
                data=np.concatenate((previous[k].bars[-warmup:],data))
            # No historical settlement is imputed. Positions must never cross
            # the regular 8h grid. Unverified off-grid costs prevent admission.
            markets.append(Market.build(sym,aggregate(data,5),data,rules[sym],{}))
        else:
            spots.append(data[:,[0,3]])
    return origin,markets,spots,records


def evaluate(folder,key,label,markets,spots,start,left,right,signal,policy,scale=1,spot_origin=0):
    days=day_ids(start,len(markets[0].feature.candles))
    result=replay(markets,CFG,days,start,left,right,signal,scale=scale)
    rows=result['ledger']
    capital=CFG['capital']
    performance=metrics(result['curve'],capital,1440,len(rows))
    ref=benchmark(spots,left-spot_origin,right-spot_origin,capital,1440,scale)
    with (folder/(key+'.csv')).open('w',newline='') as f:
        w=csv.DictWriter(f,fieldnames=COLUMNS)
        w.writeheader()
        for r in rows:
            k=r['entry'][:7]
            w.writerow(dict(policy=policy[k] if isinstance(policy,dict) else policy,**r))
    return dict(key=key,period=label,start=iso(start+left*STEP),endExclusive=iso(start+right*STEP),
                origin=iso(start),strategy=performance,benchmark=ref,scale=scale,
                activeMonths=len({r['entry'][:7] for r in rows}),brakes=result['locks'],
                rejected=result['rejectReasons'],ledgerSha256=digest(folder/(key+'.csv')),
                perRegime=dict(Counter(r['regime'] for r in rows)),
                fees=sum(r['fee'] for r in rows), funding=sum(r['funding'] for r in rows),
                stopOverruns=sum(-r['net']>r['plannedLoss']+1e-8 for r in rows))


def study(folder,markets,spots,days,signals,plan,inputs):
    if plan['fingerprints']!=stamp() or plan['data']!=[s['sha256'] for s in inputs]:
        raise ValueError('data or study version changed')
    left=(TEST-START)//STEP
    rolling=walk(plan['folds'],signals)
    choices={r['test'][:7]:r['selected'] for r in plan['folds']}
    runs=[]
    for key,title,a,b,scale in [
        ('rolling','五年滚动',left,COUNT,1),
        ('bear','2022 独立起算',(utc('2022-01-01')-START)//STEP,(utc('2023-01-01')-START)//STEP,1),
        ('stress','双倍手续费及滑点',left,COUNT,2)]:
        runs.append(evaluate(folder,key,title,markets,spots,START,a,b,rolling,choices,scale))
    for key,title in zip(RULES,['放量突破','突破回踩','极端回归'],strict=True):
        runs.append(evaluate(folder,key,title,markets,spots,START,left,COUNT,signals[key],key))
    fresh=[]
    for _,a,b in periods():
        summary={}
        for key in RULES:
            r=replay(markets,CFG,days,START,a,b,signals[key])
            summary[key]=metrics(r['curve'],CFG['capital'],1440,len(r['ledger']))
        fresh.append(dict(start=iso(START+a*STEP),diagnostic=summary))
    outside=[]
    for name,begin,test,end in SCHEMA['outside']:
        start,mkt,spot,source=additional(utc(begin),utc(end),markets,name=='recent')
        outside.extend(source)
        n=len(mkt[0].feature.candles)
        subset=candidates(mkt,day_ids(start,n))[plan['diagnostic']]
        runs.append(evaluate(folder,name,('2021 年外部时段' if name=='earlier' else '最近 13 天')+' · 固定规则诊断',
                             mkt,spot,start,(utc(test)-start)//STEP,n,subset,plan['diagnostic'],
                             spot_origin=(utc(begin)-start)//STEP))
    reasons=[]
    for run in runs[:3]:
        a,b=run['strategy'],run['benchmark']
        if not a['trades'] or a['sharpe'] is None:
            reasons.append(run['period']+' 没有足够交易证据')
        elif b['sharpe'] is None or a['sharpe']<=b['sharpe']:
            reasons.append(run['period']+' 夏普率未超过买入持有')
        if a['drawdownPct']>=b['drawdownPct']:
            reasons.append(run['period']+' 最大回撤未改善')
        if any(x['reason']=='DRAWDOWN' for x in run['brakes']):
            reasons.append(run['period']+' 触发回撤锁')
    reasons.extend(['历史资金费率和不同周期行情存在核验缺口',
                    '两个补充区间仅诊断冻结规则，非独立模拟盘成交',
                    '研究版永久禁单，未满足模拟盘验收条件'])
    out=dict(status='BLOCKED',ordersEnabled=False,config=CFG,metrics=runs,reasons=reasons,
             frozenSha256=digest(BASE/'frozen.json'),selection=plan['diagnostic'],outside=outside,
             selectionMonths=dict(Counter(choices.values())),monthlyRestarts=fresh)
    write(folder/'report.json',out)
    for row in runs:
        print(row['key'],row['strategy'],row['activeMonths'],flush=True)


def main():
    p=argparse.ArgumentParser()
    p.add_argument('stage',choices=['download','freeze','evaluate'])
    p.add_argument('--out',type=Path,default=BASE/'results')
    args=p.parse_args()
    if args.stage=='download':
        for _,a,_,b in SCHEMA['outside']:
            if collect(utc(a),utc(b),[(s,'1m') for s in SWAPS+SPOTS],RAW):
                raise SystemExit('Incomplete download')
        return
    if SCHEMA['history']!=[iso(START)[:10],iso(END)[:10]] or utc(SCHEMA['rollingStart'])!=TEST:
        raise ValueError('interval mismatch')
    markets,spots,inputs=load(True)
    days=day_ids(START,COUNT)
    signals=candidates(markets,days)
    plan=frozen(markets,days,signals,inputs)
    print('Frozen',digest(BASE/'frozen.json'),plan['diagnostic'],flush=True)
    if args.stage=='evaluate':
        if args.out.exists():
            raise FileExistsError('provide a new output directory')
        args.out.parent.mkdir(exist_ok=True,parents=True)
        with TemporaryDirectory(dir=args.out.parent) as parent:
            folder=Path(parent)/'results'
            folder.mkdir()
            study(folder,markets,spots,days,signals,plan,inputs)
            folder.rename(args.out)


if __name__=='__main__':
    main()
