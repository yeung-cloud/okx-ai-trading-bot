"""V9. Separate rolling thresholds for each symbol AND each confirmed hourly state."""
from pathlib import Path
import sys
import numpy as np

HERE = Path(__file__).resolve().parent
sys.path.insert(0,str(HERE.parent/'activity'))
import replay_v7 as engine
from regime import CALM, RANGING, NERVOUS, FREE_FALL, NAMES, lag, prior
from rules import first_per_interval, combine
import trend, range_edge, volatility, crash

ROUTES = {CALM:trend,RANGING:range_edge,NERVOUS:volatility,FREE_FALL:crash}
BLOCK = 96
LOOKBACK = 84
RANK = {CALM:.55, RANGING:.60, NERVOUS:.45}
RISK_PCT = .01


def budget(cfg, percent=RISK_PCT):
    if not 0<percent<=.05:
        raise ValueError('invalid research risk cap')
    trade = cfg['trade']
    return dict(cfg,trade=dict(trade,percent=min(percent,trade.get('percent') or 1)))


def calibrate(scores, present, percentile):
    """Use preceding completed blocks in this state. No-opportunity blocks carry zero."""
    if len(scores)%BLOCK or len(scores)<=LOOKBACK*BLOCK:
        raise ValueError('insufficient or incomplete UTC blocks')
    peaks = scores.reshape(-1,BLOCK).max(1)
    exposure = present.reshape(-1,BLOCK).any(1)
    floors = np.full(len(peaks),np.inf)
    for i in range(LOOKBACK,len(peaks)):
        sample = peaks[i-LOOKBACK:i][exposure[i-LOOKBACK:i]]
        if len(sample)>=6:
            floors[i] = np.partition(sample,int(percentile*(len(sample)-1)))[int(percentile*(len(sample)-1))]
        else:
            # Insufficient history for a relative cut. All hard pattern tests still apply.
            floors[i] = 0.
    return floors


def evaluate_market(m, days):
    f = m.feature
    idx = np.arange(len(days))
    v = f.candles[:,4]
    avg = lag(prior(v,288,'mean'))
    ratio = np.divide(lag(v),avg,out=np.zeros_like(avg),where=avg>0)
    cost = 2*(.0005+m.slip)*lag(f.candles[:,3])
    fresh = (lag(m.bars[4::5,4])>0) & (lag(v)>0) & (lag(v,2)>0) & (f.atr>0) & np.isfinite(ratio)
    safe = (~f.blocked) & fresh & (idx%BLOCK>0) & (idx%BLOCK<84)
    safe &= days==days[np.minimum(idx+12,len(days)-1)]
    direction = np.zeros(len(days),dtype=np.int8)
    raw = np.zeros(len(days),dtype=np.int8)
    score = np.zeros(len(days))
    levels = np.full(len(days),np.inf)
    history = {}
    for tag,rule in ROUTES.items():
        side, strength = rule.entry(m,ratio,cost)
        state = f.regime==tag
        raw[state] = side[state]
        if tag==FREE_FALL:
            if np.any(side[state]):
                raise ValueError('unexpected crash entry')
            continue
        eligible = state & safe & (side!=0) & np.isfinite(strength)
        grade = np.where(eligible,strength,0.)
        cuts = calibrate(grade,state & safe,RANK[tag])
        history[NAMES[tag]] = cuts
        levels[state] = cuts.repeat(BLOCK)[state]
        score[eligible] = grade[eligible]
        keep = eligible & (grade>=levels)
        direction[keep] = side[keep]
    filtered = first_per_interval(direction)
    return filtered, dict(raw=raw,valid=safe,score=score,floor=levels,passed=direction,history=history)


def signals(markets,days):
    pairs = [evaluate_market(m,days) for m in markets]
    return combine([p[0] for p in pairs]), [p[1] for p in pairs]


def coverage(markets, days, details):
    """First setup of a UTC day uses the hard pattern filters. Further signals
    require a high within-regime score. No entry unless the strategy fires."""
    starts = []
    high = []
    for market, detail in zip(markets,details,strict=True):
        f = market.feature
        eligible = (detail['score']>0) & detail['valid']
        eligible[:BLOCK*LOOKBACK] = False
        starts.append(eligible)
        strict = np.zeros(len(days),dtype=bool)
        for tag in RANK:
            here = f.regime==tag
            level = calibrate(np.where(here,detail['score'],0.),here & detail['valid'],.8)
            strict |= here & (detail['score']>=level.repeat(BLOCK))
        high.append(strict)
    counts = (starts[0]|starts[1]).reshape(-1,288).cumsum(axis=1).ravel()
    return combine([first_per_interval(np.where(start & ((counts==1)|strong),detail['raw'],0))
                    for start,strong,detail in zip(starts,high,details,strict=True)])
