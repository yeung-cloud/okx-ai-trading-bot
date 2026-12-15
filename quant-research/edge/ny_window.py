"""Event-time research. No order client. Source data is shared with V4."""
import argparse
from datetime import datetime
from zoneinfo import ZoneInfo
from tempfile import TemporaryDirectory

from research_v4 import (BASE, HERE, HOME, START, TEST, END, STEP, COUNT, SWAPS, SPOTS, Market, inputs,
                         np, csv, json, Path, aggregate, study, periods, utc, iso, day_ids,
                         replay, read, collect, digest, reasons)
from regime import prior, lag, CALM, RANGING, NERVOUS
from rules import combine

PLAN = json.loads((HERE/'session.json').read_text())
FOLDER = BASE/'ny'
EARLY, BEGIN, LAST = map(utc, PLAN['priorWindow'])
NAMES = dict(sync='同步', strong='强波动', volume='放量')


def session(start, n):
    zone = ZoneInfo('America/New_York')
    hours = [datetime.fromtimestamp(start//1000 + h*3600, zone) for h in range(n//12)]
    return np.repeat([h.weekday() < 5 and h.hour == 8 for h in hours], 12) & (np.arange(n)%12 == 7)


def candidates(start, markets, spots, days):
    idx = np.arange(len(days))
    window = (session(start, len(days)) & (idx%96 > 0) & (idx%96 < 84)
              & (days == days[np.minimum(idx+12, len(days)-1)]))
    changes = []
    for spot in spots:
        close = spot[4::5, 1]
        changes.append(lag(close)/lag(close, 2)-1)
    out = {k:[] for k in PLAN['variants']}
    for m in markets:
        f = m.feature
        _, hi, lo, price, volume = f.candles.T
        close = lag(price)
        ret = close/lag(price, 2)-1
        side = np.sign(ret)
        liquid = lag(volume) >= 4*lag(prior(volume, 288, 'mean'))
        aligned = (side*changes[0] > 0) & (side*changes[1] > 0)
        # A range requires an actual close back inside the band in the trade direction.
        width = 2*lag(prior(price, 20, 'std'))
        touched = np.where(side > 0, lag(lo) <= m.mean-width, lag(hi) >= m.mean+width)
        room = side*(m.mean-close)
        edge = touched & (room < width) & (room >= 2*(close+m.mean)*(.0005+m.slip))
        allow = (((f.regime == CALM) & (side == f.trend))
                 | ((f.regime == NERVOUS) & liquid) | ((f.regime == RANGING) & edge))
        valid = window & aligned & allow & ~f.blocked & (lag(volume)>0) & (f.atr>0)
        for key in out:
            qualifies = valid & (abs(ret) >= (.006 if key=='strong' else .003))
            if key == 'volume':
                qualifies &= liquid
            out[key].append(np.where(qualifies, side, 0).astype(np.int8))
    return {k:combine(v) for k,v in out.items()}


def fit(markets, days, signals, sources):
    folds = []
    for a,b,c in periods():
        scores = {}
        for key, rule in signals.items():
            run = replay(markets, study.CFG, days, START, a, b, rule)
            scores[key] = dict(trades=len(run['ledger']), score=run['score'])
        ok = [k for k,v in scores.items() if v['trades']>=8 and v['score']>0]
        chosen = max(ok, key=lambda k:scores[k]['score']) if ok else 'cash'
        folds.append(dict(train=iso(START+a*STEP), test=iso(START+b*STEP), endExclusive=iso(START+c*STEP),
                          training=scores, selected=chosen))
    files = ['ny_window.py','session.json','research_v4.py','protocol.json','events.py']
    study.save_frozen(FOLDER/'freeze.json', dict(plan=PLAN, config=study.CFG, folds=folds,
                      code={k:digest(HERE/k) for k in files}, original=study.stamp(),
                      data=[s['sha256'] for s in sources]))
    print('Frozen', digest(FOLDER/'freeze.json'), flush=True)
    return {f['test'][:7]:f['selected'] for f in folds}, study.walk(folds, signals)


def summer():
    rules = json.loads((HOME/'instruments.json').read_text())
    markets, spots, src = [], [], []
    for sym in SWAPS+SPOTS:
        data, meta = read(sym, '1m', EARLY, LAST, BASE/'summer')
        src.append(meta)
        if sym in SWAPS:
            markets.append(Market.build(sym, aggregate(data,5), data, rules[sym], {}))
        else:
            spots.append(data[:,[0,3]])
    signals = candidates(EARLY, markets, spots, day_ids(EARLY, (LAST-EARLY)//STEP))
    return markets, spots, signals, src


def run(folder):
    m, spot, days, _, sources = inputs()
    signals = candidates(START, m, spot, days)
    choices, rolling = fit(m, days, signals, sources)
    runs = []
    for key, label, a, b, scale in [
        ('rolling','五年滚动',TEST,END,1),
        ('bear','2022 年',utc('2022-01-01'),utc('2023-01-01'),1),
        ('review','探索期后',*map(utc, PLAN['review']),1),
        ('stress','双倍成本',TEST,END,2)
    ]:
        for suffix, title, signal, policy in [('', '滚动', rolling, choices), ('_sync','固定同步',signals['sync'],'sync')]:
            name = 'sync' if suffix and key=='rolling' else key+suffix
            runs.append(study.evaluate(folder, name, title+' · '+label, m, spot, START,
                                       (a-START)//STEP, (b-START)//STEP, signal, policy, scale))
    for key in ('strong','volume'):
        runs.append(study.evaluate(folder, key, NAMES[key], m, spot, START, (TEST-START)//STEP,
                                   COUNT, signals[key], key))
    for row in runs:
        print(row['key'],row['strategy'],row['activeMonths'],flush=True)
    extra, ref, side, src = summer()
    for key in PLAN['variants']:
        runs.append(study.evaluate(folder, 'outside_'+key, '夏季 · '+NAMES[key], extra, ref,
                                   EARLY, (BEGIN-EARLY)//STEP, (LAST-EARLY)//STEP, side[key], key))
        print(runs[-1]['key'],runs[-1]['strategy'],flush=True)
    why = reasons(runs[:8:2])
    study.write(folder/'report.json',dict(status='BLOCKED',ordersEnabled=False,reasons=why,
                config=study.CFG,metrics=runs,choices=choices,earlier=src,incomplete={},
                freezeSha256=digest(FOLDER/'freeze.json')))


if __name__ == '__main__':
    parser = argparse.ArgumentParser()
    parser.add_argument('--out', type=Path, default=FOLDER/'results')
    parser.add_argument('--download', action='store_true')
    args = parser.parse_args()
    if args.download and collect(EARLY, LAST, [(s,'1m') for s in SWAPS+SPOTS], BASE/'summer'):
        raise SystemExit('missing prices')
    if args.out.exists():
        raise SystemExit('Choose an unused output directory')
    args.out.parent.mkdir(exist_ok=True, parents=True)
    with TemporaryDirectory(dir=args.out.parent) as tmp:
        folder = Path(tmp)/'results'
        folder.mkdir()
        run(folder)
        folder.rename(args.out)
