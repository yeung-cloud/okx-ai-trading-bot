# Quant Assistant — AI Trading Bot for OKX Perpetual Futures

[English](README.md) | [简体中文](README.zh-CN.md)

**Quant Assistant** is a self-hosted **AI trading bot** and multi-user dashboard for **OKX USDT perpetual futures**. Scan the market or assign an LLM trading agent to a single contract. Inspect the reasoning, risk checks and fills behind each trade.

[Start with paper trading](#quick-start) to practice the full cycle from entry to settlement. For historical research, use the [Python workbench](quant-research/README.md) for offline backtesting of BTC and ETH strategies.

[![Java](https://img.shields.io/badge/Java-17-ED8B00?logo=openjdk&logoColor=white)](pom.xml)
[![Spring Boot](https://img.shields.io/badge/Spring%20Boot-3.2.5-6DB33F?logo=springboot&logoColor=white)](pom.xml)
[![React](https://img.shields.io/badge/React-18%20%2B%20TypeScript-61DAFB?logo=react&logoColor=black)](frontend/package.json)
[![Python](https://img.shields.io/badge/Python-3%20PIT%20Research-3776AB?logo=python&logoColor=white)](quant-research/README.md)
[![Docker](https://img.shields.io/badge/Docker-Compose%20v2-2496ED?logo=docker&logoColor=white)](docker-compose.yml)
[![Observability](https://img.shields.io/badge/Observability-Prometheus%20%2B%20Grafana-E6522C?logo=prometheus&logoColor=white)](docker-compose.observability.yml)

---

## Table of Contents

- [Core Capabilities](#core-capabilities)
- [System Architecture](#system-architecture)
- [Repository Layout](#repository-layout)
- [Quick Start](#quick-start)
  - [Docker Compose (Recommended Local Setup)](#docker-compose-recommended-local-setup)
  - [Enable Fixed-Symbol AI Agents in Docker Compose](#enable-fixed-symbol-ai-agents-in-docker-compose)
  - [Command-Line Startup (Linux / macOS / Windows)](#command-line-startup-linux--macos--windows)
  - [Server Deployment & Upgrades](#server-deployment--upgrades)
  - [Trading Modes](#trading-modes)
- [Trading Workflows: From Rehearsal to Execution](#trading-workflows-from-rehearsal-to-execution)
- [Engine Mechanics & Exact Specifications](#engine-mechanics--exact-specifications)
- [Point-in-Time (PIT) Anti-Lookahead & Offline Research](#point-in-time-pit-anti-lookahead--offline-research)
- [Observability & Settled P&L Accounting](#observability--settled-pl-accounting)
- [Documentation Index](#documentation-index)
- [Security & Risk Disclaimer](#security--risk-disclaimer)

---

## Core Capabilities

| Domain | Highlights |
| --- | --- |
| **Dual Trading Workflows** | **Market-Wide V2 Scanner** screens active OKX USDT perpetuals by liquidity, microstructure, and 7-factor V2 ranking; **Fixed-Symbol AI Agents** bind a dedicated contract (e.g., `BTC-USDT-SWAP`) with real-time WebSocket feeds and position-first lifecycle management. |
| **Price-Action LLM Agents & Failover** | Default-on **Price-Action AI Auto-Trading** (`QUANT_AI_AGENT_PRICE_ACTION_MODE=true`) feeds closed multi-timeframe candles (`1D / 4H / 1H / 15m`), swing S/R levels, BTC context, and close reflections to personal LLM profiles. Supports **Follow AI / Reverse AI**, automatic **Multi-LLM Failover** (HTTP 429/401/403/5xx/timeout), and rule-engine fallback. |
| **Risk & 3-Tier Exit Orchestration** | Automatic isolated leverage step-down (`100 → 75 → 50 → 20 → 10 → 5 → 3`) keeping liquidation outside the stop; ATR volatility-floored structural stops; post-only **TP1 (`+1.5R`) / TP2 (`+2.5R`) / mark-triggered TP3 (`+4.0R`)** ladder with net-cost break-even advancement, ratchet-only trailing lock, consecutive-loss sizing throttle, external-close detection, and **Kill Switch**. |
| **Point-in-time (PIT) checks** | Filter closed candles, news and trade reviews by what was available at decision time. [See test coverage](#point-in-time-pit-anti-lookahead--offline-research). |
| **Multi-User Console & Visibility** | Encrypted per-user OKX credentials (`QUANT_CREDENTIAL_MASTER_KEY`), `PAPER` / `MANUAL_CONFIRM` / `AUTO` execution modes, interactive 6-timeframe K-line chart (`1m / 5m / 15m / 1H / 4H / 24H`), plain-language **Decision Traces**, Beijing-time settled P&L ledger, and optional **Prometheus + Grafana** monitoring. |

---

## System Architecture

```mermaid
flowchart LR
    User["Trader / Multi-User Browser"] --> UI["React + TypeScript Console<br/>(frontend/)"]
    UI --> API["Spring Boot Trading Core<br/>(Java 17 · src/)"]

    subgraph Core["Trading & Risk Engine"]
        API --> Scanner["V2 Market Scanner<br/>(Liquidity + 7-Factor Rank)"]
        API --> Agent["Fixed-Symbol AI Agents<br/>(Price-Action + Multi-LLM Failover)"]
        Scanner --> Risk["Risk, Leverage Step-Down<br/>& 3-Tier Exit Engine"]
        Agent --> Risk
    end

    Agent --> LLM["Personal LLM APIs<br/>(Primary + Backup Failover)"]
    Risk --> OKX["OKX V5 REST & WebSocket<br/>(DISABLED / DEMO / LIVE)"]
    API --> DB["MySQL + Flyway Migrations"]
    API --> Obs["Prometheus / Grafana<br/>(observability/)"]

    subgraph Research["Isolated Offline Research (No Order Execution)"]
        QR["Python PIT Research Workbench<br/>(quant-research/)"] --> OKXPub["OKX Public Historical Data"]
    end
```

---

## Repository Layout

| Path | Description |
| --- | --- |
| [`src/`](src) | Java 17 / Spring Boot 3.2.5 backend: OKX V5 integration, V2 market scanner, fixed-symbol AI agents, multi-LLM failover, risk/exit orchestration, Flyway migrations, and PIT guards. |
| [`frontend/`](frontend) | React 18 + TypeScript + Vite 6 + Tailwind CSS v4 + MUI/Radix admin console: OKX Contracts board, My Agents, 6-timeframe interactive K-line chart, decision traces, open positions/orders, and P&L calendar. |
| [`quant-research/`](quant-research/README.md) | Offline Python BTC/ETH fund research workbench with Point-in-Time (`pit`) replay views, walk-forward backtesting, attribution/audit scripts, and canary lookahead poisoning tests. **No trading keys or execution paths.** |
| [`akshare-service/`](akshare-service) | Auxiliary market-data helper service for local development setups. |
| [`observability/`](observability/prometheus/prometheus.yml) | Prometheus scrape configuration paired with [`docker-compose.observability.yml`](docker-compose.observability.yml) for Prometheus & Grafana dashboards. |
| [`scripts/`](scripts) | Container image build/push helpers and read-only research/audit export scripts (e.g., [`export_exit_cost_report.py`](scripts/research/export_exit_cost_report.py)). |
| [`docs/`](docs) | Deep technical design documents, PIT anti-lookahead specs, exit architecture, and evaluation runbooks. |

---

## Quick Start

### Docker Compose (Recommended Local Setup)

Requires **Docker Engine** and **Docker Compose v2**.

1. Create `.env` from [`.env.example`](.env.example) and generate a 32-byte Base64 credential encryption master key (existing `.env` files are preserved; if your database already stores encrypted credentials, keep using its original master key):

```bash
test -e .env || cp .env.example .env
openssl rand -base64 32
```

2. Edit `.env` and replace the placeholder values. **Keep `TRADING_MODE=DISABLED` for the initial startup:**

| Variable | Local Value / Purpose |
| --- | --- |
| `OKX_APP_IMAGE` | `okx-quant:local` |
| `TRADING_MODE` | `DISABLED` |
| `QUANT_AGENT_AUTO_TRADE_ENABLED` | `false` |
| `APP_BIND_ADDRESS` | `127.0.0.1` |
| `APP_PORT` | Defaults to `8080` |
| `MYSQL_PASSWORD`, `MYSQL_ROOT_PASSWORD` | Distinct passwords for the app and MySQL root |
| `QUANT_AUTH_USERNAME`, `QUANT_AUTH_PASSWORD` | Initial console administrator credentials |
| `QUANT_CREDENTIAL_MASTER_KEY` | Generated Base64 key (back up together with your database) |

3. Build and start the stack:

```bash
docker build --target web-runtime -t okx-quant:local .
docker compose --env-file .env config --quiet
docker compose --env-file .env up -d --wait
docker compose --env-file .env ps
```

4. Open `http://127.0.0.1:8080/`, sign in with your initial administrator account, and verify **System Controls** reports `DISABLED`. MySQL persists data in the `mysql-data` named volume, and Flyway runs schema migrations on startup. For LAN access, set `APP_BIND_ADDRESS` to your host's LAN IP and review firewall rules.

### Enable Fixed-Symbol AI Agents in Docker Compose

Base application settings disable fixed-symbol background scheduling and real-time WebSocket streams by default ([`application.yml`](src/main/resources/application.yml)). Create `compose.single-symbol.yml` in the repository root:

```yaml
services:
  app:
    environment:
      QUANT_SINGLE_SYMBOL_ENABLED: "true"
      QUANT_REALTIME_WS_ENABLED: "true"
```

Start with both compose files. Keep `TRADING_MODE=DISABLED` in `.env` for local `PAPER` rehearsals, or set `TRADING_MODE=DEMO`, recreate the container, and bind OKX demo credentials in the console:

```bash
docker compose --env-file .env -f docker-compose.yml -f compose.single-symbol.yml up -d --wait
```

### Command-Line Startup (Linux / macOS / Windows)

Requires **JDK 17**, **Maven**, **Node.js 20 + npm**, and a reachable **MySQL** instance. Export `MYSQL_HOST`, `MYSQL_PORT`, `MYSQL_DATABASE`, `MYSQL_USERNAME`, `MYSQL_PASSWORD`, `QUANT_AUTH_USERNAME`, `QUANT_AUTH_PASSWORD`, and `QUANT_CREDENTIAL_MASTER_KEY` before starting (see [`.env.example`](.env.example)). To enable fixed-symbol Agents when running directly, also set `QUANT_SINGLE_SYMBOL_ENABLED=true` and `QUANT_REALTIME_WS_ENABLED=true`.

<details>
<summary><strong>Linux / macOS startup command</strong> (serves at <code>http://127.0.0.1:8080/</code>)</summary>

```bash
npm --prefix frontend ci && npm --prefix frontend run build && \
  TRADING_MODE=DISABLED QUANT_AGENT_AUTO_TRADE_ENABLED=false \
  SPRING_WEB_RESOURCES_STATIC_LOCATIONS=file:./frontend/dist/ ./start.sh
```

</details>

<details>
<summary><strong>Windows PowerShell startup command</strong> (requires Python; serves at <code>http://127.0.0.1:5173/</code>)</summary>

```powershell
$env:TRADING_MODE = 'DISABLED'
$env:QUANT_AGENT_AUTO_TRADE_ENABLED = 'false'
.\start-dev.cmd -SkipDocker
```

</details>

### Server Deployment & Upgrades

Build and push the image on your build machine (`./scripts/build-image.sh --push <registry/image:tag>`), copy [`docker-compose.yml`](docker-compose.yml) and [`deploy.sh`](deploy.sh) to the target host, prepare a server-specific `.env` pointing `OKX_APP_IMAGE` to the published tag, and deploy:

```bash
./deploy.sh --check
./deploy.sh
docker compose --env-file .env logs --tail=100 app
```

For upgrades, update `OKX_APP_IMAGE` and re-run the same steps. Back up MySQL before upgrading and preserve the database volume (`docker compose down -v` **deletes** the `mysql-data` volume). Verify Flyway schema compatibility before rolling back to an older image.

### Trading Modes

| Mode | Purpose |
| --- | --- |
| `DISABLED` | Monitor markets, run local `PAPER` rehearsals, and review traces with exchange order placement and closing disabled. |
| `DEMO` | Connect OKX demo credentials to validate end-to-end exchange execution, protection orders, and reconciliation. |
| `LIVE` | Trade with real OKX accounts. Deploying via [`deploy.sh`](deploy.sh) explicitly requires `LIVE_DEPLOY_CONFIRM=I_UNDERSTAND_LIVE_TRADING`. |

---

## Trading Workflows: From Rehearsal to Execution

| Workflow | Console Entry | How It Works |
| --- | --- | --- |
| **Market-Wide Scan** | **OKX Contracts** | Shared V2 scan filters active USDT perpetuals by liquidity, market structure, and eligibility. Scan-based Agents consume published candidates, run LLM + risk/execution checks, and execute in `PAPER`, `MANUAL_CONFIRM`, or `AUTO` mode. |
| **Fixed-Symbol Agent** | **My Agents** ([`AgentsPage.tsx`](frontend/src/pages/AgentsPage.tsx)) | Binds a single USDT perpetual (e.g., `BTC-USDT-SWAP`) with real-time WebSocket data, direction preference, fixed margin, and target leverage. Always prioritizes managing an open position before seeking a new entry. |

### Step-by-Step Workflow

1. **Verify Runtime Controls**: Sign in and check **System Controls** for server trading mode, emergency-stop state, and legacy global auto-trade switch. Server mode selects the OKX environment; Agent mode selects per-Agent execution behavior.
2. **Rehearse in `PAPER` Mode**: In **My Agents**, create a fixed-symbol Agent with instrument, direction, fixed margin, and leverage. Choose `PAPER` to rehearse full decision, position, and settlement lifecycles locally without submitting exchange orders (`AUTO` is available for fixed-symbol Agents; `MANUAL_CONFIRM` queues orders for scan-based Agents).
3. **Connect OKX Demo & LLM Profiles**: To submit OKX demo orders, start the server in `DEMO`, bind OKX demo credentials under **Account Linking**, configure personal model profiles under **LLM API**, and select `AUTO`. Fixed-symbol Agents can fall back to rule-based indicators when no model is configured or all models fail.
4. **Inspect Live Telemetry & Interactive Charts**: In **My Agents**, monitor WebSocket connectivity, live **uptime**, open exposure, plain-language **Decision Traces** and **Trade Records** (win rate, P&L, fees, hold duration, margin ROI, visual `SL ← Entry → TP` progress bar), and the interactive 6-timeframe K-line chart (**`1m / 5m / 15m / 1H / 4H / 24H`**, crosshair OHLCV readout, click-to-zoom wide modal with volume sub-chart and entry/TP/SL lines). Manual runs skip the initial wait while preserving all server-side permission and risk gates.
5. **Price-Action AI & Follow/Reverse Direction**: With `QUANT_AI_AGENT_PRICE_ACTION_MODE=true` (default), fixed-symbol Agents feed closed `1D / 4H / 1H / 15m` candles, key S/R levels, BTC context, recent reviews, and auto-close reflections to the LLM using a 4-step trader framework (1D/4H macro trend priority + range anti-fakeout discipline) to output an explicit `LONG` or `SHORT` direction without legacy EMA score overrides. On HTTP 429, 401/403, timeout, or 5xx, the engine fails over across configured backup LLM profiles before falling back to rules. Each fixed-symbol Agent can independently toggle **Follow AI** (default) or **Reverse AI** (mirrors direction and stop/target risk distance; conflicts with direction limits skip the signal; rule-based fallbacks keep original direction).

---

## Engine Mechanics & Exact Specifications

The sections below summarize core execution guarantees and preserve exact formulas, weights, and operational rules inside collapsible references.

<details>
<summary><strong>V2 Market Scanner: Eligibility Filters, Ranking Weights & Liquidity Score</strong></summary>

- **Candidate Pool & Display**: **OKX Contracts** displays the latest published scan cards (default limit: `20`). The V2 scanner filters active USDT crypto perpetuals requiring:
  - Valid market cap `>= $20M`
  - 24h price range `<= 40%`
  - Live bid-ask spread `<= 0.08%`
  - Near-midpoint order-book depth `>= 5,000 USDT` on both bid and ask sides
- **Analysis Budget & Publication Priority**:
  - Base config publishes up to `20` candidates and allocates `3×` (`60`) deep-analysis slots per round (override via `QUANT_AGENT_DEEP_ANALYSIS_LIMIT`). Existing pending entry intents refresh first; remaining slots mix 24h turnover leaders and rotating coverage.
  - Publication tiers in order: existing entry intents → trade-ready → waiting for trigger → observation-only. Within each tier, ranking uses `95% × V2 Ranking Score + 5% × Raw Liquidity Score`. Fewer than 20 cards may be published if fewer qualify. Agents still enforce their own entry checks.
- **V2 Ranking Score Weights**: Capital Flow `25`, Derivatives `20`, Relative Strength `15`, Market Structure `15`, Volume Quality `10`, Breakout `10`, News `5`. Missing applicable data lowers the score; all-time-high breakout applies only to non-bearish candidates.
- **Raw Liquidity Score (`0–100`)**: 24h turnover `40%` + spread-and-depth composite `30%` + order-book depth `30%`. Contributes `25%` to the card composite score.

</details>

<details>
<summary><strong>Budget, Dynamic Leverage Step-Down, 3-Tier Exit Ladder & Net Break-Even Formula</strong></summary>

- **Budget & Exchange Sizing**:
  - Fixed margin caps each entry. Next budget = `min(initialMargin, remainingEquity)` where `remainingEquity = initialMargin + cumulativeRealizedPnL`. Exhausting budget automatically pauses the Agent.
  - OKX entries take `min(agentBudget, exchangeAvailableUSDT)` with a fee buffer, constrained by contract value, min/lot size, market-order cap, effective leverage, and side-specific exchange limits.
  - New OKX demo/live fixed-symbol entries freeze exit parameters (precedence: Agent override → instrument config → system default). Pre-entry checks verify quotes, balance, executable depth, isolated liquidation estimate, and maintenance margin tiers.
  - The legacy per-trade max loss ratio (`maxSingleLossPct`) has been removed (`V82` migration). Maximum notional is sized directly as `currentEquity × effectiveLeverage × 0.90 × riskMultiplier`, with leverage automatically stepped down along `100 → 75 → 50 → 20 → 10 → 5 → 3` so estimated isolated liquidation stays safely outside the stop.
- **Cost Model & Structural Stop Validation**:
  - Round-trip cost: `C = 2 × one-way fee rate + 2 × one-way slippage rate`. Uses the account's contract taker fee (default fallback `0.05%`); default one-way slippage is `0.01%` for BTC and `0.05%` for other instruments.
  - In price-action mode, AI structural stop distances validate within `1.5%–4.5%` (targets `2.2%–10.0%`, R:R `1.40–4.0`), floored by adaptive volatility `clamp(2.5 × 15m ATR, 1.5%, 4.5%)`. First target must remain net-profitable after cost, and stop-to-liquidation clearance defaults to at least `0.10%` of entry price.
- **3-Tier Exit Ladder, Trailing Lock & Cooldowns**:
  - `1R` = distance between actual average fill `E` and initial stop.
  - Default ladder: **TP1 `+1.5R` closes `30%`** (post-only; advances stop to whole-trade net break-even), **TP2 `+2.5R` closes `35%`** (post-only; locks stop to at least `+1.0R`), **TP3 `+4.0R` closes remaining `35%`** (mark-triggered market exit), alongside a mark-triggered stop covering full residual exposure.
  - Strong yellow-light alerts while in net profit switch to ratchet-only trailing stop (~`0.20%` behind live price, `>= 0.15%` breathing buffer) instead of immediate market liquidation.
  - Cooldowns: `10 min` after normal TP or single SL; `0.5×` sizing starting after 2 consecutive losses; `60 min` cooldown after 3 consecutive losses.
  - Mark-feed gap recovery: completed 1-minute bars strictly after entry can establish touches; within the entry minute, only time-stamped post-fill observations or confirmed executions count.
- **Whole-Trade Break-Even Formula & Fallback Handling**:
  - Favorable price move ratio: `g = C − realizedNetUSDT / (initialNotionalUSDT × remainingFraction)`. Long break-even stop = `E × (1 + g)`; short = `E × (1 − g)`. Net proceeds incorporate actual fills, allocated entry fees, and signed exit fees/rebates.
  - Small positions skip early TP tiers below minimum lot size. If both early tiers cannot split, single TP defaults to `single_tp_level = 3` with full-position stop while mark thresholds still advance stop stages.
  - Post-only rejections retry up to `2` times within `0.05%` of target, then log an alert and fall back to a mark-triggered market exit at the original target (or immediate reduce-only market exit if price already crossed).
- **Reconciliation, External Closes & Emergency Stop**:
  - **Current Orders** separates maker limit orders (ordinary) and stops/final TP (conditional) by trade ID and tier. **My Agents → Trade Records → Tiered Fills & Costs** compares actual vs. theoretical net P&L (theoretical left blank when attribution is missing). Pre-existing positions/pending entries keep their original policy; `PAPER` keeps local exit rules.
  - Pre-migration read-only CSV export ([`export_exit_cost_report.py`](scripts/research/export_exit_cost_report.py)):
    ```bash
    python3 scripts/research/export_exit_cost_report.py --login-path=quant-readonly --database=okx_quant > filtered-agents.csv
    ```
  - Manual closes in **Open Positions** or direct closes in OKX App/Web trigger exchange fill and zero-position reconciliation. Agents only auto-open the next trade when their own protective exits account for 100% of closed size; external or unattributed closes automatically pause the Agent. Archiving preserves pending settlement reconciliation when deleting an Agent.
  - Pausing an Agent or enabling **System Controls → Emergency Stop** blocks new entries while continuing to track submitted orders and manage existing position protection.

</details>

---

## Point-in-Time (PIT) Anti-Lookahead & Offline Research

A news article published before a decision can still introduce lookahead bias if the system received it later. Quant Assistant uses the decision time as a cutoff when selecting data for replay and backtesting.

- **Historical Replay & Closed Bars**: A 1-minute bar starting at `12:00` is never finalized before `12:01` (or later if actual receipt time is later). The Python research ledger filters open-entry volume strictly using the *previous* closed execution bar.
- **Live P5 Close Guard**: Close-based rules only accept confirmed closed bars; rejected or out-of-order timestamps do not trigger evaluation (WebSocket parsing and intraday display caches remain intact).
- **News & Reflection Visibility**: Sentiment scores and summaries only consume news whose publish, fetch, and classification timestamps are strictly earlier than the decision timestamp. Advisors read news, closed trades, and reflection memories at the same decision cutoff without backfilling first-seen timestamps.
- **Lookahead tests** change future candles, late news or subsequent P&L and check whether earlier decisions change. Control cases deliberately use future data to verify that the tests detect leakage.

**Test coverage.** The Python checks cover the main ledger in the first walk-forward fold. Java tests exercise selected components with fixed responses. Coverage excludes other folds, some strategy variants, historical data revisions, full model request replay and end-to-end live trading.

See [`docs/PIT_ANTI_LOOKAHEAD.md`](docs/PIT_ANTI_LOOKAHEAD.md) for PIT contracts and verification commands, and [`quant-research/README.md`](quant-research/README.md) to run the offline BTC/ETH research suite (`python3 -B -m unittest discover -s quant-research -v`).

---

## Observability & Settled P&L Accounting

- **Settled P&L Ledger**: The **Overview** dashboard reports today's and cumulative settled net P&L per user in **Beijing Time (UTC+8)**, with a monthly daily-breakdown calendar under **Total P&L**. Fixed-symbol totals include settled exchange trades (excluding local `PAPER` trades); scan-based trades enter settled totals once entry/exit fills, fees, and funding reconcile, while unsettled closed trades display a separate pending-reconciliation count.
- **Metrics & Dashboards**: Inspect blocked entries and market connectivity via Decision Traces, logs, and platform status. Launch optional standalone monitoring using [`docker-compose.observability.yml`](docker-compose.observability.yml) and [`observability/prometheus/prometheus.yml`](observability/prometheus/prometheus.yml) (default scrape target: host port `8080`). Set `GRAFANA_ADMIN_PASSWORD` and restrict monitoring port access before first startup.

---

## Documentation Index

| Document | Topic |
| --- | --- |
| [`docs/PIT_ANTI_LOOKAHEAD.md`](docs/PIT_ANTI_LOOKAHEAD.md) | Point-in-Time interfaces, live changes, canary poisoning tests, and limitations |
| [`docs/CURRENT_EXIT_ARCHITECTURE.md`](docs/CURRENT_EXIT_ARCHITECTURE.md) | Exit orchestration, order states, and protection lifecycle |
| [`docs/PROFIT_PROTECTION_DESIGN.md`](docs/PROFIT_PROTECTION_DESIGN.md) | 3-tier TP ladder, net break-even, and trailing profit protection design |
| [`docs/HISTORICAL_EVALUATION_RUNBOOK.md`](docs/HISTORICAL_EVALUATION_RUNBOOK.md) | Historical replay and evaluation runbook |
| [`docs/TELEGRAM_NOTIFICATION_GUIDE.md`](docs/TELEGRAM_NOTIFICATION_GUIDE.md) | Optional Telegram alert setup |
| [`quant-research/README.md`](quant-research/README.md) | Offline BTC/ETH fund research workbench, audit, and PIT tests |

---

## Security & Risk Disclaimer

- **Credential Hygiene**: Never commit `.env`, API keys, passphrases, or `QUANT_CREDENTIAL_MASTER_KEY`. Store production secrets in your deployment environment or a secret manager, and keep encrypted database backups paired with their original master key.
- **Safe Rollout**: Always validate configuration in `DISABLED` (`PAPER`) and `DEMO` modes before enabling `LIVE` trading.
- **Trading Risk**: Cryptocurrency perpetual futures involve high leverage and substantial risk of capital loss. This software is provided for quantitative research and automated trading workflow management; you are solely responsible for API permissions, risk parameters, and live trading outcomes.
