"""Regime-specific historical study, never an authorization to trade."""
from collections import Counter
from datetime import date,timedelta
from tempfile import TemporaryDirectory
import argparse
import csv
from pathlib import Path
import numpy as np

from routing import HERE, engine as e, signals, coverage, budget, RANK, LOOKBACK, BLOCK, NAMES, ROUTES
from portfolio import replay
import rolling as previous

BASE = e.ROOT/'regime-activity'
FIRST = (e.TEST-e.START)//e.STEP
CONFIG = budget(e.CFG)


def diagnostics(rows,start,end):
    first = date.fromisoformat(start[:10])
    last = date.fromisoformat(end[:10])
    complete = (last-first).days//7
    weeks = [0]*complete
    for r in rows:
        k = (date.fromisoformat(r['entry'][:10])-first).days//7
        if k<complete:
            weeks[k] += 1
    return dict(weeks=weeks,activeWeeks=sum(n>0 for n in weeks),
                byState={NAMES[k]:dict(trades=sum(r['regime']==NAMES[k] for r in rows),
                          net=sum(r['net'] for r in rows if r['regime']==NAMES[k]))
                          for k in ROUTES})


def run(folder,key,label,data,positions,a,b,cfg,scale=1):
    markets,spots,days = data
    out = replay(markets,cfg,days,e.START,a,b,positions,scale)
    rows = out['ledger']
    start,end = (e.iso(e.START+i*e.STEP) for i in (a,b))
    path = folder/(key+'.csv')
    with path.open('w',newline='') as f:
        writer = csv.DictWriter(f,fieldnames=e.COLUMNS)
        writer.writeheader()
        for row in rows:
            writer.writerow(dict(policy=key,**row))
    part = dict(key=key,period=label,origin=e.iso(e.START),start=start,endExclusive=end,
                strategy=e.metrics(out['curve'],cfg['capital'],1440,len(rows)),
                benchmark=e.benchmark(spots,a,b,cfg['capital'],1440,scale),
                scale=scale,config=cfg,ledgerSha256=e.digest(path),
                brakes=out['locks'],rejected=out['rejectReasons'],
                perRegime=dict(Counter(r['regime'] for r in rows)),
                bySymbol=dict(Counter(r['symbol'] for r in rows)),
                stopOverruns=sum(-r['net']>r['plannedLoss']+1e-8 for r in rows),
                overdue=sum(r['minutes']>(30 if r['regime']=='nervous' else 60) for r in rows),
                funding=sum(r['funding'] for r in rows),fees=sum(r['fee'] for r in rows),
                **e.activity(rows,start,end),**diagnostics(rows,start,end))
    print(key,len(rows),round(part['strategy']['returnPct'],3),part['activeDays'],
          part['longestQuietDays'],part['activeWeeks'],part['overdue'],len(part['brakes']),flush=True)
    return part


def funnel(m,days,signal,details):
    result = {}
    for sym,market,side,detail in zip(e.SWAPS,m,signal[1],details,strict=True):
        baseline = previous.scan(market,days)
        old,_ = previous.timed(previous.cost_adjusted(market,baseline))
        result[sym] = {}
        for tag in ROUTES:
            mask = market.feature.regime[e.COUNT:]==tag
            result[sym][NAMES[tag]] = {key:int(np.count_nonzero(mask & (x[e.COUNT:]!=0)))
                for key,x in [('V8BeforeRanking',baseline.side),('V8Selected',old),
                              ('V9Pattern',detail['raw']),('V9Safe',detail['score']),
                              ('V9AboveCut',detail['passed']),('V9Selected',side)]}
    return result


def study(folder):
    m,spot,days,src = e.inputs()
    default,details = signals(m,days)
    spread = coverage(m,days,details)
    base,_ = previous.signals(m,days)
    with (folder/'thresholds.csv').open('w',newline='') as handle:
        w = csv.writer(handle)
        w.writerow(['utc',*[sym+' '+NAMES[t] for sym in e.SWAPS for t in RANK]])
        for i in range(LOOKBACK,len(days)//BLOCK):
            w.writerow([e.iso(e.START+i*BLOCK*e.STEP),
                        *[d['history'][NAMES[t]][i] for d in details for t in RANK]])
    code = ['routing.py','portfolio.py','study_v9.py','trend.py','range_edge.py','volatility.py','crash.py']
    deps = e.stamp()
    for n in ('rolling.py','replay_v7.py','pace.py','plan.json'):
        deps['activity/'+n]=e.digest(e.HOME/'activity'/n)
    e.save_frozen(BASE/'freeze.json',dict(config=e.CFG,ordersEnabled=False,original=deps,
                  code={k:e.digest(HERE/k) for k in code},sources=[s['sha256'] for s in src],
                  thresholds=e.digest(folder/'thresholds.csv')))
    runs = []
    for key,title,signals_in,a,b,cfg,scale in [
        ('rolling','按行情独立筛选',default,FIRST,e.COUNT,CONFIG,1),
        ('bear','2022 年',default,e.idx('2022-01-01'),e.idx('2023-01-01'),CONFIG,1),
        ('stress','双倍费用和滑点',default,FIRST,e.COUNT,CONFIG,2),
        ('later','2023 年起',default,e.idx('2023-01-01'),e.COUNT,CONFIG,1),
        ('recent','12 月 1 至 13 日',default,e.COUNT,len(days),CONFIG,1),
        ('old_equal','V8 同风险',base,FIRST,e.COUNT,CONFIG,1),
        ('old_recent','V8 同风险近期',base,e.COUNT,len(days),CONFIG,1),
        ('risk05','V9 单笔上限 0.05%',default,FIRST,e.COUNT,e.capped(e.CFG),1),
        ('risk05_recent','V9 单笔上限 0.05% 近期',default,e.COUNT,len(days),e.capped(e.CFG),1),
        ('configured','V9 原配置风险',default,FIRST,e.COUNT,e.CFG,1),
        ('spread','日内分散对照',spread,FIRST,e.COUNT,CONFIG,1),
        ('spread_recent','日内分散近期',spread,e.COUNT,len(days),CONFIG,1)
    ]:
        runs.append(run(folder,key,title,(m,spot,days),signals_in,a,b,cfg,scale))
    reasons = e.reasons(runs)
    if any(r['overdue'] for r in runs):
        reasons.append('存在因无成交量而超时退出的历史估算')
    e.write(folder/'report.json',dict(status='BLOCKED',ordersEnabled=False,metrics=runs,
            reasons=reasons,config=CONFIG,freezeSha256=e.digest(BASE/'freeze.json'),
            recentFunnel=funnel(m,days,default,details)))


if __name__ == '__main__':
    parser = argparse.ArgumentParser()
    parser.add_argument('--out',type=Path,default=BASE/'results')
    dest = parser.parse_args().out
    if dest.exists():
        raise SystemExit('Choose an unused folder')
    dest.parent.mkdir(parents=True,exist_ok=True)
    with TemporaryDirectory(dir=dest.parent) as tmp:
        stage = Path(tmp)/'results'
        stage.mkdir()
        study(stage)
        stage.rename(dest)
