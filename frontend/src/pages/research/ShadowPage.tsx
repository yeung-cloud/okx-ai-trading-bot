import { Link, useSearchParams } from 'react-router-dom';
import { modeKey } from '../../api/terminalSession';
import { PageHeader, PageShell } from '../../components/PageShell';
import { PanelState } from '../../components/PanelState';
import { Alert } from '../../components/ui/alert';
import { Button } from '../../components/ui/button';
import { t } from '../../i18n';
import { isShadowView } from '../../lib/shadow';
import { hint, panel, SymbolFilter, time, useResearch } from './shared';
import { Badge, name } from './ShadowShared';
import { Markets, useMarketFeed } from './ShadowMarkets';
import { Signals } from './ShadowSignals';
import { Analysis, Offline, Risk } from './ShadowAnalysis';

const tabs = {signals:'信号研究',markets:'公开市场',analysis:'样本对照',risk:'组合风险',offline:'离线回放'};

export default function ShadowPage() {
  const [params,navigate] = useSearchParams();
  const view = params.get('view') || 'signals';
  const tab = Object.prototype.hasOwnProperty.call(tabs,view)?view:'signals';
  const offline = tab==='offline';
  const markets = tab==='markets';
  const symbol = params.get('symbol')?.trim() || '';
  const decisionId = params.get('decisionId')?.trim() || '';
  const query = new URLSearchParams({limit:'80'});
  if (symbol) query.set('symbol',symbol);
  if (markets) query.set('marketsOnly','true');
  else if (decisionId) query.set('decisionId',decisionId);
  const history=useResearch<unknown>(offline || markets?null:'shadow?'+query);
  const feed=useMarketFeed(markets?'shadow?'+query:null);
  const {data:response,loading,error,refresh} = markets?feed:history;
  const venue = sessionStorage.getItem(modeKey) || undefined;
  const data = isShadowView(response,venue) ? response : null;
  function url(view:string, filter=symbol, id=decisionId) {
    const q = new URLSearchParams();
    if (view!=='signals') q.set('view',view);
    if (filter) q.set('symbol',filter);
    if (id) q.set('decisionId',id);
    return '/shadow'+(q.toString()?'?'+q:'');
  }
  return <PageShell title={t('影子研究')} maxWidth={1480}>
    <div className="flex min-w-0 flex-col gap-4">
      <PageHeader title={t('影子研究')} status={<>
        <span className="text-xs font-medium text-muted">V2</span>
        {data && <Badge code={data.status}/>}
      </>} subtitle={t('只读研究。数学模型与 AI 独立评估，不下单、不改变程序方向、仓位或风控。')}
        onRefresh={offline?undefined:refresh} refreshing={loading}
        filters={!offline && <>
          <SymbolFilter symbol={symbol} onFilter={value=>navigate({view:tab,...(value?{symbol:value}:{})})}/>
          {!markets && decisionId && <Button asChild><Link to={url(tab,symbol,'')}>{t('清除决策筛选')}</Link></Button>}
          {data && <span className={hint}>{name(data.venue)} · {t('数据截至')} {time(data.asOf,true)}</span>}
        </>}/>
      <nav aria-label={t('研究视图')} className="flex flex-wrap gap-1.5">
        {Object.entries(tabs).map(([key,title])=><Button key={key} asChild variant={tab===key?'primary':'quiet'}>
          <Link to={url(key)} aria-current={tab===key?'page':undefined}>{t(title)}</Link>
        </Button>)}
      </nav>
      {!offline && !markets && decisionId && <p className="break-all text-[13px] text-muted">{t('决策编号')} · {decisionId}</p>}
      {offline ? <Offline/> : <>
        {error}
        {response!==undefined && !data && <Alert severity="error">{t('研究数据与当前环境或只读协议不符，已停止展示。')}</Alert>}
        {!data ? loading && <PanelState className={panel} loading/> : <>
          {data.status==='DISABLED' && <Alert>{t('本盘未启用影子研究，仅显示已保存的数据。')}</Alert>}
          {data.status==='WARMING_UP' && <Alert>{t('正在积累样本。缺少观测时显示横线。')}</Alert>}
          {data.status==='DEGRADED' && <Alert severity="warning">{t('部分来源不可用，请核对各字段的质量和时间。')}</Alert>}
          {data.truncated && <p className={hint}>{t('只统计当前查询窗口，仍有更早记录。')}</p>}
          {tab==='signals' && <Signals key={params.toString()} data={data} decisionId={decisionId} eventId={params.get('event') || ''}/>}
          {tab==='markets' && <Markets key={query.toString()} markets={data.markets}/>}
          {tab==='analysis' && <Analysis key={query.toString()} data={data}/>}
          {tab==='risk' && <Risk portfolio={data.portfolio}/>}
        </>}
      </>}
    </div>
  </PageShell>;
}
