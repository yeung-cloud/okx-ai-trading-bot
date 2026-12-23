# Quant Assistant — OKX 永续合约交易与研究系统

[English](README.md) | [简体中文](README.zh-CN.md)

**Quant Assistant** 是面向 **OKX USDT 永续合约** 的自托管交易系统和多用户控制台。程序按既有策略确定方向，按预算、止损和账户约束计算仓位。AI 可以在后台提出有证据的异议，包括持仓复判。它没有开仓、否决、反向、调仓、修改风控或平仓权限。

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
- [双盘切换](#双盘切换)
- [交易路径：从演练到实盘](#交易路径从演练到实盘)
- [核心引擎机制与精确规格](#核心引擎机制与精确规格)
- [交易与影子研究](#交易与影子研究)
- [隔离回放与专项验证](#隔离回放与专项验证)
- [防前视 / 时点数据（PIT）与离线研究](#防前视--时点数据pit与离线研究)
- [可观测性与已结算盈亏](#可观测性与已结算盈亏)
- [深度文档索引](#深度文档索引)
- [安全实践与风险声明](#安全实践与风险声明)

---

## 核心能力

| 维度 | 核心特性 |
| --- | --- |
| **两条交易路径** | 全市场扫描沿用准入与七因子排名，在合格 USDT 永续中发现候选。固定合约 Agent 跟踪指定标的，优先管理已持仓位。 |
| **异步研究** | 哨兵、链上核验、叙事溯源和分析师记录候选、反证、缺失与失效条件。独立计算订单流、条件概率、净期望收益和反事实结果。 |
| **风控与持仓保护** | 风险预算限制、逐仓强平距离检查、杠杆逐级下调、三段止盈、净保本及交易所保护单。关键决策落库失败阻止新增风险，继续处理减仓、退出与对账。 |
| **时点数据（PIT）与防前视检查** | 按决策时刻筛选已收盘 K 线、新闻和复盘记录。[查看测试覆盖范围](#防前视--时点数据pit与离线研究)。 |
| **双盘与可观测性** | 独立账户、凭据与存储。切换当前盘面时仍可见另一盘的 Agent 和保护状态。支持成交归因、滑点、执行时延分布和毫秒级时间轴。 |

---

## 系统架构

```mermaid
flowchart LR
    User["交易员 / 多用户浏览器"] --> UI["React + TypeScript 控制台<br/>(frontend/)"]
    UI -->|"/api/quant"| API["当前主服务"]
    UI -->|"/api/peer/quant"| Peer["可选独立服务<br/>另一环境与专属数据库"]

    subgraph Core["交易与风控引擎"]
        API --> Scanner["全市场 V2 扫描器<br/>(流动性 + 7 因子排名)"]
        API --> Agent["固定合约 Agent<br/>行情事件与定时兜底"]
        Scanner --> Risk["风控、动态降杠杆<br/>与三段止盈执行引擎"]
        Agent --> Risk
    end

    Risk --> Journal["同步决策日志与风险预占"]
    Journal --> DB
    Journal -.-> ResearchJob["异步证据、AI 异议与影子计算"]
    Agent --> Guard["独立保护与回报处理"]
    Guard --> OKX
    Journal -->|复核通过| OKX["OKX V5 REST 与 WebSocket"]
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
| [`src/`](src) | Java 17 / Spring Boot 3.2.5 后端，包含 OKX 行情与执行、交易策略、风控、决策日志、影子研究、性能监控与 Flyway 迁移。 |
| [`frontend/`](frontend) | React 18 + TypeScript + Vite 6 + Tailwind CSS v4 + MUI/Radix 控制台：OKX 合约看板、我的 Agent、6 周期交互式 K 线、决策轨迹、当前持仓/委托与盈亏日历。 |
| [`quant-research/`](quant-research/README.md) | Python 离线 BTC/ETH 时点研究、公开数据导入、方向对照、概率与收益评估、隔离执行基准。无需交易凭据。 |
| [`akshare-service/`](akshare-service) | 本地开发环境下使用的行情辅助服务。 |
| [`observability/`](observability/prometheus/prometheus.yml) | 搭配 [`docker-compose.observability.yml`](docker-compose.observability.yml) 使用的 Prometheus 采集配置与 Grafana 监控入口。 |
| [`scripts/`](scripts) | 镜像构建推送脚本与只读研究/审计导出工具（如 [`export_exit_cost_report.py`](scripts/research/export_exit_cost_report.py)）。 |
| [`docs/`](docs) | 深度技术设计文档、PIT 防前视规范、退出架构文档与历史评估 Runbook。 |

---

## 快速开始

### Docker Compose 本地启动（推荐）

准备 **Docker Engine** 与 **Docker Compose v2**。下列启动步骤会自动迁移数据库，仅用于已经确认可写的新建隔离环境。仅做离线研究或运行基准时请直接进入[隔离回放与专项验证](#隔离回放与专项验证)。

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

两个 Compose 文件合用时，保留 `TRADING_MODE=DISABLED` 进行本地 `PAPER` 演练。新建模拟盘服务须单独配置数据库、数据卷和模拟盘凭据。固定合约向交易所发单还要求 `QUANT_SINGLE_SYMBOL_ALLOWED_MODE` 与当前环境一致，默认值为 `DEMO`。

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

## 双盘切换

`PAPER` 是单个 Agent 的本地演练方式，`DEMO` 和 `LIVE` 是服务端绑定的 OKX 环境。**右上角按钮只切换当前标签页的操作对象**。切换不会启动交易、停掉另一端的 Agent、搬移订单或撤销保护。已提交的请求仍归原盘。两盘都在运行时，两边的真实权限和交易风险继续生效。

1. 单服务默认 `quant.terminal.paired=false`。双盘需要两个独立的后端进程，各自使用专属数据库与数据卷、凭据、加密主密钥、会话和研究目录。一端绑定 `DEMO`，另一端绑定 `LIVE`，两端均显式配置 `QUANT_TERMINAL_PAIRED=true`。`DISABLED` 不能参与双盘。仓库的基础 Compose 只定义单服务，新增环境变量需显式传入服务。
2. 同源入口将 `/api/quant` 转发给主服务，将 `/api/peer/quant` 重写为另一服务的 `/api/quant`。保留请求与响应的 `X-Quant-Environment`，不要缓存或重定向鉴权流量。开发代理读取 `VITE_BACKEND_URL` 和 `VITE_QUANT_PEER_BACKEND`。生产反向代理需单独配置。
3. 在两端分别验证同名用户。首次切换或目标会话失效时需要目标端认证。只有身份、盘面和返回标记一致才会切换。状态栏显示另一盘的运行数、持仓和保护告警。连接失败时应按未知处理。
4. [V86–V97](src/main/resources/db/migration) 新增盘面标记、日志、时点字段、研究表、耗时、确认租约和补写记录。[环境检查](src/main/java/com/example/quant/config/TerminalEnvironment.java) 拒绝混用已绑定的库。无盘面标记的旧凭据或记录需要先独立核实归属，确认后才能声明原有 `quant.terminal.legacy-mode`。该声明不能把一种环境转换成另一种。

---

## 交易路径：从演练到实盘

| 路径 | 控制台入口 | 运行方式 |
| --- | --- | --- |
| **全市场扫描** | 「OKX合约」 | 按既有准入、流动性、量价结构和排名发布候选。扫描型 Agent 由程序决定方向，通过风控和执行复核后，按配置执行 `PAPER`、`MANUAL_CONFIRM` 或 `AUTO`。 |
| **固定合约 Agent** | 「我的 Agent」（[`AgentsPage.tsx`](frontend/src/pages/AgentsPage.tsx)） | 绑定单个 USDT 永续合约（如 `BTC-USDT-SWAP`），使用实时行情，按方向偏好、固定保证金和目标杠杆运行；持仓期间优先管理已有仓位。 |

### 使用步骤

1. **核对系统状态**：登录后打开「系统控制」，核对服务器交易模式、紧急停止状态及旧版全局自动交易开关。服务器交易模式决定 OKX 环境，Agent 运行模式决定单个 Agent 的执行方式。
2. **本地 `PAPER` 演练**：在「我的 Agent」新建固定合约 Agent，配置合约、方向偏好、固定保证金和目标杠杆。选择 `PAPER` 可完整演练决策、持仓和结算，无需向 OKX 提交委托（固定合约支持 `AUTO`，扫描型 Agent 支持 `MANUAL_CONFIRM` 生成待确认订单）。
3. **核对模拟盘权限**。需要实际验证 OKX 模拟撮合时，先在独立的 `DEMO` 实例核对账号、凭据、Agent 权限和保护策略。`AUTO` 可能发出交易所委托。研究模型无需参与授权。
4. **查看轨迹与交互式 K 线**：启动后在「我的 Agent」查看行情连接、实时**运行时间**、当前仓位、小白友好版**决策轨迹**与**开仓记录**（顶部胜率/盈亏/手续费总览、持仓时长、保证金回报率、可视化「止损←开仓→止盈」进度条与白话中文步骤说明），以及交互式 6 周期 K 线图（**`1m / 5m / 15m / 1H / 4H / 24H`**、悬停/触屏十字准星 OHLCV 读数、点击弹出带成交量副图和开仓/止盈/止损参考线的宽屏大图）。手动运行可跳过首次等待，服务端权限与风控检查仍强制生效。
5. **复核决策**。在决策详情对照程序方向、最强反方理由、缺失项和失效条件，在复盘中检查拒绝原因、滑点和时间轴。历史模型配置不会授予交易权限。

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
  - 名义上限为 `当前净值 × 有效杠杆 × 0.90 × 风险倍率`。固定合约发单另按 `单笔风险预算 ÷ 每张预计损失` 向下取整到数量步长。每张损失包含入场至止损距离、往返成本和合约面值。以两项上限及交易所限制中更严格者为准，最小一张或最小下单量超预算时拒绝。杠杆梯度为 `100 → 75 → 50 → 20 → 10 → 5 → 3`。
- **成本模型与止损校验**：
  - 双边成本 `C = 2 × 单边手续费率 + 2 × 单边滑点率`。优先使用账户合约 taker 费率（默认回退 `0.05%`）；单边滑点 BTC 默认 `0.01%`，其他品种默认 `0.05%`。
  - 程序用可成交报价重算止损，核对方向、价格步长、最低风险距离与强平缓冲。首档止盈扣成本后没有正收益时拒绝。止损至估算强平价默认至少留出入场价的 `0.10%`。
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

## 交易与影子研究

| 入口 | 读法 |
| --- | --- |
| `#/radar` 观察候选 | Scout 保留准入结果、量价和流动性异动。扫描覆盖现有准入范围，候选发布数量和逐笔订阅容量另有限制。大额成交只能提示异常，无法确认钱包身份。 |
| `#/decisions` 核对依据 | [Journal](src/main/java/com/example/quant/agent/journal) 关联候选、审批、拒绝、版本、订单意图和回报。Chain Check 按字段显示来源、观测时刻与缺失。Narrative 归并同源转述。Analyst 保存支持证据、最强反方理由、缺失和失效条件。 |
| `#/shadow` 比较模型 | [数学研究](src/main/java/com/example/quant/research/shadow) 对照程序、AI 与多空净期望，展示条件概率、校准、盘口模拟、压力情景、反事实和组合风险。仅研究，观察期未满或数据不足时保留缺口。 |
| `#/performance` 与 `#/replay` | 区分预期与实付成本、真实观测与假设成交。用决策编号关联时间轴，按决策时刻回看可见数据。 |
| `#/latency` 定位延迟 | [性能监控](src/main/java/com/example/quant/latency) 展示当前盘连接、线程队列、保护、研究、超时和拒绝，分阶段统计最近至多 1,024 条样本。分位数不能相加。受理往返包含网络时间，成交时钟未经校准时单列。未知项显示为空，错失数只含能够确认的机会。 |

[基础配置](src/main/resources/application.yml)中，固定合约自动评估 `QUANT_SINGLE_SYMBOL_ENABLED` 和实时行情订阅 `QUANT_REALTIME_WS_ENABLED` 默认均关闭。运行环境可以覆盖默认值。固定合约启用后仍有 2 秒定时兜底。订阅实时行情后，事件可以提前唤醒策略。两项都不授予交易权限。多标的扫描独立调度，保护与回报优先。

- [固定合约调度](src/main/java/com/example/quant/agent/platform/SingleSymbolEventDispatch.java)将待开仓和持仓保护分开。两条队列各自最多容纳 512 个任务，每个账户每条队列最多 32 个。收盘确认、预热、冷却、信号期限、报价偏差和限流继续生效。断流或状态不可信时先恢复核验。
- 额外的[行情预筛](src/main/java/com/example/quant/agent/platform/SingleSymbolProgramDecision.java)只在原冷却结束后评估。行情过度偏离、尚无入场形态等明确未形成信号的结果记为 `MARKET_SCREEN`，不挤掉下一次定时评估。Agent 运行记录与 Journal 保留原因，已启用的方向审计照常执行。正式策略跳过仍按原规则冷却 60 秒。预筛不会解除已有冷却、审计失败或任何风险限制。
- 在[开仓复核](src/main/java/com/example/quant/agent/platform/SingleSymbolEntryRisk.java)中，从首次核算可用余额到最终提交都校验同一账户的状态版本。账户事件或断线导致版本变化时，旧授权失效。只读阶段等待新的行情重新评估，网关报错仍保留原有的 10 秒冷却。报价、账户与订单的最终复核仍可能访问交易所。提交状态不明时先按原客户订单号对账，禁止直接重发。
- 固定合约新增委托在发送前[核对最新可见盘口](src/main/java/com/example/quant/agent/platform/SingleSymbolBookConfirmation.java)。事件和定时兜底都按原价格上限复核新到的报价与成交。市价单看当前可成交侧，挂单看按价格精度取整后的被动报价。若五档变化后无法确认原委托数量，每次尝试最多在进入发送回调前补查一次 50 档，回调内不发起额外网络请求。深度不足或无法核实就作废本轮，不改价、改量或延长有效期。
- 启用原有方向引擎时，[后台准备](src/main/java/com/example/quant/agent/platform/DirectionPreparation.java) 按账户、盘面与绑定版本轮换固定合约和 BTC 的公开数据。有空余限流额度时，每轮至多尝试 4 次预读。只在决策时采用已到达、连续、已收盘且仍有效的 K 线。未命中走原查询，持仓保护不等待预读。监控中分别查看预读、首次采用、按需查询和核验失败次数。
- 设置 `QUANT_REALTIME_WS_ENABLED=true` 后，[扫描初筛](src/main/java/com/example/quant/crypto/filter/OrderBookPrefilter.java) 可用两条额外的公开 `books` 连接，每条为至多 20 个候选预读[深度](src/main/java/com/example/quant/realtime/ws/ScanOrderBook.java)。上限只约束预读，不缩减合约准入范围。候选计划 10 分钟未更新即失效。确认订阅后 10 秒未收到首帧、75 秒无更新或序列断档时，该连接的盘口失效。交易所观测和本机接收都须在 250 毫秒以内。本地深度不足或不可信时走原 REST 检查。同时有 4 个 REST 读取占用工作线程时，剩余候选继续检查新到的本地盘口。等待限流额度时也会复查，未取得额度不会发出请求。初筛结果仍按原候选顺序返回。预读本身不触发订单，最终实时复核仍独立执行。
- 本地 `PAPER` 演练按接收顺序检查逐笔或最新价。止盈、止损先后触及时，以本次持仓最早可核实且处理时仍有效的触价为准。标记价和 K 线极值不代替成交报价。每组待处理报价保留前 2,048 条，另留 128 个位置记录后续极值。溢出会计数，持续过载时无法保证还原全部路径。冷却从处理时间起算。模拟结算不能证明交易所实际成交。
- 本地 `PAPER` 演练耗时标记为 `SIMULATED`。同一账户还有交易所观测时，可切换来源分别查看两组分布。模拟盘和实盘使用各自的后端。演练记录不能确认交易所下单、补齐其成交或改变其滑点。
- [性能监控](frontend/src/pages/research/LatencyPage.tsx)分别列出行情预筛、策略未通过、报价偏离、执行中断、风控拒绝和交易所拒单。只有通过风控、授权已落库且因过期未提交的信号才计为延迟错失。时间轴区分扫描轮次、发现信号、开始评估和创建委托意图。手动委托可能早于当前评估，没有观测到信号的保护操作不计算“信号至提交”耗时。查看交易所受理或成交时，先确认数据来源和时钟状态。
- `quant.research.scout-enabled`、`quant.research.enabled`、`quant.research.shadow-enabled` 默认开启。影子订单流还要求交易所环境和实时 WebSocket 开启。BTC、ETH 优先，其他合约按分钟轮换，总计至多 24 个。按 5 秒窗口更新 OFI、归一化与多档 OFI、CVD 和 Z 分数。缺真实盘口时不得把普通 K 线当作逐事件深度。
- `quant.research.evidence-file` 可指向本盘授权的只读 JSON，结构见 [ResearchInputs](src/main/java/com/example/quant/research/ResearchInputs.java) 中的 `mappings`、`chain`、`news`。文件上限 512 KiB。`quant.research.blockscout-enabled` 与 `quant.research.ai-enabled` 默认关闭。AI 还需通过 `quant.research.ai-grants` 显式匹配 `owner`、`venue`、`profileId`、`model` 和已启用的授权配置。没有外部证据时仅注明缺失。既有下架安全检查仍执行。
- 图表复用 Lightweight Charts 和 ECharts。离线导入支持本地 Binance UM 压缩包、CCXT 公开行情和 OpenBB 宏观序列导出。来源与接收时间需保留，其他交易所数据不能替代 OKX 执行证据。运行 `PYTHONPATH=quant-research python3 -B -m quant_lab ingest --help` 可查看输入约束。

---

## 隔离回放与专项验证

在独立的可销毁工作副本中从仓库根目录执行，使用无交易凭据的干净环境。准备本地缓存的 Maven 依赖、Python 研究依赖、前端依赖、支持 `--experimental-strip-types` 的 Node 22（本次测试使用 22.23.1）和 Playwright Chromium。可通过 `CHROME_PATH` 指向已安装的 Chrome。后端只在临时目录用内存 H2 测试。浏览器测试拦截请求并使用本地构建。无需启动应用服务。

固定合约的预算上限、可用资金和最终风控继续分别核验。完成条件委托、持仓和普通订单检查后，绑定账户路径并发读取盘口、风险档位和标记价。按实际取整张数选档，提交前再次检查信号。开仓读取受剩余信号时限约束，提交后的对账不受该时限截断。时间轴将这组并发读取列为一个阶段。

只有需要测量公网查询时才在下方隔离构建前设置 `export OKX_PUBLIC_QUOTE_PROFILE=1`。[公开查询专项](src/test/java/com/example/quant/agent/platform/PublicQuoteProfile.java) 只对 BTC、ETH 发起无凭据的 OKX 公开请求。默认测试不会执行它。排除预热轮 `-1` 后，`PUBLIC_ONLY` 各列依次是轮次、合约、请求分组、合计纳秒、盘口纳秒、标记价纳秒、档位纳秒、标记价与盘口时间戳之差（毫秒）。这些读数不含订单提交。

还可在下方构建前单独设置 `export OKX_PUBLIC_FEED_PROFILE=--public-only`，用[公开订阅](scripts/research/PublicFeedProfile.java)观察 BTC、ETH 约 185 秒，输出原始时间差、时钟采样和本地耗时。改用 `--public-scan` 会观察 40 个高成交额样本约 125 秒，然后将本地盘口可用状态交给[离线初筛对照](scripts/research/PrefilterArrivalProfile.java)。整轮扫描结束时才可使用该轮观测。回放采用固定模拟报价，缺失时为每次 REST 模拟 180 毫秒等待。40 个样本仅用于压力测试。两个选项默认均关闭，只访问无需凭据的公开接口。

如需额外运行两个本地模拟专项，在执行下列命令前设置 `export OKX_LOCAL_PROFILES=1`。第一个用两个独立 JVM 竞争一次性授权，临时 H2 只监听回环地址。第二个在模拟盘口上对照 40 个候选的初筛结果与耗时。两者都不访问交易所，也无法验证生产 MySQL 锁或真实网络。

```bash
PYTHONPATH=quant-research python3 -B -m unittest discover -s quant-research -v
(
  set -eu -o pipefail
  repo="$PWD"
  work=$(mktemp -d)
  tar --exclude='.env*' --exclude='*.pem' --exclude='*.key' -cf - pom.xml src | tar -xf - -C "$work"
  cd "$work"
  db='jdbc:h2:mem:quant_test;MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1'
  env -i HOME="$HOME" PATH="$PATH" LANG=C.UTF-8 TZ=Asia/Tokyo \
    SPRING_DATASOURCE_URL="$db" MYSQL_URL="$db" SPRING_DATASOURCE_DRIVER_CLASS_NAME=org.h2.Driver \
    JAVA_TOOL_OPTIONS='-Dhttp.proxyHost=127.0.0.1 -Dhttp.proxyPort=1 -Dhttps.proxyHost=127.0.0.1 -Dhttps.proxyPort=1 -Dhttp.nonProxyHosts=localhost|127.*|[::1]' \
    mvn -B -ntp -o package
  if [[ "${OKX_LOCAL_PROFILES:-0}" == 1 || "${OKX_PUBLIC_QUOTE_PROFILE:-0}" == 1 || -n "${OKX_PUBLIC_FEED_PROFILE:-}" ]]; then
    classpath=$(python3 -B - <<'PY'
from pathlib import Path
import xml.etree.ElementTree as ET
xml = ET.parse(next(Path("target/surefire-reports").glob("TEST-*.xml")))
print(xml.find(".//property[@name='java.class.path']").get("value"))
PY
)
    local_java=(env -i HOME="$work" PATH="$PATH" LANG=C.UTF-8 java -Xmx512m
      -Djava.io.tmpdir="$work" -Duser.home="$work" -cp "$work:$classpath")
    if [[ "${OKX_LOCAL_PROFILES:-0}" == 1 ]]; then
      "${local_java[@]}" -Dh2.bindAddress=127.0.0.1 com.example.quant.agent.journal.JournalProcessProfile
      "${local_java[@]}" -Djdk.attach.allowAttachSelf=true com.example.quant.realtime.ws.ScanDepthIntegrationTest
    fi
    if [[ "${OKX_PUBLIC_QUOTE_PROFILE:-0}" == 1 ]]; then
      "${local_java[@]}" com.example.quant.agent.platform.PublicQuoteProfile --public-only
    fi
    if [[ -n "${OKX_PUBLIC_FEED_PROFILE:-}" ]]; then
      env -i HOME="$work" PATH="$PATH" LANG=C.UTF-8 javac -proc:none -cp "$classpath" -d "$work" \
        "$repo"/scripts/research/{PublicFeedProfile,PrefilterArrivalProfile}.java
      echo "$work/feed.log"
      "${local_java[@]}" com.example.quant.realtime.ws.PublicFeedProfile "$OKX_PUBLIC_FEED_PROFILE" > feed.log
      if [[ "$OKX_PUBLIC_FEED_PROFILE" == --public-scan ]]; then
        "${local_java[@]}" com.example.quant.agent.market.PrefilterArrivalProfile feed.log
      fi
    fi
  fi
)
(cd frontend && npm test && npm run build && npm run test:browser)
```

没有冻结历史归档时也可以跑本地模拟。Linux 基准在 `/usr/bin:/bin` 查找 JDK 和 Maven，结果目录名必须是新的。

```bash
export PYTHONPATH=quant-research
mkdir -p .data/quant-lab
python3 -B -m quant_v21 current local-sample --profiles load transport windows permits quota books unknown stall
```

完整重算依赖这次冻结的本地资料，普通克隆不含这些文件。需具备 `.data/quant-lab/` 下的 `20261222-v1`、`20261222-v1-baseline`（含 `baseline.json` 和 `java-baseline.zip`）、`20261222-v2-input`、`20261222-v2` 及匹配的历史账本与 `.data/fund-scout/` 行情归档。可把前两版报告的绝对路径分别传给浏览器测试的 `QUANT_TEST_LAB_REPORT` 和 `QUANT_TEST_SHADOW_REPORT`。

```bash
export PYTHONPATH=quant-research OPENBLAS_NUM_THREADS=1
python3 -B -m quant_lab verify .data/quant-lab/20261222-v1
python3 -B -m quant_v2 verify .data/quant-lab/20261222-v2-input
python3 -B -m quant_v2.compare export .data/quant-lab/shadow-check
python3 -B -m quant_v2.compare verify .data/quant-lab/shadow-check
python3 -B -m quant_v21 baseline before
python3 -B -m quant_v21 current after --profiles load history transport windows permits quota books unknown stall soak
python3 -B -m quant_v21 compare before after paired-report
python3 -B -m quant_v21 verify paired-report
```

**短窗口能否赶上提交**。[交叉试验](scripts/research/measure_entry_windows.py)用同一份冻结代码和当前源码，分别在独立 JVM 中运行[固定合约策略](scripts/research/TimedEntryWindow.java)。只需要冻结的 V1 Java 清单和归档、仓库内的测试数据及已缓存的离线构建依赖。给每次运行选一个新目录名。复验会核对源码、测试驱动、原始样本和报告。

```bash
export PYTHONPATH=quant-research
python3 -B -m unittest discover -s scripts/research -p test_measure_entry_windows.py -v
python3 -B scripts/research/measure_entry_windows.py run timed-windows
python3 -B scripts/research/measure_entry_windows.py verify timed-windows
```

模拟 ETH 合约窗口持续 100、250、500、1,000、2,000 或 5,000 毫秒，交叉 5 个轮询起点和每次请求 10、25、50 或 100 毫秒的等待。资格用实际策略校验，每次只允许一个尝试。窗口结束时让盘口移出原价格范围，不重复触发。记录见 `.data/quant-lab/timed-windows/`。

- 先看 `evaluatedInTime`，再看 `IN_TIME`。在窗口内开始评估、风控批准、在窗口内实际模拟提交是三个不同结果。撤回后提交列为 `AFTER_WITHDRAWAL`，当前版只要出现一次就会让校验失败。
- 此次本地每版 120 个样本，准时模拟提交从 38 增至 70。最快一组每次等待 10 毫秒，100 毫秒的窗口仍未赶上。固定合约一次正常路径的 18 项外部等待可重叠为 11 轮。每轮 50 毫秒时，仅外部等待就超过 500 毫秒。真实网络、交易所受理、排队及成交均未验证。

[影子对照](quant-research/quant_v2/compare.py) 分别编译冻结版和当前版的组合计算，逐字节复核两者的全部预测与完整报告。[冻结源码](quant-research/quant_v2/reference/ShadowPortfolio.java.txt) 只用于离线复验。当前算法仅统计不重叠的 30 分钟 BTC、ETH 配对样本。没有同一时点的配对时，相关性标为未知。两套源码清单分别见 `compare.json` 的 `isolatedResearchRun` 和 `javaSourceComparison.currentResearchRun`。

复验 [OKX 公开历史数据](https://www.okx.com/docs-v5/en/#public-data-rest-api-get-historical-market-data) 时，将[输入清单](quant-research/quant_v21/archive_depth.py)中 15 个 BTC、ETH 永续合约日压缩包原样放在 `.data/quant-lab/20261222-public-depth/`。提取器校验文件指纹，按 400 档盘口的 UTC 和逐笔成交的 UTC+8 分别划分交易日。下面的命令还需上文的冻结 Java 基线与 2026 年 1 月分钟线归档。

```bash
export PYTHONPATH=quant-research
python3 -B -m quant_v21.depth extract 20261222-public-depth depth-input
python3 -B -m quant_v21.depth run depth-input depth-replay
python3 -B -m quant_v21.depth verify depth-input depth-replay
```

[盘口回放](quant-research/quant_v21/depth.py)按文件顺序重建 11 段历史，核验滚动特征与固定时点决策。在每段的 5 秒窗口内，用理想的 2 秒定时点对照逐帧结果，连续同方向获准的观察归为一段。每次观察重置模拟账户，多帧通过不等于多笔订单。归档缺实时接收时钟和序号，标记价以最新成交价代替。排队位置、交易所受理、成交与实际滑点均未验证。

[扩展采样](quant-research/quant_v21/survey.py)覆盖全部 11 段各 15 分钟的历史。每个非空的 100 毫秒区间取首个真实盘口，另取每 2 秒的理想定时点。每次评估重置模拟时钟和账户，只用当时可见的盘口、成交与已收盘 K 线。未取得首帧、缺成交和成交过期均单列。连续获准的采样点只能说明观察到的区间，不能据此推断两点间的价格变化、百毫秒内漏检数或实际成交数。

```bash
export PYTHONPATH=quant-research
python3 -B -m quant_v21.survey prepare depth-input depth-calendar
python3 -B -m quant_v21.survey verify-input depth-input depth-calendar
python3 -B -m quant_v21.survey run depth-calendar depth-survey
python3 -B -m quant_v21.survey verify depth-calendar depth-survey
python3 -B -m quant_v21.focus run depth-input depth-calendar depth-survey depth-focus
python3 -B -m quant_v21.focus verify depth-input depth-calendar depth-survey depth-focus
```

[逐帧复核](quant-research/quant_v21/focus.py)回看所有仅事件采样命中的区间，覆盖前后两个定时点及其间每次归档盘口更新。`depth-focus/report.json` 提供三套独立证据。

1. `localMs` 每个时点重置账户，对比同一输入的方向、风控、仓位、止盈止损与本地耗时。
2. `continuous` 在相邻定时点之间保留同一 Agent 状态和冷却，分别设为左端、左端至首个合格事件的中点、首个合格事件、右端到期。模拟时钟逐帧推进，确认较早的不合格行情不会挡住原定时机会。
3. `paced` 按原归档间隔投放行情，用单调时钟记录实际抵达、模拟提交与初次保护。等待两版各完成 5 次保护核对后再比较分批止盈状态。

后两组在首笔模拟提交或右侧定时点结束开仓测试。四种初始状态不能相加当作四笔独立交易。样本按事后结果选择，不含仅由成交触发的决策、真实网络或 Maker 排队成交，不可推算全市场捕获率。

[对照工具](quant-research/quant_v21) 将原始样本、摘要与校验值保存在 `.data/quant-lab/`。两边复用同一测试驱动，`soak` 持续 1,805 秒。固定时点对照和额外短暂窗口分开统计。`paired-report/report.json` 中的 V1、V2 分别表示冻结执行器、当前执行器。历史分钟线配合模拟盘口不能证明真实订单流、交易所受理耗时、实际成交或跨实例 MySQL 锁行为。不要把模拟结果作为实盘授权。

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
