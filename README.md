# Quant Assistant · OKX USDT 永续合约终端

[English](README.en.md)

Quant Assistant 是面向 OKX USDT 永续合约的多用户交易控制台。它提供全市场机会扫描、固定合约 Agent、账户与持仓管理，以及从开仓决策到平仓结算的记录。

## 两条交易路径

| 路径 | 从哪里开始 | 如何运行 |
| --- | --- | --- |
| 全市场扫描 | 「OKX合约」 | 共享扫描按流动性、量价结构和交易资格筛选候选，综合评分和 V2 排名帮助浏览并比较机会。扫描型 Agent 消费共享扫描结果，经过个人模型分析、风控和执行检查后，按配置演练、生成待确认订单或自动提交。 |
| 固定合约 Agent | 「我的 Agent」 | 新建表单绑定一个 USDT 永续合约，例如 `BTC-USDT-SWAP`。Agent 使用该合约的实时市场数据，按方向偏好、保证金和杠杆设置运行，持仓期间优先管理已有仓位。 |

## OKX 合约如何入选

「OKX合约」用小卡片展示最近发布的扫描结果，默认最多 20 个。V2 扫描从正在交易的 USDT 加密永续合约中筛选。默认要求市值数据有效且至少为 2,000 万美元，24 小时振幅上限为 40%，买卖点差最多为 0.08%，靠近中间价的买卖两侧深度分别至少为 5,000 USDT。

基础配置每轮最多发布 20 个候选，深度分析名额默认为发布上限的 3 倍（60 个）。可通过 `QUANT_AGENT_DEEP_ANALYSIS_LIMIT` 单独设置每轮深度分析上限。已有等待入场意图优先刷新，其余名额按 24 小时成交额和轮换覆盖分配。发布时依次优先考虑已有等待意图、当前可交易、等待触发、仅观察四档。同一档内按 V2 排名分 × 95% + 流动性原始分 × 5% 排序。合格数量不足 20 个时按实际数量展示。入选后，开仓仍需通过 Agent 的交易条件。

V2 排名分的基础权重是资金流 25、衍生品 20、相对强弱 15、市场结构 15、量能质量 10、突破 10、新闻 5。缺少适用维度的数据会降低排名分。看空候选不参与历史高点突破维度。

卡片的流动性原始分为 0–100 分，按 24 小时成交额占 40%、点差与深度组合占 30%、盘口深度占 30% 计算。它在卡片综合评分中占 25%。

## 从演练到交易

1. 登录后打开「系统控制」，核对服务器交易模式、紧急停止状态及旧版全局自动交易开关。服务器交易模式决定 OKX 环境，Agent 运行模式决定该 Agent 的执行方式。
2. 在「我的 Agent」创建固定合约 Agent，设置交易合约、方向偏好、固定保证金和目标杠杆。选择 `PAPER` 可演练该 Agent 的决策、持仓和结算流程，无需提交 OKX 委托。固定合约编辑器还提供 `AUTO`。扫描型 Agent 支持的 `MANUAL_CONFIRM` 会生成待确认订单。
3. 需要提交 OKX 模拟盘委托时，以 `DEMO` 启动服务，在「账号绑定」绑定对应的 OKX 模拟盘凭据，并选择 `AUTO`。扫描型 Agent 使用「大模型 API」中启用的个人模型配置。固定合约 Agent 也能使用该配置。在模型未配置或不可用时，固定合约 Agent 可根据行情指标生成计划。
4. 启动后在「我的 Agent」查看行情连接、实时**运行时间**、当前仓位、小白友好版**决策轨迹**与**开仓记录**（含顶部胜率/盈亏/手续费总览、持仓时长、保证金回报率、可视化「止损←开仓→止盈」价格进度条与白话中文步骤说明），以及交互式 K 线图（支持 **`1m / 5m / 15m / 1H / 4H / 24H`** 6 档周期切换、鼠标悬停/触屏滑动十字准星查看每根 OHLCV 数据，以及点击弹出带价格/时间轴、成交量副图与开仓/止盈/止损参考线的宽屏大图）。Agent 等待行情、预算或风控条件时，可从轨迹确认原因。手动运行可跳过固定合约 Agent 的首次等待时间，提交权限和执行条件仍由服务端检查。
5. **AI 纯行情结构自动交易模式**（`QUANT_AI_AGENT_PRICE_ACTION_MODE=true`，默认开启）与**多大模型自动故障切换**：当配置了个人大模型时，固定合约 Agent 由大模型直接阅读已收盘多周期裸 K 线（`1D / 4H / 1H / 15m`）、关键支撑阻力位、BTC 大盘背景、近期复盘与自动平仓反思记忆，按「定格局 → 看位置与 K 线语言 → 反方检验 → 择优决策」四步框架自主输出明确方向（`LONG` 或 `SHORT`，不输出 `WAIT`）：遵循 1D/4H 大周期主次铁律与横向箱体高空低多防假突破原则，不再被旧 EMA 规则分差前置拦截或覆盖方向。当默认或首选模型遇到余额用尽（429）、Key 失效（401/403）、超时或 5xx 时，系统自动按优先级切换调用你在「大模型 API」中配置的其他备用模型，全部模型失败时再降级到规则引擎兜底。

基础应用配置默认关闭固定合约后台调度和实时 WebSocket。直接运行应用时，在启动命令前设置 `QUANT_SINGLE_SYMBOL_ENABLED=true` 和 `QUANT_REALTIME_WS_ENABLED=true`。Compose 启动方式见下文。 [应用配置](src/main/resources/application.yml) · [Agent 页面](frontend/src/pages/AgentsPage.tsx)

在「我的 Agent」新建或编辑固定合约 Agent 时，可为每个 Agent 单独选择「跟随 AI」或「反向 AI」。新建默认跟随 AI，已有 Agent 在升级时继承所属账户原先的设置。修改从该 Agent 下一次开仓分析生效，适用于 PAPER、模拟盘和实盘。反向模式将模型看涨转为做空、看跌转为做多，并按相同风险距离重算保护价。方向与 Agent 限制冲突时跳过该信号。行情规则降级信号按原方向执行。交易记录显示信号来源、原始方向、模式与成交方向。已有持仓和已提交委托沿用开仓时的计划。

## 预算、仓位与保护

- 固定保证金是单次开仓的预算上限。下次预算取初始保证金与剩余净值中的较小值，剩余净值按初始保证金和累计已实现盈亏计算。预算耗尽时，Agent 自动暂停。
- 向 OKX 开仓时，系统取 Agent 当次预算和交易所账户可用 USDT 中的较小值，并预留手续费。最终张数还受合约面值、最小下单量、数量步长、市价单上限、有效杠杆及交易所返回的买入或卖出方向限额约束。「我的 Agent」中的名义价值用于估算，实际仓位以成交与持仓查询为准。
- 固定合约 Agent 在 OKX 模拟盘和实盘提交新开仓时，会冻结该笔交易的退出参数。每个参数优先取 Agent 覆盖值，其次取合约配置，最后取系统默认。市价开仓前核对方向报价、余额、可成交深度、逐仓强平估算和维护保证金档位。系统已移除单笔最大亏损比（`maxSingleLossPct`）字段（由 `V82` 迁移删除），名义仓位上限直接按 `当前净值 × 有效杠杆 × 0.90 × 风险倍率` 计算，并按固定杠杆梯度（`100 → 75 → 50 → 20 → 10 → 5 → 3`）自动向下预降级，确保逐仓强平价始终处于止损价安全外侧，同时受固定保证金、交易所限额及数量步长约束。
- `C = 2 × 单边手续费率 + 2 × 单边滑点率`。手续费优先使用该账户合约 taker 费率，回退值默认为 0.05%。BTC 单边滑点默认 0.01%，其他品种默认 0.05%。AI 结构止损距离校验范围为 `1.5%–4.5%`（目标 `2.2%–10.0%`，盈亏比 `1.40–4.0`），同时自适应波动止损执行 `clamp(2.5 × 15m ATR, 1.5%, 4.5%)` 下限保护，防止 15m 正常噪音频繁扫损。开仓时按最新可成交报价换算并对齐交易所价格步长，按最终止损距离冻结本单策略。首档止盈扣成本后不盈利时跳过；止损至估算强平价默认至少留出入场价的 0.10%。
- 实际成交均价与初始止损价的距离为 1R。默认分批止盈阶梯为：**TP1 `+1.5R` 平 30%（触及即推进整笔净保本止损）、TP2 `+2.5R` 平 35%（触及后止损至少锁至 `+1.0R`）、TP3 `+4.0R` 以标记价触发市价清掉余仓 35%**，另有一个覆盖全部余仓的标记价止损。持仓期间的黄灯预警在净浮盈状态下遇到强反向信号时，不再一次性市价全平，而是将止损保护单按现价约 `0.20%`（最小呼吸缓冲 `0.15%`）只紧不松地持续追踪锁利。平仓后止盈或单笔止损冷却 10 分钟，连续亏损 2 笔起下一单仓位减半（`0.5x`），连续亏损 3 笔冷却 60 分钟。标记价断流后可用成交后的完整分钟线补查；对于成交所在的那一分钟，仅采信带时间戳的成交后行情或该档的实际成交回执。
- 整笔保本的有利价格变化比例为 `g = C − 已实现净利润 USDT / (初始名义仓位 USDT × 余仓比例)`。多仓目标为 `E × (1 + g)`，空仓为 `E × (1 − g)`。净利润按实际成交价、数量、分摊的入场手续费及退出手续费或返佣计算。小仓位跳过不足最小量的提前止盈档。两档都无法拆分时启用单止盈和整仓止损，`single_tp_level` 默认 3，标记价仍可推进前面的止损阶段。post-only 拒单后默认最多重挂 2 次，偏离原目标最多 0.05%；超限后记录告警，转为原目标的标记价触发市价退出，已经越价则直接只减仓。
- 「当前委托」的普通单区展示 maker 委托，条件单区展示止损和末档止盈，按交易编号和档位对应。「我的 Agent → 开仓记录 → 分档成交与成本」查看成交、滑点、费用、资金费，以及实际与理论净盈亏。缺少自有委托成交归因时，理论值显示为空。升级前已有的持仓和待确认开仓使用原策略，PAPER 演练继续使用自己的本地平仓规则。迁移前运行 `python3 scripts/research/export_exit_cost_report.py --login-path=quant-readonly --database=okx_quant > filtered-agents.csv` 即可导出 CSV。该[导出工具](scripts/research/export_exit_cost_report.py)使用只读事务和默认回退费率；系统内的账户报告按可用的账户费率列出备用 R 低于底线、使用时会被自动放宽的 Agent。
- 在「当前持仓」查看仓位和手动平仓入口，在「当前委托/保护单」核对交易所委托及保护单。开仓、成交、保护委托和结算各有状态。在「交易复盘」「生命周期」和「平仓记录」查阅历史。
- 从「当前持仓」手动平掉固定合约 Agent 的仓位后，系统会核对交易所成交和剩余仓位。交易所确认仓位归零、相关委托结束并通过归属核验后，可从列表删除 Agent。若本地交易流水仍待结算，系统会先归档并继续对账。直接在 OKX App 或网页平仓时，引擎也会在确认仓位归零后核对成交。只有 Agent 自己的保护单成交覆盖全部退出数量才自动开下一单；检测到外部平仓或退出来源未能完全核实时，Agent 自动暂停。
- 「系统控制」提供紧急停止入口。暂停固定合约 Agent 或开启紧急停止会拦截新的开仓。后台调度开启时，系统仍会跟踪已提交的开仓并管理已有仓位的保护与减仓。

## 已结算盈亏

「总览」按北京时间展示当前用户的今日和累计已结算净盈亏。点击「总盈亏」可按月查看每日金额。固定合约交易按已结算的交易所记录计入，本地 PAPER 演练记录不计入。扫描交易按完整的开平仓成交、手续费和资金费汇总，已平仓但账目尚未齐全的交易单独显示待对账笔数。

## 防前视/时点数据（PIT）

历史回放按可见时间派发已确认的 K 线。12:00 开始的分钟线最早到 12:01 才能提供终值，已知更晚的接收时间时继续等待。Python 研究主账用上一根已收盘执行周期的成交量筛选开盘入场。旧历史表缺少逐版本接收记录，按收盘模拟的结果无法证明当时真实可成交。

实盘行为变化：接入 P5 的收盘规则只使用完整确认线，拒收或时间倒退的事件不再触发评估（防止盘中值充当终值及旧时刻读取新快照）。WS 解析和普通盘中缓存保留。

实盘行为变化：方向评分和摘要只用发布、抓取、分类都严格早于决策的新闻。顾问按同一时刻读取新闻和复盘，只取此前已平仓的交易与可见记忆（避免晚到消息、等时标签和未来盈亏改变决策）。历史首见时间不回填。双端投毒测试会先验证故意植入的泄漏能被检出。详见[时点接口、验收命令和限制](docs/PIT_ANTI_LOOKAHEAD.md)。

## 可观测性

从 Agent 决策轨迹、运行日志和平台状态定位交易拦截或行情连接异常。可选的 [Prometheus / Grafana Compose 文件](docker-compose.observability.yml) 与 [采集配置](observability/prometheus/prometheus.yml) 用于独立启动监控。默认采集目标为宿主机的 8080 端口，应用绑定其他地址或端口时按实际网络调整。首次启动监控前请设置 `GRAFANA_ADMIN_PASSWORD`，并限制监控端口的访问范围。

## 部署与启动

### 命令行启动

安装 JDK 17、Maven、Node.js 20 和 npm，并准备可连接的 MySQL。首次启动前，在当前终端设置 `MYSQL_HOST`、`MYSQL_PORT`、`MYSQL_DATABASE`、`MYSQL_USERNAME`、`MYSQL_PASSWORD`、`QUANT_AUTH_USERNAME`、`QUANT_AUTH_PASSWORD` 和 `QUANT_CREDENTIAL_MASTER_KEY`。配置项可参考 [.env.example](.env.example)。已有数据库继续使用原凭据加密主密钥。

#### Linux / macOS

在仓库根目录运行以下命令。它会构建前端，再通过 `start.sh` 打包并启动应用。默认访问 `http://127.0.0.1:8080/`。

```bash
npm --prefix frontend ci && npm --prefix frontend run build && \
  TRADING_MODE=DISABLED QUANT_AGENT_AUTO_TRADE_ENABLED=false \
  SPRING_WEB_RESOURCES_STATIC_LOCATIONS=file:./frontend/dist/ ./start.sh
```

#### Windows

另外安装 Python，并在仓库根目录打开 PowerShell。启动脚本使用已准备的 MySQL，同时启动前端、后端和行情辅助服务。访问 `http://127.0.0.1:5173/`。

```powershell
$env:TRADING_MODE = 'DISABLED'
$env:QUANT_AGENT_AUTO_TRADE_ENABLED = 'false'
.\start-dev.cmd -SkipDocker
```

### Docker Compose 本地启动

准备 Docker Engine 和 Compose v2。在仓库根目录创建本地配置并生成凭据加密主密钥。已有 `.env` 会保留，已有加密账户数据时继续使用原主密钥。

```bash
test -e .env || cp .env.example .env
openssl rand -base64 32
```

编辑根目录的 `.env`，按下表替换示例值。首次启动请使用 `DISABLED` 模式。

| 配置 | 本地启动值或用途 |
| --- | --- |
| `OKX_APP_IMAGE` | `okx-quant:local` |
| `TRADING_MODE` | `DISABLED` |
| `QUANT_AGENT_AUTO_TRADE_ENABLED` | `false` |
| `APP_BIND_ADDRESS` | `127.0.0.1` |
| `APP_PORT` | 默认为 `8080` |
| `MYSQL_PASSWORD`、`MYSQL_ROOT_PASSWORD` | 为应用和 MySQL 管理员分别设置密码 |
| `QUANT_AUTH_USERNAME`、`QUANT_AUTH_PASSWORD` | 首次启动时初始化管理员 |
| `QUANT_CREDENTIAL_MASTER_KEY` | 填写生成的 Base64 密钥，并与数据库备份配套保管 |

```bash
docker build --target web-runtime -t okx-quant:local .
docker compose --env-file .env config --quiet
docker compose --env-file .env up -d --wait
docker compose --env-file .env ps
```

默认控制台地址为 `http://127.0.0.1:8080/`。用初始化的管理员账号登录，并在系统状态确认交易模式为 `DISABLED`。MySQL 使用 `mysql-data` 命名卷，Flyway 在应用启动时执行迁移。若修改了 `APP_PORT`，请用对应端口访问。若需要局域网访问，将 `APP_BIND_ADDRESS` 设为宿主机的局域网地址，并核对防火墙。

### Docker Compose 启用固定合约 Agent

完成上述本地 Compose 配置后，在仓库根目录创建 `compose.single-symbol.yml`，并在其中添加以下内容。

```yaml
services:
  app:
    environment:
      QUANT_SINGLE_SYMBOL_ENABLED: "true"
      QUANT_REALTIME_WS_ENABLED: "true"
```

使用两个文件启动。可保持 `.env` 中的 `TRADING_MODE=DISABLED` 进行 `PAPER` 演练。需要接入 OKX 模拟盘时，将其设为 `DEMO` 后用同一命令重建应用容器，并在控制台绑定模拟盘账号。

```bash
docker compose --env-file .env -f docker-compose.yml -f compose.single-symbol.yml up -d --wait
```

### Docker Compose 服务器部署与升级

在构建机器登录对应镜像仓库，再执行 `./scripts/build-image.sh --push <镜像地址:版本>`。将 `docker-compose.yml` 和 `deploy.sh` 放到目标服务器，准备该环境专用的 `.env`，并将 `OKX_APP_IMAGE` 设为刚发布的镜像地址。然后执行检查和部署。

```bash
./deploy.sh --check
./deploy.sh
docker compose --env-file .env logs --tail=100 app
```

升级时更新镜像标签并执行相同步骤。备份数据库，随部署保留数据库卷。`docker compose down -v` 会删除该项目的 MySQL 数据卷。回滚镜像前请核对旧版本与当前数据库迁移的兼容性。

### 交易模式

| 模式 | 用途 |
| --- | --- |
| `DISABLED` | 查看行情和复盘，禁止下单和平仓 |
| `DEMO` | 使用 OKX 模拟盘账户验证交易流程 |
| `LIVE` | 使用真实账户交易。通过 `deploy.sh` 部署时，须显式设置 `LIVE_DEPLOY_CONFIRM=I_UNDERSTAND_LIVE_TRADING` |

真实密码和凭据保存在部署环境或密钥管理服务中。
