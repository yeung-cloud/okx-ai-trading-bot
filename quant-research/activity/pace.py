"""Walk-forward signal calibration. No order methods or account credentials."""
from dataclasses import dataclass

import numpy as np
from regime import lag, prior, CALM, NERVOUS, RANGING
from rules import combine, first_per_interval


@dataclass
class Pool:
    side: np.ndarray
    strength: np.ndarray
    raw: np.ndarray
    qualified: np.ndarray


def scan(market, days):
    f = market.feature
    o, h, l, c, v = f.candles.T
    pos = np.arange(len(days))
    # All decisions use the last fully closed bar and earlier bars.
    close, volume = lag(c), lag(v)
    avg = lag(prior(v, 288, 'mean'))
    relative = np.divide(volume, avg, out=np.zeros_like(close), where=avg > 0)
    cost = close * 2 * (.0005 + market.slip)
    # Use the first controlled retracement after a break, not the breakout price.
    breakout = lag(market.signals[12])
    delta = breakout * (close - lag(c, 2))
    same = (lag(f.regime) == f.regime) & (breakout == f.trend)
    retest = same & (delta < 0) & (-delta <= .5 * lag(f.atr)) & (lag(relative) >= 1.5)
    direction = np.where(retest & (f.atr >= 1.5*cost), breakout, 0)
    # A range needs a two-sigma touch, close back inside, price rejection and room for fees.
    edge = market.signals[12]
    back = edge * (close-lag(o)) > 0
    room = edge * (market.mean-close)
    reward = room >= 2.5*(.0005+market.slip)*(market.mean+close)
    band = np.where(back & reward & (relative>=1), edge, 0)
    side = np.select([f.regime==RANGING, (f.regime==CALM)|(f.regime==NERVOUS)],
                     [band, direction], default=0)
    clear = (~f.blocked) & (f.atr>0) & (volume>0) & (lag(v,2)>0)
    safe = ((pos%96>0) & (pos%96<84) &
            (days == days[np.minimum(pos+12,len(days)-1)]))
    strength = np.where(f.regime==RANGING, relative, lag(relative))
    accepted = clear & safe & (side!=0) & np.isfinite(strength)
    return Pool(np.where(accepted,side,0).astype(np.int8),
                np.where(accepted,strength,0.), side!=0, clear & (side!=0))


def threshold(pool, start, end, monthly):
    """Prior eight-hour maxima calibrate frequency. No future ranking in trading."""
    if not (0 <= start < end <= len(pool.side)) or start%96 or end%96 or monthly<=0:
        raise ValueError('unaligned training window or invalid monthly rate')
    peaks = pool.strength[start:end].reshape(-1,96).max(1)
    wanted = max(1, round(monthly * (end-start)/(288*30.4375)))
    # When data is sparse, use the existing floor, never manufacture a setup.
    return float(np.sort(peaks)[-min(wanted,len(peaks))])


def apply(pool, floor, start, end):
    score = pool.strength[start:end]
    return first_per_interval(np.where(score >= floor, pool.side[start:end], 0))


def walk(pools, folds, monthly):
    sides = [np.zeros_like(p.side) for p in pools]
    history = []
    for start, split, end in folds:
        if not split < end <= len(sides[0]) or end%96:
            raise ValueError('invalid test boundary')
        floors = [threshold(p, start, split, monthly) for p in pools]
        for p, arr, level in zip(pools, sides, floors, strict=True):
            arr[split:end] = apply(p, level, split, end)
        history.append(dict(train=start, test=split, end=end, thresholds=floors))
    return combine(sides), history
