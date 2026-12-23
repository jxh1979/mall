# T3-D1 Local LLM AI Quality Slice V0.1

> 定位（2026-06-30）：本文档是业务 HTML『经营分析/服务质检』的技术实现选项（本地 LLM），非 HTML 新增业务能力；属可选增强、非 P0 核心。

Machine marker: T3D_LOCAL_LLM_AI_QUALITY_READY
Machine marker: LOOPBACK_ONLY_LLM
Machine marker: AI_OUTPUT_NO_AUTO_DECISION

## 1. Scope

T3-D1 enables a safe local model suggestion path on host 160. The backend calls only a loopback OpenAI-compatible local model endpoint and stores the output as AI quality task/result records.

This slice does not start the future independent Python AI service. It does not perform automatic decisions.

## 2. Runtime boundary

Default configuration:

- complex.analytics.local-llm.enabled=false
- complex.analytics.local-llm.base-url=http://127.0.0.1:1234/v1
- complex.analytics.local-llm.model=local-model
- complex.analytics.local-llm.timeout=PT8S

Allowed model serving options after manual ops setup:

- LM Studio OpenAI-compatible local server
- llama.cpp server with OpenAI-compatible endpoint
- Ollama OpenAI-compatible endpoint if bound to loopback only

The adapter rejects or degrades non-loopback base URLs. Do not expose this model endpoint to LAN or internet in T3-D1.

## 3. API

Endpoint:

POST /api/v1/analytics/ai-quality/local-llm-suggestions

Governance:

- Permission: analytics.risk_alert.manage
- Auth context: staff-token
- Idempotency: required
- Success event: analytics.ai_quality.local_llm_suggestion.created
- Failure event: analytics.ai_quality.local_llm_suggestion.failed

## 4. Data handling

Before invoking the local model, backend redacts:

- phone number -> [PHONE_REDACTED]
- ID card-like value -> [ID_REDACTED]
- email -> [EMAIL_REDACTED]
- card-like number -> [CARD_REDACTED]

The model input is truncated to 4000 characters. Request source_text is capped at 12000 characters.

## 5. No automatic decision rule

AI output is only an operational suggestion. It must not directly change payment, refund, ticket verification, punishment, commission, contract, inventory, or device state.

If the model is disabled, unavailable, times out, returns invalid JSON, or has confidence below 0.60, the response must require manual review.

## 6. Verification

Run:

- npm run verify:t3d-local-llm-ai-quality
- npm run test:backend -- -Dtest=AnalyticsServiceTests,AnalyticsControllerTests,AnalyticsJdbcIntegrationTests
- npm run verify:p0-contract
- npm run verify:security-baseline

## 7. Production note

T3-D1 is not a production AI decision engine. Production use still requires model runtime runbook, capacity test, prompt/version governance, manual review SOP, monitoring, and data compliance review.

## 8. 通用建议方法（第十八批 FR 段第 888 条 888-R1，2026-12-23）

依据 PGM:532「凡需要大面积人工填写或判断的……由 AI 先做预处理、人工复核调整后提交」、BSM:1634、规矩 98。`LocalLlmClient` 除服务质检外，另有 `available`（本机模型能不能用）与 `suggestJson`（给一段说明和已脱敏的文字，拿回一段 JSON）两个方法，供 AI 预填使用；现在只接了内部结算价目录一处。

- 与服务质检共用第 2 节的四个配置项，默认仍关闭，只连本机地址，不加新配置。超时也共用同一项：部署模型后按实测速度定；一次取的条数超时会自动减半。
- 每次输出上限 1024 个词元，防止模型答非所问时一直写到超时。
- 取不到结果时返回原因，不抛错：没开、地址不是本机、连不上、超时、返回码不对、不是约定的 JSON、请求被中断。
- 只给建议，不写任何业务数据，也不做决定；建议须经人逐条确认，再走原录入接口与原审批。
- 送模型前由 `PrefillTextRedactor` 按标签隐去人名、住址、账户，再按第 4 节隐去手机号、证件号、邮箱、卡号；占位写中文，因为隐去后的文字会显示在页面上。没带标签的人名认不出来。
- 模型给的理由截到 30 字，没有中文的写「没有写清理由」。
- 还没有用真实本机模型试过：每批 5 条、输出上限 1024、默认超时 8 秒是否合适，要等模型部署打开后按实测定。
