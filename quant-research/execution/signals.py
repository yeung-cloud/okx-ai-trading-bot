"""Additional entry confirmation. Only completed bars are visible."""
import numpy as np
from regime import aggregate, prior, lag
from rules import generate, combine


def candidates(markets, spots, days):
    n=len(days)
    bucket=np.arange(n)
    phase=bucket%96
    valid_time=(phase>0)&(phase<84)&(days==days[np.minimum(bucket+12,n-1)])
    closes=[lag(s[:,3]) for s in spots]
    spot_trends=[np.sign(c-lag(c,3)) for c in closes]
    result={'follow':[], 'pullback':[], 'spot':[]}
    for k,m in enumerate(markets):
        f=m.feature
        side=generate(m,days)['impulse']
        c=lag(f.candles[:,3])
        # The decision is made after waiting for one *additional* bar.
        delayed=np.r_[np.int8(0),side[:-1]]
        move=delayed*(c-lag(c))
        can_delay=(valid_time & (f.regime==lag(f.regime)) & ~f.blocked &
                   (lag(f.candles[:,4])>0) & (f.atr>0))
        result['follow'].append(np.where(can_delay & (move>0),delayed,0))
        result['pullback'].append(np.where(can_delay & (move<0) &
                                           (-move<=.5*lag(f.atr)),delayed,0))
        v=spots[k][:,4]
        liquid=lag(v)>=2*lag(prior(v,288,'mean'))
        agrees=(side==spot_trends[0]) & (side==spot_trends[1])
        result['spot'].append(np.where(agrees & liquid & (lag(v)>0),side,0))
    return {name:combine(sides) for name,sides in result.items()}
