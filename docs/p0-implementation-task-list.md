# 综合体管理系统 P0 实施任务清单

> **口径修订（2026-08-06 R10）：「场次容量」已废止**——BSM「容量控制」条 明确「**只按单个游乐项目的实时在玩人数控制容量，不再按场次/时段或点位/设备另设容量；排队人数不占用容量**」（DEC-R5-2026-08-04-04；R8 用户裁决 D-02）。本文原「场次容量」一律改称「**项目容量（实时在玩人数）**」；双阈值不变（运营容量软上限告警放行、安全容量硬上限阻断并自动停运）。仍按场次/时段或点位/设备维度罗列的页面、接口、组件与字段只作历史结构参考，容量口径一律以本条为准，相关字段待代码轮下线，期间不得据以新增受控维度。

> **口径修订（2026-08-06 R10）：「人工放行」已废止**——ENUM「核销记录状态」条 明确「**系统不提供人工放行：核销要么成功、要么拒绝或失败，任何岗位、任何权限都不能以人工方式让一笔不满足规则的核销通过**」（DEC-CFG-2026-08-03-12 / DEC-R6-08）。本文原有的「人工放行」取值、端点、按钮、指标、权限点与复核类型**一律废止**，废止处就地标注「原含『人工放行』，已废止·见文首口径」；已实现的端点、权限点与状态取值待代码轮下线，期间不得新增调用、不得新写入。**注意**：合同或基础定义违规被卡住后「由更高级审核放行」的准入场景仍然存在，那是准入阻断的升级放行，与核销域无关，不得回读为「可以人工放行一笔核销」。

本文档用于把现有开发设计文档转换为可直接分派、编码和验收的 P0 任务。

P0 目标不是一次性做完整系统，而是先完成“可登录、可配置、可出票、可核销、可经营、可留痕、可部署、可查看风险”的最小运营闭环。

## 1. 输入文档

| 文档 | 用途 |
| --- | --- |
| `docs/system-development-spec.md` | 总体开发规格和模块边界 |
| `docs/java-backend-platform-foundation-development-design.md` | Java 后端、平台地基、数据库迁移、事件中心 |
| `docs/open-platform-security-auth-development-design.md` | 开放平台、安全鉴权、动态地址、调用审计 |
| `docs/ticketing-pass-entitlement-development-design.md` | 票务、通票、权益、核销、结算 |
| `docs/customer-app-miniapp-development-design-v0.1.md` | 客人 App/小程序、登录、购票、订台、二维码、积分摘要页面与 API 映射；积分兑换独立接口和页面进入 P1 |
| `docs/frontend-admin-development-design.md` | 管理后台页面、路由、菜单、权限、API 映射 |
| `docs/android-device-terminal-development-design.md` | Android 设备终端、扫码、离线缓存、设备管理 |
| `docs/bar-operations-development-design.md` | 酒吧桌台、点单、账单、商品、库存留痕 |
| `docs/supply-chain-inventory-development-design-v0.1.md` | 供应商、供应合同、采购周期、库房、库存、存酒和物品追踪 |
| `docs/operation-traceability-and-terminal-switch-prd-v0.1.md` | 全链路留痕、责任链、物品追踪码与终端开关 |
| `docs/amusement-operations-development-design.md` | 游乐项目、场次、容量、核销、巡检、事故 |
| `docs/third-party-integration-development-design.md` | 餐饮、零售、机器人、视频、企业微信、设备接入 |
| `docs/data-risk-ai-development-design.md` | 指标、看板、风控、差异、AI 质检 |
| `docs/business-entity-binding-development-design-v0.1.md` | 经营对象、运营主体、合同主体、结算主体唯一绑定的数据模型、流程和验收 |
| `docs/finance-ar-ap-ledger-development-design-v0.1.md` | P0 完整应收应付台账的数据模型、流程、状态机和验收 |
| `docs/p0-operation-permission-matrix-v0.1.md` | P0 操作权限矩阵、权限模板、临时授权、单次有效和高风险权限审批留痕 |
| `docs/p0-action-event-evidence-matrix-v0.1.md` | P0 操作事件、证据、复核和敏感访问留痕矩阵 |
| `docs/p0-end-to-end-acceptance-and-edge-cases-v0.1.md` | P0 端到端验收标准与边界用例 |
| `docs/p0-api-contract-pack-v0.1.md` | P0 API 契约基线，统一路径、鉴权、响应、错误码、幂等、Webhook 和接口目录 |
| `docs/p0-coding-entry-pack-v0.1.md` | P0 编码、联调、测试和供应商 mock 的统一入口包 |
| `docs/p0-first-coding-package-v0.1.md` | P0 首批编码包，定义首批包结构、统一响应、Flyway、权限模板、事件审计、主体绑定、应收应付和生产前置台账 |
| `docs/production-readiness-implementation-ledger-template-v0.1.md` | 生产前置资料实施台账模板，统一 MDM、支付、NAS、密钥、人脸年龄核验、企业微信、第三方供应商、160 和安全基线资料状态 |
| `docs/formal-security-baseline-generation-task-v0.1.md` | 正式安全基线生成任务，定义触发条件、输入、输出、阻断规则和验收标准 |
| `docs/openapi/openapi-p0.yaml` / `docs/openapi/openapi-p0.json` | P0 机器可读接口契约，后端 springdoc、前端 SDK/mock、Android/一体机联调和接口自动化共同对齐 |
| `docs/p0-openapi-operation-acceptance-matrix-v0.1.md` | 181 个 P0 operation 的权限、认证上下文、终端、幂等、事件和验收矩阵 |
| `docs/p0-openapi-contract-closure-appendix-v0.1.md` | 181 个 P0 operation 到任务簇、权限、事件、终端和样例准入的追溯附录；作为 SDK/mock、接口自动化和供应商联调的同步闸口 |
| `docs/code-contract-difference-and-migration-audit-v0.1.md` | 旧 TypeScript/Fastify/SQLite 原型、旧 Web/Android 路径与正式 Java/OpenAPI 契约的迁移闸口 |
| `docs/p0-user-story-map-and-sprint-slices-v0.1.md` | P0 用户故事地图与迭代切片，按角色、业务旅程和验收标准拆分开发故事 |
| `docs/p0-task-api-permission-event-acceptance-map-v0.1.md` | P0 任务、接口、权限、事件和验收标准逐行映射 |
| `docs/amusement-p0-safety-inspection-spec-v0.1.md` | 游乐 P0 开放前阻断式安全巡检、严重项暂停、整改复检和主管恢复闭环 |
| `docs/third-party-supplier-integration-kit-v0.1.md` | 供应商未确定前的接口预留、适配器、字段映射占位、对账和异常补偿策略 |
| `docs/server-160-runbook-v0.2.md` | 160 服务器部署、备份、Nginx、日志、监控、回滚 |
| `docs/final-open-decisions-and-owner-checklist-20260610.md` / `docs/master-roadmap.md` | 承接已归档市场基准与对抗式审计结论；用于识别 P0 前置、P0 预留和 P1/P2 增强项，不直接扩大 P0 编码范围 |

## 1.1 AI-ready 任务准入规则

每个 P0 任务进入编码前，必须同时满足以下四件套。未满足时不得标记为“可开发”。

| 准入项 | 最低要求 | 事实源 |
|---|---|---|
| 反模式排除 | 不得使用旧 TypeScript/Fastify/SQLite 原型、旧 `/api/admin/*`、旧 `/api/mobile/*`、旧 `/api/customer/*`、旧 `/api/bar/*`、旧 `/api/integration/*` 路径；不得恢复 `apps/api` 旧运行脚本；不得使用 `GenericWrite`、`ClientPlaceholderRequest` 或通用对象作为正式写接口请求体；客户端不得裸发与 OpenAPI requestBody 不一致的旧字段名；进入 P0 契约验收前必须通过 `npm run verify:p0-contract`，其展开包含 `verify:openapi`、`verify:openapi-examples`、`verify:operation-matrix`、`verify:openapi-closure`、`verify:client-routes`、`verify:client-openapi` 和 `verify:client-payload`；进入完整 P0 验收前还必须按环境状态通过 `npm run verify:p0-web`、`npm run verify:p0-env` 和 `npm run verify:p0` | `p0-coding-entry-pack-v0.1.md`、`code-contract-difference-and-migration-audit-v0.1.md`、`p0-api-contract-pack-v0.1.md`、`openapi/openapi-p0.yaml`、`p0-openapi-contract-closure-appendix-v0.1.md` |
| 测试用例 | 必须能映射到 Given/When/Then、operation 验收矩阵、OpenAPI 追溯附录、端到端验收或专项权限/留痕验收；没有验收映射的任务不得进入完成判定 | `p0-openapi-operation-acceptance-matrix-v0.1.md`、`p0-openapi-contract-closure-appendix-v0.1.md`、`p0-end-to-end-acceptance-and-edge-cases-v0.1.md`、`p0-user-story-map-and-sprint-slices-v0.1.md` |
| 错误处理 | 写接口必须覆盖参数错误、无权限、数据范围不匹配、状态冲突、幂等冲突、第三方不可用、支付/库存/核销失败和人工复核路径 | `p0-api-contract-pack-v0.1.md`、`p0-action-event-evidence-matrix-v0.1.md` |
| 精确引用 | 任务必须引用当前有效文档、OpenAPI exact path、operationId、追溯附录条目、权限码和事件名；不得使用“接口待定”“路径同上”“见相关文档”等模糊写法 | `00-current-effective-document-entry-v0.1.md`、`openapi/openapi-p0.json`、`p0-openapi-contract-closure-appendix-v0.1.md`、`p0-task-api-permission-event-acceptance-map-v0.1.md` |

> 本段规则已归口至 `docs/scope-wide-coding-rule-canonical-V0.01.md` §B-02，本文不再重复记载。
## 3. 任务编号规则

| 前缀 | 模块 |
| --- | --- |
| CP | 首批编码包执行单元 |
| BE | Java 后端与平台地基 |
| DB | 数据库迁移 |
| AUTH | 账号、权限、安全鉴权 |
| TKT | 票务、通票、权益、核销、结算 |
| BAR | 酒吧运营 |
| SUP | 供应链库存（供应商/供应合同/采购/库房/库存/存酒/追踪码） |
| AMU | 游乐运营 |
| INT | 第三方集成 |
| DATA | 数据分析、风控、AI 质检 |
| GOV | 平台治理增强（主体绑定、合同准入、治理复核） |
| FIN | 财务经营与应收应付 |
| PTS | 会员积分引擎（入账/兑换扣库存/过期清零，2026-06-08 三轮收口新增，critic2-1/7） |
| CMP | 合规批处理（个人信息到期处置/撤回同意级联，2026-06-08 三轮收口新增，critic2-7） |
| CUST | 客人 App/小程序接口与页面（登录/购票/订台/二维码/积分摘要；积分兑换独立接口和页面 P1） |
| FE | 管理后台前端 |
| AND | Android 终端 |
| OPS | 160 运维部署 |
| SEC | 正式安全基线 |
| QA | 联调、测试、验收 |

## 4. P0 里程碑

| 里程碑 | 目标 | 完成标准 |
| --- | --- | --- |
| M0 | 项目骨架与数据库可运行 | 后端、前端、数据库、160 基础部署链路可启动；首批编码包 CP-BE/CP-DB/CP-AUTH/CP-EVT/CP-GOV/CP-FIN/CP-OPS 可分派 |
| M1 | 平台地基闭环 | 商户、门店、区域、账号、角色、权限、事件、业务过程留痕、终端开关可管理 |
| M2 | 票务核销与客人端闭环 | 可建票种、配置权益、出票、扫码核销、查询记录；客人端可登录、购票、查票、展示在线防伪二维码 |
| M3 | 酒吧、供应链和游乐 P0 业务闭环 | 订台定金、桌台点单、最低消费、销售归属、服务责任、供应商/供应合同/采购/库房、酒水追踪码、交接留痕、客人存酒、游乐项目容量（实时在玩人数）、业务核销和事件留痕可用（原称「场次容量」，已废止·见文首口径） |
| M4 | 终端与第三方预留接口闭环 | Android 扫码核销和物品交接扫码可用，第三方预留接口可访问 |
| M5 | 看板、风控、部署验收 | 经营总览、风险预警、备份、日志、回滚和验收通过 |

## 4.1 首批编码包执行映射

首批编码不再按“哪个模块先想起来就先写”的方式推进，统一按 `p0-first-coding-package-v0.1.md` 执行。下表只做任务清单映射，详细验收以首批编码包为准。

| 首批包编号 | 对应任务 | 优先级 | 完成后允许进入 |
|---|---|---|---|
| CP-BE-001 | BE-001 | P0 | 正式模块包开发 |
| CP-BE-002 | BE-002、BE-003 | P0 | Controller、接口测试、客户端联调 |
| CP-DB-001 | DB-001、DB-002、DB-004、DB-016、DB-017、DB-018、DB-019 | P0 | 权限、主体绑定、应收应付、卡座提成和生产前置表组 |
| CP-AUTH-001 | AUTH-002、AUTH-009 | P0 | 权限模板、临时授权、单次有效和最终权限计算 |
| CP-EVT-001 | BE-004、DB-004 | P0 | 写接口审计、证据索引和高风险复核 |
| CP-GOV-001 | GOV 主体绑定相关任务、DB-016 | P0 | 合同、权限、结算和看板引用统一主体绑定 |
| CP-FIN-001 | FIN-001、DB-017 | P0 | P0 完整应收应付台账 |
| CP-OPS-001 | OPS/QA 生产前置相关任务、OpenAPI 生产前置 operations | P0 | 生产前置资料台账、准入检查和阻断原因输出 |
| CP-QA-001 | QA-009、160 Runbook 验证链 | P0 | 首批正式化后继续保持 `verify:p0-contract` 和 `complex-verify-p0.sh` 通过 |

## 5. 后端与平台地基

| 编号 | 任务 | 产出 | 依赖 | 验收标准 |
| --- | --- | --- | --- | --- |
| BE-000 | P0-0 正式后端工程准入 | `backend/` Java 21 + Spring Boot 4.x + Maven + PostgreSQL + Flyway + springdoc-openapi 工程骨架；不得以 `apps/api` TypeScript/Fastify/SQLite 原型替代；旧 `apps/api` 脚本保持阻断 | 无 | 以 160 验收环境为准完成实跑：Java 21 可用；Maven 依赖解析通过；Spring Boot 4.x 与 `spring-boot-starter-webmvc` 启动成功；健康检查和版本接口可访问；PostgreSQL 可连接；Flyway baseline 可执行；springdoc/OpenAPI 页面可访问并能输出运行时契约；本地环境可选但不得替代 160 验收；未完成前不得把任一业务域标记为正式并行开发完成 |
| BE-001 | 补齐 Java 后端模块包结构 | 领域模块包结构、配置分层、统一异常和基础包命名 | BE-000 | 本地可启动，健康检查返回正常；包结构可承接平台、票务、酒吧、库存、游乐、财务、证据和第三方适配模块 |
| BE-002 | 建立统一接口规范 | 返回结构、错误码、分页、幂等、异常处理；以 `p0-api-contract-pack-v0.1.md` 为准 | BE-001 | 所有 P0 API 使用统一格式，写操作具备幂等规则 |
| BE-003 | 建立 P0 OpenAPI 契约和文档输出 | 编码前先产出 `openapi-p0.yaml/json` 契约草案，编码后由 springdoc-openapi 输出并与契约草案比对 | BE-001, BE-002 | 160 部署后可访问接口文档；路径、权限、错误码、幂等、Webhook 与契约基线一致；契约差异不得带入联调 |
| BE-004 | 建立审计与事件写入服务 | 事件写入接口、操作审计接口、业务过程步骤写入接口 | DB-004, DB-010 | 关键操作可写入事件表，订单、服务和异常能形成过程时间线 |
| BE-005 | 建立租户/主体上下文 | 平台、商户、门店、区域数据范围上下文 | AUTH-002 | 不同角色只能访问授权范围 |
| BE-006 | 建立后台基础 CRUD 服务 | 商户、门店、区域、点位、员工账号 | DB-002 | 前端可完成基础资料维护 |
| BE-007 | 建立终端能力开关服务 | 终端启动能力查询、端/模块启停、访问拒绝留痕 | DB-009, AUTH-002 | 任一端关闭后无法执行对应业务动作 |

## 6. 数据库迁移

| 编号 | 任务 | 产出 | 依赖 | 验收标准 |
| --- | --- | --- | --- | --- |
| DB-001 | 创建 Flyway 迁移目录和基线 | V001 初始化脚本 | BE-001 | 空库可自动建表 |
| DB-002 | 落地平台地基表 | 商户、门店、区域、点位、用户、角色、权限、数据范围 | DB-001 | 基础资料 API 可读写 |
| DB-003 | 落地票务权益表 | 票种、权益模板、权益实例、核销、结算明细 | DB-001 | 出票和核销数据可持久化 |
| DB-004 | 落地事件与审计表 | 事件、时间线、操作审计、调用审计 | DB-001 | 任一业务操作可查询事件 |
| DB-005 | 落地酒吧 P0 表 | 酒吧门店、桌台、商品、订单、账单、库存流水 | DB-001 | 酒吧订单和库存留痕可记录 |
| DB-006 | 落地游乐 P0 表 | 项目、规则、场次、项目容量（实时在玩人数）、核销、巡检模板、巡检项、巡检记录、整改复检、恢复开放审批 （原含「人工放行」表，已废止·见文首口径） | DB-001 | 游乐核销、容量、安全巡检阻断、整改复检和主管恢复审批可查询 |
| DB-007 | 预留第三方接口字段和开放应用表 | 复用 open_apps、api_call_logs、audit_events 字段，不新增真实供应商业务表 | DB-001 | 后续第三方接入可挂载到开放应用和事件中心 |
| DB-008 | 落地指标和风控 P0 表 | 指标定义、事实事件、指标快照、风控规则、风险预警 | DB-001 | 看板和预警可读取 |
| DB-009 | 落地追踪码、交接记录和终端开关表 | inventory_trace_codes、operation_handover_records、terminal_capability_switches | DB-001, DB-004 | 物品交接和端开关可持久化并关联事件 |
| DB-010 | 落地业务过程和服务责任表 | business_process_instances、business_process_step_records、service_responsibility_records | DB-004 | 订单获取、销售归属、卡座服务、异常首响可形成时间线 |
| DB-011 | 落地 PIPL 同意记录表 `consent_records`（修订说明 2026-06-07 收口新增，C2/critic-1） | consent_version/consent_time/consent_scope/consent_subject_id/consent_channel/is_sensitive_consent + project_id + 软删除/审计字段；同意撤回配 withdrawn_at | DB-001, DB-012 | 客人端 `POST /api/v1/customer/consents` 有落点；收集个人信息前的同意可写入并举证；撤回同意可级联；`consent_records` 仅为表名，不作为 API 路径 |
| DB-012 | 落地游客/会员主表 `customers`（修订说明 2026-06-07 收口新增，critic-3） | 手机号（唯一/脱敏）、openid 多端映射、会员等级、project_id、注册同意关联、实名状态、软删除/审计字段 | DB-001 | 票务/酒吧/风控/事件中心的 customer_id 外键有落点；App/小程序同手机号关联同一身份 |
| DB-013 | 落地会员积分底层表（修订说明 2026-06-07 收口新增，critic-4/pass-1） | points_accounts（余额/等级/customer_id/project_id）、points_ledger（明细类型 earn/deduct/redeem_consume/expire/adjust）、points_rules（含积分有效期/过期清零规则字段，pass-7/critic-10）、point_gifts（可兑换礼物/库存/上下架）、point_redemptions（兑换扣库存联动 supply-chain）+ 软删除/审计 | DB-001, DB-012, DB-005 | 会员积分余额/明细/礼物/兑换可持久化；客人端 `GET /api/v1/customer/points` 有落点；兑换可扣库存，明细和兑换独立接口进入后续 OpenAPI 扩展 |
| DB-014 | 在票务权威退款表 `refund_orders` 补退款资金流向字段（修订说明 2026-06-07 收口新增；2026-06-08 三轮收口改名+补字段，critic-6/A5b/R2/fix2-conflict-1/3、project-id-1） | 在 `refund_orders`（ticketing settlement-breakdown §8.12 权威表，既有 refund_type=full/partial/entitlement、refund_amount 单位分）补：退款资金流向 refund_direction（in_place/cash/third_party/split）、refunded_by 退款人、original_payment_channel 原支付通道（或经 payment_record_id 关联取 payment_channel）、project_id 综合体归属 + 软删除/审计字段 | DB-003, DB-005 | 承载 TKT-008 退款链路与 finance-settlement §6B 退款资金流向口径；非原路退款可被 FIN_REFUND_ABNORMAL 风控核对 |
| DB-015 | 落地供应链 P0 表（本轮文档复核新增） | suppliers、supply_contracts、purchase_requests、purchase_cycles、warehouses、warehouse_locations、stock_items、stock_batches、stock_movements、saved_bottles、redemption_stock_deductions 等；字段以 supply-chain 开发设计为准 | DB-001, DB-002, DB-004, DB-009 | 供应商、三类供应合同、采购周期、库房、酒类/消耗品/礼品库存、吧台消耗、客人存酒和兑换扣库存有正式落库 |
| DB-016 | 落地四类主体唯一绑定表（PM critic 补强新增） | business_entities、business_entity_bindings、business_entity_binding_usages；唯一约束：同一经营对象同一时间只能一个 active 绑定；字段以 `business-entity-binding-development-design-v0.1.md` 为准 | DB-001, DB-002, DB-004 | 合同、结算、权限、看板、第三方接入均可引用同一主体绑定关系；主体变更保留历史版本 |
| DB-017 | 落地 P0 应收应付台账表（PM critic 补强新增） | ar_ap_items、ar_ap_item_sources、ar_ap_payments、ar_ap_adjustments、ar_ap_attachments、ar_ap_audit_logs；字段以 `finance-ar-ap-ledger-development-design-v0.1.md` 为准 | DB-001, DB-004, DB-016 | 应收、应付、账龄、到期日、收付款状态、差异、附件和留痕有正式落库 |
| DB-018 | 落地权限模板与模板应用表（本轮补齐新增） | permission_templates、permission_template_items、permission_template_applications、permission_template_usage_logs；支持基础模板、临时模板、复制来源、有效期、单次有效、撤销、显式拒绝、权限快照和审计 | DB-001, DB-002, DB-004 | 可按模板批量授权员工；模板复制、到期、单次消耗和撤销均可追溯 |
| DB-019 | 落地卡座销售提成表和销售岗位种子数据（本轮规则新增） | positions 增 `sales_person` 岗位类型；bar_table_commissions 表；bar_reservations 补销售岗位/提成率快照；source_type 增 `employee_commission` | DB-001, DB-005, DB-017, DB-018 | 卡座销售提成可按账单、销售人员、岗位快照、提成基数、提成率和复核状态持久化 |

> 修订说明（2026-06-07 收口）：新增 DB-011~DB-014 四项 P0 建表任务，承接地基侧本轮补建的 consent_records / customers / 会员积分 / 退款表，消除"被合规/客人端/票务/财务引用却无建表任务"的断裂。依据 finding critic-1/3/4/6、overclaim-3、C2，与 foundation-database 地基新增表呼应。
>
> 修订说明（2026-06-08 三轮收口，R2/fix2-conflict-1/3、project-id-1）：DB-014 原写"落地退款记录表 refund_records"指向全库不存在的表名，与票务域既有权威退款表 `refund_orders`（ticketing settlement-breakdown §8.12）命名冲突。本轮统一改为"在权威表 `refund_orders` 补退款资金流向字段（refund_direction/refunded_by/original_payment_channel）+ project_id"，不再新建表；并把章节引用由误写的 finance §8B 改回实际章节 finance-settlement §6B。
>
> 修订说明（2026-06-08 本轮复核）：补 DB-015 供应链 P0 建表任务。供应链已在总纲、业务 HTML、供应链 PRD 和开发设计中列为 P0，但本清单此前没有独立 DB/SUP 任务，容易导致 160 编码漏派供应商、供应合同、采购、库房、存酒和库存扣减。现补为正式 P0 分派项。
>
> 修订说明（2026-06-10 PM critic 二次补强）：补 DB-016/DB-017。P0 已拍板完整应收应付台账和四类主体唯一绑定，但此前缺少独立建表任务，容易让工程只做结算查询或文本字段。现增加主体绑定和应收应付权威表组，并指向两份新增开发设计。
>
> 修订说明（2026-06-10 P0 执行矩阵补齐）：补 DB-018。权限已经从“预置权限点”升级为可实施的模板化授权机制，必须有模板、模板项、应用记录和使用日志，避免现场逐人手工勾选导致失控。

## 7. 账号、权限与开放平台鉴权

| 编号 | 任务 | 产出 | 依赖 | 验收标准 |
| --- | --- | --- | --- | --- |
| AUTH-001 | 实现后台登录、退出、刷新会话 | 登录 API、会话刷新 API | DB-002 | 平台员工和商户员工可登录 |
| AUTH-002 | 实现角色、权限点、菜单权限 | 角色 API、权限 API、菜单 API；平台统一预置首批权限点种子数据，实施阶段可新增/调整 | DB-002 | 前端菜单按权限显示；首批权限点无需等待实施现场逐项录入，后续补充有审计 |
| AUTH-003 | 实现数据范围控制 | 用户数据范围配置和校验 | AUTH-002 | 商户账号不能看到其他商户数据 |
| AUTH-004 | 实现开放应用账号密码鉴权 | open app 登录、短期 token | DB-007 | 第三方可获取短期访问凭证 |
| AUTH-005 | 实现动态地址与签名校验 | 动态路由前缀、签名、nonce、防重放 | AUTH-004 | 重放请求被拒绝并留痕 |
| AUTH-006 | 实现三次失败锁定和人工解锁 | 锁定规则、解锁 API、解锁审计 | AUTH-004 | 连续失败后锁定，管理员可解锁 |
| AUTH-007 | 实现 API 调用审计 | 调用日志、耗时、结果、IP | AUTH-004 | 每次第三方调用都有审计记录 |
| AUTH-008 | 实现开放平台示例代码 | OpenAPI、curl、Java/JavaScript(Node.js) 签名调用示例；完整多语言 SDK 包进入 P2 | AUTH-005 | 第三方可按示例完成鉴权和签名调用；不得把完整 SDK 发布作为 P0 验收项 |
| AUTH-009 | 实现权限模板管理和最终权限计算 | 基础模板、临时模板、模板复制、模板应用、到期失效、单次消耗、撤销、显式拒绝、审批和审计 API | DB-018, AUTH-002, BE-004 | 管理员可复制“普通员工”为“普通员工01”并局部修改；临时模板按时效/单次生效；最终权限按矩阵规则计算 |

## 8. 票务、通票、权益、核销、结算

| 编号 | 任务 | 产出 | 依赖 | 验收标准 |
| --- | --- | --- | --- | --- |
| TKT-001 | 实现票种和通票管理 | 票种 CRUD、发布、暂停 | DB-003 | 平台可创建和发布票种 |
| TKT-002 | 实现权益模板管理 | 入场、酒水、游乐、餐饮券、零售券模板 | DB-003 | 票种可绑定权益 |
| TKT-003 | 实现出票和权益实例生成 | 出票 API、权益实例 | TKT-001 | 出票后可查询权益状态 |
| TKT-011 | 实现票码凭证、防伪串码和动态二维码刷新（对抗式复核新增） | `ticket_credentials`、`ticket_credential_verification_audits`、签名版本、nonce/随机串、30/60 秒刷新、credential_hash、anti_fake_code_hash、截图失效校验、凭证创建/刷新/验签审计事件 | DB-003, TKT-003, BE-004 | App/小程序可展示在线动态二维码；核销预览先验签防伪；截图、过期码、被变造串码不可核销；事后可按凭证哈希和审计记录核对 |
| TKT-004 | 实现核销预览 | 校验票码签名、防伪串码、有效期、次数、商户、设备、点位 | TKT-003, TKT-011 | 核销前可返回允许/拒绝原因，伪造/过期/截图二维码被拒绝并留审计 |
| TKT-005 | 实现扫码核销 | 核销 API、权益扣减、事件写入 | TKT-004, BE-004 | 成功核销后权益状态正确 |
| TKT-006 | 实现商户结算明细生成 | 按核销生成结算项 | TKT-005 | 商户可查询本商户结算明细 |
| TKT-007 | 实现商户结算单生成 | 按周期或人工触发生成结算单 | TKT-006 | 平台财务可生成商户结算单 |
| TKT-008 | 实现退款/撤销记录与权益冲正（修订说明 2026-06-07 新增，pboundary-3/D9） | 客人侧按订单/票发起退款；内部按权益冲正与金额拆分；退款记录、状态留痕（refund_type=full/partial/entitlement）、退款人责任字段、基础退款对账 | TKT-005, TKT-006, DB-014 | 可发起并记录退款、权益被正确冲正、退款进入基础对账；复杂退款规则引擎留 P1 |
| TKT-009 | 实现退款资金流向校验与留痕（修订说明 2026-06-07 收口新增，critic-6） | 按原 payment_channel 区分原路退回/现金线下退/第三方券走第三方/组合支付拆分（见 finance-settlement §6B）；退款通道与原通道不一致时标记非原路退款 | TKT-008, DB-014 | 退款资金流向可记录并留痕；非原路退款触发 FIN_REFUND_ABNORMAL 风控核对 |
| TKT-010 | 实现收集个人信息前同意采集（修订说明 2026-06-07 收口新增，C2/critic-1） | 购票/会员注册/存酒登记/支付前展示隐私政策并取同意，写入 consent_records；敏感个人信息单独同意 | DB-011, TKT-003 | 收集个人信息入口在采集前完成同意并落 consent_records；缺同意不可继续（合规阻断） |

> 修订说明（2026-06-07）：补 TKT-008 退款任务，消除"票务/财务 PRD 把退款列 P0、而 P0 任务清单缺退款"的口径断裂（pboundary-3）。P0 退款边界按《统一口径基准》D9：客人侧按订单/票发起、内部按权益冲正与金额拆分，复杂规则引擎 P1。
>
> 修订说明（2026-06-07 收口）：补 TKT-009 退款资金流向校验（critic-6，对应 finance-settlement §6B）与 TKT-010 同意采集校验（C2/critic-1，对应 consent_records DB-011），使退款资金流与 PIPL 同意在 P0 有可编码的校验任务。
> 修订说明（2026-06-08 三轮收口）：上行原误引 finance-settlement §8B，改为实际章节 §6B（§8 无 8B 子节）。依据 finding fix2-conflict-3。

## 9. 酒吧运营

| 编号 | 任务 | 产出 | 依赖 | 验收标准 |
| --- | --- | --- | --- | --- |
| BAR-001 | 实现酒吧门店与桌台管理 | 门店、桌台、卡座、状态 | DB-005 | 后台可维护桌台并查看状态 |
| BAR-002 | 实现酒水/简餐商品管理 | 商品、分类、售价、可售状态 | DB-005 | 商品可被点单引用 |
| BAR-003 | 实现开台、点单、改数量、取消 | 订单和订单明细 API | BAR-001, BAR-002 | 桌台订单流转正确 |
| BAR-004 | 实现账单结算状态 | 账单、支付状态、取消原因 | BAR-003 | 账单状态变化可追踪 |
| BAR-005 | 实现库存流水基础留痕 | 入库、扣减、报损、赠送流水 | BAR-002 | 每次库存变化都有原因和操作者 |
| BAR-006 | 接入票务酒水权益核销 | 酒水券/抵扣权益核销入口 | TKT-005, BAR-003 | 酒水权益可关联订单使用 |
| BAR-007 | 实现酒水追踪码和交接留痕 | 入库贴码/出库打印码、出库核验、后厨接收、服务员送达 | DB-009, BAR-003, BE-004 | 单瓶酒或物品能查到从库房到客人的时间线 |
| BAR-008 | 实现销售归属和卡座服务责任留痕 | 订台销售、开台服务员、加单人、送达人、换人记录 | DB-010, BAR-003, BE-004 | 任一酒吧订单可查销售是谁、谁服务、谁送达、是否换人 |
| BAR-009 | 实现订台与定金管理（本轮文档复核新增） | App/小程序、一体机、销售人员工作台订台；定金规则、支付、到店抵扣、取消退款/没收、来源/终端/责任人/设备/点位留痕 | DB-005, DB-010, CUST-001, BE-004 | 客人和销售可创建订台并支付定金；到店后可抵扣；取消/爽约可按规则退或没收；所有动作可追溯 |
| BAR-010 | 实现最低消费和支付方式校验（本轮文档复核新增） | 按时间、节假日、酒吧、卡座/桌台/位置配置最低消费；未达低消不可提交点酒；支持线上支付、客扫二维码、平板扫付款码、现金、POS | BAR-001, BAR-003, BAR-004, BE-004 | 平板点酒必须先满足最低消费；现金/POS/线上支付都进入账单、日结、责任链和对账 |
| BAR-011 | 实现酒吧年龄/人脸核验接口占位与生产阻断 | 第三方人脸/年龄核验适配器接口、模拟 adapter、核验结果表/事件、失败码、供应商未配置时生产阻断 | DB-004, INT-007, BE-004 | 正式生产未配置供应商或设备时不能标记年龄人脸核验通过；测试环境可用 mock 验收接口契约 |
| BAR-012 | 实现卡座销售提成基础规则 | 销售归属岗位快照、卡座消费额提成基数、销售人员 15%、非销售人员 10%、排除通票/票务权益/赠酒/退款/免单、提成计算事件 | DB-019, BAR-004, BAR-008, FIN-001, BE-004 | 卡座账单结清后可生成提成记录；日结后调整只能冲正；财务可复核 |

> 修订说明（2026-06-08 本轮复核）：补 BAR-009/BAR-010。酒吧开发设计和终端 PRD 已把订台定金、低消、现金/POS 和支付引导列为 P0，但本清单此前只有点单/账单任务，缺少可分派任务，可能导致客人端订台和现场平板点酒无法闭环。
>
> 修订说明（2026-06-10 P0 执行矩阵补齐）：补 BAR-011。酒吧年龄/人脸核验已确认为合规前置，供应商未确定时先保留接口和 mock，但生产不得把人工口头确认为正式通过。
>
> 修订说明（2026-06-10 卡座销售提成）：补 DB-019/BAR-012/FIN-005。新增销售人员岗位与卡座销售提成基础规则；复杂多人分摊、阶梯提成和正式工资发放仍后置。

## 9A. 供应链库存

| 编号 | 任务 | 产出 | 依赖 | 验收标准 |
| --- | --- | --- | --- | --- |
| SUP-001 | 实现供应商与三类供应合同管理（本轮文档复核新增） | 供应商档案、联系人、资质、结算方式；平台自用、商户自采、平台统一采购分销三类供应合同 | DB-015, BE-006 | 可维护供应商和供应合同；采购、库存、游乐检修单位能引用供应商主数据 |
| SUP-002 | 实现采购周期与入库流程（本轮文档复核新增） | 采购申请、审批、下单、到货、验收、差异处理、入库批次 | SUP-001, DB-015, BE-004 | 采购从申请到入库形成状态流和事件留痕，差异可追溯 |
| SUP-003 | 实现库房、库位和库存余额（本轮文档复核新增） | 总库、酒吧库、吧台库存、消耗品库、礼品库、存酒区；库存物品、批次、余额 | DB-015, BE-006 | 可查询酒类、常用消耗品、礼品和其他物品的库存余额 |
| SUP-004 | 实现吧台消耗与积分兑换扣库存（本轮文档复核新增） | 按杯/瓶/套餐/赠饮/积分兑换/礼物领取写库存流水；按杯标准出酒量、实际出量和损耗阈值联动 | SUP-003, BAR-003, BAR-010, PTS-002 | 吧台售卖、赠饮、积分兑换和权益领取都能扣减库存；库存不足时兑换拒绝；损耗超阈值进入异常 |
| SUP-005 | 实现客人存酒管理（本轮文档复核新增） | 瓶底标签、剩余量、手机号、姓名/昵称、照片、备注、取酒、作废、异常复核和同意采集 | SUP-003, DB-011, BE-004 | 存酒登记、取酒、作废和异常均可追溯；缺隐私同意不可采集手机号/照片 |
| SUP-006 | 实现盘点、报损、报溢和高价值证据（本轮文档复核新增） | 盘点差异、报损/报溢、照片和视频证据、主管复核、库存调整 | SUP-003, BE-004, DATA-004 | 高价值酒水报损、盘点差异、存酒作废需证据和主管复核，结果进入风控和看板 |

> 修订说明（2026-06-08 本轮复核）：新增供应链 P0 任务组。此前供应链在产品文档中为 P0，但任务清单只在酒吧任务里零散出现库存流水和追踪码，无法覆盖供应商、供应合同、采购周期、库房、客人存酒、盘点报损和积分兑换库存扣减。现按 supply-chain 开发设计补齐可编码任务。

## 10. 游乐运营

| 编号 | 任务 | 产出 | 依赖 | 验收标准 |
| --- | --- | --- | --- | --- |
| AMU-001 | 实现游乐项目管理 | 项目、位置、限制条件、状态 | DB-006 | 后台可维护项目 |
| AMU-002 | 实现场次和容量管理 | 营业日历、场次、容量、临时关闭 | AMU-001 | 场次剩余容量计算正确 |
| AMU-003 | 实现游乐项目核销 | 单项目票、通票权益扣次 | TKT-005, AMU-002 | 核销后项目容量（实时在玩人数）同步扣减（原称「场次容量」，已废止·见文首口径） |
| AMU-004 | 实现失败原因记录（原含「人工放行」，已废止·见文首口径，该子项作废） | 失败记录、事件 | AMU-003 | 所有异常核销都有原因 |
| AMU-005 | 实现项目规则管理 | 身高、年龄、时段、次数、设备点位规则 | AMU-001 | 核销可按项目规则判断 |
| AMU-006 | 实现核销事件留痕 | 成功、失败、容量变化事件（原含「人工放行」，已废止·见文首口径） | AMU-003, BE-004 | 游乐关键动作可在事件中心查询 |
| AMU-007 | 实现开放前阻断式安全巡检和恢复审批 | 巡检模板、开放前巡检、营业中抽检、阻断项暂停、整改复检、主管恢复、核销安全状态校验 | AMU-001, AMU-002, AMU-006, BE-004 | 未通过开放前巡检不得开放或核销；阻断/重大项自动暂停；复检通过后必须主管审批恢复 |

## 11. 第三方预留接口

P0 原则：餐饮、零售、机器人、视频监控、闸机/NFC/扫码设备厂商先保留接口契约、适配器、字段映射占位、示例和事件入口，不写死真实供应商私有字段；Webhook + 定时轮询校验框架 P0 落地，真实供应商业务字段、对账文件和深度联动在供应商资料到位后补齐。企业微信使用已有会话能力，P0 需要完成员工绑定、每日会话同步、上传状态、基础违规检查和复核入口；企业微信后台配置、账号绑定和同步任务实施责任另行排定，AI 深度质检进入 P2。

| 编号 | 任务 | 产出 | 依赖 | 验收标准 |
| --- | --- | --- | --- | --- |
| INT-001 | 预留第三方接口目录 | 餐饮、零售、机器人、视频、企微、设备接口清单 | BE-003 | OpenAPI 中可看到预留接口 |
| INT-002 | 预留第三方 Webhook 路由 | `/api/open/d/{endpoint_key}/webhooks/{provider}/{event}` | BE-004 | 请求可返回 accepted/reserved，不执行业务处理；路径与开放平台统一 |
| INT-003 | 预留第三方事件字段 | audit_events 中保留 sourceSystem、rawPayloadId、robotTaskId、conversationId、videoEvidenceId 等字段 | DB-004 | 后续真实供应商接入不用改事件主结构 |
| INT-004 | 预留示例 payload | 每类第三方准备示例请求体 | INT-001 | 开发和联调人员知道字段占位 |
| INT-005 | 实现企业微信每日会话同步 | 员工绑定、会话同步、上传状态、失败补跑 | BE-004, AUTH-002 | 后台可查看每日上传状态，失败记录可补跑 |
| INT-006 | 实现企业微信基础质检 | 敏感词、私单、私收款、诱导私人微信、辱骂、违规承诺、非白名单链接命中 | INT-005, DATA-004 | 命中后进入风险预警和人工复核 |
| INT-007 | 实现供应商适配器统一接口和 mock adapter | capability_code、provider_code、签名、验签、normalize_payload、map_status、query_remote_status、reconcile、compensate、rotate_credential 接口 | AUTH-005, BE-004 | 未确定供应商时可通过 mock adapter 完成契约测试，真实供应商接入不改业务主模型 |
| INT-008 | 实现 Webhook + 定时轮询校验框架 | 统一回调入口 `/api/open/d/{endpoint_key}/webhooks/{provider}/{event}`、幂等、重试、轮询任务、差异队列、补偿事件 | INT-007, DB-007, BE-004 | 支付/渠道/设备/人脸等均可复用同一接入框架；漏回调可由轮询发现并补偿 |

## 12. 数据分析、风控与 AI 质检

| 编号 | 任务 | 产出 | 依赖 | 验收标准 |
| --- | --- | --- | --- | --- |
| DATA-001 | 建立 P0 指标口径 | 销售、核销、退款、库存、风险指标定义 | DB-008 | 看板指标口径有文档和代码一致 |
| DATA-002 | 实现经营总览 API | 平台销售、客流、核销率、风险摘要 | TKT-005, BAR-004, AMU-003 | 看板可展示核心指标 |
| DATA-003 | 实现 P0 风险摘要聚合 | 从核销、库存、酒吧、游乐、财务和第三方事件聚合风险摘要，不开放商户经营独立 API | TKT-007, BE-004 | 经营总览可展示授权范围内的风险摘要；商户经营专题 API 进入 P1 |
> 本段规则已归口至 `docs/scope-wide-coding-rule-canonical-V0.01.md` §B-36，本文不再重复记载。
| DATA-005 | 实现异常核销和高风险预警生成 | 高频失败、跨点位、重复核销、高价值库存差异（原含「人工放行」，已废止·见文首口径）命中后生成风险预警 | TKT-005, AMU-004, DATA-004 | 命中规则后生成预警并关联来源事件 |
| DATA-006 | 实现风险预警只读查询 | `GET /api/v1/analytics/risk-alerts`，返回风险预警列表、摘要证据和复核状态；P0 不做分派、关闭、忽略等处理动作接口 | DATA-004, DATA-005 | 风险预警可被查询并追溯证据；处理流进入 P1 |
| DATA-007 | 实现高风险事件联动 | 风险命中写入事件中心并关联对象 | DATA-005, BE-004 | 高风险预警可在事件时间线中看到 |

## 12D. 平台治理主体绑定与应收应付

| 编号 | 任务 | 产出 | 依赖 | 验收标准 |
| --- | --- | --- | --- | --- |
> 本段规则已归口至 `docs/scope-wide-coding-rule-canonical-V0.01.md` §B-37，本文不再重复记载。
| GOV-002 | 实现主体绑定准入校验 | 合同生效、开放应用上线、结算台账确认、权限范围配置前校验绑定关系 | GOV-001, DB-016 | 主体不一致、绑定失效、缺附件时阻断或进入高级审批，并写审计 |
| FIN-001 | 实现应收应付台账服务 | 应收/应付/内部核算台账 CRUD、状态机、来源去重、账龄计算、附件、导出 | DB-017, DB-016, AUTH-002, BE-004 | 可管理应收、应付、到期日、账龄、收付款状态、来源、附件和审计 |
| FIN-002 | 实现合同固定费用生成 | 按合同固定租金、物业费、能源费、CAM、押金、服务费模板生成应收/应付 | FIN-001, GOV-001 | 合同费用可按周期生成台账并引用合同、空间、主体绑定和结算主体 |
| FIN-003 | 实现收付款登记与调整审批 | 部分收付款、凭证附件、调整/冲正/核销/坏账申请、主管复核 | FIN-001, BE-004 | 已锁定日结不得直接改金额；影响金额变化必须走调整审批并留痕 |
| FIN-004 | 实现差异入账兜底 | 第三方差异、库存差异、退款异常经复核后生成台账或调整单 | FIN-001, DATA-006, SUP-006, TKT-009 | 字段不完整或异常款项不得自动入账；复核后可形成应收应付或调整记录 |
> 本段规则已归口至 `docs/scope-wide-coding-rule-canonical-V0.01.md` §B-35，本文不再重复记载。

## 12A. 会员积分引擎

> 新增说明（2026-06-08 三轮收口，critic2-1/critic2-7）：第二轮仅有 DB-013 建积分底层表，但全套任务清单无任何把"消费事件→积分入账""兑换扣库存""积分过期清零"落地为可编码任务的条目，而 ticketing §10 P0 验收已要求"兑换按规则扣库存、积分可展示"。本节补 PTS-001~003 三项引擎任务，引用 foundation §6B.5（points_accounts/points_ledger/points_rules/point_redemptions）、§6B.5.3 过期清零作业契约，消除"有表无引擎"的验收风险。

| 编号 | 任务 | 产出 | 依赖 | 验收标准 |
| --- | --- | --- | --- | --- |
| PTS-001 | 实现积分入账引擎（消费事件→积分入账，critic2-1） | 消费事件→积分入账接口契约：来源单据枚举（bar.bill_settled 酒吧账单 / 票务订单支付，绑定 source_doc_type+source_doc_id）；**计分金额口径**（按实付金额计分，明确含/不含赠送、不含已退部分）；**幂等键**（source_doc_type+source_doc_id 去重，防重复入账）；**退款冲减规则**（订单退款时按已计积分冲减，写 points_ledger.change_type=deduct，关联原入账记录）；命中 points_rules 计算积分并写 points_ledger.change_type=earn、更新 points_accounts.balance；发 points.earned/points.deducted 事件 | DB-013, BE-004, BAR-004, TKT-008 | 酒吧结账/票务支付后按计分口径入账、可幂等重放不重复入账；订单退款触发积分冲减；明细写 points_ledger、事件可在时间线查询 |
| PTS-002 | 实现积分兑换扣库存领域服务（联动供应链，critic2-1） | P0 只实现内部领域服务和数据闭环，不开放客人端兑换独立接口/页面：校验 points_accounts.balance ≥ points_used，写 points_ledger.change_type=redeem_consume 扣积分、写 point_redemptions 兑换记录、扣 point_gifts.stock_quantity；联动供应链写 `stock_movements`（movement_type=redeem_consume、source_type=redemption），回填 point_redemptions.stock_movement_id；发 points.redeemed 事件 | DB-013, PTS-001 | 内部兑换扣减可幂等验证；客人端礼物列表、兑换发起、兑换记录查询和兑换页面进入 P1 OpenAPI 扩展 |
| PTS-003 | 实现积分过期清零（critic2-1/critic2-7） | 定时作业按 points_rules.expire_mode（fifo_batch 按批次 FIFO 过期 / whole_account_yearly 整账按 clear_day 清零）扫描到期积分，写 points_ledger.change_type=expire 明细并回扣 points_accounts.balance；发 points.expired 事件；幂等防重复清零 | DB-013, PTS-001 | 到期积分按规则清零、写 expire 明细、余额一致；重跑不重复清零（引用 foundation §6B.5.3 过期清零作业契约） |

## 12B. 合规批处理

> 新增说明（2026-06-08 三轮收口，critic2-7）：data-risk §11.6.2 定义到期销毁作业 `data_retention_purge_job`、§11.6.3 定义撤回同意级联 `consent_withdraw_cascade` 与作业留痕表 `data_retention_job_logs`，foundation §6B.2/§6B.4 分别承载同意记录与留存策略主数据，但 p0/p1 任务清单全文无对应编码任务，PIPL 删除权作业与撤回级联在任务层悬空。本节补 CMP-001/002 两项批处理任务，引用 data-risk §11.6 与 foundation §6B.2/§6B.4 契约。

| 编号 | 任务 | 产出 | 依赖 | 验收标准 |
| --- | --- | --- | --- | --- |
| CMP-001 | 实现个人信息到期销毁/匿名化批处理（critic2-7） | 实现 data-risk §11.6.2 `data_retention_purge_job`：定时（每日低峰）+ 手动触发 `POST /api/compliance/retention/purge-run`；读 `pii_retention_policies` 全部 active 策略，逐 data_category 扫描各承载表到期记录，按 disposal_action（delete/anonymize/archive）处置；每条写 `data_retention_job_logs` 与 `audit_events`（事件 personal_data.purged/personal_data.anonymized）；幂等打标 disposed_at 防重复擦除 | DB-011, DB-012, BE-004 | 到期个人信息按策略物理擦除/匿名化/归档、软删除记录中的个人信息也被销毁、每条处置有 data_retention_job_logs 与 audit_events 留痕、重跑幂等（引用 data-risk §11.6.2 契约） |
| CMP-002 | 实现撤回同意级联批处理（critic2-7） | 实现 data-risk §11.6.3 `consent_withdraw_cascade`：当主体在 `consent_records` 置 withdrawn_at 撤回时，对其"基于同意（consent_based）"留存的数据类别执行级联软删 + 匿名化/物理擦除（legal 类别不随撤回删除，仅停用并记录），复用 §11.6.2 同一处置引擎；写 `data_retention_job_logs`（job_type=consent_withdraw_cascade、trigger_source=consent_withdraw） | DB-011, CMP-001 | 撤回同意后基于同意留存的数据被级联处置、法定必留类别保留、处置有 data_retention_job_logs 留痕（引用 data-risk §11.6.3、foundation §6B.2/§6B.4 契约） |

## 12C. 客人 App/小程序接口与页面

| 编号 | 任务 | 产出 | 依赖 | 验收标准 |
| --- | --- | --- | --- | --- |
| CUST-001 | 实现客人登录、会员身份和同意采集（本轮文档复核新增） | 手机号验证码登录、`POST /api/v1/customer/auth/phone-login`、新人资格服务端判定、`POST /api/v1/customer/consents` | DB-011, DB-012, AUTH-001, TKT-010 | App/小程序同手机号关联同一游客/会员；收集个人信息前可落同意记录；新人优惠可自动判断 |
| CUST-002 | 实现客人购票、订单和票权益查询（本轮文档复核新增） | 可售票种、创建订单、支付发起、订单查询、我的订单、我的票、我的权益、使用记录、退款入口；学生资格作为下单字段和后台人工审核状态，不另设 P0 独立接口 | TKT-001 至 TKT-008, CUST-001 | 客人可自助购票、查订单/票/权益/核销记录并发起退款；学生票未通过审核不得出票或不得核销；工作人员平板无购票入口 |
| CUST-003 | 实现客人侧在线防伪二维码展示与刷新（本轮文档复核新增） | `GET /api/v1/customer/tickets/{ticket_id}/qr`；30/60 秒按窗口重新拉取、签名版本、随机串、凭证哈希、截图无效提示；P0 不另设刷新路径 | TKT-011, CUST-001 | App/小程序可展示在线动态二维码；离线或截图不能核销；二维码状态与服务端一致 |
| CUST-004 | 实现客人订台和定金接口（本轮文档复核新增） | `GET /api/v1/customer/bar-reservation-options` 读取可订酒吧/卡座/时段/人数额度/定金规则，`POST /api/v1/customer/bar-reservations` 创建订台，定金支付、取消退/没收、本人订台列表 | BAR-009, CUST-001, BE-004 | App/小程序可读取可订资源、订台并支付定金；到店/取消/退款状态可查；订台事件和资金事件可追溯 |
| CUST-005 | 实现会员积分摘要查询（本轮文档复核新增） | `GET /api/v1/customer/points`；展示积分余额、会员等级和最近积分摘要；积分明细、礼物列表、兑换发起和兑换记录查询进入 P1 | DB-013, PTS-001, CUST-001 | 客人可查积分余额和等级；不得把积分兑换独立接口或兑换页面作为 P0 完成项 |
| CUST-006 | 实现客人 App/小程序展示页面（Web/H5 先承载，后续接原生/小程序）（本轮文档复核新增） | 登录、票务列表、下单、我的订单、我的票/权益、二维码、订台、积分摘要页面；积分兑换和信息内容接口进入 P1 | CUST-001 至 CUST-005 | Web/H5 可先展示移动端内容，App/小程序与 Web 展示口径一致；页面不出现后台术语和现场作业动作 |

> 修订说明（2026-06-08 本轮复核；2026-06-12 默认方案收口）：新增 CUST-001~006。客人 App/小程序开发设计已给出 P0 页面与 API 映射，但本清单此前没有对应可分派任务，只有底层表和票务/积分任务，存在“页面有设计、编码无任务”的断点。2026-06-12 按总控确认默认方案收口：客人端 P0 只做积分摘要，不做积分兑换独立接口/页面；新增 `GET /api/v1/customer/bar-reservation-options` 作为订台资源读取接口。

## 13. 前端管理后台

| 编号 | 任务 | 产出 | 依赖 | 验收标准 |
| --- | --- | --- | --- | --- |
| FE-001 | 创建 React 管理后台骨架 | 登录页、布局、路由、请求封装 | AUTH-001 | 可登录进入后台 |
| FE-002 | 实现工作台和菜单权限 | 平台/商户工作台、菜单树 | AUTH-002 | 菜单随权限变化 |
| FE-003 | 实现平台地基页面 | 商户、门店、区域、点位、员工、角色 | BE-006 | 可完成基础资料维护 |
| FE-004 | 实现票务页面 | 票种、权益、规则、出票查询、核销记录 | TKT-001 至 TKT-005 | 可完成票务配置和核销查询 |
| FE-005 | 实现商户结算查询页面 | 结算明细、结算单查询 | TKT-006, TKT-007 | 商户可查询本商户结算数据 |
| FE-006 | 实现酒吧页面 | 桌台、商品、订单、账单、库存流水 | BAR-001 至 BAR-005 | 酒吧基础运营可在后台操作 |
| FE-007 | 实现游乐页面 | 项目、规则、场次、项目容量（实时在玩人数）、核销、安全巡检、整改复检和恢复审批（原含「人工放行」，已废止·见文首口径） | AMU-001 至 AMU-007 | 游乐基础运营和 P0 安全闭环可在后台操作 |
| FE-008 | 实现开放平台和接入底座页面 | 开放应用、API 目录、调用日志、Webhook 日志 | AUTH-004, INT-001 至 INT-004 | 第三方接入可配置和追踪 |
| FE-009 | 实现事件查询和时间线 | 事件列表、详情、对象时间线、业务过程时间线 | BE-004 | 可按订单、员工、卡座、异常、物品追踪关键事件 |
| FE-010 | 实现经营看板和风险预警页面 | P0 平台总览、风险预警列表和摘要证据；商户经营专题看板和规则管理页面进入 P1 | DATA-002 至 DATA-006 | 管理员可看核心经营与风险；P0 不要求规则 CRUD 和风险处理动作页面 |
| FE-011 | 实现终端开关页面 | 端类型、商户、业务系统、模块、设备、版本启停 | BE-007 | 可关闭或启用指定端和模块 |
| FE-012 | 实现物品追踪时间线页面 | 追踪码查询、交接节点、责任人、设备、异常 | BAR-007, BE-004 | 可按二维码追溯酒水全过程 |
| FE-013 | 实现服务责任和异常首响页面 | 销售归属、卡座服务、异常第一处理人、转派升级、关闭结论 | BAR-008, DATA-006, BE-004 | 管理员可追溯订单和异常的责任链 |
| FE-014 | 实现供应链库存后台页面（本轮文档复核新增） | 供应商、供应合同、采购周期、库房、库存、吧台消耗、存酒、盘点、报损、证据复核 | SUP-001 至 SUP-006 | 运营可在后台维护供应链 P0 主数据和处理库存异常 |
| FE-015 | 实现客人端 Web/H5 页面入口（本轮文档复核新增） | 供 App/小程序复用或预览的移动端页面：购票、订台、二维码、积分摘要 | CUST-001 至 CUST-006 | 移动端展示内容可先在 Web/H5 验收，后续接 App/小程序壳；积分兑换和信息内容接口进入 P1 |
| FE-016 | 实现权限模板和权限矩阵页面 | 基础模板、临时模板、复制模板、模板权限勾选、有效期、单次有效、应用员工、撤销和审计记录 | AUTH-009 | 运营可复制模板并批量应用，不需要逐个员工手工勾选所有权限 |
| FE-017 | 实现供应商接入配置占位页面 | 供应商能力、mock adapter、字段映射占位、Webhook 日志、轮询校验、差异队列、密钥轮换台账入口 | INT-007, INT-008, OPS-009 | 供应商资料未到位时可完成接口契约和 mock 验收；资料到位后补字段映射 |
| FE-018 | 迁移 Web API client 并清零旧路径 | 统一请求封装、OpenAPI 对齐路径、旧 `/api/admin/*`、`/api/integration/*`、`/api/auth/*`、`/api/health` 调用替换；补出站 snake_case 请求字段适配和入站响应字段适配；删除未被入口引用的旧生成物 | BE-003, FE-001 至 FE-017 | `npm run verify:p0-contract` 通过；管理后台正式联调包只调用 `/api/v1/*` 或 `/api/open/*`；请求字段必须与 OpenAPI requestBody schema 一致；对应 operation 必须能追溯权限、事件、任务簇、终端和样例准入 |

## 14. Android 终端

| 编号 | 任务 | 产出 | 依赖 | 验收标准 |
| --- | --- | --- | --- | --- |
| AND-001 | 创建 Android 终端工程骨架 | Kotlin、Compose、基础页面、配置 | AUTH-001 | App 可启动并连接测试后端 |
| AND-002 | 实现设备登录和绑定 | 员工登录、设备绑定、门店点位选择 | AUTH-001, DB-002 | 设备可绑定授权点位 |
| AND-003 | 实现扫码核销 | 扫码、预览、确认核销、失败提示 | TKT-004, TKT-005 | 终端可完成联网扫码核销 |
| AND-004 | 实现在线核验、网络状态和断网失败提示 | 在线核验请求、网络状态、失败提示 | AND-003 | 断网时不得离线核销或误导为成功核销 |
| AND-005 | 实现人工补录/异常申请基础入口 | 原因、说明、照片占位、待审批状态 | AND-004 | 无法实时核销时只能形成异常/补录申请，不直接放行或记成功核销 |
| AND-006 | 实现设备归还和未上报检查 | 下班归还、未上报事件拦截、本地敏感数据清理 | AND-004 | 存在未上报事件或敏感缓存未清理时不能普通归还 |
| AND-007 | 实现设备操作留痕 | 登录、核销、失败、异常上报、异常第一处理人接单事件 | BE-004 | 终端操作可在后台事件中查询，异常首响可追溯 |
| AND-008 | 实现工作手机企业微信状态校验 | 企业微信安装状态、员工绑定状态、每日会话上传状态 | INT-005, AUTH-002 | 员工工作手机可查看并上报企业微信绑定和上传异常 |
| AND-009 | 实现工作手机设备策略校验 | 预装软件清单、应用白名单、网站白名单、违规安装/访问上报 | BE-004, AUTH-002 | 非预装软件、非白名单网站访问会被拦截或上报；正式强制管控需设备管控/Kiosk/MDM策略 |
| AND-010 | 实现终端开关启动校验 | 启动和进入模块时查询后台能力开关 | BE-007 | 关闭的端或模块不可进入业务动作 |
| AND-011 | 实现酒水和物品交接扫码 | 扫追踪码、展示订单匹配、记录出库/接收/送达 | BAR-007, BE-004 | 交接动作能在后台时间线查询 |
| AND-012 | 迁移 Android/平板/一体机 API client 并清零旧路径 | `TerminalApiClient`、Android App 健康检查、P0 fixture 和端侧 mock 改为 OpenAPI 正式路径；补 Kotlin 序列化 snake_case 策略和手写 JsonObject 字段规范化；售票型/非售票型一体机通过能力开关分流 | BE-003, AND-001 至 AND-011 | `npm run verify:p0-contract` 通过；端侧正式联调包只调用 `/api/v1/*` 或 `/api/open/*`；请求字段必须与 OpenAPI requestBody schema 一致；对应 operation 必须能追溯权限、事件、任务簇、终端和样例准入 |

## 15. 160 运维部署

| 编号 | 任务 | 产出 | 依赖 | 验收标准 |
| --- | --- | --- | --- | --- |
| OPS-001 | 整理 160 部署目录 | `/opt/complex` 应用目录和配置目录 | BE-001 | 目录结构清晰，可重复发布 |
| OPS-002 | 配置 PostgreSQL、Redis、NATS、MinIO | 容器服务和数据目录 | DB-001 | 服务重启后数据不丢失 |
| OPS-003 | 配置 Java 后端 systemd 服务 | `complex-api.service` | BE-001 | 后端可开机自启和重启 |
| OPS-004 | 配置 Nginx 静态前端和 API 反向代理 | 前端站点、API 代理、OpenAPI 入口 | FE-001, BE-003 | 浏览器可访问后台和接口 |
| OPS-005 | 配置数据库和对象存储备份 | 定时备份、NAS 同步、保留策略、恢复演练 | DB-001, OPS-002 | 数据库、对象存储和配置归档可从 NAS 恢复到临时环境验证 |
| OPS-006 | 配置日志和日志轮转 | API 日志、错误日志、Nginx 日志 | BE-001 | 日志不会无限增长 |
| OPS-007 | 配置监控和告警入口 | 健康检查、磁盘、内存、服务状态 | OPS-003 | 服务异常可被发现 |
| OPS-008 | 编写发布和回滚流程 | 发布脚本、回滚步骤、验收清单 | OPS-003, OPS-004 | 发布失败可回到上一版本 |
| OPS-009 | 建立生产账号和密钥轮换台账 | 人工台账、到期提醒、Runbook、变更留痕 | OPS-001 | 生产服务器账号、PostgreSQL、对象存储、聚合支付、企业微信、第三方供应商、开放平台、NAS SMB 凭证和备份加密预留均有明细台账模板、负责人、到期日、轮换步骤、回滚步骤、验证步骤和复核记录；当前 NAS 备份归档不加密，`npm run verify:production-credentials` 必须通过 |
| OPS-010 | 建立生产前置资料实施台账 | 按 `production-readiness-implementation-ledger-template-v0.1.md` 初始化 MDM、支付、NAS、密钥、人脸年龄核验、企业微信、第三方供应商、160、HTTPS、安全基线等前置项；实现查询、更新和检查记录接口 | OPS-001, OPS-005, OPS-009, BE-002, BE-004 | 台账项具备状态、责任、证据、阻塞范围、密钥引用和下一步动作；缺关键项时生产就绪检查返回阻断原因；不得保存明文密钥 |

## 15A. 正式安全基线

| 编号 | 任务 | 产出 | 依赖 | 验收标准 |
| --- | --- | --- | --- | --- |
| SEC-001 | 建立 Java 21 + Spring Boot 4.x/PostgreSQL/Flyway 正式安全基线 | 按 `formal-security-baseline-generation-task-v0.1.md` 替换旧 Node/Fastify/SQLite 安全扫描结论；输出正式后端威胁模型、认证授权检查、OpenAPI 暴露面检查、开放平台签名/防重放检查、支付/Webhook 幂等检查、个人信息脱敏与留存检查、设备管控、NAS 备份和密钥台账检查 | BE-000, CP-BE-001 至 CP-QA-001, AUTH-001 至 AUTH-009, INT-001 至 INT-008, OPS-005, OPS-009, OPS-010 | 首批正式编码包落地且运行时 OpenAPI 可导出后执行；旧 `security-scans/**` 只能作历史参考，不得作为 Java 21 + Spring Boot 4.x/PostgreSQL 安全结论；P0 上线前必须完成安全基线报告、问题清单和修复/接受风险记录 |

## 16. 联调、测试与验收

| 编号 | 任务 | 产出 | 依赖 | 验收标准 |
| --- | --- | --- | --- | --- |
| QA-001 | 建立 P0 测试数据 | 平台账号、商户、主体绑定、合同、应收应付、权限模板、临时模板、门店、票种、权益、桌台、供应商、供应合同、库房、库存、存酒、游乐项目、安全巡检模板、客人会员 | DB-002 至 DB-019 | 本地和 160 均可初始化测试数据 |
| QA-002 | 后端接口自动化测试 | 登录、权限模板、票务、核销、事件、第三方、看板测试 | BE/AUTH/TKT/INT/DATA | 核心接口测试通过 |
| QA-003 | 前后端联调 | 管理后台、权限模板、供应链后台、供应商接入占位、客人端 Web/H5 完整业务流 | FE-001 至 FE-018, CUST-001 至 CUST-006, SUP-001 至 SUP-006 | 页面无阻断性错误，客人端可完成购票/订台/二维码/积分摘要展示；`npm run verify:p0-contract` 对 OpenAPI、示例、operation 矩阵、追溯附录、Web 路径和请求字段无阻断 |
| QA-004 | Android 与后端联调 | 设备登录、在线扫码核销、断网失败提示、事件上报、归还、企业微信状态、设备策略、端能力开关和酒水物品交接扫码 | AND-001 至 AND-012 | 终端可完成联网现场核销、策略异常上报、端能力开关校验和酒水物品交接扫码；断网不得离线放行；`npm run verify:p0-contract` 对 OpenAPI、示例、operation 矩阵、追溯附录、Android 路径和请求字段无阻断 |
| QA-005 | 第三方与企业微信接口验收 | 接口目录、统一 Webhook、示例 payload、mock adapter、轮询校验、企业微信每日同步和基础质检 | INT-001 至 INT-008 | 第三方预留接口可访问；mock adapter 可跑通；企业微信上传状态和基础风险命中可查询 |
| QA-006 | 160 部署验收 | 后端、前端、数据库、备份、日志、回滚、账号密钥轮换台账、生产前置资料台账和到期提醒 | OPS-001 至 OPS-010 | 160 上可完成 P0 演示；NAS 备份、恢复演练、密钥轮换台账、生产前置资料台账和 Runbook 可验收；`npm run verify:ops160-recovery` 必须通过 |
| QA-007 | P0 端到端验收 | 从建商户和主体绑定到出票核销、客人端购票/订台/二维码/积分摘要、酒吧/供应链/游乐使用、应收应付台账、看板预警 | 全部 P0 | 形成验收记录和问题清单 |
| QA-008 | P0 权限、留痕、边界用例专项验收 | 按 `p0-operation-permission-matrix`、`p0-action-event-evidence-matrix`、`p0-end-to-end-acceptance-and-edge-cases` 执行专项测试 | 全部 P0 | 权限模板、事件证据、酒吧人脸阻断、CNY 币种、供应商 mock 和端到端边界用例全部通过 |
| QA-009 | 正式安全基线验收 | Java 21 + Spring Boot 4.x/PostgreSQL/Flyway 威胁模型、安全扫描/人工复核、OpenAPI 暴露面、开放平台签名与防重放、支付/Webhook 幂等、个人信息保护、设备管控、备份和密钥轮换检查 | SEC-001, BE-000, OPS-009, OPS-010 | 旧原型安全结论不作为上线依据；正式安全基线无 P0 阻断缺陷或已形成总控接受风险记录 |
| QA-010 | 生产前置资料台账验收 | MDM、支付、NAS、密钥、人脸年龄核验、企业微信、第三方供应商、160、HTTPS、安全基线台账状态、证据和阻塞范围 | OPS-010 | 默认 12 项台账存在；缺关键项时明确阻塞范围；域名 HTTPS 仅阻塞公开生产；明文密钥无法保存；台账变更有审计 |

## 17. 建议分派顺序

### 第一批：基础可运行

1. 按 `p0-first-coding-package-v0.1.md` 完成 CP-BE-001、CP-BE-002、CP-DB-001、CP-AUTH-001、CP-EVT-001
2. BE-000、BE-001、BE-002、BE-003
3. DB-001、DB-002、DB-003、DB-004、DB-016、DB-018
4. AUTH-001、AUTH-002、AUTH-003、AUTH-009
5. GOV-001、GOV-002
6. FE-001、FE-002、FE-016
7. OPS-001、OPS-002、OPS-003、OPS-010

### 第二批：票务核销主闭环

1. TKT-001 至 TKT-005、TKT-011
2. CUST-001、CUST-002、CUST-003
3. FE-003、FE-004、FE-009、FE-015、FE-018
4. AND-001、AND-002、AND-003、AND-012
5. QA-001、QA-002

### 第三批：酒吧、供应链、游乐、结算

1. DB-005、DB-006
2. DB-015、DB-017、DB-019
3. BAR-001 至 BAR-012
4. SUP-001 至 SUP-006
5. AMU-001 至 AMU-007
6. TKT-006、TKT-007
7. FIN-001 至 FIN-005
8. CUST-004、CUST-005、CUST-006
9. FE-005、FE-006、FE-007、FE-014、FE-015
10. AND-005、AND-006、AND-007

### 第四批：第三方接口预留、风控、部署验收

1. DB-007、DB-008
2. AUTH-004 至 AUTH-008
3. INT-001 至 INT-008
4. DATA-001 至 DATA-007
5. FE-008、FE-010、FE-011、FE-012、FE-013、FE-017、FE-018 复核
6. AND-008、AND-009、AND-012 复核
7. OPS-004 至 OPS-010
8. QA-003 至 QA-010

> 本段规则已归口至 `docs/scope-wide-coding-rule-canonical-V0.01.md` §B-03，本文不再重复记载。
## 19. P0 完成判定

P0 不是以“页面数量”判定，而是以以下端到端链路判定：

1. 平台管理员可以登录后台。
2. 平台管理员可以创建商户、门店、区域、点位、员工、角色和权限。
2a. 平台管理员可以创建、复制、应用和撤销权限模板；临时模板能按有效期和单次有效规则自动失效并留痕。
3. 平台管理员可以创建票种、配置权益、发布票种。
4. 系统可以生成权益实例。
5. 商户员工或设备终端可以扫码预览并核销权益。
5a. 客人侧可以按订单/票发起退款，系统记录退款并对权益做冲正、进入基础退款对账（修订说明 2026-06-07 新增，pboundary-3/D9）。
5b. 客人端可以登录、购票、查票/权益、展示在线防伪二维码、订台付定金、查看积分摘要；礼物兑换独立页面和接口进入 P1。
6. 酒吧可以完成订台、定金、桌台点单、最低消费校验、账单记录、酒水权益使用和支付留痕。
6d. 酒吧正式生产入场/售酒年龄核验必须通过第三方人脸/年龄核验接口或等效设备；供应商未配置时只能测试模拟，不能生产通过。
6a. 供应链可以管理供应商、供应合同、采购周期、库房/库位、库存余额、吧台消耗、客人存酒、盘点报损和积分兑换扣库存。
6b. 平台可以创建并复核经营对象、运营主体、合同主体和结算主体的唯一绑定关系，合同、结算、权限、看板和第三方接入引用同一绑定关系。
6c. 财务可以生成、确认、收付款登记、调整和导出 P0 应收应付台账，覆盖账龄、到期日、主体、来源、差异、附件和留痕。
7. 游乐可以完成项目场次、项目容量（实时在玩人数）控制、项目核销、开放前安全巡检、阻断项暂停、整改复检、主管恢复和异常记录（原含「人工放行」，已废止·见文首口径）。
8. 第三方相关接口可访问，mock adapter、统一 Webhook、轮询校验和差异补偿框架可验收；真实供应商字段待资料到位后补齐。
9. 所有关键业务动作都有事件、审计或调用日志，并能按 P0 操作事件与证据矩阵查询。
10. 平台可以查看经营总览、商户排行摘要和风险预警；商户经营专题看板进入 P1。
11. 160 服务器可以运行前端、后端、数据库、对象存储、备份、日志和回滚流程。
12. P0 验收问题清单已形成，并能作为 P1 排期输入。

## 20. 变更日志

| 日期 | 类型 | 位置 | 内容 | 原因/依据 |
|---|---|---|---|---|
| 2026-06-07 | 改 | §2 P0 默认决策 | 补 P0/P1/P2 边界单一权威裁决（NFC=P1+设备凭证、机器人调度=P2、退款 D9、企微 AI=P2、视频分级） | 《统一口径基准》D8/D9；finding pboundary-1~6 |
| 2026-06-07 | 改 | §2 Android NFC 行 | 员工身份改设备指纹/Keystore 凭证，NFC 真核销=P1 | D8；finding pboundary-2、phone-3 |
| 2026-06-07 | 增 | §8 TKT-008 | 新增退款/撤销记录与权益冲正 P0 任务 | finding pboundary-3；D9 |
| 2026-06-07 | 增 | §19 完成判定 5a | 退款链路纳入 P0 端到端完成判定 | finding pboundary-3；D9 |
| 2026-06-07 收口 | 增 | §6 DB-011~DB-014 | 新增 consent_records / customers / 会员积分 / 退款表 P0 建表任务，与地基新增表呼应 | 被合规/客人端/票务/财务引用却无建表任务。依据 finding critic-1/3/4/6、overclaim-3、C2 |
| 2026-06-07 收口 | 增 | §8 TKT-009/TKT-010 | 新增退款资金流向校验（critic-6，对应 finance-settlement §6B）与收集个人信息前同意采集校验（C2/critic-1，对应 consent_records） | 退款资金流与 PIPL 同意原无 P0 校验任务。依据 finding critic-1/6、C2 |
| 2026-06-08 三轮收口 | 改 | §6 DB-014 | 退款表名由不存在的 `refund_records` 统一为票务权威 `refund_orders`（ticketing settlement-breakdown §8.12），任务产出改为"在 refund_orders 补退款资金流向字段（refund_direction/refunded_by/original_payment_channel）+ project_id"，不新建表 | refund_records 全库无 DDL、与权威 refund_orders 命名冲突；字段清单缺 project_id。依据 finding fix2-conflict-1、project-id-1、R2 |
| 2026-06-08 三轮收口 | 改 | §6 DB-014、本变更日志 | 退款资金流向口径章节引用由误写的 finance §8B 改回实际章节 finance-settlement §6B | finance-settlement 退款资金流向口径实际在 §6B，§8 无 8B 子节。依据 finding fix2-conflict-3 |
| 2026-06-08 三轮收口 | 增 | §3 编号规则、§12A | 新增 PTS 前缀与 §12A 会员积分引擎：PTS-001 入账引擎（消费事件→points_ledger，含计分金额口径/幂等键/退款冲减）、PTS-002 兑换扣库存（联动 stock_movements）、PTS-003 积分过期清零 | 积分有表无引擎，ticketing §10 P0 验收要求兑换扣库存。依据 finding critic2-1、critic2-7 |
| 2026-06-08 三轮收口 | 增 | §3 编号规则、§12B | 新增 CMP 前缀与 §12B 合规批处理：CMP-001 个人信息到期销毁/匿名化批处理、CMP-002 撤回同意级联（引用 data-risk §11.6、foundation §6B.2/§6B.4 契约） | 到期销毁/撤回级联作业只有契约无编码任务，PIPL 删除权在任务层悬空。依据 finding critic2-7 |
| 2026-06-08 本轮复核 | 增 | §1/§3/§4/§6/§9/§9A/§12C/§13/§16/§17/§18/§19 | 新增 supply-chain 和 customer-app 输入文档、SUP/CUST 前缀、DB-015、BAR-009/010、SUP-001~006、CUST-001~006、FE-014/015，并同步里程碑、联调、分派顺序、后续排期和 P0 完成判定 | 供应链和客人 App/小程序已有 PRD/开发设计但 P0 任务清单缺可分派任务，可能导致 160 编码漏派 |
| 2026-06-08 对抗式复核 | 改 | §6 DB-013、§8 TKT-011、§12C CUST-003、§16 分派顺序 | DB-013 补 `point_gifts`；新增 TKT-011 承接票码凭证、防伪串码和动态二维码刷新；CUST-003 改依赖 TKT-011；第二批分派加入 TKT-011 | 防止外部实施方只实现“出票/核销”而漏做二维码防伪凭证，或只做积分兑换记录而漏建礼物库存落点 |
| 2026-06-09 对抗式市场基准复核 | 增 | §1 / §2 / §18 | 补市场基准审计报告作为输入，新增市场增强默认不扩大 P0 的决策行，并补 D-012/D-013 | 防止外部实施方把商户服务工单、费用账龄、酒吧高级账单与卡座会话调整、游乐预约排队误派为 P0 |
| 2026-06-10 总控拍板 | 改 | §2 / §7 / §18 | 收口权限点首批由平台统一预置、实施阶段可补充；纠正 NFC 不能读取二维码的表述；D-012/D-013 改为已明确口径并新增 D-014 合同到期字段颗粒度 | 总控最新拍板与技术可行性复核 |
| 2026-06-10 PM critic 二次补强 | 增 | §1/§3/§6/§12D/§16/§17/§19 | 新增主体绑定和应收应付两份开发设计输入；新增 GOV/FIN 前缀、DB-016/DB-017、GOV-001/002、FIN-001~004，并更新测试数据、分派顺序和完成判定 | PM critic 指出 P0 应收应付台账和四类主体唯一绑定有方向但缺工程落点 |
| 2026-06-10 P0 执行矩阵补齐 | 增/改 | §1/§2/§6/§7/§9/§11/§13/§16/§17/§18/§19 | 新增权限矩阵、事件证据矩阵、端到端验收和供应商接入预留包输入；补 DB-018、AUTH-009、BAR-011、INT-007/008、FE-016/017、QA-008，并更新完成判定 | 用户要求修复和补齐文档；第三方供应商未确定时留接口后续补字段 |
| 2026-06-10 卡座销售提成 | 增/改 | §6/§9/§12D/§17/§19 | 补 DB-019、BAR-012、FIN-005 和分派顺序；销售人员岗位与卡座提成基础规则进入 P0 | 用户新增销售人员岗位与卡座提成规则 |
| 2026-06-10 游乐 P0 安全闭环 | 增/改 | §1/§10/§16/§17/§19 | 新增 `amusement-p0-safety-inspection-spec-v0.1.md` 输入和 AMU-007；游乐页面、测试数据、分派顺序和完成判定同步扩展到安全巡检闭环 | 总入口已要求游乐 P0 阻断式安全巡检，但任务清单原只到 AMU-006，存在可验收缺口 |
| 2026-06-10 审计收口执行 | 改 | §5/§6/§16/§17/§19 | BE-003 改为编码前先产出 P0 OpenAPI 契约草案；DB-006 补安全巡检核心表组；QA-004 覆盖 AND-001 至 AND-011；QA-006 覆盖 OPS-001 至 OPS-009 | 总控确认按推荐执行，修复 OpenAPI 前置、游乐巡检落库和验收依赖遗漏 |
| 2026-06-12 可编码准入收口修复 | 增/改 | §1/§5/§17/§19 | 新增 `openapi-p0.yaml/json`、operation 验收矩阵和代码迁移闸口为输入；新增 BE-000 P0-0 正式后端工程准入；BE-001 改为补齐模块包结构；首批完成判定加入 BE-000 | 防止旧 TypeScript/Fastify/SQLite 原型或缺少 Java/Spring/PostgreSQL/Flyway 工程时误判业务域已可正式并行开发 |
| 2026-06-12 可编码入口包补强 | 增/改 | §1/§1.1/§5 | 新增 `p0-coding-entry-pack-v0.1.md` 为任务输入；反模式排除增加不得恢复 `apps/api` 旧脚本；BE-000 产出明确为 `backend/` 正式骨架和旧脚本阻断 | 防止任务清单和实际命令入口不一致，避免继续运行旧 TypeScript/Fastify/SQLite 原型 |
| 2026-06-12 OpenAPI 契约闸口 | 增/改 | §1.1 | P0 验收前必须通过 `npm run verify:openapi`，检查旧路径、operationId、认证上下文、权限、终端/调用通道、审计事件和泛化请求体 | 防止 OpenAPI 契约在开发过程中回退 |
| 2026-06-12 operation 矩阵同步闸口 | 增/改 | §1.1 | P0 验收前必须通过 `npm run verify:operation-matrix`，检查逐接口验收矩阵是否与 OpenAPI 完全同步 | 防止接口契约已改但权限、事件、终端和验收矩阵仍停留在旧版本 |
| 2026-06-12 客户端旧路径清零闸口 | 增/改 | §1.1/§13/§14/§16/§17 | 新增 FE-018、AND-012；P0 验收前必须通过 `npm run verify:client-routes`，清零 Web/Android 正式联调包中的非正式 `/api/*` 路径 | 当前代码已清零非正式路径；继续由严格闸口防回退 |
| 2026-06-12 客户端 OpenAPI 覆盖闸口 | 增/改 | §1.1/§13/§14/§16 | P0 验收前新增 `npm run verify:client-openapi`；已补齐客户端 77 个正式路径模板和 95 个方法级调用的 OpenAPI 覆盖，并将占位请求体替换为字段级 DTO | 防止客户端只改路径前缀但未补机器契约，防止通用占位请求体进入正式 P0 契约 |
| 2026-06-12 客户端请求字段闸口 | 增/改 | §1.1/§13/§14/§16/§17 | P0 验收前新增 `npm run verify:client-payload`；Web/Android 补出站 snake_case 和入站响应字段适配，OpenAPI 写入请求字段保持 snake_case | 防止“路径正确但字段错误”导致后端 DTO 收不到参数或联调双方各自兼容旧字段 |
| 2026-06-13 OpenAPI 示例闸口和安全基线 | 增/改 | §1.1/§3/§15A/§16/§20 | 新增 `SEC` 前缀、SEC-001 正式安全基线任务、QA-009 安全验收；P0 验收前新增 `npm run verify:openapi-examples`，高风险写接口和外部接入接口必须具备机器可读示例 | 防止供应商和测试继续猜 payload；防止旧 Node/SQLite 安全扫描被误作 Java 21 + Spring Boot 4.x/PostgreSQL 上线依据 |
| 2026-06-13 P0 验证分层收口 | 改 | §1.1/§13/§14/§16 | 将 Web、Android、前后端联调和终端联调中的散列契约命令收口为 `npm run verify:p0-contract`；完整验收仍按 `verify:p0-web`、`verify:p0-env` 和 `verify:p0` 分层执行 | 防止开发、测试和供应商漏跑新增闸口或把契约通过误判为完整 P0 上线通过 |
| 2026-06-13 OpenAPI 追溯附录闸口 | 增/改 | §1/§1.1/§13/§14/§16/§17 | 输入文档和 P0 验收补入 `p0-openapi-contract-closure-appendix-v0.1.md` 与 `npm run verify:openapi-closure`；Web、Android、QA 联调必须同时校验权限、事件、任务簇、终端和样例准入追溯 | 防止只清零旧路径但遗漏权限、事件、终端或供应商 mock 样例准入 |
| 2026-06-13 生产前置台账接口收口 | 增/改 | §1/§16 | 生产前置责任状态补为 P0 轻量系统台账/API，OpenAPI operation 总数更新为 181 个 | 防止生产就绪状态只停留在 Runbook 或人工台账，无法被前端、测试和总控验收 |
| 2026-06-13 首批编码包与生产前置台账收口 | 增/改 | §1/§3/§4/§4.1/§15/§15A/§16/§17 | 新增首批编码包输入、CP 首批编码包执行单元、OPS-010 生产前置资料实施台账、QA-010 台账验收，并将 SEC-001 绑定正式安全基线生成任务 | 防止 BE-001/BE-002 之后继续停留在 smoke 切片；防止安全基线和生产前置资料缺少任务编号、责任和验收入口 |
| 2026-12-22 | 改 | AND-004 | 删去「P1 离线能力预留接口」，不做离线核销 | BSM「核销单位」条；待开发清单第 787 条 |
| 2026-12-22 | 改 | OPS-009 | 凭证台账范围去掉 JWT/Token：后端不签发也不验 JWT，对应证据项已删 | 待开发清单第 877 条 |
