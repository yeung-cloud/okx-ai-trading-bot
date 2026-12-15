"""Calm: resume the hourly EMA trend after a five-minute pullback."""
import numpy as np
from regime import ema, lag


def entry(m, volume_ratio, cost):
    f = m.feature
    o, hi, lo, c, _ = f.candles.T
    # The reference average was fixed before the signal candle opened.
    anchor = lag(ema(c, 12))
    d = f.trend
    touched = np.where(d>0, lag(lo)<=anchor, lag(hi)>=anchor)
    reclaimed = (lag(c)-anchor)*d > 0
    rising = (lag(c)-lag(o))*d > 0
    valid = touched & reclaimed & rising & (volume_ratio>=.8) & (f.atr>=cost)
    quality = volume_ratio * (1 + np.clip(d*(lag(c)-anchor)/np.maximum(f.atr,m.tick),0,1))
    return np.where(valid,d,0), quality
