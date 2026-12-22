import { useState } from 'react';
import { Link, useSearchParams } from 'react-router-dom';
import { PageHeader, PageShell } from '../../components/PageShell';
import { PanelState } from '../../components/PanelState';
import { Alert } from '../../components/ui/alert';
import { Button } from '../../components/ui/button';
import { SelectInput } from '../../components/ui/field';
import { TableCell, TableRow } from '../../components/ui/table';
import { t } from '../../i18n';
import { cn } from '../../lib/cn';
import type { Page, Replay } from '../../lib/research';
import { Timeline } from './Timeline';
import { asset, control, Executions, hint, label, link, num, panel, ScrollTable, SymbolFilter, Tag, time, useResearch } from './shared';

const stages = ['REJECTED','PREPARED','AUTHORIZED','LEVERAGE','ACK','UNKNOWN','EXCHANGE_REJECTED',
  'PENDING','PASSED','PAPER','PAPER_ENTRY','PAPER_EXIT','OPEN','POSITION_OPEN','FILL','HOLD_REVIEW','EXIT','CLOSED'];

function Journal({params}: {params:URLSearchParams}) {
  const [,setParams] = useSearchParams();
  const symbol = params.get('symbol') ?? '';
  const stage = params.get('stage') ?? '';
  const [filter,setFilter] = useState(stage);
  const cursor = params.get('before') || '';
  const query = new URLSearchParams({limit:'30'});
  if (symbol) query.set('symbol',symbol);
  if (stage) query.set('stage',stage);
  if (cursor) query.set('before',cursor);
  const {data,error,loading,refresh} = useResearch<Page>('decisions?'+query);
  function apply(value:string) {
    setParams({...value?{symbol:value}:{},...filter?{stage:filter}:{}});
  }
  const next = new URLSearchParams(params);
  if (data?.before) next.set('before',String(data.before));
  const first = new URLSearchParams(params);
  first.delete('before');
  return <>
    <PageHeader title={t('决策中心')} subtitle={t('按交易环境与账户查询程序决策。开仓、拒绝、持仓复判和成交均可追溯。')}
      onRefresh={refresh} refreshing={loading}
      filters={<SymbolFilter symbol={symbol} onFilter={apply}>
        <SelectInput aria-label={t('事件阶段')} className={control} value={filter} onChange={e=>setFilter(e.target.value)}>
          <option value="">{t('全部阶段')}</option>
          {stages.map(k=><option key={k} value={k}>{label(k)}</option>)}
        </SelectInput>
      </SymbolFilter>} />
    {error}
    {!data?.events?.length ? <PanelState className={panel} loading={loading}>{t('当前范围暂无决策记录')}</PanelState> :
      <section className={panel}>
        <ScrollTable headers={['时间','合约','阶段','方向','参考价','AI 意见','原因','规则版本','交易复盘']}>
          {data.events.map(e=>{
            const report = data.reports[e.id];
            const next = new URLSearchParams(params);
            next.set('decisionId',e.decisionId);
            next.set('event',String(e.id));
            return <TableRow key={e.id}>
              <TableCell>{time(e.at,true)}</TableCell>
              <TableCell><Link className={link} to={'?'+next}>{e.symbol?asset(e.symbol):'#'+e.id}</Link></TableCell>
              <TableCell><Tag code={e.stage}/></TableCell>
              <TableCell>{label(e.direction)}</TableCell><TableCell>{num(e.price,12)}</TableCell>
              <TableCell>{report?.ai.status==='VALID'?<Tag code={report.ai.dissent?'DISSENT':report.ai.direction}/>:label(report?.ai.status)}</TableCell>
              <TableCell className="max-w-[240px] whitespace-normal break-words">{e.reason || '—'}</TableCell>
              <TableCell>{e.version}</TableCell>
              <TableCell><Link className={link} to={'/replay?decisionId='+encodeURIComponent(e.decisionId)}>{t('复盘')}</Link></TableCell>
            </TableRow>;
          })}
        </ScrollTable>
      </section>}
    <div className="flex flex-wrap items-center justify-end gap-2">
      {cursor && <Button onClick={()=>setParams(first)}>{t('回到最新')}</Button>}
      {data?.before && <Button onClick={()=>setParams(next)}>{t('更早记录')}</Button>}
    </div>
  </>;
}

function Detail({id,params}: {id:string;params:URLSearchParams}) {
  const {data,loading,error,refresh} = useResearch<Replay>('replay?decisionId='+encodeURIComponent(id));
  const list = new URLSearchParams(params);
  const focus = Number(params.get('event'));
  list.delete('event');
  list.delete('decisionId');
  const current = data?.events.find(e=>e.id===focus) ?? data?.events[0];
  return <>
    <PageHeader title={current?.symbol ?? t('决策详情')} status={current && <Tag code={current.stage}/>}
      subtitle={<span className={cn(hint,'break-all')}>{id} · {time(current?.at,true)}</span>}
      onRefresh={refresh} refreshing={loading} actions={<>
        <Button asChild><Link to={'/decisions?'+list}>{t('决策中心')}</Link></Button>
        <Button asChild variant="primary"><Link to={'/replay?decisionId='+encodeURIComponent(id)}>{t('交易复盘')}</Link></Button>
      </>}/>
    {error}
    {data?.fillsPending && <Alert severity="warning">{t('此盘有待补录成交，暂不统计成交均价和滑点。')}</Alert>}
    {data?.truncated && <Alert severity="warning">{t('记录超出统计上限，仅展示部分事件。')}</Alert>}
    {!data?.events.length ? <PanelState className={panel} loading={loading}>{t('当前范围暂无决策记录')}</PanelState> :
      <><Timeline data={data} focus={focus}/>{data.executions.length>0 && <Executions rows={data.executions}/>}</>}
  </>;
}

export default function DecisionsPage() {
  const [params] = useSearchParams();
  const id = params.get('decisionId');
  return <PageShell title={t('决策中心')} maxWidth={1380}>
    <div className="flex min-w-0 flex-col gap-4">
      {id?<Detail id={id} params={params}/>:<Journal params={params} key={params.toString()}/>}
    </div>
  </PageShell>;
}
