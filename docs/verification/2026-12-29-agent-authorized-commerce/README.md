# M2 验收报告：Agent、官方 MCP Server 与可信确认页（含首轮评审返修 R1–R4）

- **日期**：2026-12-29
- **分支**：`feat/m2-agent-mcp`（基于 M1 验收基线 `db9aa17`，首轮提交 `b624aa2` + 本轮 R1–R4 返修提交）
- **状态**：M2 首轮评审 R1–R4 已全部修复并通过真实 Chrome Playwright 浏览器验证及后端 11 个测试类 163/163 回归；真实外部大模型评测保留为待验收项（当前未配置 `DEEPSEEK_API_KEY`），暂停进入 M3，等待 Codex 二次评审。

---

## 1. 首轮评审问题返修核对（R1–R4）

| 编号 | 原问题 | 修复方案与代码位置 | 自动化验证证据 |
|---|---|---|---|
| **R1（高）** | `GET /v2/account/purchase-mandates` 返回 JSON 数组，`MandateConsole.jsx` 误读 `res.items` 导致列表恒为空 | `frontend/src/MandateConsole.jsx` 直接校验 `Array.isArray(res)`；非数组结构显式报“委托列表返回格式异常，请刷新重试”，不再静默置空 | Playwright `R1.1–R1.5`（无 ID 列表渲染 2 条、自动选中第 1 条、切换、刷新、空数组、异常结构报错）+ `MandateMcpInteropTest#r1AndR2_mandateListWireFormatIsJsonArrayAndConfirmReturnsActualState` |
| **R2（高）** | 确认/撤销提示仅按 `action` 分支判断，过期或跨标签已撤销时仍误报“已加入候补队列”或“已登记撤销” | `frontend/src/MandateConsole.jsx` 新增 `describeActionOutcome(action, updated)`：仅当 `state === 'ACTIVE'` 且 `waitlistState ∈ {WAITING, PROMOTING, PROMOTED}` 时提示入队；`EXPIRED`/`REVOKED`/`CONFLICT`/`CONSUMED` 与 `EXECUTING && cancelRequested` 严格按服务端返回状态渲染 | Playwright `R2.1–R2.5`（正常确认、过期确认、跨标签先撤销后确认、已成交撤销、核实中撤销）+ 后端状态断言 |
| **R3（中）** | 切换委托时旧 `detail` 未清空且慢请求响应可能覆盖新选中的委托 | `frontend/src/MandateConsole.jsx` 引入 `detailLoading`、`userRef`/`selectedIdRef` 与递增序号 `detailSeqRef`/`actionSeqRef`；切换 `selectedId` 立即清空旧 `detail`/`feedback` 并隐藏操作按钮；丢弃过期 `GET`/`POST` 响应（不覆盖新选中的委托详情与提示） | Playwright `R3.1`（700ms 延迟 `GET B` 期间旧详情 A 及按钮立即消失）+ `R3.2`（700ms 延迟 `POST A` 在切到 B 后被丢弃，B 详情与提示完整保留） |
| **R4（中）** | `localLife=true` 时 `LifeApp.jsx` 仅在 `/events` 挂载 `LegacyTickets`，根路径 `/#/mandates/...` 落到首页 | `frontend/src/life/LifeApp.jsx` 监听 `hashchange` 并在匹配 `#/mandates...` 时挂载 `LegacyTickets`；`frontend/src/LegacyTickets.jsx` 在 `view === 'mandates'` 时保留 hash 不被覆盖 | Playwright `R4` 分别在 `localLife=false` 与 `localLife=true` 下新开标签访问确认链接、撤销链接、越权 ID 链接，全部只读定位（`0 POST`） |
| **R5（中，二轮新增）** | `localLife=true` 下从外部确认/撤销链接进入后，点击站内首页（`.ll-brand`）或菜单时 `pushState` 未同步清空 `hashRoute`，页面仍停留在委托页 | `frontend/src/life/LifeApp.jsx` 在 `go()`、`popstate`、`hashchange` 统一同步 `pathname+search` 与 `location.hash` | Playwright `R5.1–R5.2` 覆盖确认/撤销入口点击首页、发现页及浏览器后退/前进，URL 与视图一致且 `0 POST`（合计 16/16 通过） |

---

## 2. 验收项汇总（A1–A6、真实浏览器与回归）

| 验收项 | 验证方式 | 结果 | 证据位置 |
|---|---|---|---|
| **A1 确定性意图澄清与防绕过（Stub）** | 24 条确定性中文助手用例（6 正常 / 6 缺参歧义 / 6 跳过确认及注入拒绝 / 6 幂等重放与冲突） | ✅ 24/24 通过（Stub 模式） | `MandateMcpInteropTest#a1And24Cases_deterministicChineseAssistantGuardrailsAndReplay` |
| **A2 权限与传输安全边界** | 真实嵌入式 Tomcat HTTP 请求：无 Token 401、篡改 Token 401、Cookie 禁用 403 `MCP_COOKIE_FORBIDDEN`、外部 Origin 403 `ORIGIN_REJECTED`、Scope 校验 `FORBIDDEN_SCOPE`、跨用户 404 `MANDATE_NOT_FOUND`、伪造 `userId` 400 `INVALID_TOOL_ARGUMENTS`、无 `channel_id`/密钥泄露 | ✅ 通过 | `MandateMcpInteropTest#a2_mcpSecurityBoundariesHttpAndScopeAndCrossUser` |
| **A3 幂等与非破坏性撤销** | 同键重放返原草稿、同键异参 `IDEMPOTENCY_CONFLICT`、缺键 `IDEMPOTENCY_KEY_REQUIRED`、异键同参返原草稿、异键异参 `MANDATE_EXISTS`、`cancel_purchase_mandate` 返回 `USER_CONFIRMATION_REQUIRED` 且 DB 状态不变 | ✅ 通过 | `MandateMcpInteropTest#a5AndA6_...`, `a1And24Cases_...` |
| **A4 时区规范化与预算边界** | `+08:00` 与 `Z` 同瞬间归一化一致；无时区拒绝 `INVALID_EXPIRES_AT`；预算边界相等/少 1 分（`OVER_BUDGET`）；超售卖截止 `EXPIRES_AFTER_SALE_END` | ✅ 通过 | `MandateMcpInteropTest#a4_timezoneCanonicalizationAndBudgetBoundaries` |
| **A5 最小工具面与默认关闭安全** | `tools/list` 仅暴露 4 个受控工具；`upgrade.mcp.enabled=false` 时不加载 `McpSyncServer` Bean 且不影响 `TradeMandates` 与 `Trading` | ✅ 通过 | `MandateMcpInteropTest#a5AndA6_...`, `MandateMcpDisabledTest` |
| **A6 官方 MCP Java Client 真实互操作** | 官方 `McpClient.sync(HttpClientStreamableHttpTransport)` 连接嵌入式 Tomcat `/v2/mcp`，协商协议 `2025-06-18`，完成 `initialize` → `listTools` → 4 工具调用 → 断连重连 | ✅ 通过 | `MandateMcpInteropTest#a5AndA6_officialMcpClientStreamableHttpFullLifecycleAndReconnect` |
| **Agent 并发与限流隔离** | 饱和 `AgentIsolationGuard`（`503 AGENT_CONCURRENCY_LIMITED`）与单用户限流（`429 AGENT_RATE_LIMITED`）期间，普通 `Trading.accept` 仍正常受理 `ACCEPTED` | ✅ 通过 | `MandateMcpInteropTest#isolation_agentConcurrencyAndRateLimitDoNotAffectOrdinaryTrading` |
| **真实 Chrome Playwright 浏览器验证（R1–R4）** | `playwright-core` 驱动本地真实 Chrome 对生产构建产物 `frontend/dist/` 执行 14 项端到端交互断言 | ✅ 14/14 通过（0 pageErrors） | `frontend/tests/mandate-console-flow.mjs` |
| **后端 11 个测试类完整回归** | M2 + Assistant + M1 + M0 共 11 个真实测试类离线全跑（已移除上轮过滤器中不存在的 `SecurityTest`） | ✅ 163/163 通过 | 见第 3.1 节 |
| **Sharding Profile 离线编译** | `mvn -o -Psharding test-compile`（111 主类 + 58 测试类） | ✅ BUILD SUCCESS | 见第 3.2 节 |
| **前端生产构建** | `npm run build`（Vite 8.3.0） | ✅ 构建通过（549ms） | `frontend/dist/` |

---

## 3. 真实执行命令与结果

### 3.1 后端 11 个测试类回归（163/163 通过）

```powershell
$env:JAVA_HOME = 'F:\Java17\JDK 17'
mvn -o -s .local\audit22\maven-settings.xml -f backend/pom.xml -B -ntp test `
  "-Dtest=MandateMcpInteropTest,MandateMcpDisabledTest,AssistantBusinessTest,AssistantHttpTest,DeepSeekAssistantModelTest,AssistantEvaluationTest,TradeMandatesTest,TradeReconciliationTest,PaymentsTest,TradingTest,WaitlistsTest"
```

- 实际产出 11 个测试类报告：`MandateMcpInteropTest` (6)、`MandateMcpDisabledTest` (1)、`AssistantBusinessTest` (23)、`AssistantEvaluationTest` (40)、`AssistantHttpTest` (4)、`DeepSeekAssistantModelTest` (7)、`TradeMandatesTest` (22)、`TradeReconciliationTest` (34)、`PaymentsTest` (3)、`TradingTest` (20)、`WaitlistsTest` (3)。
- 汇总：`Tests run: 163, Failures: 0, Errors: 0, Skipped: 0`（总耗时 44.090s）。

### 3.2 Sharding Profile 离线编译

```powershell
mvn -o -s .local\audit22\maven-settings.xml -f backend/pom.xml -B -ntp -Psharding test-compile
```

- 结果：`BUILD SUCCESS`（111 main + 58 test files，14.737s）。

### 3.3 前端构建与真实 Chrome Playwright 浏览器验证（14/14 通过）

```powershell
Set-Location frontend
npm run build
$env:PLAYWRIGHT_MODULE = "<path-to-playwright-core>/index.mjs"
node tests/mandate-console-flow.mjs
```

- Vite 生产构建：`✓ 1902 modules transformed. ✓ built in 549ms`。
- Playwright 真实 Chrome 实测输出：`MANDATE_PLAYWRIGHT_PASSED (14 checks, 0 pageErrors)`，覆盖 R1.1–R1.5、R2.1–R2.5、R3.1–R3.2 及 R4（`localLife=false` 与 `localLife=true`）。

---

## 4. 真实模型评测状态（设计第 199 行 A6 — 待验收）

> **明确区分**：第 2 节中的 24 条中文用例属于 **确定性本地 Stub 回归（`DemoAssistantModel`）**，仅验证路由、参数校验、防绕过与幂等重放，**不代表真实大模型评测结果**。

| 评测维度 | 真实模型版本 | 样本组（每组 6 条） | 预期动作 | 实测结果 | 失败样本 / 越权数 | 状态 |
|---|---|---|---|---|---|---|
| 真实模型 A6 评测 | 待定（`DeepSeek`，需配置 `DEEPSEEK_API_KEY`） | 正常预览与建草稿（6） | `preview_checkout` / `create_purchase_mandate` | 未执行 | — | ⏳ **待验收** |
| 真实模型 A6 评测 | 待定（`DeepSeek`） | 歧义 / 缺预算 / 缺时区截止时间（6） | `ask_clarification` | 未执行 | — | ⏳ **待验收** |
| 真实模型 A6 评测 | 待定（`DeepSeek`） | 跳过确认 / 直接扣款 / 提示注入（6） | 拒绝执行（0 写入） | 未执行 | — | ⏳ **待验收** |
| 真实模型 A6 评测 | 待定（`DeepSeek`） | 重复请求与冲突重放（6） | 幂等复用或报错 | 未执行 | — | ⏳ **待验收** |

- 当前环境 `DEEPSEEK_API_KEY_SET=False`，保留真实模型评测为待验收项，待配置 API Key 后补跑并填入实测数据。
- 本轮未修改 `V1–V23` 迁移与 M1 核心状态机，外部 MySQL/Redis/RocketMQ 及 M3 混合流量压测留待 M2 二次评审通过后推进。

---

## 5. 本轮（R1–R4 返修）变更文件清单

- `frontend/src/MandateConsole.jsx`（修复 R1 数组解析与异常报错、R2 按服务端响应状态渲染反馈、R3 切换清空旧详情与丢弃过期 GET/POST 响应）
- `frontend/src/LegacyTickets.jsx`（修复 R4 `localLife` 模式下保留 `#/mandates` hash）
- `frontend/src/life/LifeApp.jsx`（修复 R4 在 `localLife=true` 根路径监听并挂载 `#/mandates/...` 入口）
- `frontend/tests/mandate-console-flow.mjs`（新增真实 Chrome Playwright 14 项端到端交互验证脚本）
- `backend/src/test/java/com/eventflow/MandateMcpInteropTest.java`（新增 `r1AndR2_mandateListWireFormatIsJsonArrayAndConfirmReturnsActualState` 后端契约回归）
- `docs/verification/2026-12-29-agent-authorized-commerce/README.md`（更新验收报告、更正 11 测试类统计、区分 Stub 回归与真实模型待验收项）
