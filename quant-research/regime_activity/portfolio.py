"""Research-only portfolio replay. Original levels, exits and strict risk checks."""
from collections import Counter
import numpy as np
from backtest import outcome, levels, STEP
from feed import iso
from regime import CALM, RANGING, NERVOUS, NAMES
from risk import allowance, limit, size


def close_position(m,i,d,entry,stop,target,tag,qty,cash,peak,day_start,cfg,fee,slip,start,end):
    try:
        regular = outcome(m,i,d,entry,stop,target,tag,qty,cash,peak,day_start,
                       cfg,fee,slip,start,end)
        if np.all(m.bars[5*i:regular[0]+1,4]>0):
            return regular
    except ValueError as exc:
        if not str(exc).startswith('No volume at projected exit '):
            raise
    # A suspended contract cannot be exited at the stale bar. Queue a protective
    # exit for the first traded minute; reject unverifiable funding intervals.
    a = 5*i
    j = a+1
    while j<end*5 and m.bars[j,4]>0:
        j += 1
    gap = j
    while j<end*5 and m.bars[j,4]==0:
        j += 1
    if (j==end*5 or j==gap or a//480!=j//480 or
            any(k in m.funding for k in range(a+1,j+1))):
        raise ValueError('unresolved gap or settlement, no defensible exit')
    price = m.bars[j,0]*(1-d*slip)
    costs = qty*(entry+price)*fee
    net = qty*d*(price-entry)-costs
    marks = cash + qty*d*(m.bars[a:j,3]-entry)-qty*entry*fee
    reason = dict(at=iso(start+gap*60000),reason='NO_VOLUME',resumeExit=iso(start+j*60000))
    return j, reason, [*marks,cash+net], dict(exit=iso(start+j*60000),exitEstimate=price,
           stop=stop,fee=costs,funding=0.,net=net,reason='resumed_exit',minutes=j-a,
           ambiguous=False,exitIndex=j)


def replay(markets,cfg,days,start,left,right,signals,scale=1):
    idx,sides = signals
    peak = cash = float(cfg['capital'])
    curve = np.full((right-left)*5,np.nan)
    errors,rows,locks = Counter(),[],[]
    fee = .0005*scale
    day = paused = None
    ready = left
    for i in idx[np.searchsorted(idx,left):np.searchsorted(idx,right)]:
        if i<ready or days[i]==paused:
            continue
        if days[i]!=day:
            day,opening = days[i],cash
        room = allowance(cfg,cash,opening,peak)
        if room<=0:
            break
        for k,m in enumerate(markets):
            d = int(sides[k][i])
            if not d:
                continue
            tag = int(m.feature.regime[i])
            if m.feature.blocked[i] or tag not in (CALM,RANGING,NERVOUS) or m.bars[5*i-1,4]<=0:
                raise ValueError('unsafe routed signal')
            slip = m.slip*scale
            quote = m.bars[5*i,0]
            entry = quote*(1+d*slip)
            stop,target = levels(m,i,d,entry,tag)
            if d*(quote-stop)<=0 or (target is not None and d*(target-entry)<=0):
                errors['invalidLevels'] += 1
                continue
            q,lever,risk = size(cfg,room,cash,entry,stop,m.feature.atr[i],m.unit,fee,slip,tag==NERVOUS)
            if not q:
                errors['sizeOrMargin'] += 1
                continue
            if m.bars[5*i,4]<=0:
                errors['noTradeVolume'] += 1
                paused = day
                locks.append(dict(at=iso(start+i*STEP),reason='UNPRICED_ENTRY'))
                break
            j,trigger,path,r = close_position(m,i,d,entry,stop,target,tag,q,cash,peak,opening,
                                             cfg,fee,slip,start,right)
            curve[5*(i-left):j+1-5*left] = path
            r.update(symbol=m.symbol,entry=iso(start+i*STEP),entryIndex=int(i*5),
                     side='long' if d==1 else 'short',regime=NAMES[tag],entryEstimate=entry,
                     units=q,leverage=int(lever),equityBefore=cash,plannedLoss=risk,equityAfter=path[-1])
            rows.append(r)
            peak = max(peak,max(path))
            ready,cash = j//5+1,path[-1]
            if cash<=peak-limit(cfg['drawdown'],peak,.15):
                trigger = dict(at=r['exit'],reason='DRAWDOWN')
            elif not trigger and cash<=opening-limit(cfg['daily'],opening,.03):
                trigger = dict(at=r['exit'],reason='DAY')
            if trigger:
                locks.append(trigger)
                paused = day
            break
        if locks and locks[-1]['reason']=='DRAWDOWN':
            break
    values = np.r_[float(cfg['capital']),curve]
    indices = np.where(np.isfinite(values),np.arange(len(values)),0)
    return dict(curve=values[np.maximum.accumulate(indices)[1:]],ledger=rows,locks=locks,
                rejectReasons=dict(errors),ending=cash)
