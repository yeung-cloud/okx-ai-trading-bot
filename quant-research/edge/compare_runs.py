"""Render a local, read-only comparison, retaining all candidates and failed runs."""
import argparse
from pathlib import Path
import json
import shutil
from tempfile import TemporaryDirectory
from audit_edge import sha, require

HERE = Path(__file__).resolve().parent
BASE = HERE.parents[1]/'.data/fund/edge'
SOURCES = [('V4', BASE, '基差与冲击'), ('V5', BASE/'ny', '纽约早盘'), ('V6', BASE/'direction', '多空分开确认')]


def display(value):
    return '不可计算' if value is None else f'{value:+.3f}'


def export(folder):
    overview = ['# BTC 与 ETH 策略对比', '',
                '**全部保持 BLOCKED。这里的交易与收益均为历史估算。**', '',
                '主账从 2021 年 12 月开始，至 2026 年 11 月末。各轮独立以 1,000 USDT 起算，'
                '五年内资金和峰值连续。固定规则只用于分析，不能替代滚动结果。', '',
                '| 滚动策略 | 笔数 | 活跃月 / 60 | 成本前 U | 费用 U | 滑点 U | 净损益 U | 夏普率 | 最大回撤 |',
                '|---|---:|---:|---:|---:|---:|---:|---:|---:|']
    sections = []
    figures, costs = {}, {}
    for version, root, title in SOURCES:
        out = folder/version
        out.mkdir()
        data = root/'results'
        audit = json.loads((root/'recheck.json').read_text())
        report = json.loads((data/'report.json').read_text())
        figures[version] = {part['key']:part for part in report['metrics']}
        costs[version] = audit['periods']
        require(report['status']=='BLOCKED' and not report['ordersEnabled'], 'unexpected report')
        require(sha(root/'freeze.json')==report['freezeSha256'], 'wrong plan')
        require(report['config']['capital']==1000, 'this comparison assumes 1000 U')
        require(audit['audit']=='RECONCILED' and audit['reportSha256']==sha(data/'report.json'), 'audit mismatch')
        for file in [root/'freeze.json', data/'report.json', root/'recheck.json']:
            shutil.copyfile(file, out/file.name)
        rules = json.loads((root/'freeze.json').read_text())['plan']
        first, last = rules['priorWindow'][1:]
        section = [f'## {version} · {title}', '',
                   f'[完整报告]({version}/report.json) · [逐月训练选择]({version}/freeze.json) · '
                   f'[独立核账]({version}/recheck.json)', '',
                   f'新增历史从 {first} 至 {last} 前一日，另取 7 天预热。'
                   '这一段早于主样本，只用于检查换一段历史后表现是否一致。', '',
                   '| 回放账本 | 笔数 | 活跃月 | 净收益率 | 夏普率 | 基准夏普率 | 最大回撤 | 基准回撤 | 扣除最大盈利笔后 U¹ |',
                   '|---|---:|---:|---:|---:|---:|---:|---:|---:|']
        for part in report['metrics']:
            k, s, b = part['key'], part['strategy'], part['benchmark']
            cost = audit['periods'][k]
            name = k+'.csv'
            require(sha(data/name)==part['ledgerSha256'], 'ledger changed')
            shutil.copyfile(data/name,out/name)
            n = s['trades']
            if k=='rolling':
                overview.append(f"| {version} · {title} | {n} | {part['activeMonths']} | {cost['gross']:+.2f} | "
                                f"{cost['fees']:.2f} | {cost['slippage']:.2f} | {cost['net']:+.2f} | "
                                f"{display(s['sharpe'])} | {s['drawdownPct']:.3f}% |")
            rest = cost['netWithoutBestTrade']
            sensitivity = f'{rest:+.2f}' if n and rest < cost['net'] else '—'
            section.append(f"| [{part['period']}]({version}/{name}) | {n} | {part['activeMonths']} | "
                           f"{s['returnPct']:+.3f}% | {display(s['sharpe'])} | {display(b['sharpe'])} | "
                           f"{s['drawdownPct']:.3f}% | {b['drawdownPct']:.3f}% | {sensitivity} |")
        section += ['', '滚动主账未通过的原因如下。', ''] + ['- '+r for r in report['reasons']]
        sections += section + ['']
    overview += ['', '相同窗口内，按初始资金各半买入 BTC 和 ETH 现货并持有，'
                 f"估算收益率 {report['metrics'][0]['benchmark']['returnPct']:+.3f}%，"
                 f"夏普率 {display(report['metrics'][0]['benchmark']['sharpe'])}，"
                 f"最大回撤 {report['metrics'][0]['benchmark']['drawdownPct']:.3f}%。", '',
                 '样本量、风险与成本需要同时检查。低频策略可能因为长期空仓而显示低回撤。'
                 '2022 年、2023 年起和双倍成本单独起算。五年样本已经反复研究，无法作为未见过的前向数据。', '']
    v3 = json.loads((BASE.parent/'execution/results/report.json').read_text())['metrics'][0]
    require(v3['start']==report['metrics'][0]['start'] and v3['endExclusive']==report['metrics'][0]['endExclusive'],
            'comparison period mismatch')
    prior = v3['strategy']
    ny = figures['V5']['rolling']
    friction = costs['V5']['rolling']
    spring = costs['V6']['outside_anchor']
    overview += ['## 为什么保持关闭', '',
                 f"上一轮 V3 在相同窗口估算收益率 {prior['returnPct']:+.3f}%，最大回撤 {prior['drawdownPct']:.3f}%，"
                 f"共 {prior['trades']} 笔。V5 五年只有 {ny['strategy']['trades']} 笔，{60-ny['activeMonths']} 个月没有成交。"
                 f"成本前损益 {friction['gross']:+.2f} U，预计费用和滑点合计 {friction['fees']+friction['slippage']:.2f} U。"
                 '不能从空仓时间变长推断交易能力提高。', '',
                 f"V4 震荡交易合计 {costs['V4']['rolling']['byRegime']['ranging']:+.2f} U。"
                 f"V5 固定同步规则在 2022 年的收益率为 {figures['V5']['bear_sync']['strategy']['returnPct']:+.2f}%，"
                 f"从 2023 年重新起算为 {figures['V5']['review_sync']['strategy']['returnPct']:+.2f}%。"
                 f"V6 平静行情交易合计 {costs['V6']['rolling']['byRegime']['calm']:+.2f} U。"
                 f"V6 固定主规则在 2020 年春季 {figures['V6']['outside_anchor']['strategy']['trades']} 笔"
                 f"合计 {spring['net']:+.2f} U，扣除最好的一笔后为 {spring['netWithoutBestTrade']:+.2f} U。", '',
                 '以下每行都是独立对照。补充期不相同，不能用来给三个版本排名。'
                 '报告中的 RECONCILED 表示账本核算一致，无法证明交易所会按估算价成交。', '']
    notes = ['¹ 仅从原账本中扣掉盈利最大的一笔，不重新计算其后仓位。无盈利交易时留空。', '',
             '行情来自 [OKX 历史数据](https://www.okx.com/historical-data) 和公开 history-candles。'
             '合约每边手续费按 5 个基点估算，每边滑点 BTC 1 个、ETH 5 个基点。'
             '现货每边手续费 10 个基点、滑点 5 个基点。双倍成本同时重新计算仓位。'
             '已避开常规结算时段，历史资金费缺口、分钟数据与五分钟数据差异以及实际盘口仍未完全核实。', '',
             '## START HERE FIRST', '', '先看上方五年滚动主账，再点开每轮逐笔账本。保持下单关闭。']
    (folder/'summary.md').write_text('\n'.join(overview+sections+notes)+'\n')


if __name__ == '__main__':
    parser = argparse.ArgumentParser()
    parser.add_argument('output',type=Path)
    dest = parser.parse_args().output
    if dest.exists():
        raise SystemExit('Output already exists')
    with TemporaryDirectory(dir=dest.parent) as tmp:
        staging = Path(tmp)/'report'
        staging.mkdir()
        export(staging)
        staging.rename(dest)
