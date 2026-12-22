import { Link } from 'react-router-dom';
import { t } from '../../i18n';
import { cn } from '../../lib/cn';
import { briefValue, type Entry, type Replay } from '../../lib/research';
import { Analyst } from './Analyst';
import { heading, hint, label, link, num, panel, Tag, time } from './shared';

const facts:Record<string,string> = {
  runMode:'运行模式', decision:'判定', runId:'运行编号', agentVersion:'Agent 版本', rule:'风控版本', day:'风控日',
  equity:'账户权益', riskBase:'风险基数', singleRate:'单笔风险比例', singleBudget:'单笔风险预算', dailyRate:'日损比例',
  dailyBudget:'当日预算', committed:'已占用风险', estimatedLoss:'预计风险', price:'参考价', orderPrice:'委托价',
  stop:'止损价', target:'止盈价', size:'合约张数', notional:'名义敞口', contractValue:'合约面值',
  minSize:'最小张数', lotSize:'张数步长', quoteAt:'报价时间', leverage:'杠杆', marginMode:'保证金模式',
  expectedPrice:'预期价', adverseBps:'不利滑点 (bps)', level:'订单类型', side:'买卖方向', fee:'手续费',
  feeCurrency:'费用币种', funding:'资金费用', netPnl:'净盈亏', latencyMs:'延迟 (ms)', executedAt:'成交时间',
  exchangeOrderId:'交易所订单号', exchangeTradeId:'成交编号', pendingId:'待确认编号', entryId:'开仓编号',
  tradeId:'交易编号', pnlR:'浮动盈亏 R', regime:'行情状态', longScore:'多方评分', shortScore:'空方评分',
  score:'候选评分', preferred:'评分偏向（对照）', action:'操作', signalType:'信号类型', at:'观测时间', candidateAt:'候选生成时间',
};
function values(data:Record<string,unknown>) {
  return Object.keys(facts).filter(k=>Object.prototype.hasOwnProperty.call(data,k)).map(k=>{
    const raw = data[k];
    const value = typeof raw === 'number' ? num(raw,12) : typeof raw==='string' && (k.endsWith('At')||k==='at')
      ? time(raw,true) : briefValue(raw);
    return <div key={k} className="min-w-0">
      <dt className="text-[12px] leading-5 text-muted">{t(facts[k])}</dt>
      <dd className="break-all font-medium tabular-nums">{value}</dd>
    </div>;
  });
}

function Step({entry,open}: {entry:Entry;open:boolean}) {
  const list = values(entry.facts ?? {});
  const signal = values(entry.facts?.signal ?? {});
  const steps = Array.isArray(entry.facts?.steps) ? entry.facts.steps : [];
  return <details open={open} className="border-t border-line py-3 text-[13px] leading-5">
    <summary className="cursor-pointer">
      <span className="mr-3 tabular-nums text-muted">{time(entry.at)}</span>
      <Tag code={entry.stage}/><span className="ml-2">{label(entry.direction)} · {num(entry.price,12)}</span>
      {entry.reason && <span className="ml-2 break-words text-muted">{entry.reason}</span>}
    </summary>
    <p className={cn(hint,'my-2 break-words')}>#{entry.id} · {entry.version}
      {entry.agentId && ' · Agent '+entry.agentId}
      {entry.scanId && <> · <Link className={link} to={'/radar?'+new URLSearchParams({scanId:entry.scanId,symbol:entry.symbol||''})}>{t('同轮市场快照')}</Link></>}
    </p>
    {list.length>0 && <dl className="my-3 grid grid-cols-2 gap-3 md:grid-cols-3 xl:grid-cols-4">{list}</dl>}
    {signal.length>0 && <dl className="my-3 grid grid-cols-2 gap-3 rounded-2xl bg-sunken p-3 md:grid-cols-3 xl:grid-cols-4">{signal}</dl>}
    {steps.map((s,i)=>s && typeof s==='object' && <div key={i} className="break-words text-muted">
      {briefValue(s.stage)} · {briefValue(s.status)} · {num(s.latencyMs,0,' ms')}
    </div>)}
  </details>;
}

export function Timeline({data,focus}: {data:Replay;focus?:number}) {
  const {events,reports} = data;
  const studied = events.filter(e=>reports[e.id]);
  const linked = studied.find(e=>e.id===focus) ?? studied[0];
  return <>
    <section className={panel}>
      <h2 className={cn(heading,'mb-3')}>{t('决策时间线')} <span className="text-muted">{events.length}</span></h2>
      {events.map(e=><Step key={e.id} entry={e} open={e.id===focus || e.stage==='AUTHORIZED' || events.length===1}/>)}
    </section>
    {linked ? <>
      {focus && focus!==linked.id ? <p className={hint}>{t('所选事件 #{id} 暂无报告，下面展示同一决策的其他事件。',{id:focus})}</p> : null}
      <nav aria-label={t('报告来源')} className="flex flex-wrap gap-3 text-[13px]">{studied.map(e=>
        <Link key={e.id} aria-current={linked.id===e.id?'true':undefined} className={cn(link,linked.id===e.id && 'font-bold')}
          to={'/decisions?'+new URLSearchParams({decisionId:e.decisionId,event:String(e.id)})}>
          {t('报告')} #{e.id} · {label(e.stage)}
        </Link>)}</nav>
      <Analyst report={reports[linked.id]}/>
    </> : <p className={cn(panel,hint)}>{t('本次决策暂无研究报告。缺失意见不代表 AI 同意。')}</p>}
  </>;
}
