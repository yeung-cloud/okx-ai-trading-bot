"""Validate ledgers against the original minute archives without importing a strategy."""
from collections import Counter
from datetime import timedelta
from pathlib import Path
import csv
import json
import math
import statistics
import sys
import numpy as np

HERE = Path(__file__).resolve().parent
sys.path[:0] = [str(HERE.parent/'activity'),str(HERE.parent/'regime_activity')]
from audit_activity import load_data, sha, frequency, validate_path, require, cap, timestamp, MINUTE, DATA
from check import DUBLIN, compare
from check_v9 import check_rows as check_old

BASE = DATA/'fund/minute-agent/paced'
EXPECTED = {'rolling','bear','stress','later','recent','configured','static','full_size',
            'v9_budget','pace5','pace8','pace10','pace14','old_equal','old_recent'}


def limits(row, losses, capital, cfg, allow_reduction):
    factor = .5 if losses>=2 and allow_reduction else 1.
    nervous = row['nervous']=='True'
    require(row['nervous'] in ('True','False') and int(row['lossesBefore'])==losses,'loss count')
    compare(float(row['riskFactor']),factor,'loss multiplier')
    limit = min(200.,cap(cfg['trade'],capital,1.))*factor*(.5 if nervous else 1.)
    risk = float(row['plannedLoss'])
    require(0<risk<capital*.01 and risk<=limit+1e-8,'risk cap')


def validate(part,rows,assets):
    key = part['key']
    frequency(rows,part)
    origin = timestamp(part['origin'])
    begin,end = timestamp(part['start']),timestamp(part['endExclusive'])
    capital = initial = part['config']['capital']
    previous = begin-MINUTE
    next_time,losses = {},Counter()
    daily,counts = {},Counter()
    gaps = late = over = reduced = extended = off5 = 0
    paused = None
    for row in rows:
        sym = row['symbol']
        a,b = timestamp(row['entry']),timestamp(row['exit'])
        i,j = int(row['entryIndex']),int(row['exitIndex'])
        require(a==origin+i*MINUTE and b==origin+j*MINUTE and j-i==int(row['minutes']),'time offset')
        require(begin<=a<=b<end and previous<a and a>=next_time.get(sym,begin),'overlap or cooldown')
        require(5<=i%480<420 and i//480==j//480,'settlement')
        require(a.astimezone(DUBLIN).date()==b.astimezone(DUBLIN).date()!=paused,'local day')
        require(row['policy']==key and row['regime'] in {'trend','range','breakout','transition'},'route')
        require(row['reason']!='trend_reversal' or j>i,'self-cancelling order')
        previous = b
        source = assets[sym]
        require(source[i-1,5]>0 and source[i-2,5]>0,'stale')
        missing = np.flatnonzero(source[i:j+1,5]<=0)
        age = 30 if row['nervous']=='True' else 60
        if row['reason']=='resumed_exit':
            require(len(missing)>0 and missing[0]<=age and
                    np.array_equal(missing,np.arange(missing[0],j-i)),'resumption')
            paused = a.astimezone(DUBLIN).date()
            gaps += 1
        else:
            require(j-i<=age and not len(missing),'duration')
        late += j-i>age
        limits(row,losses[sym],capital,part['config'],key!='full_size')
        q,p,z,stop,final,target,net = [float(row[f]) for f in
            ('units','entryEstimate','exitEstimate','stop','finalStop','target','net')]
        d = {'long':1,'short':-1}[row['side']]
        require(0<p*q<=capital and d*(p-stop)>0 and d*(target-p)>0,'exposure or bracket')
        require(part['config']['minLeverage']<=int(row['leverage'])<=part['config']['maxLeverage'],'leverage')
        require(d*(final-stop)>=-1e-8,'loosened stop')
        if key=='static':
            compare(final,stop,'static stop')
        rate = .0005*part['scale']
        slip = (.0001 if sym.startswith('BTC') else .0005)*part['scale']
        if row['reason'] in ('timeout','resumed_exit','trend_reversal','free_fall','equity_brake'):
            compare(z,source[j,1]*(1-d*slip),'open exit')
        elif row['reason']=='target':
            compare(z,d*max(d*source[j,1],d*target)*(1-d*slip),'target')
        else:
            require(row['reason'] in ('stop','trail'),'unknown exit')
            compare(z,d*min(d*source[j,1],d*final)*(1-d*slip),'stop')
        fee = (p+z)*q*rate
        compare(float(row['fee']),fee,'commission')
        compare(net,d*q*(z-p)-fee,'net')
        compare(float(row['equityBefore']),capital,'opening balance')
        capital += net
        compare(float(row['equityAfter']),capital,'balance')
        losses[sym] = losses[sym]+1 if net<0 else 0
        next_time[sym] = b+(60 if losses[sym]>=3 else 10)*MINUTE
        extended += losses[sym]>=3
        reduced += float(row['riskFactor'])<1
        off5 += i%5!=0
        over += -net>float(row['plannedLoss'])+1e-8
        daily[b.date()] = capital
        counts[a.date()] += 1
    require((extended,reduced,off5,late,over)==tuple(part[k] for k in
             ['extendedCooldown','reduced','offFiveMinute','overdue','stopOverruns']),'event counts')
    require(gaps==sum(x['reason']=='NO_VOLUME' for x in part['brakes']),'gap alerts')
    for k in ('trend','range','transition','breakout','free_fall'):
        group = [float(r['net']) for r in rows if r['regime']==k]
        require(len(group)==part['byState'][k]['trades'],'regime count')
        compare(sum(group),part['byState'][k]['net'],'regime net')
    strategy = part['strategy']
    require(strategy['trades']==len(rows),'count')
    compare(strategy['returnPct'],100*(capital/initial-1),'net return')
    total = (end-begin).days
    compare(part['tradesPerDay'],len(rows)/total,'daily average')
    require(part['daysInGoal']==sum(5<=v<=10 for v in counts.values()),'days within goal')
    if not key.startswith('pace'):
        require(max(counts.values(),default=0)<=10,'daily cap')
    require(part['daysAbove']==sum(v>10 for v in counts.values()),'days above goal')
    require(part['daysBelow']==total-part['daysAbove']-part['daysInGoal'],'days below goal')
    changes,prior = [],initial
    for day in range(total):
        mark = daily.get((begin+timedelta(days=day)).date(),prior)
        changes.append(mark/prior-1)
        prior = mark
    stdev = statistics.stdev(changes)
    if stdev>1e-12:
        compare(strategy['sharpe'],statistics.mean(changes)*math.sqrt(365)/stdev,'Sharpe')
    else:
        require(strategy['sharpe'] is None,'flat')


def audit(folder):
    report = json.loads((folder/'report.json').read_text())
    frozen = json.loads((BASE/'freeze.json').read_text())
    require(report['ordersEnabled'] is False and report['status']=='BLOCKED'
            and frozen['plan']['ordersEnabled'] is False,'lock')
    require(sha(BASE/'freeze.json')==report['freezeSha256'] and sha(folder/'cuts.csv')==frozen['cuts'],'freeze')
    for key,root in [('original',HERE.parent),('code',HERE)]:
        for name,checksum in frozen[key].items():
            require(sha(root/name)==checksum,'changed '+name)
    assets,sources = load_data()
    require(frozen['sources']==sources,'sources')
    checked = {}
    for part in report['metrics']:
        key = part['key']
        require(key in EXPECTED and key not in checked,'unexpected result')
        require(part['scale']==(2 if key=='stress' else 1),'fees')
        a,b = ('2026-12-01','2026-12-14') if key.endswith('recent') else {
            'bear':('2022-01-01','2023-01-01'),'later':('2023-01-01','2026-12-01')
        }.get(key,('2021-12-01','2026-12-01'))
        require((part['start'][:10],part['endExclusive'][:10])==(a,b),'interval')
        config = json.loads(json.dumps(frozen['config']))
        if key!='configured':
            config['trade']['percent'] = min(config['trade'].get('percent') or 1,.01 if key=='v9_budget' else .005)
        require(config==part['config'],'risk settings')
        path = folder/(key+'.csv')
        require(sha(path)==part['ledgerSha256'],'ledger changed')
        with path.open() as f:
            rows = list(csv.DictReader(f))
        if key.startswith('old_'):
            check_old(part,rows,assets)
        else:
            validate(part,rows,assets)
        checked[key] = validate_path(part,folder,config['capital'],assets)
    require(set(checked)==EXPECTED,'incomplete')
    return dict(audit='RECONCILED',reportSha256=sha(folder/'report.json'),ordersEnabled=False,periods=checked)


if __name__=='__main__':
    data = audit(BASE/'results')
    (BASE/'audit.json').write_text(json.dumps(data,indent=2,allow_nan=False)+'\n')
    print(data['audit'],len(data['periods']))
