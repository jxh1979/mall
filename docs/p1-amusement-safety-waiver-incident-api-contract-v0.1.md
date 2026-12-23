# P1 游乐安全告知、电子免责与事故工单 API 契约 V0.16

文档类型：Implementation / API Contract

本文档固化 P1-AMUSEMENT-SAFETY-01「游乐安全告知/电子免责、事故工单」的最小可编码契约。P0 安全巡检仍是开放前阻断的唯一主口径；本 P1 模块负责游客/监护人告知确认、免责留痕和事故处理闭环。

## 1. 范围

| 能力 | P1 本次包含 | 本次不包含 |
|---|---|---|
| 安全告知 | 创建、查询项目级安全告知/风险披露/免责文本 | 富文本编辑器、法务版本审批流 |
| 电子免责 | 记录游客或监护人确认、签署方式、版本、证据附件引用 | 第三方电子签 SDK、实名核身 |
| 事故工单 | 创建、处理、关闭事故记录，保留动作流水 | 保险理赔自动化、客服赔付审批 |
| 证据 | 保存附件 ID、图片/视频片段引用 ID | 平台内视频播放、自动视频绑定 |
| 留痕 | 所有写操作幂等并写审计事件 | AI 事故定责 |

## 2. 接口

| Method | Path | Permission | 幂等 | 说明 |
|---|---|---|---|---|
| `GET` | `/api/v1/amusement/safety-notices` | `amusement.safety_notice.view` | 否 | 查询安全告知 |
| `POST` | `/api/v1/amusement/safety-notices` | `amusement.safety_notice.manage` | 是 | 创建安全告知 |
| `POST` | `/api/v1/amusement/safety-notices/{notice_id}/acknowledgements` | `amusement.waiver.acknowledge` | 是 | 记录电子免责/告知确认 |
| `GET` | `/api/v1/amusement/incidents` | `amusement.incident.view` | 否 | 查询事故工单；工作手机、后台网页（第十八批裁决 97⑨） |
| `POST` | `/api/v1/amusement/incidents` | `amusement.incident.create` | 是 | 创建事故工单；工作手机、后台网页（第十八批裁决 97⑨） |
| `POST` | `/api/v1/amusement/incidents/{id}/actions` | `amusement.incident.process` | 是 | 追加事故处理动作；工作手机、后台网页（第十八批裁决 97⑨） |
| `POST` | `/api/v1/amusement/incidents/{id}/close` | `amusement.incident.close` | 是 | 关闭事故工单；工作手机、后台网页（第十八批裁决 97⑨） |
| `POST` | `/api/v1/amusement/incidents/{id}/approve-reopen` | `amusement.safety_inspection.approve_reopen` | 是 | 阻断、重大事故自动暂停后批准恢复营业（`approveAmusementIncidentReopen`），理由必填，只在后台网页（第十八批裁决 97⑭） |
| `POST` | `/api/v1/amusement/incidents/{id}/device-change` | `amusement.maintenance.confirm` | 是 | 修改设备故障的登记设备（第十八批裁决 97⑮） |

## 3. 状态与枚举

| 对象 | 字段 | 枚举 |
|---|---|---|
| 安全告知 | `notice_type` | `safety_notice`/`waiver`/`risk_disclosure` |
| 安全告知 | `status` | `active`/`inactive`/`archived` |
| 事故 | `severity` | `low` 提醒/`medium` 警告/`high` 阻断/`critical` 重大（ENUM:149）；`fault` 不分级、不填，服务端记 `high`（第十八批裁决 97⑬）；`complaint` 不分级、不填，服务端记 `low`、不显示（第十八批 EF 段第 474 条） |
| 事故 | `incident_type` | 登记只收 `accident`（事故，不传即此）/`fault`（设备故障）/`complaint`（游客争议，第十八批 EF 段第 474 条，不进统一异常表）；`over_capacity` 由系统写（第十八批 CV 段第 444 条） |
| 事故 | `status` | `created`/`processing`/`pending_external`/`resolved`/`closed`/`cancelled` |
| 事故动作 | `action_type` | `created`/`commented`/`status_changed`/`closed`/`device_changed`（主管改登记设备，第十八批裁决 97⑮）/`reopen_approved`（事故暂停后批准恢复营业，第十八批裁决 97⑭） |

规则：`closed` 与 `cancelled` 为终态，终态后不得继续处理或关闭。

## 4. 字段

操作人一律取登录人（告知创建人、确认登记人、事故上报人、处置人、关闭人），请求体不传操作人。

### 4.1 创建安全告知

| 字段 | 必填 | 类型 | 规则 |
|---|---|---|---|
| `idempotency_key` | 是 | string | 同一创建请求幂等 |
| `evidence_attachment_ids` | 否 | string[] | 附件/法务材料引用 |
| `project_id` | 是 | string | 所属综合体/项目 |
| `amusement_project_id` | 否 | string | 游乐项目 ID |
| `notice_type` | 是 | enum | 安全告知、免责或风险披露 |
| `title` | 是 | string | 1-160 字符 |
| `content_version` | 是 | string | 文本版本 |
| `content_text` | 是 | string | 告知正文 |
| `status` | 是 | enum | `active`/`inactive`/`archived` |
| `effective_from` | 否 | instant | 生效时间 |
| `effective_to` | 否 | instant | 失效时间 |

### 4.2 电子免责/告知确认

| 字段 | 必填 | 类型 | 规则 |
|---|---|---|---|
| `idempotency_key` | 是 | string | 同一确认请求幂等 |
| `evidence_attachment_ids` | 否 | string[] | 签名、照片、录屏等证据引用 |
| `project_id` | 是 | string | 所属项目 |
| `amusement_project_id` | 否 | string | 游乐项目 |
| `session_id` | 否 | string | 场次 |
| `customer_id` | 是 | string | 客户/游客 ID |
| `visitor_name` | 是 | string | 游客姓名或现场登记名 |
| `signer_name` | 是 | string | 签署人；未成年人可为监护人 |
| `acknowledgement_method` | 是 | string | 如 `onsite_tablet`、`staff_phone`、`miniapp` |
| `content_version` | 是 | string | 确认的文本版本 |
| `content_hash` | 否 | string | 文本哈希，占位给后续法务/电子签 |
| `acknowledged_at` | 否 | instant | 为空时取服务端当前时间 |

### 4.3 创建事故工单

| 字段 | 必填 | 类型 | 规则 |
|---|---|---|---|
| `idempotency_key` | 是 | string | 同一创建请求幂等 |
| `operator_note` | 否 | string | 创建说明 |
| `evidence_attachment_ids` | 否 | string[] | 现场照片等证据附件编号（选填），先经 `uploadEvidenceAttachment` 上传，`business_type` 填 `amusement_incident`（第十八批裁决 97⑪） |
| `project_id` | 是 | string | 游乐项目 ID：须是已登记的游乐项目（否则 404 `PROJECT_NOT_FOUND`），有商户范围的账号只能报本商户的项目（否则 403 `CROSS_MERCHANT_FORBIDDEN`）；不挂商户的账号（平台管理员、最高权限除外）须该游乐项目所属综合体在 `amusement.incident.create` 可触及范围内（含可跨项目角色勾选的综合体），否则 403 `CROSS_PROJECT_FORBIDDEN`，游乐项目没有唯一综合体归属 409 `AMUSEMENT_BUSINESS_DAY_CONFIGURATION_REQUIRED`，没有项目归属 403 `PROJECT_SCOPE_REQUIRED`；处理、关闭同此（入口码 `amusement.incident.process`、`amusement.incident.close`，在幂等之前核）（第十八批 DE 段第 462 条补做 462-R8）；事故归属取项目所属商户 |
| `amusement_project_id` | 否 | string | 不再读取，游乐项目取 `project_id` |
| `incident_type` | 否 | enum | `accident` 事故（不传即此）、`fault` 设备故障、`complaint` 游客争议（第十八批 EF 段第 474 条）；其他取值 400 `VALIDATION_FAILED` |
| `session_id` | 否 | string | 场次 |
| `device_id` | 否 | string | 设备码；`incident_type=fault` 不传即整个项目（停止该项目新增核销，第十八批裁决 97⑩），传了须是该项目已登记的设备（否则 404 `DEVICE_NOT_FOUND`）；`accident`、`complaint` 选填，只作关联记录、不停该台（第十八批裁决 97⑪） |
| `customer_id` | 否 | string | 游客 |
| `severity` | 否（事故必填） | enum | 事故严重度（提醒、警告、阻断、重大）；`high`（阻断）/`critical`（重大）的事故自动停运整个项目；设备故障不分级、不填，服务端记 `high` 只作统一异常表风险级、不显示，停用范围按设备分级判（第十八批裁决 97⑬）；游客争议同样不填 |
| `evacuation_required` | 否 | boolean | 是否需要组织退场（BSM:1264）；工作手机与后台登记设备故障时必选，不传即否；只有 `fault` 能为真，否则 400 `VALIDATION_FAILED`；登记时系统按发生时刻算出当时场内人数 `onsite_people_count`，请求不能填（BSM:1265；第十八批 EF 段第 475 条） |
| `title` | 是 | string | 事故标题 |
| `description` | 是 | string | 事故描述 |
| `reported_channel` | 是 | string | 上报渠道 |
| `occurred_at` | 否 | instant | 为空时取服务端当前时间（登记当时）；可填早于登记的实际发生时刻，晚于登记 400 `VALIDATION_FAILED`；设备故障停用起点（阻断时间）按登记时刻，放行的「故障之后」按发生时刻（第十八批裁决 97⑫） |

### 4.4 处理和关闭事故

| 字段 | 必填 | 类型 | 规则 |
|---|---|---|---|
| `idempotency_key` | 是 | string | 同一动作幂等 |
| `operator_note` | 处理必填，关闭可选 | string | 处理说明 |
| `evidence_attachment_ids` | 否 | string[] | 证据引用 |
| `target_status` | 处理必填 | enum | `processing`/`pending_external`/`resolved` |
| `resolution` | 关闭必填 | string | 结论和处理结果 |
| `evacuation_required` | 否 | boolean | 只用于处理：改正是否需要组织退场，不传即不改；只有设备故障能带 |
| `evacuated_at` | 否 | instant | 只用于处理：全部人员实际退出时刻，不早于发生时刻（按分钟比）、不晚于当时，也不能同时传 `evacuation_required` 为否，否则 400 `VALIDATION_FAILED`；填了即视为需要组织退场；本次 `operator_note` 即应急处置经过，一单以最近一次登记的为准（第十八批 EF 段第 475 条） |

改登记设备（`changeAmusementIncidentDevice`，第十八批裁决 97⑮）：请求体 `idempotency_key`、`reason`（修改理由，写进处置记录 `device_changed`、不进审计）必填，`device_id` 不传或为空即整个项目，传了须是该项目已登记的设备（否则 404 `DEVICE_NOT_FOUND`）；只限设备故障（否则 400 `VALIDATION_FAILED`），已关闭的单也可改；有商户范围的账号只能改本商户的单（403 `CROSS_MERCHANT_FORBIDDEN`）；登记或处理过本单的人 409 `SINGLE_HAND_CLOSE_FORBIDDEN`（最高权限本人除外）；与现登记设备相同 400 `VALIDATION_FAILED`。改过登记设备的人算处理过本单，不能自己关单。

## 5. 事件

| 动作 | 成功事件 | 失败事件 |
|---|---|---|
| 查询安全告知 | `amusement.safety_notice.list` | 暂不单列 |
| 创建安全告知 | `amusement.safety_notice.create` | `amusement.safety_notice.create_failed` |
| 电子免责确认 | `amusement.waiver.acknowledge` | `amusement.waiver.acknowledge_failed` |
| 查询事故 | `amusement.incident.list` | 暂不单列 |
| 创建事故 | `amusement.incident.create` | `amusement.incident.create_failed` |
| 处理事故 | `amusement.incident.action` | `amusement.incident.action_failed` |
| 关闭事故 | `amusement.incident.close` | `amusement.incident.close_failed` |
| 改登记设备 | `amusement.incident.device_changed` | `amusement.incident.device_change_failed` |
| 事故暂停后批准恢复营业 | `amusement.incident.reopened` | `amusement.incident.reopen_rejected` |

## 6. 错误处理矩阵

| 错误 | 响应码 | 业务码 | 处理 |
|---|---|---|---|
| 缺少幂等键 | 400 | `VALIDATION_FAILED` | 拒绝写入 |
| 必填字段缺失 | 400 | `VALIDATION_FAILED` | 拒绝写入 |
| 枚举非法 | 400 | `VALIDATION_FAILED` | 拒绝写入 |
| 安全告知不存在 | 404 | `SAFETY_NOTICE_NOT_FOUND` | 拒绝确认 |
| 事故不存在 | 404 | `INCIDENT_NOT_FOUND` | 拒绝处理 |
| 事故已关闭 | 409 | `INCIDENT_CLOSED` | 拒绝继续处理 |
| 登记或处理过本单的人关闭事故（最高权限本人除外） | 409 | `SINGLE_HAND_CLOSE_FORBIDDEN` | 拒绝关闭，须由其他人或最高权限关闭 |
| 登记或处理过这起事故的人批准恢复营业（最高权限本人除外） | 409 | `SINGLE_HAND_CLOSE_FORBIDDEN` | 拒绝批准，须由其他主管或最高权限批准 |
| 需要组织退场的设备故障没登记全部人员实际退出时刻就关闭 | 409 | `EVACUATION_NOT_RECORDED` | 拒绝关闭，先登记退出时刻（第十八批 EF 段第 475 条） |
| 批准恢复营业的不是阻断、重大级别事故 | 409 | `INCIDENT_REOPEN_NOT_APPLICABLE` | 拒绝批准 |
| 批准恢复营业时开放条件未满足 | 409 | `SAFETY_BLOCKED` | 拒绝批准，项目保持暂停 |
| 批准恢复营业时项目不在事故自动暂停中 | 409 | `PROJECT_NOT_INCIDENT_PAUSED` | 拒绝批准，营业态不动 |
| 幂等冲突 | 409 | `IDEMPOTENCY_CONFLICT` | 要求换 key 或查询原请求 |

## 7. Test Case Specifications

| Test ID | 类型 | 验收点 |
|---|---|---|
| AMU-P1-UT-001 | Unit | 创建安全告知缺少项目返回 `VALIDATION_FAILED` 并写失败审计 |
| AMU-P1-UT-002 | Unit | 创建安全告知成功写入记录和审计事件 |
| AMU-P1-UT-003 | Unit | 对不存在的安全告知确认免责返回 `SAFETY_NOTICE_NOT_FOUND` |
| AMU-P1-UT-004 | Unit | 免责确认保存签署人、文本版本、确认方式和证据引用 |
| AMU-P1-UT-005 | Unit | 事故创建写初始动作流水 |
| AMU-P1-UT-006 | Unit | 事故处理可变更到处理/外部待办/已解决 |
| AMU-P1-UT-007 | Unit | 事故关闭后继续处理返回 `INCIDENT_CLOSED` |
| AMU-P1-MVC-001 | Controller | 7 条接口均校验精确权限 |
| AMU-P1-IT-001 | Integration | V024 创建表、索引、权限和平台管理员授权 |
| AMU-P1-IT-002 | Integration | JDBC 能保存并读取安全告知、免责确认、事故和动作 |

## 8. References

| Topic | Location |
|---|---|
| 本切片计划 | `docs/superpowers/plans/2026-06-14-p1-amusement-safety-waiver-incident.md` |
| P1 路线 | `docs/master-roadmap.md#阶段-8-市场基准增强与-saas-化深度能力` |
| 游乐 P0/P1 边界 | `docs/amusement-p0-safety-inspection-spec-v0.1.md` |
| 游乐开发设计 | `docs/amusement-operations-development-design.md` |
