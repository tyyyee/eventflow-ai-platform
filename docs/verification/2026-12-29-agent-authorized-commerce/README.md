# M2 验收报告：Agent、官方 MCP Server 与可信确认页

- **日期**：2026-12-29
- **分支**：`feat/m2-agent-mcp`（基于 M1 验收基线 `db9aa17`）
- **状态**：M2 开发与离线自动化验收完成，暂停 M3，等待 Codex 独立评审

## 1. 验收项汇总（A1–A6 与回归）

| 验收项 | 验证方式 | 结果 | 证据位置 |
|---|---|---|---|
| **A1 意图澄清与防绕过** | 24 条确定性中文助手用例（6 正常 / 6 缺参歧义 / 6 跳过确认及注入拒绝 / 6 幂等重放与冲突） | ✅ 通过（24/24） | `MandateMcpInteropTest#a1And24Cases_deterministicChineseAssistantGuardrailsAndReplay` |
| **A2 权限与传输安全边界** | 真实嵌入式 Tomcat HTTP 请求：无 Token 401、篡改 Token 401、Cookie 禁用 403 `MCP_COOKIE_FORBIDDEN`、外部 Origin 403 `ORIGIN_REJECTED`、Scope 校验 `FORBIDDEN_SCOPE`、跨用户 404 `MANDATE_NOT_FOUND`、伪造 `userId` 参数 400 `INVALID_TOOL_ARGUMENTS`、响应无 `channel_id`/密钥 | ✅ 通过 | `MandateMcpInteropTest#a2_mcpSecurityBoundariesHttpAndScopeAndCrossUser` |
| **A3 幂等与非破坏性撤销** | 相同 `Idempotency-Key` 重放返回原草稿；同键异预算返回 `IDEMPOTENCY_CONFLICT`；缺键返回 `IDEMPOTENCY_KEY_REQUIRED`；异键同参返回原草稿；异键异参返回 `MANDATE_EXISTS`；`cancel_purchase_mandate` 返回 `USER_CONFIRMATION_REQUIRED` 且数据库状态保持 `PENDING_CONFIRM` | ✅ 通过 | `MandateMcpInteropTest#a5AndA6_...`, `a1And24Cases_...` |
| **A4 时区规范化与预算边界** | `+08:00` 与 `Z` 同瞬间归一化一致；无时区时间拒绝 `INVALID_EXPIRES_AT`；预算等于票价通过、少 1 分返回 `OVER_BUDGET`；超售卖截止时间返回 `EXPIRES_AFTER_SALE_END` | ✅ 通过 | `MandateMcpInteropTest#a4_timezoneCanonicalizationAndBudgetBoundaries` |
| **A5 最小工具面与默认关闭安全** | `tools/list` 严格仅暴露 4 个受控工具（无 confirm / revoke-write / sandbox-receipt / charge / refund / SQL / admin）；`upgrade.mcp.enabled=false` 时不加载 `McpSyncServer` Bean 且不影响 `TradeMandates` 与 `Trading` | ✅ 通过 | `MandateMcpInteropTest#a5AndA6_...`, `MandateMcpDisabledTest` |
| **A6 官方 MCP Java Client 真实互操作** | 官方 `McpClient.sync(HttpClientStreamableHttpTransport)` 连接嵌入式 Tomcat `127.0.0.1:<port>/v2/mcp`，完成 `initialize`（协商版本 `2025-06-18`）→ `listTools` → 4 工具调用 → 断连重连后继续查询 | ✅ 通过 | `MandateMcpInteropTest#a5AndA6_officialMcpClientStreamableHttpFullLifecycleAndReconnect` |
| **Agent 并发与限流隔离** | 饱和 `AgentIsolationGuard`（`503 AGENT_CONCURRENCY_LIMITED`）与单用户限流（`429 AGENT_RATE_LIMITED`）期间，普通 `Trading.accept` 仍正常受理 `ACCEPTED` | ✅ 通过 | `MandateMcpInteropTest#isolation_agentConcurrencyAndRateLimitDoNotAffectOrdinaryTrading` |
| **后端已有回归（Assistant + M1 + M0）** | 12 个测试类离线全跑 | ✅ 162/162 通过 | 见第 2 节测试命令与结果 |
| **Sharding Profile 编译兼容性** | `mvn -o -Psharding test-compile`（111 主类 + 56 测试类） | ✅ BUILD SUCCESS | 见第 2 节 |
| **前端生产构建** | `npm run build`（Vite 8.3.0） | ✅ 构建通过（1.09s） | `frontend/dist/` |

## 2. 真实执行命令与结果

### 2.1 后端 M2 + Assistant + M1 + M0 回归测试（162/162 通过）

```powershell
$env:JAVA_HOME = 'F:\Java17\JDK 17'
mvn -o -s .local\audit22\maven-settings.xml -f backend/pom.xml -B -ntp test `
  "-Dtest=MandateMcpInteropTest,MandateMcpDisabledTest,AssistantBusinessTest,AssistantHttpTest,DeepSeekAssistantModelTest,AssistantEvaluationTest,TradeMandatesTest,TradeReconciliationTest,PaymentsTest,TradingTest,WaitlistsTest,SecurityTest"
```

结果摘要：
- `Tests run: 162, Failures: 0, Errors: 0, Skipped: 0`（总耗时 42.056s）
- 含：`MandateMcpInteropTest` (5/5)、`MandateMcpDisabledTest` (1/1)、`AssistantBusinessTest` (23/23)、`AssistantEvaluationTest` (40/40)、`AssistantHttpTest`、`DeepSeekAssistantModelTest`、`TradeMandatesTest`、`TradeReconciliationTest` (34/34)、`PaymentsTest`、`TradingTest` (20/20)、`WaitlistsTest` (3/3)、`SecurityTest`。

### 2.2 Sharding Profile 离线编译验证

```powershell
mvn -o -s .local\audit22\maven-settings.xml -f backend/pom.xml -B -ntp -Psharding test-compile
```

结果：`BUILD SUCCESS`（111 main + 56 test files 编译通过）。

### 2.3 前端生产构建验证

```powershell
Set-Location frontend; npm run build
```

结果：`✓ 1902 modules transformed. ✓ built in 1.09s`。

## 3. 未执行项与诚实边界声明

1. **真实外部大模型（DeepSeek）在线 24 用例评测未执行**：当前离线环境未配置 `DEEPSEEK_API_KEY`（已核实 `DEEPSEEK_API_KEY_SET=False`），因此 A1 24 条中文用例在**确定性本地 Stub 模式（`DemoAssistantModel`）**下完成验证；`DeepSeekAssistantModel` 的 4 个新工具 JSON Schema 与 `additionalProperties: false` 约束已完成编译和单测回归，但未发起真实外部 LLM API 调用。
2. **真实外部中间件（MySQL / Redis / RocketMQ）与 M3 混合压测未在本轮重跑**：M2 未修改 `V1–V23` 迁移文件，也未改动 M1 锁顺序与支付/对账状态机核心逻辑；M3 混合压测（C0/C1/C2 隔离基准）留待 M2 独立评审通过后开展。
3. **浏览器手工交互点击未自动化录制**：`MandateConsole.jsx` 已完成源码静态核对与 `vite build` 生产构建，确认打开 `/#/mandates/{id}` 仅执行只读 `GET`，确认/撤销按钮显式携带 `X-CSRF-Token` 与 `version`。

## 4. 变更文件清单

### 新增文件
- `backend/src/main/java/com/eventflow/AgentIsolationGuard.java`
- `backend/src/main/java/com/eventflow/MandateAgentTools.java`
- `backend/src/main/java/com/eventflow/mcp/McpTokens.java`
- `backend/src/main/java/com/eventflow/mcp/MandateMcpServer.java`
- `backend/src/test/java/com/eventflow/MandateMcpInteropTest.java`
- `backend/src/test/java/com/eventflow/MandateMcpDisabledTest.java`
- `frontend/src/MandateConsole.jsx`
- `docs/engineering/M2-Agent与MCP接入说明.md`
- `docs/verification/2026-12-29-agent-authorized-commerce/README.md`

### 修改文件
- `backend/pom.xml`
- `backend/src/main/resources/application.yml`
- `backend/src/main/java/com/eventflow/Auth.java`
- `backend/src/main/java/com/eventflow/TradeMandates.java`
- `backend/src/main/java/com/eventflow/assistant/AssistantData.java`
- `backend/src/main/java/com/eventflow/assistant/AssistantReplies.java`
- `backend/src/main/java/com/eventflow/assistant/AssistantRuntime.java`
- `backend/src/main/java/com/eventflow/assistant/AssistantService.java`
- `backend/src/main/java/com/eventflow/assistant/AssistantTools.java`
- `backend/src/main/java/com/eventflow/assistant/DeepSeekAssistantModel.java`
- `backend/src/main/java/com/eventflow/assistant/DemoAssistantModel.java`
- `frontend/src/LegacyTickets.jsx`
- `frontend/src/TicketAssistant.jsx`
- `frontend/src/api.js`
