"""Continue a confirmed breakout only on fresh one-minute expansion."""
import numpy as np


def find(x):
    d = np.sign(x.momentum)
    extended = np.where(d>0, x.close>x.high3, x.close<x.low3)
    ok = extended & (d*(x.close-x.open)>0) & (x.volume>=1.2) & (x.atr>=x.cost)
    return np.where(ok,d,0), x.volume*np.where(d>0,x.location,1-x.location)
