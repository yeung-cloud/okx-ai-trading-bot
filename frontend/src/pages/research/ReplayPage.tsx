import { useMemo, useState } from 'react';
import { Link, useSearchParams } from 'react-router-dom';
import { MarketChart } from '../../components/MarketChart';
import { PageHeader, PageShell } from '../../components/PageShell';
import { PanelState } from '../../components/PanelState';
import { Alert } from '../../components/ui/alert';
import { Button } from '../../components/ui/button';
import { SelectInput } from '../../components/ui/field';
import { t, useLanguage } from '../../i18n';
import { cn } from '../../lib/cn';
import { chartData, type Page, type Replay } from '../../lib/research';
import { asset, control, Executions, heading, hint, label, num, panel, Stats, Tag, time, useResearch } from './shared';
import { Timeline } from './Timeline';
import { ReplayLatency } from './LatencyTimeline';

function Plot({data,locked,setLocked}: {data:Replay;locked:boolean;setLocked:(locked:boolean)=>void}) {
  const language = useLanguage();
  const {bars,lines,markers} = useMemo(()=>{
    const chart = chartData(data,locked);
    return {
      bars:chart.bars,
      lines:chart.lines.map(v=>({...v,label:t(v.label)})),
      markers:chart.markers.map(m=>({
        at:m.at,side:m.side,color:m.side==='signal'?'#a78252':m.side==='buy'?'#258760':'#cd594f',
        text:(m.side==='signal'?t('信号'):label(m.side))+' '+num(m.price,12),
      })),
    };
  },[data,locked,language]);
  const sample = data.sample;
  const missing = bars.some((bar,i)=>i && bar.ts-bars[i-1].ts!==60000);
  const anchor = sample?.at ?? data.events[0]?.at;
  function outcome(minutes:number, change:number|null) {
    if (change == null || !anchor) return '—';
    const minute = Math.floor(Date.parse(anchor)/60000) + minutes;
    return <>{num(change,4,'%')}<span className={cn(hint,'mt-1 block font-normal tracking-normal')}>
      {time(new Date(minute*60000).toISOString())}</span></>;
  }
  return <>
    <section className={panel}>
      <div className="mb-3 flex flex-wrap items-center justify-between gap-2">
        <div className="flex flex-wrap items-center gap-2">
          <h2 className={heading}>{sample?.symbol ?? data.events[0]?.symbol} · 1m</h2>
          {sample && <>{!locked && <Tag code={sample.stage}/>}<Tag code={sample.side}/>
            {locked && <span className={hint}>{t('信号参考价')} {num(sample.reference,12)}</span>}</>}
        </div>
        <div className="flex gap-1">
          <Button variant={!locked?'primary':'quiet'} aria-pressed={!locked} onClick={()=>setLocked(false)}>{t('含事后行情')}</Button>
          <Button variant={locked?'primary':'quiet'} aria-pressed={locked} onClick={()=>setLocked(true)}>{t('仅当时可见')}</Button>
        </div>
      </div>
      <p className={cn(hint,'mb-3')}>{time(anchor,true)} · {t('共 {n} 根已收盘 K 线',{n:bars.length})} · {locked?
        t('仅显示当时已收到的收盘数据和信号，隐藏后续事件、研究意见与盈亏。'):t('最多展示信号前 90 分钟和后 60 分钟。仅在成交时间对应的 K 线上标记成交。')}</p>
      {missing && <Alert severity="warning" className="mb-3">{t('行情存在缺口，缺失时段没有补价。')}</Alert>}
      <MarketChart key={String(locked)} interval="1m" bars={bars} markers={markers} lines={lines}/>
    </section>
    {sample && !locked && <>
      <Stats rows={[['参考价',num(sample.reference,12)],['15 min',outcome(15,sample.return15Pct)],
        ['30 min',outcome(30,sample.return30Pct)],['60 min',outcome(60,sample.return60Pct)]]}/>
      <p className={hint}>{t('按程序方向计算信号至到期前最近整分收盘的价格变化。未到期、成交量为零或到期时未收到连续行情均显示横线。')}</p>
    </>}
  </>;
}

export default function ReplayPage() {
  const [params,setParams] = useSearchParams();
  const [locked,setLocked] = useState(false);
  const recent = useResearch<Page>('decisions?limit=100');
  const items = recent.data?.events ?? [];
  const options = items.filter((e,i)=>items.findIndex(other=>other.decisionId===e.decisionId)===i);
  const id = params.get('decisionId') || options[0]?.decisionId;
  const {data,error,loading,refresh} = useResearch<Replay>(id?'replay?decisionId='+encodeURIComponent(id):null);
  return <PageShell title={t('交易复盘')} maxWidth={1380}>
    <div className="flex min-w-0 flex-col gap-4">
      <PageHeader title={t('交易复盘')} subtitle={<span className="break-all">{id}</span>}
        onRefresh={()=>{recent.refresh();refresh();}} refreshing={recent.loading||loading}
        actions={<Button asChild><Link to={id?'/decisions?decisionId='+encodeURIComponent(id):'/decisions'}>{t('决策中心')}</Link></Button>}
        filters={id && <SelectInput className={control} value={id} aria-label={t('选择决策')}
          onChange={e=>setParams({decisionId:e.target.value})}>
          {!options.some(v=>v.decisionId===id) && <option value={id}>{id}</option>}
          {options.map(row=><option key={row.decisionId} value={row.decisionId}>
            {asset(row.symbol)} · {locked ? row.decisionId : time(row.at)+' · '+label(row.stage)+' · #'+row.id}
          </option>)}
        </SelectInput>}/>
      {recent.error}{error}
      {!locked && data?.fillsPending && <Alert severity="warning">{t('此盘有待补录成交，暂不统计成交均价和滑点。')}</Alert>}
      {!locked && data?.truncated && <Alert severity="warning">{t('记录超出统计上限，仅展示部分事件。')}</Alert>}
      {!data?.events.length ? <PanelState className={panel} loading={loading||recent.loading}>{t('当前范围暂无决策记录')}</PanelState> :
        <><Plot key={id} data={data} locked={locked} setLocked={setLocked}/>
          {!locked && <><Executions rows={data.executions}/>
            {id && <ReplayLatency key={id} decisionId={id} fillsPending={data.fillsPending}/>}
            <Timeline data={data}/></>}</>}
    </div>
  </PageShell>;
}
