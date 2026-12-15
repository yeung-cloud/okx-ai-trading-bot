"""Follow the hourly trend. First decision after a confirmed 5m breakout."""
import numpy as np
from regime import lag, prior

MINUTES = 60


def entries(f, window):
    _,hi,lo,c,_=f.candles.T
    return np.select([(f.trend>0)&(lag(c)>lag(prior(hi,window,'max'))),
                      (f.trend<0)&(lag(c)<lag(prior(lo,window,'min')))], [1,-1], default=0)


def levels(direction, entry, atr, previous, mean):
    return entry-direction*1.5*atr, None


def trail(direction, stop, close, atr):
    return direction*max(direction*stop, direction*close-2*atr)
