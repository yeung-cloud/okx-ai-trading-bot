"""Nervous: trade a rejected one-hour extreme with the existing half-size/wide-stop exit."""
import numpy as np
from regime import prior, lag


def entry(m, volume_ratio, cost):
    o,h,l,c,_ = m.feature.candles.T
    high,low,close,opening = lag(h),lag(l),lag(c),lag(o)
    ceiling = lag(prior(h,12,'max'))
    floor = lag(prior(l,12,'min'))
    span = np.maximum(high-low,m.tick)
    top = (high-np.maximum(close,opening))/span
    bottom = (np.minimum(close,opening)-low)/span
    failed_low = (low<floor) & (close>floor) & (close<ceiling) & (bottom>=.4)
    failed_high = (high>ceiling) & (close<ceiling) & (close>floor) & (top>=.4)
    side = np.select([failed_low & ~failed_high,failed_high & ~failed_low],[1,-1],0)
    valid = (volume_ratio>=1.25) & (span>=2*cost)
    return np.where(valid,side,0), np.maximum(top,bottom)*np.sqrt(volume_ratio)
