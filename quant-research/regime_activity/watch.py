"""Local V9 diagnostic viewer. A candidate is not an order."""
from routing import signals, budget, NAMES, engine
from portfolio import replay
import observe
import numpy as np

LABELS = {'calm':'趋势回踩再突破','ranging':'震荡触边回归','nervous':'高波动假突破','free_fall':'急跌禁开'}


def inspect(arrays,cutoff):
    markets,days,i = observe.window(arrays,cutoff)
    (idx,sides),details = signals(markets,days)
    latest = []
    for m,side,detail in zip(markets,sides,details,strict=True):
        f = m.feature
        regime = NAMES[f.regime[i]]
        if regime not in LABELS or not np.isfinite(f.atr[i]):
            raise ValueError('state unavailable')
        if f.blocked[i]:
            status = '状态禁开'
        elif not detail['valid'][i]:
            status = '结算、跨日或行情检查未通过'
        elif not detail['raw'][i]:
            status = '尚未出现该状态的形态'
        elif not detail['passed'][i]:
            status = '未达到该币种、该状态的历史门槛'
        elif not side[i]:
            status = '本时段已经出现过机会'
        else:
            status = '出现研究候选，尚未核算仓位和成交'
        latest.append(dict(symbol=m.symbol,regime=regime,strategy=LABELS[regime],reason=status,
                      candidate={0:'NONE',1:'LONG',-1:'SHORT'}[int(side[i])]))
    # Require the entire potential holding window before recording an estimate.
    left = (observe.FIRST-observe.ORIGIN)//observe.STEP
    eligible = idx[idx+12<i]
    result = replay(markets,budget(engine.CFG),days,observe.ORIGIN,left,i,(eligible,sides))
    return dict(status='RESEARCH_ONLY',ordersEnabled=False,cutoff=observe.iso(cutoff),
                expiresAt=observe.iso(cutoff+observe.STEP),latest=latest,
                historyStart=observe.iso(observe.FIRST),entryCutoffExclusive=observe.iso(cutoff-12*observe.STEP),
                closedEstimates=result['ledger'],brakes=result['locks'],rejections=result['rejectReasons'],
                estimatedBalance=result['ending'],source='OKX public minute archive and history-candles')


if __name__=='__main__':
    observe.main(engine.ROOT/'regime-activity/monitor',inspect)
