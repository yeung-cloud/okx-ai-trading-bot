"""Read-only independent ledger reconciliation, without running strategy code."""
import csv
import hashlib
import json
from pathlib import Path
import sys
from collections import Counter
from zoneinfo import ZoneInfo

import numpy as np

HERE = Path(__file__).resolve().parent
sys.path[:0] = [str(HERE.parent/'execution'), str(HERE.parent/'challenge')]
from audit_v3 import verify_portfolio
from reconcile import original, validate_path, SWAPS, SPOTS
from check import require, timestamp, MINUTE


def sha(p):
    with p.open('rb') as f:
        return hashlib.file_digest(f, 'sha256').hexdigest()


def earlier(meta, directory):
    a = int(timestamp(meta['start']).timestamp())*1000
    b = int(timestamp(meta['endExclusive']).timestamp())*1000
    checksum = hashlib.sha256()
    data = []
    for t in reversed(range(b, a, -300*60000)):
        raw = (directory/meta['symbol']/'1m'/f'{t}.json').read_bytes()
        checksum.update(raw)
        for row in reversed(json.loads(raw)['data']):
            if int(row[0]) >= a:
                require(row[8] == '1', 'unconfirmed')
                data.append(row[:6])
    require(checksum.hexdigest() == meta['sha256'], 'changed candles')
    arr = np.array(data, dtype=float)
    require(len(arr) == meta['count'] and np.array_equal(arr[:,0], np.arange(a,b,60000)), 'gap')
    return arr


def training(frozen):
    choices = {}
    require(len(frozen['folds']) == 60, 'number of months')
    for i, fold in enumerate(frozen['folds']):
        def month(n):
            y, m = divmod(2021*12+11+n, 12)
            return f'{y:04d}-{m+1:02d}-01T00:00:00+00:00'
        require([fold[k] for k in ('train','test','endExclusive')] ==
                [month(max(-3,i-4)),month(i),month(i+1)], 'bad fold')
        scores = fold['training']
        pool = [k for k in frozen['plan']['variants'] if k!='mirror']
        require(list(scores) == pool, 'candidate set')
        valid = [k for k, v in scores.items() if 'unscorable' not in v and v['trades'] >= 8 and v['score'] > 0]
        best = max(valid, key=lambda k:scores[k]['score']) if valid else 'cash'
        require(fold['selected'] == best, 'training decision')
        choices[fold['test'][:7]] = best
    return choices


def verify(part, folder, capital, selections, assets):
    path = folder/(part['key']+'.csv')
    require(sha(path) == part['ledgerSha256'], 'ledger checksum')
    require(part['scale']==(2 if part['key'].startswith('stress') else 1), 'invalid scale')
    # Review is a shorter replay using the same rolling policy.
    check = dict(part, key='rolling') if part['key']=='review' else part
    if part['key'].endswith(('_sync','_anchor')):
        label, fixed = part['key'].split('_')
        if label=='stress':
            check = dict(part, key='stress')
            selections = dict.fromkeys(selections, fixed)
        else:
            check = dict(part, key=fixed)
    verify_portfolio(capital, check, path, selections)
    summary = validate_path(part, folder, capital, assets)
    with path.open() as f:
        rows = list(csv.DictReader(f))
    for row in rows:
        for field in ('entry','exit'):
            require(int(row[field+'Index']) == (timestamp(row[field])-timestamp(part['origin']))//MINUTE,
                    'ledger timestamp')
    summary['bySymbol'] = {s:sum(float(r['net']) for r in rows if r['symbol']==s) for s in SWAPS}
    summary['byRegime'] = {s:sum(float(r['net']) for r in rows if r['regime']==s)
                           for s in ('calm','ranging','nervous')}
    summary['netWithoutBestTrade'] = summary['net'] - max((float(r['net']) for r in rows), default=0.)
    summary['activeYears'] = sorted(set(r['entry'][:4] for r in rows))
    summary['netByYear'] = {y:sum(float(r['net']) for r in rows if r['entry'][:4]==y)
                            for y in summary['activeYears']}
    return summary


def run(folder):
    lock = folder.parent/'freeze.json'
    frozen = json.loads(lock.read_text())
    report = json.loads((folder/'report.json').read_text())
    require(sha(lock) == report['freezeSha256'], 'wrong freeze')
    for name, h in frozen['code'].items():
        require(sha(HERE/name) == h, 'changed '+name)
    for name, h in frozen['original'].items():
        require(sha(HERE.parent/name) == h, 'changed '+name)
    require(report['ordersEnabled'] is False and report['status']=='BLOCKED', 'order lock')
    require(frozen['config']==report['config'] and frozen['plan']['researchOnly'] is True, 'configuration')
    choices = training(frozen)
    require(choices == report['choices'], 'selection mismatch')
    names = frozen['plan']['variants']
    require(set(report['incomplete']) <= set(names), 'invalid variant')
    require(len(report['earlier'])==4 and {r['symbol'] for r in report['earlier']}==set(SWAPS+SPOTS),
            'incomplete supplemental data')
    for r in report['earlier']:
        require([r['start'][:10],r['endExclusive'][:10]]==frozen['plan']['priorWindow'][::2],
                'earlier source dates')
    expected = {'rolling','stress','review','bear',*names,*('outside_'+k for k in names)} - set(report['incomplete'])
    ny = frozen['plan']['name'] == 'ny-window-v5'
    if ny:
        expected.update(['bear_sync','review_sync','stress_sync'])
    archive = HERE.parents[1]/'.data/fund-scout'
    actual = [sha(archive/(s+'.csv')) for s in ['funding', *SWAPS, *SPOTS]]
    require(actual==frozen['data'], 'source mismatch')
    assets = {s:original(s) for s in SWAPS+SPOTS}
    prior_data = folder.parent.parent/'summer' if ny else folder.parent/'raw'
    if frozen['plan']['name']=='directional-v6':
        expected.update(['bear_anchor','review_anchor','stress_anchor'])
        prior_data = folder.parent.parent/'spring'
    extra = {s['symbol']:earlier(s, prior_data) for s in report['earlier']}
    summary = {}
    for part in report['metrics']:
        key = part['key']
        require(key in expected and key not in summary, 'unexpected ledger')
        outside = key.startswith('outside_')
        if outside:
            bounds = frozen['plan']['priorWindow'][1:]
        elif key in ('bear','bear_sync','bear_anchor'):
            bounds = ['2022-01-01','2023-01-01']
        elif key in ('review','review_sync','review_anchor'):
            bounds = frozen['plan']['review']
        else:
            bounds = ['2021-12-01','2026-12-01']
        require([part['start'][:10],part['endExclusive'][:10]] == bounds, 'wrong dates')
        if ny:
            with (folder/(key+'.csv')).open() as f:
                for row in csv.DictReader(f):
                    local = timestamp(row['entry']).astimezone(ZoneInfo('America/New_York'))
                    require(local.weekday()<5 and (local.hour,local.minute)==(8,35), 'wrong trading time')
        summary[key] = verify(part, folder, report['config']['capital'], choices, extra if outside else assets)
    require(set(summary) == expected, 'missing ledger')
    return dict(audit='RECONCILED',ordersEnabled=False,reportSha256=sha(folder/'report.json'),
                months=Counter(choices.values()),periods=summary)


if __name__ == '__main__':
    print(json.dumps(run(Path(sys.argv[1])), indent=2, allow_nan=False))
