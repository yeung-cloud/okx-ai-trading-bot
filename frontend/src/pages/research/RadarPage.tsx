import { useMemo, useRef, useState } from 'react';
import { Link, useSearchParams } from 'react-router-dom';
import { ArrowDownRight, ArrowUpRight } from 'lucide-react';
import { PageHeader, PageShell } from '../../components/PageShell';
import { PanelState } from '../../components/PanelState';
import { Button } from '../../components/ui/button';
import { Input, SelectInput } from '../../components/ui/field';
import { TableCell, TableRow } from '../../components/ui/table';
import { t } from '../../i18n';
import { cn } from '../../lib/cn';
import { briefValue, metricValue, type Radar, type Signal } from '../../lib/research';
import { DepthMap } from './Charts';
import { asset, control, fields, heading, hint, label, link, num, panel, ScrollTable, Stats, Tag, time, useResearch } from './shared';

const filters: Record<string,(row:Signal)=>boolean> = {
  '全部':()=>true, '候选':r=>r.stage==='CANDIDATE', '有异动':r=>r.alerts.length>0,
  '轮候':r=>r.stage==='ROTATING', '已拒绝':r=>['REJECTED','DENIED'].includes(r.stage),
  '数据不全':r=>['TIMEOUT','DEEP_FAILED'].includes(r.stage) || Object.values(r.metrics).some(m=>m.status!=='OK'),
};
const metrics = Object.keys(fields).slice(0,Object.keys(fields).indexOf('fundingLast')+1);
const pageSize = 15;

function Observation({row}: {row: Signal}) {
  const {direction,score} = row;
  return <section className={panel}>
    <div className="flex flex-wrap items-center justify-between gap-3">
      <div className="flex flex-wrap items-center gap-2"><h2 className={heading}>{row.symbol}</h2>
        <Tag code={row.stage}/><Tag code={direction.regime}/></div>
      <Link className={cn(link,'flex items-center gap-1 text-[13px]')} to={'/decisions?symbol='+encodeURIComponent(row.symbol)}>
        {t('查看决策记录')}<ArrowUpRight size={15}/>
      </Link>
    </div>
    <p className={cn(hint,'mt-1 break-all')}>{t('异动分组')} · {row.alertId}</p>
    <div className="my-4 flex flex-wrap gap-2">{row.alerts.length
      ? row.alerts.map(code=><Tag key={code} code={code}/>) : <span className={hint}>{t('本轮未触发异动')}</span>}</div>
    <div className="grid grid-cols-2 gap-x-4 gap-y-3 rounded-2xl bg-sunken p-4 text-[14px] sm:grid-cols-4">
      {[
        ['程序方向',label(direction.programSide)],['多方 / 空方评分',num(direction.longScore,2)+' / '+num(direction.shortScore,2)],
        ['评分偏向（对照）',label(direction.preferredSide)],['V2 排序分',num(score?.rankingScore,2)],
        ['BTC / ETH 背景',label(row.btc)+' / '+label(row.eth)],['结构',label(row.structure)],
        ['操作',label(row.action)],['排名',num(row.rank)],
      ].map(([k,v])=><div key={k}><div className={hint}>{t(k)}</div><div className="mt-1 break-words font-medium">{v}</div></div>)}
    </div>
    {row.reasons.length>0 && <p className="mt-3 break-words text-[13px]">{t('判定依据')} · {row.reasons.map(label).join(' · ')}</p>}
    {row.rejection && <p className={cn(hint,'mt-1 break-words')}>{row.rejection.filterName} · {t('实际值 / 阈值')} {briefValue(row.rejection.actualValue)} / {briefValue(row.rejection.threshold)}</p>}
    {score && <details className={cn(hint,'mt-3')}><summary className="cursor-pointer text-accent-ink">{t('查看评分分项')}</summary>
      {Object.entries({...score.dimensionScores,...direction.factors}).map(([name,v])=><div key={name}>{name} · {num(v,4)}</div>)}
      {score.missingDimensions.length>0 && <div>{t('缺失')} · {score.missingDimensions.join(' · ')}</div>}
    </details>}
    <h3 className="mb-2 mt-5 text-[15px] font-medium">{t('观测明细')}</h3>
    <ScrollTable headers={['字段','观测值','状态','观测时间','可用时间','来源']}>
      {metrics.map(field=>{
        const m = row.metrics[field];
        return <TableRow key={field}>
          <TableCell>{label(field)}</TableCell><TableCell>{num(metricValue(m),field==='price'?12:6,m?.unit?' '+m.unit:'')}</TableCell>
          <TableCell><Tag code={m?.status ?? 'MISSING'} /></TableCell><TableCell>{time(m?.observedAt,true)}</TableCell>
          <TableCell>{time(m?.availableAt,true)}</TableCell><TableCell>{m?.source ?? '—'}</TableCell>
        </TableRow>;
      })}
    </ScrollTable>
    <p className={cn(hint,'mt-3')}>{t('大单按 60 秒内至少 20 笔成交的均值识别，最大单笔达到均值 10 倍才标记。公开成交无法识别钱包持有人。')}</p>
  </section>;
}

export default function RadarPage() {
  const [params,setParams] = useSearchParams();
  const scanId = params.get('scanId') || '';
  const [search,setSearch] = useState('');
  const [filter,setFilter] = useState('全部');
  const [selected,setSelected] = useState(params.get('symbol') || '');
  const detail = useRef<HTMLDivElement>(null);
  const [page,setPage] = useState(0);
  const {data,loading,error,refresh} = useResearch<Radar>(scanId?'radar?scanId='+encodeURIComponent(scanId):'radar',scanId?0:30000);
  const frame = data?.frame;
  const rows = frame?.signals;
  const shown = useMemo(()=>rows?.filter(r=>filters[filter](r) && r.symbol.includes(search.trim().toUpperCase())) ?? [],[rows,filter,search]);
  const last = Math.max(0,Math.ceil(shown.length/pageSize)-1);
  const position = Math.min(page,last);
  const chosen = shown.find(r=>r.symbol===selected) ?? shown[position*pageSize];
  const stale = frame && !scanId && Date.now()-Date.parse(frame.at)>10*60000;
  function choose(symbol:string) {
    setSelected(symbol);
    const index = shown.findIndex(r=>r.symbol===symbol);
    if (index>=0) setPage(Math.floor(index/pageSize));
    requestAnimationFrame(()=>detail.current?.scrollIntoView({block:'start'}));
  }
  return <PageShell title={t('市场雷达')} maxWidth={1480}>
    <div className="flex min-w-0 flex-col gap-4">
      <PageHeader title={t('市场雷达')} subtitle={t('OKX · USDT 永续合约。每轮合并同一合约的量价、流动性和大单异动。')}
        status={frame && <Tag code={stale?'STALE':frame.status}/>} onRefresh={refresh} refreshing={loading}
        filters={<><SelectInput aria-label={t('扫描批次')} value={scanId} className={control} onChange={e=>{
          setParams(e.target.value?{scanId:e.target.value}:{}); setPage(0);
        }}>
          <option value="">{t('最新扫描 · 每 30 秒刷新')}</option>
          {scanId && !data?.history.some(h=>h.scanId===scanId) && <option value={scanId}>{scanId}</option>}
          {data?.history.map(h=><option key={h.scanId} value={h.scanId}>{time(h.at,true)} · {label(h.status)}</option>)}
        </SelectInput>
        {frame && <span className={cn(hint,'break-all')}>{time(frame.at,true)} · {frame.version} · {frame.scanId}</span>}</>} />
      {error}
      {!frame || !rows ? <PanelState className={panel} loading={loading}>{t('暂无扫描快照。完成一轮行情扫描后会在这里显示。')}</PanelState> : <>
        <Stats rows={[['覆盖合约',rows.length],['通过初筛',rows.filter(r=>!['MISSING','REJECTED','MARKET_ONLY','TIMEOUT'].includes(r.stage)).length],
          ['有异动',rows.filter(filters['有异动']).length],['候选',rows.filter(filters['候选']).length]]}/>
        <div className="grid min-w-0 gap-4 xl:grid-cols-[minmax(0,1fr)_340px]">
          <section className={panel}>
            <div className="mb-4 flex flex-wrap items-center justify-between gap-2">
              <h2 className={heading}>{t('扫描结果')} <span className="text-muted">{shown.length}</span></h2>
              <Input className={cn(control,'w-[160px]')} type="search" aria-label={t('搜索合约')} placeholder={t('搜索合约')}
                value={search} onChange={e=>{setSearch(e.target.value);setPage(0);setSelected('');}}/>
            </div>
            <div className="mb-3 flex flex-wrap gap-1.5">
              {Object.keys(filters).map(k=><Button key={k} variant={filter===k?'primary':'quiet'} aria-pressed={filter===k}
                onClick={()=>{setFilter(k);setPage(0);setSelected('');}}>{t(k)}</Button>)}
            </div>
            {!shown.length ? <PanelState>{t('没有符合条件的合约')}</PanelState> :
              <ScrollTable headers={['合约','阶段','最新价','5 分钟涨跌','价差 (bps)','异动']}>
                {shown.slice(position*pageSize,(position+1)*pageSize).map(r=>
                  <TableRow key={r.symbol} className={chosen?.symbol===r.symbol?'bg-accent-soft':undefined}>
                    <TableCell><button className="inline-flex min-h-7 items-center gap-1.5 pl-1 font-semibold text-accent-ink hover:underline"
                      onClick={()=>choose(r.symbol)}>{asset(r.symbol)}<ArrowDownRight size={13}/></button></TableCell>
                    <TableCell><Tag code={r.stage}/></TableCell><TableCell>{num(metricValue(r.metrics.price),12)}</TableCell>
                    <TableCell>{num(metricValue(r.metrics.move5m),3,'%')}</TableCell><TableCell>{num(metricValue(r.metrics.spread),2)}</TableCell>
                    <TableCell>{r.alerts.length ? label(r.alerts[0])+(r.alerts.length>1?' +'+(r.alerts.length-1):'') : '—'}</TableCell>
                  </TableRow>)}
              </ScrollTable>}
            {last>0 && <div className="mt-4 flex items-center justify-end gap-2">
              <Button disabled={position===0} onClick={()=>{setPage(position-1);setSelected('');}}>{t('上一页')}</Button>
              <span className={hint}>{position+1} / {last+1}</span>
              <Button disabled={position===last} onClick={()=>{setPage(position+1);setSelected('');}}>{t('下一页')}</Button>
            </div>}
          </section>
          <aside className={cn(panel,'self-start')}>
            <h2 className={heading}>{t('盘口流动性')}</h2>
            <DepthMap rows={shown} selected={chosen?.symbol} onPick={choose}/>
          </aside>
        </div>
        <div ref={detail} className="scroll-mt-28">{chosen && <Observation row={chosen}/>}</div>
      </>}
    </div>
  </PageShell>;
}
