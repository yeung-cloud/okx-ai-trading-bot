"""Range: a two-standard-deviation sweep and close back inside."""
import numpy as np
from regime import lag, prior


def entry(m, volume_ratio, cost):
    o,hi,lo,c,_ = m.feature.candles.T
    radius = 2*lag(prior(c,20,'std'))
    mid = m.mean
    close = lag(c)
    low, high = lag(lo), lag(hi)
    position = (close-low)/np.maximum(m.tick,high-low)
    lower = (low<=mid-radius) & (close>mid-radius) & (position>=.6)
    upper = (high>=mid+radius) & (close<mid+radius) & (position<=.4)
    side = np.select([lower,upper],[1,-1],0)
    room = side*(mid-close)
    valid = (room>=1.75*cost) & (volume_ratio>=.7) & (side*(close-lag(o))>0)
    quality = np.where(side>0,position,1-position)*np.sqrt(np.minimum(volume_ratio,10))
    return np.where(valid,side,0), quality
