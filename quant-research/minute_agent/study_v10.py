"""Read cached public data and publish immutable, research-only comparison ledgers."""
import argparse
import csv
from collections import Counter
from datetime import date, timedelta
from pathlib import Path
from tempfile import TemporaryDirectory
import sys
import numpy as np

from signals_v10 import HERE, DAY, LOOKBACK, LABEL, identify, select, base as e
from simulate import PLAN, capped, replay, MINUTE

sys.path.append(str(HERE.parent/'regime_activity'))
import study_v9 as v9

BASE = e.ROOT/'minute-agent'/'paced'
FIRST = (e.TEST-e.START)//MINUTE
END = e.COUNT*5
FIELDS = e.COLUMNS + ['target','finalStop','nervous','lossesBefore','riskFactor']


def stats(rows,first,last):
    start = date.fromisoformat(first[:10])
    n = (date.fromisoformat(last[:10])-start).days
    counts = Counter(r['entry'][:10] for r in rows)
    daily = [counts[(start+timedelta(days=i)).isoformat()] for i in range(n)]
    low, high = PLAN['dailyGoal']
    groups = {}
    for name in LABEL[1:]:
        selected = [r for r in rows if r['regime']==name]
        groups[name] = dict(trades=len(selected),net=sum(r['net'] for r in selected))
    return dict(tradesPerDay=len(rows)/n,daysInGoal=sum(low<=x<=high for x in daily),
                daysBelow=sum(x<low for x in daily),daysAbove=sum(x>high for x in daily),
                byState=groups,offFiveMinute=sum(r['entryIndex']%5!=0 for r in rows),
                reduced=sum(r['riskFactor']<1 for r in rows),
                extendedCooldown=sum(r['net']<0 and r['lossesBefore']>=2 for r in rows),
                exitReasons=dict(Counter(r['reason'] for r in rows)))


def evaluate(folder,key,label,inputs,sides,left,right,cfg,scale=1):
    markets,spots,days,pools,late = inputs
    result = replay(markets,days,pools,sides,cfg,e.START,left,right,scale=scale,
                    dynamic=key!='static',throttle=key!='full_size',
                    late_sides=None if key.startswith('pace') else late)
    rows = result['ledger']
    first,last = (e.iso(e.START+i*MINUTE) for i in (left,right))
    ledger = folder/(key+'.csv')
    with ledger.open('w',newline='') as f:
        w = csv.DictWriter(f,fieldnames=FIELDS)
        w.writeheader()
        for row in rows:
            w.writerow(dict(policy=key,**row))
    capital = cfg['capital']
    part = dict(key=key,period=label,origin=e.iso(e.START),start=first,endExclusive=last,
                strategy=e.metrics(result['curve'],capital,DAY,len(rows)),
                benchmark=e.benchmark(spots,left//5,right//5,capital,DAY,scale),
                scale=scale,config=cfg,ledgerSha256=e.digest(ledger),
                brakes=result['locks'],rejected=result['rejected'],
                perRegime=dict(Counter(r['regime'] for r in rows)),
                bySymbol=dict(Counter(r['symbol'] for r in rows)),
                stopOverruns=sum(-r['net']>r['plannedLoss']+1e-8 for r in rows),
                overdue=sum(r['minutes']>(30 if r['nervous'] else 60) for r in rows),
                funding=sum(r['funding'] for r in rows),fees=sum(r['fee'] for r in rows),
                **e.activity(rows,first,last),**stats(rows,first,last))
    print(key,len(rows),round(part['tradesPerDay'],2),part['activeDays'],
          round(part['strategy']['returnPct'],3),part['overdue'],len(part['brakes']),flush=True)
    return part


def study(folder):
    m,spots,days,src = e.inputs()
    pools = [identify(market,days) for market in m]
    sets = {}
    with (folder/'cuts.csv').open('w',newline='') as f:
        w = csv.writer(f)
        w.writerow(['testUTC','trainUTC','symbol','pace',*LABEL[1:5]])
        for pace in sorted({PLAN['pace'],PLAN['latePace'],*PLAN['controls']}):
            sets[pace] = []
            for market,pool in zip(m,pools,strict=True):
                side,levels = select(pool,pace)
                sets[pace].append(side)
                for i in range(FIRST//DAY,len(levels)):
                    w.writerow([e.iso(e.START+i*DAY*MINUTE),e.iso(e.START+(i-LOOKBACK)*DAY*MINUTE),
                                market.symbol,pace,*levels[i,1:5]])
    deps = e.stamp()
    for name in ['activity/replay_v7.py','activity/plan.json','activity/rolling.py','activity/pace.py',
                 *['regime_activity/'+f for f in ('study_v9.py','routing.py','portfolio.py',
                                                  'crash.py','range_edge.py','trend.py','volatility.py')]]:
        deps[name] = e.digest(e.HOME/name)
    scripts = ['policy.json','signals_v10.py','simulate.py','study_v10.py','trend_minute.py',
               'ranging.py','breakout.py','transition.py','free_fall.py']
    e.save_frozen(BASE/'freeze.json',dict(config=e.CFG,plan=PLAN,sources=[s['sha256'] for s in src],
                  original=deps,code={k:e.digest(HERE/k) for k in scripts},cuts=e.digest(folder/'cuts.csv')))
    primary = sets[PLAN['pace']]
    cfg = capped(e.CFG)
    def day(s):
        return (e.utc(s)-e.START)//MINUTE
    data = m,spots,days,pools,sets[PLAN['latePace']]
    runs = []
    for key,title,a,b,scale,config in [
        ('rolling','分钟策略五年',FIRST,END,1,cfg),
        ('bear','2022 年',day('2022-01-01'),day('2023-01-01'),1,cfg),
        ('stress','双倍费用与滑点',FIRST,END,2,cfg),
        ('later','2023 年起',day('2023-01-01'),END,1,cfg),
        ('recent','2026 年 12 月 1 至 13 日',END,len(days)*5,1,cfg),
        ('static','固定止盈止损对照',FIRST,END,1,cfg),
        ('full_size','关闭连亏减仓对照',FIRST,END,1,cfg),
        ('v9_budget','沿用 V9 的 0.01% 风险',FIRST,END,1,capped(e.CFG,.01)),
        ('configured','原基金配置风险',FIRST,END,1,e.CFG)
    ]:
        runs.append(evaluate(folder,key,title,data,primary,a,b,config,scale))
    for pace in PLAN['controls']:
        runs.append(evaluate(folder,'pace'+str(pace),f'固定筛选对照 {pace}',data,sets[pace],FIRST,END,cfg))
    old,_ = v9.signals(m,days)
    for key,label,left,right in [('old_equal','同风险 V9',FIRST,END),
                                  ('old_recent','同风险 V9 近期',END,len(days)*5)]:
        part = v9.run(folder,key,label,(m,spots,days),old,left//5,right//5,cfg)
        part['tradesPerDay'] = part['strategy']['trades']*DAY/(right-left)
        runs.append(part)
    issues = e.reasons(runs)
    if not PLAN['dailyGoal'][0]<=runs[0]['tradesPerDay']<=PLAN['dailyGoal'][1]:
        issues.append('未达到日均研究目标')
    if any(part['overdue'] for part in runs):
        issues.append('存在无成交量导致的超时退出')
    e.write(folder/'report.json',dict(status='BLOCKED',ordersEnabled=False,metrics=runs,
            config=cfg,reasons=issues,freezeSha256=e.digest(BASE/'freeze.json')))


if __name__=='__main__':
    parser = argparse.ArgumentParser()
    parser.add_argument('--out',type=Path,default=BASE/'results')
    dest = parser.parse_args().out
    if dest.exists():
        raise SystemExit('Choose a new output directory')
    dest.parent.mkdir(exist_ok=True,parents=True)
    with TemporaryDirectory(dir=dest.parent) as tmp:
        stage = Path(tmp)/'result'
        stage.mkdir()
        study(stage)
        stage.rename(dest)
