"""Research sizing. No network, credentials, live account or order methods."""
import json
import math
from decimal import Decimal
from pathlib import Path


def number(v):
    return (type(v) in (int,float) and 0<v<1e12 and math.isfinite(v)
            and Decimal(str(v)).as_tuple().exponent>=-8)


def unique(items):
    if len(dict(items))!=len(items):
        raise ValueError('duplicate key')
    return dict(items)


def load_config(path):
    data=json.loads(Path(path).read_text(),object_pairs_hook=unique)
    if not isinstance(data,dict) or set(data)!={'version','capital','minLeverage','maxLeverage','trade','daily','drawdown'}:
        raise ValueError('unexpected config fields')
    if type(data['version'])!=int or not 0<=data['version']<2**63-1:
        raise ValueError('invalid version')
    if not number(data['capital']):
        raise ValueError('capital must be positive')
    lo,hi=data['minLeverage'],data['maxLeverage']
    if type(lo)!=int or type(hi)!=int or not 1<=lo<=hi<=100:
        raise ValueError('invalid leverage range')
    for key in ('trade','daily','drawdown'):
        rule=data[key]
        if not isinstance(rule,dict) or set(rule)-{'amount','percent'}:
            raise ValueError('invalid limit keys')
        a,p=rule.get('amount'),rule.get('percent')
        if (a is None and p is None) or (a is not None and not number(a)) or (
                p is not None and (not number(p) or p>100)):
            raise ValueError(f'invalid {key} limit')
    return data


def limit(rule,base,hard):
    amounts=[base*hard]
    if rule.get('amount') is not None:
        amounts.append(rule['amount'])
    if rule.get('percent') is not None:
        amounts.append(base*rule['percent']/100)
    return min(amounts)


def allowance(cfg,equity,day,peak):
    daily=limit(cfg['daily'],day,.03)-(day-equity)
    dd=limit(cfg['drawdown'],peak,.15)-(peak-equity)
    single=min(200,limit(cfg['trade'],equity,.01))
    return min(single,equity*.01-1e-9,daily-1e-9,dd-1e-9)


def size(cfg,budget,equity,entry,stop,atr,unit,rate,slip,nervous):
    # One times equity research exposure. Leverage changes margin only.
    if min(budget,equity,entry,stop,atr,unit)<=0:
        return 0,0,0
    costs=entry*rate+stop*(rate+slip+slip*rate)+entry*slip/(1-slip)
    loss=abs(entry-stop)+costs
    max_qty=min(1.,.9*cfg['maxLeverage'])*equity/entry
    qty=min(budget/loss,max_qty)
    if nervous:
        qty=min(.5*min(budget/(1.5*atr+costs),max_qty),.5*qty)
    steps=math.floor(qty/unit)
    # Smallest leverage that fits a 90% isolated margin budget.
    leverage=max(cfg['minLeverage'],math.ceil(steps*unit*entry/(equity*.9)))
    leverage=min(leverage,cfg['maxLeverage'])
    steps=min(steps,math.floor(equity*.9*leverage/(entry*unit)))
    if steps<=0 or abs(entry-stop)/entry+.01>=1/leverage:
        return 0,0,0
    return steps*unit,leverage,steps*unit*loss
