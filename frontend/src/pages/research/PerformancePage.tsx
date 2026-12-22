import { Alert } from '../../components/ui/alert';
import { useState } from 'react';
import { Link, useSearchParams } from 'react-router-dom';
import { PageHeader, PageShell } from '../../components/PageShell';
import { PanelState } from '../../components/PanelState';
import { Button } from '../../components/ui/button';
import { SelectInput } from '../../components/ui/field';
import { TableCell, TableRow } from '../../components/ui/table';
import { t } from '../../i18n';
import { cn } from '../../lib/cn';
import type { Summary, Trading } from '../../lib/research';
import { Slippage } from './Charts';
import { asset, control, Executions, heading, hint, label, link, num, panel, rate, ScrollTable, Stats, SymbolFilter, Tag, time, useResearch } from './shared';

function Settlement({name,stats}: {name:string;stats:Trading}) {
  return <TableRow>
    <TableCell>{t(name)}</TableCell><TableCell>{stats.closed}</TableCell>
    <TableCell>{rate(stats.wins,stats.closed)}</TableCell><TableCell>{num(stats.net)}</TableCell>
    <TableCell>{num(stats.fees)}</TableCell><TableCell>{num(stats.funding)}</TableCell><TableCell>{num(stats.maxDrawdownUsdt)}</TableCell>
  </TableRow>;
}

function Comparisons({data}: {data: Summary}) {
  const totals = data.byGroup.ALL;
  const missing = totals ? totals.total-totals.scored30-totals.flat30 : 0;
  return <>
    <Stats rows={[
      ['决策数',data.decisions],['30 分钟方向命中',totals ? rate(totals.correct30,totals.scored30):'—'],
      ['AI 异议样本',data.byGroup.DISSENT?.total ?? 0],['未到期或数据缺失',missing],
    ]}/>
    <section className={panel}>
      <h2 className={heading}>{t('方向对照')}</h2>
      <p className={cn(hint,'mb-4 mt-1')}>{t('按信号后 30 分钟内最近整分收盘比较方向，平价与缺失单列。AI 仅计入 60 秒内通过证据校验的多空意见。各组可重叠。')}</p>
      {totals ? <ScrollTable headers={['分组','样本','程序命中','AI 命中','平价','未到期或数据缺失']}>
        {Object.entries(data.byGroup).map(([key,g])=><TableRow key={key}>
          <TableCell><Tag code={key}/></TableCell><TableCell>{g.total}</TableCell><TableCell>{rate(g.correct30,g.scored30)}</TableCell>
          <TableCell>{rate(g.aiCorrect30,g.aiScored30)}</TableCell><TableCell>{g.flat30}</TableCell>
          <TableCell>{g.total-g.scored30-g.flat30}</TableCell>
        </TableRow>)}
      </ScrollTable> : <p className={hint}>{t('暂无具备方向和参考价的样本')}</p>}
    </section>
    <div className="grid min-w-0 gap-4 xl:grid-cols-[minmax(0,1fr)_350px]">
      <section className={cn(panel,'self-start')}>
        <h2 className={heading}>{t('已结算交易')}</h2>
        <p className={cn(hint,'mb-4 mt-1')}>{t('仅统计当前窗口内已结算的交易。最大回撤按这些交易的累计净盈亏计算，金额单位 USDT。')}</p>
        <ScrollTable headers={['来源','已平仓','胜率','净盈亏','手续费','资金费用','最大回撤']}>
          <Settlement name="当前盘交易所" stats={data.trading}/>
          <Settlement name="本地模拟" stats={data.paper}/>
        </ScrollTable>
      </section>
      <section className={panel}>
        <h2 className={heading}>{t('不利滑点分布')}</h2>
        <p className={hint}>{t('按订单计数，单位 bps。正区间包含右端点。')}</p>
        <Slippage rows={data.executions}/>
      </section>
    </div>
    <Executions rows={data.executions}/>
    {!!data.samples.length && <section className={panel}>
      <h2 className={heading}>{t('固定时点验证')}</h2>
      <p className={cn(hint,'mb-4 mt-1')}>{t('相对于参考价，沿程序方向的价格变化为正。包含被拒信号，未扣交易成本，不计入已结算盈亏。')}</p>
      <ScrollTable limit headers={['时间','合约','阶段','行情状态','程序方向','AI 方向','参考价','15 min','30 min','60 min']}>
        {data.samples.map(s=><TableRow key={s.decisionId}>
          <TableCell>{time(s.at)}</TableCell>
          <TableCell><Link className={link} to={'/replay?decisionId='+encodeURIComponent(s.decisionId)}>{asset(s.symbol)}</Link></TableCell>
          <TableCell>{label(s.stage)}</TableCell><TableCell>{label(s.regime)}</TableCell>
          <TableCell><Tag code={s.side}/></TableCell><TableCell>{label(s.aiDirection)}</TableCell>
          <TableCell>{num(s.reference,12)}</TableCell>
          {[s.return15Pct,s.return30Pct,s.return60Pct].map((v,i)=>
            <TableCell className={v===null || !v ? undefined : v>0?'text-up':'text-down'} key={i}>{num(v,4,'%')}</TableCell>)}
        </TableRow>)}
      </ScrollTable>
    </section>}
  </>;
}

export default function PerformancePage() {
  const [params,setParams] = useSearchParams();
  const symbol = params.get('symbol') ?? '';
  const limit = params.get('limit') ?? '80';
  const [size,setSize] = useState(limit);
  const {loading,error,data,refresh} = useResearch<Summary>('analytics?'+new URLSearchParams({symbol,limit}));
  return <PageShell title={t('绩效分析')} maxWidth={1380}>
    <div className="flex min-w-0 flex-col gap-4">
      <PageHeader title={t('绩效分析')} subtitle={data ? time(data.asOf,true)+' · '+t('按最近事件选取决策，统计窗口最多 100 条决策。') : undefined}
        onRefresh={refresh} refreshing={loading}
        actions={<Button asChild><Link to="/fund">{t('离线基准')}</Link></Button>}
        filters={<SymbolFilter symbol={symbol} onFilter={s=>setParams({symbol:s,limit:size})}>
          <SelectInput aria-label={t('决策数量')} value={size} className={control} onChange={e=>setSize(e.target.value)}>
            {[20,50,80,100].map(v=><option key={v} value={v}>{t('最近 {n} 条',{n:v})}</option>)}
          </SelectInput>
        </SymbolFilter>}/>
      {error}
      {data?.fillsPending && <Alert severity="warning">{t('此盘有待补录成交，暂不统计成交均价和滑点。')}</Alert>}
      {data?.truncated && <p className={hint}>{t('还有更早的记录未计入，结果仅代表当前窗口。')}</p>}
      {data?.decisions ? <Comparisons data={data}/> :
        <PanelState className={panel} loading={loading}>{t('当前范围暂无可统计的决策')}</PanelState>}
    </div>
  </PageShell>;
}
