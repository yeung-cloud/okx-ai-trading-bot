"""Deterministic historical replay, no account access. All order prices are model estimates."""
from collections import Counter
from dataclasses import dataclass
from datetime import datetime, timezone
from zoneinfo import ZoneInfo
import math
import numpy as np

from feed import iso, SWAPS
from regime import CALM, RANGING, NERVOUS, FREE_FALL, NAMES, features
from strategies import calm, nervous, ranging, free_fall
from risk import allowance, size, limit

STRATEGIES = {CALM:calm, NERVOUS:nervous, RANGING:ranging}
GRID = (10,12,16)
DUBLIN = ZoneInfo('Europe/Dublin')
STEP = 300000


@dataclass
class Market:
    symbol: str
    feature: object
    signals: dict
    mean: np.ndarray
    bars: np.ndarray
    unit: float
    tick: float
    funding: dict
    slip: float

    @classmethod
    def build(cls, symbol, five, minutes, rules, funding):
        f = features(five)
        band, mean = ranging.entries(f)
        base = np.where(f.regime==RANGING,band,
                        np.where(f.regime==NERVOUS,nervous.entries(f),free_fall.entries(f)))
        signals={}
        for w in GRID:
            side=np.where(f.regime==CALM,calm.entries(f,w),base)
            signals[w]=np.where(f.blocked | (f.atr<=0),0,side).astype(np.int8)
        return cls(symbol,f,signals,mean,five if minutes is None else minutes,
                   float(rules['lotSz'])*float(rules['ctVal']),float(rules['tickSz']),funding,
                   .0001 if symbol==SWAPS[0] else .0005)


def day_ids(start,count):
    hours=np.arange(count//12)
    return np.array([datetime.fromtimestamp(start/1000+h*3600,timezone.utc).astimezone(
        DUBLIN).date().toordinal() for h in hours]).repeat(12)


def candidate_indices(markets, windows, days):
    """Skip the last hour and initial five minutes around each 8-hour settlement.

    This fixed, date-independent experiment avoids assuming a missing rate is zero.
    Actual off-grid settlements inside a position are accounted for separately.
    """
    selected=[]
    for m in markets:
        side=np.zeros(len(windows),np.int8)
        for w in GRID:
            mask=windows==w
            side[mask]=m.signals[w][mask]
        selected.append(side)
    phase=np.arange(len(windows))%96
    # Do not hold through local midnight. Dublin observes DST.
    horizon=np.minimum(np.arange(len(days))+12,len(days)-1)
    valid=(phase>0)&(phase<84)&(days==days[horizon])
    return np.flatnonzero(valid & ((selected[0]!=0)|(selected[1]!=0))),selected


def levels(m,i,d,entry,tag):
    f=m.feature
    stop,target=STRATEGIES[tag].levels(d,entry,f.atr[i],f.candles[i-1],m.mean[i])
    stop=d*math.floor(d*stop/m.tick)*m.tick
    if target is not None:
        target=d*math.ceil(d*target/m.tick)*m.tick
    return stop,target


def outcome(m,i,d,entry,stop,target,tag,qty,capital,peak,day_start,cfg,rate,slip,start,end):
    """Follow the original strategy until exit. Use worse stop when a bar hits both."""
    f=m.feature
    sub=len(m.bars)//len(f.candles)
    step=STEP//sub
    expire=i*sub+STRATEGIES[tag].MINUTES*sub//5
    path=[]
    funding=0.
    ambiguous=False
    initial_stop=stop
    openfee=qty*entry*rate
    trigger=None
    reason=None
    for j in range(i*sub,min(expire+1,end*sub)):
        k=j//sub
        o,h,l,c,v=m.bars[j]
        t=start+j*step
        if j>i*sub and j in m.funding:
            funding+=qty*d*o*m.funding[j]
        if j==expire:
            reason='timeout'
        elif free_fall.must_exit(f.regime[k]):
            reason='free_fall'
        elif tag==CALM and f.trend[k]*d<0:
            reason='trend_reversal'
        at_open = bool(reason)
        if reason:
            price=o
        else:
            stop_hit=l<=stop if d==1 else h>=stop
            target_hit=target is not None and (h>=target if d==1 else l<=target)
            if stop_hit:
                ambiguous=bool(target_hit)
                price=min(o,stop) if d==1 else max(o,stop)
                at_open = price == o
                reason='stop'
            elif target_hit:
                price=max(o,target) if d==1 else min(o,target)
                at_open = price == o
                reason='target'
            elif j+1==end*sub:
                price=c
                reason='window_end'
        if reason:
            # An opening fill cannot be vetoed by the volume of the rest of the bar.
            if not at_open and v<=0:
                raise ValueError(f'No volume at projected exit {m.symbol} {iso(t)}. Refusing to estimate a fill.')
            break
        mark=capital+qty*d*(c-entry)-openfee-funding
        peak=max(peak,mark)
        path.append(float(mark))
        if mark<=peak-limit(cfg['drawdown'],peak,.15):
            trigger=dict(at=iso(t+step),reason='DRAWDOWN')
        elif mark<=day_start-limit(cfg['daily'],day_start,.03):
            trigger=dict(at=iso(t+step),reason='DAY')
        if trigger:
            reason='equity_brake'
        if tag==CALM and (j+1)%sub==0:
            stop=calm.trail(d,stop,c,f.atr[i])
            stop=d*math.floor(d*stop/m.tick)*m.tick
    exit_price=price*(1-d*slip)
    fee=openfee+exit_price*qty*rate
    net=qty*d*(exit_price-entry)-fee-funding
    path.append(float(capital+net))
    return j,trigger,path,dict(exit=iso(t),exitEstimate=float(exit_price),stop=float(initial_stop),
               fee=float(fee),funding=float(funding),net=float(net),reason=reason,
               minutes=(j-i*sub)*5//sub,ambiguous=ambiguous,exitIndex=j)


def replay(markets,cfg,days,start,left,right,candidates,scale=1,track=True,*,experiment=None):
    idx,signals=candidates
    sub=len(markets[0].bars)//len(days)
    capital=day_start=peak=float(cfg['capital'])
    day=days[left]
    curve=np.full((right-left)*sub,np.nan) if track else None
    next_i=left
    available=[left,left]
    ledger=[]
    locks=[]
    rejects=Counter()
    fee=.0005*scale
    lock_day=None
    maxdd=0.
    for i in idx[np.searchsorted(idx,left):np.searchsorted(idx,right)]:
        if i<next_i or days[i]==lock_day:
            continue
        if day!=days[i]:
            day=days[i]
            day_start=capital
        room=allowance(cfg,capital,day_start,peak)
        if room<=0:
            break
        for asset,m in enumerate(markets):
            d=int(signals[asset][i])
            if not d or i<available[asset]:
                continue
            if i == 0:  # Neither liquidity nor levels may wrap around to the final bar.
                rejects['noTradeVolume']+=1
                break
            tag=int(m.feature.regime[i])
            slip=m.slip*scale
            quote=m.bars[i*sub,0]
            entry=quote*(1+d*slip)
            stop,target=levels(m,i,d,entry,tag)
            if d*(quote-stop)<=0 or (target is not None and d*(target-entry)<=0):
                rejects['invalidLevels']+=1
                continue
            if experiment=='band_cost' and tag==RANGING:
                # Require the frozen centre to cover two estimated round trips.
                if d*(target-quote)<2*(quote+target)*(fee+slip):
                    rejects['costFilter']+=1
                    continue
            qty,lever,loss=size(cfg,room,capital,entry,stop,m.feature.atr[i],
                                 m.unit,fee,slip,tag==NERVOUS)
            if not qty:
                rejects['sizeOrMargin']+=1
                continue
            # Liquidity proxy: previous closed execution bar (1m or 5m).
            previous_volume = m.bars[i*sub-1,4]
            if not math.isfinite(previous_volume) or previous_volume<=0:
                rejects['noTradeVolume']+=1
                break
            j,trigger,path,row=outcome(m,i,d,entry,stop,target,tag,qty,capital,peak,day_start,
                                        cfg,fee,slip,start,right)
            if track:
                curve[(i-left)*sub:j+1-left*sub]=path
                row.update(symbol=m.symbol,entry=iso(start+i*STEP),entryIndex=int(i*sub),
                           side='long' if d==1 else 'short',regime=NAMES[tag],entryEstimate=float(entry),
                           units=float(qty),leverage=int(lever),equityBefore=capital,
                           plannedLoss=float(loss),equityAfter=path[-1])
                ledger.append(row)
            for mark in path:
                peak=max(peak,mark)
                maxdd=max(maxdd,1-mark/peak)
            capital=path[-1]
            next_i=j//sub+1
            if experiment=='cooldown':
                available[asset]=next_i+12
            if capital<=peak-limit(cfg['drawdown'],peak,.15):
                if not trigger or trigger['reason']!='DRAWDOWN':
                    trigger=dict(at=row['exit'],reason='DRAWDOWN')
            elif not trigger and capital<=day_start-limit(cfg['daily'],day_start,.03):
                trigger=dict(at=row['exit'],reason='DAY')
            if trigger:
                lock_day=day
                locks.append(trigger)
            break
        if locks and locks[-1]['reason']=='DRAWDOWN':
            break
    if track:
        # Carry cash forwards only while flat. No missing market bar is filled.
        values=np.r_[float(cfg['capital']),curve]
        keys=np.where(np.isfinite(values),np.arange(len(values)),0)
        curve=values[np.maximum.accumulate(keys)[1:]]
    return dict(curve=curve,ledger=ledger,locks=locks,rejected=sum(rejects.values()),rejectReasons=dict(rejects),
                score=float(capital/cfg['capital']-1-maxdd),ending=capital)
