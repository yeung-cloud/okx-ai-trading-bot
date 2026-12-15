"""Offline replication with new time and cross-market confirmation checks."""
import argparse
import csv
import hashlib
import json
from pathlib import Path
import sys
from tempfile import TemporaryDirectory

import numpy as np

HERE=Path(__file__).resolve().parent
sys.path[:0]=[str(HERE.parent),str(HERE.parent/'challenge')]

import study
from exam import (START,END,TEST,COUNT,HOME,ROOT,minutes,metrics,periods,digest,
                  DATA,checked,load_config)
from backtest import STEP,day_ids,replay,Market
from feed import utc,iso,SPOTS,SWAPS,read,collect
from regime import aggregate
from rules import combine
from signals import candidates

BASE=ROOT/'execution'
PLAN=json.loads((HERE/'protocol.json').read_text())
CFG=load_config(HOME/'fund-config.json')
VARIANTS=PLAN['variants']
EARLY,BEGIN,LAST=map(utc,PLAN['priorWindow'])


def inputs(previous=False):
    mt,spots,s5,source=[],[],[],[]
    rules=json.loads((HOME/'instruments.json').read_text())
    carry={k:{} for k in SWAPS}
    if not previous:
        f=DATA/'funding.csv'
        source.append(checked(f))
        with f.open() as stream:
            for row in csv.DictReader(stream):
                index=(int(row['timestamp_ms'])-START)//60000
                rates=carry[row['symbol']]
                if index in rates or not np.isfinite(float(row['rate'])):
                    raise ValueError('invalid settlement data')
                rates[index]=float(row['rate'])
    for s in SWAPS+SPOTS:
        if previous:
            a,meta=read(s,'1m',EARLY,LAST,BASE/'raw')
        else:
            a,meta=minutes(s)
        source.append(meta)
        five=aggregate(a,5)
        if s in SWAPS:
            mt.append(Market.build(s,five,a,rules[s],carry[s]))
        else:
            spots.append(a[:,[0,3]])
            s5.append(five)
    days=day_ids(EARLY if previous else START,len(s5[0]))
    return mt,spots,days,candidates(mt,s5,days),source


def freeze(mt,days,signals,source):
    folds=[]
    walk=[np.zeros(COUNT,dtype=np.int8) for _ in SWAPS]
    choices={}
    for lo,split,end in periods():
        scores={}
        for name in VARIANTS:
            result=replay(mt,CFG,days,START,lo,split,signals[name])
            scores[name]=dict(score=result['score'],trades=len(result['ledger']))
        valid=[x for x in VARIANTS if scores[x]['score']>0 and scores[x]['trades']>=8]
        rule=max(valid,key=lambda x:scores[x]['score']) if valid else 'cash'
        choices[iso(START+split*STEP)[:7]]=rule
        folds.append(dict(trainingStart=iso(START+lo*STEP),testStart=iso(START+split*STEP),
                          endExclusive=iso(START+end*STEP),selected=rule,training=scores))
        if valid:
            for k in range(2):
                walk[k][split:end]=signals[rule][1][k][split:end]
    lock=dict(plan=PLAN,config=CFG,folds=folds,original=study.stamp(),
              code={n:digest(HERE/n) for n in ('protocol.json','research_v3.py','signals.py')},
              data=[r['sha256'] for r in source])
    study.save_frozen(BASE/'freeze.json',lock)
    print('Frozen',digest(BASE/'freeze.json'),flush=True)
    return choices,combine(walk)


def evaluate(destination):
    mt,spots,days,signals,src=inputs()
    choices,rolling=freeze(mt,days,signals,src)
    first=(TEST-START)//STEP
    a,b=(utc('2022-01-01')-START)//STEP,(utc('2023-01-01')-START)//STEP
    runs=[]
    for key,name,left,right,scale in [
        ('rolling','五年滚动',first,COUNT,1),('bear','2022 年',a,b,1),('stress','双倍成本',first,COUNT,2)]:
        runs.append(study.evaluate(destination,key,name,mt,spots,START,left,right,rolling,choices,scale))
    titles={'follow':'等待延续','pullback':'小幅回撤','spot':'现货共振'}
    diagnostics={}
    for variant in VARIANTS:
        runs.append(study.evaluate(destination,variant,titles[variant],mt,spots,START,
                                  first,COUNT,signals[variant],variant))
        fresh=[]
        for _,left,right in periods():
            trial=replay(mt,CFG,days,START,left,right,signals[variant])
            fresh.append(metrics(trial['curve'],CFG['capital'],1440,len(trial['ledger'])))
        diagnostics[variant]=fresh
    # No access to the additional price files above this point.
    extra,bench,_,side,records=inputs(True)
    for variant in VARIANTS:
        runs.append(study.evaluate(destination,'outside_'+variant,'补充期 · '+titles[variant],
                    extra,bench,EARLY,(BEGIN-EARLY)//STEP,(LAST-EARLY)//STEP,side[variant],variant))
    why=[]
    rule=PLAN['activityDiagnostic']
    for run in runs[:3]:
        s,bm=run['strategy'],run['benchmark']
        if s['trades']<(rule['bearEntries'] if run['key']=='bear' else rule['fiveYearEntries']):
            why.append(run['period']+' 实际回放样本不足')
        if run['key']!='bear' and run['activeMonths']<rule['activeMonths']:
            why.append(run['period']+' 有交易的月份不足')
        if s['sharpe'] is None or bm['sharpe'] is None or s['sharpe']<=bm['sharpe']:
            why.append(run['period']+' 夏普率未胜出或不可计算')
        if s['drawdownPct']>=bm['drawdownPct']:
            why.append(run['period']+' 回撤未改善')
        if s['returnPct']<=0:
            why.append(run['period']+' 净收益未达到正值')
    why.extend(['历史资金费率、盘口和跨周期数据仍有待核实项','本地研究不具备下单能力'])
    report=dict(status='BLOCKED',ordersEnabled=False,config=CFG,metrics=runs,
                reasons=why,choices=choices,earlier=records,monthlyRestarts=diagnostics,
                freezeSha256=digest(BASE/'freeze.json'))
    study.write(destination/'report.json',report)
    for row in runs:
        print(row['key'],row['strategy'],row['activeMonths'],flush=True)


if __name__=='__main__':
    parser=argparse.ArgumentParser()
    parser.add_argument('--download',action='store_true')
    parser.add_argument('--out',type=Path,default=BASE/'results')
    args=parser.parse_args()
    if args.download and collect(EARLY,LAST,[(s,'1m') for s in SWAPS+SPOTS],BASE/'raw'):
        raise SystemExit('missing public prices')
    if args.out.exists():
        raise SystemExit('Output exists. Choose a fresh directory.')
    args.out.parent.mkdir(exist_ok=True,parents=True)
    with TemporaryDirectory(dir=args.out.parent) as tmp:
        folder=Path(tmp)/'study'
        folder.mkdir()
        evaluate(folder)
        folder.rename(args.out)
