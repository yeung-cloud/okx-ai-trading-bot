"""Causal single-position replay. Orders are not supported."""
from collections import Counter
from dataclasses import dataclass
import json
import math
import numpy as np
from signals_v10 import HERE, LABEL, TREND, RANGE, BREAK, MIXED, CRASH, NERVOUS, FREE_FALL, base
from risk import allowance, size, limit

PLAN = json.loads((HERE/'policy.json').read_text())
MINUTE = 60000
STOP = {TREND:1.5, RANGE:1.25, BREAK:1.75, MIXED:1.5}
MULTIPLE = {TREND:2., BREAK:2.5, MIXED:1.5}
TRAIL = {TREND:1.5, RANGE:1., BREAK:2., MIXED:1.25}


def capped(config,percent=None):
    rule = config['trade']
    pct = PLAN['riskPct'] if percent is None else percent
    if not 0<pct<=.01:
        raise ValueError('research budget outside bounds')
    return dict(config,trade=dict(rule,percent=min(pct,rule.get('percent') or 1)))


@dataclass
class State:
    losses: int = 0
    next_minute: int = 0

    def settle(self, minute, net):
        self.losses = self.losses+1 if net<0 else 0
        delay = PLAN['lossCooldown'] if self.losses>=PLAN['pauseAfter'] else PLAN['normalCooldown']
        self.next_minute = minute + delay

    def multiplier(self):
        return .5 if self.losses>=PLAN['reduceAfter'] else 1.


def prices(m, pool, i, d, entry, nervous):
    tag = int(pool.regime[i])
    atr = m.feature.atr[i//5]
    distance = atr*(2.5 if nervous else STOP[tag])
    stop = d*math.floor(d*(entry-d*distance)/m.tick)*m.tick
    aim = pool.mid[i//5] if tag==RANGE else entry+d*distance*MULTIPLE[tag]
    target = d*math.ceil(d*aim/m.tick)*m.tick
    return stop,target


def raise_stop(d,stop,entry,close,unit_r,atr,tag,fee,slip,tick):
    # Use only the just-closed minute. Stop changes start on the next minute.
    if (close-entry)*d < unit_r:
        return stop
    breakeven = entry*(1+d*fee)/((1-d*fee)*(1-d*slip))
    candidate = max(d*stop, d*breakeven, d*close-TRAIL[tag]*atr)
    if candidate >= d*close-tick:
        return stop
    return d*math.ceil(candidate/tick)*tick


def exit_trade(m,pool,i,d,entry,stop,target,q,cash,peak,opening,cfg,fee,slip,start,right,dynamic,nervous):
    tag = int(pool.regime[i])
    expiry = i + (30 if nervous else 60)
    path = []
    brake = None
    why = ''
    initial = stop
    unit_r = abs(entry-stop)
    ambiguous = False
    for j in range(i,right):
        o,h,l,c,v = m.bars[j]
        if j//480!=i//480 or (j>i and j in m.funding):
            raise ValueError('unresolved settlement during position')
        if v<=0:
            if not brake:
                brake = dict(at=base.iso(start+j*MINUTE),reason='NO_VOLUME')
            why = 'resumed_exit'
        else:
            if why:
                price = o
            elif j>=expiry:
                why,price = 'timeout',o
            elif m.feature.regime[j//5]==FREE_FALL:
                why,price = 'free_fall',o
            elif tag==TREND and m.feature.trend[j//5]*d<0:
                why,price = 'trend_reversal',o
            else:
                hit = l<=stop if d>0 else h>=stop
                take = h>=target if d>0 else l<=target
                if hit:
                    ambiguous = bool(take)
                    why = 'trail' if stop!=initial else 'stop'
                    price = min(o,stop) if d>0 else max(o,stop)
                elif take:
                    why,price = 'target',max(o,target) if d>0 else min(o,target)
            if why:
                break
        mark = cash+q*d*(c-entry)-q*entry*fee
        path.append(mark)
        peak = max(peak,mark)
        if mark<=peak-limit(cfg['drawdown'],peak,.15):
            why,brake = 'equity_brake',dict(at=base.iso(start+(j+1)*MINUTE),reason='DRAWDOWN')
        elif mark<=opening-limit(cfg['daily'],opening,.03) and not brake:
            why,brake = 'equity_brake',dict(at=base.iso(start+(j+1)*MINUTE),reason='DAY')
        if dynamic and not why:
            stop = raise_stop(d,stop,entry,c,unit_r,m.feature.atr[j//5],tag,fee,slip,m.tick)
    else:
        raise ValueError('incomplete exit evidence')
    price *= 1-d*slip
    fees = q*(entry+price)*fee
    net = q*d*(price-entry)-fees
    path.append(cash+net)
    row = dict(exit=base.iso(start+j*MINUTE),exitIndex=int(j),exitEstimate=price,
               stop=initial,finalStop=stop,target=target,minutes=int(j-i),net=net,fee=fees,
               reason=why,ambiguous=ambiguous,funding=0.,nervous=bool(nervous))
    return j,path,row,brake


def replay(markets,days,pools,sides,cfg,start,left,right,scale=1,dynamic=True,entry_end=None,throttle=True,late_sides=None):
    if entry_end is None:
        entry_end = right
    if not 0<=left<=entry_end<=right<=len(days)*5:
        raise ValueError('invalid interval')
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
    idx = np.flatnonzero((sides[0][left:entry_end]!=0)|(sides[1][left:entry_end]!=0))+left
    for i in idx:
        if i//1440!=session:
            count,session = 0,i//1440
        use_late = late_sides is not None and count>=low
        if use_late and count>=high:
            errors['dailyLimit'] += 1
            continue
        active = late_sides if use_late else sides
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
        for m,p,side,state in zip(markets,pools,active,states,strict=True):
            d = int(side[i])
            if not d:
                continue
            if i<state.next_minute:
                errors['cooldown'] += 1
                continue
            tag = int(p.regime[i])
            if (not p.eligible[i] or tag not in STOP or d!=p.side[i] or m.feature.blocked[k]
                    or m.bars[i-1,4]<=0 or m.feature.regime[k]==FREE_FALL
                    or (tag==TREND and m.feature.trend[k]!=d)):
                raise ValueError('unsafe candidate')
            nervous = m.feature.regime[k]==NERVOUS
            slip = m.slip*scale
            quote = m.bars[i,0]
            entry = quote*(1+d*slip)
            stop,target = prices(m,p,i,d,entry,nervous)
            if min(stop,target)<=0 or d*(quote-stop)<=0 or d*(target-entry)<(target+entry)*(fee+slip):
                errors['invalidOrTooClose'] += 1
                continue
            factor = state.multiplier() if throttle else 1.
            budget = min(room,limit(cfg['trade'],cash,.01)*factor)
            q,lever,risk = size(cfg,budget,cash,entry,stop,m.feature.atr[k],m.unit,fee,slip,nervous)
            if not q:
                errors['sizeOrMargin'] += 1
                continue
            if m.bars[i,4]<=0:
                paused = day
                locks.append(dict(at=base.iso(start+i*MINUTE),reason='UNPRICED_ENTRY'))
                break
            j,path,row,brake = exit_trade(m,p,i,d,entry,stop,target,q,cash,peak,opening,
                                       cfg,fee,slip,start,right,dynamic,nervous)
            row.update(symbol=m.symbol,entryIndex=int(i),entry=base.iso(start+i*MINUTE),
                       entryEstimate=entry,side='long' if d>0 else 'short',regime=LABEL[tag],
                       equityBefore=cash,equityAfter=path[-1],units=q,leverage=lever,
                       plannedLoss=risk,lossesBefore=state.losses,riskFactor=factor)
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
