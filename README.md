# Quant Assistant — Trading and Research for OKX Perpetual Futures

[English](README.md) | [简体中文](README.zh-CN.md)

**Quant Assistant** is a self-hosted trading system and multi-user dashboard for **OKX USDT perpetual futures**. The strategy selects direction. Deterministic risk checks size entries against the stop and account limits. AI can challenge decisions or review open positions in the background. It has no authority to enter, veto, reverse, resize, change risk settings or exit.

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
  - [Enable Fixed-Symbol Agents in Docker Compose](#enable-fixed-symbol-agents-in-docker-compose)
  - [Command-Line Startup (Linux / macOS / Windows)](#command-line-startup-linux--macos--windows)
  - [Server Deployment & Upgrades](#server-deployment--upgrades)
  - [Trading Modes](#trading-modes)
- [Switching between terminals](#switching-between-terminals)
- [Trading Workflows: From Rehearsal to Execution](#trading-workflows-from-rehearsal-to-execution)
- [Engine Mechanics & Exact Specifications](#engine-mechanics--exact-specifications)
- [Execution and shadow research](#execution-and-shadow-research)
- [Isolated replay and verification](#isolated-replay-and-verification)
- [Point-in-Time (PIT) Anti-Lookahead & Offline Research](#point-in-time-pit-anti-lookahead--offline-research)
- [Observability & Settled P&L Accounting](#observability--settled-pl-accounting)
- [Documentation Index](#documentation-index)
- [Security & Risk Disclaimer](#security--risk-disclaimer)

---

## Core Capabilities

| Domain | Highlights |
| --- | --- |
| **Trading workflows** | The market scanner applies the existing eligibility rules and seven-factor ranking to active USDT perpetuals. A fixed-symbol Agent follows one contract and prioritizes open positions. |
| **Asynchronous research** | Scout, Chain Check, Narrative and Analyst track candidates, counterarguments, gaps and invalidation conditions. Shadow workers compute order flow, conditional probabilities, net expectancy and counterfactual outcomes. |
| **Risk and position protection** | Loss budgets, isolated liquidation checks, leverage step-down, three exit tiers, net break-even and exchange-side protection. A failed critical journal write blocks new exposure. Reductions, exits and reconciliation continue. |
| **Point-in-time (PIT) checks** | Filter closed candles, news and trade reviews by what was available at decision time. [See test coverage](#point-in-time-pit-anti-lookahead--offline-research). |
| **Dual terminals and monitoring** | Separate accounts, credentials and storage. Keep track of Agent and protection status on the other terminal. Inspect fills, slippage, latency distributions and a millisecond timeline. |

---

## System Architecture

```mermaid
flowchart LR
    User["Trader / Multi-User Browser"] --> UI["React + TypeScript Console<br/>(frontend/)"]
    UI -->|"/api/quant"| API["Primary service"]
    UI -->|"/api/peer/quant"| Peer["Optional peer<br/>Separate venue and storage"]

    subgraph Core["Trading & Risk Engine"]
        API --> Scanner["V2 Market Scanner<br/>(Liquidity + 7-Factor Rank)"]
        API --> Agent["Fixed-symbol Agent<br/>Events and timer fallback"]
        Scanner --> Risk["Risk, Leverage Step-Down<br/>& 3-Tier Exit Engine"]
        Agent --> Risk
    end

    Risk --> Journal["Synchronous journal and risk reservation"]
    Journal --> DB
    Journal -.-> ResearchJob["Async evidence, AI dissent and shadow analysis"]
    Agent --> Guard["Protection and order updates"]
    Guard --> OKX
    Journal -->|Final checks passed| OKX["OKX V5 REST and WebSocket"]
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
| [`src/`](src) | Java 17 / Spring Boot 3.2.5 backend with OKX market data and execution, strategies, risk checks, journal, shadow research, telemetry and Flyway migrations. |
| [`frontend/`](frontend) | React 18 + TypeScript + Vite 6 + Tailwind CSS v4 + MUI/Radix admin console: OKX Contracts board, My Agents, 6-timeframe interactive K-line chart, decision traces, open positions/orders, and P&L calendar. |
| [`quant-research/`](quant-research/README.md) | Python workbench for BTC/ETH point-in-time research, public imports, direction comparisons, probability and expectancy evaluation, and isolated execution benchmarks. No trading credentials needed. |
| [`akshare-service/`](akshare-service) | Auxiliary market-data helper service for local development setups. |
| [`observability/`](observability/prometheus/prometheus.yml) | Prometheus scrape configuration paired with [`docker-compose.observability.yml`](docker-compose.observability.yml) for Prometheus & Grafana dashboards. |
| [`scripts/`](scripts) | Container image build/push helpers and read-only research/audit export scripts (e.g., [`export_exit_cost_report.py`](scripts/research/export_exit_cost_report.py)). |
| [`docs/`](docs) | Deep technical design documents, PIT anti-lookahead specs, exit architecture, and evaluation runbooks. |

---

## Quick Start

### Docker Compose (Recommended Local Setup)

Install **Docker Engine** and **Docker Compose v2**. Startup runs database migrations. Use a fresh, isolated database that is safe to write to. For offline research and benchmarking, go directly to [isolated replay and verification](#isolated-replay-and-verification).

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

### Enable Fixed-Symbol Agents in Docker Compose

Base application settings disable fixed-symbol background scheduling and real-time WebSocket streams by default ([`application.yml`](src/main/resources/application.yml)). Create `compose.single-symbol.yml` in the repository root:

```yaml
services:
  app:
    environment:
      QUANT_SINGLE_SYMBOL_ENABLED: "true"
      QUANT_REALTIME_WS_ENABLED: "true"
```

Use both Compose files with `TRADING_MODE=DISABLED` for local `PAPER` rehearsals. A separate demo service needs its own database, volume and demo credentials. Fixed-symbol exchange entries also require `QUANT_SINGLE_SYMBOL_ALLOWED_MODE` to match the server environment. It defaults to `DEMO`.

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

## Switching between terminals

`PAPER` is a local Agent run mode. `DEMO` and `LIVE` are server environments. **The upper-right switch changes the active terminal in this tab only.** Switching leaves in-flight requests, Agents, positions and protection on their original service. It grants no permissions and starts no trades. Both services can keep trading under their own permissions.

1. A single service defaults to `quant.terminal.paired=false`. Pairing requires two backend processes with independent databases, volumes, credentials, encryption keys, sessions and research directories. One service is bound to `DEMO` and the other to `LIVE`. Both require `QUANT_TERMINAL_PAIRED=true`. Pairing excludes `DISABLED`. The base Compose file defines a single app. Pass additional environment variables to the service explicitly.
2. On the same origin, route `/api/quant` to the primary and rewrite `/api/peer/quant` to `/api/quant` on the other service. Preserve `X-Quant-Environment` on requests and responses. Do not cache or redirect authenticated traffic. The development proxy reads `VITE_BACKEND_URL` and `VITE_QUANT_PEER_BACKEND`. Configure production routing separately.
3. Authenticate the same username separately on both services. The first switch or an expired target session requires authentication on the target. A switch requires matching identity, environment and response header. The status bar tracks the other terminal's running Agents, holdings and protection alerts. Treat connection failures as unknown status.
4. [V86–V97](src/main/resources/db/migration) add the environment marker, journal, data availability times, research tables, timings, confirmation leases and delivery receipts. [Startup checks](src/main/java/com/example/quant/config/TerminalEnvironment.java) reject a mismatched database. Verify the origin of ambiguous records or unscoped credentials before declaring the original `quant.terminal.legacy-mode`. This setting cannot convert a database to a different venue.

---

## Trading Workflows: From Rehearsal to Execution

| Workflow | Console Entry | How It Works |
| --- | --- | --- |
| **Market-Wide Scan** | **OKX Contracts** | Existing eligibility, liquidity, structure and ranking rules select candidates. The program determines direction. Scan-based Agents run in `PAPER`, `MANUAL_CONFIRM` or `AUTO` mode subject to risk and execution checks. |
| **Fixed-Symbol Agent** | **My Agents** ([`AgentsPage.tsx`](frontend/src/pages/AgentsPage.tsx)) | Binds a single USDT perpetual (e.g., `BTC-USDT-SWAP`) with real-time WebSocket data, direction preference, fixed margin, and target leverage. Always prioritizes managing an open position before seeking a new entry. |

### Step-by-Step Workflow

1. **Verify Runtime Controls**: Sign in and check **System Controls** for server trading mode, emergency-stop state, and legacy global auto-trade switch. Server mode selects the OKX environment; Agent mode selects per-Agent execution behavior.
2. **Rehearse in `PAPER` Mode**: In **My Agents**, create a fixed-symbol Agent with instrument, direction, fixed margin, and leverage. Choose `PAPER` to rehearse full decision, position, and settlement lifecycles locally without submitting exchange orders (`AUTO` is available for fixed-symbol Agents; `MANUAL_CONFIRM` queues orders for scan-based Agents).
3. **Check demo permissions.** Before testing exchange-side simulation on an isolated `DEMO` service, verify its account, credentials, Agent permissions and protection policy. `AUTO` can submit orders to the exchange. Research models have no authorization role.
4. **Inspect Live Telemetry & Interactive Charts**: In **My Agents**, monitor WebSocket connectivity, live **uptime**, open exposure, plain-language **Decision Traces** and **Trade Records** (win rate, P&L, fees, hold duration, margin ROI, visual `SL ← Entry → TP` progress bar), and the interactive 6-timeframe K-line chart (**`1m / 5m / 15m / 1H / 4H / 24H`**, crosshair OHLCV readout, click-to-zoom wide modal with volume sub-chart and entry/TP/SL lines). Manual runs skip the initial wait while preserving all server-side permission and risk gates.
5. **Review decisions.** Compare the program direction with the strongest counterargument, missing evidence and invalidation conditions. Inspect rejections, slippage and the execution timeline in replay. Legacy model settings do not grant trading permissions.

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
  - The notional ceiling is `current equity × effective leverage × 0.90 × risk multiplier`. Fixed-symbol exchange entries are also limited to `loss budget ÷ estimated loss per contract`, rounded down to the lot size. Loss includes stop distance, round-trip cost and contract value. Use the strictest applicable cap, including exchange limits. Reject entries if the minimum size exceeds the budget. The leverage ladder is `100 → 75 → 50 → 20 → 10 → 5 → 3`.
- **Cost Model & Structural Stop Validation**:
  - Round-trip cost: `C = 2 × one-way fee rate + 2 × one-way slippage rate`. Uses the account's contract taker fee (default fallback `0.05%`); default one-way slippage is `0.01%` for BTC and `0.05%` for other instruments.
  - The program recalculates the stop against the executable quote and checks direction, price tick, minimum risk distance and liquidation buffer. Reject an entry if TP1 cannot cover round-trip costs. The default buffer between stop and estimated liquidation price is at least `0.10%` of entry.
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

## Execution and shadow research

| View | What to check |
| --- | --- |
| `#/radar` | Scout tracks eligibility, price, volume and liquidity anomalies. Scans apply the existing admission rules across the universe. Publication and tick subscriptions have separate limits. Large trades cannot identify individual wallets. |
| `#/decisions` | The [journal](src/main/java/com/example/quant/agent/journal) links candidates, approvals, rejections, rule versions, intents and receipts. Chain Check shows field-level provenance, observations and gaps. Narrative groups reposts by origin. Analyst records support, the strongest objection, missing evidence and invalidation conditions. |
| `#/shadow` | [Shadow analysis](src/main/java/com/example/quant/research/shadow) compares program direction, AI dissent and net long/short expectancy. Inspect conditional probabilities, calibration, simulated depth, stress cases, counterfactuals and portfolio risk. Incomplete horizons and missing inputs stay explicit. |
| `#/performance` and `#/replay` | Compare expected and observed costs. Separate simulated fills from observations. Link a decision ID to the timeline and inspect data available at decision time. |
| `#/latency` | [Telemetry](src/main/java/com/example/quant/latency) covers connections, queues, protection, research, timeouts and rejections for this venue. Each phase retains up to 1,024 recent samples. Percentiles are not additive. Acknowledgment RTT includes network time. Uncalibrated fills use a separate clock. Unknowns stay blank and only evidenced misses count. |

The [base configuration](src/main/resources/application.yml) defaults both fixed-symbol evaluation (`QUANT_SINGLE_SYMBOL_ENABLED`) and realtime subscriptions (`QUANT_REALTIME_WS_ENABLED`) to off. Check the effective settings on each service. An enabled fixed-symbol Agent retains its two-second fallback. Subscribed events can wake it earlier. Neither flag grants permission to trade. Scans run separately with dedicated protection and receipt handling.

- The [fixed-symbol dispatcher](src/main/java/com/example/quant/agent/platform/SingleSymbolEventDispatch.java) has separate entry and protection queues. Each holds up to 512 tasks, with at most 32 per account per queue. Close confirmation, warm-up, cooldown, signal deadlines, price tolerance and rate limits still apply. Revalidate after gaps or untrusted state.
- The additional [market screen](src/main/java/com/example/quant/agent/platform/SingleSymbolProgramDecision.java) runs only when the previous cooldown has elapsed. An overextended price or another recognized absence of a setup records a `MARKET_SCREEN` step and leaves the next scheduled evaluation intact. The Agent run and journal retain the reason. Direction auditing still runs when enabled. Regular strategy skips still carry the original 60-second cooldown. Audit failures and risk restrictions remain binding.
- [Entry checks](src/main/java/com/example/quant/agent/platform/SingleSymbolEntryRisk.java) watch the same account revision from initial wallet sizing through submission. A private update or disconnect that invalidates the revision cancels that approval. A read-only check waits for a new observation. Gateway order errors keep the original ten-second cooldown. Final quote, account and order checks can require exchange reads. If submission is uncertain, reconcile by the original client order ID before any further action.
- Before a new fixed-symbol order leaves the gateway, [check the latest visible book](src/main/java/com/example/quant/agent/platform/SingleSymbolBookConfirmation.java). Both scheduled and event checks apply the original price limit to newer ticks and trades. The executable side for a market order or the rounded passive quote for a post-only order must still be within that limit. A new five-level book can invalidate the original size. If changed levels leave coverage uncertain, allow at most one additional 50-level REST read per attempt before transport. Never perform another network read in the final send callback. If depth is insufficient or cannot be confirmed, discard the old attempt without repricing, resizing or extending its lifetime.
- When the existing direction engine is enabled, a [background worker](src/main/java/com/example/quant/agent/platform/DirectionPreparation.java) rotates public data for fixed symbols and BTC by account, venue and binding revision. It attempts up to four reads per pass when rate limits allow. Only complete, contiguous, closed bars available at decision time and within their original lifetime can be used. A miss follows the original read path. Protection never waits for this worker. The dashboard separates prepared series, first use, direct reads and failed validation.
- With `QUANT_REALTIME_WS_ENABLED=true`, the [scan prefilter](src/main/java/com/example/quant/crypto/filter/OrderBookPrefilter.java) can use two additional public `books` streams, each serving up to 20 ranked candidates. This limit only controls prefetch. The subscription plan expires after 10 minutes without a refresh. Missing the initial snapshot for 10 seconds, silence for 75 seconds or a sequence gap invalidates that stream. Both the exchange and receive timestamps must be within 250 ms. If local depth cannot prove coverage, use the existing REST check. While four REST reads are busy, pending candidates can still use fresh local books. A reader waiting for quota checks for local updates again before requesting a permit. Results retain the original candidate order. These [books](src/main/java/com/example/quant/realtime/ws/ScanOrderBook.java) never trigger orders or replace final verification.
- Local `PAPER` exits use the first verifiable tick or trade that touched a frozen boundary for the current position and was still fresh at processing time. Marks and candle extremes cannot establish a fill. Each pending batch retains the first 2,048 observations and reserves 128 slots for subsequent extremes. Overflows are counted. Sustained overload can lose parts of the path. Cooldown starts at processing time. Paper settlement does not establish an exchange fill.
- Local `PAPER` measurements are labeled `SIMULATED`. If the account also has exchange observations, use the source selector to see the two distributions separately. DEMO and LIVE each have their own backend. A local run cannot acknowledge a venue order, supply its fill or change its slippage.
- The [latency dashboard](frontend/src/pages/research/LatencyPage.tsx) separates market screens, strategy skips, price drift, blocked execution, risk rejections and exchange rejections. A delay loss requires a passed risk check, a committed authorization and expiry before submission. The timeline separates scan start, signal detection, evaluation start and order intent creation. A manual intent can predate the current evaluation. Protection without an observed signal contributes no signal-to-submit sample. Check source and clock status before interpreting acknowledgments and fills.
- `quant.research.scout-enabled`, `quant.research.enabled` and `quant.research.shadow-enabled` default to true. Shadow flow also requires an exchange environment and realtime WebSocket support. BTC and ETH take priority. Other slots rotate each minute, with at most 24 contracts in total. Five-second windows update OFI, normalized and multi-level OFI, CVD and Z-scores. Candles cannot reconstruct missing tick-level depth.
- `quant.research.evidence-file` can reference an authorized, read-only JSON file for this venue. See the `mappings`, `chain` and `news` records in [ResearchInputs](src/main/java/com/example/quant/research/ResearchInputs.java). The limit is 512 KiB. Both `quant.research.blockscout-enabled` and `quant.research.ai-enabled` default to false. AI requires a matching `owner`, `venue`, `profileId` and `model` in `quant.research.ai-grants` and an active, authorized profile. Missing research is reported. Existing delisting checks still apply.
- Charts use Lightweight Charts and ECharts. Offline import accepts local Binance UM archives, CCXT public exports and OpenBB macro series. Preserve source and receipt time. Other venues cannot stand in for OKX execution data. Run `PYTHONPATH=quant-research python3 -B -m quant_lab ingest --help` for input constraints.

---

## Isolated replay and verification

Use a disposable working copy without trading credentials. Run from the repository root with cached Maven artifacts, Python research dependencies, frontend dependencies, Node 22 with `--experimental-strip-types` support (tested on 22.23.1) and Playwright Chromium available. Set `CHROME_PATH` to use an installed Chrome. The backend tests use in-memory H2 in a temporary directory. Browser tests intercept requests against local build assets. No application server is needed.

During fixed-symbol entry, account capacity, available funds and the final risk check retain independent observations. After checking all pending algorithmic orders, positions and ordinary orders, the bound account path reads the book, risk tiers and mark price concurrently. It selects a tier using the rounded quantity and rechecks the signal before submission. Entry reads use the remaining signal lifetime. A timeout cannot cancel post-submission reconciliation. The parallel group appears once on the timeline.

Set `export OKX_PUBLIC_QUOTE_PROFILE=1` before the isolated build below to run [PublicQuoteProfile](src/test/java/com/example/quant/agent/platform/PublicQuoteProfile.java). This optional command contacts the public OKX API using BTC and ETH without credentials. The default tests never invoke it. Ignore warm-up round `-1`. Each `PUBLIC_ONLY` row reports round, instrument, request grouping, total nanoseconds, book, mark and tier nanoseconds, then the mark timestamp minus the book timestamp in milliseconds. It does not measure a trade.

Optionally set `export OKX_PUBLIC_FEED_PROFILE=--public-only` before the build to [observe public streams](scripts/research/PublicFeedProfile.java) for BTC and ETH over about 185 seconds. The log separates raw timestamp differences, clock probes and local timings. Use `--public-scan` for a 125-second sample of 40 high-turnover instruments followed by an [offline prefilter comparison](scripts/research/PrefilterArrivalProfile.java). Each sweep becomes visible after its last check. Replay uses fixed synthetic quotes and a simulated 180 ms wait per REST fallback. The selection is a load sample. Both network options are off by default and use anonymous public data only.

For two additional local profiles, set `export OKX_LOCAL_PROFILES=1` first. The first runs two JVMs competing for one-time authorizations on disposable H2 bound to loopback. The second compares screening results and timings for 40 synthetic books. Both run offline. Production MySQL locks and exchange latency require separate evidence.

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

A local simulation can run without historical archives. The Linux benchmark looks for a JDK and Maven in `/usr/bin:/bin`. Choose a new output name for each run.

```bash
export PYTHONPATH=quant-research
mkdir -p .data/quant-lab
python3 -B -m quant_v21 current local-sample --profiles load transport windows permits quota books unknown stall
```

Full reproduction requires frozen local inputs excluded from a regular clone. Under `.data/quant-lab/`, supply `20261222-v1`, `20261222-v1-baseline` (including `baseline.json` and `java-baseline.zip`), `20261222-v2-input` and `20261222-v2`, along with matching ledgers and `.data/fund-scout/` archives. For browser tests, point `QUANT_TEST_LAB_REPORT` and `QUANT_TEST_SHADOW_REPORT` to the absolute paths of the V1 and V2 report files.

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

**Can an order reach the gateway in time?** The [window experiment](scripts/research/measure_entry_windows.py) runs the [same fixed-symbol scenario](scripts/research/TimedEntryWindow.java) against frozen V1 and the current sources in separate JVMs. It needs the V1 Java manifest and archive, the test fixtures in this repository and cached offline build dependencies. Choose a new output directory name for each run. Verification checks the sources, test harness, raw samples and report.

```bash
export PYTHONPATH=quant-research
python3 -B -m unittest discover -s scripts/research -p test_measure_entry_windows.py -v
python3 -B scripts/research/measure_entry_windows.py run timed-windows
python3 -B scripts/research/measure_entry_windows.py verify timed-windows
```

The simulated ETH swap opportunity lasts 100, 250, 500, 1,000, 2,000 or 5,000 ms. Each duration is tested with five timer offsets and 10, 25, 50 or 100 ms of waiting per call. Each trial verifies the strategy decision and allows one attempt. The book moves outside the original price limit at the end of the window without starting a second attempt. See `.data/quant-lab/timed-windows/` for the records.

- Compare `evaluatedInTime` with `IN_TIME`. Starting an evaluation, obtaining risk approval and submitting within the window are separate outcomes. A submission after the withdrawal is classified as `AFTER_WITHDRAWAL`. A single such submission by the current engine fails verification.
- In this local run, on-time simulated submissions rose from 38 to 70 in 120 trials per engine. Even at 10 ms per call, no submission met the 100 ms window. The 18 waits on the normal fixed-symbol path overlapped in 11 rounds. At 50 ms per round the waits alone exceed 500 ms. Live network timing, venue acceptance, queue position and fills were outside this experiment.

The [shadow comparison](quant-research/quant_v2/compare.py) compiles the frozen and current portfolio calculations separately. Both must reproduce every prediction and the full report byte for byte. Only this offline check reads the [frozen source](quant-research/quant_v2/reference/ShadowPortfolio.java.txt). The current engine counts non-overlapping 30-minute BTC/ETH pairs. When no pairs are observed, correlation is unknown. See `isolatedResearchRun` and `javaSourceComparison.currentResearchRun` in `compare.json` for the two source inventories.

To replay [OKX public archives](https://www.okx.com/docs-v5/en/#public-data-rest-api-get-historical-market-data), place the 15 daily BTC/ETH swap files listed in [the input manifest](quant-research/quant_v21/archive_depth.py) in `.data/quant-lab/20261222-public-depth/`. Use the original compressed files. The extractor verifies their hashes and normalizes the different day boundaries for 400-level books (UTC) and trades (UTC+8). The following commands also require the frozen Java baseline and January 2026 minute-candle archives above.

```bash
export PYTHONPATH=quant-research
python3 -B -m quant_v21.depth extract 20261222-public-depth depth-input
python3 -B -m quant_v21.depth run depth-input depth-replay
python3 -B -m quant_v21.depth verify depth-input depth-replay
```

The [depth replay](quant-research/quant_v21/depth.py) rebuilds 11 historical intervals in file order. It checks rolling features, compares fixed decision points and groups consecutive same-side approvals in five-second bursts. The two-second grid is an ideal timer. Each observation starts with fresh simulated account state. Multiple eligible frames do not imply multiple orders. The archive lacks a live receipt clock and sequence numbers. Last trades stand in for marks. Queue position, acceptance, fills and realized slippage remain unverified.

The optional [sampling study](quant-research/quant_v21/survey.py) covers all eleven 15-minute intervals. It takes the first real book in each nonempty 100 ms bin and adds ideal two-second timer points. Every evaluation resets the simulated clock and account and uses only books, trades and closed candles visible by that point. Missing initial books, missing prints and stale prints are counted separately. Consecutive approvals describe sampled observations. They cannot establish what happened between samples, sub-100 ms misses or actual fills.

```bash
export PYTHONPATH=quant-research
python3 -B -m quant_v21.survey prepare depth-input depth-calendar
python3 -B -m quant_v21.survey verify-input depth-input depth-calendar
python3 -B -m quant_v21.survey run depth-calendar depth-survey
python3 -B -m quant_v21.survey verify depth-calendar depth-survey
python3 -B -m quant_v21.focus run depth-input depth-calendar depth-survey depth-focus
python3 -B -m quant_v21.focus verify depth-input depth-calendar depth-survey depth-focus
```

The [full-frame check](quant-research/quant_v21/focus.py) revisits both surrounding timer ticks and all intervening archived book updates for every event-only period. The `depth-focus/report.json` file contains three separate views.

1. `localMs` starts flat at each point to compare direction, risk, sizing, exits and local processing time on the same inputs.
2. `continuous` carries one Agent through the period on a deterministic clock. The prior cooldown ends at the left timer, halfway to the first qualifying event, at that event or at the right timer. The check detects an early observation that blocks an existing timer opportunity.
3. `paced` feeds data at the archived intervals. A monotonic clock measures receipt, simulated submission and initial protection. Both versions complete five protection checks before comparing staged exits.

The last two trials stop evaluating new entries after the first simulated order or the right timer. The four starting states are separate scenarios. The periods were selected retrospectively. The trials exclude trade-only triggers, real network waits and maker queue execution. They cannot establish a market-wide capture rate.

The [comparison utility](quant-research/quant_v21) stores samples, summaries and checksums under `.data/quant-lab/`. Both runs use the same harness. The soak workload lasts 1,805 seconds. Fixed-time parity is separate from additional short-lived opportunities. In `paired-report/report.json`, V1 denotes the frozen engine and V2 the current engine. Historical minute candles with simulated depth cannot verify tick-level order flow, exchange latency, actual fills or cross-instance MySQL locks. Simulation results confer no permission to trade.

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
