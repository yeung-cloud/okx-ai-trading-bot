export type MarketBar = { ts: number; o: number; h: number; l: number; c: number; vol: number };

export function normalizeBars(bars: MarketBar[]) {
  const unique = new Map<number, MarketBar>();
  for (const bar of bars) {
    const { ts, o, h, l, c, vol } = bar;
    if (![ts, o, h, l, c, vol].every(Number.isFinite) || ts <= 0 || vol < 0 || l <= 0
      || l > Math.min(o, c) || h < Math.max(o, c)) continue;
    unique.set(Math.floor(ts / 1000), bar);
  }
  return [...unique.values()].sort((a, b) => a.ts - b.ts);
}

export function trendEndpoints(bars: MarketBar[]): [number, number] | null {
  if (bars.length < 2) return null;
  const center = (bars.length - 1) / 2;
  const mean = bars.reduce((sum, row) => sum + row.c, 0) / bars.length;
  const cov = bars.reduce((sum, row, i) => sum + (i - center) * (row.c - mean), 0);
  const variance = bars.length * (bars.length ** 2 - 1) / 12;
  const change = center * cov / variance;
  return [mean - change, mean + change];
}

export function markerBucket(bars: MarketBar[], stamp: number) {
  const start = Math.floor(stamp / 60000) * 60000;
  return bars.some(bar => bar.ts === start) ? start : null;
}

export function precision(bars: MarketBar[]) {
  let places = 2;
  for (const bar of bars) {
    for (const p of [bar.o, bar.h, bar.l, bar.c]) {
      const [n, power] = p.toString().split('e');
      // Cap axis labels at eight significant digits so float noise cannot consume the plot.
      const decimals = (n.split('.')[1]?.length ?? 0) - Number(power ?? 0);
      places = Math.max(places, Math.min(decimals,7-Math.floor(Math.log10(p))));
    }
  }
  return Math.min(12, places);
}
