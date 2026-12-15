"""Direction is chosen only AFTER the frozen V10 opportunity filters."""
from pathlib import Path
import sys
import json
import numpy as np

HERE = Path(__file__).resolve().parent
sys.path.insert(0,str(HERE.parent/'minute_agent'))
from signals_v10 import TREND,RANGE,DAY,LABEL,base as e,identify,select
from simulate import PLAN,MINUTE,capped

POLICY = json.loads((HERE/'policy.json').read_text())
V10 = e.ROOT/'minute-agent/paced'
HOME = e.ROOT/'direction-only'
TAGS = (TREND,RANGE)


def features(m, peer, pool, i):
    """Compute only on eligible minutes. All minute windows end at i-1."""
    r = m.bars
    c = r[i-1,3]
    v = r[i-1,4]
    atr = m.feature.atr[i//5]
    base_side = pool.side[i]
    def move(n):
        return (c-r[i-1-n,3])/(atr*np.sqrt(n/5))
    def zone(n):
        # Use completed 5m bars only for channel boundaries.
        a = m.feature.candles
        k = i//5
        highs = np.lib.stride_tricks.sliding_window_view(a[:,1],n)[k-n].max(1)
        lows = np.lib.stride_tricks.sliding_window_view(a[:,2],n)[k-n].min(1)
        return np.clip(2*(c-lows)/np.maximum(highs-lows,m.tick)-1,-1,1)
    def other(n):
        return (peer.bars[i-1,3]/peer.bars[i-1-n,3]-1)*c/(atr*np.sqrt(n/5))
    short,medium,long = move(15),move(60),move(240)
    z1,z4,z24 = zone(12),zone(48),zone(288)
    peer_short,peer_long = other(15),other(240)
    location = (2*c-r[i-1,1]-r[i-1,2])/np.maximum(r[i-1,1]-r[i-1,2],m.tick)
    # Features are signed relative to the V10 side, so each fit estimates
    # continuation vs reversal without assuming a permanent long/short bias.
    x = np.column_stack([base_side, move(1), move(5), short, medium, long, move(1440),
                         z1,z4,z24,location,peer_short,peer_long,short-peer_short,
                         m.feature.trend[i//5],(c-pool.mid[i//5])/atr])
    x = np.clip(x*base_side[:,None],-3,3)
    x = np.column_stack([x,np.log1p(pool.score[i]),np.log(atr/c),np.abs(medium),
                         np.abs(long),short*peer_short, v>r[i-2,4]])
    if not np.isfinite(x).all():
        raise ValueError('incomplete price context')
    # Independent structural control: confirmed higher-timeframe opposition
    # in a trend, or broad channel displacement reinforced by cross-market flow.
    trend_flip = (long*base_side<0)&(z24*base_side<0)&(peer_long*base_side<0)
    range_flip = (z4*base_side>.5)&(short*base_side<0)&(peer_short*base_side<0)
    return x, np.where(pool.regime[i]==TREND,trend_flip,range_flip)


def fit(x,y):
    mu = x.mean(0)
    sd = np.maximum(x.std(0),.1)
    z = (x-mu)/sd
    penalty = len(y)*POLICY['ridge']
    w = np.linalg.solve(z.T@z+np.eye(z.shape[1])*penalty,z.T@(y-y.mean()))
    return w/sd, float(y.mean()-mu@(w/sd))


def learn(m,pool,idx,x,origin,observed):
    """Weekly walk forward. Purge all training outcomes not known at the boundary."""
    horizon = POLICY['labelMinutes']
    step = DAY*POLICY['refitDays']
    anchor = (e.TEST-origin)//MINUTE
    first = anchor + ((0-anchor)//step)*step
    score = np.zeros(len(idx))
    polarity = np.zeros(len(idx))
    local = np.zeros(len(idx))
    records = []
    tags = pool.regime[idx]
    for split in range(first,observed+1,step):
        left = max(0,split-POLICY['trainingDays']*DAY)
        for tag in TAGS:
            test = np.flatnonzero((idx>=split)&(idx<split+step)&(tags==tag))
            if not len(test):
                continue
            train = np.flatnonzero((idx>=left)&(idx+horizon<split)&(tags==tag))
            # First opportunity per half-hour bin, selected without outcome data.
            train = train[np.unique(idx[train]//horizon,return_index=True)[1]]
            j = idx[train]
            valid = (m.bars[j,4]>0)&(m.bars[j+horizon,4]>0)
            train,j = train[valid],j[valid]
            record = dict(symbol=m.symbol,regime=LABEL[tag],testMinute=int(split),
                          labelCount=len(train),lastLabelMinute=int(j[-1]+horizon) if len(j) else None)
            if len(train)>=POLICY['minLabels']:
                y = np.sign(m.bars[j+horizon,0]-m.bars[j,0])*pool.side[j]
                polarity[test] = y.mean()
                record['continuation'] = float(y.mean())
                recent = y[j>=split-28*DAY]
                # A rapid reversal in range behaviour requires both the
                # recent sample and the context score to oppose the base.
                if len(recent)>=20:
                    local[test] = recent.mean()
                    record['recent'] = float(recent.mean())
                weights,bias = fit(x[train],y)
                score[test] = x[test]@weights+bias
                record.update(weights=weights.tolist(),bias=bias)
            records.append(record)
    return score,polarity,local,records


def decide(markets,days,origin,observed=None):
    if observed is None:
        observed = len(days)*5-1
    pools = [identify(m,days) for m in markets]
    early = [select(p,PLAN['pace'])[0] for p in pools]
    late = [select(p,PLAN['latePace'])[0] for p in pools]
    variants = {k:[] for k in ('baseline','walk','structure','reverse','adaptive','trend_walk','range_walk','separate')}
    history = []
    for n,(m,p,signal) in enumerate(zip(markets,pools,early,strict=True)):
        idx = np.flatnonzero((signal!=0)&np.isin(p.regime,TAGS)&(np.arange(len(signal))<=observed))
        x,structure = features(m,markets[1-n],p,idx)
        score,polarity,local,records = learn(m,p,idx,x,origin,observed)
        history.extend(records)
        weak = score < -POLICY['margin']
        for key,flip in [('baseline',np.zeros(len(idx),bool)),('walk',weak),
                         ('separate',np.where(p.regime[idx]==TREND,polarity < -POLICY['margin'],
                                              weak & (local < -POLICY['margin']))),
                         ('trend_walk',weak & (p.regime[idx]==TREND)),
                         ('range_walk',weak & (p.regime[idx]==RANGE)),
                         ('adaptive',polarity < -POLICY['margin']),
                         ('structure',structure),('reverse',np.ones(len(idx),bool))]:
            result = signal.copy()
            result[idx[flip]] *= -1
            if not np.array_equal(abs(result),abs(signal)):
                raise ValueError('entry coverage changed')
            variants[key].append(result)
    return pools,early,late,variants,history
