"""A failed sweep of the preceding 15 completed minutes."""
import numpy as np


def find(x):
    back = (x.close>x.low15) & (x.close<x.high15)
    bottom = (np.minimum(x.open,x.close)-x.low)/x.span
    top = (x.high-np.maximum(x.open,x.close))/x.span
    long = (x.low<x.low15) & (x.high<=x.high15) & (bottom>=.4)
    short = (x.high>x.high15) & (x.low>=x.low15) & (top>=.4)
    d = np.select([long,short],[1,-1],0)
    ok = back & (x.volume>=1) & (x.span>=.8*x.cost)
    return np.where(ok,d,0), np.maximum(top,bottom)*np.sqrt(x.volume)
