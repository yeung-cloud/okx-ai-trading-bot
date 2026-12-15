"""Fade the outside of a lagged 20-bar range, never a middle-of-band trade."""
import numpy as np


def find(x):
    low = (x.low<=x.mid-1.6*x.sigma) & (x.close>x.mid-1.6*x.sigma) & (x.location>=.6)
    high = (x.high>=x.mid+1.6*x.sigma) & (x.close<x.mid+1.6*x.sigma) & (x.location<=.4)
    d = np.select([low,high],[1,-1],0)
    room = d*(x.mid-x.close)
    ok = (room>=1.75*x.cost) & (x.volume>=.7) & (d*(x.close-x.open)>0)
    return np.where(ok,d,0), np.where(d>0,x.location,1-x.location)*np.sqrt(x.volume)
