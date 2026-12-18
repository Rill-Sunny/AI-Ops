# AI Ops Agent

给定一版服务源码、一组业务规则和测试用例，AI Ops Agent 能启动独立环境，执行测试，并把每一步的结果保存在报告里。当前完整接入的是限量活动系统（LAS）。例如，测试一次退票时，Agent 会同时核对订单、可售座位、有效票数和买家购票额度。

> **2026-12-18 · Day21 公开组已完成，诊断待复核。** 90 个任务的业务结果均符合场景预期，84 份报告完整，6 份受限。第二批盲测尚未启动（0/45）。[查看评测明细](#las-评测进度) · [离线核对计划](#离线核对评测计划)

[运行 LAS 验收](#运行-las-验收) · [在 IDEA 中使用](#在-idea-中使用) · [阅读报告](#阅读报告) · [比较性能](#比较-las-两个版本的性能) · [运行 CI 和 MCP](#运行-ci-和-mcp) · [接入其他系统](#接入其他系统) · [开发记录](#开发记录)

首次使用可先跑 [LAS 固定规则验收](#运行-las-验收)，无需模型密钥。接入其他系统可从[库存服务示例](#接入其他系统)开始，先验证项目登记和查询。

**GitHub 版本**包含 Java 主程序、Maven 构建文件、LAS 配方和公开场景。以下评测结果来自完整开发环境。[Git 忽略规则](.gitignore)排除了本机脚本、操作指南、评测工具与档案、性能基准和项目专用历史案例。仅克隆仓库时，可从 [IDEA 配置](#在-idea-中使用)的前两步开始，使用[库存服务示例](#接入其他系统)验证 API。依赖上述本机文件的链接和命令仅适用于完整开发目录。

<details>
<summary>从 GitHub 克隆后，如何初始化空的历史案例库</summary>

使用知识检索前，在项目根目录用 PowerShell 7 执行一次，再构建或重启应用。命令只在文件缺失时创建空案例库，保留本机已有的审核记录。空库不提供历史案例。

```powershell
$corpus = 'src/main/resources/knowledge/reviewed-las-cases-v1.json'
if (-not (Test-Path -LiteralPath $corpus)) {
    New-Item -ItemType Directory -Force -Path (Split-Path -Parent $corpus) | Out-Null
    '{"project":"local-empty","revision":"","ruleVersion":"","ruleDigest":"","cases":[]}' |
        Set-Content -LiteralPath $corpus -Encoding utf8
}
```

</details>

## 当前能做什么

| 用途 | LAS | 其他系统 |
| --- | --- | --- |
| 登记项目、版本和任务 | 固定 Git 提交、OpenAPI、已确认规则和用例，按任务保存快照 | 可使用同一组 API 登记、查询、排队和取消。每个项目有自己的标识与权限 |
| 执行业务测试 | 逐项检查 69 个操作，深入验证登录、预约、购票、退款与库存。包含 HTTP 断言、只读查库、并发和有界等待 | 有执行适配后才可运行本系统的接口和数据检查。当前内置配方只支持 LAS |
| 调查失败 | 可选择固定规则、单次模型判断或多轮调查。调查可引用日志、Trace、数据库和版本化知识，并保留独立复现记录 | 任务管理和报告格式可复用。日志来源、查询权限、业务规则和复现条件需要针对被测服务配置 |
| 比较版本性能 | 用固定的本人资料读取和匿名拒绝负载测五档，查看延迟、吞吐、错误和相对判定，可将结果附加到同版本任务 | 任务报告和比较方法可复用。实际压测需适配本系统的接口、数据、响应规则和环境，并校准独立基准 |
| PR 自动检查 | 本机 CI 去重后运行冒烟、受影响回归和两档轻量性能，按退出码给出判定 | 事件接收与去重可复用。需要配置本项目的用例选择、执行器和性能基准 |
| 批量评测 | 公开组可按计划逐条准备环境、施加测试条件、核对断言、归档并清理。可按场景比较固定规则、一次性规划和 Agent 的报告 | 可复用三种模式的比较方法。需另备场景、测试数据、执行配方和独立评分规则 |
| 并发与只读观测 | 50、100、150 个用户可同时抢预约名额、争票或重复支付，随后核对主库。读取压力支持 150、200 个用户。MCP 客户端可按任务限次读取 JVM 内存 | 并发业务对账和指标源需要按本系统适配 |
| 查看和保存结果 | 支持实时进度、JSON／Markdown／HTML 报告、失败复现包和到期清理 | 已登记任务可以查看状态和事件。业务证据和可复现结果要等相应执行器实际运行后才会生成 |

LAS 的 69 个操作来自 62 条路径。[覆盖矩阵](docs/day16-coverage.md)分别列出成功路径和权限拒绝。[调优场景清单](config/tuning/manifest-v1.json)记录用于评测的 40 个公开场景。

## 运行 LAS 验收

在 Windows 项目根目录打开 **PowerShell 7**。需要 JDK 21、Git、Python 3.10 或更高版本、使用 Linux 容器的 Docker Desktop，以及同级的 `limited-activities-system` 仓库。被测提交为 `6aa8e757519ff1a6313c1e5c9007b107c7b45603`。首次使用先按指南准备固定镜像、LAS 的 Maven 离线依赖和本机构建配方。[环境准备](docs/runner-day05.md)

以下命令用于普通开发目录。打包会覆盖 `target/` 下的 Agent JAR。保留 Day19 冻结环境时，请在独立开发副本中构建。只想核对评测计划可直接跳到[离线核对](#离线核对评测计划)。

```powershell
.\mvnw.cmd -o -ntp "-Dmaven.jar.forceCreation=true" package
python -B scripts/p4/day16_probe.py
```

脚本启动临时 Agent 数据库，先验证库存服务示例的登记、重复提交和排队取消，再对 LAS 运行 69 个基础检查及身份、预约和票务用例。终端最后输出本次目录和状态。`run.json` 中的 `status` 为 `PASSED` 表示用例及清理检查通过。打开 `baseline.json` 或 `core.json` 可查看每一步的 HTTP 状态、断言结果和库存观测。

要观察订单自然过期，请准备 P0 固定的 LAS 发布镜像 `las-backend:1.0.0-rc1`。以下命令分别验证票务和商品订单，每条都要等待真实的 15 分钟和后台扫描。输出保存在各自的 `verification/p4/` 批次目录。

```powershell
python -B scripts/p4/day16_clock.py
python -B scripts/p4/day16_catalog.py
```

**已知的 LAS 异常。** 查询不存在的场次座位图时，匿名请求返回 401，登录后返回 500，预期为 404。匿名重复注册返回 401，预期为 409；登录后重复注册得到预期的 409。运行 `python -B scripts/p4/day16_contract.py` 可在干净的发布镜像中重现。采集结果在 `contract-checks.json`，其中 `businessResult` 表示是否符合契约。[逐项复核](docs/day16-coverage.md#独立契约复核)

## 在 IDEA 中使用

1. 为 Agent 建立专用 MySQL 数据库。在 IDEA 的 **Run → Edit Configurations → Application** 选择主类 `com.agentops.aiopsagent.AiopsAgentApplication`，Program arguments 填 `--spring.profiles.active=api`。
2. 在该配置中填入 `DB_URL`、`DB_USERNAME`、`DB_PASSWORD`。将 `AGENT_API_KEY` 存为 Windows 用户环境变量，重开 IDEA 和 PowerShell 后，两端就能复用同一把密钥。[配置示例](docs/api-day04.md)
3. 执行 LAS 时再设 `RUNNER_ENABLED=true`，将 `RUNNER_RECIPE` 指向环境准备步骤生成的 `target/runner-config/recipe.local.json`，然后启动主类。
4. 在 PowerShell 中运行下面的命令。脚本会登记并核对固定版本，创建一个新任务，将任务 ID 存入 `$taskId`。把 `core` 换成 `baseline` 可以运行全部 API 的基础检查。

```powershell
$taskId = python -B scripts/p4/day16_probe.py --create-task core
$taskUrl = "http://127.0.0.1:8080/api/tasks/$taskId"
$headers = @{ 'X-API-Key' = $env:AGENT_API_KEY }
Invoke-RestMethod "$taskUrl/start" -Method Post -Headers $headers
Invoke-RestMethod "$taskUrl/preparation" -Headers $headers | Select-Object state,businessResult
```

等 `state` 为 `READY` 后执行下列命令。按相同模式重复请求会返回当前尝试的状态。自定义端口时给创建脚本传 `--port`，并同步修改 `$taskUrl`。

```powershell
Invoke-RestMethod "$taskUrl/execute/fixed-rules" -Method Post -Headers $headers
```

若需调查失败，可在一个新任务上选择 `/execute/agent` 或 `/execute/one-shot`。真实模型调用使用独立的 `DEEPSEEK_API_KEY`，还需配置模型、价格和限额。搜索默认关闭。Day16 的固定规则结果不涉及模型费用。[模型接入与模式选择](docs/day08-agent.md) · [证据与调查](docs/day09-evidence.md) · [资料检索](docs/day10-retrieval.md)

## 比较 LAS 两个版本的性能

本机已确认基准 `las-profile-rc1-v1`。在项目根目录的 PowerShell 中可用已归档的批次重算 PR 报告，查看每档 p50／p95／p99、吞吐、错误和判定原因。

```powershell
python -B scripts/p4/performance_compare.py compare --series d17a --baseline las-profile-rc1-v1 --profile pr
Get-Content -Encoding utf8 verification/p4/day17-d17a/comparison-pr.md
```

本次候选的五档共处理 504,420 次请求。100 个虚拟用户下，p95 为 5.68 毫秒，吞吐为 975.68 次/秒。Docker 重启后报告的总内存相差 4 KiB，触发环境一致性检查。此例的比较器退出码为 2，报告保留实测值并标记 `INCONCLUSIVE`。查看新提交的构建、采集和任务报告导入步骤，以及本次各档结果。[操作指南](docs/day17-performance.md) · [五档比较报告](verification/p4/day17-d17a/comparison-all.md) · [功能和性能并列的任务报告示例](verification/p4/day17-api-f644386c456542ecbafa26c752769e8c/task-report.md)

## 运行 CI 和 MCP

在 Windows 自托管 Runner 上，PR 事件触发登录与匿名访问冒烟、受影响用例和 10／20 VU 性能检查。影响范围不明确时，Agent 执行全部 29 个功能用例。打开 `gate.json` 查看各项结果。只有 `PASS` 返回退出码 0。先登记待测 SHA，再按指南配置 Runner 或使用本地 PR 事件文件。[接入步骤与退出码](docs/day18-ci-mcp.md) · [工作流样例](config/ci/las-self-hosted.yml)

对已准备好的 LAS 任务，可签发限次 MCP 凭据，执行 `python -B scripts/p4/day18_mcp.py` 读取 JVM 内存和证据 ID。手动运行以下命令可查看多个用户争抢最后一个名额的结果，或观察读取本人资料时的压力表现。[MCP 凭据与并发对账](docs/day18-ci-mcp.md)

```powershell
python -B scripts/p4/day18_load.py competition
python -B scripts/p4/day18_load.py tickets
python -B scripts/p4/day18_load.py stress
```

本机验收样例中，29 个功能用例全部通过。两档 PR 性能测量正常结束，Docker 总内存记录与基准相差 4 KiB，CI 按规则返回 2。[PR 门禁回执](verification/p4/day18-ci-dd61f434-e254-403c-a545-4af0b55c3237/gate.json) · [并发与压力实测](verification/p4/day18-summary/load-report.md)

## 接入其他系统

**先登记和查询。** 只使用这些功能时，启动上面的 `api` 配置即可，`RUNNER_ENABLED` 可使用默认值 `false`。下面以库存服务为例。将仓库地址替换为自己的本地 Git 仓库 URI 或 HTTPS 地址，在 PowerShell 中执行。

```powershell
$base = 'http://127.0.0.1:8080/api'
$headers = @{ 'X-API-Key' = $env:AGENT_API_KEY }
$project = @{
    projectId = 'inventory-demo'
    name = '库存服务'
    repositoryUri = 'https://example.org/team/inventory.git'
}
Invoke-RestMethod "$base/projects" -Method Post -Headers $headers -ContentType 'application/json; charset=utf-8' -Body ($project | ConvertTo-Json)
Invoke-RestMethod "$base/projects/inventory-demo" -Headers $headers
```

首次登记应返回 HTTP 201，再次查询应返回同一个 `projectId`。接着使用自己的 40 位提交 SHA 和 OpenAPI 3.0／3.1 JSON 登记版本，确认规则，登记对应版本的用例，再创建任务。创建任务需设置 `Idempotency-Key`，同键重试会返回原任务。IDEA 的请求样例给出了这五类请求的完整正文。替换其中的项目名、源码、契约和规则后再运行。[请求样例](scripts/p1/day04.http) · [API 字段说明](docs/api-day04.md)

**需要自动测试时，再适配执行器。** 当前 Runner 识别 `las-maven-java23-v1`，构建指定的 LAS JAR，并按 LAS 的注册、登录和数据表初始化环境。接入其他服务需提供它的构建与启动方式、健康检查、测试身份、业务数据、允许调用的接口和只读查询，再用该服务的真实环境验收。仅登记 OpenAPI 后，可用范围到任务管理为止。[当前配方](config/runner-las-v1.json) · [执行策略](src/main/java/com/agentops/aiopsagent/execution/ExecutionPolicy.java)

## LAS 评测进度

[Day19 v2 计划](evaluation/day19-v2/plan.json)包含 40 个公开调优场景和 20 个留出盲测场景。每个场景各用固定规则、一次性规划、Agent 跑 3 轮，共 540 个父任务，分 4 批执行。下表只统计原计划中的父任务，单独验证和子任务复现另计。

| 批次与场景 | 实际执行 / 计划 | 业务 PASS | 预期 FAIL | 完整报告 | 受限报告 |
| --- | ---: | ---: | ---: | ---: | ---: |
| [Day20 首批 r5 · T01–T15](repairs/reviews/Day20-v2-r5-paid-100-135-acceptance.md) | 134 / 135 | 117 | 17 | 131 | 3 |
| [Day21 公开组 v3 · T16–T25](repairs/reviews/Day21-D-Flash-acceptance.md) | 90 / 90 | 72 | 18 | 84 | 6 |
| [Day21 盲测组 · B01–B05](docs/day21-phased-plan.md) | 0 / 45 | — | — | — | — |

**Day20** 的 135 个位置均已收尾，第 99 条中断后关闭，保留为未执行。[T11 独立重查](repairs/reviews/Day20-v2-r5-D-T11-acceptance.md)另跑了 9 条，均命中预期失败，8 份报告完整、1 份受限。重查结果单独保留，原批次统计不变。

**Day21** 第二批已完成 90/135，停在 D 阶段。公开组的两种模型模式共调用 `deepseek-flash` 128 次。T17 模拟缓存故障，健康检查返回 503。T20 刻意把预期账号状态设为 `DISABLED`，实测为 `ACTIVE`。两个场景各触发 9 次预期失败，其余 72 条均通过。

**诊断仍待复核。** Day21 每种模式各运行 30 条，固定规则报告全部完整，一次性规划和 Agent 各有 3 份因 `INVALID_PLAN` 受限。业务结果符合预期和报告完整率都不能用来推算根因诊断准确率。Day20 原批、T11 重查和 Day21 公开组均保留 `REVIEW_REQUIRED`。进入盲测前仍需复核公开组偏差、确认判分规则、验证隔离并单独授权。

[Day21 逐条结果](verification/repairs/day21-v3/acceptance/rows.csv) · [模型调用明细](verification/repairs/day21-v3/acceptance/calls.csv) · [公开组复核步骤](docs/day21-verification.md) · [分阶段验收条件](docs/day21-phased-plan.md)

### 离线核对评测计划

在保留了 `scripts/`、`repairs/`、`evaluation/` 和本机 `verification/` 记录的项目根目录，使用 PowerShell 7 和 Python 3.12。以下命令只校验公开输入和任务顺序，无需启动 Docker、连接数据库或调用模型。

```powershell
python -B scripts/p5/day19_v2.py verify
if ($LASTEXITCODE -ne 0) { throw 'Day19 v2 public inputs differ' }
python -B repairs/operations/day21-v3/runtime/plan21.py
if ($LASTEXITCODE -ne 0) { throw 'Day21 candidate plan mismatch' }
```

第一步输出原计划的预算上限。第二步应显示 `PLAN_ONLY`、`"day21-public": 90` 和 `"dispatch": false`，表示 v3 只登记了公开组。要核对已执行的结果，请按[操作单第 1 节](docs/day21-verification.md#1-复核已完成的公开组)在原登记主机复核数据库和归档。

- **演练 Day20** 可运行 `python -B scripts/day20.py dry-run`。预期输出 `SIMULATED_ONLY` 和 135 个模拟位置。[r5 操作指南](docs/day20-batch.md)记录的是开跑前的计划，实际进度见上表。[脚本入口](scripts/day20.py)
- **复核 Day19 原版** 可在保留原始 JAR、模型和配方的冻结目录运行 `python -B scripts/p4/day19_freeze.py verify`。[冻结说明](docs/day19-evaluation.md) · [24 项需求验收矩阵](docs/day19-acceptance.md)

## 阅读报告

在运行 LAS 任务的同一个 PowerShell 7 窗口执行以下命令。先查看用例结果，再下载 Markdown 报告。HTTP 200 表示报告完整，422 表示报告受限，仍可保存已有证据。

```powershell
$p = Invoke-RestMethod "$taskUrl/preparation" -Headers $headers
$p.result.execution.cases | Select-Object caseId,outcome
$report = Invoke-WebRequest "$taskUrl/report?format=markdown" -Headers $headers -SkipHttpErrorCheck
if ($report.StatusCode -notin 200, 422) { throw "HTTP $($report.StatusCode)" }
$report.Content | Set-Content -Encoding utf8 report.md
$report.StatusCode
```

`businessResult` 表示测试是否满足业务规则。判断一次失败时，先打开该用例的 `steps` 查看实际响应和失败的断言，再沿证据 ID 查看调查记录。遇到受限报告时，把 `format=markdown` 改为 `format=json`，查看 `validationIssues` 和 `stopReason`。

需要持续看进度可订阅 `/events`，失败任务可从 `/reproduction-package` 下载复现包。成功记录默认保留 30 天，其他终态默认保留 90 天，重要任务可单独标记。[实时进度与报告](docs/day14-progress-reports.md) · [复现包和保留规则](docs/day15-archives.md)

## 常用操作

| 想做什么 | 怎么做 |
| --- | --- |
| 取消或重跑任务 | 对任务地址发送 `POST /cancel`。用 `POST /rerun` 和新的 `Idempotency-Key` 创建关联的新任务，保留原结果。[排队与替代](docs/day12-queue.md) · [中断恢复](docs/day13-recovery.md) |
| 核对中断时已发送的请求 | 查看任务状态、对应尝试和最后一步的证据。修复故障后按恢复指南携带 `Idempotency-Key` 调用 `POST /recover`，由 Agent 核验已发生的业务结果。[恢复步骤](docs/day13-recovery.md) |
| 给调查补充资料 | 准备固定的本地检索模型，用 Agent 模式执行任务，即可按需检索该任务的源码、契约、已确认规则和历史案例。需要网页搜索时，服务端启用 `SEARCH_ENABLED`，创建任务时再显式传 `searchEnabled: true`。[资料与引用](docs/day10-retrieval.md) · [网页搜索配置](docs/web-search.md) |
| 单独检查模型与工具连接 | 使用已有的 IDEA `p0-model` 启动配置验证模型工具回路。P0 的 MCP 指标工具可读取 LAS 的 JVM 内存，适合单独联调。正式任务指标使用绑定到该任务的 MCP 凭据。[Day02 配置与验证](work-logs/Day02.md) |

## 开发记录

当前 LAS 使用[按任务和版本隔离的本地检索](docs/day10-retrieval.md)，各类材料最多返回一条，历史案例来自人工审核的摘录。其他系统目前可登记任务，尚不能仅靠 YAML 接入知识检索。

**RAG 优化仍在规划中。** 计划加入配置与适配器接入、[有条件自动发布历史案例](polish.md#历史案例的来源与可信度)、按脱敏内容的 SHA-256 复用向量、混合召回、相关性过滤、动态 RRF 与 MMR 筛选及 LLM 重排。[需求与验收清单](polish.md) · [RRF 和 MMR 选型依据](RRF-MMR-DynamicUseDecision.md) · [分阶段开发提示词](RAG-Implementation-Prompts.md)

每日工作总结记录文件清单、测试方法和通过标准。[开发日程](schedule.md) · [Day20 RAG 规划记录](work-logs/Day20.md) · [Day19 工作总结](work-logs/Day19.md) · [历史工作总结](work-logs/)
