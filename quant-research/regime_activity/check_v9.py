"""Independent accounting, weekly coverage, state and interruption checks."""
from pathlib import Path
from collections import Counter
from datetime import timedelta
import statistics
import csv
import json
import math
import sys
import numpy as np

HERE = Path(__file__).resolve().parent
sys.path.insert(0,str(HERE.parent/'activity'))
from audit_activity import load_data, sha, frequency, validate_path, require, cap, timestamp, MINUTE, DATA
from check import DUBLIN, compare

BASE = DATA/'fund/regime-activity'
EXPECTED = {'rolling','bear','later','stress','recent','old_equal','old_recent','configured',
            'risk05','risk05_recent','spread','spread_recent'}


def check_rows(part,rows,assets):
    frequency(rows,part)
    start = timestamp(part['start'])
    end = timestamp(part['endExclusive'])
    origin = timestamp(part['origin'])
    config = part['config']
    equity = config['capital']
    last = start-MINUTE
    slots = set()
    daily = {}
    weekly = [0]*((end-start).days//7)
    gaps = []
    overruns = 0
    overdue = 0
    paused = None
    for r in rows:
        s = r['symbol']
        a,b = timestamp(r['entry']),timestamp(r['exit'])
        day = a.astimezone(DUBLIN).date()
        require(start<=a<=b<end and last<a and day==b.astimezone(DUBLIN).date() and day!=paused,'overlap or pause')
        require(a.minute%5==0 and 5<=a.hour%8*60+a.minute<420,'time')
        slot = (s,a.date(),a.hour//8)
        require(slot not in slots and r['policy']==part['key'],'frequency or policy')
        slots.add(slot)
        last = b
        week = (a-start).days//7
        if week<len(weekly):
            weekly[week] += 1
        i,j = int(r['entryIndex']),int(r['exitIndex'])
        require(i==(a-origin)//MINUTE and j==(b-origin)//MINUTE and int(r['minutes'])==j-i,'timestamp')
        require(r['regime'] in ('calm','ranging','nervous'),'invalid state')
        limit = 30 if r['regime']=='nervous' else 60
        source = assets[s]
        require(source[i-1,5]>0,'stale last minute')
        zeros = np.flatnonzero(source[i:j+1,5]<=0)
        if r['reason']=='resumed_exit':
            require(len(zeros)>0 and np.array_equal(zeros,np.arange(zeros[0],j-i)),'incorrect resumption')
            require(zeros[0]<=limit,'late gap')
            paused = day
            gaps.append((a,b))
        else:
            require(j-i<=limit and len(zeros)==0,'missing price or late exit')
        overdue += j-i>limit
        q,p,z,stop,loss,fee,net = [float(r[k]) for k in (
            'units','entryEstimate','exitEstimate','stop','plannedLoss','fee','net')]
        d = {'long':1,'short':-1}[r['side']]
        compare(float(r['equityBefore']),equity,'opening balance')
        risk = min(200,cap(config['trade'],equity,1))*(.5 if limit==30 else 1)
        require(0<loss<=risk+1e-8 and loss<equity*.01 and 0<q*p<=equity and d*(p-stop)>0,'trade risk')
        require(config['minLeverage']<=int(r['leverage'])<=config['maxLeverage'],'leverage')
        compare(fee,q*(p+z)*.0005*part['scale'],'expense')
        compare(net,q*d*(z-p)-fee-float(r['funding']),'pnl')
        if r['reason']=='resumed_exit':
            slip = (.0001 if s.startswith('BTC') else .0005)*part['scale']
            compare(z,source[j,1]*(1-d*slip),'first available price')
        equity += net
        compare(float(r['equityAfter']),equity,'closing balance')
        daily[b.date()] = equity
        overruns += -net>loss+1e-8
    require(part['weeks']==weekly and part['activeWeeks']==sum(n>0 for n in weekly),'weeks')
    require(part['stopOverruns']==overruns and part['overdue']==overdue,'risk count')
    require(len(gaps)==sum(x['reason']=='NO_VOLUME' for x in part['brakes']),'volume alerts')
    for k in ('calm','ranging','nervous','free_fall'):
        selected = [float(r['net']) for r in rows if r['regime']==k]
        require(len(selected)==part['byState'][k]['trades'],'state count')
        compare(part['byState'][k]['net'],sum(selected),'state pnl')
    s = part['strategy']
    require(s['trades']==len(rows),'total')
    compare(s['returnPct'],100*(equity/config['capital']-1),'return')
    changes = []
    previous = config['capital']
    for day in range((end-start).days):
        mark = daily.get((start+timedelta(days=day)).date(),previous)
        changes.append(mark/previous-1)
        previous = mark
    sigma = statistics.stdev(changes)
    if sigma>1e-12:
        compare(s['sharpe'],statistics.mean(changes)*math.sqrt(365)/sigma,'Sharpe')
    else:
        require(s['sharpe'] is None,'flat Sharpe')


def audit(folder):
    report = json.loads((folder/'report.json').read_text())
    frozen = json.loads((BASE/'freeze.json').read_text())
    require(report['status']=='BLOCKED' and report['ordersEnabled'] is False and
            frozen['ordersEnabled'] is False,'unlocked')
    require(sha(BASE/'freeze.json')==report['freezeSha256'],'wrong freeze')
    require(sha(folder/'thresholds.csv')==frozen['thresholds'],'thresholds')
    for key,root in [('original',HERE.parent),('code',HERE)]:
        for name,value in frozen[key].items():
            require(sha(root/name)==value,'changed '+name)
    assets,sources = load_data()
    require(sources==frozen['sources'],'changed archive')
    checked = {}
    for part in report['metrics']:
        key = part['key']
        require(key in EXPECTED and key not in checked,'unknown ledger')
        require(part['scale']==(2 if key=='stress' else 1),'costs')
        if key.endswith('recent'):
            dates = ('2026-12-01','2026-12-14')
        elif key=='bear':
            dates = ('2022-01-01','2023-01-01')
        elif key=='later':
            dates = ('2023-01-01','2026-12-01')
        else:
            dates = ('2021-12-01','2026-12-01')
        require((part['start'][:10],part['endExclusive'][:10])==dates,'dates')
        config = json.loads(json.dumps(frozen['config']))
        if key!='configured':
            config['trade']['percent'] = min(config['trade'].get('percent') or 1,.05 if key.startswith('risk05') else .01)
        require(part['config']==config,'config drift')
        ledger = folder/(key+'.csv')
        require(sha(ledger)==part['ledgerSha256'],'ledger checksum')
        with ledger.open() as f:
            rows = list(csv.DictReader(f))
        check_rows(part,rows,assets)
        checked[key] = validate_path(part,folder,config['capital'],assets)
    require(set(checked)==EXPECTED,'missing ledgers')
    return dict(audit='RECONCILED',ordersEnabled=False,reportSha256=sha(folder/'report.json'),periods=checked)


if __name__=='__main__':
    result = audit(BASE/'results')
    (BASE/'audit.json').write_text(json.dumps(result,indent=2,allow_nan=False)+'\n')
    print(result['audit'],len(result['periods']))
