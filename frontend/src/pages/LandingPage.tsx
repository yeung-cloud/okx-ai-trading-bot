import { ArrowUpRight, Layers, ShieldCheck, Terminal, Zap } from 'lucide-react';
import { motion, useReducedMotion } from 'motion/react';
import { useState } from 'react';
import { BrandMark } from '../components/BrandMark';
import { LanguageSwitch } from '../components/LanguageSwitch';
import { t, useLanguage } from '../i18n';
import { cn } from '../lib/cn';

type LandingPageProps = {
  onOpenAuth: (mode: 'login' | 'register') => void;
};

type CandlePoint = { o: number; h: number; l: number; c: number };

type MarketSnapshot = {
  symbol: string;
  short: string;
  price: string;
  change: string;
  up: boolean;
  spread: string;
  depth: string;
  funding: string;
  regime: string;
  score: string;
  entryLabel: string;
  tpLabel: string;
  slLabel: string;
  entryPct: number;
  tpPct: number;
  slPct: number;
  candles: readonly CandlePoint[];
};

const MARKET_SNAPSHOTS: readonly MarketSnapshot[] = [
  {
    symbol: 'BTC-USDT-SWAP',
    short: 'BTC',
    price: '96,420.5',
    change: '+2.48%',
    up: true,
    spread: '0.8 bps',
    depth: '124万 USDT',
    funding: '+0.010%',
    regime: 'TREND',
    score: '86.4',
    entryLabel: '95,200',
    tpLabel: '97,800',
    slLabel: '94,250',
    entryPct: 58,
    tpPct: 18,
    slPct: 82,
    candles: [
      { o: 42, h: 48, l: 38, c: 45 },
      { o: 45, h: 47, l: 39, c: 41 },
      { o: 41, h: 52, l: 40, c: 50 },
      { o: 50, h: 56, l: 47, c: 54 },
      { o: 54, h: 55, l: 46, c: 48 },
      { o: 48, h: 59, l: 47, c: 57 },
      { o: 57, h: 63, l: 55, c: 61 },
      { o: 61, h: 64, l: 57, c: 59 },
      { o: 59, h: 69, l: 58, c: 67 },
      { o: 67, h: 74, l: 65, c: 72 },
      { o: 72, h: 76, l: 68, c: 70 },
      { o: 70, h: 82, l: 69, c: 79 },
      { o: 79, h: 86, l: 77, c: 84 },
      { o: 84, h: 89, l: 80, c: 86 },
    ],
  },
  {
    symbol: 'ETH-USDT-SWAP',
    short: 'ETH',
    price: '3,418.20',
    change: '+1.85%',
    up: true,
    spread: '1.1 bps',
    depth: '40.9万 USDT',
    funding: '+0.009%',
    regime: 'TREND',
    score: '79.2',
    entryLabel: '3,365',
    tpLabel: '3,495',
    slLabel: '3,328',
    entryPct: 60,
    tpPct: 22,
    slPct: 80,
    candles: [
      { o: 46, h: 50, l: 42, c: 44 },
      { o: 44, h: 49, l: 41, c: 48 },
      { o: 48, h: 54, l: 46, c: 53 },
      { o: 53, h: 55, l: 48, c: 50 },
      { o: 50, h: 57, l: 49, c: 56 },
      { o: 56, h: 62, l: 54, c: 60 },
      { o: 60, h: 63, l: 55, c: 57 },
      { o: 57, h: 66, l: 56, c: 64 },
      { o: 64, h: 70, l: 62, c: 68 },
      { o: 68, h: 71, l: 64, c: 66 },
      { o: 66, h: 75, l: 65, c: 73 },
      { o: 73, h: 79, l: 71, c: 77 },
      { o: 77, h: 81, l: 74, c: 76 },
      { o: 76, h: 83, l: 75, c: 80 },
    ],
  },
  {
    symbol: 'SOL-USDT-SWAP',
    short: 'SOL',
    price: '214.65',
    change: '+4.12%',
    up: true,
    spread: '2.4 bps',
    depth: '21.4万 USDT',
    funding: '+0.012%',
    regime: 'BREAKOUT',
    score: '84.6',
    entryLabel: '207.4',
    tpLabel: '221.5',
    slLabel: '205.0',
    entryPct: 62,
    tpPct: 16,
    slPct: 84,
    candles: [
      { o: 34, h: 39, l: 31, c: 37 },
      { o: 37, h: 41, l: 35, c: 39 },
      { o: 39, h: 43, l: 36, c: 38 },
      { o: 38, h: 46, l: 37, c: 45 },
      { o: 45, h: 53, l: 44, c: 51 },
      { o: 51, h: 56, l: 48, c: 50 },
      { o: 50, h: 61, l: 49, c: 59 },
      { o: 59, h: 67, l: 57, c: 65 },
      { o: 65, h: 70, l: 62, c: 64 },
      { o: 64, h: 76, l: 63, c: 74 },
      { o: 74, h: 81, l: 72, c: 79 },
      { o: 79, h: 84, l: 75, c: 78 },
      { o: 78, h: 88, l: 77, c: 86 },
      { o: 86, h: 92, l: 84, c: 90 },
    ],
  },
  {
    symbol: 'DOGE-USDT-SWAP',
    short: 'DOGE',
    price: '0.3842',
    change: '-1.36%',
    up: false,
    spread: '3.6 bps',
    depth: '9.4万 USDT',
    funding: '-0.004%',
    regime: 'RANGE',
    score: '72.0',
    entryLabel: '0.3890',
    tpLabel: '0.3740',
    slLabel: '0.3945',
    entryPct: 40,
    tpPct: 78,
    slPct: 22,
    candles: [
      { o: 74, h: 78, l: 69, c: 71 },
      { o: 71, h: 75, l: 66, c: 68 },
      { o: 68, h: 73, l: 65, c: 72 },
      { o: 72, h: 74, l: 64, c: 66 },
      { o: 66, h: 69, l: 60, c: 62 },
      { o: 62, h: 67, l: 60, c: 65 },
      { o: 65, h: 66, l: 56, c: 58 },
      { o: 58, h: 61, l: 53, c: 55 },
      { o: 55, h: 60, l: 52, c: 58 },
      { o: 58, h: 59, l: 49, c: 51 },
      { o: 51, h: 54, l: 45, c: 47 },
      { o: 47, h: 52, l: 45, c: 50 },
      { o: 50, h: 51, l: 42, c: 44 },
      { o: 44, h: 47, l: 38, c: 41 },
    ],
  },
];

const PIPELINE_STEPS = [
  { key: 'SCAN', label: '全市场扫描', status: 'ok' as const },
  { key: 'GATE', label: '硬风控门禁', status: 'ok' as const },
  { key: 'ORDER', label: '幂等下单', status: 'ok' as const },
  { key: 'SYNC', label: '账本对账', status: 'ok' as const },
] as const;

const TRACE_SCENARIOS = [
  {
    id: 'breakout',
    title: 'SOL-USDT-SWAP · 20M 结构突破与回踩确认',
    badge: 'TRADE · LONG',
    tone: 'up' as const,
    detail: 'V2 综合排序 84.6 · 价差 3.2 bps · 盘口深度 18,400 USDT · 止损距离 1.15% · 硬风控全部通过。',
  },
  {
    id: 'skip',
    title: 'ETH-USDT-SWAP · 高波动偏离均线，本轮观望',
    badge: 'SKIP · WATCH',
    tone: 'warning' as const,
    detail: '5M 连续上影线占比超限且距 EMA20 过远，Agent 放弃追高并记录反事实观察样本。',
  },
  {
    id: 'protect',
    title: 'BTC-USDT-SWAP · 浮盈回撤保护触发移动止损',
    badge: 'PROTECT · EXIT',
    tone: 'neutral' as const,
    detail: '账本确认首笔止盈成交后，确定性保护引擎自动上移止损至保本位之上，锁定净收益。',
  },
] as const;

const FAQ_ITEMS = [
  {
    q: 'Vektor 是什么？它和普通“喊单机器人”有什么区别？',
    a: 'Vektor 是面向 OKX USDT 永续合约的个人交易 Agent 平台。全市场扫描、流动性过滤、杠杆与止损门禁、订单对账全部由确定性量化引擎执行。AI 可提供带证据的异议和复盘意见，无法更改方向、仓位或开平仓。',
  },
  {
    q: '我的 OKX API 密钥和资金安全吗？',
    a: '所有用户的 OKX API Key、Secret 与 Passphrase 均使用 AES-GCM 加密存储，接口永不回显明文，且数据严格按登录账号隔离。建议在 OKX 后台关闭提现权限并配置 IP 白名单，同时先在模拟盘或只读模式验证流程。',
  },
  {
    q: '交易必须配置大模型吗？',
    a: '程序策略可以独立运行。如需 AI 研究和复盘，可配置个人模型并单独授权。模型不可用时，页面会标明缺失的意见。',
  },
  {
    q: '注册后需要几步才能开始使用？',
    a: '登录后可查看全市场候选与研究记录。模拟盘与实盘需分别登录并绑定各自的 OKX 账户，切换页面不会启动交易。',
  },
] as const;

function MiniKlineChart({ market }: { market: MarketSnapshot }) {
  const width = 600;
  const height = 176;
  const padX = 10;
  const rightAxisW = 94;
  const padY = 14;
  const plotW = width - padX - rightAxisW;
  const plotH = height - padY * 2;
  const step = plotW / market.candles.length;
  const bodyW = Math.max(10, Math.floor(step * 0.52));

  const yOf = (v: number) => padY + ((100 - v) / 100) * plotH;
  const lineY = (pct: number) => padY + (pct / 100) * plotH;

  return (
    <div className="relative overflow-hidden rounded-lg border border-white/[0.06] bg-[#090B0E] p-3">
      <div className="mb-2 flex flex-wrap items-center justify-between gap-2 text-[11px]">
        <div className="flex items-center gap-2">
          <span className="font-mono font-semibold text-[#F5F7FA]">{market.symbol}</span>
          <span className="rounded border border-white/10 bg-white/[0.04] px-1.5 py-0.5 font-mono text-[10px] text-[#8B949E]">
            15M · {market.regime}
          </span>
        </div>
        <div className="flex items-center gap-3 font-mono tabular-nums">
          <span className="text-[14px] font-semibold text-white">{market.price}</span>
          <span
            className={cn(
              'rounded px-1.5 py-0.5 text-[11px] font-semibold',
              market.up ? 'bg-[#0ECB81]/14 text-[#0ECB81]' : 'bg-[#F6465D]/14 text-[#F6465D]',
            )}
          >
            {market.change}
          </span>
        </div>
      </div>

      <svg
        viewBox={`0 0 ${width} ${height}`}
        className="h-[154px] w-full sm:h-[172px]"
        role="img"
        aria-label={`${market.symbol} 15M preview`}
      >
        {/* Horizontal subtle grid */}
        {[20, 45, 70, 92].map((g) => (
          <line
            key={g}
            x1={0}
            y1={lineY(g)}
            x2={width - rightAxisW + 4}
            y2={lineY(g)}
            stroke="rgba(255,255,255,0.05)"
            strokeWidth="1"
          />
        ))}

        {/* TP / Entry / SL reference lines */}
        <line
          x1={0}
          y1={lineY(market.tpPct)}
          x2={width - rightAxisW + 4}
          y2={lineY(market.tpPct)}
          stroke="#0ECB81"
          strokeOpacity="0.45"
          strokeDasharray="3 3"
          strokeWidth="1"
        />
        <line
          x1={0}
          y1={lineY(market.entryPct)}
          x2={width - rightAxisW + 4}
          y2={lineY(market.entryPct)}
          stroke="#EAECEF"
          strokeOpacity="0.4"
          strokeDasharray="2 3"
          strokeWidth="1"
        />
        <line
          x1={0}
          y1={lineY(market.slPct)}
          x2={width - rightAxisW + 4}
          y2={lineY(market.slPct)}
          stroke="#F6465D"
          strokeOpacity="0.45"
          strokeDasharray="3 3"
          strokeWidth="1"
        />

        {/* Candles */}
        {market.candles.map((c, idx) => {
          const cx = padX + idx * step + step / 2;
          const bullish = c.c >= c.o;
          const color = bullish ? '#0ECB81' : '#F6465D';
          const top = yOf(Math.max(c.o, c.c));
          const bottom = yOf(Math.min(c.o, c.c));
          const bodyH = Math.max(2.5, bottom - top);
          return (
            <g key={idx}>
              <line x1={cx} y1={yOf(c.h)} x2={cx} y2={yOf(c.l)} stroke={color} strokeWidth="1.6" strokeLinecap="round" />
              <rect x={cx - bodyW / 2} y={top} width={bodyW} height={bodyH} rx="1.5" fill={color} />
            </g>
          );
        })}

        {/* Right price level badges */}
        <g fontFamily="JetBrains Mono, monospace" fontSize="10.5" fontWeight="600">
          <rect x={width - rightAxisW + 8} y={lineY(market.tpPct) - 10} width="84" height="19" rx="4" fill="rgba(14,203,129,0.18)" />
          <text x={width - rightAxisW + 14} y={lineY(market.tpPct) + 3.5} fill="#0ECB81">
            TP {market.tpLabel}
          </text>

          <rect x={width - rightAxisW + 8} y={lineY(market.entryPct) - 10} width="84" height="19" rx="4" fill="rgba(234,236,239,0.14)" />
          <text x={width - rightAxisW + 14} y={lineY(market.entryPct) + 3.5} fill="#F5F7FA">
            IN {market.entryLabel}
          </text>

          <rect x={width - rightAxisW + 8} y={lineY(market.slPct) - 10} width="84" height="19" rx="4" fill="rgba(246,70,93,0.18)" />
          <text x={width - rightAxisW + 14} y={lineY(market.slPct) + 3.5} fill="#F6465D">
            SL {market.slLabel}
          </text>
        </g>
      </svg>

      {/* Bottom micro telemetry */}
      <div className="mt-2 grid grid-cols-2 gap-2 border-t border-white/[0.06] pt-2 font-mono text-[11px] sm:grid-cols-4">
        <div>
          <span className="text-[#5E6673]">SPREAD </span>
          <span className="tabular-nums text-[#EAECEF]">{market.spread}</span>
        </div>
        <div>
          <span className="text-[#5E6673]">DEPTH </span>
          <span className="tabular-nums text-[#EAECEF]">{market.depth}</span>
        </div>
        <div>
          <span className="text-[#5E6673]">FUNDING </span>
          <span className={cn('tabular-nums', market.funding.startsWith('-') ? 'text-[#F6465D]' : 'text-[#0ECB81]')}>
            {market.funding}
          </span>
        </div>
        <div className="sm:text-right">
          <span className="text-[#5E6673]">V2 </span>
          <span className="font-semibold tabular-nums text-[#F0B90B]">{market.score}</span>
        </div>
      </div>
    </div>
  );
}

export function LandingPage({ onOpenAuth }: LandingPageProps) {
  useLanguage();
  const reduce = useReducedMotion();
  const [selectedMarket, setSelectedMarket] = useState(0);
  const [activeScenario, setActiveScenario] = useState(0);

  const market = MARKET_SNAPSHOTS[selectedMarket] ?? MARKET_SNAPSHOTS[0];

  function scrollToSection(id: string) {
    if (id === 'top') {
      window.scrollTo({ top: 0, behavior: reduce ? 'auto' : 'smooth' });
      return;
    }
    const target = document.getElementById(id);
    if (target) {
      target.scrollIntoView({ behavior: reduce ? 'auto' : 'smooth', block: 'start' });
    }
  }

  return (
    <div id="top" className="min-h-dvh overflow-x-clip bg-[#0B0E11] text-[#EAECEF]">
      {/* Sticky Top Trading Bar — Zero Blue */}
      <header className="sticky top-0 z-30 border-b border-white/[0.08] bg-[#0B0E11]/92 backdrop-blur-md">
        <div className="mx-auto flex h-14 w-full max-w-[1360px] items-center justify-between gap-3 px-4 sm:px-8">
          <button
            type="button"
            onClick={() => scrollToSection('top')}
            className="flex items-center gap-2.5 text-[#EAECEF] no-underline"
          >
            <BrandMark tone="light" size={28} />
            <span className="text-[16px] font-semibold tracking-[-0.02em] text-white">Vektor</span>
            <span className="hidden rounded border border-white/12 bg-white/[0.04] px-1.5 py-0.5 font-mono text-[10px] font-medium uppercase tracking-wider text-[#8B949E] sm:inline-block">
              PERP TERMINAL
            </span>
          </button>

          <div className="flex items-center gap-2 sm:gap-3">
            <button
              type="button"
              onClick={() => scrollToSection('workflow')}
              className="hidden text-[13px] font-medium text-[#8B949E] transition-colors hover:text-white md:inline"
            >
              {t('工作流')}
            </button>
            <button
              type="button"
              onClick={() => scrollToSection('trace')}
              className="hidden text-[13px] font-medium text-[#8B949E] transition-colors hover:text-white md:inline"
            >
              {t('执行轨迹')}
            </button>
            <button
              type="button"
              onClick={() => scrollToSection('faq')}
              className="hidden text-[13px] font-medium text-[#8B949E] transition-colors hover:text-white md:inline"
            >
              {t('常见问题')}
            </button>
            <div className="text-[#8B949E] [&_button]:text-[#8B949E] [&_button:hover]:bg-white/8 [&_button:hover]:text-white">
              <LanguageSwitch />
            </div>
            <button
              type="button"
              onClick={() => onOpenAuth('login')}
              className="h-9 rounded-lg border border-white/14 px-3.5 text-[13px] font-medium text-[#EAECEF] transition-colors hover:border-white/28 hover:bg-white/[0.06]"
            >
              {t('登录')}
            </button>
            <button
              type="button"
              onClick={() => onOpenAuth('register')}
              className="h-9 rounded-lg bg-[#F5F7FA] px-3.5 text-[13px] font-semibold text-[#0B0E11] transition-all hover:bg-white active:scale-[0.98]"
            >
              {t('免费开始')}
            </button>
          </div>
        </div>
      </header>

      {/* 1. Hero — Asymmetric Dual-Column Terminal Showcase (Zero Blue) */}
      <section className="relative overflow-hidden border-b border-white/[0.08] bg-[#0B0E11]">
        <div
          className="pointer-events-none absolute inset-0"
          style={{
            background:
              'radial-gradient(48% 54% at 78% 24%, rgba(14, 203, 129, 0.11) 0%, rgba(11, 14, 17, 0) 70%), radial-gradient(40% 42% at 14% 20%, rgba(255, 255, 255, 0.045) 0%, rgba(11, 14, 17, 0) 68%)',
          }}
        />
        <div className="terminal-grid-bg pointer-events-none absolute inset-0 opacity-65" />

        <div className="relative z-10 mx-auto max-w-[1360px] px-4 pb-12 pt-8 sm:px-8 sm:pb-16 sm:pt-12">
          <div className="grid items-center gap-8 lg:grid-cols-[minmax(0,0.88fr)_minmax(0,1.12fr)] lg:gap-10">
            {/* Left: Crisp Institutional Pitch & Direct Actions */}
            <motion.div
              initial={reduce ? false : { opacity: 0, y: 10 }}
              animate={{ opacity: 1, y: 0 }}
              transition={{ duration: 0.35, ease: [0.22, 1, 0.36, 1] }}
            >
              <span className="inline-flex items-center gap-2 rounded-md border border-[#0ECB81]/28 bg-[#0ECB81]/10 px-2.5 py-1 font-mono text-[11px] font-medium text-[#0ECB81]">
                <span className="size-1.5 rounded-full bg-[#0ECB81]" />
                {t('OKX 永续合约 · 确定性交易终端')}
              </span>

              <h1 className="mt-4 text-[34px] font-semibold leading-[1.12] tracking-[-0.03em] text-white sm:text-[46px]">
                {t('Vektor 量化交易终端')}
              </h1>

              <p className="mt-3.5 max-w-[480px] text-[14px] leading-[1.7] text-[#8B949E] sm:text-[15px]">
                {t('为重视纪律的交易者而造。共享全市场量化扫描与硬风控底座，程序按规则执行交易，AI 记录异议，每次决策都有据可查。')}
              </p>

              <div className="mt-6 flex flex-wrap items-center gap-3">
                <button
                  type="button"
                  onClick={() => onOpenAuth('register')}
                  className="inline-flex h-11 items-center gap-2 rounded-lg bg-[#F5F7FA] px-5 text-[14px] font-semibold text-[#0B0E11] shadow-[0_6px_22px_rgba(255,255,255,0.12)] transition-all hover:bg-white active:scale-[0.98]"
                >
                  {t('创建个人账号')}
                  <ArrowUpRight size={16} />
                </button>
                <button
                  type="button"
                  onClick={() => onOpenAuth('login')}
                  className="inline-flex h-11 items-center gap-2 rounded-lg border border-[#28303D] bg-[#12161C] px-5 text-[14px] font-medium text-[#EAECEF] transition-colors hover:border-white/25 hover:bg-[#171D26]"
                >
                  {t('登录控制台')}
                </button>
              </div>

              {/* Core Risk Guardrail Strip */}
              <div className="mt-7 grid grid-cols-3 gap-2 border-t border-white/[0.08] pt-5 sm:gap-3.5">
                <div className="rounded-lg border border-white/[0.06] bg-[#11151B]/85 px-2.5 py-2.5 sm:px-3">
                  <div className="whitespace-nowrap font-mono text-[12.5px] font-semibold tabular-nums text-[#0ECB81] sm:text-[16px]">DEMO / LIVE</div>
                  <div className="mt-0.5 text-[11px] leading-4 text-[#8B949E]">{t('双盘独立隔离')}</div>
                </div>
                <div className="rounded-lg border border-white/[0.06] bg-[#11151B]/85 px-2.5 py-2.5 sm:px-3">
                  <div className="whitespace-nowrap font-mono text-[12.5px] font-semibold tabular-nums text-white sm:text-[16px]">AES-GCM</div>
                  <div className="mt-0.5 text-[11px] leading-4 text-[#8B949E]">{t('密钥加密永不回显')}</div>
                </div>
                <div className="rounded-lg border border-white/[0.06] bg-[#11151B]/85 px-2.5 py-2.5 sm:px-3">
                  <div className="whitespace-nowrap font-mono text-[12.5px] font-semibold tabular-nums text-[#F0B90B] sm:text-[16px]">100% PIT</div>
                  <div className="mt-0.5 text-[11px] leading-4 text-[#8B949E]">{t('防前视确定性风控')}</div>
                </div>
              </div>
            </motion.div>

            {/* Right: Enlarged Interactive Terminal Board with Mini K-Line + Live Execution Pipeline */}
            <motion.div
              initial={reduce ? false : { opacity: 0, y: 14 }}
              animate={{ opacity: 1, y: 0 }}
              transition={{ duration: 0.4, delay: 0.04, ease: [0.22, 1, 0.36, 1] }}
              className="rounded-xl border border-[#252C37] bg-[#11151B] shadow-[0_24px_64px_rgba(0,0,0,0.58)]"
            >
              {/* Terminal Chrome Header */}
              <div className="flex flex-wrap items-center justify-between gap-2 rounded-t-xl border-b border-white/[0.08] bg-[#0D1015] px-4 py-2.5">
                <div className="flex items-center gap-2 text-[12px] font-medium text-[#EAECEF]">
                  <Terminal size={14} className="text-[#0ECB81]" />
                  <span className="font-mono font-semibold">VEKTOR · OKX SWAP</span>
                </div>
                <span className="rounded bg-[#F0B90B]/10 px-2 py-1 text-[11px] font-medium text-[#F0B90B]">
                  {t('演示数据 · 非实时行情')}
                </span>
              </div>

              {/* Contract Selector Tabs */}
              <div className="grid grid-cols-2 gap-1.5 border-b border-white/[0.06] bg-[#0E1218] p-2 sm:grid-cols-4">
                {MARKET_SNAPSHOTS.map((row, idx) => {
                  const active = idx === selectedMarket;
                  return (
                    <button
                      key={row.symbol}
                      type="button"
                      onClick={() => setSelectedMarket(idx)}
                      className={cn(
                        'rounded-lg border px-2.5 py-2 text-left transition-colors',
                        active
                          ? 'border-white/22 bg-[#161C24] text-white'
                          : 'border-transparent bg-transparent text-[#8B949E] hover:border-white/10 hover:bg-white/[0.03]',
                      )}
                    >
                      <div className="flex items-center justify-between gap-1 font-mono text-[11px]">
                        <span className="font-semibold text-[#EAECEF]">{row.short}</span>
                        <span className={cn('font-semibold tabular-nums', row.up ? 'text-[#0ECB81]' : 'text-[#F6465D]')}>
                          {row.change}
                        </span>
                      </div>
                      <div className="mt-0.5 font-mono text-[12px] font-semibold tabular-nums text-[#C9D1D9]">
                        {row.price}
                      </div>
                    </button>
                  );
                })}
              </div>

              {/* Body: Mini K-Line + Execution & Risk Pipeline */}
              <div className="space-y-3 p-3.5 sm:p-4">
                <MiniKlineChart market={market} />

                <div className="grid gap-2.5 sm:grid-cols-2">
                  {/* Hard Risk Gate */}
                  <div className="rounded-lg border border-white/[0.06] bg-[#090B0E] p-3">
                    <div className="flex items-center justify-between text-[11px] text-[#8B949E]">
                      <span>{t('风控规则示例')}</span>
                    </div>
                    <div className="mt-1.5 font-mono text-[12px] tabular-nums text-[#EAECEF]">
                      {t('单笔风险预算 1.0% · 强制挂保护单')}
                    </div>
                    <div className="mt-1 text-[11px] text-[#5E6673]">
                      {t('账户锁串行校验 · 下单前实时复核余额与持仓')}
                    </div>
                  </div>

                  {/* Execution Pipeline */}
                  <div className="rounded-lg border border-white/[0.06] bg-[#090B0E] p-3">
                    <div className="flex items-center justify-between text-[11px] text-[#8B949E]">
                      <span>{t('执行流程示例')}</span>
                      <span className="font-mono font-semibold text-[#EAECEF]">WS + REST</span>
                    </div>
                    <div className="mt-2 grid grid-cols-4 gap-1 font-mono text-[10px]">
                      {PIPELINE_STEPS.map((step) => (
                        <div
                          key={step.key}
                          className="rounded border border-[#0ECB81]/25 bg-[#0ECB81]/8 px-1.5 py-1 text-center text-[#0ECB81]"
                          title={t(step.label)}
                        >
                          {step.key}
                        </div>
                      ))}
                    </div>
                    <div className="mt-1.5 text-[11px] text-[#5E6673]">
                      {t('未知单先对账 · 严禁盲目重发')}
                    </div>
                  </div>
                </div>
              </div>
            </motion.div>
          </div>
        </div>
      </section>

      {/* 2. Compact Architecture Pillars */}
      <section id="workflow" className="border-b border-white/[0.08] bg-[#0B0E11] py-12 sm:py-16">
        <div className="mx-auto max-w-[1360px] px-4 sm:px-8">
          <div className="flex flex-col justify-between gap-4 md:flex-row md:items-end">
            <div className="max-w-[680px]">
              <p className="font-mono text-[11px] font-semibold uppercase tracking-wider text-[#0ECB81]">
                {t('我们的交易哲学')}
              </p>
              <h2 className="mt-2 text-[22px] font-semibold leading-[1.28] tracking-[-0.02em] text-white sm:text-[30px]">
                {t('交易不该是情绪与盯盘的消耗战。让量化引擎守住风险底线，让你的 Agent 冷静执行每一次判断。')}
              </h2>
            </div>
            <div className="font-mono text-[11px] uppercase tracking-wider text-[#5E6673]">
              DETERMINISTIC CORE · BYOK LLM
            </div>
          </div>

          <div className="mt-7 grid gap-4 md:grid-cols-3">
            {/* Card 1 */}
            <div className="flex flex-col justify-between rounded-xl border border-[#232A34] bg-[#11151B] p-5">
              <div>
                <span className="inline-grid size-8 place-items-center rounded-lg border border-white/10 bg-white/[0.05] text-white">
                  <Zap size={16} />
                </span>
                <h3 className="mt-3.5 text-[16px] font-semibold text-white">
                  {t('先有确定性量化，再有 AI 思考')}
                </h3>
                <p className="mt-2 text-[13px] leading-6 text-[#8B949E]">
                  {t('程序评估量价、流动性、资金费率和风险预算。研究模块独立核验证据，保留支持理由、最强反方理由与失效条件。')}
                </p>
              </div>
              <div className="mt-4 flex flex-wrap gap-1.5 border-t border-white/[0.06] pt-3.5 text-[11px]">
                <span className="rounded bg-[#0ECB81]/12 px-2 py-0.5 font-medium text-[#0ECB81]">{t('确定性风控优先')}</span>
                <span className="rounded bg-white/[0.06] px-2 py-0.5 text-[#8B949E]">{t('零幻觉数值校验')}</span>
                <span className="rounded bg-white/[0.06] px-2 py-0.5 text-[#8B949E]">{t('支持全链路复盘')}</span>
              </div>
            </div>

            {/* Card 2 */}
            <div className="flex flex-col justify-between rounded-xl border border-[#232A34] bg-[#11151B] p-5">
              <div>
                <span className="inline-grid size-8 place-items-center rounded-lg border border-[#0ECB81]/25 bg-[#0ECB81]/10 text-[#0ECB81]">
                  <ShieldCheck size={16} />
                </span>
                <h3 className="mt-3.5 text-[16px] font-semibold text-white">
                  {t('你的密钥，你的大模型，完全隔离')}
                </h3>
                <p className="mt-2 text-[13px] leading-6 text-[#8B949E]">
                  {t('开放注册后，每位用户独立绑定自己的 OKX API 密钥与 OpenAI 兼容大模型 API（BYOK）。所有密钥经 AES-GCM 加密存储，账本、持仓与额度彼此彻底隔离。')}
                </p>
              </div>
              <div className="mt-4 grid grid-cols-2 gap-2 border-t border-white/[0.06] pt-3.5 font-mono text-[11px]">
                <div className="rounded-lg border border-white/[0.08] bg-[#090B0E] px-2.5 py-1.5 text-[#EAECEF]">
                  OKX · AES-GCM
                </div>
                <div className="rounded-lg border border-[#0ECB81]/25 bg-[#0ECB81]/8 px-2.5 py-1.5 text-[#0ECB81]">
                  LLM · BYOK
                </div>
              </div>
            </div>

            {/* Card 3 */}
            <div className="flex flex-col justify-between rounded-xl border border-[#232A34] bg-[#11151B] p-5">
              <div>
                <span className="inline-grid size-8 place-items-center rounded-lg border border-[#F0B90B]/25 bg-[#F0B90B]/10 text-[#F0B90B]">
                  <Layers size={16} />
                </span>
                <h3 className="mt-3.5 text-[16px] font-semibold text-white">
                  {t('从只读观察，到纪律化自动执行')}
                </h3>
                <p className="mt-2 text-[13px] leading-6 text-[#8B949E]">
                  {t('不必一开始就交出实盘权限。你可以先观察选币与模拟表现，再启用人工确认下单，确认策略贴合预期后再逐步放开自动化执行。')}
                </p>
              </div>
              <div className="mt-4 space-y-1.5 border-t border-white/[0.06] pt-3.5 text-[12px]">
                <div className="flex items-center justify-between text-[#8B949E]">
                  <span className="font-mono text-[11px]">01 · PAPER</span>
                  <span>{t('只读与模拟观察')}</span>
                </div>
                <div className="flex items-center justify-between text-[#8B949E]">
                  <span className="font-mono text-[11px]">02 · MANUAL</span>
                  <span>{t('人工复核确认')}</span>
                </div>
                <div className="flex items-center justify-between text-[#0ECB81]">
                  <span className="font-mono text-[11px] font-semibold">03 · AUTO</span>
                  <span className="font-medium">{t('硬风控自动执行')}</span>
                </div>
              </div>
            </div>
          </div>
        </div>
      </section>

      {/* 3. Interactive Decision Trace + Compact 2x2 FAQ */}
      <section id="trace" className="border-b border-white/[0.08] bg-[#0D1015] py-12 sm:py-16">
        <div className="mx-auto max-w-[1360px] px-4 sm:px-8">
          <div className="grid gap-8 lg:grid-cols-[minmax(0,0.95fr)_minmax(0,1.05fr)]">
            {/* Trace Column */}
            <div>
              <p className="font-mono text-[11px] font-semibold uppercase tracking-wider text-[#8B949E]">
                DECISION TRACE
              </p>
              <h2 className="mt-2 text-[22px] font-semibold tracking-[-0.02em] text-white sm:text-[26px]">
                {t('看得见的每一次判断')}
              </h2>
              <p className="mt-2 text-[13px] text-[#8B949E]">
                {t('点击下方场景，预览 Agent 从信号筛选到风控落单的透明轨迹。')}
              </p>

              <div className="mt-5 grid gap-2.5">
                {TRACE_SCENARIOS.map((item, idx) => {
                  const isActive = idx === activeScenario;
                  return (
                    <button
                      key={item.id}
                      type="button"
                      onClick={() => setActiveScenario(idx)}
                      className={cn(
                        'flex w-full items-start justify-between gap-3 rounded-xl border px-4 py-3 text-left transition-all',
                        isActive
                          ? 'border-white/25 bg-[#151A22] text-white shadow-[0_8px_24px_rgba(0,0,0,0.32)]'
                          : 'border-white/[0.06] bg-[#0B0E11] text-[#8B949E] hover:border-white/14 hover:text-[#EAECEF]',
                      )}
                    >
                      <div className="min-w-0">
                        <div className="flex flex-wrap items-center gap-2">
                          <span
                            className={cn(
                              'rounded px-2 py-0.5 font-mono text-[10px] font-semibold',
                              item.tone === 'up'
                                ? 'bg-[#0ECB81]/14 text-[#0ECB81]'
                                : item.tone === 'warning'
                                  ? 'bg-[#F0B90B]/14 text-[#F0B90B]'
                                  : 'bg-white/10 text-[#EAECEF]',
                            )}
                          >
                            {item.badge}
                          </span>
                          <span className="truncate text-[13px] font-medium">{t(item.title)}</span>
                        </div>
                        {isActive ? (
                          <p className="mt-2 text-[12.5px] leading-6 text-[#8B949E]">
                            {t(item.detail)}
                          </p>
                        ) : null}
                      </div>
                      <ArrowUpRight size={15} className={cn('mt-0.5 shrink-0', isActive ? 'text-[#0ECB81]' : 'text-[#5E6673]')} />
                    </button>
                  );
                })}
              </div>
            </div>

            {/* FAQ Column */}
            <div id="faq">
              <p className="font-mono text-[11px] font-semibold uppercase tracking-wider text-[#8B949E]">
                SECURITY &amp; FAQ
              </p>
              <h2 className="mt-2 text-[22px] font-semibold tracking-[-0.02em] text-white sm:text-[26px]">
                {t('常见问题')}
              </h2>
              <div className="mt-5 grid gap-3 sm:grid-cols-2">
                {FAQ_ITEMS.map((item) => (
                  <div key={item.q} className="rounded-xl border border-[#232A34] bg-[#11151B] p-4">
                    <h3 className="text-[14px] font-semibold leading-5 text-white">{t(item.q)}</h3>
                    <p className="mt-2 text-[12.5px] leading-5 text-[#8B949E]">{t(item.a)}</p>
                  </div>
                ))}
              </div>
            </div>
          </div>
        </div>
      </section>

      {/* 4. Compact Institutional Footer */}
      <footer className="bg-[#07090C] text-[#EAECEF]">
        <div className="mx-auto flex max-w-[1360px] flex-col items-start justify-between gap-5 px-4 py-10 sm:px-8 md:flex-row md:items-center">
          <div>
            <h2 className="text-[22px] font-semibold tracking-[-0.02em] text-white sm:text-[26px]">
              {t('开启你的纪律化交易 Agent')}
            </h2>
            <p className="mt-1.5 text-[13px] text-[#8B949E]">
              {t('绑定当前盘的 OKX 账户，在交易台中查看每一次入场与风控记录。')}
            </p>
          </div>
          <div className="flex w-full flex-col gap-2.5 sm:w-auto sm:flex-row">
            <button
              type="button"
              onClick={() => onOpenAuth('register')}
              className="h-10 rounded-lg bg-[#F5F7FA] px-5 text-[13px] font-semibold text-[#0B0E11] transition-all hover:bg-white active:scale-[0.98]"
            >
              {t('立即注册体验')}
            </button>
            <button
              type="button"
              onClick={() => onOpenAuth('login')}
              className="h-10 rounded-lg border border-[#28303D] bg-[#12161C] px-5 text-[13px] font-medium text-[#EAECEF] transition-colors hover:bg-[#181E27]"
            >
              {t('已有账号？登录')}
            </button>
          </div>
        </div>
        <div className="mx-auto flex max-w-[1360px] flex-col items-center justify-between gap-2 border-t border-white/[0.06] px-4 py-4 font-mono text-[11px] text-[#5E6673] sm:flex-row sm:px-8">
          <span>Vektor · Disciplined Perpetual Trading</span>
          <span>© 2026 Vektor</span>
        </div>
      </footer>
    </div>
  );
}
