"""Prespecified entry screens. Candidates are research copies, never executable orders."""
import numpy as np

from regime import lag, prior, CALM, RANGING, NERVOUS
from strategies.calm import entries as breakout


def first_per_interval(side):
    """After a signal, later values cannot change which was first in its interval."""
    seen = (side.reshape(-1,96)!=0).cumsum(axis=1)
    return np.where(seen.ravel()==1,side,0).astype(np.int8)


def generate(m, days):
    f=m.feature
    o,h,l,c,v=f.candles.T
    close=lag(c)
    hi=lag(h)
    lo=lag(l)
    opening=lag(o)
    spread=np.maximum(hi-lo,m.tick)
    location=(close-lo)/spread
    volume=lag(v)
    norm=lag(prior(v,288,'mean'))
    cost=2*(.0005+m.slip)*close
    # Enter only on an earlier closed bar; the execution bar's price isn't a filter.
    t=np.arange(len(c))
    horizon=np.minimum(t+12,len(days)-1)
    eligible=(~f.blocked)&(f.atr>0)&(volume>0)&(norm>0)&(t%96>0)&(t%96<84)&(days==days[horizon])
    # Calm breakouts and wider nervous stops retain V1 exit semantics.
    trend=np.isin(f.regime,[CALM,NERVOUS])
    edge=np.where(f.regime==RANGING,m.signals[12],0)
    centred=(m.mean-close)*edge
    clean_band=(centred>=3*cost)&(centred>=1.5*(np.where(edge>0,close-lo,hi-close)+.5*f.atr+cost))
    rejection=((edge>0)&(location>=.75)&(close>opening))|((edge<0)&(location<=.25)&(close<opening))
    aligned=np.where(trend,breakout(f,24),0)
    body=(close-opening)*aligned
    impulse=np.where(trend,aligned,edge)
    valid_impulse=(volume>=3*norm)&(f.atr>=1.5*cost)&np.where(
        trend,(body>=f.atr)&np.where(aligned>0,location>=.85,location<=.15),clean_band&rejection)
    # Retest a pre-existing range boundary after a prior breakout, then reclaim it.
    ceiling=lag(prior(h,24,'max'),2)
    floor=lag(prior(l,24,'min'),2)
    up=(f.trend>0)&(lag(c,2)>ceiling)&(lo<=ceiling)&(close>ceiling)&(close>opening)
    down=(f.trend<0)&(lag(c,2)<floor)&(hi>=floor)&(close<floor)&(close<opening)
    retest=np.where(trend,np.select([up,down],[1,-1],default=0),edge)
    valid_retest=(volume>=1.5*norm)&(f.atr>=2*cost)&(trend|(clean_band&rejection))
    # A deep rejection in a range, or a pullback and reclaim in a directional market.
    mid=lag(prior(c,20,'mean'))
    sigma=lag(prior(c,20,'std'))
    extreme=np.where(edge>0,lo<=mid-3*sigma,hi>=mid+3*sigma)
    anchor=lag(prior(c,12,'mean'))
    bounce=np.select([(f.trend>0)&(lo<anchor-f.atr)&(close>anchor)&(location>.8),
                      (f.trend<0)&(hi>anchor+f.atr)&(close<anchor)&(location<.2)],[1,-1],default=0)
    exhaustion=np.where(trend,bounce,edge)
    valid_exhaustion=(volume>=2*norm)&(f.atr>=1.5*cost)&(trend|(clean_band&extreme&rejection))
    return {name:first_per_interval(np.where(eligible&valid,side,0)) for name,valid,side in (
        ('impulse',valid_impulse,impulse),('retest',valid_retest,retest),
        ('exhaustion',valid_exhaustion,exhaustion))}


def combine(signals):
    return np.flatnonzero((signals[0]!=0)|(signals[1]!=0)),signals
