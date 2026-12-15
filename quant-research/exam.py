"""Research-only rolling exam. Cannot authorize any kind of trading."""
import argparse
from collections import Counter
import csv
import hashlib
import json
from pathlib import Path

import numpy as np

from backtest import Market, GRID, STEP, candidate_indices, day_ids, replay
from feed import SPOTS, SWAPS, ROOT, read, iso, utc
from regime import aggregate, NAMES
from risk import load_config

HOME=Path(__file__).resolve().parent
DATA=ROOT.parent/'fund-scout'
START=utc('2021-09-01')
END=utc('2026-12-01')
COUNT=(END-START)//STEP
TEST=utc('2021-12-01')


def digest(path):
    with path.open('rb') as f:
        return hashlib.file_digest(f,'sha256').hexdigest()


def checked(path):
    quality=json.loads(path.with_suffix('.quality.json').read_text())
    if digest(path)!=quality['sha256']:
        raise ValueError('input checksum changed: '+str(path))
    return quality


def minutes(symbol):
    path=DATA/(symbol+'.csv')
    quality=checked(path)
    a=np.loadtxt(path,delimiter=',',skiprows=1)
    if a.shape!=(COUNT*5,6) or not np.array_equal(a[:,0],np.arange(START,END,60000)):
        raise ValueError('missing minute data: '+symbol)
    o,h,l,c,v=a[:,1:].T
    if not (np.isfinite(a).all() and (l>0).all() and (v>=0).all() and
            (l<=np.minimum(o,c)).all() and (h>=np.maximum(o,c)).all()):
        raise ValueError('invalid minute data: '+symbol)
    return a[:,1:],quality


def load(one_minute):
    inputs=[]
    markets=[]
    spots=[]
    rules=json.loads((HOME/'instruments.json').read_text())
    funding=DATA/'funding.csv'
    inputs.append(checked(funding))
    rates={s:{} for s in SWAPS}
    with funding.open() as f:
        for symbol,ms,rate in list(csv.reader(f))[1:]:
            j=(int(ms)-START)//(60000 if one_minute else STEP)
            if j in rates[symbol] or not np.isfinite(float(rate)):
                raise ValueError('invalid settlement')
            rates[symbol][j]=float(rate)
    for sym in SWAPS:
        five,manifest=read(sym,'5m',START,END)
        inputs.append(manifest)
        bars=None
        if one_minute:
            bars,quality=minutes(sym)
            inputs.append(quality)
            derived=aggregate(bars,5)
            mismatch=np.flatnonzero(np.any(abs(derived[:,:4]-five[:,:4])>1e-7,axis=1))
            manifest['differencesFromMinuteArchive']=int(len(mismatch))
            manifest['firstDifferences']=[iso(START+i*STEP) for i in mismatch[:8]]
            five=derived
        markets.append(Market.build(sym,five,bars,rules[sym],rates[sym]))
    for sym in SPOTS:
        daily,manifest=read(sym,'1Dutc',START,END)
        inputs.append(manifest)
        if one_minute:
            bars,quality=minutes(sym)
            inputs.append(quality)
            manifest['closeDifferencesFromMinuteArchive']=int(np.sum(abs(bars[1439::1440,3]-daily[:,3])>1e-7))
            spots.append(bars[:,[0,3]])
        else:
            spots.append(daily[:,[0,3]])
    return markets,spots,inputs


def metrics(values,initial,per_day,trades):
    v=np.r_[initial,values]
    daily=v[::per_day]
    r=daily[1:]/daily[:-1]-1
    if not np.isfinite(v).all() or len(r)<2 or v.min()<=0:
        raise ValueError('invalid equity history')
    sigma=r.std(ddof=1)
    return dict(returnPct=float(100*(v[-1]/initial-1)),
                sharpe=float(r.mean()/sigma*np.sqrt(365)) if sigma>1e-12 else None,
                drawdownPct=float(100*np.max(1-v/np.maximum.accumulate(v))),
                trades=trades)


def benchmark(spots,left,right,capital,per_day,scale=1):
    # Equal allocation once at first open. Deduct round trip trading costs.
    slip=scale*.0005
    fee=scale*.001
    s=left*per_day//288
    e=right*per_day//288
    curve=sum(capital*.5/(p[s,0]*(1+slip)*(1+fee))*p[s:e,1] for p in spots)
    curve[-1]*=(1-slip)*(1-fee)
    return metrics(curve,capital,per_day,2)


def periods():
    month=2021*12+11
    def boundary(n):
        return (utc(f'{n//12:04}-{n%12+1:02}-01')-START)//STEP
    while month<2026*12+11:
        yield max(0,boundary(month-4)),boundary(month),boundary(month+1)
        month+=1


def train(markets,cfg,days):
    fixed={w:candidate_indices(markets,np.full(COUNT,w),days) for w in GRID}
    windows=np.zeros(COUNT,np.int8)
    folds=[]
    for left,split,end in periods():
        scores={w:replay(markets,cfg,days,START,left,split,fixed[w],track=False)['score']
                for w in GRID}
        chosen=max(GRID,key=lambda w:(scores[w],-abs(w-12)))
        windows[split:end]=chosen
        folds.append(dict(trainingStart=iso(START+STEP*left),testStart=iso(START+STEP*split),
                          testEndExclusive=iso(START+STEP*end),lookback=chosen,trainingScores=scores))
        if len(folds)%12==0:
            print('Training windows completed',len(folds),flush=True)
    return folds,windows


def main(cfg,out,one_minute):
    markets,spots,inputs=load(one_minute)
    days=day_ids(START,COUNT)
    folds,windows=train(markets,cfg,days)
    left=(TEST-START)//STEP
    chosen=candidate_indices(markets,windows,days)
    sub=5 if one_minute else 1
    spot_day=1440 if one_minute else 1
    result=replay(markets,cfg,days,START,left,COUNT,chosen)
    stressed=replay(markets,cfg,days,START,left,COUNT,chosen,scale=2)
    rows=[]
    reasons=[]
    def pair(label,first,last,run,scale=1):
        origin=first if len(run['curve'])==(last-first)*sub else left
        i=(first-origin)*sub
        j=(last-origin)*sub
        nav=run['curve']
        base=nav[i-1] if i else cfg['capital']
        curve=nav[i:j]
        trades=sum(first*sub<=r['entryIndex']<last*sub for r in run['ledger'])
        strategy=metrics(curve if one_minute else curve[287::288],base,spot_day,trades)
        ref=benchmark(spots,first,last,cfg['capital'],spot_day,scale)
        rows.append(dict(period=label,strategy=strategy,benchmark=ref))
        if not trades:
            reasons.append(label+' 无成交样本')
        if strategy['sharpe'] is None or ref['sharpe'] is None or strategy['sharpe']<=ref['sharpe']:
            reasons.append(label+' 夏普率未胜出或不可计算')
        if strategy['drawdownPct']>=ref['drawdownPct']:
            reasons.append(label+' 最大回撤未胜出')
    pair('全样本外',left,COUNT,result)
    a,b=(utc('2022-01-01')-START)//STEP,(utc('2023-01-01')-START)//STEP
    independent_2022=replay(markets,cfg,days,START,a,b,chosen)
    pair('2022 独立起算',a,b,independent_2022)
    pair('双倍手续费及滑点',left,COUNT,stressed,2)
    path_stat=metrics(result['curve'],cfg['capital'],sub*288,len(result['ledger']))
    for fold,(_,first,last) in zip(folds,periods()):
        i,j=(first-left)*sub,(last-left)*sub
        nav=result['curve']
        fold['returnPct']=float(100*(nav[j-1]/(nav[i-1] if i else cfg['capital'])-1))
        fold['trades']=sum(first*sub<=r['entryIndex']<last*sub for r in result['ledger'])
        # Diagnostics only. A fresh monthly account isolates signal quality when
        # the continuous account has almost no remaining drawdown allowance.
        fresh=replay(markets,cfg,days,START,first,last,chosen)
        fold['diagnosticFreshAccount']=metrics(fresh['curve'],cfg['capital'],sub*288,len(fresh['ledger']))
    if any(r['reason']=='DRAWDOWN' for r in result['locks']):
        reasons.append('触发最大回撤锁，后续月份保持现金，未模拟人工解锁')
    if not one_minute:
        reasons.append('五分钟初检，基准与策略仅按共同的每日收盘比较')
    if any(x.get('differencesFromMinuteArchive') or x.get('closeDifferencesFromMinuteArchive') for x in inputs):
        reasons.append('分钟档案与独立周期接口存在差异，使用分钟档案聚合，待核对')
    if any(x['observedGapBoundaries'] for x in inputs[0]['metrics'].values()):
        reasons.append('资金费率档案存在缺口，研究版统一避开常规结算窗口')
    reasons.append('滑点、费用与合约规格为研究假设，未验证逐笔成交及历史档位')
    if any(r['ambiguous'] for r in result['ledger']):
        reasons.append('同根触及止损和止盈按先止损计，实际顺序未知')
    reasons.append('未通过独立模拟验收，无交易权限')
    # Independent restart experiments never unlock or change the official curve.
    diagnostics=[]
    for label,a,b in [('2022',utc('2022-01-01'),utc('2023-01-01'))]+[
            (str(year),utc(f'{year}-01-01'),min(END,utc(f'{year+1}-01-01'))) for year in range(2023,2027)]:
        first,last=(a-START)//STEP,(b-START)//STEP
        sample=replay(markets,cfg,days,START,first,last,chosen)
        diagnostics.append(dict(year=label,**metrics(sample['curve'],cfg['capital'],sub*288,len(sample['ledger'])),
                                locks=sample['locks']))
    inactive=sum(not f['trades'] for f in folds)
    if inactive:
        reasons.append(f"{len(folds)} 个样本外月份中有 {inactive} 个月未交易，低回撤需结合空仓时间判断")
    counts={}
    for n in NAMES[1:]:
        trades=[r for r in result['ledger'] if r['regime']==n]
        counts[n]=dict(trades=len(trades),net=sum(r['net'] for r in trades),
                       fees=sum(r['fee'] for r in trades),funding=sum(r['funding'] for r in trades),
                       exits=dict(Counter(r['reason'] for r in trades)),
                       hours={m.symbol:int((m.feature.regime[left::12]==NAMES.index(n)).sum()) for m in markets})
    last=result['ledger'][-1] if result['ledger'] else None
    # Hypotheses prompted by the initial screen. Reuse the frozen baseline
    # windows. These retrospective comparisons never replace the primary run.
    experiments=[]
    for name in ('band_cost','cooldown'):
        variant=replay(markets,cfg,days,START,left,COUNT,chosen,experiment=name)
        trial=metrics(variant['curve'],cfg['capital'],sub*288,len(variant['ledger']))
        experiments.append(dict(name=name,applied=False,**trial,
                                fees=sum(x['fee'] for x in variant['ledger']),
                                activeMonths=len(set(r['entry'][:7] for r in variant['ledger']))))
    report=dict(status='BLOCKED',mode='OFFLINE_RESEARCH',ordersEnabled=False,config=cfg,
                retrospectiveExperiments=experiments,
                reasons=reasons,metrics=rows,strategyPath=path_stat,regimes=counts,brakes=result['locks'],
                lastExit=last['exit'] if last else None, inactiveMonths=inactive,
                stressBrakes=stressed['locks'],rejected=result['rejected'],rejectReasons=result['rejectReasons'],independentYearDiagnostics=diagnostics,
                start=iso(TEST),endExclusive=iso(END),barMinutes=5//sub,benchmarkMarkMinutes=1440//spot_day,
                feesPerSide={'swap':.0005,'spot':.001},slippagePerSide={'BTC-USDT-SWAP':.0001,'ETH-USDT-SWAP':.0005,'spot':.0005},
                maxExposureMultiple=1,settlementExclusion='UTC 00/08/16 [-60m,+5m)',inputs=inputs,folds=folds,
                fingerprints={str(p.relative_to(HOME)):digest(p) for p in [*sorted(HOME.glob('*.py')),*sorted((HOME/'strategies').glob('*.py')),HOME/'instruments.json']})
    out.mkdir(exist_ok=True,parents=True)
    def serial(obj):
        return obj.item() if isinstance(obj,np.generic) else obj
    (out/'report.json').write_text(json.dumps(report,default=serial,ensure_ascii=False,indent=2,allow_nan=False)+'\n')
    with (out/'trades.csv').open('w',newline='') as f:
        if result['ledger']:
            writer=csv.DictWriter(f,fieldnames=list(result['ledger'][0]))
            writer.writeheader()
            writer.writerows(result['ledger'])
    with (out/'equity.csv').open('w',newline='') as f:
        writer=csv.writer(f)
        writer.writerow(['endUtcExclusive','researchEquity'])
        for n,v in enumerate(result['curve'][288*sub-1::288*sub],1):
            writer.writerow([iso(TEST+n*86400000),v])
    print(json.dumps({k:report[k] for k in ('status','metrics','regimes','brakes','reasons')},
                     ensure_ascii=False,default=serial,indent=2))


if __name__=='__main__':
    ap=argparse.ArgumentParser()
    ap.add_argument('--config',type=Path,default=HOME/'fund-config.json')
    ap.add_argument('--out',type=Path,default=ROOT/'results')
    ap.add_argument('--preliminary',action='store_true',help='5m swap / 1d spot screen only')
    args=ap.parse_args()
    main(load_config(args.config),args.out,not args.preliminary)
