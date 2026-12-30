import { useLayoutEffect, useMemo, useRef, useState } from 'react';
import {
  CandlestickSeries, ColorType, createChart, createSeriesMarkers, CrosshairMode, HistogramSeries,
  LineSeries, LineStyle, type UTCTimestamp, type Time, type AutoscaleInfo,
} from 'lightweight-charts';
import { RotateCcw } from 'lucide-react';
import { t, useLanguage } from '../i18n';
import { markerBucket, normalizeBars, precision, trendEndpoints, type MarketBar } from '../lib/marketSeries';
import { PanelState } from './PanelState';

export type PriceLine = { label: string; price: number; color: string; confirmed?: boolean };
export type TradeMarker = { at: number; text: string; color: string; side: 'buy' | 'sell' | 'signal' };
type Props = {
  bars: MarketBar[];
  interval: string;
  compact?: boolean;
  lines?: PriceLine[];
  markers?: TradeMarker[];
  trend?: boolean;
};

const up = '#0ECB81';
const down = '#F6465D';
const asTime = (ms: number) => Math.floor(ms / 1000) as UTCTimestamp;
const noLines: PriceLine[] = [];
const noMarkers: TradeMarker[] = [];

export function Attribution() {
  return <a className="text-[10px] text-muted hover:underline" href="https://www.tradingview.com/" target="_blank" rel="noopener noreferrer">
    TradingView Lightweight Charts™ · Copyright (с) 2025 TradingView, Inc.
  </a>;
}

function createPlot(host: HTMLElement, compact: boolean, interval: string, locale: string,
                    onHover: (ms: number | undefined) => void) {
  const daily = ['24H', '1D', '1W', '1M'].includes(interval);
  const stamp = (time: Time) => new Date(Number(time) * 1000);
  const local = new Intl.DateTimeFormat(locale, { month: '2-digit', day: '2-digit',
    ...(!daily && { hour: '2-digit', minute: '2-digit', hour12: false }) });
  const chart = createChart(host, {
    autoSize: true,
    layout: { background: { type: ColorType.Solid, color: 'transparent' },
      fontFamily: '"IBM Plex Sans", "JetBrains Mono", "Noto Sans SC", sans-serif', fontSize: 11, attributionLogo: !compact },
    handleScroll: compact ? false : { vertTouchDrag: false, horzTouchDrag: true, pressedMouseMove: true },
    handleScale: !compact,
    crosshair: { mode: CrosshairMode.Normal, vertLine: { labelVisible: !compact }, horzLine: { labelVisible: !compact } },
    rightPriceScale: { borderVisible: false, visible: !compact, scaleMargins: { top: compact ? .08 : .14, bottom: compact ? .08 : .29 } },
    timeScale: { visible: !compact, borderVisible: false, timeVisible: !daily,
      secondsVisible: false, minBarSpacing: .25, rightOffset: compact ? 0 : 2,
      tickMarkFormatter: (time: Time) => local.format(stamp(time)) },
    localization: { locale, timeFormatter: (time: Time) => local.format(stamp(time)) },
  });
  const theme = () => {
    const styles = window.getComputedStyle(host);
    const grid = { visible: !compact, color: styles.getPropertyValue('--line').trim() };
    chart.applyOptions({ layout: { textColor: styles.getPropertyValue('--muted').trim() },
      grid: { horzLines: grid, vertLines: { visible: false } } });
  };
  theme();
  const observer = new MutationObserver(theme);
  observer.observe(document.documentElement, { attributes: true, attributeFilter: ['class'] });
  let levels: PriceLine[] = [];
  const candles = chart.addSeries(CandlestickSeries, {
    upColor: up, downColor: down, borderVisible: false, wickUpColor: up, wickDownColor: down,
    lastValueVisible: !compact, priceLineVisible: !compact,
    autoscaleInfoProvider: (original: () => AutoscaleInfo | null) => {
      const info = original();
      if (info && info.priceRange) for (const { price } of levels) {
        info.priceRange.minValue = Math.min(info.priceRange.minValue, price);
        info.priceRange.maxValue = Math.max(info.priceRange.maxValue, price);
      }
      return info;
    },
  });
  const volume = compact ? null : chart.addSeries(HistogramSeries, {
    priceScaleId: 'vol', priceFormat: { type: 'volume' }, priceLineVisible: false, lastValueVisible: false,
  });
  volume?.priceScale().applyOptions({ scaleMargins: { top: .81, bottom: 0 } });
  const trendLine = compact ? null : chart.addSeries(LineSeries, { color: '#58A6FF', lineWidth: 2,
    lineStyle: LineStyle.Dashed, lastValueVisible: false, priceLineVisible: false, crosshairMarkerVisible: false });
  const markerSeries = createSeriesMarkers(candles);
  let priceLines: ReturnType<typeof candles.createPriceLine>[] = [];
  let first = true;
  chart.subscribeCrosshairMove(event => onHover(typeof event.time === 'number' ? event.time * 1000 : undefined));
  return {
    reset: () => chart.timeScale().fitContent(),
    update(rows: MarketBar[], next: PriceLine[], markers: TradeMarker[], trend: boolean) {
      const range = first ? null : chart.timeScale().getVisibleRange();
      levels = next.filter(line => Number.isFinite(line.price) && line.price > 0);
      const digits = precision(rows);
      candles.applyOptions({ priceFormat: { type: 'price', precision: digits, minMove: 10 ** -digits } });
      candles.setData(rows.map(b => ({ time: asTime(b.ts), open: b.o, high: b.h, low: b.l, close: b.c })));
      volume?.setData(rows.map(b => ({ time: asTime(b.ts), value: b.vol, color: (b.c >= b.o ? up : down) + '65' })));
      const ends = trend && trendEndpoints(rows);
      trendLine?.setData(ends ? [{ time: asTime(rows[0].ts), value: ends[0] },
        { time: asTime(rows[rows.length - 1].ts), value: ends[1] }] : []);
      priceLines.forEach(line => candles.removePriceLine(line));
      priceLines = levels.map(line => candles.createPriceLine({
        price: line.price, color: line.color, title: compact ? '' : line.label,
        lineWidth: 1, lineStyle: line.confirmed ? LineStyle.Solid : LineStyle.Dashed, axisLabelVisible: !compact,
      }));
      markerSeries.setMarkers([...markers].sort((a, b) => a.at - b.at).flatMap(marker => {
        const time = markerBucket(rows, marker.at);
        if (time === null) return [];
        return [{ time: asTime(time), text: marker.text, color: marker.color,
          position: marker.side === 'buy' ? 'belowBar' as const : 'aboveBar' as const,
          shape: marker.side === 'buy' ? 'arrowUp' as const : marker.side === 'sell' ? 'arrowDown' as const : 'circle' as const }];
      }));
      if (range && !compact && Number(range.to) > Number(range.from) && Number(range.to) >= asTime(rows[0].ts)) {
        chart.timeScale().setVisibleRange(range);
      } else chart.timeScale().fitContent();
      first = false;
    },
    destroy() { observer.disconnect(); markerSeries.detach(); chart.remove(); },
  };
}

export function MarketChart({ bars, compact = false, interval, lines = noLines, markers = noMarkers, trend = false }: Props) {
  const locale = useLanguage();
  const host = useRef<HTMLDivElement>(null);
  const plot = useRef<ReturnType<typeof createPlot>>();
  const [hover, setHover] = useState<number>();
  const rows = useMemo(() => normalizeBars(bars), [bars]);
  const empty = !rows.length;
  useLayoutEffect(() => {
    if (empty || !host.current) return;
    const current = createPlot(host.current, compact, interval, locale, setHover);
    plot.current = current;
    return () => { current.destroy(); plot.current = undefined; };
  }, [compact, interval, locale, empty]);
  useLayoutEffect(() => {
    if (rows.length) plot.current?.update(rows, lines, markers, trend);
  }, [rows, lines, markers, trend, compact, interval, locale]);
  if (empty) return <PanelState>{t('暂无K线数据')}</PanelState>;
  const bar = rows.find(row => row.ts === hover) ?? rows[rows.length - 1];
  const pct = (bar.c / bar.o - 1) * 100;
  const fmt = new Intl.NumberFormat(locale, { maximumSignificantDigits: 10 });
  return (
    <span className="block min-w-0">
      <span className={compact ? 'mb-2 flex flex-wrap gap-x-2 gap-y-1 text-[10px] tabular-nums' :
        'mb-2 flex flex-wrap items-center gap-x-4 gap-y-1 text-xs tabular-nums'}>
        <span className="whitespace-nowrap text-muted">{new Date(bar.ts).toLocaleString(locale,
          { month: '2-digit', day: '2-digit', hour: '2-digit', minute: '2-digit', hour12: false })}</span>
        <span className={pct >= 0 ? 'text-up' : 'text-down'}>{pct > 0 ? '+' : ''}{pct.toFixed(2)}%</span>
        <span className="whitespace-nowrap"><span className="text-muted">Vol </span>{fmt.format(bar.vol)}</span>
        {(['o', 'h', 'l', 'c'] as const).map(key => <span key={key} className="whitespace-nowrap">
          <span className="text-muted">{key.toUpperCase()} </span>{fmt.format(bar[key])}
        </span>)}
      </span>
      <span role="img" aria-label={compact ? t('K线图') : t('价格K线及成交量')}
        className={compact ? 'block h-[100px] touch-pan-y overflow-hidden' : 'block h-[300px] overflow-hidden sm:h-[410px]'}>
        <span ref={host} className="block h-full w-full" />
      </span>
      {!!lines.length && <span className="mt-2 flex flex-wrap gap-x-3 gap-y-1 text-[11px] tabular-nums text-muted">
        {lines.map(line => <span key={line.label} className="inline-flex items-center gap-1">
          <span className={'w-3 border-t ' + (line.confirmed ? '' : 'border-dashed')} style={{ borderColor: line.color }} />
          {line.label} {fmt.format(line.price)}
        </span>)}
      </span>}
      {!compact && <span className="mt-3 flex flex-wrap items-center justify-between gap-2">
        <Attribution />
        <button type="button" className="inline-flex items-center gap-1 text-xs text-muted hover:text-ink"
          onClick={() => plot.current?.reset()}><RotateCcw size={13} />{t('重置缩放')}</button>
      </span>}
    </span>
  );
}
