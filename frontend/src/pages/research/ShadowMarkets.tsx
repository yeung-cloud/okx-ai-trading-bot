import { useEffect, useRef, useState } from 'react';
import { Link } from 'react-router-dom';
import { quantFetch } from '../../api/http';
import { PanelState } from '../../components/PanelState';
import { Alert } from '../../components/ui/alert';
import { Button } from '../../components/ui/button';
import { t } from '../../i18n';
import { cn } from '../../lib/cn';
import { channel, feeds, flowQuality, type Feed, type Flow, type Measure } from '../../lib/shadow';
import { asset, hint, link, num, panel, Stats, time } from './shared';
import { Badge, Card, Facts, Grid, name, Pages, pct, split } from './ShadowShared';

const titles = {'books5':'五档盘口',trades:'聚合成交','open-interest':'持仓量','funding-rate':'资金费率',
  ofi:'OFI',normalizedOfi:'标准化 OFI',multiOfi:'多档 OFI',cvd:'CVD',ofiZ:'OFI Z',cvdZ:'CVD Z'};
const value = (f:Flow,key:Feed,n:Measure) => flowQuality(f,key)==='OK'?n:null;
const alerts = (f:Flow) => f.alerts.length ? f.alerts.map(name).join(' · ') : '—';

// Historical research may retain a prior response. A live market panel must discard it on failure.
export function useMarketFeed(path:string|null) {
  const [snapshot,setSnapshot]=useState<{path:string;data?:unknown;loading:boolean;failed?:boolean}>();
  const reload=useRef<()=>void>();
  useEffect(()=>{
    if (!path) {setSnapshot(undefined);return;}
    let timer:number|undefined;
    let request:AbortController|undefined;
    const stop=()=>{
      window.clearInterval(timer);
      request?.abort();
      request=undefined;
    };
    const poll=async()=>{
      if (document.visibilityState!=='visible' || request) return;
      const current=new AbortController();
      request=current;
      setSnapshot(prev=>({...(prev?.path===path?prev:{}),path,loading:true}));
      try {
        const data=await quantFetch('/research/'+path,{signal:current.signal,cache:'no-store'});
        if (request===current && !current.signal.aborted) setSnapshot({path,data,loading:false});
      } catch {
        if (request===current) setSnapshot({path,failed:true,loading:false});
      } finally {
        if (request===current) request=undefined;
      }
    };
    const start=()=>{
      if (document.visibilityState!=='visible' || request) return;
      window.clearInterval(timer);
      void poll();
      timer=window.setInterval(()=>{
        // Do not overlap a still-pending read or keep an old snapshot active through a stalled request.
        if (request) {request.abort();return;}
        void poll();
      },3000);
    };
    const visibility=()=>{
      stop();
      setSnapshot(undefined);
      start();
    };
    reload.current=start;
    document.addEventListener('visibilitychange',visibility);
    visibility();
    return ()=>{
      stop();
      reload.current=undefined;
      document.removeEventListener('visibilitychange',visibility);
    };
  },[path]);
  const current=snapshot?.path===path?snapshot:undefined;
  return {data:current?.data,loading:current?.loading ?? !!path,refresh:()=>reload.current?.(),
    error:current?.failed && <Alert severity="error">{t('行情刷新失败，已隐藏旧快照。页面可见时自动重试。')}</Alert>};
}

function Depth({f}:{f:Flow}) {
  const rows = Math.max(f.bids.length,f.asks.length);
  if (!rows || flowQuality(f,'books5')!=='OK') return <p className={hint}>{t('当前没有有效的五档报价。')}</p>;
  const max = Math.max(...[...f.bids,...f.asks].map(l=>l.size ?? 0));
  function size(count:Measure|undefined,bid:boolean) {
    return <span className="relative block min-w-16 py-1">
      {count!=null && count>0 && max>0 && <span aria-hidden className={cn('absolute inset-y-0 rounded-sm opacity-20',
        bid?'right-0 bg-up':'left-0 bg-down')} style={{width:100*count/max+'%'}}/>}
      <span className="relative px-1">{num(count)}</span>
    </span>;
  }
  return <Grid headers={['档位','买量（张）','买价','卖价','卖量（张）']}
    rows={Array.from({length:Math.min(5,rows)},(_,i)=>[i+1,size(f.bids[i]?.size,true),
      <span className="text-up">{num(f.bids[i]?.price,12)}</span>,
      <span className="text-down">{num(f.asks[i]?.price,12)}</span>,size(f.asks[i]?.size,false)])}/>;
}

export function OrderFlow({flow:f}:{flow:Flow}) {
  const book = (n:Measure) => num(value(f,'books5',n));
  const ofi = (n:Measure,digits=4,suffix='') => num(value(f,'ofi',n),digits,suffix);
  const oi = (n:Measure,suffix='') => num(value(f,'open-interest',n),4,suffix);
  return <div className="min-w-0 space-y-4">
    <div className="flex flex-wrap items-center gap-2">
      <strong className="text-[15px]">{f.symbol}</strong><Badge code={f.status}/>
      <span className={hint}>{t('数据截至')} {time(f.asOf,true)}</span>
      {!!f.alerts.length && <span className="text-[13px] text-warning">{alerts(f)}</span>}
    </div>
    <Facts rows={[
      ['订单流不平衡 OFI',ofi(f.ofi)],['多档 OFI',num(value(f,'multiOfi',f.multiOfi),4)],
      ['标准化 OFI',num(value(f,'normalizedOfi',f.normalizedOfi),4)],
      ['主动成交净量 CVD',num(value(f,'cvd',f.cvd))],
      ['OFI Z',num(value(f,'ofiZ',f.ofiZ),3)],['CVD Z',num(value(f,'cvdZ',f.cvdZ),3)],
      ['买卖价差 (bps)',book(f.spreadBps)],['买盘 / 卖盘（张）',book(f.bidDepth)+' / '+book(f.askDepth)],
      ['深度变化',ofi(f.depthChangePct,4,'%')],['价格变化',ofi(f.priceChangePct,4,'%')],
      ['持仓量（张）',oi(f.openInterest)],['持仓量变化',oi(f.openInterestChangePct,'%')],
      ['资金费率',pct(value(f,'funding-rate',f.fundingRate),6)],
      ['下次结算',flowQuality(f,'funding-rate')==='OK'?time(f.nextFundingAt,true):'—'],
      ['盘口快照数',book(f.bookSamples)],['聚合成交条数',num(value(f,'trades',f.tradeSamples))],
    ]}/>
    <p className={hint}>{t('统计快照时点前 5 秒内收到的盘口与聚合成交记录。聚合成交条数不等于撮合笔数，来源缺失或过期时显示横线。')}
      {' '}{t('OFI、CVD 按张计，标准化 OFI 范围为 −1 至 1。Z 分数取此前 5 至 24 个不重叠窗口。')}</p>
    <div className={split}>
      <div className="min-w-0"><h3 className="mb-3 text-sm font-medium">{t('五档盘口')}</h3><Depth f={f}/></div>
      <div className="min-w-0"><h3 className="mb-3 text-sm font-medium">{t('来源质量')}</h3>
        <Grid headers={['来源','状态','观测时间','接收时间']} rows={feeds.map(key=>[
          t(titles[key]),<Badge code={flowQuality(f,key)}/>,time(f.observedTimes[channel(key)]),time(f.receivedTimes[channel(key)]),
        ])}/>
      </div>
    </div>
  </div>;
}

const filters = {'全部':(_f:Flow)=>true,'有异动':(f:Flow)=>!!f.alerts.length,
  '质量受限':(f:Flow)=>f.status!=='OK' || feeds.some(key=>flowQuality(f,key)!=='OK')};
const priority = (f:Flow)=>f.symbol==='BTC-USDT-SWAP'?0:f.symbol==='ETH-USDT-SWAP'?1:2;
export function Markets({markets}:{markets:Flow[]}) {
  const [filter,setFilter] = useState<keyof typeof filters>('全部');
  const [selected,setSelected] = useState('');
  const detail = useRef<HTMLDivElement>(null);
  const rows = markets.filter(filters[filter]).sort((a,b)=>priority(a)-priority(b));
  const current = rows.find(f=>f.symbol===selected) ?? rows[0];
  function choose(symbol:string) {
    setSelected(symbol);
    requestAnimationFrame(()=>detail.current?.scrollIntoView({block:'start'}));
  }
  if (!markets.length) return <PanelState className={panel}>{t('当前范围暂无公开行情快照。')}</PanelState>;
  return <>
    <Stats rows={[['覆盖合约',markets.length],['有效盘口',markets.filter(f=>flowQuality(f,'books5')==='OK').length],
      ['有效成交源',markets.filter(f=>flowQuality(f,'trades')==='OK').length],['有异动',markets.filter(filters['有异动']).length]]}/>
    <Card title="公开市场覆盖" note={<>{t('按本盘公开准入范围列出已保存的行情。选择合约可核对盘口、订单流和来源质量。')}
      {' '}{t('页面可见时每 3 秒刷新行情。各项有效性以快照时点为准。')}</>}
      action={<div className="flex flex-wrap gap-1">{(Object.keys(filters) as (keyof typeof filters)[]).map(k=>
        <Button key={k} aria-pressed={filter===k} variant={filter===k?'primary':'quiet'}
          onClick={()=>{setFilter(k);setSelected('');}}>{t(k)}</Button>)}</div>}>
      {!rows.length?<PanelState>{t('没有符合条件的合约')}</PanelState>:<Pages key={filter} items={rows} size={15}>{page=>
        <Grid headers={['合约','状态','数据截至','OFI','CVD','OFI Z','CVD Z','价差 (bps)','资金费率','异动']}
          rows={page.map(f=>[
            <button type="button" aria-pressed={current?.symbol===f.symbol} className={cn(link,'min-h-7',current?.symbol===f.symbol && 'font-bold')}
              onClick={()=>choose(f.symbol)}>{asset(f.symbol)}</button>,<Badge code={f.status}/>,time(f.asOf),
            num(value(f,'ofi',f.ofi)),num(value(f,'cvd',f.cvd)),num(value(f,'ofiZ',f.ofiZ),2),
            num(value(f,'cvdZ',f.cvdZ),2),num(value(f,'books5',f.spreadBps),3),
            pct(value(f,'funding-rate',f.fundingRate),6),alerts(f),
          ])}/>}
      </Pages>}
    </Card>
    {current && <div ref={detail} className="scroll-mt-28"><Card title="订单流快照"
      action={<Link className={cn(link,'text-[13px]')} to={'/shadow?'+new URLSearchParams({symbol:current.symbol})}>{t('查看合约信号')}</Link>}>
      <OrderFlow flow={current}/>
    </Card></div>}
  </>;
}
