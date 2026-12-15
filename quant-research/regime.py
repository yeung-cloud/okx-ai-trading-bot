"""Timestamp t denotes bar OPEN. Every signal at t only sees bars ending by t."""
from dataclasses import dataclass

import numpy as np
from numpy.lib.stride_tricks import sliding_window_view as windows

UNKNOWN, CALM, RANGING, NERVOUS, FREE_FALL = range(5)
NAMES = ('warmup', 'calm', 'ranging', 'nervous', 'free_fall')


def aggregate(bars, width):
    groups = bars.reshape(-1,width,5)
    return np.column_stack([groups[:,0,0], groups[:,:,1].max(1),
                            groups[:,:,2].min(1), groups[:,-1,3], groups[:,:,4].sum(1)])


def prior(x, n, kind):
    out = np.full(len(x),np.nan)
    if len(x)>n:
        out[n:] = getattr(windows(x[:-1], n),kind)(axis=1)
    return out


def lag(x, n=1):
    out = np.full(len(x),np.nan)
    out[n:] = x[:-n]
    return out


def ema(x, n):
    out = np.full(len(x),np.nan)
    if len(x)>n:
        value=x[:n].mean()
        out[n]=value
        for i in range(n+1,len(x)):
            value += (x[i-1]-value)*2/(n+1)
            out[i]=value
    return out


def confirm(candidates):
    tags = np.zeros(len(candidates),np.int8)
    blocked = np.ones(len(candidates),bool)
    last = count = active = safe = 0
    for i,x in enumerate(candidates):
        if x == UNKNOWN:
            last = count = active = safe = 0
            continue
        count = count+1 if last==x else 1
        last=x
        if count>=3:
            active=x
        safe = 0 if x==FREE_FALL else safe+1
        blocked[i] = safe<3 or active in (UNKNOWN, FREE_FALL)
        tags[i]=active
    return tags,blocked


def classify(hourly):
    _,h,l,c,_=hourly.T
    amp=(h-l)/c
    baseline=lag(prior(amp,72,'mean'),14)
    ratio=np.divide(prior(amp,14,'mean'),baseline,out=np.full(len(c),np.nan),where=baseline>0)
    path=prior(np.abs(c-lag(c)),12,'sum')
    efficiency=np.divide(np.abs(lag(c)-lag(c,13)),path,out=np.zeros(len(c)),where=path>0)
    ret=lag(c)/lag(c,7)-1
    raw=np.select([~np.isfinite(ratio),ret<=-0.04,ratio>=1.5,efficiency<.35],
                  [UNKNOWN,FREE_FALL,NERVOUS,RANGING],default=CALM)
    tags,blocked=confirm(raw)
    return tags,blocked,raw,ret,ratio,efficiency


@dataclass
class Features:
    candles: np.ndarray
    regime: np.ndarray
    blocked: np.ndarray
    trend: np.ndarray
    atr: np.ndarray


def features(five):
    hourly=aggregate(five,12)
    tags,blocked,*_=classify(hourly)
    close=hourly[:,3]
    trend=np.sign(ema(close,20)-ema(close,50))
    _,hi,lo,c,_=five.T
    tr=np.maximum(hi-lo,np.maximum(abs(hi-lag(c)),abs(lo-lag(c))))
    return Features(five,tags.repeat(12),blocked.repeat(12),
                    np.nan_to_num(trend).repeat(12),prior(tr,14,'mean'))
