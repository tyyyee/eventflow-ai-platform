# M2 工程说明：Agent 接入、受控 MCP Server 与可信确认页

- **阶段基线**：`db9aa17`（M1 二次评审通过版本）
- **开发分支**：`feat/m2-agent-mcp`
- **适用范围**：单库主链路（`upgrade.core32.enabled=false`）；默认关闭外部 MCP（`upgrade.mcp.enabled=false`），不影响 M0/M1 已验收状态机及普通购票链路。

## 1. 官方 MCP Java SDK 选型与离线依赖兼容性

本阶段优先选用官方 MCP Java SDK（`io.modelcontextprotocol.sdk`），并在编写业务代码前完成离线依赖与编译验证：

| 依赖坐标 | 版本 | 说明 |
|---|---|---|
| `io.modelcontextprotocol.sdk:mcp-core` | `0.14.0` | 提供 `McpServer.sync(...)`、`HttpServletStreamableServerTransportProvider`、`McpClient.sync(...)`、`HttpClientStreamableHttpTransport`；排除内部传递的 `mcp-json:0.14.0` |
| `io.modelcontextprotocol.sdk:mcp-json` | `0.17.0` | 匹配本地仓库离线包版本，提供 `McpJsonMapper` |
| `io.modelcontextprotocol.sdk:mcp-json-jackson2` | `0.17.0` | 复用 Spring Boot 3.3.5 自带 Jackson 2，避免引入 Spring AI 全家桶 |

- **传输协议**：Streamable HTTP（Servlet 端点 `/v2/mcp`，挂载于 `HttpServletStreamableServerTransportProvider`）
- **实测协商协议版本**：官方 `McpClient.sync` 与服务端 `McpSyncServer` 握手协商为 **`2025-06-18`**
- **兼容性**：默认 profile 与 `-Psharding` profile 均完成离线 `test-compile`，无依赖冲突。

## 2. 严格受控的 4 个工具与最小权限边界

站内票务助手（`AssistantTools`）与外部 MCP Server（`MandateMcpServer`）共用同一业务层 `MandateAgentTools`，**仅暴露以下 4 个受控工具**：

| 工具名 | 权限 Scope | 写副作用 | 核心边界 |
|---|---|---|---|
| `preview_checkout` | `mandate:read` | 无（只读） | 读取数据库权威价格、有效库存、售卖窗口、预算判定；不锁票、不保价 |
| `create_purchase_mandate` | `mandate:draft` | 仅创建 `PENDING_CONFIRM` 草稿 | 必须由可信调用方提供稳定幂等键（HTTP `Idempotency-Key` / `X-Idempotency-Key` 或 `_meta.idempotencyKey`，站内助手由 `sessionId + run.requestKey` 派生），绝不使用 `toolCallId` 或模型自由参数；不入候补队列、不建单、不扣款 |
| `cancel_purchase_mandate` | `mandate:cancel_entry` | 无（只读） | 校验本人归属后返回 `USER_CONFIRMATION_REQUIRED` 与站内撤销确认页入口 `/#/mandates/{id}?action=revoke`，绝不修改授权状态 |
| `query_payment_refund` | `mandate:read` | 无（只读） | 仅返回本人授权、候补、订单、模拟支付与退款状态；脱敏不暴露 `channel_id`、token 或凭证 |

**严禁暴露的接口**：`confirm`、真正写入的 `revoke`、`sandbox-receipt`、直接扣款、退款执行、SQL、任意 HTTP 或管理接口均未注册到 MCP 或助手工具列表。

## 3. MCP 传输层与身份安全隔离

`MandateMcpServer` 仅在 `upgrade.mcp.enabled=true` 且 `upgrade.core32.enabled=false` 时加载：

1. **认证隔离**：`Auth` 过滤器仅在 MCP 开启时放行 `/v2/mcp` 交给专用 `McpSecurityFilter` 处理，不复用浏览器会话。
2. **回环与 Origin 防护**：默认 `loopback-only=true` 拒绝非回环地址（`403 MCP_LOOPBACK_ONLY`）；校验 `Origin` 仅允许回环来源（`403 ORIGIN_REJECTED`）。
3. **禁止浏览器 Cookie**：携带 `life_session` Cookie 的请求即使同时带有合法 Bearer Token 也直接拒绝（`403 MCP_COOKIE_FORBIDDEN`）。
4. **短时受限 Token（`McpTokens`）**：HMAC-SHA256 签名，绑定 `aud=eventflow-mcp`、`uid`、`cid`、`scp` 与 TTL（默认 300s、上限 900s）；每个工具独立校验所需 Scope（缺失返回 `FORBIDDEN_SCOPE`）。
5. **参数白名单**：所有工具 Schema 声明 `additionalProperties: false`，服务端再次校验字段白名单，拒绝 `userId`、`confirmed`、`status` 等越权字段（`400 INVALID_TOOL_ARGUMENTS`）。

## 4. 站内可信确认页（`MandateConsole`）

- 路由：`/#/mandates`、`/#/mandates/{id}`、`/#/mandates/{id}?action=revoke`。
- **打开即只读**：页面挂载后仅请求 `GET /v2/account/purchase-mandates` 与 `GET /v2/account/purchase-mandates/{id}`，**绝不在加载时自动确认或自动撤销**。
- **权威信息展示**：直接展示服务端数据库返回的活动名称、数量（1 张）、币种（CNY）、预算上限、当前票价、精确截止时间（`Asia/Shanghai` + `UTC`）、风险须知及分离状态（授权/候补/订单/模拟支付/模拟退款，`VERIFYING` 明确提示“支付结果核实中”）。
- **本人显式操作**：确认与撤销必须由本人登录状态下手动点击，携带 `X-CSRF-Token` 与乐观锁 `version` 提交至 M1 已验收的 `/v2/account/purchase-mandates/{id}/confirm|revoke`。

## 5. Agent 资源隔离（`AgentIsolationGuard`）

为防止 Agent/MCP 流量或慢模型调用挤占普通购票链路，新增独立隔离保护：

- 三条独立并发信号量与每分钟限流窗口：`TOOL_QUERY`（默认并发 8、30 次/分）、`TOOL_DRAFT`（默认并发 4、10 次/分）、`MODEL_INFERENCE`（默认并发 4、15 次/分）。
- 获取并发槽位采用 100ms fail-fast 超时；触发限流返回 `429 AGENT_RATE_LIMITED`，并发打满返回 `503 AGENT_CONCURRENCY_LIMITED`。
- Micrometer 指标仅使用有界标签 `lane` + `outcome`，禁止写入 `userId` / `authorizationId` 等高基数字段。
- 普通 `Trading` 链路完全不经过 `AgentIsolationGuard`，在 Agent 并发打满时仍可正常受理。
