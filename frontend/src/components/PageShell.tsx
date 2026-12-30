import { RefreshCw } from 'lucide-react';
import type { ReactNode } from 'react';
import { Title } from 'react-admin';
import { t, useLanguage } from '../i18n';
import { Button } from './ui/button';

type PageShellProps = {
  title: string;
  children: ReactNode;
  maxWidth?: number | string;
};

type PageHeaderProps = {
  title: string;
  subtitle?: ReactNode;
  status?: ReactNode;
  onRefresh?: () => void;
  refreshing?: boolean;
  actions?: ReactNode;
  filters?: ReactNode;
};

export function PageShell({ title, children, maxWidth }: PageShellProps) {
  return (
    <div className="min-w-0 px-3.5 py-4 sm:px-5 sm:py-5 lg:px-7 lg:py-6">
      <Title title={title} />
      <div className="mx-auto min-w-0" style={maxWidth ? { maxWidth } : undefined}>
        {children}
      </div>
    </div>
  );
}

export function PageHeader({ title, subtitle, status, onRefresh, refreshing = false, actions, filters }: PageHeaderProps) {
  useLanguage();
  return (
    <div className="flex flex-col gap-3 sm:gap-3.5">
      <div className="flex flex-col gap-2.5 sm:flex-row sm:items-center sm:justify-between sm:gap-4">
        <div className="min-w-0">
          <div className="flex flex-wrap items-center gap-2 sm:gap-2.5">
            <h1 className="text-[20px] font-semibold leading-[26px] tracking-[-0.02em] text-ink sm:text-[24px] sm:leading-[30px]">{title}</h1>
            {status}
          </div>
          {subtitle ? <p className="mt-1 max-w-[68ch] text-[12px] leading-[18px] text-muted sm:text-[13px] sm:leading-[20px]">{subtitle}</p> : null}
        </div>
        {actions || onRefresh ? (
          <div className="flex flex-wrap items-center gap-2 sm:shrink-0">
            {actions}
            {onRefresh ? (
              <Button variant="ghost" onClick={onRefresh} disabled={refreshing}>
                <RefreshCw size={14} className={refreshing ? 'animate-spin' : undefined} />
                {refreshing ? t('刷新中') : t('刷新')}
              </Button>
            ) : null}
          </div>
        ) : null}
      </div>
      {filters ? <div className="flex min-w-0 flex-wrap items-center gap-2">{filters}</div> : null}
    </div>
  );
}
