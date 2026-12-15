"""Read-only validation of original clocks, second-side outcomes and portfolio ledgers."""
import csv
from collections import Counter,defaultdict
import json
from pathlib import Path
import sys
import numpy as np

HERE = Path(__file__).resolve().parent
sys.path.insert(0,str(HERE.parent/'minute_agent'))
from audit_v10 import DATA,sha,require,validate,validate_path,load_data

BASE = DATA/'fund/minute-agent/paced'
HOME = DATA/'fund/direction-only'
PRIMARY = {'rolling','recent','bear','stress','later'}
OTHERS = {'baseline','structure','adaptive','reverse','separate','range_walk','trend_walk'}


def read(path):
    with path.open() as f:
        return list(csv.DictReader(f))


def paired(folder,part,report,source):
    rows = read(folder/('pairs_'+part+'.csv'))
    ref = read(BASE/'results'/(part+'.csv'))
    require(len(rows)==len(ref),'missing or extra entries')
    methods = report['paired'][part]
    require(set(methods)=={'walk',*OTHERS}|({'guarded'} if folder.name=='guarded' else set()),'methods')
    counts = {k:{tag:Counter() for tag in ('trend','range')} for k in methods}
    for row,old in zip(rows,ref,strict=True):
        require(all(row[k]==old[k] for k in ('symbol','entry','entryIndex','regime')),'clock mismatch')
        require(row['baseline']==old['side'],'baseline direction')
        tag = row['regime']
        i = int(row['entryIndex'])
        marks = {}
        for t in ('15','30','60'):
            asset = source[row['symbol']]
            j = i+int(t)
            marks[t] = str(int(np.sign(asset[j,1]-asset[i,1]))) if asset[j,5] else ''
            require(row['move'+t]==marks[t],'unverified label')
        for name in counts:
            require(row[name] in ('long','short'),'omitted direction')
            if tag not in ('trend','range'):
                require(row[name]==old['side'],'changed unrelated regime')
                continue
            stats = counts[name][tag]
            stats['count'] += 1
            stats['flipped'] += int(row[name]!=old['side'])
            for t,result in marks.items():
                if result in ('','0'):
                    stats[('flat' if result=='0' else 'missing')+t] += 1
                else:
                    stats['scored'+t] += 1
                    stats['correct'+t] += int(row[name]==('long' if result=='1' else 'short'))
    require(counts==methods,'direction statistics')
    return dict(locked=len(rows),sha256=sha(folder/('pairs_'+part+'.csv')))


def check(folder,assets,lock,previous):
    report = json.loads((folder/'report.json').read_text())
    require(report['ordersEnabled'] is False and report['status']=='BLOCKED','unlocked')
    secondary = folder.name=='guarded'
    require(report['freezeSha256']==sha(HOME/('guarded-freeze.json' if secondary else 'freeze.json')),'freeze')
    result = {k:paired(folder,k,report,assets) for k in ('rolling','recent')}
    parts = {}
    for part in report['metrics']:
        k = part['key']
        require(k not in parts,'duplicate')
        ref = previous[k if k in PRIMARY else 'rolling']
        require(all(part[f]==ref[f] for f in ('start','endExclusive','origin','scale','config','benchmark')),
                'comparison conditions')
        require(part['config']==lock['config'],'budget')
        path = folder/(k+'.csv')
        require(sha(path)==part['ledgerSha256'],'checksum')
        rows = read(path)
        validate(part,rows,assets)
        changes = Counter(r['regime'] for r in rows if r['originalSide']!=r['side'])
        require(set(changes)<={'trend','range'} and changes==part['flips'],'unexpected flip')
        if k=='baseline':
            for row,orig in zip(rows,read(BASE/'results/rolling.csv'),strict=True):
                require(all(row[f]==v for f,v in orig.items() if f!='policy'),'V10 path mismatch')
        parts[k] = validate_path(part,folder,part['config']['capital'],assets)
    require(set(parts)==(PRIMARY if secondary else PRIMARY|OTHERS),'missing run')
    return dict(reportSha256=sha(folder/'report.json'),pairChecks=result,periods=parts)


def audit():
    lock = json.loads((HOME/'freeze.json').read_text())
    extra = json.loads((HOME/'guarded-freeze.json').read_text())
    require(sha(HOME/'freeze.json')==extra['parent'] and sha(HERE/'guarded.py')==extra['rule'],'guarded plan')
    require(sha(HERE/'verify_earlier.py')==extra['diagnostic'],'earlier code')
    require(sha(BASE/'results/report.json')==lock['reference'],'wrong baseline')
    for k,digest in lock['code'].items():
        require(sha(HERE/k)==digest,'changed '+k)
    training = HOME/'results/training.json'
    require(sha(training)==lock['training'],'changed training')
    for record in json.loads(training.read_text()):
        t = record['lastLabelMinute']
        require(t is None or t<record['testMinute'],'lookahead label')
        require(('weights' in record)==(record['labelCount']>=lock['plan']['minLabels']),'insufficient data')
    previous = {p['key']:p for p in json.loads((BASE/'results/report.json').read_text())['metrics']}
    for k in ('rolling','recent'):
        require(sha(BASE/'results'/(k+'.csv'))==previous[k]['ledgerSha256'],'base changed')
    assets,sources = load_data()
    require(sources==lock['sources'],'different prices')
    return {name:check(HOME/name,assets,lock,previous) for name in ('results','guarded')}


if __name__=='__main__':
    data = audit()
    (HOME/'audit.json').write_text(json.dumps(dict(audit='RECONCILED',ordersEnabled=False,checks=data),
                                               allow_nan=False,indent=2)+'\n')
    print('RECONCILED',sum(len(s['periods']) for s in data.values()))
