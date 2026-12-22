import { useState } from 'react';
import { Button } from '../../components/ui/button';
import { SelectInput } from '../../components/ui/field';
import { t } from '../../i18n';
import { cn } from '../../lib/cn';
import { accounts, horizons, periods, type DetailedReport, type ReportGroup } from '../../lib/shadow';
import { asset, control, hint, num, Stats } from './shared';
import { Card, chance, Delta, Facts, Grid, name, split } from './ShadowShared';

const groupNames:Record<string,string> = {
  training:'训练段',validation:'验证段',outOfSample:'样本外',recent:'近期',
  rolling:'连续账户',stress:'连续账户 · 双倍成本',validationStress:'验证段 · 双倍成本',
  outOfSampleStress:'样本外 · 双倍成本',recentStress:'近期 · 双倍成本',
  LONG:'原始做多',SHORT:'原始做空',ELIGIBLE:'趋势与震荡',PROTECTED:'保留原方向',
  LOW_LIQUIDITY:'低流动性（未知）',LOW_LIQUIDITY_PROXY:'低流动性代理',
};
const label = (key:string)=>Object.hasOwnProperty.call(groupNames,key)?t(groupNames[key]):name(asset(key));
const flatShare = (g:ReportGroup)=>g.paired?chance(g.flat/g.paired):'—';

function Retention({g}:{g:ReportGroup}) {
  const {sideOnly:d,nonFlat:n}=g;
  const change=d.deltaMeanBps;
  return <>
    <Stats rows={[
      ['仅换向净变化',<Delta unit v={change}/>],['换向次数',num(d.changed)],
      ['数学空仓占比',flatShare(g)],['非空仓配对',num(n.paired)],
    ]}/>
    <div className={cn('mt-4',split)}>
      <div className="min-w-0">
        <h3 className="mb-3 text-sm font-medium">{t(change===null?'无法评价方向变化':change===0?'仅换向后均值持平':
          change>0?'仅换向后均值上升':'仅换向后均值下降')}</h3>
        <Facts rows={[
          ['可计分机会',num(d.samples)],['原方向均值',<Delta unit v={d.originalMeanBps}/>],
          ['换向后均值',<Delta unit v={d.retainedMeanBps}/>],['改善 / 变差',num(d.improved)+' / '+num(d.worsened)],
        ]}/>
        <p className={cn(hint,'mt-3')}>{t('只在趋势和震荡中换向。数学选择空仓、缺失方向或处于其他行情时，保留程序原方向。')}</p>
      </div>
      <div className="min-w-0">
        <h3 className="mb-3 text-sm font-medium">{t('数学模型的降频影响')}</h3>
        {g.paired>0 && <div aria-hidden className="mb-3 flex h-2 overflow-hidden rounded-full bg-sunken">
          <span className="bg-up" style={{width:n.long/g.paired*100+'%'}}/>
          <span className="bg-down" style={{width:n.short/g.paired*100+'%'}}/>
        </div>}
        <Facts rows={[
          ['做多 / 做空',num(n.long)+' / '+num(n.short)],['无持仓',num(g.flat)],
          ['避免亏损',num(g.flatAvoidedLosses)],['错失收益',num(g.flatMissedGains)],
        ]}/>
        <p className={cn(hint,'mt-3')}>{t('空仓按零收益计。包含空仓的均值会受降频影响，判断换向效果请看仅换向净变化。')}</p>
      </div>
    </div>
  </>;
}

function Outcomes({g}:{g:ReportGroup}) {
  const {noSettlementScenario:z,nonFlat:n,counterfactual:c}=g;
  return <>
    <Card title="离线同样本对照" note={t('净收益均值以 bps 计。单边手续费 5 bps，滑点 BTC 1 bps、ETH 5 bps。压力情景将费率与滑点翻倍，资金费方向保持不变。')}>
      <Grid headers={['样本范围','配对样本','程序均值','数学均值','程序压力','数学压力']}
        rows={[[t('含空仓'),num(g.paired),<Delta v={g.programMeanBps}/>,<Delta v={g.mathMeanBps}/>,
          <Delta v={g.programStressMeanBps}/>,<Delta v={g.stressMeanBps}/>],
          [t('仅非空仓'),num(n.paired),<Delta v={n.programMeanBps}/>,<Delta v={n.mathMeanBps}/>,'—',<Delta v={n.stressMeanBps}/>]]}/>
      <div className="mt-4"><Facts rows={[
        ['反事实样本',num(c.samples)],['始终做多',<Delta unit v={c.longMeanBps}/>],['始终做空',<Delta unit v={c.shortMeanBps}/>],
        ['始终空仓',<Delta unit v={c.flatMeanBps}/>],
      ]}/></div>
    </Card>
    <Card title="资金费覆盖与情景" note={t('主结果仅使用价格和资金费覆盖已知的样本。零资金费假设覆盖所有有价格的机会，包含历史费率缺失的样本。')}>
      <Facts rows={[
        ['固定机会',num(g.total)],['价格缺失',num(g.missingPrice)],['资金费未知',num(g.unknownFunding)],['主结果计分',num(g.scored)],
      ]}/>
      <div className="mt-3"><Grid headers={['资金费','仅换向样本','仅换向净变化','配对样本','程序均值','数学均值','数学压力']}
        rows={[g,z].map((s,i)=>[t(i?'零资金费假设':'历史覆盖已知'),num(s.sideOnly.samples),<Delta unit v={s.sideOnly.deltaMeanBps}/>,
          num(s.paired),<Delta unit v={s.programMeanBps}/>,<Delta unit v={s.mathMeanBps}/>,<Delta unit v={s.stressMeanBps}/>])}/></div>
    </Card>
  </>;
}

function Breakdown({groups,keys}:{groups:Record<string,ReportGroup>;keys:string[]}) {
  return <Grid limit headers={['分组','固定机会','可计分机会','仅换向净变化','换向次数','空仓占比','非空仓配对','配对样本',
    '程序均值','数学均值','数学压力','原始 Brier','校准 Brier','原始 ECE','校准 ECE']}
    rows={keys.map(k=>{
      const g=groups[k];
      return [label(k),num(g.total),num(g.scored),<Delta v={g.sideOnly.deltaMeanBps}/>,num(g.sideOnly.changed),
        flatShare(g),num(g.nonFlat.paired),num(g.paired),<Delta v={g.programMeanBps}/>,<Delta v={g.mathMeanBps}/>,
        <Delta v={g.stressMeanBps}/>,num(g.rawBrier,5),num(g.brier,5),chance(g.rawEce),chance(g.ece)];
    })}/>;
}

export function ShadowReport({report:r}:{report:DetailedReport}) {
  const [minutes,setMinutes]=useState<number>(r.primaryMinutes);
  const [selected,setSelected]=useState('ALL');
  const {byPeriod,byGroup,byYearUtc}=r.horizons[minutes];
  const groups={...byGroup,...byPeriod,...byYearUtc};
  const key=Object.hasOwnProperty.call(groups,selected)?selected:'ALL';
  const g=groups[key],b=r.baseline,span=r.periods[key];
  const tags=Object.keys(byGroup);
  const years=Object.keys(byYearUtc);
  return <>
    <Card title="保留开仓机会与方向对照" action={<div className="flex flex-wrap items-center gap-1">
      {horizons.map(n=><Button key={n} variant={n===minutes?'primary':'quiet'} aria-pressed={n===minutes}
        onClick={()=>setMinutes(n)}>{n} min</Button>)}
      <SelectInput className={control} value={key} aria-label={t('对照范围')} onChange={e=>setSelected(e.target.value)}>
        {['ALL',...periods,...tags.filter(k=>k!=='ALL'),...years].map(k=><option key={k} value={k}>{label(k)}</option>)}
      </SelectInput>
    </div>} note={<>{t('固定机会')} {num(b.originalOpportunities)} → {num(b.retainedOpportunities)} · {t('原始做多')} {num(b.originalLong)}
      {' · '}{t('原始做空')} {num(b.originalShort)} · {t('全量换向次数（30 分钟）')} {num(b.retainedSideFlips)}
      {span && <><br/>{span.start.slice(0,10)} ≤ UTC &lt; {span.endExclusive.slice(0,10)}</>}</>}>
      <Retention g={g}/>
    </Card>
    <Outcomes g={g}/>
    <Card title="训练、验证与样本外" note={t('按时间滚动训练。使用窗口终点的开盘价，待该分钟收盘确认成交量后才使用标签。表中收益单位为 bps。')}>
      <Breakdown groups={byPeriod} keys={[...periods]}/>
    </Card>
    <Card title="合约、行情与原始方向" note={t('分组可能重叠。低流动性代理指此前 61 根已收盘分钟线中出现零成交量，实际深度未知。')}>
      <Breakdown groups={byGroup} keys={tags}/>
      <details className="mt-3">
        <summary className="cursor-pointer text-[13px] text-accent-ink">{t('按 UTC 年份展开')}</summary>
        <Breakdown groups={byYearUtc} keys={years}/>
      </details>
    </Card>
    <Card title="V1 A 连续账户基准" note={t('各账户独立起算，双倍成本可能改变开仓数。上方固定窗口可能重叠，不能复利累加成账户收益。下方组合风险始终使用完整的 30 分钟历史。')}>
      <Grid headers={['账户区间','成本倍数','基准交易数','净收益率','回撤']}
        rows={accounts.map(k=>{
          const a=b.accounts[k];
          return [label(k),a.scale+'×',num(a.matched),num(a.returnPct,4,'%'),num(a.drawdownPct,4,'%')];
        })}/>
    </Card>
  </>;
}
