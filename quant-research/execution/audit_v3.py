"""Check entry eligibility, settlement exclusions, costs and portfolio path independently."""
import csv
import hashlib
import json
import math
import sys
import statistics
from collections import Counter
from pathlib import Path
from zoneinfo import ZoneInfo

import numpy as np

HERE=Path(__file__).resolve().parent
sys.path.insert(0,str(HERE.parent/'challenge'))
from check import compare, require, timestamp, MINUTE, UTC_DAY
from reconcile import original, validate_path, SPOTS, SWAPS

ROOT=HERE.parents[1]/'.data'/'fund'
BASE=ROOT/'execution'
ZONE=ZoneInfo('Europe/Dublin')


def historical(source):
    a=int(timestamp(source['start']).timestamp())*1000
    b=int(timestamp(source['endExclusive']).timestamp())*1000
    sha=hashlib.sha256()
    data=[]
    for t in reversed(range(b,a,-300*60000)):
        raw=(BASE/'raw'/source['symbol']/'1m'/f'{t}.json').read_bytes()
        sha.update(raw)
        for r in reversed(json.loads(raw)['data']):
            if int(r[0])>=a:
                require(r[8]=='1','unconfirmed historical minute')
                data.append(r[:6])
    require(sha.hexdigest()==source['sha256'],'source changed')
    return np.array(data,dtype=float)


def verify_portfolio(base,part,path,selections):
    first=timestamp(part['start'])
    last=timestamp(part['endExclusive'])
    cash=base
    previous=first-MINUTE
    key=part['key']
    require(part['scale']==(2 if key=='stress' else 1),'stress mismatch')
    days={}
    intervals=set()
    count=0
    fees=0.
    with path.open() as stream:
        for count,row in enumerate(csv.DictReader(stream),1):
            t=timestamp(row['entry'])
            u=timestamp(row['exit'])
            require(first<=t<=u<last and previous<t,'overlap or invalid window')
            require(t.astimezone(ZONE).date()==u.astimezone(ZONE).date(),'local midnight')
            require(5<=t.hour%8*60+t.minute<420 and t.minute%5==0,'bad timing')
            cap=30 if row['regime']=='nervous' else 60
            require(row['regime'] in ('calm','ranging','nervous') and u-t<=cap*MINUTE,'exit time')
            slot=(row['symbol'],t.date(),t.hour//8)
            require(slot not in intervals,'frequency')
            intervals.add(slot)
            previous=u
            target=selections[row['entry'][:7]] if key in ('rolling','stress','bear') else key.removeprefix('outside_')
            require(target!='cash' and row['policy']==target,'selection mismatch')
            q,e,z,stop,risk=map(float,[row['units'],row['entryEstimate'],row['exitEstimate'],row['stop'],row['plannedLoss']])
            d={'long':1,'short':-1}[row['side']]
            require(q>0 and e*q<=cash and d*(e-stop)>0 and 0<risk<.01*cash,'risk limit')
            require(risk<=.005*cash*(.5 if cap==30 else 1)+1e-8,'budget')
            compare(cash,float(row['equityBefore']),'entry equity')
            charge=(z+e)*q*.0005*part['scale']
            compare(charge,float(row['fee']),'fee')
            fees+=charge
            net=(z-e)*d*q-charge-float(row['funding'])
            compare(net,float(row['net']),'pnl')
            cash+=net
            compare(cash,float(row['equityAfter']),'balance')
            days[u.date()]=cash
    compare(part['fees'],fees,'fees')
    require(count==part['strategy']['trades'],'count')
    compare(part['strategy']['returnPct'],100*(cash/base-1),'return')
    previous=base
    changes=[]
    for i in range((last-first).days):
        nav=days.get((first+i*UTC_DAY).date(),previous)
        changes.append(nav/previous-1)
        previous=nav
    if statistics.stdev(changes)>1e-12:
        compare(part['strategy']['sharpe'],statistics.mean(changes)*math.sqrt(365)/statistics.stdev(changes),'Sharpe')
    else:
        require(part['strategy']['sharpe'] is None,'flat equity has undefined Sharpe')


def run(folder):
    raw=(BASE/'freeze.json').read_bytes()
    cfg=json.loads(raw)
    report=json.loads((folder/'report.json').read_text())
    require(hashlib.sha256(raw).hexdigest()==report['freezeSha256'],'freeze checksum')
    require(report['status']=='BLOCKED' and report['ordersEnabled'] is False,'order lock missing')
    require(cfg['config']==report['config'] and cfg['plan']['researchOnly'] is True,'config mismatch')
    require(len(cfg['folds'])==60,'missing months')
    selections={}
    for i,fold in enumerate(cfg['folds']):
        def month(n):
            y,m=divmod(2021*12+11+n,12)
            return f'{y:04d}-{m+1:02d}-01T00:00:00+00:00'
        require([fold[k] for k in ('trainingStart','testStart','endExclusive')]==
                [month(max(-3,i-4)),month(i),month(i+1)],'date mismatch')
        ok=[k for k,v in fold['training'].items() if v['score']>0 and v['trades']>=8]
        choice=max(ok,key=lambda k:fold['training'][k]['score']) if ok else 'cash'
        require(choice==fold['selected'],'bad training decision')
        selections[month(i)[:7]]=choice
    require(selections==report['choices'],'wrong selection')
    data={s:original(s) for s in SWAPS+SPOTS}
    extra={meta['symbol']:historical(meta) for meta in report['earlier']}
    summary={}
    variants=cfg['plan']['variants']
    expected={'rolling','stress','bear',*variants,*('outside_'+s for s in variants)}
    for part in report['metrics']:
        k=part['key']
        require(k in expected and k not in summary,'unknown ledger')
        path=folder/(k+'.csv')
        require(hashlib.sha256(path.read_bytes()).hexdigest()==part['ledgerSha256'],'ledger checksum')
        if k.startswith('outside_'):
            dates=('2021-01-01','2021-03-25')
        elif k=='bear':
            dates=('2022-01-01','2023-01-01')
        else:
            dates=('2021-12-01','2026-12-01')
        require((part['start'][:10],part['endExclusive'][:10])==dates,'test interval')
        capital=cfg['config']['capital']
        verify_portfolio(capital,part,path,selections)
        summary[k]=validate_path(part,folder,capital,extra if k.startswith('outside_') else data)
    require(set(summary)==expected,'missing ledgers')
    return dict(ordersEnabled=False,audit='RECONCILED',months=Counter(selections.values()),periods=summary)


if __name__=='__main__':
    print(json.dumps(run(Path(sys.argv[1])),ensure_ascii=False,indent=2,allow_nan=False))
