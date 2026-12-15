"""Independent accounting from the exchange minute archives and CSVs. No strategy imports."""
import csv
import hashlib
import json
from collections import Counter
from datetime import timedelta
from pathlib import Path
import sys

import numpy as np

HERE = Path(__file__).resolve().parent
sys.path[:0] = [str(HERE.parent/'execution'),str(HERE.parent/'challenge'),str(HERE.parent/'edge')]
from audit_v3 import verify_portfolio
from check import require, timestamp, MINUTE, cap
from reconcile import original, supplementary, validate_path, SWAPS, SPOTS

DATA = HERE.parents[1]/'.data'
BASE = DATA/'fund/activity'


def sha(p):
    with p.open('rb') as f:
        return hashlib.file_digest(f,'sha256').hexdigest()


def load_data():
    recent = json.loads((DATA/'fund/challenge/results/report.json').read_text())['outside']
    sources = [sha(DATA/'fund-scout/funding.csv')]
    assets = {}
    for sym in SWAPS+SPOTS:
        meta, = [m for m in recent if m['symbol']==sym and m['start'].startswith('2026-12-01')]
        sources.extend([sha(DATA/'fund-scout'/(sym+'.csv')),meta['sha256']])
        assets[sym] = np.concatenate([original(sym),supplementary(meta)])
    return assets,sources


def frequency(rows, part):
    start = timestamp(part['start']).date()
    end = timestamp(part['endExclusive']).date()
    count = Counter(r['entry'][:7] for r in rows)
    traded = set(r['entry'][:10] for r in rows)
    monthly = {}
    longest = streak = 0
    while start<end:
        day = start.isoformat()
        monthly[day[:7]] = count[day[:7]]
        streak = 0 if day in traded else streak+1
        longest = max(longest,streak)
        start += timedelta(days=1)
    require(part['monthly']==monthly and part['activeDays']==len(traded)
            and part['longestQuietDays']==longest, 'wrong frequency')
    require(part['perRegime']==Counter(r['regime'] for r in rows)
            and part['bySymbol']==Counter(r['symbol'] for r in rows), 'wrong breakdown')


def verify(folder, assets, sources, name):
    frozen = json.loads((folder.parent/'freeze.json').read_text())
    report = json.loads((folder/'report.json').read_text())
    require(report['status']=='BLOCKED' and report['ordersEnabled'] is False, 'unlocked')
    require(sha(folder.parent/'freeze.json')==report['freezeSha256'], 'wrong freeze')
    require(sources==frozen['sources'], 'input mismatch')
    for label,base in [('original',HERE.parent),('code',HERE)]:
        for k,h in frozen[label].items():
            require(sha(base/k)==h,'changed '+k)
    if name=='V8':
        require(sha(folder/'thresholds.csv')==frozen['thresholds'],'thresholds')
    wanted = {'rolling','bear','later','recent','stress','configured'}
    wanted.update(['volume'] if name=='V8' else ['pace4','pace16'])
    checks = {}
    for part in report['metrics']:
        k = part['key']
        require(k in wanted and k not in checks, 'unexpected ledger')
        first,last = {'bear':('2022-01-01','2023-01-01'),'later':('2023-01-01','2026-12-01'),
                      'recent':('2026-12-01','2026-12-14')}.get(k,('2021-12-01','2026-12-01'))
        require((part['start'][:10],part['endExclusive'][:10])==(first,last),'dates')
        config = json.loads(json.dumps(frozen['config']))
        if k!='configured':
            config['trade']['percent'] = min(.05,config['trade'].get('percent') or 1.)
        require(config==part['config'],'unexpected risk change')
        cash = config['capital']
        ledger = folder/(k+'.csv')
        require(sha(ledger)==part['ledgerSha256'],'ledger checksum')
        with ledger.open() as f:
            rows = list(csv.DictReader(f))
        frequency(rows,part)
        verify_portfolio(cash, part, ledger, dict.fromkeys(part['monthly'],k))
        for row in rows:
            for field in ('entry','exit'):
                require((timestamp(row[field])-timestamp(part['origin']))//MINUTE==int(row[field+'Index']),
                        'index discrepancy')
            maxloss = min(200,cap(config['trade'],float(row['equityBefore']),1))
            if row['regime']=='nervous':
                maxloss *= .5
            require(float(row['plannedLoss'])<=maxloss+1e-8,'oversized')
        details = validate_path(part,folder,cash,assets)
        details.update(activeDays=part['activeDays'],longestQuietDays=part['longestQuietDays'],
                       trades=len(rows),netPerTrade=details['net']/len(rows) if rows else None)
        checks[k] = details
    require(set(checks)==wanted,'missing ledger')
    return dict(reportSha256=sha(folder/'report.json'),ordersEnabled=False,audit='RECONCILED',periods=checks)


if __name__=='__main__':
    assets,sources = load_data()
    for name,root in [('V7',BASE),('V8',BASE/'rolling')]:
        audit = verify(root/'results',assets,sources,name)
        (root/'audit.json').write_text(json.dumps(audit,indent=2,allow_nan=False)+'\n')
        print(name,audit['audit'],len(audit['periods']),flush=True)
