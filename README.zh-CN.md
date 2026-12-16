# Quant Assistant — OKX 永续合约 AI 交易机器人

[English](README.md) | [简体中文](README.zh-CN.md)

**Quant Assistant** 是面向 **OKX USDT 永续合约** 的自托管量化交易机器人和多用户控制台。你可以扫描全市场，也可以让大语言模型（LLM）交易 Agent 跟踪单个合约，查看每次决策的依据、风控检查和成交记录。

[从本地模拟交易开始](#快速开始)，用 `PAPER` 模式演练开仓到结算的全过程。要研究历史表现，可用 [Python 离线研究工作台](quant-research/README.md) 回测 BTC 和 ETH 策略。

[![Java](https://img.shields.io/badge/Java-17-ED8B00?logo=openjdk&logoColor=white)](pom.xml)
[![Spring Boot](https://img.shields.io/badge/Spring%20Boot-3.2.5-6DB33F?logo=springboot&logoColor=white)](pom.xml)
[![React](https://img.shields.io/badge/React-18%20%2B%20TypeScript-61DAFB?logo=react&logoColor=black)](frontend/package.json)
[![Python](https://img.shields.io/badge/Python-3%20PIT%20Research-3776AB?logo=python&logoColor=white)](quant-research/README.md)
[![Docker](https://img.shields.io/badge/Docker-Compose%20v2-2496ED?logo=docker&logoColor=white)](docker-compose.yml)
[![Observability](https://img.shields.io/badge/Observability-Prometheus%20%2B%20Grafana-E6522C?logo=prometheus&logoColor=white)](docker-compose.observability.yml)

---

## 目录

- [核心能力](#核心能力)
- [系统架构](#系统架构)
- [仓库目录](#仓库目录)
- [快速开始](#快速开始)
  - [Docker Compose 本地启动（推荐）](#docker-compose-本地启动推荐)
  - [Docker Compose 启用固定合约 Agent](#docker-compose-启用固定合约-agent)
  - [命令行启动（Linux / macOS / Windows）](#命令行启动linux--macos--windows)
  - [服务器部署与升级](#服务器部署与升级)
  - [交易模式](#交易模式)
- [交易路径：从演练到实盘](#交易路径从演练到实盘)
- [核心引擎机制与精确规格](#核心引擎机制与精确规格)
- [防前视 / 时点数据（PIT）与离线研究](#防前视--时点数据pit与离线研究)
- [可观测性与已结算盈亏](#可观测性与已结算盈亏)
- [深度文档索引](#深度文档索引)
- [安全实践与风险声明](#安全实践与风险声明)

---

## 核心能力

| 维度 | 核心特性 |
| --- | --- |
| **双交易路径** | **全市场 V2 扫描**按流动性、量价结构与 7 因子排名筛选 USDT 永续候选；**固定合约 AI Agent** 绑定单一合约（如 `BTC-USDT-SWAP`），基于实时 WebSocket 行情运行，持仓期间优先管理已有仓位。 |
| **纯行情结构 AI 与多模型故障切换** | 默认开启 **AI 纯行情结构自动交易模式**（`QUANT_AI_AGENT_PRICE_ACTION_MODE=true`），将已收盘多周期裸 K 线（`1D / 4H / 1H / 15m`）、关键支撑阻力位、BTC 大盘背景与平仓反思记忆交给个人大模型决策；支持 **跟随 AI / 反向 AI**、HTTP 429/401/403/5xx/超时下的**多大模型自动故障切换**及规则引擎兜底。 |
| **风控与三段止盈执行闭环** | 固定杠杆梯度自动预降级（`100 → 75 → 50 → 20 → 10 → 5 → 3`）确保逐仓强平位于止损安全外侧；ATR 自适应波动止损下限；**TP1（`+1.5R`）/ TP2（`+2.5R`）/ TP3（`+4.0R`）** 分批止盈与整笔净保本推进、黄灯只紧不松追踪锁利、连亏缩量冷却、外部平仓检测与**紧急停止（Kill Switch）**。 |
| **时点数据（PIT）与防前视检查** | 按决策时刻筛选已收盘 K 线、新闻和复盘记录。[查看测试覆盖范围](#防前视--时点数据pit与离线研究)。 |
| **多用户控制台与可观测性** | 个人凭据加密存储（`QUANT_CREDENTIAL_MASTER_KEY`），支持 `PAPER` / `MANUAL_CONFIRM` / `AUTO` 执行模式、6 周期交互式 K 线图（`1m / 5m / 15m / 1H / 4H / 24H`）、小白友好版**决策轨迹**、北京时间已结算盈亏日历，以及可选 **Prometheus + Grafana** 监控。 |

---

## 系统架构

```mermaid
flowchart LR
    User["交易员 / 多用户浏览器"] --> UI["React + TypeScript 控制台<br/>(frontend/)"]
    UI --> API["Spring Boot 交易核心<br/>(Java 17 · src/)"]

    subgraph Core["交易与风控引擎"]
        API --> Scanner["全市场 V2 扫描器<br/>(流动性 + 7 因子排名)"]
        API --> Agent["固定合约 AI Agent<br/>(裸 K 线结构 + 多模型切换)"]
        Scanner --> Risk["风控、动态降杠杆<br/>与三段止盈执行引擎"]
        Agent --> Risk
    end

    Agent --> LLM["个人大模型 API<br/>(主模型 + 备用自动切换)"]
    Risk --> OKX["OKX V5 REST & WebSocket<br/>(DISABLED / DEMO / LIVE)"]
    API --> DB["MySQL + Flyway 自动迁移"]
    API --> Obs["Prometheus / Grafana<br/>(observability/)"]

    subgraph Research["隔离离线研究（无下单权限）"]
        QR["Python PIT 研究工作台<br/>(quant-research/)"] --> OKXPub["OKX 公共历史数据"]
    end
```

---

## 仓库目录

| 路径 | 说明 |
| --- | --- |
| [`src/`](src) | Java 17 / Spring Boot 3.2.5 后端：OKX V5 接入、V2 市场扫描、固定合约 AI Agent、多大模型故障切换、风控与退出编排、Flyway 迁移及 PIT 防前视守卫。 |
| [`frontend/`](frontend) | React 18 + TypeScript + Vite 6 + Tailwind CSS v4 + MUI/Radix 控制台：OKX 合约看板、我的 Agent、6 周期交互式 K 线、决策轨迹、当前持仓/委托与盈亏日历。 |
| [`quant-research/`](quant-research/README.md) | Python 离线 BTC/ETH 基金研究工作台：含时点视图（`pit`）、滚动回测、归因/审计脚本与双币投毒测试。**不包含任何交易密钥或下单函数。** |
| [`akshare-service/`](akshare-service) | 本地开发环境下使用的行情辅助服务。 |
| [`observability/`](observability/prometheus/prometheus.yml) | 搭配 [`docker-compose.observability.yml`](docker-compose.observability.yml) 使用的 Prometheus 采集配置与 Grafana 监控入口。 |
| [`scripts/`](scripts) | 镜像构建推送脚本与只读研究/审计导出工具（如 [`export_exit_cost_report.py`](scripts/research/export_exit_cost_report.py)）。 |
| [`docs/`](docs) | 深度技术设计文档、PIT 防前视规范、退出架构文档与历史评估 Runbook。 |

---

## 快速开始

### Docker Compose 本地启动（推荐）

准备 **Docker Engine** 与 **Docker Compose v2**。

1. 在仓库根目录创建 `.env` 并生成 32 字节 Base64 凭据加密主密钥（已有 `.env` 会保留；若数据库已含加密账户数据，继续使用原主密钥）：

```bash
test -e .env || cp .env.example .env
openssl rand -base64 32
```

2. 编辑根目录 `.env`，按下表替换示例值。**首次启动请保持 `TRADING_MODE=DISABLED`：**

| 配置项 | 本地启动值或用途 |
| --- | --- |
| `OKX_APP_IMAGE` | `okx-quant:local` |
| `TRADING_MODE` | `DISABLED` |
| `QUANT_AGENT_AUTO_TRADE_ENABLED` | `false` |
| `APP_BIND_ADDRESS` | `127.0.0.1` |
| `APP_PORT` | 默认为 `8080` |
| `MYSQL_PASSWORD`、`MYSQL_ROOT_PASSWORD` | 为应用和 MySQL 管理员分别设置密码 |
| `QUANT_AUTH_USERNAME`、`QUANT_AUTH_PASSWORD` | 首次启动时初始化管理员账号 |
| `QUANT_CREDENTIAL_MASTER_KEY` | 填写生成的 Base64 密钥，并与数据库备份配套保管 |

3. 构建并启动服务：

```bash
docker build --target web-runtime -t okx-quant:local .
docker compose --env-file .env config --quiet
docker compose --env-file .env up -d --wait
docker compose --env-file .env ps
```

4. 访问 `http://127.0.0.1:8080/`，使用初始化管理员账号登录，并在「系统控制」确认交易模式为 `DISABLED`。MySQL 使用 `mysql-data` 命名卷，Flyway 在应用启动时自动执行迁移。如需局域网访问，将 `APP_BIND_ADDRESS` 设为宿主机局域网地址并核对防火墙。

### Docker Compose 启用固定合约 Agent

基础应用配置默认关闭固定合约后台调度与实时 WebSocket（[`application.yml`](src/main/resources/application.yml)）。在仓库根目录创建 `compose.single-symbol.yml`：

```yaml
services:
  app:
    environment:
      QUANT_SINGLE_SYMBOL_ENABLED: "true"
      QUANT_REALTIME_WS_ENABLED: "true"
```

使用两个 Compose 文件启动。可保持 `.env` 中的 `TRADING_MODE=DISABLED` 进行本地 `PAPER` 演练；接入 OKX 模拟盘时将其改为 `DEMO`，用同一命令重建容器并在控制台绑定模拟盘凭据：

```bash
docker compose --env-file .env -f docker-compose.yml -f compose.single-symbol.yml up -d --wait
```

### 命令行启动（Linux / macOS / Windows）

需准备 **JDK 17**、**Maven**、**Node.js 20 + npm** 及可连接的 **MySQL**。首次启动前设置 `MYSQL_HOST`、`MYSQL_PORT`、`MYSQL_DATABASE`、`MYSQL_USERNAME`、`MYSQL_PASSWORD`、`QUANT_AUTH_USERNAME`、`QUANT_AUTH_PASSWORD`、`QUANT_CREDENTIAL_MASTER_KEY`（参考 [`.env.example`](.env.example)）。直接运行应用如需启用固定合约 Agent，在启动命令前额外设置 `QUANT_SINGLE_SYMBOL_ENABLED=true` 和 `QUANT_REALTIME_WS_ENABLED=true`。

<details>
<summary><strong>Linux / macOS 启动命令</strong>（默认访问 <code>http://127.0.0.1:8080/</code>）</summary>

```bash
npm --prefix frontend ci && npm --prefix frontend run build && \
  TRADING_MODE=DISABLED QUANT_AGENT_AUTO_TRADE_ENABLED=false \
  SPRING_WEB_RESOURCES_STATIC_LOCATIONS=file:./frontend/dist/ ./start.sh
```

</details>

<details>
<summary><strong>Windows PowerShell 启动命令</strong>（需额外安装 Python；访问 <code>http://127.0.0.1:5173/</code>）</summary>

```powershell
$env:TRADING_MODE = 'DISABLED'
$env:QUANT_AGENT_AUTO_TRADE_ENABLED = 'false'
.\start-dev.cmd -SkipDocker
```

</details>

### 服务器部署与升级

在构建机器登录镜像仓库并执行 `./scripts/build-image.sh --push <镜像地址:版本>`，将 [`docker-compose.yml`](docker-compose.yml) 与 [`deploy.sh`](deploy.sh) 放到目标服务器，准备专用 `.env` 并将 `OKX_APP_IMAGE` 设为刚发布的镜像标签，然后执行检查与部署：

```bash
./deploy.sh --check
./deploy.sh
docker compose --env-file .env logs --tail=100 app
```

升级时更新镜像标签并重复上述步骤。升级前请备份数据库并保留数据卷（`docker compose down -v` **会删除**项目的 `mysql-data` 卷）。回滚镜像前请核对旧版本与当前数据库迁移的兼容性。

### 交易模式

| 模式 | 用途 |
| --- | --- |
| `DISABLED` | 查看行情、运行本地 `PAPER` 演练与复盘，禁止交易所下单与平仓。 |
| `DEMO` | 绑定 OKX 模拟盘账户，验证完整委托、保护单与对账流程。 |
| `LIVE` | 使用真实账户交易。通过 [`deploy.sh`](deploy.sh) 部署时必须显式设置 `LIVE_DEPLOY_CONFIRM=I_UNDERSTAND_LIVE_TRADING`。 |

---

## 交易路径：从演练到实盘

| 路径 | 控制台入口 | 运行方式 |
| --- | --- | --- |
| **全市场扫描** | 「OKX合约」 | 共享 V2 扫描按流动性、量价结构和交易资格筛选候选，综合评分与 V2 排名辅助筛选。扫描型 Agent 消费扫描结果，经个人模型分析、风控与执行检查后，按配置执行 `PAPER`、`MANUAL_CONFIRM` 或 `AUTO`。 |
| **固定合约 Agent** | 「我的 Agent」（[`AgentsPage.tsx`](frontend/src/pages/AgentsPage.tsx)） | 绑定单个 USDT 永续合约（如 `BTC-USDT-SWAP`），使用实时行情，按方向偏好、固定保证金和目标杠杆运行；持仓期间优先管理已有仓位。 |

### 使用步骤

1. **核对系统状态**：登录后打开「系统控制」，核对服务器交易模式、紧急停止状态及旧版全局自动交易开关。服务器交易模式决定 OKX 环境，Agent 运行模式决定单个 Agent 的执行方式。
2. **本地 `PAPER` 演练**：在「我的 Agent」新建固定合约 Agent，配置合约、方向偏好、固定保证金和目标杠杆。选择 `PAPER` 可完整演练决策、持仓和结算，无需向 OKX 提交委托（固定合约支持 `AUTO`，扫描型 Agent 支持 `MANUAL_CONFIRM` 生成待确认订单）。
3. **接入模拟盘与大模型**：需要提交 OKX 模拟盘委托时，以 `DEMO` 启动服务，在「账号绑定」绑定模拟盘凭据，在「大模型 API」配置个人模型，并选择 `AUTO`。模型未配置或不可用时，固定合约 Agent 可降级按行情指标生成计划。
4. **查看轨迹与交互式 K 线**：启动后在「我的 Agent」查看行情连接、实时**运行时间**、当前仓位、小白友好版**决策轨迹**与**开仓记录**（顶部胜率/盈亏/手续费总览、持仓时长、保证金回报率、可视化「止损←开仓→止盈」进度条与白话中文步骤说明），以及交互式 6 周期 K 线图（**`1m / 5m / 15m / 1H / 4H / 24H`**、悬停/触屏十字准星 OHLCV 读数、点击弹出带成交量副图和开仓/止盈/止损参考线的宽屏大图）。手动运行可跳过首次等待，服务端权限与风控检查仍强制生效。
5. **AI 纯行情结构与跟随/反向模式**：`QUANT_AI_AGENT_PRICE_ACTION_MODE=true`（默认开启）下，固定合约 Agent 将已收盘多周期裸 K 线（`1D / 4H / 1H / 15m`）、关键支撑阻力位、BTC 大盘背景、近期复盘与自动平仓反思记忆交给大模型，按「定格局 → 看位置与 K 线语言 → 反方检验 → 择优决策」四步框架直接输出 `LONG` 或 `SHORT`（不被旧 EMA 规则分差前置拦截或覆盖）。当默认模型遭遇 429、401/403、超时或 5xx 时，系统按优先级自动切换至其他备用模型，全部失败后降级规则引擎。每个固定合约 Agent 可单独选择「跟随 AI」（默认）或「反向 AI」（镜像方向与风险距离；方向冲突时跳过；规则降级信号保持原方向）。

---

## 核心引擎机制与精确规格

下方折叠区完整保留了 V2 选币权重、动态降杠杆、三段止盈与净保本公式、归因导出及对账细则，便于深度审阅与参数核对。

<details>
<summary><strong>全市场 V2 选币门槛、排名权重与流动性评分细则</strong></summary>

- **候选池与展示**：「OKX合约」默认展示最近发布的最多 `20` 个扫描卡片。V2 扫描从正在交易的 USDT 加密永续合约中筛选，默认门槛：
  - 有效市值 `>= 2,000 万美元`
  - 24 小时振幅 `<= 40%`
  - 买卖点差 `<= 0.08%`
  - 靠近中间价的买卖两侧深度分别 `>= 5,000 USDT`
- **分析名额与发布优先级**：
  - 基础配置每轮最多发布 `20` 个候选，深度分析名额默认为发布上限的 `3` 倍（`60` 个，可通过 `QUANT_AGENT_DEEP_ANALYSIS_LIMIT` 单独覆盖）。已有等待入场意图优先刷新，其余名额按 24 小时成交额与轮换覆盖分配。
  - 发布优先级依次为：已有等待意图 → 当前可交易 → 等待触发 → 仅观察。同档内按 `V2 排名分 × 95% + 流动性原始分 × 5%` 排序。合格不足 20 个按实际数量展示；入选后仍需通过 Agent 开仓条件。
- **V2 排名分基础权重**：资金流 `25`、衍生品 `20`、相对强弱 `15`、市场结构 `15`、量能质量 `10`、突破 `10`、新闻 `5`。缺少适用维度数据会降低排名分；看空候选不参与历史高点突破维度。
- **流动性原始分（`0–100`）**：24 小时成交额占 `40%`、点差与深度组合占 `30%`、盘口深度占 `30%`，在卡片综合评分中占 `25%`。

</details>

<details>
<summary><strong>预算、动态降杠杆、三段止盈阶梯、净保本公式与对账机制</strong></summary>

- **预算与下单约束**：
  - 固定保证金为单次开仓预算上限；下次预算 = `min(初始保证金, 剩余净值)`（剩余净值按初始保证金与累计已实现盈亏计算），预算耗尽自动暂停。
  - OKX 开仓取 `min(Agent 当次预算, 交易所账户可用 USDT)` 并预留手续费，受合约面值、最小下单量、数量步长、市价单上限、有效杠杆及交易所方向限额约束。
  - OKX 模拟盘与实盘新开仓会冻结退出参数（优先级：Agent 覆盖 → 合约配置 → 系统默认），开仓前核对报价、余额、可成交深度、逐仓强平估算及维护保证金档位。
  - 系统已移除单笔最大亏损比（`maxSingleLossPct`，由 `V82` 迁移删除），名义仓位上限直接按 `当前净值 × 有效杠杆 × 0.90 × 风险倍率` 计算，并按固定杠杆梯度（`100 → 75 → 50 → 20 → 10 → 5 → 3`）自动向下预降级，确保逐仓强平价始终处于止损价安全外侧。
- **成本模型与止损校验**：
  - 双边成本 `C = 2 × 单边手续费率 + 2 × 单边滑点率`。优先使用账户合约 taker 费率（默认回退 `0.05%`）；单边滑点 BTC 默认 `0.01%`，其他品种默认 `0.05%`。
  - AI 结构止损校验范围 `1.5%–4.5%`（目标 `2.2%–10.0%`，盈亏比 `1.40–4.0`），自适应波动止损执行 `clamp(2.5 × 15m ATR, 1.5%, 4.5%)` 下限保护；首档止盈扣成本后不盈利时跳过；止损至估算强平价默认留出至少入场价的 `0.10%`。
- **三段分批止盈、追踪锁利与冷却**：
  - `1R` = 实际成交均价 `E` 与初始止损价的距离。
  - 默认分批止盈阶梯：**TP1 `+1.5R` 平 `30%`**（post-only，触及推进整笔净保本止损）、**TP2 `+2.5R` 平 `35%`**（post-only，触及锁止损至至少 `+1.0R`）、**TP3 `+4.0R` 以标记价触发市价清余仓 `35%`**，配覆盖全部余仓的标记价止损。
  - 持仓净浮盈状态下遇到强黄灯预警，不一次性市价全平，改为按现价约 `0.20%`（最小呼吸缓冲 `0.15%`）只紧不松追踪锁利。
  - 冷却机制：止盈或单笔止损冷却 `10` 分钟；连续亏损 `2` 笔起下一单仓位减半（`0.5x`）；连续亏损 `3` 笔冷却 `60` 分钟。
  - 标记价断流补查：成交后的完整分钟线可补查触及；成交所在分钟仅采信带时间戳的成交后行情或实际成交回执。
- **整笔净保本公式与回退规则**：
  - 整笔保本有利价格变化比例 `g = C − 已实现净利润 USDT / (初始名义仓位 USDT × 余仓比例)`；多仓目标 `E × (1 + g)`，空仓目标 `E × (1 − g)`。净利润包含实际成交、分摊入场费及退出费/返佣。
  - 小仓位跳过不足最小量的提前止盈档；两档均无法拆分时启用单止盈（`single_tp_level` 默认 `3`）与整仓止损，标记价仍可推进前面止损阶段。
  - post-only 拒单默认最多重挂 `2` 次、偏离原目标最多 `0.05%`；超限告警并转为原目标标记价触发市价退出，已越价则直接只减仓退出。
- **对账、导出工具与外部平仓保护**：
  - 「当前委托」普通单区展示 maker 委托，条件单区展示止损与末档止盈。「我的 Agent → 开仓记录 → 分档成交与成本」展示成交、滑点、费用、资金费及实际/理论净盈亏（缺归因时理论值留空）。升级前已有持仓/待确认开仓沿用原策略，`PAPER` 沿用本地规则。
  - 迁移前只读 CSV 导出工具（[`export_exit_cost_report.py`](scripts/research/export_exit_cost_report.py)）：
    ```bash
    python3 scripts/research/export_exit_cost_report.py --login-path=quant-readonly --database=okx_quant > filtered-agents.csv
    ```
  - 在「当前持仓」手动平仓或直接在 OKX App/网页平仓后，系统核对交易所成交与仓位归零。仅当 Agent 自身保护单成交覆盖全部退出数量时才自动开下一单；检测到外部平仓或无法完全核实退出来源时自动暂停。删除 Agent 时若本地流水待结算则先归档继续对账。
  - 暂停固定合约 Agent 或开启「系统控制 → 紧急停止」将拦截新开仓，同时继续跟踪已提交开仓并管理已有仓位保护。

</details>

---

## 防前视 / 时点数据（PIT）与离线研究

回测时，一条新闻即使在决策前发布，如果系统在决策后才收到它，也应排除。Quant Assistant 用决策时间作为截止点，降低历史回放和策略研究中的前视偏差。

- **历史回放与已收盘 K 线**：`12:00` 开始的分钟线最早到 `12:01` 才提供终值（若已知更晚接收时间则继续等待）。Python 研究主账严格使用上一根已收盘执行周期成交量筛选开盘入场。
- **实盘 P5 收盘守卫**：收盘规则只使用完整确认线，拒收或时间倒退事件不触发评估（保留 WS 解析与普通盘中展示缓存）。
- **新闻与复盘可见性**：方向评分和摘要只使用发布、抓取、分类都严格早于决策时刻的新闻；顾问在同一决策时刻读取新闻、此前已平仓交易与可见记忆，不回填历史首见时间。
- **防前视测试**。测试会改动未来的 K 线、晚到的新闻或事后盈亏，检查早先的决策是否随之变化。另有故意读取未来数据的对照用例，用于检查测试能否发现泄漏。

**验证范围**。Python 测试覆盖滚动回测第一个窗口的主账本，Java 测试覆盖部分组件并使用固定回复。测试未覆盖全部策略和窗口、历史数据修订、完整模型请求回放或实盘端到端交易。

详见 [`docs/PIT_ANTI_LOOKAHEAD.md`](docs/PIT_ANTI_LOOKAHEAD.md)（时点接口、验收命令与限制）及 [`quant-research/README.md`](quant-research/README.md)（离线 BTC/ETH 研究工作台与 `python3 -B -m unittest discover -s quant-research -v` 测试入口）。

---

## 可观测性与已结算盈亏

- **已结算盈亏**：「总览」按**北京时间（UTC+8）**展示当前用户今日与累计已结算净盈亏，点击「总盈亏」可按月查看每日金额。固定合约按已结算交易所记录计入（不含本地 `PAPER` 演练）；扫描交易按完整开平仓成交、手续费与资金费汇总，账目未齐全的已平仓交易单独显示待对账笔数。
- **监控指标与看板**：通过决策轨迹、运行日志和平台状态定位拦截或断流；可选用 [`docker-compose.observability.yml`](docker-compose.observability.yml) 与 [`observability/prometheus/prometheus.yml`](observability/prometheus/prometheus.yml) 独立启动 Prometheus + Grafana（默认采集宿主机 `8080` 端口）。首次启动前请设置 `GRAFANA_ADMIN_PASSWORD` 并限制监控端口访问范围。

---

## 深度文档索引

| 文档 | 内容 |
| --- | --- |
| [`docs/PIT_ANTI_LOOKAHEAD.md`](docs/PIT_ANTI_LOOKAHEAD.md) | 时点数据接口、实盘变化、双端投毒测试与限制 |
| [`docs/CURRENT_EXIT_ARCHITECTURE.md`](docs/CURRENT_EXIT_ARCHITECTURE.md) | 退出编排、委托状态与保护生命周期 |
| [`docs/PROFIT_PROTECTION_DESIGN.md`](docs/PROFIT_PROTECTION_DESIGN.md) | 三段止盈阶梯、净保本推进与利润保护设计 |
| [`docs/HISTORICAL_EVALUATION_RUNBOOK.md`](docs/HISTORICAL_EVALUATION_RUNBOOK.md) | 历史回放与评估操作手册 |
| [`docs/TELEGRAM_NOTIFICATION_GUIDE.md`](docs/TELEGRAM_NOTIFICATION_GUIDE.md) | 可选 Telegram 通知配置指南 |
| [`quant-research/README.md`](quant-research/README.md) | 离线 BTC/ETH 基金研究工作台、审计与 PIT 测试 |

---

## 安全实践与风险声明

- **凭据安全**：切勿提交 `.env`、API Key、Passphrase 或 `QUANT_CREDENTIAL_MASTER_KEY`。真实密码和凭据应保存在部署环境或密钥管理服务中，并与加密数据库备份配套保管原主密钥。
- **灰度上线**：启用 `LIVE` 前务必先在 `DISABLED`（`PAPER`）与 `DEMO` 模式完成完整流程核验。
- **交易风险声明**：加密货币永续合约具有高杠杆与本金损失风险。本项目用于量化研究与自动化交易流程管理，用户需自行承担 API 权限配置、风控参数设定与实盘交易结果。
