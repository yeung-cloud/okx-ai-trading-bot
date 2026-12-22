import { useLayoutEffect, useMemo, useRef } from 'react';
import { init, use, type EChartsCoreOption } from 'echarts/core';
import { BarChart, HeatmapChart } from 'echarts/charts';
import { GridComponent, TooltipComponent, VisualMapComponent } from 'echarts/components';
import { CanvasRenderer } from 'echarts/renderers';
import { PanelState } from '../../components/PanelState';
import { getLanguage, t, useLanguage } from '../../i18n';
import { orderBins, selectDepth, type Execution, type Signal } from '../../lib/research';
import { asset, hint, num } from './shared';

use([GridComponent, TooltipComponent, VisualMapComponent, HeatmapChart, BarChart, CanvasRenderer]);

type ChartProps = { option:EChartsCoreOption; height:number; description:string; onPick?:(i:number)=>void };
function Chart({option,height,description,onPick}: ChartProps) {
  const root = useRef<HTMLDivElement>(null);
  const pick = useRef(onPick);
  pick.current = onPick;
  useLayoutEffect(()=>{
    const el = root.current;
    if (!el) return;
    const instance = init(el,undefined,{renderer:'canvas'});
    const render = () => instance.setOption({
      textStyle:{color:getComputedStyle(el).color,fontFamily:getComputedStyle(el).fontFamily},
      animation:false, tooltip:{renderMode:'richText',confine:true,trigger:'item'},...option,
    },{notMerge:true});
    render();
    instance.on('click', args=>pick.current?.(args.dataIndex));
    const size = new ResizeObserver(()=>instance.resize());
    size.observe(el);
    const theme = new MutationObserver(render);
    theme.observe(document.documentElement,{attributes:true,attributeFilter:['class','data-theme']});
    return ()=>{ theme.disconnect(); size.disconnect(); instance.dispose(); };
  },[option]);
  return <div role="img" aria-label={description} className="w-full min-w-0 text-muted" ref={root} style={{height}} />;
}

export function DepthMap({rows,selected,onPick}: {rows:Signal[];selected?:string;onPick:(name:string)=>void}) {
  const language = useLanguage();
  const points = useMemo(()=>selectDepth(rows,selected),[rows,selected]);
  const option = useMemo(()=>{
    const maximum = Math.log1p(Math.max(1,...points.flatMap(row=>[row.ask ?? 0,row.bid ?? 0])));
    const names = [t('买盘深度'),t('卖盘深度')];
    const format = new Intl.NumberFormat(getLanguage(),{notation:'compact',maximumFractionDigits:1});
    const series = (['bid','ask'] as const).map((key,x)=>({
      type:'heatmap', name:names[x],
      data:points.map((row,y)=>{
        const value = row[key];
        if (value === null) return {value:[x,y,0], label:{formatter:'—',color:'#716653'}, itemStyle:{color:'#efe8dd'},
          tooltip:{formatter:t('数据缺失')}};
        const scale = Math.log1p(value)/maximum;
        return {value:[x,y,scale],label:{formatter:format.format(value),color:scale>0.7?'#ffffff':'#302a20'},
          tooltip:{formatter:asset(row.symbol)+' · '+names[x]+'\n'+num(value,2)+' USDT'}};
      }),
      label:{show:true,fontWeight:500},itemStyle:{borderWidth:2,borderRadius:6,borderColor:'rgba(254,252,246,0.85)'},
      emphasis:{itemStyle:{borderWidth:2,borderColor:'#BD9768'}},
    }));
    return {
      grid:{left:82,right:2,top:32,bottom:4},
      xAxis:{type:'category',data:names,position:'top',axisTick:{show:false},axisLine:{show:false},axisLabel:{interval:0,color:'inherit'}},
      yAxis:{type:'category',inverse:true,data:points.map(r=>asset(r.symbol)),axisLabel:{interval:0,width:75,overflow:'truncate',color:'inherit'},
        axisTick:{show:false},axisLine:{show:false}},
      visualMap:[['#f0f2dc','#abb785','#50602f'],['#f9ecdc','#e4ad84','#994321']].map((color,i)=>({
        min:0,max:1,seriesIndex:i,dimension:2,show:false,inRange:{color},
      })),series,
    };
  },[points,language]);
  if (!points.length) return <PanelState>{t('当前范围没有可用的盘口深度')}</PanelState>;
  return <>
    <Chart height={36+points.length*31} description={t('买卖深度热力图')} option={option} onPick={i=>points[i] && onPick(points[i].symbol)} />
    <p className={hint}>{t('按排名显示至多 12 个有深度的合约。颜色越深，挂单额越大，单位 USDT。点击色块查看原值。')}</p>
  </>;
}

export function Slippage({rows}: {rows:Execution[]}) {
  const language = useLanguage();
  const bins = useMemo(()=>orderBins(rows),[rows]);
  const labels = ['< 0','0','0–1','1–3','3–5','> 5'];
  const option = useMemo(()=>({
    grid:{top:25,left:38,right:8,bottom:30},
    xAxis:{type:'category',data:labels,axisTick:{show:false},axisLine:{show:false},axisLabel:{interval:0,fontSize:11,color:'inherit'}},
    yAxis:{type:'value',minInterval:1,splitLine:{lineStyle:{color:'#998c782d'}},axisLabel:{color:'inherit'}},
    series:[{type:'bar',name:t('订单数'),data:bins.map((value,i)=>({value,itemStyle:{
      color:['#606C38','#8B9D83','#D4B895','#B08B6E','#C66B3D','#994321'][i],borderRadius:[6,6,0,0],
    }})),barMaxWidth:44,label:{show:true,position:'top',color:'inherit'}}],
  }),[bins,language]);
  return bins.some(Boolean)
    ? <Chart option={option} height={208} description={labels.map((k,i)=>k+' bps × '+bins[i]).join(', ')} />
    : <PanelState>{t('需要同一笔委托的预期价和成交价才能计算滑点')}</PanelState>;
}
