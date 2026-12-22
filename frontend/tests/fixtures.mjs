export const symbol = 'BTC-USDT-SWAP';
const at = '2026-12-14T09:30:20.000Z';
export const decisionId = 'entry-demo-17';
const origin = {source:'OKX/books',status:'OK',observedAt:at,availableAt:at};
const metrics = (value,unit='USDT')=>({...origin,value,unit});
const symbols = ['BTC','ETH','SOL','XRP','DOGE','ADA','AVAX','NEAR','DOT','WIF','PEPE','LTC','BCH','OP','ARB','APT','TRX'];
const prices = [93872.1,3241.56,159.1,2.8,.28,.74,30,6,8,1.53,.000019,117,412,1.4,.64,7.51,.281];
const signals=symbols.map((name,i)=>({
  symbol:name+'-USDT-SWAP',stage:i<4?'CANDIDATE':i<10?'RESERVE':i<14?'REJECTED':'ROTATING',
  reasons:i<10?[]:['MIN_VOLUME'],rejection:null,alertId:'DEMO/'+name+'/381',
  alerts:i===0?['LARGE_PRINT_BUY','MOVE_5M']:i===1?['DEPTH_DROP']:i===4?['VOLUME_SPIKE']:[],
  metrics:{
    price:metrics(prices[i]),bidDepth:metrics(1240000/(i+1)**1.6), askDepth:metrics(i===3?null:870000/(i+1)**1.7),
    spread:metrics(.28+i*.53,'bps'),move5m:metrics(i===0?1.92:(-1)**i*i*.08,'%'),cvd60s:metrics(400,'contracts'),
    printMultiple:metrics(i===0?12.1:2,'x'),
  },
  direction:{longScore:76.2,shortScore:36.7,programSide:'LONG',preferredSide:'LONG',regime:'TREND',factors:{}},
  action:'BUY',structure:'BREAKOUT',rank:i+1,score:null,btc:'BULLISH',eth:'NEUTRAL',
}));
const history = {scanId:'scan-138',at:new Date().toISOString(),status:'COMPLETED'};
export const radar = {frame:{...history,signals,version:'scout-v1',venue:'DEMO'},history:[history]};
const base = {decisionId,symbol,at,agentId:82,direction:'LONG',price:93871,version:'program-v1',scanId:history.scanId};
const events=[
  {...base,id:1,stage:'PREPARED',facts:{signal:{target:96000,stop:92500,score:72}}},
  {...base,id:2,stage:'AUTHORIZED',facts:{orderPrice:93871,stop:92500,estimatedLoss:15,rule:'risk-v1',singleBudget:24}},
  {...base,id:3,stage:'FILL',price:93872.1,facts:{side:'buy',size:2,executedAt:at,latencyMs:215}},
];
const field = {...origin,id:'C1',field:'contractPermissions',value:null,status:'MISSING',observedAt:null};
const report = {symbol,stage:'PREPARED',programDirection:'LONG',asOf:at,generatedAt:at,quality:'PARTIAL',mode:'AI',
  chain:{status:'MISSING',chain:null,address:null,fields:[field],observations:[]},
  narrative:{status:'UNVERIFIED',articleCount:10,independentCount:0,stories:[
    {...origin,id:'N1',title:'示例消息 · 转发',reposts:9,status:'UNVERIFIED',source:'匿名',url:'javascript:alert(1)',
      links:[{...origin,source:'示例引述',status:'REPOST',url:'https://example.org/news/123'}]},
  ]},
  ai:{status:'VALID',promptVersion:'analyst-v1',direction:'SHORT',dissent:true,holdingDissent:false,
    confidence:81,support:['主动成交净量反向'],counterargument:'价格突破仍有效',missing:['C1 合约权限'],
    invalidation:'下一段主动成交净量反向时重新评估。',citations:['M4','D1'],reviewOrigins:['N1']},
  evidence:[field,{...origin,id:'M4',field:'cvd60s',value:'-21'}]};
const reports = {1:report};
const samples=[{...base,regime:'TREND',stage:'FILLED',side:'LONG',aiDirection:'SHORT',reference:93871,
  return15Pct:-.1,return30Pct:1.1,return60Pct:1.8}];
const executions=[{decisionId,symbol,level:'ENTRY',orderId:'test-1',side:'buy',size:2,expected:93871,vwap:93872.1,
  adverseBps:.117,feeUsdt:-.02,firstFillLatencyMs:215,lastFillLatencyMs:287,fills:2}];
const price = i=>93600+5*i+Math.sin(i/4)*288;
const candles = Array.from({length:150},(_,i)=>({
  time:new Date(Date.parse(at)-20000-60000*(90-i)).toISOString(), open:price(i), close:price(i+1), volume:12+i%26,
  high:Math.max(price(i),price(i+1))+50,low:Math.min(price(i),price(i+1))-30,knownAtDecision:i<90,
}));
export const replay = {events,reports,sample:samples[0],executions,candles,truncated:false};
const rejected = {...base,id:4,symbol:'ETH-USDT-SWAP',stage:'REJECTED',decisionId:'test-reject',reason:'MAX_RISK',facts:{}};
export const decisions = {events:[...events].reverse().concat(rejected),reports,before:null};
const group = {total:1,scored30:1,flat30:0,correct30:1,aiScored30:1,aiCorrect30:0};
const stats = {closed:0,wins:0,net:null,fees:null,funding:null,maxDrawdownUsdt:null};
export const analytics = {asOf:at,truncated:false,decisions:1,samples,executions,trading:stats,paper:stats,
  byGroup:{ALL:group,TREND:group,LONG:group,FILLED:group,DISSENT:group}};
