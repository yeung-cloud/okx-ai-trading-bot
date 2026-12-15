"""Recalibrate every eight hours, from previous 28 days only."""
import argparse
from pathlib import Path
from tempfile import TemporaryDirectory
import numpy as np

import replay_v7 as v7
from pace import Pool, scan, first_per_interval, combine
from regime import lag, RANGING

BASE = v7.BASE/'rolling'
DAYS = 28
INTERVALS = DAYS*3
QUOTA = 6


def cost_adjusted(market, pool):
    f = market.feature
    close = lag(f.candles[:,3])
    # The frozen centre is the range target. In trend use ATR, not a future high.
    distance = np.where(f.regime==RANGING, abs(market.mean-close), f.atr)
    friction = 2*(.0005+market.slip)*close
    multiple = np.clip(distance/friction,1.,6.)
    score = np.where(pool.side!=0,pool.strength*np.sqrt(multiple),0.)
    return Pool(pool.side,score,pool.raw,pool.qualified)


def timed(pool, rank=QUOTA):
    """A causal threshold at the start of each UTC block. Never backfill missing trades."""
    if not 1<=rank<=INTERVALS:
        raise ValueError('rank')
    peaks = pool.strength.reshape(-1,96).max(1)
    if len(peaks)<=INTERVALS:
        raise ValueError('insufficient calibration')
    prior = np.lib.stride_tricks.sliding_window_view(peaks[:-1], INTERVALS)
    levels = np.partition(prior,-rank,axis=1)[:,-rank]
    floor = np.r_[np.full(INTERVALS,np.inf),levels].repeat(96)
    side = first_per_interval(np.where(pool.strength>=floor,pool.side,0))
    return side,levels


def signals(markets, days, rank=QUOTA, adjust=True):
    sides, history = [], []
    for market in markets:
        pool = scan(market,days)
        side, levels = timed(cost_adjusted(market,pool) if adjust else pool,rank)
        sides.append(side)
        history.append(levels)
    return combine(sides),np.column_stack(history)


def study(folder):
    m,spot,days,sources = v7.inputs()
    primary, levels = signals(m,days)
    control, _ = signals(m,days,adjust=False)
    with (folder/'thresholds.csv').open('w',newline='') as handle:
        writer = v7.csv.writer(handle)
        writer.writerow(['utc',*v7.SWAPS])
        for i,row in enumerate(levels,INTERVALS):
            writer.writerow([v7.iso(v7.START+i*96*v7.STEP),*row])
    v7.save_frozen(BASE/'freeze.json',dict(researchOnly=True,ordersEnabled=False,days=DAYS,rank=QUOTA,
                   config=v7.CFG,original=v7.stamp(),sources=[s['sha256'] for s in sources],
                   thresholds=v7.digest(folder/'thresholds.csv'),
                   code={k:v7.digest(v7.HERE/k) for k in ('plan.json','pace.py','replay_v7.py','rolling.py')}))
    a,b = (v7.TEST-v7.START)//v7.STEP,v7.COUNT
    runs = []
    for key,label,left,right,scale in [
        ('rolling','28 天动态筛选',a,b,1),
        ('bear','2022 年',v7.idx('2022-01-01'),v7.idx('2023-01-01'),1),
        ('stress','双倍交易成本',a,b,2),
        ('later','2023 年起',v7.idx('2023-01-01'),b,1),
        ('recent','2026 年 12 月 1 至 13 日',b,len(days),1),
        ('configured','原配置风险',a,b,1),
        ('volume','只按量比筛选',a,b,1)
    ]:
        runs.append(v7.run(folder,key,label,m,spot,days,control if key=='volume' else primary,
                           left,right,v7.CFG if key=='configured' else v7.capped(v7.CFG),scale))
    v7.write(folder/'report.json',dict(status='BLOCKED',ordersEnabled=False,metrics=runs,
             config=v7.capped(v7.CFG),reasons=v7.reasons(runs),freezeSha256=v7.digest(BASE/'freeze.json')))


if __name__ == '__main__':
    parser = argparse.ArgumentParser()
    parser.add_argument('--out',type=Path,default=BASE/'results')
    dest = parser.parse_args().out
    if dest.exists():
        raise SystemExit('Choose a fresh output path')
    dest.parent.mkdir(parents=True,exist_ok=True)
    with TemporaryDirectory(dir=dest.parent) as tmp:
        stage = Path(tmp)/'results'
        stage.mkdir()
        study(stage)
        stage.rename(dest)
