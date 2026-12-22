import { useState, type ReactNode } from 'react';
import { Button } from '../../components/ui/button';
import { TableCell, TableRow } from '../../components/ui/table';
import { t } from '../../i18n';
import { cn } from '../../lib/cn';
import { probability } from '../../lib/shadow';
import { heading, hint, label, num, panel, ScrollTable } from './shared';

const names: Record<string,string> = {
  ACTIVE:'研究中',DEGRADED:'数据受限',WARMING_UP:'预热中',WARMUP:'预热中',FLAT:'无持仓',
  ONLINE:'在线研究',RETROSPECTIVE:'事后研究',NOT_SUBSCRIBED:'轮候',AVAILABLE:'已到期',
  DISCONNECTED:'已断开',CONNECT_FAILED:'连接失败',SUBSCRIPTION_FAILED:'订阅失败',SEND_FAILED:'发送失败',
  CONNECT_TIMEOUT:'连接超时',HEARTBEAT_TIMEOUT:'心跳超时',ACK_TIMEOUT:'订阅确认超时',
  INVALID_SNAPSHOT:'无效快照',INVALID_TIME:'时间无效',
  ZERO_ACTIVITY:'没有活动',INVALID_ENDPOINT:'来源配置无效',INVALID_REFERENCE_PRICE:'参考价无效',
  BUY_INVALID:'买入报价无效',SELL_INVALID:'卖出报价无效',BUY_MISSING:'缺少买入报价',SELL_MISSING:'缺少卖出报价',
  BOOK:'五档盘口',MODELED:'成本建模',NONE:'无可用估计',MATURE:'已到期',MATURED:'已到期',SCORED:'已计分',
  READY:'已就绪',PENDING:'未到期',IMMATURE:'未到期',LATE:'迟到',INSUFFICIENT_DATA:'数据不足',
  DOUBLE_COST:'双倍成本',SIMULTANEOUS:'同时信号',INDEPENDENT:'独立意见',JOURNAL:'决策日志',
  OPPOSE:'异议',AGREE:'方向一致',DISSENT:'异议',ABSTAIN:'未表态',NO_DATA:'暂无数据',
  TRANSITION:'过渡',REJECTED:'已拒绝',PARTIAL:'不完整',NO_REPORT:'暂无报告',INSUFFICIENT_DEPTH:'深度不足',
  FULL:'全部模拟成交',FEES_X2:'手续费翻倍',LATENCY_X2:'延迟成本翻倍',FUNDING_REVERSED:'资金费反向',
  LIQUIDITY_COST_X2:'流动性成本翻倍',HALF_DEPTH:'盘口深度减半',CLOCK_SKEW:'时钟偏差',GAP:'行情缺口',
  PRICE_CVD_DIVERGENCE:'价格与 CVD 背离',CVD_EXTREME:'CVD 异动',OFI_EXTREME:'OFI 异动',
  OUT_OF_ORDER:'乱序',HISTORY_EXPIRED:'历史过期',INSUFFICIENT_SAMPLES:'样本不足',
  INSUFFICIENT_CALIBRATION:'校准不足',NO_DOWN_RETURNS:'缺少下跌样本',NO_UP_RETURNS:'缺少上涨样本',
  NO_OBSERVATIONS:'暂无观测',NO_VARIANCE:'没有波动',MISSING_FORECAST:'缺少预测',MISSING_FUNDING:'缺少资金费',
  MISSING_BOOK:'缺少盘口',SYMBOL:'按合约',SYMBOL_REGIME:'合约与行情',SYMBOL_REGIME_SIDE:'合约、行情与方向',
  SYMBOL_REGIME_SIDE_FLOW:'合约、行情、方向与订单流',BUY_PARTIAL:'买入深度不足',SELL_PARTIAL:'卖出深度不足',
};
export function name(code?:string|null) {
  if (typeof code!=='string' || !code) return '—';
  return Object.prototype.hasOwnProperty.call(names,code)?t(names[code]):label(code);
}
export function Badge({code}:{code?:string|null}) {
  return <span className={cn('inline-block max-w-full break-words rounded-md bg-sunken px-2 py-1 text-[12px] leading-4',
    ['OK','LONG','VALID','ACTIVE','READY','BOOK','FILLED','MATURE','SCORED'].includes(code || '') && 'bg-up-soft text-up',
    ['SHORT','CONFLICT','INVALID','FUTURE','DISCONNECTED','CONNECT_FAILED','SUBSCRIPTION_FAILED',
      'SEND_FAILED','CONNECT_TIMEOUT','HEARTBEAT_TIMEOUT','ACK_TIMEOUT'].includes(code || '') && 'bg-down-soft text-down',
    ['MISSING','STALE','WARMING_UP','DEGRADED','DISSENT','REJECTED','UNAVAILABLE','MODELED','PARTIAL','LATE','RETROSPECTIVE'].includes(code || '') && 'bg-warning-soft text-warning'
  )}>{name(code)}</span>;
}
export const pct = (v:unknown,digits=2) => typeof v==='number' ? num(v*100,digits,'%') : '—';
export const chance = (v:unknown) => pct(probability(v),2);
export const bps = (v:unknown) => num(v,3,' bps');
export function Delta({v,unit=false}:{v:unknown;unit?:boolean}) {
  return <span className={cn('tabular-nums',typeof v==='number' && (v>0?'text-up':v<0?'text-down':''))}>
    {unit?bps(v):num(v,3)}
  </span>;
}
export function Card({title,note,action,children,className}:{
  title:string; note?:ReactNode; action?:ReactNode; children:ReactNode; className?:string;
}) {
  return <section className={cn(panel,className)}>
    <div className="mb-3 flex flex-wrap items-center justify-between gap-2">
      <h2 className={heading}>{t(title)}</h2>{action}
    </div>
    {note && <div className={cn(hint,'mb-4')}>{note}</div>}
    {children}
  </section>;
}
export function Facts({rows}:{rows:[string,ReactNode][]}) {
  return <dl className="grid min-w-0 grid-cols-2 gap-x-4 gap-y-3 text-[14px] sm:grid-cols-3 lg:grid-cols-4">
    {rows.map(([k,v])=><div key={k} className="min-w-0">
      <dt className={hint}>{t(k)}</dt><dd className="break-words font-medium tabular-nums">{v}</dd>
    </div>)}
  </dl>;
}
export function Grid({headers,rows,limit=false}:{headers:string[];rows:ReactNode[][];limit?:boolean}) {
  return <ScrollTable headers={headers} limit={limit}>
    {rows.map((cells,i)=><TableRow key={i}>
      {cells.map((value,j)=><TableCell key={j}>{value}</TableCell>)}
    </TableRow>)}
  </ScrollTable>;
}
export function Pages<T>({items,children,size=10}:{items:T[];children:(page:T[])=>ReactNode;size?:number}) {
  const [page,setPage] = useState(0);
  const last = Math.max(0,Math.ceil(items.length/size)-1);
  const current = Math.min(page,last);
  return <>
    {children(items.slice(current*size,(current+1)*size))}
    {last>0 && <div className="mt-3 flex flex-wrap items-center justify-end gap-2">
      <Button disabled={!current} onClick={()=>setPage(current-1)}>{t('上一页')}</Button>
      <span className={hint}>{current+1} / {last+1}</span>
      <Button disabled={current===last} onClick={()=>setPage(current+1)}>{t('下一页')}</Button>
    </div>}
  </>;
}
export function Missing({items}:{items?:string[]}) {
  return items?.length ? <p className="mt-3 break-words text-[13px] leading-5 text-warning">
    {t('缺失信息')} · {items.map(name).join(' · ')}
  </p> : null;
}
export const split = 'grid min-w-0 gap-4 xl:grid-cols-2';
