"""Earlier diagnostic only. These public archives were also used in prior versions."""
from pathlib import Path
import json
import numpy as np
from decide import HOME,HERE,e,MINUTE,DAY,decide,capped
from guarded import guarded
from book import replay

SLICES = [('2020-02-23','2020-06-24','edge/spring'),
          ('2020-06-24','2020-09-24','edge/summer'),
          ('2020-09-24','2020-12-25','edge/raw'),
          ('2020-12-25','2021-03-25','execution/raw'),
          ('2021-03-25','2021-09-01','challenge/raw')]
ORIGIN = e.utc(SLICES[0][0])
FIRST = (e.utc('2021-01-01')-ORIGIN)//MINUTE


def study():
    folders = [e.ROOT/name for a,b,name in SLICES]
    if not all(p.is_dir() for p in folders):
        raise ValueError('missing cached history')
    markets,src = [],[]
    rules = json.loads((e.HOME/'instruments.json').read_text())
    for symbol in e.SWAPS:
        parts = []
        for a,b,name in SLICES:
            values,meta = e.read(symbol,'1m',e.utc(a),e.utc(b),e.ROOT/name)
            parts.append(values)
            src.append(meta)
        bars = np.concatenate(parts)
        markets.append(e.Market.build(symbol,e.aggregate(bars,5),bars,rules[symbol],{}))
    last = (e.START-ORIGIN)//MINUTE
    if any(len(m.bars)!=last for m in markets):
        raise ValueError('incomplete earlier sample')
    days = e.day_ids(ORIGIN,last//5)
    pools,early,late,choices,history = decide(markets,days,ORIGIN)
    choices['guarded'] = guarded(pools,choices)
    reference = replay(markets,days,pools,early,late,choices['baseline'],capped(e.CFG),
                       ORIGIN,FIRST,last)['ledger']
    records = []
    for row in reference:
        i = row['entryIndex']
        k = e.SWAPS.index(row['symbol'])
        bars = markets[k].bars
        result = dict(entry=row['entry'],symbol=row['symbol'],regime=row['regime'],
                      movement=int(np.sign(bars[i+30,0]-bars[i,0])) if bars[i+30,4] else None)
        for name,sides in choices.items():
            result[name] = int(sides[k][i])
        records.append(result)
    summary = {}
    for tag in ('trend','range'):
        rows = [r for r in records if r['regime']==tag and r['movement']]
        summary[tag] = dict(scored=len(rows),correct={k:sum(r[k]==r['movement'] for r in rows) for k in choices})
    data = dict(ordersEnabled=False,period=['2021-01-01','2021-09-01'],source=src,
                firstMinute=FIRST,summary=summary,observations=records)
    e.write(HOME/'earlier.json',data)
    print(len(records),summary)


if __name__=='__main__':
    e.save_frozen(HOME/'guarded-freeze.json',dict(parent=e.digest(HOME/'freeze.json'),
            rule=e.digest(HERE/'guarded.py'),diagnostic=e.digest(HERE/'verify_earlier.py')))
    study()
