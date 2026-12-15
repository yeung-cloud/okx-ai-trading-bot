"""Use the V10 trigger clock and capital guards, then choose a side. No account I/O."""
from collections import Counter
from dataclasses import replace
import math

import numpy as np
from decide import e,PLAN,TREND,RANGE,MINUTE,LABEL
from simulate import prices, exit_trade, State, STOP, NERVOUS, FREE_FALL
from risk import size, allowance, limit


def order(m,p,i,d,fee,slip,budget,cash,nervous):
    """Reflect the frozen range target around the quote only when fading the original side."""
    k = i//5
    quote = m.bars[i,0]
    entry = quote*(1+d*slip)
    stop,target = prices(m,p,i,d,entry,nervous)
    if p.regime[i]==RANGE and d!=p.side[i]:
        target = d*math.ceil(d*(2*quote-p.mid[k])/m.tick)*m.tick
    if min(stop,target)<=0 or d*(quote-stop)<=0 or d*(target-entry)<(target+entry)*(fee+slip):
        return None,'invalidOrTooClose'
    q,lever,risk = size(cash['cfg'],budget,cash['equity'],entry,stop,m.feature.atr[k],m.unit,fee,slip,nervous)
    if not q:
        return None,'sizeOrMargin'
    return (entry,stop,target,q,lever,risk),None


def replay(markets,days,pools,early,late,choice,cfg,start,left,right,scale=1,entry_end=None):
    if entry_end is None:
        entry_end = right
    if not 0<=left<=entry_end<=right<=len(days)*5:
        raise ValueError('interval')
    for p,a,b,d in zip(pools,early,late,choice,strict=True):
        changed = a!=d
        if (np.any(abs(a)!=abs(d)) or np.any((b!=0)&(b!=a))
                or np.any(changed & ~np.isin(p.regime,[TREND,RANGE]))):
            raise ValueError('direction layer changed a gate or a protected regime')
    # A trend invalidation occurs when the original hourly context changes.
    # For the opposite side, reflect the sign of that context, keeping the
    # exact same invalidation time; never turn the entry into a same-bar exit.
    mirrored = [replace(m,feature=replace(m.feature,trend=-m.feature.trend)) for m in markets]
    states = [State() for m in markets]
    curve = np.full(right-left,np.nan)
    cash = peak = float(cfg['capital'])
    pending = left
    session,count = None,0
    low,high = PLAN['dailyGoal']
    day = paused = None
    locks,rows = [],[]
    errors = Counter()
    fee = .0005*scale
    idx = np.flatnonzero((early[0][left:entry_end]!=0)|(early[1][left:entry_end]!=0))+left
    for i in idx:
        if i//1440!=session:
            count,session = 0,i//1440
        if count>=high:
            errors['dailyLimit'] += 1
            continue
        active = late if count>=low else early
        if not (active[0][i] or active[1][i]):
            errors['higherThreshold'] += 1
            continue
        k = i//5
        if i<pending or days[k]==paused:
            errors['holdingOrPaused'] += 1
            continue
        if days[k]!=day:
            day,opening = days[k],cash
        room = allowance(cfg,cash,opening,peak)
        if room<=0:
            break
        for n,(m,p,side,state) in enumerate(zip(markets,pools,active,states,strict=True)):
            native = int(side[i])
            if not native:
                continue
            if i<state.next_minute:
                errors['cooldown'] += 1
                continue
            tag = int(p.regime[i])
            if (not p.eligible[i] or tag not in STOP or native!=p.side[i] or m.feature.blocked[k]
                    or m.bars[i-1,4]<=0 or m.feature.regime[k]==FREE_FALL
                    or (tag==TREND and m.feature.trend[k]!=native)):
                raise ValueError('unsafe candidate')
            nervous = m.feature.regime[k]==NERVOUS
            slip = m.slip*scale
            factor = state.multiplier()
            budget = min(room,limit(cfg['trade'],cash,.01)*factor)
            account = dict(cfg=cfg,equity=cash)
            original,why = order(m,p,i,native,fee,slip,budget,account,nervous)
            if why:
                errors[why] += 1
                continue
            d = int(choice[n][i])
            proposed = original
            if d!=native:
                proposed,why = order(m,p,i,d,fee,slip,budget,account,nervous)
                if why:
                    # No new abstentions. The validated native bracket is still available.
                    d,proposed = native,original
                    errors['directionFallback'] += 1
            entry,stop,target,q,lever,risk = proposed
            if m.bars[i,4]<=0:
                paused = day
                locks.append(dict(at=e.iso(start+i*MINUTE),reason='UNPRICED_ENTRY'))
                break
            path_market = mirrored[n] if tag==TREND and d!=native else m
            j,path,row,brake = exit_trade(path_market,p,i,d,entry,stop,target,q,cash,peak,opening,
                                         cfg,fee,slip,start,right,True,nervous)
            row.update(symbol=m.symbol,entryIndex=int(i),entry=e.iso(start+i*MINUTE),
                       entryEstimate=entry,side='long' if d>0 else 'short',regime=LABEL[tag],
                       equityBefore=cash,equityAfter=path[-1],units=q,leverage=lever,
                       plannedLoss=risk,lossesBefore=state.losses,riskFactor=factor,
                       originalSide='long' if native>0 else 'short')
            rows.append(row)
            count += 1
            curve[i-left:j+1-left] = path
            state.settle(j,row['net'])
            cash,peak,pending = path[-1],max(peak,max(path)),j+1
            if cash<=peak-limit(cfg['drawdown'],peak,.15):
                brake = dict(at=row['exit'],reason='DRAWDOWN')
            elif not brake and cash<=opening-limit(cfg['daily'],opening,.03):
                brake = dict(at=row['exit'],reason='DAY')
            if brake:
                locks.append(brake)
                paused = day
            break
        if locks and locks[-1]['reason']=='DRAWDOWN':
            break
    nav = np.r_[float(cfg['capital']),curve]
    indices = np.maximum.accumulate(np.where(np.isfinite(nav),np.arange(len(nav)),0))
    return dict(curve=nav[indices[1:]],ledger=rows,ending=cash,locks=locks,rejected=dict(errors))
