# 独立观察进程部署材料

这里提供可审核的启动入口和依赖清单，不会注册服务或修改现有 Miren 应用。未打包数据库、用户密钥和历史数据。建议在持有完整缓存的本地 Linux 工作站运行。云端如使用 Miren，需另行确认有独立后台进程、持久数据盘和完整只读数据源，不要替换现有 Java Web 启动命令。

## 文件清单

使用原仓库目录结构，将下列内容放在同一个工作目录。无需携带交易程序、前端文件或任何 .env。

- quant-research/observer/ 下的启动入口、观察器、投递器、测试和本说明。
- quant-research/ 下的 snapshot.py、feed.py、regime.py、review.py、audit.py、attrition.py、instruments.json。
- .data/fund/results/ 下的 report.json、trades.csv 和 equity.csv。独立校验所需的 .data/fund-scout/ 原始 CSV 只读挂载至对应位置。使用分钟主账时包括 BTC 与 ETH 两组合约及现货、funding.csv。请勿将这些文件提交仓库或打包进服务镜像。
- 离线单次检查用 .data/fund/current.json。默认输出 .data/fund/observer/，需要可持久化、支持文件锁、硬链接和 SQLite 的本地存储。可用 --out 指向另一持久目录。
- 运行依赖为 Linux、Python 3.11 以上、NumPy、Requests、SQLite、系统证书和 Europe/Dublin 时区数据。此工作站验证版本为 Python 3.14.4。无需模型或账户凭据。

## 验证与运行

在工作目录离线验证。第一条只运行测试，第二条执行一次观察。过期的快照将触发 BLOCKED。

```bash
python3 -B -m unittest discover -s quant-research/observer -v
sh quant-research/observer/deploy/run.sh --once
```

需要公开行情时才使用以下前台命令。此命令默认不投递消息。

```bash
sh quant-research/observer/deploy/run.sh --watch --public
```

部署时仅设一个实例，崩溃由托管平台延迟重启并保留整个输出目录。禁用重叠执行。用状态文件 checkedAt 和 expiresAt 监控心跳，若超过两分钟未更新或行情过期，视作当前状态不可用。停止时向前台进程发送正常终止信号。回滚时恢复上一版只读程序，保留输出文件和 delivery.sqlite，避免重复投递。

## 可选通知

严格在用户明确授权向指定私人聊天投递后，才可由托管平台安全注入 FUND_OBSERVER_BOT_TOKEN 与 FUND_OBSERVER_CHAT_ID，并在公开模式的命令后追加 --telegram。禁止写入代码、参数、日志或对话。只接受正整数的私人会话 ID。程序不读取 .env。不要复用 OKX 密钥。禁用通知时删除此参数即可。

投递覆盖研究期夜报提示、早报摘要、每个 UTC 小时第一次核验失败提示。夜报全文留在本地。没有模拟订单或实盘告警，没有身份校验、收取指令、订阅或审批功能。运行前核实私人会话归属；未验证真实网络、机器人权限或消息回执。

## 本次离线验证

- `python3 -B -m unittest discover -s quant-research/observer -v` 运行 17 项，全部通过。包含都柏林夏令时、过期、跨日遗漏、锁定状态、限流重试、错误回执和崩溃去重。
- `sh -n quant-research/observer/deploy/run.sh` 通过。以临时输出目录连续执行两次离线单次检查，第一次生成 2026-12-14-night.md，第二次未生成重复报告。两次均为 LOCKED，队列中只有 1 个 LOCAL_ONLY 事件。
- 在临时目录模拟投递数据库不可访问，进程返回 1 并报告 OperationalError，独立行情检查仍为 OBSERVATION，禁止下单。
- Telegram 仅使用注入的模拟对象。没有读取真实凭据或 .env，没有外发消息、启动常驻服务、部署或改动 Miren。未验证服务器资源、真实消息投递及 24 小时连续运行。
