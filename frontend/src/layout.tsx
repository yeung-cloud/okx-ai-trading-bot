import {
  Activity,
  Bookmark,
  Bot,
  CandlestickChart,
  ChartNoAxesCombined,
  ChartColumn,
  ClipboardList,
  History,
  Gauge,
  FlaskConical,
  KeyRound,
  Radar,
  LayoutDashboard,
  ListChecks,
  LockKeyhole,
  Menu,
  ScrollText,
  Settings2,
  Timer,
  UserRound,
  Wallet,
  Waypoints,
} from 'lucide-react';
import { useState, type ReactNode } from 'react';
import { useGetIdentity, useLogout } from 'react-admin';
import { NavLink, useLocation, useNavigate } from 'react-router-dom';
import { BrandMark } from './components/BrandMark';
import { LanguageSwitch } from './components/LanguageSwitch';
import { RuntimeStatusBar } from './components/RuntimeStatusBar';
import { ThemeToggle } from './components/ThemeToggle';
import { t, useLanguage } from './i18n';
import { cn } from './lib/cn';

const trade = [
  { to: '/', label: '总览', icon: LayoutDashboard, end: true },
  { to: '/agents', label: '我的 Agent', icon: Bot },
  { to: '/fund', label: 'AI 量化基金', icon: ChartNoAxesCombined },
  { to: '/radar', label: '市场雷达', icon: Radar },
  { to: '/contractCandidates', label: 'OKX合约', icon: CandlestickChart },
  { to: '/positions', label: '当前持仓', icon: Wallet },
  { to: '/currentOkxOrders', label: '当前委托/保护单', icon: Timer },
];

const review = [
  { to: '/decisions', label: '决策中心', icon: ClipboardList },
  { to: '/performance', label: '绩效分析', icon: ChartColumn },
  { to: '/replay', label: '交易复盘', icon: History },
  { to: '/shadow', label: '影子研究', icon: FlaskConical },
  { to: '/latency', label: '交易性能监控', icon: Gauge },
  { to: '/autoTradeRecords', label: '自动交易记录', icon: Activity },
  { to: '/autoTradeLifecycle', label: '生命周期', icon: Waypoints },
  { to: '/closePositionRecords', label: '平仓记录', icon: Bookmark },
];

const system = [
  { to: '/account-binding', label: '账号绑定', icon: KeyRound },
  { to: '/llm-settings', label: '大模型 API', icon: Bot },
  { to: '/security', label: '账号安全', icon: UserRound },
  { to: '/system-control', label: '系统控制', icon: Settings2 },
];

function Brand() {
  return (
    <div className="mb-6 flex h-9 items-center gap-2.5 px-2">
      <BrandMark tone="forest" size={26} />
      <div className="min-w-0 leading-none">
        <b className="block font-serif text-[17px] font-medium tracking-[-0.02em] text-ink">Quant Desk</b>
      </div>
    </div>
  );
}

function NavItem({ to, label, icon: Icon, end = false, onClick }: { to: string; label: string; icon: typeof LayoutDashboard; end?: boolean; onClick?: () => void }) {
  return (
    <NavLink
      to={to}
      end={end}
      onClick={onClick}
      className={({ isActive }) => cn(
        'flex h-9 items-center gap-2.5 whitespace-nowrap rounded-full px-3 text-[13px] leading-[18px] transition-colors',
        isActive ? 'bg-accent-soft font-semibold text-accent-ink' : 'text-ink/80 hover:bg-sunken',
      )}
    >
      {({ isActive }) => (
        <>
          <Icon size={15} strokeWidth={1.7} className={isActive ? 'text-accent-ink' : 'text-muted'} />
          {t(label)}
        </>
      )}
    </NavLink>
  );
}

function NavGroups({ onNavigate }: { onNavigate?: () => void }) {
  useLanguage();
  return (
    <nav className="flex flex-col" aria-label={t('主导航')}>
      <p className="mb-1.5 mt-0 px-2 text-[12px] font-medium leading-4 text-muted">{t('交易')}</p>
      {trade.map((item) => <NavItem key={item.to} {...item} onClick={onNavigate} />)}
      <p className="mb-1.5 mt-[18px] px-2 text-[12px] font-medium leading-4 text-muted">{t('复盘')}</p>
      {review.map((item) => <NavItem key={item.to} {...item} onClick={onNavigate} />)}
      <p className="mb-1.5 mt-[18px] px-2 text-[12px] font-medium leading-4 text-muted">{t('系统')}</p>
      {system.map((item) => <NavItem key={item.to} {...item} onClick={onNavigate} />)}
    </nav>
  );
}

function UserMenu() {
  useLanguage();
  const { data } = useGetIdentity();
  const logout = useLogout();
  const navigate = useNavigate();
  const [open, setOpen] = useState(false);
  const name = data?.fullName || 'admin';
  return (
    <div className="relative">
      <button type="button" className="flex items-center gap-2 text-[13px] font-medium" onClick={() => setOpen((value) => !value)} aria-expanded={open}>
        <span className="grid size-6 place-items-center rounded-full bg-[#E5E8EF] text-[11px] font-semibold text-ink dark:bg-sunken dark:text-ink">{String(name).slice(0, 1).toUpperCase()}</span>
        <span className="hidden sm:inline">{name}</span>
      </button>
      {open ? (
        <>
          <button type="button" className="fixed inset-0 z-30 cursor-default" aria-label={t('关闭')} onClick={() => setOpen(false)} />
          <div className="absolute right-0 top-9 z-40 w-40 rounded-xl bg-raised p-1 shadow-[0_1px_1px_rgba(16,20,28,0.05),0_16px_40px_rgba(16,20,28,0.12)]">
            <button type="button" className="flex h-9 w-full items-center gap-2 rounded-lg px-2 text-left text-[13px] hover:bg-sunken" onClick={() => { setOpen(false); navigate('/security'); }}>
              <LockKeyhole size={14} /> {t('账号安全')}
            </button>
            <button type="button" className="flex h-9 w-full items-center rounded-lg px-2 text-left text-[13px] hover:bg-sunken" onClick={() => void logout({ explicit: true })}>
              {t('退出登录')}
            </button>
          </div>
        </>
      ) : null}
    </div>
  );
}

function Sidebar({ onNavigate }: { onNavigate?: () => void }) {
  return (
    <aside className="min-h-full px-3 pb-4 pt-5">
      <Brand />
      <NavGroups onNavigate={onNavigate} />
    </aside>
  );
}

function MobileNav() {
  useLanguage();
  const location = useLocation();
  const navigate = useNavigate();
  const [more, setMore] = useState(false);
  const main = [
    { label: '总览', path: '/', icon: LayoutDashboard },
    { label: 'Agent', path: '/agents', icon: Bot },
    { label: '机会', path: '/contractCandidates', icon: CandlestickChart },
    { label: '持仓', path: '/positions', icon: Wallet },
  ];
  const moreItems = [
    { label: 'AI 量化基金', path: '/fund', icon: ChartNoAxesCombined },
    { label: '当前委托/保护单', path: '/currentOkxOrders', icon: Timer },
    { label: '市场雷达', path: '/radar', icon: Radar },
    { label: '决策中心', path: '/decisions', icon: ClipboardList },
    { label: '绩效分析', path: '/performance', icon: ChartColumn },
    { label: '交易复盘', path: '/replay', icon: History },
    { label: '影子研究', path: '/shadow', icon: FlaskConical },
    { label: '交易性能监控', path: '/latency', icon: Gauge },
    { label: '自动交易记录', path: '/autoTradeRecords', icon: Activity },
    { label: '生命周期', path: '/autoTradeLifecycle', icon: Waypoints },
    { label: '平仓记录', path: '/closePositionRecords', icon: Bookmark },
    { label: '账户与风控', path: '/account-risk', icon: ScrollText },
    { label: '账号绑定', path: '/account-binding', icon: KeyRound },
    { label: '大模型 API', path: '/llm-settings', icon: Bot },
    { label: '账号安全', path: '/security', icon: UserRound },
    { label: '系统控制', path: '/system-control', icon: Settings2 },
  ] as const;
  const moreActive = moreItems.some((item) => location.pathname === item.path);
  return (
    <>
      <nav className="fixed inset-x-0 bottom-0 z-40 border-t border-line bg-canvas/92 pb-[env(safe-area-inset-bottom)] shadow-[0_-4px_24px_rgba(16,20,28,0.06)] backdrop-blur-md md:hidden" aria-label={t('主导航')}>
        <div className="grid h-[62px] grid-cols-5 px-1">
          {main.map((item) => {
            const active = location.pathname === item.path;
            const Icon = item.icon;
            return (
              <button
                key={item.path}
                type="button"
                className={cn(
                  'flex flex-col items-center justify-center gap-0.5 text-[11px] font-medium transition-transform active:scale-95',
                  active ? 'text-accent-ink' : 'text-muted',
                )}
                onClick={() => navigate(item.path)}
              >
                <span className={cn('grid h-7 w-11 place-items-center rounded-full transition-colors', active && 'bg-accent-soft')}>
                  <Icon size={18} strokeWidth={active ? 2 : 1.7} />
                </span>
                <span className="leading-none">{t(item.label)}</span>
              </button>
            );
          })}
          <button
            type="button"
            className={cn(
              'flex flex-col items-center justify-center gap-0.5 text-[11px] font-medium transition-transform active:scale-95',
              moreActive ? 'text-accent-ink' : 'text-muted',
            )}
            onClick={() => setMore(true)}
          >
            <span className={cn('grid h-7 w-11 place-items-center rounded-full transition-colors', moreActive && 'bg-accent-soft')}>
              <ListChecks size={18} strokeWidth={moreActive ? 2 : 1.7} />
            </span>
            <span className="leading-none">{t('更多')}</span>
          </button>
        </div>
      </nav>
      {more ? (
        <div className="fixed inset-0 z-50 md:hidden">
          <button type="button" className="absolute inset-0 bg-[var(--overlay)] backdrop-blur-[2px]" aria-label={t('关闭')} onClick={() => setMore(false)} />
          <div className="absolute inset-x-0 bottom-0 max-h-[82dvh] overflow-auto rounded-t-[24px] border-t border-line bg-raised px-3 pb-[calc(20px+env(safe-area-inset-bottom))] pt-2.5 shadow-[0_-12px_40px_rgba(0,0,0,0.2)]">
            <div className="mx-auto mb-3 h-1 w-10 rounded-full bg-line-strong" />
            <p className="px-2 pb-2 text-[13px] font-semibold text-muted">{t('更多功能')}</p>
            <div className="grid grid-cols-1 gap-0.5">
              {moreItems.map(({ label, path, icon: Icon }) => {
                const active = location.pathname === path;
                return (
                  <button
                    key={path}
                    type="button"
                    className={cn(
                      'flex h-11 w-full items-center gap-3 rounded-xl px-3 text-left text-[14px] font-medium transition-colors',
                      active ? 'bg-accent-soft text-accent-ink' : 'text-ink hover:bg-sunken',
                    )}
                    onClick={() => { setMore(false); navigate(path); }}
                  >
                    <Icon size={16} strokeWidth={1.7} className={active ? 'text-accent-ink' : 'text-muted'} />
                    {t(label)}
                  </button>
                );
              })}
            </div>
          </div>
        </div>
      ) : null}
    </>
  );
}

export const appIcons = {
  contract: CandlestickChart,
  pending: Timer,
  autoTrade: ScrollText,
  lifecycle: Waypoints,
  okxOrders: ListChecks,
};

export function AppLayout({ children }: { children?: ReactNode }) {
  const [drawer, setDrawer] = useState(false);
  return (
    <div className="min-h-dvh bg-canvas text-ink">
      <div className="md:grid md:min-h-dvh md:grid-cols-[228px_minmax(0,1fr)]">
        <div className="sticky top-0 hidden h-dvh overflow-y-auto border-r border-line bg-canvas md:block">
          <Sidebar />
        </div>
        <div className="min-w-0 pb-20 md:pb-0">
          <header className="sticky top-0 z-20 flex h-[54px] items-center justify-end gap-0.5 border-b border-line bg-canvas/90 px-3 backdrop-blur-md sm:gap-3.5 sm:px-8 md:px-9">
            <button type="button" className="mr-auto inline-flex shrink-0 items-center gap-2 whitespace-nowrap rounded-xl py-1 pl-1 pr-2 text-[14px] font-semibold hover:bg-sunken md:hidden" onClick={() => setDrawer(true)}>
              <Menu size={17} className="text-muted" />
              <BrandMark tone="forest" size={20} />
              <span className="hidden sm:inline font-serif text-[16px] font-medium tracking-[-0.02em] text-ink">Quant Desk</span>
            </button>
            <RuntimeStatusBar />
            <LanguageSwitch />
            <ThemeToggle />
            <UserMenu />
          </header>
          {children}
        </div>
      </div>
      {drawer ? (
        <div className="fixed inset-0 z-50 md:hidden">
          <button type="button" className="absolute inset-0 bg-[var(--overlay)]" aria-label={t('关闭')} onClick={() => setDrawer(false)} />
          <div className="absolute inset-y-0 left-0 w-[260px] overflow-auto border-r border-line bg-canvas">
            <Sidebar onNavigate={() => setDrawer(false)} />
          </div>
        </div>
      ) : null}
      <MobileNav />
    </div>
  );
}
