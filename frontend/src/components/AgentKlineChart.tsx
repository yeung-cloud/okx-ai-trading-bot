import { Trigger as DialogTrigger } from '@radix-ui/react-dialog';
import { Loader2, Maximize2 } from 'lucide-react';
import { useRef, useState } from 'react';
import { t, useLanguage } from '../i18n';
import { Dialog, DialogContent } from './ui/dialog';
import { MarketChart, type PriceLine } from './MarketChart';

const intervals = ['1m', '5m', '15m', '1H', '4H', '24H'] as const;
export type CandleInterval = typeof intervals[number];

type Candle = { ts: number; o: number; h: number; l: number; c: number; vol: number };

export type AgentCandlePayload = {
  bar: CandleInterval;
  symbol: string;
  lastPrice?: number | null;
  changePct?: number | null;
  unrealizedPnl?: number | null;
  candles: Candle[];
};

type TradeLevels = {
  symbol: string;
  tpPrice?: number | null;
  tp2Price?: number | null;
  tp3Price?: number | null;
  slPrice?: number | null;
  confirmedStopPrice?: number | null;
};

const up = '#16a34a';
const down = '#e11d48';

export function AgentKlineChart({ agentId, selectedBar, onBarChange, switching, failed, payload, symbol, entryPrice, trade }: {
  agentId: number;
  selectedBar: CandleInterval;
  onBarChange: (id: number, bar: CandleInterval) => void;
  switching?: boolean;
  failed?: boolean;
  payload?: AgentCandlePayload;
  symbol: string;
  entryPrice?: number | null;
  trade?: TradeLevels;
}) {
  const [open, setOpen] = useState(false);
  const touchStart = useRef<{ x: number; y: number } | null>(null);
  const dragged = useRef(false);
  const name = payload?.symbol || symbol;
  const language = useLanguage();
  const lines: PriceLine[] = [];
  function addLine(label: string, price: number | null | undefined, color: string, confirmed = false) {
    if (price != null && Number.isFinite(price) && price > 0) lines.push({ label, price, color, confirmed });
  }
  if (symbol === name) {
    addLine(t('入场价'), entryPrice, '#5388ce', true);
    if (trade?.symbol === name) {
      addLine(t('计划止盈') + ' 1', trade.tpPrice, up);
      addLine(t('计划止盈') + ' 2', trade.tp2Price, up);
      addLine(t('计划止盈') + ' 3', trade.tp3Price, up);
      addLine(trade.confirmedStopPrice != null ? t('已回读止损') : t('计划止损'), trade.confirmedStopPrice ?? trade.slPrice, down, trade.confirmedStopPrice != null);
    }
  }
  const title = `${name} · ${selectedBar} · ${t('K线图')}`;
  const loading = switching || (!payload && !failed);
  const showPlot = payload && payload.candles.length > 0 && (payload.bar === selectedBar || switching);
  const message = loading
    ? t('正在加载 {bar} K 线', { bar: selectedBar })
    : failed ? t('K线加载失败') : t('暂无K线数据');
  function plot(expanded: boolean) {
    return (
      <span aria-busy={loading} className="relative block">
        {showPlot && <span className={loading ? 'pointer-events-none block opacity-30' : 'block'}>
          <MarketChart key={name + payload.bar} bars={payload.candles} interval={payload.bar} lines={lines} compact={!expanded} />
        </span>}
        {(!showPlot || loading) && (
          <span role="status" className={`flex items-center justify-center gap-2 text-xs text-muted ${showPlot ? 'absolute inset-0' : expanded ? 'h-[440px]' : 'h-[108px]'}`}>
            {loading && <Loader2 size={14} aria-hidden className="animate-spin motion-reduce:animate-none" />}
            {message}
          </span>
        )}
      </span>
    );
  }
  return (
    <Dialog open={open} onOpenChange={setOpen}>
      <DialogTrigger asChild>
        <button type="button" aria-label={`${t('点击放大')} · ${title}`}
          className="block w-full cursor-pointer rounded-[16px] border border-line bg-canvas p-3 text-left hover:border-line-strong focus-visible:outline-accent"
          onPointerDownCapture={(event) => {
            dragged.current = false;
            touchStart.current = event.pointerType === 'touch' ? { x: event.clientX, y: event.clientY } : null;
          }}
          onPointerMoveCapture={(event) => {
            const start = touchStart.current;
            if (start && Math.hypot(event.clientX - start.x, event.clientY - start.y) > 5) dragged.current = true;
          }}
          onPointerUp={(event) => {
            if (event.pointerType === 'touch' && touchStart.current && !dragged.current) setOpen(true);
          }}
          onPointerCancel={() => { touchStart.current = null; }}
          onClick={(event) => {
            // Touch taps open on release; ignore the compatibility click after taps and swipes.
            if (event.detail > 0 && touchStart.current) event.preventDefault();
          }}
        >
          <span className="mb-2 flex flex-wrap items-center gap-x-2 text-[11px]">
            <strong className="text-ink">{name}</strong>
            <span className="rounded bg-sunken px-1.5 font-mono text-muted">{selectedBar}</span>
            {payload?.lastPrice != null && <b className="font-mono text-ink">{payload.lastPrice.toLocaleString(language, { maximumSignificantDigits: 10 })}</b>}
            {payload?.bar === selectedBar && payload.changePct != null &&
              <span title={t('图示区间涨跌幅')} className={payload.changePct >= 0 ? 'text-up' : 'text-down'}>
                {payload.changePct >= 0 ? '+' : ''}{payload.changePct.toFixed(2)}%
              </span>}
            <span className="ml-auto inline-flex items-center gap-1 text-muted"><Maximize2 size={12} />{t('点击放大')}</span>
          </span>
          {plot(false)}
        </button>
      </DialogTrigger>
      <DialogContent title={title} description={t('移动指针或左右滑动查看每根 K 线的数据。')} className="w-[min(1080px,calc(100vw-24px))] p-4 sm:p-6">
        <div role="group" aria-label={t('K线周期')} className="mb-4 inline-flex max-w-full flex-wrap gap-1 rounded-lg border border-line bg-canvas p-1">
          {intervals.map(interval => (
            <button key={interval} type="button" aria-pressed={selectedBar === interval}
              className="rounded-md px-2.5 py-1.5 font-mono text-xs text-muted hover:bg-sunken focus-visible:outline-accent aria-pressed:bg-ink aria-pressed:text-raised sm:px-3.5"
              onClick={event => {
                event.stopPropagation();
                if (interval !== selectedBar || failed) onBarChange(agentId, interval);
              }}>
              {interval}
            </button>
          ))}
        </div>
        {plot(true)}
      </DialogContent>
    </Dialog>
  );
}
