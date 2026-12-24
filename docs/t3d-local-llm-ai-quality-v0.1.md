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

依据 PGM:532「凡需要大面积人工填写或判断的……由 AI 先做预处理、人工复核调整后提交」、BSM:1634、规矩 98。`LocalLlmClient` 除服务质检外，另有 `available`（本机模型能不能用）与 `suggestJson`（给一段说明和已脱敏的文字，拿回一段 JSON）两个方法，供 AI 预填使用；现在接了六个场景：内部结算价目录，以及第十八批 GA 段第 888 条（2026-12-24）起的权限勾选、酒吧商品、库存物料、合同起草、证照录入。

- 与服务质检共用第 2 节的四个配置项，默认仍关闭，只连本机地址，不加新配置。超时也共用同一项：部署模型后按实测速度定；一次取的条数超时会自动减半。
- 每次输出上限 1024 个词元，防止模型答非所问时一直写到超时。
- 取不到结果时返回原因，不抛错：没开、地址不是本机、连不上、超时、返回码不对、不是约定的 JSON、请求被中断。
- 只给建议，不写任何业务数据，也不做决定；建议须经人逐条确认，再走原录入接口与原审批。
- 模型给的单选项不在可选范围里的不收。合同和证照的公司、店、日期由 `PartyNameMatcher` 与原文核对：名称须和档案一样且只对上一家（空白和全半角不计），日期须是原文写着的完整年月日，原句在原文里找不到的不给建议。
- 送模型前由 `PrefillTextRedactor` 隐去个人信息，分两档；占位写中文，因为隐去后的文字会显示在页面上。
  - 基本档：按第 4 节隐去手机号、证件号、邮箱、卡号；用全角数字写的、手机号用横线分段写的也认。岗位职责、菜单和货品清单用这一档，免得把「负责人员排班」「签字笔」当成人名。
  - 全套档：基本档之外，再按标签隐去人名、住址、账户，手机号用空格分段写的也认（菜单上用空格隔开的几列价格会长得一样，所以基本档不认）。内部结算价、合同和证照用这一档。隐到逗号、分号、句号、换行、日期或下一个标签为止，日期不跟着隐去。甲方、乙方、丙方、出租方、承租方、担保方、保证方、甲方代表、乙方代表、签约代表、法人、出租人、承租人、保证人、担保人、被保险人、投保人、受益人、持有人、持证人后面是公司或店（含酒吧、餐厅、酒楼、会所、工作室）的留着，是个人的隐去；是不是单位只看括号外面的字，姓名后面跟着证件号的照样隐去。这些称呼可以带「名称」和「（承租方）」这类括号，后面要有冒号或空白才算写的是谁。「甲　方：」「姓　名：」中间为了对齐加的空格先收掉再认。「商户名称」「租户名称」「客户名称」不当成银行户名。
  - 没带标签的人名认不出来，标签和名字不在同一行的也认不出，所以合同和证照的粘贴框写明先去掉个人姓名和住址。
- 模型给的理由截到 30 字，没有中文的写「没有写清理由」。
- 还没有用真实本机模型试过：每次送的条数（权限勾选 20 条，内部结算价、酒吧商品、库存物料 5 条，证照录入 4 条，合同起草 3 条）、输出上限 1024、默认超时 8 秒是否合适，要等模型部署打开后按实测定。
