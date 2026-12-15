# BTC 和 ETH 基金研究工作台

本目录只做历史研究。程序没有交易函数、模型调用、模拟账户密钥或实盘授权。主站基金页面使用独立配置和只读报告。**BLOCKED 表示禁止交易。RECONCILED 只表示这份历史账本算得对。**

## 防前视/时点数据（PIT）

离线研究可用 `pit.PointInTimeView(as_of, candles, events)` 冻结一个决策时点。传入带时区的时间。`closed` 只含已确认且收盘时间不晚于决策的 K 线，`events` 只含严格早于决策可见的事件。两者均为只读副本。用 `pit.ReplayClock` 按时间向前推进，在下一次决策重新生成视图。

在本目录运行 `python3 -B -m unittest -v test_pit` 即可用合成数据检查时间边界、只读性、未来行情扰动和开盘估算成交。主账仍按数组索引执行，策略参数和费率未调整。

运行 `python3 -B -m unittest -v test_canary` 可复现双币首折投毒实验。测试保留切点开盘价，替换尚不可见的分钟终值与后续行情，再用 `exam.train` 和 `backtest.replay` 重建信号、选参和入场。比较包含 09:37 UTC 等非整点，跨切点持仓只比较入场时已知字段。`pit.canary.assert_same_sequence` 会报告首个差异及索引。故意读取下一根收盘或以当根总量否决开盘成交时，测试要求准确检出。接口示例与范围见[防前视设计](../docs/PIT_ANTI_LOOKAHEAD.md)。

## START HERE FIRST

在 OKX 仓库根目录运行下列命令。现有工作站已装好 Python 3.14、NumPy 2.3.5、Requests 2.32.5、curl 和时区数据库。第一次准备数据要联网，脚本只读 OKX 公共数据，原始文件及索引放在 Git 已忽略的 .data/fund 和 .data/fund-scout。留出至少 2 GB 空闲磁盘。请在本地电脑跑，不要把多年行情打进 Miren。

```bash
python3 -B quant-research/research.py --download
```

缓存齐全时可完全离线执行。下面的命令每次新建结果目录，保留以前的研究结果。

```bash
python3 -B quant-research/research.py
```

应用经用户构建和启动后，在「AI 量化基金」页面保存并导出参数，将下方路径换成下载的文件。研究端使用该份配置快照，不读取应用数据库。报告可用同一页面的「读取报告」在浏览器内查看，报告不会传到服务器，也没有开仓权限。

```bash
python3 -B quant-research/research.py --config "$HOME/Downloads/fund-v1.json"
```

已交付的主账目录为 .data/fund/results。复核时可直接运行以下命令。

```bash
python3 -B quant-research/scout.py --verify --crosscheck
python3 -B quant-research/audit.py .data/fund/results
python3 -B quant-research/attrition.py .data/fund/results
python3 -B quant-research/snapshot.py
python3 -B quant-research/review.py .data/fund/results
python3 -B -m unittest discover -s quant-research -v
```

snapshot.py 只访问 OKX 公开时间和小时线。review.py 在本地生成早报和夜间复盘预览，不自动发送。缺少昨日模拟对账时明确显示未知。未安装常驻任务。前端检查在 frontend 目录运行 `./node_modules/.bin/tsc --noEmit` 和 `node --experimental-strip-types --test src/lib/fund.test.mjs`。

## 如何解读结果

- report.json 保存配置、数据指纹、每期训练分数、参数选择、策略与基准、分行情表现和拒单原因。trades.csv 每行对应一次历史模拟，时间取所在分钟的开盘时间。equity.csv 使用 UTC 次日零点表示当日结束。audit.json 独立复核主账、基准和持仓互斥。attrition.json 在相同的交易路径上拆分费用和滑点。
- 2021 年 9 月到 2026 年 11 月共 63 个完整月。首期用 3 个月训练，随后用前 4 个月，依次测试 2021 年 12 月到 2026 年 11 月这 60 个月。只在训练窗口中比较平稳突破周期 10、12、16，取扣费收益率减最大回撤后的最高分，平分优先靠近 12。每次向前滚动一个月。整段主账不重置资金或峰值，最后六个月也按同一规则运行。多次复核已使用该历史区间，未来修订不可再宣称它是全新盲样本。
- 主账按分钟聚合 5 分钟和 1 小时。开盘时只用已结束的 K 线。86 小时预热，候选连续 3 根才切换。6 小时跌幅至少 4% 为急跌，近 14 小时振幅相对此前 72 小时至少 1.5 倍为紧张，12 小时方向效率低于 0.35 为震荡，其余为平稳，按此优先级判断。急跌候选先暂停开仓，连续 3 根非急跌后恢复资格。四个策略见 strategies/，方向允许多空，一次最多一个仓位。
- 止损采用触发价和跳空开盘价中较差者，同分钟双触碰先算止损。研究以成交 K 线为代理，实际成交、标记价、盘口冲击、强平档位和延迟都没有历史逐笔证明。开盘入场要求上一根执行周期（主账 1 分钟、初筛 5 分钟）的成交量为有限正数，无上一根则跳过。按开盘价估算的退出也不使用当根总量。盘中触价及窗口末收盘退出遇零量仍报错。平稳和震荡持仓上限 60 分钟，紧张 30 分钟。小时状态逆转和退出规则见 backtest.py。急跌只退不进。
- 名义敞口暂限于净值 1 倍。根据所需保证金选择配置区间内满足 90% 保证金预算的最低杠杆，固定 1 倍时相应缩量。杠杆不会放大风险预算。基金单笔、当日、回撤分别按当前净值、都柏林日初净值和历史峰值计算。双设取严，保留原始单笔严格小于 1%、个人 200 U、每日 3%、总回撤 15% 上限。按照最小交易单位向下取整。触发回撤后不模拟人工解锁。若剩余额度不足最小张数，则持续拒单。
- 历史回放统一跳过 UTC 00、08、16 时之前 60 分钟和之后 5 分钟内的开仓，并避开会跨都柏林日界的订单。这是研究假设，不能据此宣称资金费率完整。跨越实际非标准结算时按当分钟开盘价近似名义价值。缺失费率未填零。研究版的主账户日锁持续至次日，Java 风控另要求人工复核。两者没有打通交易。
- 现货 BTC 和 ETH 各占初始资金 50%，买入持有至末日，计双边费和滑点。主账、基准均按分钟收盘净值计算最大回撤，夏普率用日收益样本标准差、无风险利率零、年化因子 √365。2022 年独立从原本金开始并和相同窗口的基准对比。另列双倍费用与滑点压力测试、独立年度和独立月度试验。每月重新起算仅用来检查长期空仓造成的偏差。
- 两个调整试验沿用原始窗口和信号，仅对比震荡目标距离过滤与同币冷却。它们是看过初检后的回顾性试验，不能自动应用。模型、交易、Telegram 和定时发布均未接通。研究版没有“导入即通过”的路径。

## 来源与估算

- [OKX 历史档案](https://www.okx.com/historical-data) 及 [OKX 公共 API](https://www.okx.com/docs-v5/en/) 提供合约和现货分钟线、交叉核对的五分钟线和日线、合约规格和资金费记录。每个文件的来源和 SHA-256 见 .data/fund-scout/manifest-*.json。分钟线过滤未确认记录后，按缺口重新查询历史接口并校验时序。不同周期间存在差异时保留原始文件，统一用分钟数据计算并在报告中列出差异。
- 永续单边手续费假设 0.05%，参见 [OKX 手续费说明](https://www.okx.com/help/how-to-calculate-the-contract-transaction-fee)。BTC 和 ETH 单边滑点假设分别为 0.01%、0.05%，沿用 src/main/resources/application.yml 第 370–382 行的研究参考。现货单边手续费 0.10%、滑点 0.05% 是估算。没有读取个人费率。instruments.json 采用查询日规格，不保证历年都相同。
- [资金费机制](https://www.okx.com/help/perps-funding-fee-mechanism) 允许结算时间变化。实际记录、空缺和偏离常规时点的记录见 funding.quality.json。

## 交付边界

基金功能位于现有管理后台 #/fund，Java 端点位于 /api/quant/fund，沿用用户鉴权。配置和风控状态按用户分开，新增的 V83 迁移仅建独立表。未执行生产迁移、构建或部署。现有 Agent 及原交易通道保持不变。七份岗位提示词见 agents/。运行研究工具完全不需要模型或交易密钥。
