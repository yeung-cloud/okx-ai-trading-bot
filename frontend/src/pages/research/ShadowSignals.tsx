import { useRef, useState } from 'react';
import { Link } from 'react-router-dom';
import { PanelState } from '../../components/PanelState';
import { Alert } from '../../components/ui/alert';
import { Button } from '../../components/ui/button';
import { t } from '../../i18n';
import { cn } from '../../lib/cn';
import { aiBadge, aiStatus, availableComparison, modelSource, noLater, type ShadowRow, type ShadowView } from '../../lib/shadow';
import { asset, hint, link, num, panel, Stats, time } from './shared';
import { Badge, Card, Delta, Grid, name, Pages } from './ShadowShared';
import { OrderFlow } from './ShadowMarkets';
import { Costs, Probabilities } from './ShadowForecast';

export function shadowLink(row:ShadowRow) {
  return '/shadow?'+new URLSearchParams({decisionId:row.decisionId,event:String(row.eventId)});
}
const filters = {'全部':(_r:ShadowRow)=>true,'被拒信号':(r:ShadowRow)=>r.stage==='REJECTED',
  'AI 异议':(r:ShadowRow,asOf:string)=>aiStatus(r,asOf)==='VALID' &&
    ((r.programSide==='LONG' && r.ai?.direction==='SHORT') || (r.programSide==='SHORT' && r.ai?.direction==='LONG')),
  '持仓复判':(r:ShadowRow)=>r.stage==='HOLD_REVIEW'};

function Windows({row,asOf}:{row:ShadowRow;asOf:string}) {
  return <Card title={row.stage==='REJECTED'?'被拒信号反事实':'固定窗口对照'}
    note={t('按 1 单位本金比较。行情变化为毛变化，其余为净结果，单位 bps。只有已到期且数据可用的窗口才显示结果。')}>
    <Grid headers={['窗口','状态','可用时间','行情变化','做多','做空','无持仓','程序','数学','AI']}
      rows={[15,30,60].map(minutes=>{
        const c=row.comparisons.find(item=>item.minutes===minutes);
        const valid=c && availableComparison(c,asOf,row.asOf);
        return [minutes+' min',<Badge code={c?.status ?? 'MISSING'}/>,time(c?.availableAt),
          ...[c?.moveBps,c?.longBps,c?.shortBps,c?.flatBps,c?.programBps,
            modelSource(row,asOf)==='ONLINE'?c?.mathBps:null,aiStatus(row,asOf)==='VALID'?c?.aiBps:null]
            .map(v=><Delta v={valid?v:null}/>)];
      })}/>
    {row.stage==='REJECTED' && <p className={cn(hint,'mt-3')}>{t('按拒绝当时的参考价检验机会，不计入真实成交与已结算盈亏。')}</p>}
  </Card>;
}

function Detail({row,asOf}:{row:ShadowRow;asOf:string}) {
  const {ai,forecast:f,edge:e} = row;
  const future = f?.trainedThrough!=null && noLater(row.asOf,f.trainedThrough);
  const source = modelSource(row,asOf);
  const status = aiStatus(row,asOf);
  const opinion = ai && status==='VALID';
  const replay = '/replay?'+new URLSearchParams({decisionId:row.decisionId});
  return <div className="min-w-0 space-y-4">
    <Card title={row.symbol+' · #'+row.eventId}
      action={<div className="flex flex-wrap gap-2">
        <Button asChild><Link to={shadowLink(row)}>{t('仅看此决策')}</Link></Button>
        <Button asChild><Link to={replay}>{t('交易复盘')}</Link></Button>
      </div>}>
      <div className="mb-3 flex flex-wrap items-center gap-2">
        <Badge code={row.stage}/><Badge code={row.regime}/>
        <Badge code={source}/><span className={cn(hint,'break-all')}>{row.decisionId} · {row.version}</span>
      </div>
      <Stats rows={[
        ['参考价',num(row.reference,12)],['程序方向',<Badge code={row.programSide}/>],
        ['数学方向',<Badge code={source==='UNAVAILABLE'?'UNAVAILABLE':e?.direction}/>],['AI 方向',<Badge code={opinion?ai.direction:null}/>],
      ]}/>
      <p className={cn(hint,'mt-3')}>{t('信号时点')} {time(row.asOf,true)} · {t('研究生成')} {time(row.generatedAt,true)}</p>
      <p className={hint}>{t('仅计入信号后 60 秒内生成的有效意见与预测。资金费按信号时可见的下次结算费率估算。')}</p>
      <div className="mt-3 rounded-xl bg-sunken p-3 text-[13px] leading-5">
        <div className="flex flex-wrap items-center gap-2">
          <strong>{t('AI 独立意见')}</strong><Badge code={status}/>
          {opinion && <Badge code={ai.stance}/>}
          {ai && noLater(ai.generatedAt,asOf) && <span className={hint}>{time(ai.generatedAt,true)}</span>}
        </div>
        <p className="mt-2 break-words">{opinion && ai.reason || t('没有可核对的意见。缺失或迟到的意见不视为同意。')}</p>
      </div>
    </Card>
    {row.flow?.quality.fundingAssumption==='MODELED_ZERO_FUNDING' &&
      <Alert severity="warning">{t('无可用费率，本次按零资金费假设。')}</Alert>}
    {source==='RETROSPECTIVE' && <Alert severity="warning">{t('此预测为事后研究，未计入在线数学结果。')}</Alert>}
    {future?<Alert severity="warning">{t('训练截止未早于信号，已隐藏该预测与净期望。')}</Alert>:
      source==='UNAVAILABLE'?<Alert>{t('缺少当时有效的数学预测。')}</Alert>:<>
      {f?<Probabilities f={f}/>:<Alert>{t('缺少条件概率观测。')}</Alert>}
      {e?<Costs edge={e}/>:<Alert>{t('缺少成交模拟所需数据。')}</Alert>}
    </>}
    <Windows row={row} asOf={asOf}/>
    <Card title="信号时的订单流">
      {row.flow?<OrderFlow flow={row.flow}/>:<p className={hint}>{t('未保存当时的订单流，不用当前行情替代。')}</p>}
    </Card>
  </div>;
}

export function Signals({data,decisionId,eventId}:{data:ShadowView;decisionId:string;eventId:string}) {
  const [filter,setFilter] = useState<keyof typeof filters>('全部');
  const [selected,setSelected] = useState(eventId);
  const detail = useRef<HTMLDivElement>(null);
  const rows = data.rows.filter(r=>(!decisionId || decisionId===r.decisionId) && filters[filter](r,data.asOf));
  const focus = selected?rows.find(r=>String(r.eventId)===selected):rows[0];
  function choose(eventId:number) {
    setSelected(String(eventId));
    requestAnimationFrame(()=>detail.current?.scrollIntoView({block:'start'}));
  }
  if (!data.rows.length) return <PanelState className={panel}>{t('当前范围暂无影子信号。')}</PanelState>;
  return <>
    <Card title="信号记录" note={t('选择一条信号，查看当时的预测、成本与事后验证。所有方向均为研究对照。')}
      action={<div className="flex flex-wrap gap-1">{(Object.keys(filters) as (keyof typeof filters)[]).map(k=>
        <Button key={k} variant={k===filter?'primary':'quiet'} aria-pressed={k===filter}
          onClick={()=>{setFilter(k);setSelected('');}}>{t(k)}</Button>)}</div>}>
      {!rows.length?<PanelState>{t('当前范围暂无影子信号。')}</PanelState>:
        <Pages key={filter} items={rows} size={6}>{page=>
          <Grid headers={['合约','信号时点','阶段','行情','程序','数学来源','数学','AI 意见','多头净期望','空头净期望','订单流']}
            rows={page.map(r=>{
              const source=modelSource(r,data.asOf);
              const edge=source==='UNAVAILABLE'?null:r.edge;
              return [
                <button type="button" aria-pressed={r.eventId===focus?.eventId} className={cn(link,'min-h-7',r.eventId===focus?.eventId && 'font-bold')}
                  onClick={()=>choose(r.eventId)}>{asset(r.symbol)} · #{r.eventId}</button>,
                time(r.asOf),name(r.stage),name(r.regime),<Badge code={r.programSide}/>,<Badge code={source}/>,
                <Badge code={edge?.direction}/>,<Badge code={aiBadge(r,data.asOf)}/>,
                <Delta unit v={edge?.longSide?.netEvBps}/>,<Delta unit v={edge?.shortSide?.netEvBps}/>,
                <Badge code={r.flow?.status ?? 'MISSING'}/>,
              ];
            })}/>}
        </Pages>}
    </Card>
    <div ref={detail} className="min-w-0 scroll-mt-28">
      {focus ? <Detail key={focus.eventId} row={focus} asOf={data.asOf}/>: selected && <Alert>{t('当前窗口没有指定事件，请从信号记录中选择。')}</Alert>}
    </div>
  </>;
}
