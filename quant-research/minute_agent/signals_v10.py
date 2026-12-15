"""Deterministic minute candidates. Index i only consumes prices through i-1."""
from dataclasses import dataclass
from pathlib import Path
from types import SimpleNamespace
import sys
import numpy as np

HERE = Path(__file__).resolve().parent
sys.path.insert(0,str(HERE.parent/'activity'))
import replay_v7 as base
from regime import ema, lag, prior, NERVOUS, FREE_FALL
import trend_minute, ranging, breakout, transition, free_fall

TREND, RANGE, BREAK, MIXED, CRASH = range(1,6)
LABEL = ('warmup','trend','range','breakout','transition','free_fall')
RULES = {TREND:trend_minute,RANGE:ranging,BREAK:breakout,MIXED:transition,CRASH:free_fall}
DAY = 1440
LOOKBACK = 28


def wilder(x, n=14):
    return ema(x,2*n-1)


def classify(market):
    o,h,l,c,v = market.feature.candles.T
    close = lag(c)
    path = abs(lag(c,12)-lag(o,12))+prior(abs(c-close),11,'sum')
    efficiency = np.divide(abs(close-lag(o,12)),path,out=np.zeros_like(close),where=path>0)
    mean = ema(c,20)
    sign = np.sign(close-mean)
    cross = (sign*lag(sign)<0).astype(float)
    crosses = prior(cross,10,'sum')+cross
    up,down = h-lag(h),lag(l)-l
    plus = wilder(np.where((up>down)&(up>0),up,0.))
    minus = wilder(np.where((down>up)&(down>0),down,0.))
    dx = np.divide(100*abs(plus-minus),plus+minus,out=np.zeros_like(close),where=plus+minus>0)
    adx = wilder(dx)
    hi,lo = prior(h,12,'max'),prior(l,12,'min')
    pos = (close-lo)/np.maximum(hi-lo,market.tick)
    delta = close/lag(o,3)-1
    expansion = prior(v,2,'max')>=1.5*lag(prior(v,10,'mean'),2)
    impulse = expansion & (((delta>=.0045)&(pos>=.92))|((delta<=-.0045)&(pos<=.08)))
    trending = (efficiency>=.5)|((adx>=28)&(crosses<=1))
    sideways = (efficiency<.3)&((adx<22)|(crosses>=3))
    raw = np.select([impulse,trending,sideways],[BREAK,TREND,RANGE],MIXED)
    # A change becomes active on the third agreement. Never backdate the change.
    agree = (raw==lag(raw)) & (raw==lag(raw,2))
    last = np.maximum.accumulate(np.where(agree,np.arange(len(c)),0))
    state = np.where(last>0,raw[last],0)
    state = np.where(market.feature.regime==FREE_FALL,CRASH,state)
    return state.astype(np.int8)


@dataclass
class Candidates:
    regime: np.ndarray
    side: np.ndarray
    score: np.ndarray
    mid: np.ndarray
    eligible: np.ndarray


def identify(market,days):
    f = market.feature
    state = classify(market)
    at = np.arange(len(market.bars))
    k = at//5
    valid = (~f.blocked[k]) & (f.atr[k]>0) & (at%480>=5) & (at%480<420)
    valid &= days[k]==days[np.minimum(k+12,len(days)-1)]
    raw_o,raw_h,raw_l,raw_c,raw_v = market.bars.T
    op,h,l,c,v = (lag(s) for s in (raw_o,raw_h,raw_l,raw_c,raw_v))
    meanvol = lag(prior(raw_v,60,'mean'))
    volume = np.divide(v,meanvol,out=np.zeros_like(c),where=meanvol>0)
    valid &= (v>0)&(lag(v)>0)&(meanvol>0)
    span = np.maximum(h-l,market.tick)
    five_close = f.candles[:,3]
    mid = prior(five_close,20,'mean')
    minute_state = state[k]
    # Static, completed 5m references, with a new 1m trigger on every close.
    x = SimpleNamespace(open=op,high=h,low=l,close=c,volume=volume,span=span,
        atr=np.maximum(f.atr[k],market.tick),cost=c*2*(.0005+market.slip),
        location=(c-l)/span,ema=ema(five_close,8)[k],mid=mid[k],
        momentum=(lag(five_close)-lag(five_close,13))[k],
        sigma=prior(five_close,20,'std')[k],
        high3=lag(prior(raw_h,3,'max')),low3=lag(prior(raw_l,3,'min')),
        high15=lag(prior(raw_h,15,'max')),low15=lag(prior(raw_l,15,'min')))
    direction = np.zeros(len(at),np.int8)
    score = np.zeros(len(at))
    for tag, rule in RULES.items():
        side,value = rule.find(x)
        mask = valid & (minute_state==tag) & (side!=0) & np.isfinite(value) & (value>0)
        if tag==TREND:
            # A known opposite hourly direction would trigger an immediate exit.
            mask &= (side==f.trend[k])
        direction[mask] = side[mask]
        score[mask] = value[mask]
    return Candidates(minute_state,direction,score,mid,valid)


def select(pool, pace):
    """Fit relative score cuts separately for each regime on the prior 28 UTC days."""
    if len(pool.side)%DAY or not np.isfinite(pace) or pace<=0:
        raise ValueError('invalid calendar or pace')
    count = len(pool.side)//DAY
    cuts = np.full((count,CRASH+1),np.inf)
    for tag in (TREND,RANGE,BREAK,MIXED):
        seen = (pool.regime==tag)&pool.eligible
        exposure = seen.reshape(count,DAY).sum(1)
        total = pool.eligible.reshape(count,DAY).sum(1)
        indices = np.flatnonzero(seen & (pool.side!=0))
        values = pool.score[indices]
        offsets = np.searchsorted(indices,np.arange(count+1)*DAY)
        for day in range(LOOKBACK,count):
            a = day-LOOKBACK
            history = values[offsets[a]:offsets[day]]
            share = exposure[a:day].sum()/max(1,total[a:day].sum())
            n = max(1,round(pace*LOOKBACK*share))
            cuts[day,tag] = np.partition(history,-n)[-n] if len(history)>n else 0.
    limit = cuts[np.arange(len(pool.side))//DAY,pool.regime]
    return np.where(pool.score>=limit,pool.side,0).astype(np.int8),cuts
