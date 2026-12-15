"""Trade a one-minute reclaim of the closed five-minute EMA."""
import numpy as np


def find(x):
    d = np.sign(x.momentum)
    touch = np.where(d>0, x.low<=x.ema, x.high>=x.ema)
    move = d*(x.close-x.ema)
    ok = touch & (move>0) & (move<=x.atr) & (d*(x.close-x.open)>0)
    ok &= (x.atr>=.85*x.cost) & (x.volume>=.8)
    return np.where(ok,d,0), x.volume*(1+move/x.atr)
