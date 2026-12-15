"""Freeze base opportunity masks, then score paired calls and full risk-controlled paths."""
import argparse
from collections import Counter
import csv
import json
from pathlib import Path
from tempfile import TemporaryDirectory
import numpy as np
from decide import HOME,HERE,V10,POLICY,PLAN,MINUTE,DAY,TREND,RANGE,LABEL,decide,capped,e
from book import replay
from study_v10 import FIELDS,stats,FIRST,END


def locked_keys(folder,period,markets,pools,early,choices,reference):
    path = V10/'results'/(period+'.csv')
    if e.digest(path)!=reference['ledgerSha256']:
        raise ValueError('V10 entry clock changed')
    with path.open() as f:
        rows = list(csv.DictReader(f))
    if len(rows)!=reference['strategy']['trades']:
        raise ValueError('incomplete ledger')
    keys = ['symbol','entry','regime','entryIndex',*choices,'move15','move30','move60']
    tables = {k:{name:Counter() for name in ('trend','range')} for k in choices}
    with (folder/('pairs_'+period+'.csv')).open('w',newline='') as f:
        out = csv.DictWriter(f,fieldnames=keys)
        out.writeheader()
        for row in rows:
            i = int(row['entryIndex'])
            k = e.SWAPS.index(row['symbol'])
            p = pools[k]
            rowtag = row['regime']
            if not (early[k][i]==(1 if row['side']=='long' else -1) and LABEL[p.regime[i]]==rowtag):
                raise ValueError('opportunity mismatch')
            record = {key:row[key] for key in keys[:4]}
            for name,sides in choices.items():
                d = int(sides[k][i])
                if not d or (rowtag not in ('trend','range') and d!=early[k][i]):
                    raise ValueError('unexpected abstention or changed route')
                record[name] = 'long' if d==1 else 'short'
                if rowtag in ('trend','range'):
                    t = tables[name][rowtag]
                    t['count'] += 1
                    t['flipped'] += int(d!=early[k][i])
            bars = markets[k].bars
            for n in (15,30,60):
                # A label measures the direction of a price move, not a new fill.
                move = np.sign(bars[i+n,0]-bars[i,0]) if bars[i+n,4]>0 else None
                record['move'+str(n)] = int(move) if move is not None else ''
                if rowtag not in ('trend','range'):
                    continue
                for name,sides in choices.items():
                    t = tables[name][rowtag]
                    if move is None or move==0:
                        t['missing'+str(n) if move is None else 'flat'+str(n)] += 1
                    else:
                        t['scored'+str(n)] += 1
                        t['correct'+str(n)] += int(move==sides[k][i])
            out.writerow(record)
    return tables


def evaluate(folder,key,title,inputs,side,left,right,scale=1):
    m,spot,days,pools,early,late = inputs
    cfg = capped(e.CFG)
    result = replay(m,days,pools,early,late,side,cfg,e.START,left,right,scale)
    rows = result['ledger']
    first,last = (e.iso(e.START+i*MINUTE) for i in (left,right))
    path = folder/(key+'.csv')
    with path.open('w',newline='') as f:
        w = csv.DictWriter(f,fieldnames=FIELDS+['originalSide'])
        w.writeheader()
        for r in rows:
            w.writerow(dict(policy=key,**r))
    part = dict(key=key,period=title,origin=e.iso(e.START),start=first,endExclusive=last,
                strategy=e.metrics(result['curve'],cfg['capital'],DAY,len(rows)),
                benchmark=e.benchmark(spot,left//5,right//5,cfg['capital'],DAY,scale),
                scale=scale,config=cfg,ledgerSha256=e.digest(path),
                brakes=result['locks'],rejected=result['rejected'],
                perRegime=dict(Counter(r['regime'] for r in rows)),
                bySymbol=dict(Counter(r['symbol'] for r in rows)),
                flips=dict(Counter(r['regime'] for r in rows if r['side']!=r['originalSide'])),
                stopOverruns=sum(-r['net']>r['plannedLoss']+1e-8 for r in rows),
                overdue=sum(r['minutes']>(30 if r['nervous'] else 60) for r in rows),
                funding=sum(r['funding'] for r in rows),fees=sum(r['fee'] for r in rows),
                **e.activity(rows,first,last),**stats(rows,first,last))
    print(key,len(rows),round(part['strategy']['returnPct'],4),part['flips'],flush=True)
    return part


def study(folder):
    previous = json.loads((V10/'results/report.json').read_text())
    freeze = json.loads((V10/'freeze.json').read_text())
    if e.digest(V10/'freeze.json')!=previous['freezeSha256']:
        raise ValueError('wrong V10 freeze')
    for section,root in [('original',e.HOME),('code',e.HOME/'minute_agent')]:
        for name,value in freeze[section].items():
            if e.digest(root/name)!=value:
                raise ValueError(name+' drift')
    markets,spots,days,src = e.inputs()
    if [m['sha256'] for m in src]!=freeze['sources']:
        raise ValueError('price source changed')
    pools,early,late,choices,history = decide(markets,days,e.START)
    e.write(folder/'training.json',history)
    e.save_frozen(HOME/'freeze.json',dict(plan=POLICY,config=capped(e.CFG),sources=freeze['sources'],
                   code={f:e.digest(HERE/f) for f in ('study_v11.py','book.py','policy.json','decide.py')},
                   training=e.digest(folder/'training.json'),reference=e.digest(V10/'results/report.json')))
    base = {r['key']:r for r in previous['metrics']}
    paired = {k:locked_keys(folder,k,markets,pools,early,choices,base[k]) for k in ('rolling','recent')}
    inputs = markets,spots,days,pools,early,late
    end = len(days)*5
    def day(s):
        return (e.utc(s)-e.START)//MINUTE
    runs = []
    for key,title,a,b,scale in [('rolling','分行情滚动判向',FIRST,END,1),
             ('bear','2022 年',day('2022-01-01'),day('2023-01-01'),1),
             ('stress','双倍费用和滑点',FIRST,END,2),
             ('later','2023 年起',day('2023-01-01'),END,1),
             ('recent','12 月 1 至 13 日',END,end,1)]:
        runs.append(evaluate(folder,key,title,inputs,choices[POLICY['primary']],a,b,scale))
    for name,title in [('baseline','V10 原方向'),('trend_walk','只调整趋势'),('range_walk','只调整震荡'),
                       ('adaptive','按近期方向命中率'),('structure','多周期结构'),('reverse','全部反向对照'),
                       ('separate','趋势与震荡分别判定')]:
        runs.append(evaluate(folder,name,title,inputs,choices[name],FIRST,END))
        if name=='baseline' and runs[-1]['strategy']!=base['rolling']['strategy']:
            raise ValueError('V10 reproduction failed')
    e.write(folder/'report.json',dict(status='BLOCKED',ordersEnabled=False,config=capped(e.CFG),
            reasons=e.reasons(runs),metrics=runs,paired=paired,freezeSha256=e.digest(HOME/'freeze.json')))


if __name__=='__main__':
    parser = argparse.ArgumentParser()
    parser.add_argument('--out',type=Path,default=HOME/'results')
    dest = parser.parse_args().out
    if dest.exists():
        raise SystemExit('Use a fresh output path')
    dest.parent.mkdir(exist_ok=True,parents=True)
    with TemporaryDirectory(dir=dest.parent) as tmp:
        stage = Path(tmp)/'results'
        stage.mkdir()
        study(stage)
        stage.rename(dest)
