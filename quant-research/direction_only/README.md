# V11 只优化开仓方向

## 不变的规则

读取 V10 的原始入场形态、两个量比分数门槛、交易时点和账户风控。方向模块只在趋势与震荡信号中选择多或空。证据弱、样本不足时沿用 V10 方向，不能通过改为观望来提高命中率。突破和过渡方向保持原样，急跌继续禁止开仓。零成交、风险额度、止损、持仓互斥、冷却和每日上限照常检查。程序仅做研究，不能下单或解锁。原 V10、Java Agent 和配置没有修改。

## 如何决定方向

1. 每 7 天按 BTC、ETH 和两种行情分别拟合。最多回看 180 天，只使用在边界前已经能知道 30 分钟结果的入场候选。同一币种与状态每半小时只取第一个候选，不以成交利润挑选训练样本。
2. 主实验 walk 使用本地岭回归，输入来自此前已完成的多个周期的价格、通道位置、影线、量比、波动和另一币种的相对变化。目标值为沿用原方向后 30 分钟的涨跌符号。分数低于 −0.04 才换向，训练样本少于 80 时沿用原方向。分数不是概率，没有调用大模型 API。
3. trend_walk、range_walk 分别仅调整一种行情。structure 是多周期结构对照，adaptive 看历史是否经常走反，reverse 是将趋势和震荡全部反向的对照。separate 在趋势与震荡中采用不同证据。guarded 是看过主实验后加入的探索，趋势看历史方向表现，震荡要求长短期方向统计和特征模型一致才换向。全部报告研究结果，未自动采纳任何一组。
4. 原趋势入场要求小时方向和信号一致。在入场后换向实验中，小时结构失效仍指原信号依据发生反转，避免开仓当分钟机械平仓。震荡反向时中轨在另一边，将中轨目标相对于入场市场开盘价镜像，按最小价格单位取整。止损沿用原 ATR 距离，重新核算费用和仓位。换向后若交易规格或风险不允许而原计划仍可行，回到通过验证的原方向。不会绕过风险限制。

## 两种检验

- 固定时刻检验使用原 V10 五年及 12 月补充段的每个入场时刻，核对每一笔的币种、时间、状态和原方向。按第 15、30、60 分钟的市场开盘价相对入场分钟开盘价判断方向，以 30 分钟为主要口径。无成交量或持平不计入该时间跨度的分母，但保留整行。它不代表真实交易胜率，和开平仓成本无关。
- 连续资金检验重新计算每笔风险、止盈止损及冷却。换方向会改变离场时点、净值和后续可用仓位，所以成交序列可以不同。影子账户从 1,000 USDT 独立起算，单笔预算仍为当前权益的 0.005% 以内，每日最多 10 笔。双倍成本会改变最小张数与实际成交数。历史样本重复用于研究，不可当成全新盲测。补充的 2021 年 1 至 8 月检验只观察固定时刻方向，属于反向历史复核。

## 本机复核

在仓库根目录执行。需要本机已存的 V10 冻结文件、分钟归档与早期缓存。复跑目录须未被占用。audit_direction.py 和测试读取已保存的原始 results 及 guarded，复跑后可用 diff -qr 比对。

```bash
OPENBLAS_NUM_THREADS=1 python3 -B quant-research/direction_only/study_v11.py --out .data/fund/direction-only/check-primary
OPENBLAS_NUM_THREADS=1 python3 -B quant-research/direction_only/compare_guarded.py --out .data/fund/direction-only/check-guarded
python3 -B quant-research/direction_only/audit_direction.py
OPENBLAS_NUM_THREADS=1 python3 -B -m unittest discover -s quant-research/direction_only -v
```

运行下面的命令会只读公开行情，并把 V10 方向与主实验 walk 的方向同时写入 .data/fund/direction-only/monitor/status.json。加 --watch 可在前台每分钟检查，关闭进程后停止。观察器不会写交易账户或订阅模型服务。最近一小时如果仍有待核算候选，界面暂不推断能否成交。观察快照仅在 expiresAt 前有效。

```bash
OPENBLAS_NUM_THREADS=1 python3 -B quant-research/direction_only/watch_direction.py
```
