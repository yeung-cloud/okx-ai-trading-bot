import { useEffect, useState, type ReactNode } from 'react';
import { Link } from 'react-router-dom';
import { quantFetch } from '../../api/http';
import { Alert } from '../../components/ui/alert';
import { Button } from '../../components/ui/button';
import { Input } from '../../components/ui/field';
import { Table, TableBody, TableCell, TableHead, TableRow } from '../../components/ui/table';
import { getLanguage, t, useLanguage } from '../../i18n';
import { cn } from '../../lib/cn';
import { skipLabels } from '../../lib/agentDecisionLabels';
import { asContract, type Execution } from '../../lib/research';

export const panel = 'min-w-0 rounded-[20px] border border-line bg-raised p-4 sm:rounded-[24px] sm:p-5';
export const heading = 'font-serif text-[20px] font-medium leading-7 tracking-[-0.02em] text-ink';
export const hint = 'text-[13px] leading-5 text-muted';
export const link = 'font-medium text-accent-ink underline decoration-accent/30 underline-offset-4 hover:decoration-current';
export const control = 'h-10 w-auto max-w-full text-[14px] sm:h-10 sm:text-[14px]';

const names: Record<string,string> = {
  ...skipLabels,
  SCREENED:'行情预筛', MARKET_SCREEN:'行情预筛', ENTRY_ACCOUNT_CHANGED:'复核期间账户状态已变化',
  ENTRY_BOOK_DEPTH_CHANGED:'滑点限制内的最新深度不足', ENTRY_BOOK_UNCONFIRMED:'无法确认最新盘口深度',
  MARKET_UNTRUSTED:'行情连接或数据已失效',
  ENTRY_SIGNAL_STALE:'开仓信号已失效', ENTRY_SIGNAL_DRIFT:'报价偏离信号价格', ENTRY_AUTHORIZATION_CHANGED:'开仓授权已变化',
  PREPARED:'下单意图', AUTHORIZED:'风控放行', ACK:'交易所受理', UNKNOWN:'未知', UNKNOWN_ORDER:'待对账',
  EXCHANGE_REJECTED:'交易所拒绝', REJECTED:'已拒绝', PAPER_ENTRY:'本地开仓', PAPER_EXIT:'本地平仓',
  EXIT:'平仓结算', POSITION_OPEN:'确认持仓', FILL:'成交回报', HOLD_REVIEW:'持仓复判', PAPER:'本地模拟',
  PASSED:'筛选通过', CLOSED:'已平仓', PARTIAL_TIMEOUT:'部分超时', PENDING:'待确认', OPEN:'开仓', LEVERAGE:'杠杆设置', FILLED:'有成交', UNCONFIRMED:'未确认',
  LONG:'做多', SHORT:'做空', BUY:'买入', SELL:'卖出', NONE:'无方向', NEUTRAL:'中性',
  RANGE:'震荡', TREND:'趋势', EXTREME:'极端行情', BREAKOUT:'突破', ALL:'总体', AGREE:'方向一致', DISSENT:'方向相反',
  MARKET_ONLY:'仅行情', ROTATING:'轮候', DEEP_FAILED:'深度分析失败', TIMEOUT:'超时', DENIED:'规则拦截', WAIT:'观察', CANDIDATE:'候选',
  RESERVE:'备选', DEPTH_DROP:'深度骤降', PRICE_JUMP:'价格跳变', WIDE_SPREAD:'价差扩大',
  LARGE_PRINT_BUY:'大额主动买', LARGE_PRINT_SELL:'大额主动卖', FLOW_IMBALANCE:'成交失衡', VOLUME_SPIKE:'放量',
  MOVE_5M:'5 分钟异动', OI_JUMP:'持仓量异动', FUNDING_EXTREME:'极端费率', COMPLETED:'已完成',
  OK:'有效', STALE:'已过期', FUTURE:'当时不可见', MISSING:'缺失', NO_VALID_TICKER:'无有效行情', FAILED:'失败', TRUNCATED:'已截断', INVALID:'校验失败',
  VALID:'已核验', DISABLED:'未启用', UNAVAILABLE:'不可用', RATE_LIMITED:'已限频', EXPIRED:'已过期',
  CONFLICT:'来源冲突', PARTIAL:'不完整', NOT_APPLICABLE:'不适用', UNVERIFIED:'源头未核实',
  ORIGINAL:'原始来源', REPOST:'转载', RETRACTED:'已撤回', UNMAPPED:'未映射', VERIFIED:'已核验',
  BULLISH:'偏多', BEARISH:'偏空', DEMO:'模拟盘', LIVE:'实盘',
};

export const fields: Record<string,string> = {
  price:'最新价', turnover24h:'24 小时成交额', spread:'买卖价差', bidDepth:'买盘深度', askDepth:'卖盘深度',
  depth:'可用深度', depthChange:'深度变化', priceChange:'较上轮涨跌', cvd60s:'60 秒主动成交净量',
  samples:'成交笔数', largest:'最大单笔', printMultiple:'大单倍数', rvol:'相对成交量', move5m:'5 分钟涨跌',
  oi1h:'1 小时持仓量变化率', funding:'资金费率', fundingLast:'最近一次已结算资金费率',
  contractPermissions:'合约权限', top10Pct:'前十地址占比 (%)', developerActivity:'开发者活动', mapping:'资产映射',
  direction:'程序方向', referencePrice:'参考价', regime:'行情状态', longScore:'多方评分', shortScore:'空方评分',
  score:'候选评分', pnlR:'浮动盈亏 R', news:'新闻', origin:'新闻源头', scout:'同轮市场快照',
};

export function label(code?: string | null) {
  if (!code) return '—';
  const key = code.toUpperCase();
  return Object.hasOwnProperty.call(names,key) ? t(names[key])
    : Object.hasOwnProperty.call(fields,code) ? t(fields[code]) : code;
}

export function num(n: unknown, digits = 8, suffix = '') {
  return typeof n === 'number' && Number.isFinite(n)
    ? n.toLocaleString(getLanguage(), {maximumFractionDigits:digits}) + suffix : '—';
}
export function time(at?: string | null, full = false) {
  if (!at || !Number.isFinite(Date.parse(at))) return '—';
  return new Date(at).toLocaleString(getLanguage(), {
    year:full ? 'numeric' : undefined, month:'2-digit', day:'2-digit', hour:'2-digit',
    minute:'2-digit', second:'2-digit', hour12:false,
  });
}
export function asset(symbol?: string | null) {
  return symbol?.replace(/-USDT-SWAP$/,'') || '—';
}
export function rate(hits:number, total:number) {
  return total ? num(hits*100/total,1,'%') + ' · ' + hits + '/' + total : '—';
}
export function Tag({code}: {code:string | null | undefined}) {
  const normal = code?.toUpperCase() ?? '';
  return <span className={cn('inline-block whitespace-nowrap rounded-md bg-sunken px-2 py-1 text-[12px] leading-4',
    ['CANDIDATE','LONG','OK','VALID','VERIFIED','AUTHORIZED','COMPLETED','AGREE','BUY'].includes(normal) && 'bg-up-soft text-up',
    ['SHORT','REJECTED','DENIED','CONFLICT','EXCHANGE_REJECTED','INVALID','SELL','LIVE'].includes(normal) && 'bg-down-soft text-down',
    ['MISSING','STALE','UNVERIFIED','DISSENT','UNKNOWN','UNKNOWN_ORDER','PENDING','FUTURE'].includes(normal) && 'bg-warning-soft text-warning'
  )}>{label(code)}</span>;
}

// A key change immediately hides the old payload, even before the pending request is aborted.
export function useResearch<T>(path:string | null, pollMs = 0) {
  useLanguage();
  const [version, bump] = useState(0);
  const [state, setState] = useState<{path:string; data?:T; failed?:boolean; loading:boolean}>();
  useEffect(() => {
    if (!path) return;
    const cancel = new AbortController();
    let timer:number;
    const load = async () => {
      setState(prev=>({path, data:prev?.path === path ? prev.data : undefined, loading:true}));
      try {
        const data = await quantFetch<T>('/research/'+path, {signal:cancel.signal,cache:'no-store'});
        if (!cancel.signal.aborted) setState({path,data,loading:false});
      } catch {
        if (!cancel.signal.aborted) setState(prev=>({path, data:prev?.path === path ? prev.data : undefined,loading:false,failed:true}));
      }
      if (!cancel.signal.aborted && pollMs) timer = window.setTimeout(load,pollMs);
    };
    void load();
    return () => { cancel.abort(); window.clearTimeout(timer); };
  },[path,version,pollMs]);
  const match = state?.path === path ? state : undefined;
  const refresh = () => bump(v=>v+1);
  return {data:match?.data, loading:match?.loading ?? !!path, refresh,
    error:match?.failed && <Alert severity="error">{t('数据读取失败，保留上次成功的快照。')} <Button variant="quiet" onClick={refresh}>{t('重试')}</Button></Alert>};
}

export function Stats({rows}: { rows:[string,ReactNode][] }) {
  return <dl className="grid min-w-0 grid-cols-2 gap-2 lg:grid-cols-4">
    {rows.map(([name,value])=><div key={name} className="min-w-0 rounded-2xl border border-line bg-raised px-4 py-3">
      <dt className={hint}>{t(name)}</dt>
      <dd className="mt-1 break-words text-[18px] font-medium leading-6 tracking-tight tabular-nums text-ink sm:text-[21px]">{value}</dd>
    </div>)}
  </dl>;
}

export function ScrollTable({headers,children,limit}: {headers:string[];children:ReactNode;limit?:boolean}) {
  return <div className={cn('min-w-0 overflow-auto',limit && 'max-h-[460px]')}>
    <Table className="whitespace-nowrap"><TableHead>
      <TableRow>{headers.map((h,i)=><TableCell key={i} className={cn('text-left',limit && 'sticky top-0 z-[1] bg-raised py-2')}>{t(h)}</TableCell>)}</TableRow>
    </TableHead><TableBody>{children}</TableBody></Table>
  </div>;
}

export function SymbolFilter({symbol,onFilter,children}: {symbol:string;onFilter:(s:string)=>void;children?:ReactNode}) {
  return <form className="flex max-w-full flex-wrap items-center gap-2" onSubmit={e=>{
    e.preventDefault();
    onFilter(asContract(String(new FormData(e.currentTarget).get('asset') || '')));
  }}>
    <Input key={symbol} className={cn(control,'w-44')} defaultValue={symbol} name="asset" maxLength={48}
      aria-label={t('合约')} placeholder={t('全部合约或输入 BTC')} />
    {children}<Button size="md" type="submit" variant="primary">{t('筛选')}</Button>
    {symbol && <Button onClick={()=>onFilter('')}>{t('清空合约')}</Button>}
  </form>;
}

export function Executions({rows}: {rows: Execution[]}) {
  return <section className={panel}>
    <h2 className={heading}>{t('成交质量')}</h2>
    <p className={cn(hint,'mb-4 mt-1')}>{t('同一订单的分批成交按数量加权。正滑点表示成交更贵或卖出更低，时间从放行算起。')}</p>
    {!rows.length ? <p className={hint}>{t('暂无成交回报')}</p> :
      <ScrollTable limit headers={['合约','订单','方向','成交笔数','数量','预期价','成交均价','不利滑点 (bps)','手续费 (USDT)','首笔 / 末笔 (ms)']}>
        {rows.map((r,i)=><TableRow key={i}>
          <TableCell><Link className={link} to={'/replay?decisionId='+encodeURIComponent(r.decisionId)}>{asset(r.symbol)}</Link></TableCell>
          <TableCell>{r.orderId} · {r.level}</TableCell>
          <TableCell><Tag code={r.side} /></TableCell><TableCell>{r.fills}</TableCell>
          <TableCell>{num(r.size)}</TableCell><TableCell>{num(r.expected,12)}</TableCell>
          <TableCell>{num(r.vwap,12)}</TableCell><TableCell>{num(r.adverseBps,3)}</TableCell>
          <TableCell>{num(r.feeUsdt)}</TableCell><TableCell>{num(r.firstFillLatencyMs)} / {num(r.lastFillLatencyMs)}</TableCell>
        </TableRow>)}
      </ScrollTable>}
  </section>;
}
