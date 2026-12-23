// Shared by the agent history, decision journal and execution timeline.
export const skipLabels: Record<string, string> = {
  SKIP_AI_WAIT: 'AI 观望', SKIP_AI_NEUTRAL: 'AI 观望',
  SKIP_OVEREXTENDED: '偏离过大防追高', SKIP_ENTRY_RISK: '仓位/风控拦截',
  SKIP_DIRECTION_AUDIT_UNAVAILABLE: '方向审计未保存',
  SKIP_DIRECTION_CONFLICT: '方向判断冲突', SKIP_EXIT_PLAN: '止盈止损计划未通过',
  SKIP_RISK_MIN_SIZE: '风控调整后仓位过小', SKIP_CHOP_REGIME: '行情震荡，暂不入场',
  SKIP_COUNTER_TREND: '方向与趋势相反', SKIP_COUNTER_4H: '方向与四小时趋势相反',
  SKIP_WEAK_GAP: '多空信号差距过小', SKIP_MACRO_WINDOW: '重大事件期间暂停入场',
  SKIP_NEWS_VETO: '消息风险过高', SKIP_MID_RANGE: '价格处于区间中段',
  SKIP_NO_SETUP: '暂无入场机会', SKIP_FLOW_DIVERGENCE: '资金流与方向不一致',
  SKIP_BTC_ANCHOR: '比特币走势不支持入场', SKIP_LOW_CONFLUENCE: '支持入场的信号不足',
};
