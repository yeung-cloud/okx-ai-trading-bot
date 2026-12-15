"""Re-enter a two-standard-deviation band, targeting its frozen centre."""
import numpy as np
from regime import prior, lag

MINUTES = 60


def entries(f):
    _,hi,lo,c,_=f.candles.T
    mid=prior(c,20,'mean')
    radius=2*prior(c,20,'std')
    side=np.select([(lo<=mid-radius)&(c>mid-radius)&(c<mid),
                    (hi>=mid+radius)&(c<mid+radius)&(c>mid)], [1,-1], default=0)
    return np.nan_to_num(lag(side)).astype(np.int8),lag(mid)


def levels(direction, entry, atr, previous, mean):
    edge = previous[2] if direction==1 else previous[1]
    return edge-direction*0.5*atr, mean
