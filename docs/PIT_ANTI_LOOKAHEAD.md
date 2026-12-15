# 防前视与时点数据（PIT）第一阶段 P0-A

本阶段覆盖 Java 行情回放、P5 收盘规则、Python 只读时点接口和 `quant-research/backtest.py` 开盘估算成交。时点指策略作出决策时可以看到的信息范围。所有示例时间均为 UTC。

## 可见时间

| 输入 | 纳入条件或处理方法 |
| --- | --- |
| 已确认 K 线 | 区间为 `[open_time, open_time + bar_width)`。收盘时间等于 `as_of` 时可读。未确认线不能充当终值。 |
| 普通事件 | 只读快照使用 `visible_at < as_of`。等时事件需等待下一次更晚的决策。 |
| Java 内存 K 线 | 以收盘、输入 `eventTime`、已知 `receivedAt` 三者最晚者派发。接收时间缺失或早于收盘时，以派发时间模拟接收。保留 `openTime`。 |
| DB、历史 CSV | 用 `openTime + 60s` 模拟 1m 线的 `eventTime` 和 `receivedAt`。无额外传输延迟假设。 |
| 其他 Java 行情帧 | 保留原始帧，回放按事件时间与已知接收时间的较晚者推进，等时按标的排序，同标的同刻保留输入顺序。 |

例如，12:00 的 1m 线在 12:00:59 仍不可读。DB 模拟在 12:01:00 交出终值。固定时钟 WS 样例在 12:01:03 才收到确认帧，用该帧回放也要等到 12:01:03。收盘线可在派发时进入 P5。普通事件若在 12:01:03 可见，严格事件查询在该时刻仍不返回它。派发回调和普通事件历史查询有不同的边界。

## Python 接口

在 `quant-research/` 下使用。每个视图接收调用方已经选好的行情流，构造时复制可见记录，不保留源序列。时间必须带时区，先转换为 UTC 再计算周期。K 线须提供完整有效的 OHLCV、正周期及布尔确认标志，默认按已确认历史输入。事件载荷支持字符串键和 JSON 类型的值，嵌套字典和列表递归转为只读映射和元组。

```python
from datetime import datetime, timedelta, timezone
from pit import Candle, Event, PointInTimeView, ReplayClock

opening = datetime(2025, 1, 1, 12, tzinfo=timezone.utc)
minute = timedelta(minutes=1)
clock = ReplayClock(opening)
bar = Candle(opening, minute, 100, 102, 99, 101, 10, confirmed=True)
event = Event(opening + minute, {"score": 3})
clock.advance_to(opening + minute)
view = PointInTimeView(clock.now(), [bar], [event])
assert view.closed == (bar,) and view.events == ()
clock.advance_to(clock.now() + timedelta(milliseconds=1))
assert PointInTimeView(clock.now(), events=[event]).events == (event,)
assert view.events == ()
```

`pit.canary.assert_same_prefix(a, b)` 比较同一决策时点的两个快照，报告首个不同的字段及索引。测试既篡改未来收盘值，也故意改变已可见字段，验证比较器能报告差异。

### 主账开盘估算成交

`backtest.replay` 仍使用数组。候选索引为 `i`，每个 5 分钟决策周期含 `sub` 根执行线。估价使用 `bars[i*sub, 0]` 和原滑点，流动性筛选只读 `bars[i*sub-1, 4]`。分钟主账取前一分钟，5 分钟初筛取前 5 分钟。索引零不读取负下标。缺上一根、量非有限或非正均拒绝入场并计入 `noTradeVolume`。有预热数据时，窗口起点可以使用此前已经收盘的执行线。

`backtest.outcome` 的开盘退出（例如超时、趋势反转、权益刹车或跳空以开盘价退出）不再受当根总量否决。盘中触价和窗口末收盘退出保留零量报错。策略阈值、信号、滑点、手续费及仓位公式未改。上一根的量只是研究代理，当前开盘价也无法证明当时有足额流动性。

## Java 接口与输入约定

- `com.example.quant.pit.PointInTimeClock.now()` 提供只读时钟。回放单写者调用 `ReplayClock.advanceTo(Instant)`，允许同刻，禁止倒退。每轮新建时钟，`ReplayMarketEventSource.start(clock)` 在监听器回调前推进。无参 `start()` 自动新建回放时钟。
- `new PitCandleView(asOf, candles).closed()` 返回按开盘排序的不可修改列表，元素是不可变的 `CandleEvent`。`Visibility.visibleBefore(visibleAt, asOf)` 提供普通事件严格边界。周期按 `PitCandleView.width` 的固定周期列表解释，不推测未知周期或自然月。输入缺时间、缺 OHLCV、价位矛盾、价格非正或量为负时不派发，零量可构成完整 K 线。
- `ReplayMarketEventSource.fromDatabase(repo, from, to)` 的上下界均为收盘时刻且包含两端。查询开盘索引区间 `[from-60s, to-60s]`。历史表按标的和开盘时间更新同一行，`createdAt` 可能是批处理时间，不能当作某个版本的首次接收证据。
- `fromCsv(path)` 使用带表头、逗号分隔的分钟数据。旧七列依次为 `symbol,openTime,open,high,low,close,volume`，仅适合预先确认为终值的档案。混有盘中帧的文件必须增加 `confirmed` 或 `confirm` 列，仅 `1` 或 `true` 通过。扩展表头缺确认列时报错，列数不符、时间或数值无法解析的行跳过。
- `InMemoryMarketStateStore.acceptForDecision` 在同一标的的锁内检查时间、接收和截取快照。只对接受的事件推进该标的的最大可见时间。共享缓存中的盘中线仍可供其他用途读取，交给 P5 的 1m 序列另行过滤。P5 以可见时间评估，按 Agent 防止倒序处理。

## 实盘行为变化

实盘行为变化：接入 P5 时，未确认、未到收盘、非 1m 或不完整的 K 线不再触发收盘评估和状态推进。突破、均值回归、ATR 和 EMA 仅使用已确认收盘序列（防止形成中的价量改变收盘信号）。缺失事件时间、被拒收或可见时间倒退的事件不再触发评估，决策取事件与接收时间较晚者（防止用旧时间读取较新快照，信号时间和冷却推进可能后移）。

普通 WS 接收、解析、落库和盘中快照接口保持原行为，实验规则默认开关未变。未改实盘交易接口。Python 改动仅影响离线研究。

## 验证方法

在仓库根目录执行。新增测试使用合成行情、固定时间、H2 或内存实现。WS 测试直接输入原始 JSON 帧，不建立交易所连接。

```bash
(cd quant-research && python3 -B -m unittest -v test_pit)
(cd quant-research && python3 -B -m unittest discover -s . -v)
mvn -B -Dtest='PointInTimeTest,ReplayTimeTest,P2ReplayAndPostHocTest,P5RuleEngineAndReplayEquivalenceTest' test
mvn -B test
```

### 修复前复现

| 命令或测试 | 原始行为 |
| --- | --- |
| `mvn -B -Dtest='ReplayTimeTest,P2ReplayAndPostHocTest' test` | 8 项，1 通过、6 失败、1 错误。DB 开盘即派发，内存未校正时序，CSV 未来根进入前缀，缺量行导致解析错误。 |
| `mvn -B -Dtest='P5RuleEngineAndReplayEquivalenceTest' test` | 扩充至 8 项时 3 通过、5 失败。两条规则和指标消费未确认线，拒收或旧事件使评估次数从期望 1 变为 5。 |
| `cd quant-research && python3 -B -m unittest -v test_pit` | 仅有成交测试时，5 个方法中记录 5 个断言失败（含子用例）、2 个错误。入场取决于当根量，超时和跳空开盘退出因当根零量报错。 |
| `test_pit.SyntheticReplayTests` | 额外用 `git show` 将基线 `e8f020f` 的 backtest.py 载入内存，1 项失败，第一笔账本行已不同。修复后同一测试通过。 |

新接口实现前，`PointInTimeTest` 因类不存在未能编译，`test_pit.PointInTimeTests` 5 项因缺少模块报错。以上接口缺失与原逻辑的断言失败分开记录。端到端合成回归按固定种子 100、101 生成 122 天分钟线，使用首折和窗口 12，只改 2021-12-01 01:15 UTC 入场分钟总量为零，重建特征及候选后比较整折账本。

### 本次验收

- `test_pit` 共 11 项全部通过。Python 全量发现显示 `Ran 18 tests`，18 个方法通过，0 个失败，另有 1 个类初始化错误和 1 个类跳过。与基线的 7 个通过方法及相同的类初始化结果相比，未增加失败。unittest 不把这两个类级结果计入 Ran。
- Java 指定四类共 19 项全部通过，0 失败、0 错误、0 跳过。其中 `PointInTimeTest` 3 项、`ReplayTimeTest` 5 项、`P2ReplayAndPostHocTest` 3 项、`P5RuleEngineAndReplayEquivalenceTest` 8 项。
- Java 全量共 1719 项，1703 通过、9 失败、7 错误、0 跳过。和基线 1705 项相比增加 14 项通过。按方法名、参数化用例编号、失败类型及次数逐条比对，失败和错误集合相同。两端全量命令均因既有问题返回非零。
- 另验证了上面的 Python 示例、两个 README 链接、倒序输入的 61 个整分钟切点，以及两种执行周期中上一根和当根的非有限量、负量处理。

| Java 既有失败类 | 本次结果与原因 |
| --- | --- |
| `P3SingleSymbolBindingTest` | 1 失败。带仓解绑期望 EXIT_ONLY，实际 UNBOUND。 |
| `OkxReconciliationConcurrencyTest` | 8 失败，含同一方法的两个参数化用例。涉及订单和成交对账状态、事务锁及并发冲突。 |
| `P0RecoveryAndAgentGuardTest` | 1 错误。Mockito 无法模拟 final 类 TradePlan。 |
| `PreTradeRiskEngineTest` | 6 错误。初始化时 Mockito 无法模拟 final 类 ContractProperties。 |

## NOT_TESTED 与适用范围

| 未验证内容 | 原因及边界 |
| --- | --- |
| NOT_TESTED · `test_replay.ReplayTests` 的 4 个方法 | 缺少本地 `.data/fund` 行情缓存，`setUpClass` 报 `KeyError: 1638316800000`。未下载或伪造历史行情，未重跑真实历史 60 折收益及选参。 |
| NOT_TESTED · `test_regime.PublicSampleTests` 的 4 个方法 | 未提供公开样本，原有类级跳过。未运行联网采样。 |
| NOT_TESTED · 真实首见时间、修订史和历史逐笔成交 | 历史表会覆盖同一开盘时间的记录，七列 CSV 无确认或到达元数据。J05 归档重建不在本阶段，收盘模拟不能消除事后修订偏差。 |
| NOT_TESTED · 实盘端到端与并发压力 | 按要求只用离线数据、H2 和固定时钟验证，未接生产库、真实 WS 会话、真实下单、模型或消息服务，未验证实盘性能或收益。 |
| NOT_TESTED · 其他路径的防前视保证 | 本阶段未改顾问和持仓模块的跨周期聚合（J11）、旧 CLI 时区与分桶（Q07）、其他研究账本或事后标签。新视图不重建缺格子线，也不恢复历史版本。此次测试不证明这些路径无泄漏。 |
