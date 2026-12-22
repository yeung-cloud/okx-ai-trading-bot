import { useLayoutEffect, useRef } from 'react';
import { init, use } from 'echarts/core';
import { GridComponent, TooltipComponent } from 'echarts/components';
import { LineChart, ScatterChart } from 'echarts/charts';
import { CanvasRenderer } from 'echarts/renderers';
import { t, useLanguage } from '../../i18n';
import { cn } from '../../lib/cn';
import { probability, type Edge, type Forecast } from '../../lib/shadow';
import { hint, num, time } from './shared';
import { Badge, bps, Card, chance, Delta, Grid, Missing, name, split } from './ShadowShared';

use([GridComponent,TooltipComponent,LineChart,ScatterChart,CanvasRenderer]);

function Calibration({bins}:{bins:Forecast['reliability']}) {
  const el = useRef<HTMLDivElement>(null);
  const lang = useLanguage();
  const valid = bins.filter(b=>b.samples>0 && probability(b.predicted)!=null && probability(b.observed)!=null);
  useLayoutEffect(()=>{
    if (!el.current || !valid.length) return;
    const node = el.current;
    const chart = init(node);
    const draw = () => {
      const color = getComputedStyle(node).color;
      const axis = {type:'value',min:0,max:100,interval:25,axisLabel:{color,formatter:'{value}%'},
        splitLine:{lineStyle:{color:'#998c7836'}}};
      chart.setOption({
        animation:false,grid:{left:48,right:25,top:15,bottom:35},
        tooltip:{renderMode:'richText',confine:true},xAxis:axis,yAxis:axis,
        series:[
          {type:'line',silent:true,showSymbol:false,lineStyle:{type:'dashed',color:'#ad9876'},data:[[0,0],[100,100]]},
          {type:'scatter',itemStyle:{color:'#48886c'},symbolSize:13,
            data:valid.map(b=>({value:[b.predicted!*100,b.observed!*100],tooltip:{formatter:
              t('预测置信度')+' '+chance(b.predicted)+'\n'+t('实际命中率')+' '+chance(b.observed)+'\n'+t('样本')+' '+num(b.samples)}}))},
        ],
      },{notMerge:true});
    };
    draw();
    const resize = new ResizeObserver(()=>chart.resize());
    resize.observe(node);
    const theme = new MutationObserver(draw);
    theme.observe(document.documentElement,{attributes:true,attributeFilter:['class','data-theme']});
    return ()=>{resize.disconnect();theme.disconnect();chart.dispose();};
  },[bins,lang]);
  if (!valid.length) return <p className={hint}>{t('暂无成熟的校准分箱。')}</p>;
  return <>
    <div role="img" aria-label={t('预测置信度与实际命中率')} ref={el} className="h-48 w-full text-muted"/>
    <p className={hint}>{t('横轴为最高类别的预测置信度，纵轴为实际命中率。点在虚线下方表示预测偏乐观。')}</p>
    <details className="mt-3">
      <summary className="cursor-pointer text-[13px] text-accent-ink">{t('查看校准分箱')}</summary>
      <Grid headers={['分箱','样本','预测置信度','实际命中率']} rows={valid.map(b=>[
        b.index,num(b.samples),chance(b.predicted),chance(b.observed),
      ])}/>
    </details>
  </>;
}

function interval(v:Forecast['upInterval']) {
  return v && probability(v.low)!==null && probability(v.high)!==null && v.low!<=v.high!
    ? chance(v.low)+' – '+chance(v.high) : '—';
}
export function Probabilities({f}:{f:Forecast}) {
  return <div className={split}>
    <Card title="条件概率 · 30 分钟" note={<>{name(f.group)} · {t('样本')} {num(f.samples)}<br/>
      {t('训练截止')} {time(f.trainedThrough,true)}</>}>
      <Grid headers={['走势','原始概率','校准后','95% 区间','平均变化']} rows={[
        [t('上涨'),chance(f.raw?.pUp),chance(f.calibrated?.pUp),interval(f.upInterval),bps(f.meanUpBps)],
        [t('下跌'),chance(f.raw?.pDown),chance(f.calibrated?.pDown),interval(f.downInterval),bps(f.meanDownBps)],
        [t('平价'),chance(f.raw?.pFlat),chance(f.calibrated?.pFlat),'—','—'],
      ]}/>
      <p className={cn(hint,'mt-3')}>{t('区间按历史频率估算。样本不足时保留已有统计，校准概率与净期望可能缺失。')}</p>
      <Missing items={f.missing}/>
    </Card>
    <Card title="概率校准" note={t('Brier 为三类概率误差平方和，ECE 衡量最高置信度与实际命中率的差距。两者越低越好。')}>
      <div className="flex flex-wrap gap-x-6 text-sm tabular-nums">
        <span>Brier <strong>{num(f.brier,5)}</strong></span><span>ECE <strong>{chance(f.ece)}</strong></span>
      </div>
      <Calibration bins={f.reliability}/>
    </Card>
  </div>;
}

export function Costs({edge:e}:{edge:Edge}) {
  const sides = [e.longSide,e.shortSide];
  return <>
    <Card title="多空净期望 · 30 分钟" action={<Badge code={e.source}/>}
      note={t('按同一名义本金计算，单位 bps。单边手续费 5 bps，基准延迟成本按 0 建模。正的资金费用表示支出。')}>
      <Grid headers={['方向','毛期望','手续费','价差','冲击','延迟成本','资金费用','总成本','净期望','有利情景','不利情景','Kelly 参考']}
        rows={sides.map((s,i)=>[<Badge code={i?'SHORT':'LONG'}/>,num(s?.grossEvBps,3),num(s?.feesBps,3),
          num(s?.spreadBps,3),num(s?.impactBps,3),num(s?.latencyBps,3),num(s?.fundingBps,3),num(s?.totalCostBps,3),
          <Delta v={s?.netEvBps}/>,num(s?.winBps,3),num(s?.lossBps,3),chance(s?.kelly)])}/>
      <p className={cn(hint,'mt-3')}>{t('Kelly 仅用于研究，不构成仓位建议，也不会写入风控。')}</p>
      <Missing items={e.missing}/>
    </Card>
    <div className={split}>
      <Card title="盘口成交模拟" note={t('用信号时的同一份五档盘口模拟开仓和退出，估算均价与冲击，不代表真实成交。')}>
        {e.source==='BOOK'?<Grid headers={['方向','状态','目标（张）','模拟成交（张）','均价','冲击 (bps)','档数']}
          rows={[e.buy,e.sell].map((fill,i)=>[name(i?'SELL':'BUY'),<Badge code={fill?.status}/>,num(fill?.requested),
            num(fill?.filled),num(fill?.averagePrice,12),num(fill?.impactBps,3),num(fill?.levels)])}/>:
          <p className={hint}>{e.source==='MODELED'?t('未取得盘口，按单边 1 bps 建模滑点，无法还原逐档成交。'):t('缺少成交模拟所需数据。')}</p>}
      </Card>
      <Card title="压力情景" note={t('每次只改变一项假设，比较双向净期望。')}>
        {e.stress.length?<Grid headers={['情景','做多 (bps)','做空 (bps)','数学方向']}
          rows={e.stress.map(s=>[name(s.scenario),<Delta v={s.longNetEvBps}/>,<Delta v={s.shortNetEvBps}/>,<Badge code={s.direction}/>])}/>
          :<p className={hint}>{t('缺少压力测试所需数据。')}</p>}
      </Card>
    </div>
  </>;
}
