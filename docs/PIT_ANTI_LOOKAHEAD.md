# 防前视与时点数据（PIT）P0-A 与 P0-B

P0-B 处理新闻与顾问复盘的时间边界，并新增双端投毒测试。P0-A 覆盖 Java 行情回放、P5 收盘规则、Python 只读时点接口和 `quant-research/backtest.py` 开盘估算成交。时点指策略作出决策时可以看到的信息范围。所有示例时间均为 UTC。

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

## P0-B 新闻与顾问

### 新闻、公告和日历（J06–J08）

| 包内读取接口或公开入口 | 何时可见 |
| --- | --- |
| `MarketNewsStore.articles(asOf)` | 原文要求 `max(published_at, fetched_at) < asOf`。返回来源、标题、链接、发布和抓取时刻，不包含分类推断的币种。 |
| `MarketNewsStore.recent(asOf)` | 已分类事件还要求 `classified_at < asOf`。缺少首见时间的原文和缺少分类时间的标签均不返回。 |
| `NewsDirectionGuard.compare / evaluate / status` | 参数 `now` 即决策时刻。先取可见标签，再做币种匹配、衰减、影响筛选和两小时摘要排序。多空共用同一份结果。`status.sources` 仅表示当前抓取器健康状态，不用于方向评分。 |
| `OkxAnnouncementNewsSourceAdapter.searchAsOf(..., asOf)` | 仅查已有快照，不请求网络。发布时间可解析、严格早于决策，且快照完成时间也严格早于决策，才能匹配和截取。实盘 `search` 先加载快照，再取当前时刻。 |
| `MacroCalendarProvider.quietWindow(now)` | 静态配置视为已知计划。远端日历从最近 25 份成功快照中取决策前最后收到的一份。静默窗仍围绕计划发布时间计算，因此可以提前进入。 |

例如，11:50 发布、11:59 抓到、12:02 分类的消息，12:00 查询只看得到原文。12:02 整仍不能据此否决方向。若实际到 12:03 才抓到，即使标签更早，原文与分类也都要在 12:03 之后才可见。

复用 Flyway V80 的 `market_news_event`，无新增迁移。每个来源响应解析返回后记录 `fetched_at`，分类完成后、执行插入前记录 `classified_at`。用 `external_id` 去重，重复抓取不刷新首见。新时间向上取整到 `TIMESTAMP(6)` 可表达的微秒。历史行沿用原值，旧版可能使用整轮请求开始时间，无法从现有列还原真实到达时间。原文与分类仍同次写入，原文独立查询支持事后按首见重建，实盘未新增分类前发布通道。

新闻按发布时间回看最多 24 小时。刷新保持私有候选快照，记录下一条已知发布时间。读取时通过 `Visibility.visibleBefore` 对每个时间独立严格过滤。早于刷新时刻或越过下一发布时间的查询按自身窗口读库，不覆盖实盘缓存。新增入库行仍由原抓取调度刷新缓存。两小时摘要、有效期及评分阈值沿用原规则。

### 顾问决策时钟与复盘（J09、J10）

`SingleSymbolAiAdvisor(profiles, model, market, clock)` 接受已有 `PointInTimeClock`。离线测试传入固定时刻或 `ReplayClock`，实盘构造器使用 `Instant::now`。每次入场评估只取一次 `assessedAt`。方向评分、新闻、两种提示的行情时间参数、近期止损、复盘、记忆和审计共用它。持仓复审另取一次时钟，用于本次 5m 和 1H 缓存判断。注入时钟本身不会禁用网络，测试只用替身、固定回复和 H2。

- `SingleSymbolTradeRecordRepository` 在数据库中先要求 `CLOSED` 且 `closedAt < assessedAt`，按平仓时刻及 id 倒序取六笔。`buildRecentTradeReview` 再逐笔验证。连亏评分取同方向最近两笔，范围为 `[assessedAt - 2h, assessedAt)`。
- 近期止损提示先检查精确时刻。保留原来对过去记录的整小时、整分钟回看口径，即复盘已过整小时数不超过 12，止损已过整分钟数不超过 30。截断值不再用于判断是否已经平仓。
- 顾问调用 `AgentMemoryService.buildMemoryContext(agentId, owner, asOf)`。创建和更新都须严格早于决策，关联交易还须同属该用户和 Agent 且此前已平仓。先过滤再选近期反思，市场状态记忆的时效也按该决策计算。其他调用仍用原两参数入口。

### 双端投毒与首差

Python 在 `quant-research/test_canary.py` 复用 P0-A 的固定种子 100、101 和 122 天合成分钟线。仅把研究时段限定为首折，用实际 `exam.train` 的全部三个窗口训练。保留切点开盘，重新生成当分钟其余字段和全部后续行情，重建特征与候选。对训练分数、选定窗口、各窗口信号和选参后的信号、候选序列及入场逐位比较。跨界持仓排除退出、持有期与事后盈亏。首折选中窗口 10，五个切点的基准如下。

| UTC 切点（2021 年） | 已入场笔数 |
| --- | ---: |
| 12-01 00:00 | 0（折边界，核对训练和信号） |
| 12-01 01:15 | 1 |
| 12-09 12:00 | 206 |
| 12-16 13:25 | 207 |
| 12-26 09:37 | 207 |

两端先单独运行负对照。只有指定比较断言失败且首差索引正确才算检出。Java 直接比较有序的回调时间和完整事件、原文与标签列表、方向结果、状态及顾问提示文本。测试不以任意异常代替差异。

| 故意植入的错误 | 预期首差（从零计） |
| --- | --- |
| Python 指标读取下一分钟收盘 | `nextClose[167616]`，即切点前一分钟 |
| Python 用入场分钟总量过滤开盘成交 | `entries[0]`，第一笔消失 |
| Java 在开盘派发终值 | 12:01:30 切点前的事件索引 2 |
| Java 仅按发布过滤，忽略晚到或晚分类 | 摘要索引 1，两种情形分别检出 |
| Java 以整小时差判断未来 30 分钟平仓 | 盈亏索引 0 |

## 实盘行为变化

实盘行为变化：每个新闻源在响应后记录抓取时间，以该时刻校验 24 小时新鲜度。请求期间新发布的消息可能本轮入库，刚过期的消息会被排除。发布、首见或分类与决策等时或更晚的标签不再影响摘要、方向和新闻状态（避免把迟到信息提前计分）。新时间向后取整的幅度小于一微秒，刷新时增加一次下一发布时间查询，窗口不覆盖决策时刻时按时点查库（避免精度舍入提前可见或旧缓存漏报）。

实盘行为变化：下架公告排除无法解析发布时间、未来及等时公告，五分钟缓存从解析完成计时。公告和远端日历只使用决策前完成的快照（避免在拉取之前或同刻使用结果）。预配置宏观静默窗口不变。

实盘行为变化：顾问以同一时刻计算新闻和复盘、取提示行情并判断缓存，持仓复审也在单次调用内统一取时（避免跨越决策边界）。复盘、止损提示和连亏评分排除等时及未来平仓，复盘同刻按 id 倒序。顾问排除创建或更新时间不早于决策的记忆，也排除关联交易尚未确认平仓的记忆（防止未来记录挤占历史样本或泄漏结局）。没有调整策略阈值或交易接口。

实盘行为变化：接入 P5 时，未确认、未到收盘、非 1m 或不完整的 K 线不再触发收盘评估和状态推进。突破、均值回归、ATR 和 EMA 仅使用已确认收盘序列（防止形成中的价量改变收盘信号）。缺失事件时间、被拒收或可见时间倒退的事件不再触发评估，决策取事件与接收时间较晚者（防止用旧时间读取较新快照，信号时间和冷却推进可能后移）。

普通 WS 接收、解析、落库和盘中快照接口保持原行为，实验规则默认开关未变。未改实盘交易接口。Python 改动仅影响离线研究。

## 验证方法

### P0-B 复现与验收

先为旧逻辑接入可控时间源，保留原有采样位置，运行下列失败测试。测试全程使用固定时间、合成数据、内存替身或 H2。

| 修复前实际命令 | 结果 |
| --- | --- |
| `mvn -B -Dtest=NewsPointInTimeTest test` | 初版 9 项全部断言失败。6 项涉及等时或晚到标签，另有历史窗口、抓取时间、下架公告各 1 项。 |
| `mvn -B -Dtest=NewsPointInTimeTest#lateCalendarCannotBlockEarlierDecision test` | 1 项失败，远端日历提前触发静默。 |
| `mvn -B -Dtest=AdvisorClockTest test` | 首次因 H2 未启用 MySQL 兼容模式导致 V1 初始化 6 错误。按仓库现有配置启用兼容模式，重跑 6 项均为业务断言失败，包括未来 30 分钟盈利 777、等时连亏、止损提示、六笔挤占和两种提示跨时点。 |
| `mvn -B -Dtest=AdvisorClockTest#pinnedAndAutomaticMemoriesNeedVisibleVersionsAndClosedTrades test` | 1 项失败，决策后置顶和未来平仓记忆可见。 |
| `mvn -B -Dtest='NewsPointInTimeTest#advancing*+databasePrecision*' test` | 2 项失败，推进到新发布时间后缓存漏报，微秒精度舍入提前暴露原文。 |

额外交叉验证使用 `git show e8f020f:quant-research/backtest.py` 在独立 Python 进程内加载原始主账。运行 `test_canary.CanaryTests.test_detect_current_volume_at_first_open_fill`，1 项按预期失败，非植入分支也准确报告 `entries[0] differs`。未切换分支或覆盖工作区。

负对照和局部回归命令如下。各组均无失败、错误或跳过。

```bash
# 单独运行负对照，Python 2 项、Java 4 项
(cd quant-research && python3 -B -m unittest -v test_canary.CanaryTests.test_detect_next_close_at_previous_minute test_canary.CanaryTests.test_detect_current_volume_at_first_open_fill)
mvn -B -Dtest='ObservationCanaryTest#detects*,NewsPointInTimeTest#detects*,AdvisorClockTest#detects*' test

# 局部回归，按当时的测试数量分别为 14、62（最终扩充为 66）、126、23
(cd quant-research && python3 -B -m unittest -v test_canary test_pit)
mvn -B -Dtest=NewsPointInTimeTest,NewsDirectionGuardTest,OkxAnnouncementNewsSourceAdapterTest test
mvn -B -Dtest=AdvisorClockTest,DirectionalConfluenceScorerTest,SingleSymbolPriceActionAgentTest,SingleSymbolDirectionEngineIntegrationTest,AgentMemoryServiceTest test
mvn -B -Dtest=ObservationCanaryTest,NewsPointInTimeTest,AdvisorClockTest test
```

下列两条验收命令原样各跑两轮，最后执行一次 Java 全量。

```bash
(cd quant-research && python3 -B -m unittest discover -s . -v)
mvn -B -Dtest='PointInTimeTest,ReplayTimeTest,P2ReplayAndPostHocTest,P5RuleEngineAndReplayEquivalenceTest,NewsPointInTimeTest,AdvisorClockTest,ObservationCanaryTest' test
mvn -B test
```

- Python 两轮均显示 `Ran 21 tests`，21 个方法通过、0 失败，另有 1 个类初始化错误和 1 个类跳过，命令返回非零。排除耗时后输出一致。另在两个独立 Python 进程比较五个切点的训练分数、窗口、信号、候选和入场基准摘要，SHA-256 全部相同。
- Java 指定七类两轮均为 44 通过、0 失败、0 错误、0 跳过。Surefire 逐项名称、参数编号与结果一致。P0-A 四类 19 项，`NewsPointInTimeTest` 15 项、`AdvisorClockTest` 8 项、`ObservationCanaryTest` 2 项。
- Java 全量 1744 项，1728 通过、9 失败、7 错误、0 跳过，命令返回非零。相比 P0-A 的 1719 项新增 25 项且全部通过。对照 `verify/baseline_java.log` 的 1705 项原始基线，按方法、参数化编号、失败或错误分类、异常首行和次数逐条比对，16 项均相同。去重后 10 条摘要也与 `verify/baseline_java_failures.txt` 一致。两份基线文件位于审计工作区的仓库外。

| 全量既有问题 | 基线与本次相同 |
| --- | --- |
| `P3SingleSymbolBindingTest` | 1 失败，带仓解绑状态不符 |
| `OkxReconciliationConcurrencyTest` | 8 失败，7 个方法，其中 1 个有两个参数化用例 |
| `P0RecoveryAndAgentGuardTest` | 1 错误，Mockito 无法模拟 final 类 TradePlan |
| `PreTradeRiskEngineTest` | 6 错误，Mockito 无法模拟 final 类 ContractProperties |

## P0-A 验证记录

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

### P0-A 验收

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
| NOT_TESTED · 旧新闻真实首见、修订与提交延迟 | 旧数据的抓取时间可能早于响应，主表去重且未保存历史版本或事务提交时刻。未回填，未在生产 MySQL 验证驱动时间精度。 |
| NOT_TESTED · 公告和日历完整历史 | 公告只有当前进程最近一份快照，日历只有有限内存快照，重启、覆盖或超出保留范围后无法还原。配置变更和数据源健康状态无版本。 |
| NOT_TESTED · 完整历史顾问及记忆版本（J09、J10） | 只对单次决策取时、新闻和复盘做隔离。当前 REST、共享行情缓存、模型知识与响应延迟未做历史归档。已删除或更新前的记忆及被覆盖的内存止损记录无法恢复。未改其他调用方的实时记忆查询。 |
| NOT_TESTED · 更广泛的投毒范围 | Python 覆盖首折主账，未遍历全部策略版本、全部折、历史修订和真实费用。Java 以组件及固定回复验证，未做真实交易链路或完整历史模型请求回放。 |
| NOT_TESTED · `test_replay.ReplayTests` 的 4 个方法 | 缺少本地 `.data/fund` 行情缓存，`setUpClass` 报 `KeyError: 1638316800000`。未下载或伪造历史行情，未重跑真实历史 60 折收益及选参。 |
| NOT_TESTED · `test_regime.PublicSampleTests` 的 4 个方法 | 未提供公开样本，原有类级跳过。未运行联网采样。 |
| NOT_TESTED · 真实首见时间、修订史和历史逐笔成交 | 历史表会覆盖同一开盘时间的记录，七列 CSV 无确认或到达元数据。J05 归档重建不在本阶段，收盘模拟不能消除事后修订偏差。 |
| NOT_TESTED · 实盘端到端与并发压力 | 按要求只用离线数据、H2 和固定时钟验证，未接生产库、真实 WS 会话、真实下单、模型或消息服务，未验证实盘性能或收益。 |
| NOT_TESTED · 其他路径的防前视保证 | 本阶段未改顾问和持仓模块的跨周期聚合（J11）、旧 CLI 时区与分桶（Q07）、其他研究账本或事后标签。新视图不重建缺格子线，也不恢复历史版本。此次测试不证明这些路径无泄漏。 |
