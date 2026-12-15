"""Produce local research notes for a requested date. No posting or trading."""
import argparse
from datetime import datetime, timedelta
import json
from pathlib import Path
from zoneinfo import ZoneInfo

from audit import audit
from attrition import attribute
from feed import ROOT

ZONE=ZoneInfo('Europe/Dublin')


def summary(folder, current, now):
    proof=audit(folder)
    a=attribute(folder)
    report=json.loads((folder/'report.json').read_text())
    when=now.astimezone(ZONE)
    prior=(when.date()-timedelta(days=1)).isoformat()
    market='未核实，行情已过期或不可用'
    if current.exists():
        s=json.loads(current.read_text())
        if (s.get('status')=='OBSERVATION' and s.get('ordersEnabled') is False and
                datetime.fromisoformat(s['asOf'])<=now<datetime.fromisoformat(s['expiresAt'])):
            market=s['summary']
    # Historical diagnostics never substitute for yesterday's fills or account equity.
    x=report['strategyPath']
    night=[f'# {prior} 夜间复盘（研究模式）','',
           '未接入模拟账户。昨日成交、实际损益、止损执行和规则违例均未核实。','',
           '以下是离线历史回测归因，与昨日账户表现分开。','',
           f"估算净损益 {proof['net']:.4f} U。手续费 {proof['fees']:.4f} U，估算滑点 {a['totals']['slippage']:.4f} U。",
           f"同根内先后顺序不明 {a['bothStopAndTarget']} 笔，估算亏损超过计划 {a['lossesAbovePlan']} 笔。",'',
           '| 回顾性对照 | 收益率 | 夏普率 | 最大回撤 | 活跃月 |',
           '|---|---:|---:|---:|---:|']
    for label,m in [('原规则',dict(x,activeMonths=60-report['inactiveMonths']))]+[
            (('震荡目标距离至少覆盖两倍往返成本' if e['name']=='band_cost' else '平仓所在周期结束后同币冷却一小时'),e)
            for e in report['retrospectiveExperiments']]:
        sharpe='不适用' if m['sharpe'] is None else f"{m['sharpe']:.3f}"
        night.append(f"| {label} | {m['returnPct']:.4f}% | {sharpe} | {m['drawdownPct']:.6f}% | {m['activeMonths']} |")
    night+=['','以上对照使用相同历史窗口。未通过独立考试，暂无可提交审批的变更。未修改任何策略。']
    morning=[f'# {when.date()} 早报（研究模式）','',market,'',
             f'{prior} 尚无经核实的模拟账本。交易笔数、盈亏和剩余熔断额度未知。','',
             '基金禁止下单。当前没有已通过考试的改动等待批准。','',*['- '+x for x in report['reasons']]]
    return '\n'.join(night)+'\n','\n'.join(morning)+'\n'


if __name__=='__main__':
    p=argparse.ArgumentParser()
    p.add_argument('folder',type=Path)
    p.add_argument('--current',type=Path,default=ROOT/'current.json')
    args=p.parse_args()
    now=datetime.now(ZONE)
    notes=summary(args.folder,args.current,now)
    for name,note in zip(('night','morning'),notes):
        path=args.folder/f'{now.date()}-{name}.md'
        path.write_text(note)
        print(path)
