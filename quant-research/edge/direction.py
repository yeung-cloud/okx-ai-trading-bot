"""Directional confirmation research. V3 signals have no access to subsequent returns."""
import argparse
import json
from pathlib import Path
import sys
from tempfile import TemporaryDirectory

import numpy as np

from research_v4 import (BASE, HERE, HOME, START, TEST, END, STEP, COUNT, SWAPS, SPOTS, Market,
                         aggregate, study, periods, utc, iso, day_ids, replay, read, collect,
                         digest, reasons, minutes, checked, DATA, csv)
from regime import CALM, RANGING, NERVOUS, lag
from rules import combine, first_per_interval
sys.path.insert(0, str(HERE.parent/'execution'))
from signals import candidates as confirmation

PLAN = json.loads((HERE/'direction.json').read_text())
FOLDER = BASE/'direction'
EARLY, BEGIN, LAST = map(utc, PLAN['priorWindow'])
NAMES = dict(anchor='分状态确认', broad='统一方向确认', mirror='反向对照')


def assign(markets, signals):
    result = {name:[] for name in PLAN['variants']}
    for k, market in enumerate(markets):
        f = market.feature
        pullback = signals['pullback'][1][k]
        spot = signals['spot'][1][k]
        both = np.where(pullback == lag(spot), pullback, 0)
        calm = f.regime == CALM
        allowed = (calm | (f.regime==RANGING) | (f.regime==NERVOUS)) & ~f.blocked
        main = np.where(spot < 0, spot, np.maximum(pullback,0))
        mirror = np.where(spot > 0, spot, np.minimum(pullback,0))
        for name, side in [('anchor',np.where(calm,main,both)),('broad',main),('mirror',mirror)]:
            ok = allowed & (~calm | (f.trend==side))
            result[name].append(first_per_interval(np.where(ok,side,0)))
    return {k:combine(v) for k,v in result.items()}


def load(early=False):
    markets, spots, s5, source = [], [], [], []
    rules = json.loads((HOME/'instruments.json').read_text())
    funding = {s:{} for s in SWAPS}
    if not early:
        path = DATA/'funding.csv'
        source.append(checked(path))
        with path.open() as f:
            for r in csv.DictReader(f):
                rates = funding[r['symbol']]
                i = (int(r['timestamp_ms'])-START)//60000
                if i in rates or not np.isfinite(float(r['rate'])):
                    raise ValueError('invalid funding')
                rates[i] = float(r['rate'])
    for sym in SWAPS+SPOTS:
        a, meta = read(sym,'1m',EARLY,LAST,BASE/'spring') if early else minutes(sym)
        source.append(meta)
        five = aggregate(a,5)
        if sym in SWAPS:
            markets.append(Market.build(sym,five,a,rules[sym],funding[sym]))
        else:
            s5.append(five)
            spots.append(a[:,[0,3]])
    days = day_ids(EARLY if early else START,len(s5[0]))
    return markets, spots, days, assign(markets,confirmation(markets,s5,days)), source


def freeze(markets, days, signals, sources):
    folds = []
    for a,b,c in periods():
        scores = {}
        for key in ('anchor','broad'):
            trial = replay(markets,study.CFG,days,START,a,b,signals[key])
            scores[key] = dict(score=trial['score'],trades=len(trial['ledger']))
        valid = [k for k,s in scores.items() if s['trades']>=8 and s['score']>0]
        choice = max(valid,key=lambda k:scores[k]['score']) if valid else 'cash'
        folds.append(dict(train=iso(START+a*STEP),test=iso(START+b*STEP),
                          endExclusive=iso(START+c*STEP),training=scores,selected=choice))
    original = dict(study.stamp(), **{'execution/signals.py':digest(HERE.parent/'execution/signals.py')})
    files = ('research_v4.py','protocol.json','events.py','direction.py','direction.json')
    study.save_frozen(FOLDER/'freeze.json', dict(plan=PLAN,config=study.CFG,folds=folds,
                      code={k:digest(HERE/k) for k in files},original=original,
                      data=[s['sha256'] for s in sources]))
    print('Frozen',digest(FOLDER/'freeze.json'),flush=True)
    return {f['test'][:7]:f['selected'] for f in folds},study.walk(folds,signals)


def evaluate(folder):
    markets, spots, days, signals, src = load()
    choices, rolling = freeze(markets, days, signals, src)
    runs = []
    for key, label, left, right, scale in [
        ('rolling','五年',TEST,END,1),('bear','2022 年',utc('2022-01-01'),utc('2023-01-01'),1),
        ('review','2023 年起',*map(utc, PLAN['review']),1),('stress','双倍成本',TEST,END,2)
    ]:
        for fixed in (False,True):
            name = ('anchor' if key=='rolling' else key+'_anchor') if fixed else key
            side, policy = (signals['anchor'],'anchor') if fixed else (rolling, choices)
            runs.append(study.evaluate(folder,name,('固定 · ' if fixed else '滚动 · ')+label,
                                       markets,spots,START,(left-START)//STEP,(right-START)//STEP,
                                       side,policy,scale))
    for key in ('broad','mirror'):
        runs.append(study.evaluate(folder,key,NAMES[key],markets,spots,START,
                                   (TEST-START)//STEP,COUNT,signals[key],key))
    for row in runs:
        print(row['key'],row['strategy'],row['activeMonths'],flush=True)
    extra, bench, _, outside, records = load(True)
    for k in PLAN['variants']:
        runs.append(study.evaluate(folder,'outside_'+k,'春季 · '+NAMES[k],extra,bench,
                                   EARLY,(BEGIN-EARLY)//STEP,(LAST-EARLY)//STEP,outside[k],k))
        print(runs[-1]['key'],runs[-1]['strategy'],flush=True)
    study.write(folder/'report.json',dict(status='BLOCKED',ordersEnabled=False,
                reasons=reasons(runs[:8:2]),config=study.CFG,metrics=runs,choices=choices,
                earlier=records,incomplete={},freezeSha256=digest(FOLDER/'freeze.json')))


if __name__ == '__main__':
    parser = argparse.ArgumentParser()
    parser.add_argument('--out',type=Path,default=FOLDER/'results')
    parser.add_argument('--download',action='store_true')
    args = parser.parse_args()
    if args.download and collect(EARLY,LAST,[(s,'1m') for s in SWAPS+SPOTS],BASE/'spring'):
        raise SystemExit('incomplete public data')
    if args.out.exists():
        raise SystemExit('Choose an unused output directory')
    args.out.parent.mkdir(parents=True,exist_ok=True)
    with TemporaryDirectory(dir=args.out.parent) as tmp:
        stage = Path(tmp)/'results'
        stage.mkdir()
        evaluate(stage)
        stage.rename(args.out)
