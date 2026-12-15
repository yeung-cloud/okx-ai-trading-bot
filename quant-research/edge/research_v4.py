"""Offline study. The sole optional network step is collection of public candles."""
import argparse
import csv
import json
from pathlib import Path
import sys
from tempfile import TemporaryDirectory

import numpy as np

HERE = Path(__file__).resolve().parent
sys.path[:0] = [str(HERE.parent), str(HERE.parent/'challenge')]
import study
from backtest import STEP, Market, day_ids, replay
from exam import START, END, COUNT, TEST, DATA, HOME, ROOT, checked, digest, minutes, periods
from feed import collect, iso, read, utc, SPOTS, SWAPS
from regime import aggregate
from events import signals

BASE = ROOT/'edge'
PLAN = json.loads((HERE/'protocol.json').read_text())
EARLY, BEGIN, LAST = map(utc, PLAN['priorWindow'])
VARIANTS = PLAN['variants']
LABEL = dict(basis='基差背离', shock='冲击反转', cascade='基差共振')


def inputs(earlier=False):
    markets, spots, s5, source = [], [], [], []
    rules = json.loads((HOME/'instruments.json').read_text())
    carry = {s: {} for s in SWAPS}
    if not earlier:
        path = DATA/'funding.csv'
        source.append(checked(path))
        with path.open() as stream:
            for row in csv.DictReader(stream):
                i = (int(row['timestamp_ms']) - START) // 60000
                rates = carry[row['symbol']]
                if i in rates or not np.isfinite(float(row['rate'])):
                    raise ValueError('invalid settlement')
                rates[i] = float(row['rate'])
    for symbol in SWAPS + SPOTS:
        a, meta = read(symbol, '1m', EARLY, LAST, BASE/'raw') if earlier else minutes(symbol)
        source.append(meta)
        five = aggregate(a, 5)
        if symbol in SWAPS:
            markets.append(Market.build(symbol, five, a, rules[symbol], carry[symbol]))
        else:
            spots.append(a[:, [0, 3]])
            s5.append(five)
    days = day_ids(EARLY if earlier else START, len(s5[0]))
    return markets, spots, days, signals(markets, s5, days), source


def select(scores):
    valid = [name for name in VARIANTS if 'unscorable' not in scores[name] and scores[name]['score'] > 0
             and scores[name]['trades'] >= PLAN['training']['minTrades']]
    return max(valid, key=lambda k: scores[k]['score']) if valid else 'cash'


def freeze(markets, days, sides, source):
    folds = []
    for lo, split, end in periods():
        scores = {}
        for key in VARIANTS:
            try:
                run = replay(markets, study.CFG, days, START, lo, split, sides[key])
            except ValueError as err:
                if not str(err).startswith('No volume at projected exit '):
                    raise
                scores[key] = dict(unscorable=str(err))
            else:
                scores[key] = dict(score=run['score'], trades=len(run['ledger']))
        folds.append(dict(train=iso(START+STEP*lo), test=iso(START+STEP*split),
                          endExclusive=iso(START+STEP*end), training=scores, selected=select(scores)))
    record = dict(plan=PLAN, config=study.CFG, folds=folds, original=study.stamp(),
                  code={n:digest(HERE/n) for n in ('protocol.json','research_v4.py','events.py')},
                  data=[r['sha256'] for r in source])
    study.save_frozen(BASE/'freeze.json', record)
    print('Frozen', digest(BASE/'freeze.json'), flush=True)
    return {f['test'][:7]:f['selected'] for f in folds}, study.walk(folds, sides)


def reasons(runs):
    issues = []
    required = PLAN['activityDiagnostic']
    for part in runs:
        key, label = part['key'], part['period']
        s, b = part['strategy'], part['benchmark']
        if key != 'review':
            if s['trades'] < required['bearEntries' if key == 'bear' else 'fiveYearEntries']:
                issues.append(label+' 样本不足')
            if key != 'bear' and part['activeMonths'] < required['activeMonths']:
                issues.append(label+' 活跃月份不足')
        if s['returnPct'] <= 0:
            issues.append(label+' 净收益未达到正值')
        if s['sharpe'] is None or b['sharpe'] is None or s['sharpe'] <= b['sharpe']:
            issues.append(label+' 夏普未胜出或不可计算')
        if s['drawdownPct'] >= b['drawdownPct']:
            issues.append(label+' 最大回撤未改善')
        if part['brakes'] or part['stopOverruns']:
            issues.append(label+' 触发刹车或出现超预算损失')
    return issues + ['历史重复使用，资金费、盘口及跨周期数据尚未全部核实', '仅限离线研究，禁止下单']


def evaluate(folder):
    markets, spots, days, sides, src = inputs()
    choices, rolling = freeze(markets, days, sides, src)
    runs = []
    for key, label, left, right, scale in [
        ('rolling', '五年滚动', TEST, END, 1),
        ('bear', '2022 年', utc('2022-01-01'), utc('2023-01-01'), 1),
        ('review', '探索期后滚动', *map(utc, PLAN['review']), 1),
        ('stress', '双倍成本', TEST, END, 2)
    ]:
        runs.append(study.evaluate(folder, key, label, markets, spots, START,
                                   (left-START)//STEP, (right-START)//STEP, rolling, choices, scale))
    why = reasons(runs)
    incomplete = {}
    for k in VARIANTS:
        try:
            runs.append(study.evaluate(folder, k, LABEL[k], markets, spots, START,
                                       (TEST-START)//STEP, COUNT, sides[k], k))
        except ValueError as err:
            if not str(err).startswith('No volume at projected exit '):
                raise
            incomplete[k] = str(err)
            why.append(LABEL[k]+' 固定规则无法完成回放，预计退出分钟无成交量')
    for row in runs:
        print(row['key'], row['strategy'], row['activeMonths'], flush=True)
    extra, bench, _, prior, records = inputs(True)
    for k in VARIANTS:
        runs.append(study.evaluate(folder, 'outside_'+k, '补充期 · '+LABEL[k], extra, bench,
                                   EARLY, (BEGIN-EARLY)//STEP, (LAST-EARLY)//STEP, prior[k], k))
        print(runs[-1]['key'], runs[-1]['strategy'], flush=True)
    study.write(folder/'report.json', dict(status='BLOCKED', ordersEnabled=False,
                config=study.CFG, metrics=runs, reasons=why, choices=choices,
                earlier=records, incomplete=incomplete, freezeSha256=digest(BASE/'freeze.json')))


if __name__ == '__main__':
    parser = argparse.ArgumentParser()
    parser.add_argument('--download', action='store_true')
    parser.add_argument('--out', type=Path, default=BASE/'results')
    args = parser.parse_args()
    if args.download and collect(EARLY, LAST, [(s,'1m') for s in SWAPS+SPOTS], BASE/'raw'):
        raise SystemExit('missing public data')
    if args.out.exists():
        raise SystemExit('Output exists, select a new directory.')
    args.out.parent.mkdir(parents=True, exist_ok=True)
    with TemporaryDirectory(dir=args.out.parent) as tmp:
        folder = Path(tmp)/'study'
        folder.mkdir()
        evaluate(folder)
        folder.rename(args.out)
