# 游乐设施运营系统开发设计文档 V0.29

> **口径修订（2026-08-06 R10）：「人工放行」已废止**——ENUM「核销记录状态」条 明确「**系统不提供人工放行：核销要么成功、要么拒绝或失败，任何岗位、任何权限都不能以人工方式让一笔不满足规则的核销通过**」（DEC-CFG-2026-08-03-12 / DEC-R6-08）。本文原有的「人工放行」流程（§6.5）、表 `AmusementManualOverride`、状态取值 `manual_override`、端点 `/api/v1/amusement/manual-overrides`、权限点 `amusement.verification.override`、事件 `amusement.verification_overridden`、指标与页面入口**一律废止**，废止处就地标注；已实现的表、端点与取值待代码轮下线，期间不得新增调用、不得新写入。

> **口径修订（2026-08-06 R10）：「场次容量／三维度容量」已废止**——BSM「容量控制」条 明确「**只按单个游乐项目的实时在玩人数控制容量，不再按场次/时段或点位/设备另设容量；排队人数不占用容量**」（DEC-R5-2026-08-04-04；R8 用户裁决 D-02）。本文原「按项目 + 场次/时段 + 点位/设备三维度取最小可放行余量」的容量判定口径**整体废止**，一律改为「**项目容量（实时在玩人数）**」单维；双阈值不变（运营容量软上限告警放行、安全容量硬上限阻断并自动停运）。`amusement_capacity_config`、`amusement_capacity_snapshot` 的场次维与点位/设备维字段待代码轮下线，期间不得据以新增受控维度。

> 版本：V0.29 ｜ 最后更新：2026-12-25 ｜ 迁移证据：保留历史迁移记录；TK-17/18 新增 V483/V484/V487 ｜ 状态：现行；本批同步单项目容量、营业日配置与实际结束实现，未完成项仍单列。
> 新功能承接见 docs/v099-v124-feature-implementation-and-acceptance-spec-v0.1.md
> <!-- 文档goalP3(2026-06-20)：补版本/日期/覆盖迁移头，未改正文 -->
>
> **M07 收口（2026-09-01）**：现行容量仅为单项目实时在玩人数；电子预约排队、人工放行、离线游乐核销、场次/点位设备容量均为已废止待下线实现。补出场自动扣减、设备关键/辅助分级、点位顺序巡检、全园故障、营业日/项目时区、游乐商户隔离和结算输出；代码事实核到 V385。
>
> **M07 二轮复审（2026-09-01，V0.03）**：P1 增强只保留动态容量；事故/故障/投诉记录、设备状态和现场核验留痕按现行业务承接。`approveReopen` 当前只联动 `maintenance/closed → open`，对 `paused` 不强制翻转，完整恢复闭环仍有代码缺口。第十八批裁决 97⑭：阻断、重大事故自动暂停（`paused`、`auto_paused_reason=safety_incident`）改由 `approveAmusementIncidentReopen` 主管批准恢复（见 §5.1.1、§8.8），巡检 `approveReopen` 本身仍不翻 `paused`。
>
> **M07 三轮复审（2026-09-01，V0.04）**：游乐报表按现行 P0 经营看板承接；P2 增强仍严格限定为客流预测、自动调度、智能安全预警、游客体验分析。
>
> **M07 门禁同步（2026-09-01，V0.05）**：仅把变更日志中的 BSM 经营看板引用补全为唯一条目名，并同步 HTML 权威锚点治理镜像；不改变任何业务口径。
>
> 2026-07-04 逻辑一致性修订：现场核销统一二维码扫码——作废 NFC 腕带/手环核销与闸机 NFC 联动。改动处：§3 核销员权限、§6.4 项目核销流程、§7.7 核销记录 method 取值、§7.9 设备类型、§10.1 核销员作业、§12.2 安卓端承接、§12.3 第三方设备、§16 P2、§17 排期。硬件"NFC 读卡器/NFC 手环"标不再采购。（注：私人手机身份绑定早已改 Keystore 设备凭证，与本次无关，保持不动）

> **✅ R7 复审上修标注（2026-06-19，只读核验真实迁移/代码后回填）**
> R5 横幅与下方 D11 原标注的四项缺口已在本会话 P0 实现并落库（V081/V082/V083，且代码已接线），以下上修；仅"一体机端侧实际集成"保持开放。
> - **✅ 检修整表 + 恢复营业联动已落地（V081）**：新建 `amusement_maintenance_record`（检修单位复用供应链供应商 supplier_category∈{maintenance,service}、工程师、检修结果、异常说明、来源终端/点位结构化、`supervisor_confirmed_by`/`resume_business_at`）；主管确认恢复时联动写 `amusement_projects.open_status`(maintenance→open)，`AmusementMaintenanceService` 提供提交检修 / `confirm-resume` 端点；CHECK 硬约束确认前不得由 maintenance 流转回 open。
> - **✅ 现场核销校验票务权益已落地（V082）**：新建 `amusement_project_entitlements`（项目↔权益类型绑定）；`AmusementService.createVerification` 经 `AmusementEntitlementGateway` 在线校验存在/active/有效期/剩余次数/游乐类/绑定本项目，不可用即拒绝（`ENTITLEMENT_USED`/`ENTITLEMENT_EXPIRED`/无剩余次数等）。第十八批 AH 段 239-R1 起游乐侧只拦未生效，票面到期改由票务侧消费回调复核，本场已检票的票本场内不受票面有效期截断。当前“项目无任何绑定配置时仅校验游乐类放行”的兼容回退与 HTML“绑定哪些票务权益可以使用这个项目”不一致，登记为待修代码缺口。
> - **✅ 三维度容量已落地（V083）**（**口径已废止·见文首口径**：三维度容量整体作废，现行只按项目实时在玩人数单维控量；本条只记录当时的落地事实）：新建 `amusement_capacity_config`（点位/设备维并发容量）+ `amusement_capacity_snapshot`（项目/场次/点位设备各维在场计数物化），核销按"项目安全上限 / 场次 / 点位设备"三维度取最小可放行余量原子 check+increment；仅校验已配置受控维度，未配置维度退化为场次单维。
> - **端侧现状（M07 复核）**：`apps/android-terminal/` 已有游乐在线核销、检修提交和主管确认恢复调用；原“无 amusement/safety 实际端侧集成”已失效。在线核销与检修链可复用；游乐离线核销违反 HTML“必须在线、不做离线核销”，已于第十八批 O 段第 129 条下线（安卓离线核销队列与同步入口、后端离线同步与离线权益包接口均已删除）。
> - **验收口径（已正式）**：检修主管确认通过后项目 `open_status` 自动恢复为 `open`；无有效/未绑定本项目权益核销失败并返回明确原因；项目容量（实时在玩人数）余量为 0 即拒绝（`session_full`）（原按「场次/三维度容量」，已废止·见文首口径）。

本文档覆盖【游乐设施运营系统：项目、场次、核销、巡检】的开发级设计。目标是让后端、前端、安卓端、数据分析和第三方设备对接可以直接按本文档拆任务和编码。

## 1. 系统定位

游乐设施运营系统负责综合体内主题游乐项目的日常运营。现行闭环覆盖项目档案、开放计划、场次安排、项目容量（实时在玩人数）、票务权益在线核销、团体/包场、阻断式安全巡检、整改复检和主管恢复审批；电子预约排队与人工放行已废止。经 James 2026-09-01 批准，P1 增强为动态容量，P2 增强为客流预测、自动调度、智能安全预警和游客体验分析，边界见 §14。

业务已确认：容量只按单个游乐项目的实时在玩人数控制，不按场次/时段或点位/设备另设容量；排队不占容量。票务二维码必须在线核验，不做离线核验。

本系统不负责售票和通票定价。售票、订单、支付、退款和权益生成归属于票务通票系统；游乐系统只消费票务系统生成的游乐权益实例，并把核销结果、容量结果和异常事件回写给票务和事件中心。

## 2. 业务边界

### 2.1 本系统负责

- 游乐项目档案维护。
- 项目开放日历、开放时段和场次配置。
- 项目容量控制只按具体项目实时在玩人数；场次/时段和点位/设备不得成为容量维度。
- 员工现场辅助入场；客人按现场实体队伍先后入场，摄像头估算只用于现场大屏提示，不形成电子顺序。
- 单项目票、通票内游乐权益的在线核销；不提供快速通道或离线游乐核销。
- 项目设备状态管理。
- P0 开放前安全巡检、营业中抽检、阻断项暂停、整改复检和主管恢复审批。
- 记录事故、故障、投诉及其复核留痕；不据此新增 HTML 未批准的深度事故工单能力（原含「人工放行」，已废止·见文首口径）。
- 安卓端现场核销和巡检作业。
- 游乐运营数据指标输出。

### 2.2 本系统不负责

- 售票订单和支付。
- 通票权益生成。
- 财务分账和结算主逻辑。
- 视频监控平台自身录像存储。
- 第三方闸机、NFC 厂商协议的底层驱动（⚠️ 2026-07-04 现场核销统一二维码扫码，闸机 NFC/NFC 手环不再采购，本项作为历史边界保留）。

这些能力分别由票务通票系统、结算系统、第三方集成系统、视频证据中心和安卓设备端承接。

### 2.3 游乐公司、游乐商户与结算输出

- 游乐票与游乐核销收入统一归游乐公司全额确认，不按经营域比例拆给游乐商户；游乐公司再按已批准的内部结算价或域内规则，与实际提供服务的游乐商户结算。
- 游乐系统必须向结算域输出具体项目、权益核销事实、实际服务游乐商户、锁定的内部结算价或域内规则版本及业务时间，不在本域自行计算财务分账主逻辑。
- 游乐/乐园商户只可访问本商户授权范围内的项目、场次安排、实时在玩人数容量、核销、巡检、检修、异常、员工和看板；其他商户数据、平台全局配置和跨项目数据由后端拒绝并留痕。

## 3. 角色与权限

| 角色 | 权限范围 |
|---|---|
| 平台管理员 | 管理全部项目、规则、容量上限配置、异常、报表；不得人工改实时在玩人数 |
| 游乐运营经理 | 管理本商户或本园区项目、开放计划、场次、员工排班 |
| 项目主管 | 管理指定项目的场次安排、容量上限配置、暂停、恢复、事故；不得人工改实时在玩人数 |
| 核销员 | 二维码扫码核销、查看当前场次、处理普通异常（⚠️ 2026-07-04 作废 NFC 腕带核销，现场核销统一二维码扫码） |
| 巡检员 | 提交开园、闭园、定时巡检记录 |
| 安全负责人 | 审核事故、故障恢复、高风险异常（原含「人工放行」，已废止·见文首口径） |
| 商户管理员 | 查看本商户项目数据、配置本商户项目基础信息 |
| 数据分析员 | 查看聚合指标，不可改业务数据 |

权限控制必须同时校验：

- 商户范围。
- 门店/园区范围。
- 项目范围。
- 岗位角色。
- 设备绑定和当班状态。
- 高风险操作二次授权。

## 4. 领域模型

### 4.1 核心聚合

| 聚合 | 说明 | 聚合根 |
|---|---|---|
| 项目聚合 | 游乐项目、限制条件、容量、状态 | AmusementProject |
| 开放计划聚合 | 日历、开放时段、场次 | AmusementSchedule |
| 核销聚合 | 权益核销、失败记录（原含「人工放行」，已废止·见文首口径） | AmusementVerification |
| 设备与巡检聚合 | 设备状态、巡检模板、巡检记录、定期检修记录 | AmusementDevice |
| 事故异常聚合 | 事故、故障、投诉、处理记录 | AmusementIncident |

### 4.2 核心对象

| 对象 | 说明 |
|---|---|
| AmusementProject | 游乐项目档案 |
| AmusementProjectRule | 项目限制规则，如身高、年龄、健康限制 |
| AmusementSchedule | 项目开放日历 |
| AmusementSession | 具体场次或开放时段 |
| AmusementCapacitySnapshot | 项目实时在玩人数快照；场次/点位设备维为已废止实现 |
| ParkCapacity | 园区容量；仅承接 HTML 原文，HTML 未定义算法，不得自行实现控制规则 |
| AmusementVerification | 核销记录 |
| AmusementManualOverride | 人工放行记录（**已废止·见文首口径**，待代码轮下线，不得新写入） |
| AmusementDevice | 项目设备 |
| AmusementDeviceStatus | 当前设备状态快照；状态变更历史由审计事件承载 |
| SafetyCheckTemplate | 巡检模板 |
| SafetyCheckItem | 巡检项 |
| SafetyCheckRecord | 巡检记录 |
| AmusementMaintenanceRecord | 一体机/设备定期检修记录（含检修单位、工程师、结果、主管确认恢复营业） |
| AmusementCapacityConfig | 点位/设备并发容量配置（**已废止待下线**，不得据以新增受控维度） |
| AmusementIncident | 事故、故障、投诉 |
| AmusementIncidentAction | 事故处理动作 |

## 5. 状态机

### 5.1 项目状态机

> 业务目标严格对齐 HTML 七态；当前数据库 `open_status` 仍只有 `open/paused/closed/maintenance` 四值，`unopened/preparing/abnormal` 为待改实现缺口。不得用 `draft/archived` 扩展业务状态。

| 状态(英文 code) | 中文 | 说明 |
|---|---|---|
| unopened | 未开放 | 已建档但暂未运营，不允许核销 |
| preparing | 准备中 | 筹备/开放前检查中，可配置规则和场次、可巡检，不允许正式放行 |
| open | 开放中 | 正常开放，可核销放行 |
| paused | 暂停 | 临时暂停，如天气、轻微故障；暂停核销，保留现场等待估算和已入场事实 |
| maintenance | 检修中 | 长期停机检修中，不允许核销；定期检修触发，恢复营业须主管确认 |
| abnormal | 异常 | 存在故障、安全或经营争议，需处理和复核（PRD 6 态之"异常"） |
| closed | 已关闭 | 当日运营结束或长期关闭，不再开放 |

> maintenance 归并确认：游乐设施"定期检修"期间项目置 `maintenance`（设备同步置设备级 `maintenance`）；轻微/临时故障置 `paused`；安全或经营争议置 `abnormal`。三者对客均"不可核销"，差异在恢复路径（见 5.1.1）。

流转规则：

```mermaid
stateDiagram-v2
    [*] --> unopened
    unopened --> preparing
    preparing --> open
    open --> paused
    paused --> open
    open --> maintenance
    paused --> maintenance
    open --> abnormal
    paused --> abnormal
    maintenance --> abnormal
    maintenance --> open : 须主管确认恢复营业
    abnormal --> open : 须复核/主管确认
    open --> closed
    paused --> closed
    abnormal --> closed
```

#### 5.1.1 检修恢复营业约束（状态机硬约束）

> 修订说明（2026-06-07）：将"主管确认前不可恢复营业"写为状态机约束（kiosk-4 建议）。依据 PRD §11 已确认规则"检修完成后必须由主管确认，游乐设施才能恢复营业"。

- 项目处于 `maintenance`（或设备处于 `maintenance`）时，**禁止**任何系统/角色直接将状态流转回 `open`。
- 唯一恢复路径：先提交检修记录（`amusement_maintenance_record.result = pass`），再由主管执行"主管确认恢复营业"（`supervisor_confirmed_by` 非空、写入 `confirmed_at`），系统据此把 `resume_business_at` 置当前时间并允许 `maintenance → open`。
- 检修记录 `result = fail` 或主管未确认时，状态保持 `maintenance`/`abnormal`/`paused`，核销 API 一律拒绝（失败原因 `project_closed`/`project_not_allowed`）。
- 同一约束适用于 `abnormal → open`：必须有复核/主管确认动作留痕。
- 事故自动暂停的 `paused → open`（第十八批裁决 97⑭）：阻断、重大事故自动暂停（`auto_paused_reason=safety_incident`）的项目不自动恢复，须主管批准恢复营业（`POST /api/v1/amusement/incidents/{incidentId}/approve-reopen`）：与硬超容自动恢复同一套开放判定，登记或处理过这起事故的人不能批（最高权限本人除外）；只把 `paused` 且原因为 `safety_incident` 的项目改回 `open` 并清空原因，否则 409 `PROJECT_NOT_INCIDENT_PAUSED`。

### 5.2 场次状态机

| 状态 | 说明 |
|---|---|
| scheduled | 未开始 |
| checkin_open | 入场中 |
| —（派生展示） | 已满员；由项目实时在玩人数自动推算显示，不持久化、不可人工设置 |
| running | 体验中 |
| completed | 已结束 |
| cancelled | 取消 |
| abnormal | 异常 |

关键规则：

- 场次只用于运营安排和状态展示，不承载独立容量；“已满员”只由所属项目实时在玩人数达到项目容量时自动推算，不使用持久化 `full` code。
- 场次取消后，系统标记受影响的未核销权益，按票种、合同或活动规则支持延期、退款或人工审批处理；不生成预约释放或改期流程。
- 获授权现场负责人可在实际清场完成后提前结束该游乐项目场次，结束事件触发系统清零；仍有人在场不得提前清零。已售未履行权益按既有取消、补偿规则办理，整张综合体通票及正常酒吧权益不因单个项目提前结束而终结。
- 场次异常时禁止新增核销；任何岗位、任何权限都不得人工放行，也不得人工扩大安全容量。

### 5.3 电子预约（已废止）

电子预约不属于现行业务，`pending/confirmed/queued/called/checked_in/no_show/cancelled/expired` 预约状态不得新写入；现有数据库和 OpenAPI 承载登记为须下线实现，不得据以反向定义业务。

### 5.4 电子排队号（已废止）

系统不生成排队号、电子顺序、叫号或过号状态。客人按现场实体队伍先后入场；摄像头只统计人形数量并估算等待时间，结果只在现场大屏提示，不产生电子排队权利。现有排队表与 OpenAPI 端点登记为须下线实现。

### 5.5 核销状态机

| 状态 | 说明 |
|---|---|
| success | 成功 |
| rejected | 拒绝（规则不允许） |
| failed | 失败（设备或网络原因） |
| reversed | 已冲正 |
| anomaly | 异常：平台已记成功并扣次，但现场未放行或实际交付有争议，需主管核实；保留原成功与扣次事实 |

> 对外只允许上述 HTML 五态，不设「预检通过」或独立「待复核」态。普通规则拒绝用 rejected，明确设备/网络失败用 failed；履约争议进入 anomaly 后由主管按既有冲正、恢复次数或补偿规则处理，不自动退款。复核沿 ENUM「异常状态的统一出口」办理，不以进入异常撤销原成功记录。旧实现的 `pending_sync`、`conflict` 和 `manual_override` 均已废止待下线，不得新增写入。

核销失败原因：

- ticket_not_found
- entitlement_not_found
- entitlement_used
- entitlement_expired
- project_not_allowed
- session_full
- project_closed
- device_not_authorized
- duplicate_verification
- risk_blocked

### 5.6 巡检状态机

| 状态 | 说明 |
|---|---|
| draft | 草稿 |
| submitted | 已提交 |
| passed | 通过 |
| warning | 警告 |
| blocked | 阻断 |
| rectifying | 整改中 |
| rechecked | 已复检 |
| reopen_pending | 等待主管恢复 |
| reopened | 已恢复 |
| cancelled | 取消 |

> 本文旧稿曾提出 `conditional_pass`，但 V114 并未创建该取值；James 2026-09-01 已明确删除，不得进入业务状态或后续迁移。V114 当前结构化结论仍为 `pass/fail/pending_rectification`，与 HTML 的“通过/警告/阻断”尚需代码映射收口。生命周期状态与单项结论可以分字段承载，但对外只得映射为本表口径。

### 5.7 事故状态机

| 状态 | 说明 |
|---|---|
| reported | 已上报 |
| acknowledged | 已确认 |
| processing | 处理中 |
| waiting_external | 等待外部处理 |
| resolved | 已解决 |
| closed | 已关闭 |
| escalated | 已升级 |

## 6. 核心业务流程

### 6.1 项目建档流程

1. 平台管理员或游乐运营经理创建项目。
2. 绑定商户、门店、区域、入口点位。
3. 配置项目类型、体验时长、单个项目的运营容量（软上限）、安全容量（硬上限）、限制条件和设备关键/辅助分类；不配置场次/时段或点位/设备容量。
4. 电子预约排队、快速通道和离线游乐核销均保持关闭；现有相关字段与实现待下线。
5. 设置项目状态为准备中。
6. 完成巡检模板和开放计划后，项目可转为开放。
7. 写入 `amusement.project.created` 和 `amusement.project.opened` 事件。

### 6.2 场次配置流程

1. 运营经理选择项目。
2. 创建开放日历。
3. 配置开放时段或固定场次。
4. 配置场次起止时间与入场时间窗口；场次不配置独立容量或预约时间。
5. 系统生成场次并置为 `scheduled`（未开始）。
6. 到达入场窗口后转为 `checkin_open`；满员状态只按项目实时在玩人数推算。
7. 写入 `amusement.session.created` 事件。

### 6.3 电子预约排队流程（已废止）

不实现创建预约、电子排队、叫号、过号或快速通道。现有代码、数据库表和 OpenAPI 路径属于须下线实现；现行流程只有现场实体排队、现场大屏等待时间提示和在线权益核销。

### 6.4 项目核销流程

1. 安卓端扫描二维码。⚠️ 2026-07-04 作废：现场核销统一二维码扫码，不再读取 NFC 腕带。
2. 后端识别票实例和权益实例。
3. 在线校验项目、权益指定场次（如有）、有效期、剩余次数、设备权限和容量。**容量只按该项目的实时在玩人数单维判定**（原「按三维度取最小可放行余量」**已废止·见文首口径**）。
4. 校验通过后扣减权益。
5. 写入核销记录。
6. 更新项目容量（实时在玩人数）快照（原「同时刷新场次维与点位/设备维度快照」**已废止·见文首口径**，见 7.x amusement_capacity_snapshot）。
7. 写入事件中心。
8. 返回核销结果给安卓端。

#### 6.4.1 出场自动扣减

1. 项目出口的闸机或摄像头感应到人员通过。
2. 系统匹配该人在本项目的有效入场记录；匹配成功时自动把项目实时在玩人数减一。
3. 同一次入场只允许扣减一次；重复经过不重复扣减，没有入场记录的经过不扣减。
4. 按场清场的场次型项目由场次结束事件触发系统清空；包括获授权现场负责人确认实际清场完成后提前结束的场次，不提供直接修改人数的动作。
5. 任何岗位（含主管与最高权限）都不得手工修改、清零或修正在玩人数。当前 `/verifications/exit` 依赖扫码、`manual-overrides` 允许人工修正，均为须下线代码缺口，不是目标流程。

#### 6.4.2 营业日与项目时区

- 游乐规则中的“当天”“每天”一律按营业日计算，默认当日 10:00 至次日 10:00；每个综合体的游乐业务统一一套营业日，不同综合体分别配置，不按单项游乐设备配置，也不是全平台共用一个 amusement 域取值。起止时点仍为安全阈值，调整须最高权限审批、留痕并配置上下限。
- 日期、场次归属与巡检有效期必须使用项目所在地时区，禁止使用服务器默认时区；配置变更只影响未来记录，不回改历史。
- **TK-17 配置及统计实现（V483）**：`amusement_business_day_configs` 按真实综合体存所在地时区、日切小时、上下限、未来生效时间、审批原件和版本；审批沿真实组织链及最高权限终审（第十八批 CZ 段第 434 条 434-R1、434-R2 起，持授权 U 盘密钥的最高权限本人提交的即批准、不建复核单、`review_id` 为空，同一时点已有已批准版本 409 `AMUSEMENT_BUSINESS_DAY_VERSION_CONFLICT`；`ADM-AMU-008` 对最高权限本人按钮写「提交（最高权限本人提交即批准）」、不显示组织链最终审批人）。审批晚于拟生效时点时标记过期并重新提交，不倒填生效。旧全域 amusement 日切写入口拒绝，不生成全局假配置。
- **第十八批第 1 条（V553）**：该表即综合体营业日（BSM L1682「按综合体分别配置」），同综合体的非酒吧钱账同用这一套（第十八批 FY 段第 1059 条 1059-R2、V993 起每个综合体自带一条已批准的出厂版本 V0.01，上午 10 点起、次日 7 点闭店，上下限为空，新建综合体时同样落一条；游乐核销与场次在运营改配之前按它办，不再因没配营业日被拒）；补闭店小时及上下限（出厂 7 时，提交必填）。酒吧另按每家酒吧配置（`bar_business_day_configs`）。后台页改名「营业日配置」，综合体／酒吧切换。
- `AmusementBusinessDayService` 计算各综合体有效窗口，入场与场次保存当时版本和起止边界；指标明细、聚合与小时客流共用 `AmusementBusinessDayAnalytics`，综合体范围按实际归属过滤；缺资料不以服务器时区或其他域窗口替代。
- 后台入口 `ADM-AMU-008` 提交完整新旧快照并可查看审批原件；证据上传与读取分别核业务权限和证据权限的真实综合体交集。
- **当天无限票入场实现（V487）**：两种在线核销入口通过 `TicketAmusementAdmissionService` 和现有共享幂等链办理；真实综合体已审批窗口写入 `entitlement_business_day_activations`，首刷扣一次，同一锁定窗口再次入场不重复扣次或发送奖励、结算事件。每次真实入场都保留游乐与票务关联事实；缺真实游乐项目明确拒绝，不再回退服务器自然日。容量失败仅回补本次尚未完成入场的激活，冲正保留原件。真实终端编号与游乐资产码分别核对，不把资产码写进票务终端外键；动态凭证按请求令牌与持久化摘要对应事实验签，不恢复明文存储。
- **第十八批 AH 段（第 219 条 219-R1 及补充、第 239 条 239-R1）**：`TicketAmusementAdmissionService` 消费与预览在扣次前调 `TicketVerificationService.requireAmusementSessionShare`（第十八批 CC 段 400-R1 起当天无限权益在当天首次入场时同样调，当天已激活的再入不调）——同人份有入场类权益的票内游乐须本场（订单综合体本营业日）已检票、本场按一份封顶，否则 409 `ENTITLEMENT_SESSION_NOT_CHECKED_IN` / `ENTITLEMENT_SESSION_SHARE_USED_UP`、不扣次；`AmusementService` 只拦权益未生效，票面到期由票务侧 `requireAmusementConsumption` 复核，本场已检票的票本场内放行；V619 去掉 `uk_amusement_verifications_active_entry`，同一权益同一场次可有多条未释放成功入场，并发扣次仍由权益行锁与原子扣次守住。
- **第十八批 CC 段（第 399 条 399-R1、399-R2，V770；第 400 条 400-R1、400-R2）**：`entitlement_templates.amusement_project_id`（V770，外键 `amusement_projects`）记游乐权益指定的游乐项目；`TicketCatalogService.createEntitlementTemplate` 经 `AmusementTemplateProjectGuard.requireProjectProvider` 校验游乐类必填、项目存在、项目已登记经营商户的提供方须为该商户，并对游乐类模板一律落 `consumption_window=unlimited_in_day`；`TicketingAmusementEntitlementGateway` 经模板号把指定项目带入 `AmusementEntitlementView.amusementProjectId`，`AmusementService.performAmusementVerification` 在项目↔权益类型绑定校验之后、扣次之前判指定项目与入场项目不一致即 409 `ENTITLEMENT_NOT_FOR_PROJECT`；`AmusementProjectRecord.merchantId` 随项目返回。`TicketAmusementAdmissionService` 消费与预览在当天未激活时先数同父票同人份（同一 `compensation_item_id` 为一组，原票为一组；无父票的不数）各权益在 `entitlement_business_day_activations` 中已激活的其他营业日数，达到本条 `total_times` 即判用完（消费 409 `ENTITLEMENT_USED`、预览 `allowed=false`），不扣次。
- **验证边界**：当天无限、真实凭证及24小时奖励链、出场并发、闭场／暂停后的原请求重放已完成定向数据库测试；撤权或改变原请求事实仍拒绝。出口自动感应、真实设备与外部供应商联调另列，不能据此宣称完整设备链交付。

> **~~三维度容量校验规则~~（修订说明 2026-06-07，amuse-1 / PRD §11 已确认规则 1）——本规则于 2026-08-06 R10 整块废止**：
> 依据 BSM「容量控制」条「只按单个游乐项目的实时在玩人数控制容量，不再按场次/时段或点位/设备另设容量；排队人数不占用容量」
> （DEC-R5-2026-08-04-04；R8 用户裁决 D-02）。原规则（按项目 + 场次/时段 + 点位/设备三维度分别算余量、取最小值放行、
> 任一维度为 0 即拒绝、三维度均未配置时退化为场次维度）**一律作废**，不得再据以开发或验收。
>
> **现行容量判定口径（单维 + 双阈值）**：
> 1. 判定基准只有一个——该游乐项目的**实时在玩人数**；排队人数不占用容量，排队本身不设人数上限。
> 2. **安全容量（硬上限）**：物理满员即阻断核销入场并自动让该项目停止运营，任何岗位、任何处置方式都不可绕过。
> 3. **运营容量（软上限）**：仅经营建议线，超过时告警提示、仍可放行；处置方式后台可配「记录异常事件」（出厂默认）或「仅提示」，两者都不改变硬上限的阻断与自动停运。
> 4. `amusement_sessions.capacity`/`used_capacity`、`amusement_capacity_config.max_concurrent`、`amusement_device.max_concurrent` 等场次维与点位/设备维字段**不再参与放行判定**；TK-15 已将核销与软告警改为单项目实时人数，创建场次只接受省略/零容量，旧点位容量新增入口明确拒绝。

> **超容/争议口径对齐（P0）（修正(2026-06-19 R5业务HTML缺口审计 F11/F12)）：**
> 依据业务HTML #amusement「记录巡检、暂停、关闭、故障、超容和游客争议」列为 P0。TK-15 保留既有方法调用链并将容量原子占用收口为项目实时在场快照，场次与点位不再分别阻断。硬超容仍记录 `over_capacity` 事件并联动 `open → paused`；软告警读取同一项目真实人数，团体批准不占实时人数。本节目标如下：
> 1. **incident_type 的 `over_capacity` 独立枚举已实现**（见 §7.15），超容不与 fault/risk 混并，可独立筛选与复核。
> 2. **超容除报警外必须落 incident 事件**：触发项目安全容量硬上限时，除拒绝与自动停运外，必须落一条 `amusement.incident.over_capacity` 事件（见 §11），写入项目、触发时实时在玩人数、容量上限和来源终端，使其成为可后续复核的独立事件，而非仅瞬时告警。
> 3. **游客争议（complaint）入口与状态机确认为 P0**：投诉/争议作为 `incident_type = complaint` 走 §5.7 事故状态机（reported→acknowledged→processing→…→resolved/closed），P0 必须有上报入口与可复核留痕；其工单深度处理可延后，但"可记录可复核"为 P0 口径（与 §2.1「P0 只记录与核销、安全阻断相关的事件留痕」相比，本次把 over_capacity 与 complaint 的"记录+复核"上提为 P0）。
> 4. **与 F2 统一异常责任链衔接**：超容/争议事件进入平台统一异常复核链时，`source_domain = amusement`（与第三方集成 F2 回流异常/对账差异同链区分来源域），便于跨域异常归集与责任留痕。现状（第十八批 EF 段第 474 条）：人工登记的游客争议只在游乐事件里记录与处理，不写统一异常表、不生成风险预警；超容照旧进统一异常表。
> 5. **验收**：触发超容产生独立 `over_capacity` 事件（incident_type=over_capacity）并可在事件中心/事故中心按类型筛选复核；游客争议可上报并按事故状态机复核闭环。
>
> **业务确认(2026-06-19，2026-08-05 收口)**：硬上限任何情况都阻断并自动停运，不存在告警放行或人工扩容旁路；软上限只告警放行，处置方式可配“记录异常事件”（出厂默认）或“仅提示”。
>
> **✅ 已实现修复（F-OPS-03，2026-06-22，已在 .160 编译通过）**：上条"处置模式后台可切换为仅告警留痕"的可切换语义**严格限定在软上限（运营容量）一侧**，硬上限（安全容量）不受处置模式影响——收口口径如下：
> 1. **硬安全容量禁 `warn_only` 旁路**：处置模式 `warn_only` 仅作用于**软上限（运营容量）**告警放行；**硬上限（`amusement_projects.capacity` 传入的项目安全容量）任何处置模式都阻断核销**（当前失败码仍为 `session_full`/`SESSION_CAPACITY_EXHAUSTED`，命名待收口），不存在“切到 warn_only 即可超过安全容量放行”的旁路。
> 2. **over_capacity 事件 severity 恒 `high` 触发自动停运**：硬上限维超容落 `amusement.incident.over_capacity` 事件时 `severity` **恒为 `high`**，并据此自动把项目 `open → paused`（停运），不依赖人工处置。软上限告警放行落的 over_capacity 事件按告警口径，不强制停运。
> 3. 与 §5.1 状态机一致：自动停运走 `open → paused`（§5.1 已有 `open --> paused` 流转）。因达到单个项目硬安全容量而自动停运的项目，仅在该项目实时在玩人数回落到硬上限以下，且系统校验现有开放前安全巡检合格、无阻断项后，才自动恢复为 `open`；沿用现有合格巡检，不要求每次超容恢复都重新巡检，不新增主管确认前置。TK-16 已在项目人数变化的同一行锁下校验此恢复条件，仅豁免本次硬超容自动暂停本身，事故、人工暂停或巡检阻断仍不得恢复。
>
> **实现现状（第十八批 CF 段第 409 条，2026-11-24）**：处置方式为「仅提示」（`warn_only`）时，达到运营容量不再落软上限 `over_capacity` 事件，「记录异常事件」（`block_hard`）照旧；游乐入场核销结果带 `operating_capacity_reached`（两种处置方式都带，`AmusementOperatingCapacityNotice`），工作手机核销屏据此提示；后台「项目与场次」页可读改运营容量与处置方式（`GET/PUT /api/v1/amusement/projects/{projectId}/over-capacity-policy`）。

> **离线核销下线口径（M07）**：HTML 明确游乐权益必须在线核验、不做离线核销。Android 端原有的本地权益摘要、待同步流水和恢复联网同步实现已于第十八批 O 段第 129 条下线，禁止新增离线核销、待同步或冲突流水。

### 6.5 人工放行流程（**已废止·见文首口径**）

> 本节于 2026-08-06 R10 整节废止：依据 ENUM「核销记录状态」条「系统不提供人工放行」（DEC-CFG-2026-08-03-12 / DEC-R6-08）。
> 原流程（核销失败或现场特殊情况触发人工放行 → 核销员填写原因 → 高风险原因主管或安全负责人二次授权 → 系统记录人工放行 →
> 可选择是否扣减权益 → 写入事件中心并标记高风险留痕）**一律作废**，不得再据以开发或验收。
>
> 现行口径：核销失败即失败，核销不满足规则即拒绝，任何岗位、任何权限都不得让其通过；失败/拒绝原因必须写入核销记录与事件中心。
> 已实现的 `AmusementManualOverride` 表、`/api/v1/amusement/manual-overrides` 端点、`amusement.verification.override` 权限点与
> `manual_override` 状态取值待代码轮下线，期间不得新增调用、不得新写入。

### 6.6 安全巡检流程

1. 系统按项目、设备和已配置的点位顺序生成巡检任务；未完成前一点位，不得进入下一点位并把任务标记通过。
2. 巡检员在安卓端逐点位填写巡检项；缺任一点位或未走完全部点位，巡检不成立、不得标记完成。
3. 必要项要求照片、录音、录像或签名。确需补录时，补录必须附证据并经主管复核后才生效；补录与原始记录并列展示、互不覆盖。
4. 巡检分开放前巡检、营业中抽检和定期检修。开放前巡检通过才可开放；营业中抽检最低频次按项目配置为安全阈值，须有上下限，出厂默认每 2 小时一次；定期检修直接使用设备台账登记的安全检查周期，不另设周期。
5. 单项结论为通过、警告或阻断。阻断项自动停止相关设备或项目新增核销并进入整改；“重大”是安全严重度，只触发通知、升级和高优先级处置，不因严重度名称本身自动阻断，除非该项同时判定为阻断或设备分类规则要求停运。
6. 整改后执行复检；复检通过进入 `reopen_pending`，必须由主管确认后才恢复开放。
7. 任务生成、原始记录、补录证据、整改、复检、主管恢复和状态变化全部写入事件中心。

### 6.6.1 一体机定期检修流程

1. 系统按项目、设备、点位和检修周期生成定期检修任务。
2. 工程师在触摸屏一体机或授权终端填写检修记录。
3. 检修单位作为供应商记录，必须填写检修单位、工程师、检修时间、检修结果和异常说明。
4. 检修不通过时（`result = fail`），项目或设备保持暂停、检修中或异常状态，核销 API 一律拒绝。
5. 检修通过后（`result = pass`）进入主管确认。
6. 主管确认后，项目或设备才允许恢复营业（写入 `supervisor_confirmed_by`/`confirmed_at`/`resume_business_at`，状态机方可 `maintenance → open`，见 5.1.1）。
7. 检修记录、主管确认、恢复营业动作全部写入事件中心（`amusement.safety_inspection.reopened`、`amusement.project.resumed`，见第 11 节）。

> **检修单位口径（修订说明 2026-06-07，amuse-3 / 《统一口径基准》D7 供应商）：**
> "检修单位作为供应商记录"明确为**复用供应链 `suppliers` 主数据**，不另建独立维保供应商表。检修记录用 `maintenance_vendor_id` 外键引用 `suppliers.id`，且该供应商 `supplier_category ∈ {maintenance, service}`（维保/服务类）。供应链侧供应商档案需支持 `supplier_category` 区分物料类与维保/服务类——此为引用口径，对齐方以 supply-chain 开发设计为准，**本文不编辑供应链文件**。`engineer_id` 指向该供应商下的工程师（或以 `engineer_name` 文本留痕，便于外部工程师无系统账号场景）。

> **✅ 已实现修复（F-OPS-04，2026-06-22；M07 复核到 V385）**：把“按周期生成定期检修任务 + 每设备安全检查周期 + 巡检过期阻断核销”从散文落为可编码结构，本节第 1 步现有真实承载：
> 1. **设备主数据 `amusement_devices`**：每设备携带安全检查周期 `safety_check_interval_hours`。HTML 要求直接采用设备台账已登记周期；当前代码在该列为空时回退固定 24 小时，属于待修缺口，不得反向写成目标默认值。
> 2. **核销准入增加巡检时效判定**：核销前置 `evaluateOpenEligibility` 在原"最近 PASS 巡检存在"基础上，增加**"最近 PASS 巡检须在该设备 `safety_check_interval_hours` 周期内有效"**判定；超过周期（巡检过期）返回新原因 **`SAFETY_INSPECTION_EXPIRED`** 阻断核销（与 §5.5 既有 `project_closed`/`project_not_allowed` 等失败原因并列，但语义独立指向"巡检超期"）。
> 3. **PASS 巡检刷新设备时效锚点**：巡检结果 PASS 时刷新 `amusement_devices.last_pass_inspection_at`，作为上条周期判定的起算锚点；下次核销据此 + `safety_check_interval_hours` 判定是否仍在有效期内。
> 4. **定期任务承载表 + 调度**：新表 **`amusement_inspection_tasks`**、`AmusementInspectionTaskJob` 与 `generateDueInspectionTasks` 已承载按周期批量生成任务；配置未提供时默认关闭，`application-prod.yml` 已显式开启，部署验收仍须验证任务实际运行。

> **设备主数据与巡检任务表口径（F-OPS-04，2026-06-22）**：本次新增的 `amusement_devices`（设备主数据，含 `safety_check_interval_hours`/`last_pass_inspection_at`）与 `amusement_inspection_tasks`（定期检修任务）为承载上述周期判定与任务生成的真实表；与 §7.9 历史 `amusement_device`（单数，原设备表）的字段收敛/合并以真实迁移为准，§6.6.1 周期判定与核销准入以本组新表字段为准。

### 6.6.2 设备关键/辅助分级与故障范围

1. 一个游乐项目可关联多台设备；设备台账必须登记“关键安全设备”或“辅助设备”，关键设备还须登记与其他关键设备的流程依赖关系。
2. 辅助设备巡检超期、不合格或故障时，只停用该设备；项目能否继续运行由工程或安全岗位判断并留痕。没有判断留痕时，一律停止项目运行。
3. 关键设备不存在流程依赖、且其余关键设备均无故障时，只停该设备；存在流程依赖时，整个项目停止新增核销并停止运行。是否依赖按客人完成项目的实际必经流程和可替代性判断。
4. 分类或依赖关系变更须经工程或安全审批。项目上线后把关键设备降为辅助设备，只能在项目停运后生效；普通管理员或运营人员不得直接降级。
5. 停用设备完成合格巡检后才可放行；涉及项目恢复时仍须经过主管确认。

> 实现现状（第十八批 CF 段第 405、406、407 条，2026-11-24）：开放判定（`evaluateOpenEligibility`）的巡检一段由 `AmusementInspectionDayGate` 承担——当日从上一个闭店时点（出厂 07:00，第十八批裁决 84）起算须有已提交、合格、无须或已获主管批准恢复的巡检，任一巡检未复检或待主管批准即报 `SAFETY_REOPEN_PENDING`；设备停用范围由 `AmusementDeviceStopScope` 按分级判（`CRITICAL_DEVICE_STOPPED`、`AUXILIARY_DEVICE_STOPPED`，分级未生效的设备超期照旧整项目报 `SAFETY_INSPECTION_EXPIRED`），替代原「指定设备周期校验」与「在役设备超期兜底」两段；分级申请与复核由 `AmusementDeviceClassService`（V769 `amusement_device_class_changes`），辅助设备继续运行判定由 `AmusementDeviceContinueJudgementService`（`amusement_device_continue_judgements`）。第十八批 CV 段第 444 条 444-R2 起 `AmusementDeviceStopScope` 接入故障来源（设备有登记的设备故障、且还没同时有故障之后填写并经主管确认的检修与该检修填写之后的合格巡检（这台的设备级巡检，或项目配了点位时的项目级巡检；放行定义 `AmusementDeviceStopScope.RELEASE`，第十八批裁决 97⑦）即停用该台，原因 `fault`，故障单状态不影响；登记为整个项目（`device_id` 为空）的故障未放行另报项目级原因 `PROJECT_FAULT_STOPPED`（`AmusementDeviceStopScope.openProjectFault`，放行为不写设备的项目级检修经主管确认加其后项目级合格巡检），主管改过登记设备的故障在现设备上从改的那一刻起拦（`AmusementDeviceStopScope.BLOCK_START`），第十八批裁决 97⑩⑮）；第 443 条 443-R1 起停运与停用事件由 `AmusementDeviceStopEventRecorder` 在 `AmusementInspectionTaskJob` 每轮补记（V829 `amusement_device_stop_events`，见 §7.9）。

### 6.7 事故处理流程

1. 员工或主管上报事故。
2. 绑定项目、设备、场次、票务权益、游客信息、视频证据。
3. 安全负责人确认。
4. 记录处理动作。
5. 必要时升级。
6. 处理完成后关闭。
7. 输出给风控和数据分析。

### 6.8 全园故障与补偿通票

- 单台设备或单个项目故障不直接触发补偿通票；只有整个游乐园故障并影响整体履约时，才可向受影响客人发放补偿通票。
- 补偿仍在原票下按受影响人份或次份办理。故障时已原入场且履约受影响者另补一次完整权益（酒水、礼品重新提供），原核销与结算不回改、不重复积分和成长值；尚未核销的份额，故障当天本人到场并在手机上完成现场登记的仅延期、不加原次数，没有登记的不延期。故障解除后才完成本次原入场者取消该事件下补偿资格，登记过的延期一并取消；故障时已原入场受影响、解除后使用获发补偿者不受此排除。未核延期及其首次使用正常记成长值（积分付款时已记，不再产生）仅适用于仍符合资格者。
- 补偿记录关联原票、对应人份/次份、原场次、故障事件和原因，同一故障同一原份额只补一次；有效期按项目配置，范围 1～3650 天、默认一年、自发放日起算。批量发放前由游乐公司负责人和工程或安全岗位共同确认。“我的票”逐份显示补偿标注及实际有效期，不新增专用通知渠道。新增完整补偿的承担主体、实际履约时内部价及规则版本继续按已批准 HTML 执行。
- 全园故障生效后，停止纯游乐票及含游乐权益通票新销售，同时仅停止游乐相关核销，联合票正常酒吧权益仍可用。上述票种待支付单停止付款；停售期间尚未受理的渠道晚回流即使故障前已付也拒绝，核实已收款后原路退款，保留收退款凭证并跟踪实际成功、不得重复退款。此前已成功受理订单的重复回调仍幂等返回原结果。局部故障仍按付款前提示规则处理。本节不将新资格排除扩至大楼系统故障兜底或多次通票安全事件，也不自动作废正常原票或追收已使用历史补偿。

## 7. 数据库表结构

以下为 PostgreSQL/Flyway 建表建议，字段可在 Java 实现时继续补充审计字段。

### 7.1 amusement_projects

> 当前真实列以 V014、V049、V084、V114、V143 为准；下表不把未迁移的旧稿字段写成现状。

| 字段 | 类型 | 说明 |
|---|---|---|
| id | varchar(64) | 主键 |
| project_name | varchar(120) | 项目名称 |
| merchant_id | varchar(64) | 游乐商户 ID；V049 已增补，用于授权隔离 |
| space_id | varchar(64) | 所属空间；V084 已增补 |
| open_status | varchar(32) | 当前 V014 CHECK 仅 `open/paused/closed/maintenance`；HTML 目标七态见 §5.1，`unopened/preparing/abnormal` 为待迁移缺口，不得新增 `draft/archived` |
| capacity | int | 单个项目实时在玩人数的容量上限字段；运营容量软上限如另有已批准配置，不得改变本安全容量硬上限的阻断与自动停运 |
| location_point_id | varchar(64) | 项目入口点位；已由 V114 增补，可空，现场核销与巡检按点位归集 |
| safety_template_id | varchar(64) | 安全巡检模板 ID |
| eligibility_rule_json | jsonb | 准入规则 |
| safety_check_interval_hours | int | V143 项目级回退字段；当前默认 24h 与 HTML“采用设备台账已登记周期”不一致，待代码轮收口 |
| created_at | timestamptz | 创建时间 |
| updated_at | timestamptz | 更新时间 |

索引：

- `idx_amusement_projects_status`
- `idx_amusement_project_location_point`（V114）

### 7.2 amusement_project_rules

> 当前真实列以 V014 为准。

| 字段 | 类型 | 说明 |
|---|---|---|
| id | varchar(64) | 主键 |
| project_id | varchar(64) | 项目 ID |
| rule_type | varchar(64) | 当前 CHECK：age、height、weight、capacity、safety_notice、manual；`manual` 为遗留枚举，不得解释为人工放行 |
| rule_value | varchar(1000) | 规则值 |
| effective_from / effective_to | varchar(64) | 生效区间 |
| blocking | boolean | 是否阻断 |
| status | varchar(32) | 规则状态 |
| evidence_attachment_ids | jsonb | 证据附件 |
| created_at / updated_at | timestamptz | 审计时间 |

### 7.3 amusement_schedule

当前迁移截至 V385 不存在 `amusement_schedule` 表。开放批次/场次由 `amusement_sessions` 承载；不得仅凭旧稿另建开放计划表。

### 7.4 amusement_sessions

> 当前真实列以 V014 + V035 为准；场次仍承载开放批次和团体/包场关联，但场次容量列不再作为现行容量判定维度。

| 字段 | 类型 | 说明 |
|---|---|---|
| id | varchar(64) | 主键 |
| project_id | varchar(64) | 项目 ID |
| start_time | timestamptz | 开始时间 |
| end_time | timestamptz | 结束时间 |
| capacity | int | V014 遗留场次容量，现行业务不读取，待代码轮下线 |
| used_capacity | int | V014 遗留场次占用计数，现行业务不读取，待代码轮下线；实时在玩人数只按项目维护 |
| locked_capacity | int | V035 团体/包场遗留锁定字段；不得恢复为场次容量判定，待按单项目容量口径收口 |
| status | varchar(32) | 当前 CHECK 为 `scheduled/open/closed/cancelled`；HTML 七态映射见 §5.2，待迁移收口 |
| evidence_attachment_ids | jsonb | 证据附件 |
| created_at / updated_at | timestamptz | 审计时间 |

索引：

- `idx_amusement_sessions_project_status`

### 7.5 amusement_reservations（已废止待下线）

> V014 已建预约表，但电子预约不属于现行业务。以下只记录遗留表事实，禁止新增写入或依赖。

| 字段 | 类型 | 说明 |
|---|---|---|
| id | varchar(64) | 主键 |
| project_id | varchar(64) | 项目 ID |
| session_id | varchar(64) | 场次 ID |
| customer_id | varchar(64) | 游客/会员 ID，可为空 |
| reservation_status | varchar(64) | 遗留预约状态 |
| created_at / updated_at | timestamptz | 审计时间 |

### 7.6 amusement_queue_entries（已废止待下线）

> V014 已建电子排队表，但现行只允许现场实体排队。以下只记录遗留表事实，禁止新增写入或依赖。

| 字段 | 类型 | 说明 |
|---|---|---|
| id | varchar(64) | 主键 |
| project_id | varchar(64) | 项目 ID |
| session_id | varchar(64) | 场次 ID |
| customer_id | varchar(64) | 游客/会员 ID，可为空 |
| queue_no | varchar(64) | 遗留排队号；现行业务不得形成电子顺序 |
| status | varchar(64) | 遗留队列状态 |
| created_at / updated_at | timestamptz | 审计时间 |

### 7.7 amusement_verifications

> 当前真实列以 V014 + V132 + V234 为准。V234 的扫码出场实现须改为出口设备感应自动扣减；可复用配对与幂等字段，但不得要求客人或员工扫码，也不得提供人工修改在玩人数入口。

| 字段 | 类型 | 说明 |
|---|---|---|
| id | varchar(64) | 主键/幂等标识 |
| project_id | varchar(64) | 项目 ID |
| session_id | varchar(64) | 场次 ID |
| credential_payload | varchar(255) | 核销凭证载荷 |
| device_id | varchar(128) | 设备业务编码 |
| staff_id | varchar(128) | 操作员工 |
| verification_result | varchar(64) | 核销结果 |
| failure_reason | varchar(128) | 失败原因 |
| evidence_attachment_ids | jsonb | 证据附件 |
| verified_people | int | V132 已落：本次实际核销人数，必须大于 0 |
| direction | varchar(8) | V234 已落：`entry/exit`；`exit` 目标由出口感应自动产生 |
| released_at | timestamptz | 对应入场容量释放时间 |
| entry_verification_id | varchar(64) | 出场记录关联的入场记录，用于防重复扣减 |
| entitlement_id | varchar(128) | 已核销权益实例 |
| location_point_id | varchar(128) | 入场点位 |
| created_at | timestamptz | 核销记录时间 |

索引：

- `idx_amusement_verifications_session`
- `uk_amusement_verifications_exit_of_entry`

### 7.8 amusement_manual_overrides（已废止待下线）

> V014 已建人工 override 表，但任何岗位都不得人工放行或修改在玩人数。以下只记录遗留表事实，禁止新增写入。

| 字段 | 类型 | 说明 |
|---|---|---|
| id | varchar(64) | 主键 |
| project_id | varchar(64) | 项目 ID |
| session_id | varchar(64) | 场次 ID，可为空 |
| override_type | varchar(64) | 当前遗留 CHECK：allow、deny、pause、resume、release；不得作为现行业务入口 |
| reason | text | 原因 |
| status | varchar(64) | 遗留处理状态 |
| operator_note | text | 操作备注 |
| evidence_attachment_ids | jsonb | 证据附件 |
| created_at | timestamptz | 创建时间 |

### 7.9 amusement_devices

| 字段 | 类型 | 说明 |
|---|---|---|
| id | varchar(64) | 主键（V143） |
| project_id | varchar(64) | 项目 ID |
| device_code | varchar(128) | 设备业务编码，桥接遗留设备 ID |
| name | varchar(255) | 设备名称 |
| status | varchar(32) | 当前 CHECK：active、inactive、maintenance、retired |
| location_point_id | varchar(64) | 点位 ID |
| safety_check_interval_hours | int | 设备台账登记的安全检查周期；为空时当前代码回退项目级 24h，此固定回退与 HTML 不一致，待修 |
| last_pass_inspection_at | timestamptz | 最近一次合格巡检时间，作为周期判定锚点 |
| merchant_id | varchar(64) | 游乐商户 ID，用于数据隔离 |
| safety_class | varchar(16) | V769：`critical`（关键安全设备）、`auxiliary`（辅助设备）；工程或安全复核通过才写入，为空表示分级还没生效 |
| dependency | varchar(16) | V769：只登记关键安全设备，`dependent`（依赖，必经环节）、`independent`（不依赖，可顶替或可绕过）；辅助设备为空 |
| created_at / updated_at | timestamptz | 审计时间 |

> V143 已创建 `amusement_devices`、为巡检记录增补 `device_id` 并创建 `amusement_inspection_tasks`。`AmusementInspectionTaskJob` 和 `generateDueInspectionTasks` 已实现；调度在配置未提供时默认关闭，`application-prod.yml` 已显式开启。设备关键/辅助分类与依赖关系两列由 V769 落地（第十八批 CF 段第 407 条）；分级申请与复核留痕（申请人、复核人、理由、生效时间、历史）在同迁移建的 `amusement_device_class_changes`，关键降辅助在项目开着时批准被拒；辅助设备继续运行判定在 `amusement_device_continue_judgements`。

> 第十八批 CV 段第 443 条（V829）新建 `amusement_device_stop_events`（关键设备停运与辅助设备停用事件）：`id`、`project_id`、`device_id`（`amusement_devices.id`）、`device_code`、`stop_kind`（`critical` 停运、`auxiliary` 停用）、`reasons`（jsonb 数组：`expired`、`inspection_failed`、`fault`）、`stopped_at`（停用起点）、`project_stopped`（最后一次处置：真＝整项目停止新增核销并停止运行）、`project_stop_started_at`、`project_stop_ended_at`（整项目停止运行起止，第十八批裁决 97⑥：起点只记第一次——辅助设备与依赖的关键设备取停用起点，不依赖的关键设备取另一台关键安全设备故障阻断起点与本台停用起点较晚者；解除只记最后一次——辅助设备取由停止改为可继续运行的那条判定时刻（重复判可继续运行不改），不依赖的关键设备取另一台关键安全设备故障放行（或改登记到别的设备）的时刻，恢复时仍整项目停的取恢复时刻；仍整项目停止的解除为空；另一台只看有没有未放行故障，巡检超期、不合格不算，第十八批 EF 段第 642 条，列说明由 V950 更新）、`judgement_id`（辅助设备停用起点之后最新一条继续运行判定）、`recorded_at`、`recovered_at`（为空即仍停用）、`recovery_inspection_id`、`recovery_approved_by`；读取时另带恢复批准人姓名与判定全文（结论、依据条件、判定人姓名、判定时间；第十八批 EF 段第 537 条，姓名取员工档案密文、读出时解密）；同一设备只许一条未恢复事件（部分唯一索引）。只记分级已生效、且做过第一次合格巡检的设备（第十八批裁决 97⑤），由 `AmusementDeviceStopEventRecorder.sync` 在巡检到期作业每轮写，读路径不写；`listAmusementDeviceStopEvents` 按项目读。

### 7.10 amusement_device_statuses

> V014 当前只有设备状态快照表，没有 `amusement_device_status_log` 历史表；状态变化历史以审计事件承载，若后续确需独立表须先进入技术方案与迁移。

| 字段 | 类型 | 说明 |
|---|---|---|
| id | varchar(64) | 主键 |
| project_id | varchar(64) | 项目 ID |
| device_id | varchar(128) | 设备业务编码 |
| provider_code | varchar(64) | 设备提供方编码 |
| status | varchar(64) | 当前状态 |
| last_seen_at | timestamptz | 最近在线时间 |
| raw_status_json | jsonb | 原始状态 |
| created_at / updated_at | timestamptz | 审计时间 |

### 7.11 amusement_safety_templates

> 当前真实列以 V014 + V049 为准；项目关联由 `amusement_projects.safety_template_id` 表达。

| 字段 | 类型 | 说明 |
|---|---|---|
| id | varchar(64) | 主键 |
| template_name | varchar(120) | 模板名称 |
| items_json | jsonb | 巡检项数组 |
| effective_from | date | 生效日期 |
| status | varchar(32) | 模板状态 |
| evidence_attachment_ids | jsonb | 证据附件 |
| merchant_id | varchar(64) | 游乐商户 ID；V049 已增补 |
| created_at / updated_at | timestamptz | 审计时间 |

### 7.12 amusement_safety_template_items

> **整表目标增补（P0，尚未迁移）（D6，2026-06-18）：** 真实迁移 V014 **不存在** `amusement_safety_template_items` 子表，模板巡检项当前内嵌在 `amusement_safety_templates.items_json` 数组中；`amusement-p0-safety-inspection-spec` §4 声称的 `amusement_safety_template_items.severity` 列在真实迁移中**不存在**（severity 仅作为 V024 P1 表 `amusement_incidents.severity` 存在，与巡检项严重度无关）。下表 `severity` 等为目标结构化拆表方案，落地需新迁移。

| 字段 | 类型 | 说明 |
|---|---|---|
| id | uuid | 主键 |
| template_id | uuid | 模板 ID |
| item_name | varchar(128) | 巡检项 |
| item_type | varchar(32) | boolean、number、text、photo |
| severity | varchar(16) | 严重度 notice/warning/blocking/critical（**目标增补字段（P0，尚未迁移）**） |
| required | boolean | 是否必填 |
| sort_order | int | 排序 |

> `blocking` 表示业务阻断；`critical` 表示重大严重度，负责通知和升级，不得仅凭 `critical` 名称自动停运。若重大项同时需要阻断，必须显式记录阻断结论。

### 7.13 amusement_safety_inspections

> **当前迁移事实（M07 核到 V385）**：V014 建主表；V114 已增补 `inspector_id`、`inspection_result`、`abnormal_found`、`abnormal_note`；V143 已增补 `device_id`。恢复审批仍由 `reopen_status` + `amusement_safety_actions` 承载，无独立 `amusement_reopen_approvals` 表。第十八批 CV 段第 442 条（V828）：`amusement_safety_actions` 加 `operator_id`（提交、整改、复检各记一行操作人，批准恢复营业另记 `approve_reopen` 行）；新建巡检的 `inspector_id` 取提交账号。

真实列（V014 + V114 + V143）：

| 字段 | 类型 | 说明 |
|---|---|---|
| id | varchar(64) | 主键 |
| project_id | varchar(64) | 项目主关联；巡检不挂场次，V143 另增可空 `device_id` |
| template_id | varchar(64) | 模板 ID |
| items_json | jsonb | 单项结果数组（严重度/通过/证据内嵌于此，非独立子表） |
| overall_result | varchar(64) | 总体结果，CHECK：pass/fail/pending_rectification |
| inspection_status | varchar(64) | 巡检状态 |
| rectification_status | varchar(64) | 整改状态 |
| reopen_status | varchar(64) | 恢复审批状态（恢复审批以此列 + `amusement_safety_actions` 行表达） |
| inspected_at / submitted_at / rechecked_at / approved_at | timestamptz | 各阶段时间 |
| operator_note | text | 操作备注 |
| evidence_attachment_ids | jsonb | 证据附件 |
| inspector_id | varchar(64) | V114 已落：结构化巡检人 |
| inspection_result | varchar(32) | V114 已落：当前 CHECK 为 pass/fail/pending_rectification，待映射为通过/警告/阻断 |
| abnormal_found | boolean | V114 已落：是否发现异常；不等于自动阻断 |
| abnormal_note | text | V114 已落：异常说明 |
| device_id | varchar(128) | V143 已落：设备业务编码，可空表示项目级巡检 |
| created_at / updated_at | timestamptz | 审计时间 |

剩余结构化缺口：

| 字段 | 类型 | 说明 |
|---|---|---|
| reviewed_by / reviewed_at | varchar(64) / timestamptz | 主管复核人与时间；当前仅有 `approved_at` 和动作行，需保证补录复核可直接追溯 |
| ordered_point_results | jsonb 或最小子表 | 点位稳定标识、顺序、完成时间、原始/补录证据与复核引用；必须执行“缺一点位不得完成” |

### 7.14 amusement_safety_inspection_items

> **整表目标增补（P0，尚未迁移）（D6，2026-06-18）：** 真实迁移 V014 **不存在** `amusement_safety_inspection_items` 子表，单项巡检结果（结果值/是否通过/严重度/证据）当前内嵌在 `amusement_safety_inspections.items_json` 数组中。下表为目标结构化拆表方案，落地需新迁移。

| 字段 | 类型 | 说明 |
|---|---|---|
| id | uuid | 主键 |
| inspection_id | uuid | 巡检记录 ID |
| item_id | uuid | 巡检项 ID |
| result_value | text | 结果 |
| passed | boolean | 是否通过 |
| evidence_file_id | uuid | 附件 |

### 7.14a amusement_maintenance_record

> 新增表（2026-06-07，amuse-2 / kiosk-4）：原"定期检修"仅有 6.6.1 散文流程，复用 `amusement_safety_inspections` 无法承载检修单位/工程师/检修结果/异常说明/主管确认恢复营业等专有字段。本表专门承载一体机/设备定期检修记录。

| 字段 | 类型 | 说明 |
|---|---|---|
| id | varchar(64) | 主键 |
| project_id | varchar(64) | 项目 ID |
| device_id | varchar(128) | 设备 ID（一体机/游乐设备），可为空 |
| location_point_id | varchar(64) | 点位 ID |
| maintenance_vendor_id | varchar(64) | 检修单位，软引用供应链 `suppliers.id`（`supplier_category ∈ {maintenance, service}`，amuse-3） |
| engineer_id | varchar(64) | 检修记录填写人：取提交账号，请求体所填不再读取（第十八批 CV 段第 442 条 442-R2）；外部工程师以 `engineer_name` 留痕 |
| engineer_name | varchar(128) | 工程师姓名（文本留痕，外部工程师场景必填） |
| maintenance_at | timestamptz | 检修时间 |
| result | varchar(16) | 检修结果：pass、fail |
| exception_note | text | 异常说明（result=fail 必填） |
| source_terminal | varchar(32) | 来源终端类型，取《统一口径基准》D5 11 端枚举（一体机=`kiosk`，授权平板=`tablet` 等） |
| status | varchar(32) | 检修单状态：submitted（已提交）、pending_confirm（待主管确认）、confirmed（已确认恢复）、rejected（确认驳回） |
| supervisor_confirmed_by | varchar(64) | 主管确认人 ID（确认恢复营业的主管），可为空 |
| confirmed_at | timestamptz | 主管确认时间，可为空 |
| resume_business_at | timestamptz | 恢复营业时间；主管确认前必须为空（5.1.1 状态机约束） |
| merchant_id | varchar(64) | 游乐商户 ID |
| created_at | timestamptz | 创建时间 |

索引：

- idx_amusement_maint_project_time
- idx_amusement_maint_device
- idx_amusement_maint_vendor

约束（5.1.1）：`resume_business_at` 与 `confirmed_at`/`supervisor_confirmed_by` 必须同时为空或同时非空；`result = pass` 且主管确认前，项目/设备不得由 `maintenance` 流转回 `open`。检修结果 `result` 与放行无金额计算关系；如涉及检修费用结算，金额一律按《统一口径基准》D1 以**整数分（bigint）**计，由供应链/结算域承接，本表不存金额。

### 7.14b amusement_capacity_config（已废止待下线）

> V083 曾用于点位/设备/时段容量配置。该容量维度已经废止，以下只记录遗留表事实；禁止新增配置或在核销判定中读取。

| 字段 | 类型 | 说明 |
|---|---|---|
| id | varchar(64) | 主键 |
| project_id | varchar(64) | 项目 ID |
| location_point_id | varchar(128) | 点位 ID，可为空 |
| device_id | varchar(128) | 设备 ID，可为空 |
| max_concurrent | int | 该点位/设备最大并发在场人数 |
| effective_session_pattern | varchar(64) | 生效场次/时段匹配规则，默认空串 |
| enabled | boolean | 是否启用 |
| created_at / updated_at | timestamptz | 审计时间 |

### 7.14c amusement_capacity_snapshot（遗留结构待收口）

> V083 曾物化项目/场次/点位设备三维容量。现行业务只允许项目实时在玩人数；场次和点位设备维字段、索引及写入链均待下线。若复用本表，只能保留 `project` 维项目实时在玩人数。

目标口径：入场在线核销增加单个项目实时在玩人数，出场自动扣减或场次结束自动清空负责释放；任何人工调整、场次容量或点位设备容量均不得写入。

| 字段 | 类型 | 说明 |
|---|---|---|
| id | varchar(64) | 主键 |
| project_id | varchar(64) | 项目 ID |
| session_id | varchar(64) | 遗留场次维度，可为空，待下线 |
| location_point_id | varchar(128) | 遗留点位维度，可为空，待下线 |
| device_id | varchar(128) | 遗留设备维度，可为空，待下线 |
| dimension | varchar(16) | 维度：project、session、point_device |
| capacity_limit | int | 该维度容量上限 |
| occupied_count | int | 当前已占用（在场）人数 |
| updated_at | timestamptz | 最近更新时间 |

索引：

- uk_amusement_capacity_snapshot_key（project_id, session_id, location_point_id, device_id, dimension 唯一）
- idx_amusement_capacity_snapshot_session

### 7.15 amusement_incidents

> 当前真实列以 V024 + V049 + V104 + V951 为准。

| 字段 | 类型 | 说明 |
|---|---|---|
| id | varchar(64) | 主键 |
| project_id / amusement_project_id | varchar(64) | 平台项目与游乐项目关联；人工登记两列都取请求的 `project_id`（须为已登记游乐项目），请求体 `amusement_project_id` 不再读取，`merchant_id` 取项目所属商户（第十八批 CV 段第 444 条） |
| session_id / device_id / customer_id | varchar(64) | 场次、设备、客人关联，可为空 |
| incident_type | varchar(32) | accident、fault、complaint、risk、**over_capacity**；V104 已落，当前 `recordOverCapacity` 已写事故与事件，安全硬上限触发时自动停运；人工登记（`createAmusementIncident`）只收 `accident`、`fault`、`complaint` 游客争议（第十八批 EF 段第 474 条；不传即 `accident`），`fault` 带设备码 `device_id` 的须是该项目已登记的设备，不带即整个项目（第十八批裁决 97⑩），主管可改登记设备（`changeAmusementIncidentDevice`，第十八批裁决 97⑮），只有 `accident` 按严重度 `high`/`critical` 自动停运整个项目（第十八批 CV 段第 444 条） |
| severity | varchar(16) | low 提醒、medium 警告、high 阻断、critical 重大（ENUM:149）；人工登记的事故必填，阻断、重大自动停运整个项目；设备故障不分级，服务端记 high 只作统一异常表风险级（第十八批裁决 97⑬）；游客争议不分级，服务端记 low、不显示（第十八批 EF 段第 474 条） |
| status | varchar(32) | 当前 CHECK：created、processing、pending_external、resolved、closed、cancelled |
| title | varchar(160) | 标题 |
| description | varchar(2000) | 描述 |
| reported_by_user_id / reported_channel | varchar(64) | 上报人、渠道；人工上报的上报人取登录人（请求体所填不采信），系统超容事故记 `system` |
| occurred_at / closed_at | timestamptz | 发生与关闭时间；人工登记的发生时刻不传取登记当时，可改早、不能晚于登记（第十八批裁决 97⑫） |
| resolution | varchar(2000) | 处理结果 |
| evidence_attachment_ids | jsonb | 证据附件 |
| merchant_id | varchar(64) | 游乐商户 ID；V049 已增补 |
| created_at / updated_at | timestamptz | 审计时间；created_at 即登记时刻，设备故障的阻断时间（停用起点）取它（第十八批裁决 97⑫） |
| evacuation_required | boolean | 需要组织退场（V951，第十八批 EF 段第 475 条）：登记设备故障时由现场选，处理时可改正；只有设备故障能为真 |
| onsite_people_count | integer，可空 | 当时场内人数（V951）：登记设备故障时系统按发生时刻从入场与出场记录算出，之后不改；其余事件为空 |

### 7.16 amusement_incident_actions

| 字段 | 类型 | 说明 |
|---|---|---|
| id | varchar(64) | 主键 |
| incident_id | varchar(64) | 事故 ID |
| action_type | varchar(32) | 当前 CHECK：created、commented、status_changed、closed、device_changed（V831，主管改登记设备，第十八批裁决 97⑮）、reopen_approved（V831，事故暂停后批准恢复营业，第十八批裁决 97⑭） |
| from_status / to_status | varchar(32) | 状态变更前后值 |
| operator_user_id | varchar(64) | 操作人；取登录人（请求体所填不采信） |
| operator_note | varchar(1000) | 处理说明 |
| evidence_attachment_ids | jsonb | 证据附件 |
| created_at | timestamptz | 创建时间 |
| from_device_id / to_device_id | varchar(64) | device_changed 的前后设备码，空＝整个项目；其余处置为空（V831，第十八批裁决 97⑮） |
| evacuated_at | timestamptz，可空 | 本次处理登记的全部人员实际退出时刻，本次 operator_note 即应急处置经过，一单以最近一次登记的为准（V951，第十八批 EF 段第 475 条） |

### 7.18 项目入口点位与巡检结构化（当前迁移事实）

- V114 已为 `amusement_projects` 增补 `location_point_id`，并为 `amusement_safety_inspections` 增补 `inspector_id`、`inspection_result`、`abnormal_found`、`abnormal_note`；这些不再是“尚未迁移”的目标字段。
- V143 已为 `amusement_safety_inspections` 增补 `device_id`，并建立设备主数据和到期巡检任务表。
- 当前 `inspection_result` CHECK 为 `pass/fail/pending_rectification`；旧稿提出的 `conditional_pass` 从未落迁移且现已明确删除。目标业务结论只允许“通过/警告/阻断”，代码须完成映射或迁移收口。
- `abnormal_found` 只表示发现异常，不能一律自动暂停；只有结论为“阻断”或设备分类/依赖规则要求停运时，才触发 `amusement.safety_inspection.blocked` 并停止相关设备或项目。
- 点位顺序与缺点位不得完成已承载（第十八批 BS 段第 373 条，V727）：`amusement_projects.inspection_points` 存有序点位（点位名称、点位码），`amusement_inspection_walk_points` 存进行中的走点（序号、点位名、结果、备注、记录人、记录时刻，主键项目＋序号；上一个闭店时点之前的行不算本轮，建成巡检或换清单即清空）；建成的巡检检查项仍写 `items_json`（`item_code`＝`point_序号`，带记录人与记录时间）。营业中抽检间隔表 `amusement_spot_check_policies`（按综合体项目，`__global__` 出厂行 120 分钟）与当班未抽检记录表 `amusement_spot_check_misses` 见 V728。点位缺扫码补录已承载（第十八批 CF 段第 404 条，V768）：走通用人工补录单 `manual_backfills`（`target_type=amusement_inspection_point`，部位为点位序号），主管复核通过后落走点行并记 `amusement_inspection_walk_points.backfill_id`（扫码记的行为空），建成巡检的检查项带 `backfill_id`。

验收：项目入口、设备、巡检人和结论可结构化追溯；巡检事件携带项目、点位、设备、巡检人、结论和异常证据；警告不误触发阻断；阻断后未经整改、复检和主管确认不得恢复。

## 8. API 接口设计

本章统一使用 `/api/v1/amusement` 前缀，并以 `docs/openapi/openapi-p0.yaml/json` 为当前接口事实。M07 实测发现 OpenAPI 和 Controller 已存在 `manual-overrides`、`queue-entries`、`reservations`，Controller 另有扫码式 `/verifications/exit`；这些均与现行 HTML 冲突，登记为须下线实现，不能因为已进入 OpenAPI 就视为获业务授权。

### 8.1 项目管理 API

| 方法 | 路径 | 说明 | 权限 |
|---|---|---|---|
| GET | `/api/v1/amusement/projects` | 查询项目列表 | amusement.project.read |
| POST | `/api/v1/amusement/projects` | 创建项目 | amusement.project.create |
| GET | `/api/v1/amusement/projects/{id}/open-eligibility` | 查询项目是否允许开放，包含未完成安全巡检/整改阻断原因 | amusement.project.read |
| 后续扩展 | OpenAPI 后续扩展字段/流程 | 项目详情、更新、开放、暂停、维护、关闭等状态细分动作 | amusement.project.status |

### 8.2 规则 API

| 方法 | 路径 | 说明 |
|---|---|---|
| P0 内嵌 | `/api/v1/amusement/projects` | 限制规则作为项目配置字段或安全模板字段维护 |
| 未授权 | 不进入现行 OpenAPI | 三份 HTML 未批准独立规则 CRUD；如需新增必须先完成业务立法 |

### 8.3 场次 API

| 方法 | 路径 | 说明 |
|---|---|---|
| GET | `/api/v1/amusement/sessions` | 查询场次 |
| POST | `/api/v1/amusement/sessions` | 创建场次 |
| 后续扩展 | OpenAPI 后续扩展字段/流程 | 场次更新、开启检票、暂停、取消、结束等状态细分动作 |

### 8.4 预约排队 API（已废止待下线）

| 方法 | 路径 | 说明 |
|---|---|---|
| GET/POST | `/api/v1/amusement/reservations` | OpenAPI/Controller 已存在；停止新增调用并下线 |
| POST | `/api/v1/amusement/reservations/{id}/status` | OpenAPI/Controller 已存在；停止状态流转并下线 |
| GET/POST | `/api/v1/amusement/queue-entries` | OpenAPI/Controller 已存在；停止新增调用并下线 |
| POST | `/api/v1/amusement/queue-entries/{id}/status` | OpenAPI/Controller 已存在；停止叫号/过号等电子顺序并下线 |

### 8.5 核销 API

| 方法 | 路径 | 说明 |
|---|---|---|
| POST | `/api/v1/amusement/verifications` | 在线核销；预检逻辑由服务端在同一动作内完成。工作手机游乐核销走票务核销入口，项目由入口点位或设备定位，场次取当前开放场次，员工不选项目与场次（`POST /api/v1/ticketing/verifications`，第十八批 Q 段第 146 条） |
| POST | `/api/v1/amusement/manual-overrides`（**已废止·见文首口径**，待代码轮下线，不得新增调用） | 人工放行（停用） |
| POST | `/api/v1/amusement/verifications/exit`（Controller 已存在、待改造/下线） | 当前依赖扫码出场；目标必须改为出口设备感应自动扣减，不得要求客人或员工操作 |
| 已废止 | Android 离线核销与同步调用 | 已于第十八批 O 段第 129 条下线，不作为后续版本 |
| 后续扩展 | OpenAPI 后续扩展字段/流程 | 查询核销记录、冲正等管理查询动作 |

在线核销入参建议：

```json
{
  "projectId": "uuid",
  "sessionId": "uuid",
  "ticketCode": "string",
  "method": "qr",
  "deviceId": "uuid",
  "operatorId": "uuid",
  "locationPointId": "uuid"
}
```

返回建议：

```json
{
  "accepted": true,
  "verificationId": "uuid",
  "entitlementInstanceId": "uuid",
  "projectName": "示例项目",
  "remainingUses": 0,
  "message": "核销成功"
}
```

### 8.6 设备 API

| 方法 | 路径 | 说明 |
|---|---|---|
| GET | `/api/v1/amusement/projects/{projectId}/devices` | 查询项目设备 |
| POST | `/api/v1/amusement/projects/{projectId}/devices` | 新增设备 |
| 后续扩展 | `/api/v1/amusement/devices/{id}` 等 | 更新设备、变更状态和查询历史须先进入 OpenAPI/追溯附录 |

> **✅ 已实现修复（F-OPS-04，2026-06-22，已在 .160 编译通过）**：设备 CRUD 端点已落地并按 dot 风格权限码（《统一口径基准》D3）接入权限校验：
>
> | 方法 | 路径 | 说明 | 权限 |
> |---|---|---|---|
> | GET | `/api/v1/amusement/projects/{id}/devices` | 查询项目设备（含 `safety_check_interval_hours`/`last_pass_inspection_at`，见 §7.9） | `amusement.device.view` |
> | POST | `/api/v1/amusement/projects/{id}/devices` | 新增设备主数据（可配每设备安全检查周期） | `amusement.device.manage` |
>
> 设备主数据为 §6.6.1 巡检周期判定与核销准入 `SAFETY_INSPECTION_EXPIRED` 阻断的配置来源；正式路径仍以 OpenAPI/追溯附录为事实源（见 §8 开篇收口口径）。


### 8.6a 项目↔权益绑定 API（V341 软删范式）

> **✅ 已实现（v7 审计 R-12，2026-07-27，迁移 V341）**：项目↔权益类型绑定（`amusement_project_entitlements`）由**物理删除改软删**。
> 原 `POST /api/v1/amusement/projects/{id}/entitlements/{entitlementType}/remove` 直接 `DELETE FROM amusement_project_entitlements`，解绑即抹行，
> 违反删除铁律（删除 = 存库 + 前台不显 + 可恢复 + 分类 + 填理由 + 最高权限批准）。现照 V255/V260/V271/V272 范式重做：
>
> | 方法 | 路径 | 说明 | 权限 |
> |---|---|---|---|
> | GET | `/api/v1/amusement/projects/{id}/entitlements` | 查绑定；默认只返回**生效中**（未存档且未审批删除）；`?include_archived=true` 才带出已存档/墓碑 | `amusement.project_entitlement.manage` |
> | POST | `/api/v1/amusement/projects/{id}/entitlements` | 新建绑定；命中既有已存档/墓碑行时**复绑=恢复**（保留原 id/created_at，清空存档与删除标记） | `amusement.project_entitlement.manage` |
> | POST | `/api/v1/amusement/projects/{id}/entitlements/{entitlementType}/archive` | 存档（停用），**存档理由必填** | `amusement.project_entitlement.manage` |
> | POST | `/api/v1/amusement/projects/{id}/entitlements/{entitlementType}/remove` | 同 archive（保留旧路径不断链，语义已由物理删改为存档） | `amusement.project_entitlement.manage` |
> | POST | `/api/v1/amusement/projects/{id}/entitlements/{entitlementType}/unarchive` | 恢复；若为墓碑（`delete_status='approved'`）则再要 `...approve` 权限 | `amusement.project_entitlement.manage` |
> | POST | `/api/v1/amusement/projects/{id}/entitlements/{entitlementType}/delete-request` | 发起删除申请：**须先存档**、**删除理由必填** | `amusement.project_entitlement.manage` |
> | POST | `/api/v1/amusement/projects/{id}/entitlements/{entitlementType}/delete-approve` | 审批删除：`action=approved` 落墓碑 / `rejected` 回 `none`；**申请人禁自审** | `amusement.project_entitlement.approve` |
>
> **字段族（V341，与 V271 一字不差）**：`archived_at` / `archived_by` / `archive_reason` / `delete_status`(`none`\|`pending`\|`approved`) /
> `delete_requested_by` / `delete_requested_at` / `delete_reason`；CHECK 约束 `chk_amusement_project_entitlement_delete_status`；
> 偏索引 `idx_amusement_project_entitlements_active_list (project_id, entitlement_type) WHERE archived_at IS NULL AND delete_status <> 'approved'`。
>
> **分类（删除铁律「分类」项）**：两轴即分类——存档轴（软下线可恢复）与删除轴（审批后墓碑），库内分别可查、可分别筛出；后台状态列展示「生效中 / 已存档 / 待审批删除 / 已删除（可恢复）」。
>
> **最高权限批准**：`amusement.project_entitlement.approve`（`critical` + `requires_approval`）**只授 `role_platform_admin`**（系统内最高角色），
> 与发起权 `amusement.project_entitlement.manage` 职责分离。
>
> **读取路径口径（全部过滤墓碑与已存档）**：
> ① `§6.4` 核销绑定校验（`listProjectEntitlementTypes`）只认生效绑定——存档后该绑定不再收紧核销，也不留幽灵绑定；
> ② 管理端列表（`listProjectEntitlements`）默认过滤，`include_archived` 才放行；
> ③ 单条读取（`findProjectEntitlement`）**故意不过滤**，因为存档→申请删除→审批→恢复整链都要读得到该行（仅管理链内部使用，不出现在任何前台/统计/结算读取路径）。
> 本表不参与结算、分析、导出、对账任何读取路径（全仓引用仅 `JdbcAmusementRepository`，已逐条核对）。
>
> **前端**：后台「项目与场次」页新增「项目权益绑定」区——按项目筛选、默认不显示已归档、「查看已归档」开关、行内「停用（存档）/ 恢复 / 申请删除 / 批准删除 / 驳回」，停用与申请删除强制填理由。

### 8.7 巡检 API

| 方法 | 路径 | 说明 |
|---|---|---|
| GET/POST | `/api/v1/amusement/safety-templates` | 查询/创建巡检模板（以 OpenAPI 现行具体路径为准） |
| GET/POST | `/api/v1/amusement/safety-inspections` | 查询/创建巡检记录 |
| POST | `/api/v1/amusement/safety-inspections/{id}/submit` | 提交巡检 |
| POST | `/api/v1/amusement/safety-inspections/{id}/rectify` | 提交整改 |
| POST | `/api/v1/amusement/safety-inspections/{id}/recheck` | 提交复检 |
| POST | `/api/v1/amusement/safety-inspections/{id}/approve-reopen` | 主管确认恢复；业务目标为恢复开放。当前代码仅联动 `maintenance/closed → open`，`paused` 不强制翻转，属待修缺口 |

> 第十八批 BS 段第 373 条（新增 6 个接口）：`GET/PUT /api/v1/amusement/projects/{id}/inspection-points`（读点位清单与本轮走点／整份替换点位清单，`amusement.safety_inspection.view`／`amusement.safety_template.manage`）、`POST /api/v1/amusement/projects/{id}/inspection-points/{seq}/check`（工作手机按顺序逐点扫码记录，`amusement.safety_inspection.create`）、`GET/PUT /api/v1/amusement/spot-check-policies/{project_id}`（读／改营业中抽检间隔，改须最高权限本人）、`GET /api/v1/amusement/spot-check-misses`（当班未抽检记录）；`AmusementInspectionTaskJob` 每轮生成到期任务后判当班未抽检。项目配了点位的，`POST /api/v1/amusement/safety-inspections` 的检查项取本轮走完的点位，没走完 409 `INSPECTION_POINTS_INCOMPLETE`。

> 第十八批 CF 段第 404、407 条（新增 5 个接口）：`POST /api/v1/amusement/projects/{id}/inspection-points/{seq}/backfill`（点位缺扫码补录，`amusement.safety_inspection.create`，进主管复核）；`GET /api/v1/amusement/projects/{id}/devices/classification-changes`、`POST /api/v1/amusement/projects/{id}/devices/{deviceId}/classification-changes`（设备分级历史／申请变更，`amusement.device.view`／`amusement.device.manage`）；`GET /api/v1/amusement/projects/{id}/devices/stops`、`POST /api/v1/amusement/projects/{id}/devices/{deviceId}/continue-judgements`（停用设备／辅助设备继续运行判定，`amusement.device.view`／`amusement.device.continue_judge`）。`POST /api/v1/amusement/projects/{id}/devices` 须带 `safety_class`（关键带 `dependency`）与 `operator_note`，首次分级随建档进工程或安全复核；`GET /api/v1/amusement/projects/{id}/open-eligibility` 的阻断原因加 `CRITICAL_DEVICE_STOPPED`、`AUXILIARY_DEVICE_STOPPED`。

> 第十八批 CV 段第 442、443 条（新增 1 个接口）：`GET /api/v1/amusement/projects/{id}/devices/stop-events`（停运与停用记录，`listAmusementDeviceStopEvents`，`amusement.device.view`）；`POST /api/v1/amusement/safety-inspections/{id}/approve-reopen` 的批准人是本单巡检人、走点人或提交、整改、复检操作人时 409 `SINGLE_HAND_CLOSE_FORBIDDEN`，`POST /api/v1/amusement/maintenance-records/{id}/confirm-resume` 的确认人是检修记录填写人时同样 409（两处最高权限本人除外，2026-12-01 操作员答复安全红线⑥「做过巡检的人不能批自己恢复营业，最高权限除外」）；`POST /api/v1/amusement/safety-inspections` 的 `inspector_id`、`POST /api/v1/amusement/maintenance-records` 的 `engineer_id` 不再读取，取提交账号。

### 8.7.1 定期检修 API

> 新增（2026-06-07，amuse-2 / kiosk-4）：原第 8 节无任何检修提交/确认接口。新增"提交检修"与"主管确认恢复营业"两个 API。

| 方法 | 路径 | 说明 | 权限 |
|---|---|---|---|
| POST | `/api/v1/amusement/maintenance-records` | 提交检修（工程师在一体机/授权终端填写检修单位、工程师、检修时间、结果、异常说明、来源终端、点位） | amusement.maintenance.submit |
| GET | `/api/v1/amusement/maintenance-records` | 查询检修记录 | amusement.maintenance.read |
| GET | `/api/v1/amusement/maintenance-records/{id}` | 检修记录详情 | amusement.maintenance.read |
| POST | `/api/v1/amusement/maintenance-records/{id}/confirm-resume` | 主管确认恢复营业（result=pass 方可，写 supervisor_confirmed_by/confirmed_at/resume_business_at，触发 maintenance→open） | amusement.maintenance.confirm |

提交检修入参建议：

```json
{
  "projectId": "uuid",
  "deviceId": "uuid",
  "locationPointId": "uuid",
  "maintenanceVendorId": "uuid",
  "engineerId": "uuid",
  "engineerName": "string",
  "maintenanceAt": "2026-06-07T10:00:00+08:00",
  "result": "pass",
  "exceptionNote": "",
  "sourceTerminal": "kiosk"
}
```

主管确认恢复营业入参建议：

```json
{
  "supervisorConfirmedBy": "uuid",
  "remark": "string"
}
```

> 约束（5.1.1）：`confirm-resume` 仅当对应检修记录 `result = pass` 时可调用；调用成功才把项目/设备 `maintenance → open` 并写 `resume_business_at`。`result = fail` 调用返回 409 并保持检修中/异常状态。权限编码采用《统一口径基准》D3 的 dot 风格 `domain.resource.action`。

### 8.8 事故 API

| 方法 | 路径 | 说明 |
|---|---|---|
| POST | `/api/v1/amusement/incidents` | 上报事故/故障/投诉 |
| GET | `/api/v1/amusement/incidents` | 查询事故列表 |
| POST | `/api/v1/amusement/incidents/{incidentId}/actions` | 新增处理动作或流转状态 |
| POST | `/api/v1/amusement/incidents/{incidentId}/close` | 关闭事故 |
| POST | `/api/v1/amusement/incidents/{incidentId}/approve-reopen` | 阻断、重大事故自动暂停后批准恢复营业（只在后台网页，第十八批裁决 97⑭） |

> 实现现状（第十八批 CV 段第 444 条 444-R1、444-R3）：`POST /api/v1/amusement/incidents` 只收事故（`accident`）、设备故障（`fault`）与游客争议（`complaint`，第十八批 EF 段第 474 条），见 §7.15；安卓员工端工作手机「游乐事故 / 故障 / 游客争议登记」调用这四个接口（功能码 `amusement_incident`）。第十八批 EF 段第 475 条（`AmusementIncidentEvacuation`）：设备故障登记可带 `evacuation_required`（两端页面必选，选需要的发生时刻也必填；接口不传即否），处理可带 `evacuation_required` 与 `evacuated_at`（不早于发生时刻、不晚于当时），需要组织退场而没有退出时刻的关闭返回 409 `EVACUATION_NOT_RECORDED`；事件视图带当时场内人数、退出时刻与应急处置经过。第十八批裁决 97⑩⑮：`fault` 不带设备即整个项目；主管改登记设备走 `POST /api/v1/amusement/incidents/{incidentId}/device-change`（`changeAmusementIncidentDevice`，`AmusementIncidentDeviceChangeService`，权限 `amusement.maintenance.confirm`），工作手机同屏「改登记设备」。第十八批裁决 97⑨⑭：后台网页「安全巡检/事故」页事故区块（`AmusementIncidentSection`）同样调用这些接口（`reported_channel` 传 `web`，含改登记设备）；阻断、重大事故自动暂停后主管在该区块批准恢复营业（`approveAmusementIncidentReopen`，`AmusementIncidentReopenService`，权限 `amusement.safety_inspection.approve_reopen`，只在后台网页），见 §5.1.1。

## 9. 后台页面清单

| 页面 | 说明 | P级 |
|---|---|---|
| 游乐项目列表 | 查看项目、状态、容量、今日核销 | P0 |
| 项目详情 | 项目档案、规则、设备、场次、巡检 | P0 |
| 项目编辑 | 创建/修改项目 | P0 |
| 场次日历 | 按日查看开放和场次 | P0 |
| 场次管理 | 创建、暂停、取消、完成场次 | P0 |
| 核销记录 | 查询成功/失败（原含「/人工放行」，已废止·见文首口径） | P0 |
| 员工辅助入场 | 查看现场辅助入场和容量占用 | P0 |
| 设备状态 | 查看设备和故障 | P0 |
| 巡检模板 | 配置 P0 开放前、营业中抽检和阻断项巡检项 | P0 |
| 巡检记录 | 查看巡检、整改、复检和恢复审批 | P0 |
| 事故中心 | 记录事故、故障、投诉及复核留痕；不新增未获 HTML 批准的深度工单 | P0 |
| 游乐报表 | 客流、核销、容量和异常经营看板 | P0 |

## 10. 安卓端作业流

### 10.1 核销员

- 查看负责项目。
- 查看当前场次。
- 二维码扫码核销（⚠️ 2026-07-04 作废 NFC 腕带核销）。
- 查看失败原因。
- ~~提交人工放行申请~~（**已废止·见文首口径**，该入口不再提供）。
- 只允许在线核销。Android 原有离线排队与恢复同步实现已于第十八批 O 段第 129 条下线，不得作为后续能力。

### 10.2 巡检员

- 查看待巡检任务。
- 填写巡检项。
- 拍照或上传证据。
- 提交巡检结果。
- 查看整改要求。

### 10.3 项目主管

- 查看项目状态。
- 暂停/恢复项目。
- ~~处理人工放行审批~~（**已废止·见文首口径**，该入口不再提供）。
- 处理巡检失败。
- 上报或关闭普通事故。

## 11. 事件留痕点

| 事件名 | 触发时机 |
|---|---|
| amusement.project.created | 创建项目 |
| amusement.project.updated | 更新项目 |
| amusement.project.status_changed | 项目状态变化 |
| amusement.session.created | 创建场次 |
| amusement.session.status_changed | 场次状态变化 |
| amusement.verification_succeeded | 核销成功 |
| amusement.verification_failed | 核销失败 |
| amusement.verification_overridden | 人工放行（**已废止·见文首口径**，该事件停用，待代码轮下线） |
| amusement.device_status_changed | 设备状态变化 |
| amusement.safety_inspection.submitted | 提交巡检 |
| amusement.safety_inspection.blocked | 巡检阻断 |
| amusement.safety_inspection.rectification_submitted | 巡检整改提交 |
| amusement.safety_inspection.reopened | 主管确认检修/巡检结果（恢复营业前置确认） |
| amusement.project.resumed | 项目/设备经主管确认后恢复营业（maintenance/abnormal → open） |
| amusement.incident.reported | 上报事故 |
| amusement.incident.over_capacity | 超容事件：安全容量硬上限触发时携带项目、实时在玩人数、上限和 source_domain=amusement；软上限仅在处置方式为“记录异常事件”时生成 |
| amusement.incident.closed | 关闭事故 |

> 修订说明（2026-06-10 审计收口）：巡检相关事件统一采用 `amusement.safety_inspection.*` 命名，历史 `safety_check.*` / `amusement.safety_check.*` 仅作为旧文档别名，不得进入 OpenAPI、Flyway 迁移或事件中心实现。主管确认恢复统一写 `amusement.safety_inspection.reopened` 与 `amusement.project.resumed`。

事件标准字段必须包含：

- tenantId / merchantId / storeId
- projectId / sessionId
- operatorId / deviceId / locationPointId
- eventTime
- sourceSystem
- riskLevel
- traceId
- payload

## 12. 与其他系统关系

### 12.1 与票务权益系统

游乐系统依赖票务系统提供：

- 票实例。
- 权益实例。
- 权益适用项目。
- 权益有效期。
- 剩余次数。
- 退款状态。

游乐系统向票务系统回写：

- 核销成功。
- 核销失败。
- ~~人工放行~~（**已废止·见文首口径**，不再回写该结果）。
- 场次取消影响。

### 12.2 与安卓设备端

安卓端承接：

- 现场二维码扫码核验（⚠️ 2026-07-04 作废外部 NFC 腕带读取，现场核销统一二维码扫码）。
- 在线核验。当前 Android 端在线游乐核销已存在；离线核销排队已于第十八批 O 段第 129 条下线。
- 巡检拍照。
- 检修提交和主管确认恢复；当前 Android 端调用已存在。
- 事故、故障、投诉上报与复核留痕；不新增未获 HTML 批准的深度事故工单。
- 设备绑定和岗位权限校验。

后端需要给安卓端提供：

- 当班项目列表。
- 可核销权益摘要。
- 场次和容量摘要。

### 12.3 与第三方设备系统

可能对接：

- 扫码枪。
- 出口闸机或摄像头感应器，用于匹配入场记录后自动扣减实时在玩人数。
- 项目控制设备。
- 视频监控。
- ⚠️ 2026-07-04 作废：闸机 NFC 联动、NFC 手环（现场核销统一二维码扫码，不再采购 NFC 读卡器/手环/闸机 NFC）。

第三方设备接入必须通过开放平台与安全鉴权，不允许直接写核心表。

### 12.4 与数据分析风控

输出指标：

- 项目客流。
- 项目核销数。
- 核销失败率。
- ~~人工放行率~~（**已废止·见文首口径**，该指标停用）。
- 项目容量利用率。
- 现场实体排队的估算等待时长（仅现场大屏提示）。
- 巡检失败率。
- 事故率。
- 设备故障时长。

高风险信号：

- 同一权益短时间多次核销。
- ~~人工放行过高~~（**已废止·见文首口径**，该风控信号停用）。
- 巡检失败后仍发生核销。
- 设备维护状态下产生入场。

## 13. 风控与异常处理

| 异常 | 处理 |
|---|---|
| 权益已使用 | 拒绝核销，写失败事件 |
| 项目安全容量已满 | 恒定拒绝并自动停运，任何岗位不得扩容绕过 |
| 项目暂停 | 拒绝普通核销 |
| 人工放行（**已废止·见文首口径**） | 该动作不再提供；核销只能成功、拒绝或失败 |
| 巡检警告 | 留痕并通知，不自动暂停 |
| 巡检阻断 | 按设备分类/依赖关系停止相关设备或项目新增核销，进入整改复检 |
| 设备故障 | 按关键/辅助分类与依赖关系决定停单台设备或整个项目；判断和审批留痕 |
| 检修未确认即尝试恢复 | 拒绝状态流转，保持 maintenance，写风险事件（5.1.1） |
| 检修中产生核销 | 拒绝核销（project_not_allowed），记高风险信号 |
| 超容触发 | 安全容量硬上限恒拒绝（session_full）、自动停运并落 `amusement.incident.over_capacity`；运营容量软上限告警放行，按配置记录事件或仅提示 |
| 全园故障 | 依 §6.8 停新销售和待付款，仅停游乐相关核销；拒绝尚未受理的晚回流并核实原路退款；按原入场事实核定补偿，不把原快照当不可撤销资格 |
| 游客争议/投诉 | 以 incident_type=complaint 上报并走事故状态机复核闭环（P0 记录+可复核，修正(2026-06-19 R5业务HTML缺口审计 F11/F12)） |
| 事故上报 | 进入事故处理流程 |

## 14. P0/P1/P2 开发顺序

### P0：最小运营闭环

- 项目档案。
- 项目规则。
- 场次管理。
- 容量控制。
- 在线扫码核销。
- 核销失败记录。
- ~~人工放行~~（**已废止·见文首口径**，该 P0 范围项作废）。
- 核销事件留痕。
- P0 安全巡检模板。
- 开放前安全巡检。
- 营业中抽检。
- 阻断项自动暂停。
- 整改复检。
- 主管恢复开放审批。
- 后台项目和核销页面。
- 安卓端项目核销。
- 定期检修记录与主管确认恢复营业（PRD §9 已列 P0 验收：检修必填项留痕、主管确认前不可恢复营业）。
- 设备关键/辅助分类、依赖关系和故障停运范围。
- 团体/包场现行业务及主管审批。
- 游乐公司、游乐商户结算输出和数据隔离。

### P1：现场运营增强

- 动态容量：只调整单个项目运营容量（软上限）的已批准配置。

### P2：智能分析和深度集成

- 客流预测。
- 自动调度。
- 智能安全预警。
- 游客体验分析。

> **James 2026-09-01 逐句批准的边界**：动态容量只允许调整单个项目的运营容量（软上限）配置，不得按场次/时段或点位/设备新增容量维度，不得改变安全容量（硬上限）不可绕过、达到即阻断并自动停运的规则；P2 能力只输出经营或安全辅助结果，不得直接执行核销、放行、停运、恢复、审批或修改在玩人数。上述能力须按综合体、游乐公司、游乐商户、项目、员工与设备权限隔离数据。

## 15. Java 后端模块建议

包名建议：

```text
com.complex.amusement
├── project
├── schedule
├── verification
├── capacity
├── device
├── safety
├── maintenance
├── incident
├── event
└── api
```

每个子包建议包含：

- controller
- application
- domain
- repository
- dto
- mapper

## 15C. 场次结束与营业日人数释放（TK-17/18，迁移 V483/V484）

- **原件及数量来源**：`amusement_session_endings` 保存原计划结束、实际结束、自然/提前模式、确认人员与时刻、原因、凭证及锁定的综合体营业日；场次、成功入场和释放记录保存相同来源事实。计划时间和原核销不回改。项目快照只减少本次确实释放的未出场人数，不能以场次结束清空整个项目。
- **自然结束及营业日结束**：沿原调度入口调用 `AmusementSessionLifecycleService`，按场次或入场锁定的营业日边界逐批释放；新营业日已入场的人不被旧日处理误扣。每条成功入场只能释放一次，结束后的原入场再次出场不扣新人。缺真实来源和生效版本保留待处理，不猜默认边界，不为旧数据补造事实。
- **实际清场后提前结束**：`POST /amusement/sessions/{id}/end` 需 `amusement.session.end` 权限及实际综合体、商户交集；提交实际清场确认、时刻、原因与真实附件。只允许开放中、原计划区间内、不在未来且清场时刻之后没有新入场的记录；项目行锁与核销共用。此操作不接受手填人数。
- **未履约事项**：`amusement_session_followups` 关联原入场、个人预约、团体预约及原票；展示真实后续取消/补偿结果。只读待办不能凭备注或勾选结案，不虚构退款、不把局部场次事件假定为全园故障。
- **读取与页面**：`GET /amusement/sessions/{id}/endings`、`/followups` 需场次查看权限；`GET /amusement/count-releases` 需核销查看权限，按锁定综合体及实际商户过滤。项目场次页提供结束原件和待办，核销记录页展示系统释放来源、边界、执行时间及人数。
- **验证边界**：新链仍须完成真实竞争事务与全部回归；旧表字段保留并不构成新的场次容量或人工改数入口。后续真实补偿结果的完整承接随 TK-09/10/14 独立验证。

## 15A. 全园故障状态（CG-08a，迁移 V446，依据 ENUM「全园故障与补偿通票」）

- **表**：`amusement_park_wide_faults`（id、project_id→projects、status pending_activation|active|pending_lift|lifted、reason、initiated_by/role/at、activation_confirmed_by/role、activated_at、lift_initiated_by/role/at、lift_reason、lift_confirmed_by/role、lifted_at；部分唯一索引 `(project_id) WHERE status <> 'lifted'`：同综合体同一时刻只允许一条未解除记录）；`amusement_park_wide_fault_actions`（fault_id、action initiate|confirm_activation|initiate_lift|confirm_lift、actor_id、actor_role、note、created_at）。
- **岗位 → 权限码**（技术决定）：游乐公司负责人＝`amusement.park_fault.confirm_as_head`；工程或安全岗位＝`amusement.park_fault.confirm_as_engineering_safety`；查看＝`amusement.park_fault.view`。请求以 `role` 指明本次所用岗位，服务端按该岗位的权限码校验。
- **服务** `AmusementParkWideFaultService`：`initiate`（任一岗位发起 → pending_activation；同综合体已有未解除记录 409 `PARK_WIDE_FAULT_ALREADY_OPEN`）、`confirmActivation`（第二人且另一岗位 → active；同一人 403 `PARK_WIDE_FAULT_SAME_PERSON_FORBIDDEN`，同岗位 409 `PARK_WIDE_FAULT_ROLE_PAIR_REQUIRED`，非待确认 409 `PARK_WIDE_FAULT_NOT_PENDING_ACTIVATION`）、`initiateLift`（仅 active → pending_lift，否则 409 `PARK_WIDE_FAULT_NOT_ACTIVE`）、`confirmLift`（同上双人双岗 → lifted，非待确认解除 409 `PARK_WIDE_FAULT_NOT_PENDING_LIFT`）、`list`、`listActions`。所有写操作幂等键必填、审计事件 `amusement.park_fault.initiated/activated/lift_initiated/lifted` 与 `*_failed`。
- **售票闸**：`ticketing.ParkWideFaultSalesGate`（amusement 域实现 `AmusementParkWideFaultSalesGate`，只读）。`TicketOrderService.createOrder` 在库存扣减前：票种含任一游乐类权益（`entitlement_type` 以 amusement 开头）且所属综合体处于 active 或 pending_lift → 409 `PARK_WIDE_FAULT_SALES_SUSPENDED`。综合体定位：当前项目范围 → 单店票归属酒吧的 `merchants.project_id` → 都定位不到则任一综合体生效即停售（fail-closed）。
- **后台页** ADM-AMU-006「全园故障状态」（`/admin/amusement/park-wide-faults`）：当前状态卡、发起 / 第二岗位确认生效 / 发起解除 / 第二岗位确认解除、留痕表、历史表。
- **TK-07/08 本批实现**：V463 新增 `ticket_orders.project_id` 售票快照；从票种商户／明确点位的合法唯一项目确定，无候选可用创建时已验证项目范围，多候选不得覆盖。含游乐而无唯一归属时停止售票；后续付款、退款及核销沿用快照，历史不回填。按 §6.8 在支付意向、储值扣款与未付款出票前停付；迟到收款保留收款事实并取消出票、关联原路待退。尚未受理渠道晚回流落拒收及待退关联，零金额只拒单；已受理单重放不倒退、已拒收单不因解除故障重新受理。票务通用与游乐直接核销入口只阻游乐权益，不消耗次数和容量，酒吧权益保持。故障生效/解除与上述闸共用事务锁，避免状态在验闸到落单之间变更。退款由财务真实执行和另一人员核实，原项目不明保持待核实、不得出款。CG-08b 其余补偿资格与展示缺口仍单列，局部故障付款前提示规则保持。

## 15B. 全园故障补偿通票（CG-08b，迁移 V447，依据 ENUM「全园故障与补偿通票」）

- **表**：`amusement_compensation_policies`（project_id PK、validity_days、min_days、max_days；出厂行 `__global__` 365 天；CHECK 1 ≤ min ≤ value ≤ max ≤ 3650，V461）；`amusement_fault_compensation_batches`（fault_id、status pending_confirmation|issued、reason、bearer_company_id＝决定发放补偿的域主管公司法律主体、validity_days、window_from/to＝故障生效→解除（未解除取发起时点）、valid_until、发起/确认的人与岗位、计数；部分唯一索引同故障只一个待确认批次）；`amusement_fault_compensation_items`（entitlement_id＝原票受影响游乐权益行即一个人份、order/ticket_type/parent_ticket/slot/customer、kind extend|full_reissue、share_count、original_session_id、original_entry_verification_id、original_valid_to、status pending|issued|used、new_valid_to、compensation_entitlement_ids、fulfilled_verification_id/at/settlement_price_cent；唯一键 (fault_id, entitlement_id)）；`issued_entitlements.compensation_item_id`。 **业务约束**：有效期允许范围为 1～3650 天、默认一年；TK-12 已由 V461、服务校验和页面整数校验共同保证范围，1 与3650可配置，0／3651／非整数不能提交有效配置。
- **既有候选快照实现（发起时）**：① 已入场核销受影响：`amusement_verifications`（entry、success）所在场次与故障时间窗相交、故障前未出场，取游乐类权益行 → full_reissue，同一人份有几条入场的只取最近一条（第十八批 GY 段第 1257 条）；② 未核销有效期内的不进快照，由客人故障当天到场自己登记延期（见下「到场登记」）。快照排除补偿补发行，以及同一起故障里已有补偿记录的人份（按父票与人份认，含延期与已取消的）；综合体口径：场次所属游乐项目/票种归属商户的 `merchants.project_id` 为空或等于故障项目。 **最新资格承接**：候选快照不是最终资格。按本次受影响原人份/次份的原入场事实，故障解除后才原入场者取消该事件下资格及未核延期；不能仅凭故障时有效未核记录维持资格。已原入场受影响者解除后使用补偿不在取消范围。发放与使用链须承接该判断，不能用补偿本身的使用时点误判原入场。
- **既有发放实现（确认时，须先承接最新资格）**：确认发放只办 full_reissue；延期（extend）在客人到场登记时当场办。full_reissue → 按原票该人份售出时所发权益（同父票同座次、非补偿补发行，场次终结作废的与已用完的照样算）逐行补发（次数按 TK-10 单次份折算、allocated_revenue 0、同订单/父票/座次、`compensation_item_id`；第十八批 AW 段第 296 条 296-R1 起不读票种现绑定，售出后票种再加或改的权益不补给早先售出的票）。 只对仍符合 §6.8 资格的原份额执行，不通过改写原成功核销或原结算消除资格差异。
- **到场登记（第十八批 GJ 段第 1214、1238 条，2026-12-25，有迁移）**：`CustomerTicketFaultArrivalController.register` → `TicketFaultArrivalService.register`。判定次序：本人是不是持票人、终端开关、定位（`SensitiveLocationGuard.requireCustomerInside`，取综合体敏感操作的地理范围）、幂等、逐人份判条件。批次表 `event_type` 加 `arrival_registration`，一起故障只有一条（两人同时登记并进同一条），没有发起岗位，直接为 `issued`；记录表 `status` 加 `cancelled`，`kind=extend` 恢复使用，另按父票与人份加一条查找索引。核销成功事件同一事务里由 `TicketFaultArrivalService.used` 处理：故障没解除或今天才解除的，解除后才入场的取消（留痕 `amusement.fault_compensation.arrival_cancelled`），故障期间只进酒吧的只收回酒吧与酒水；以后的日子用掉一次即收回，多次票过了原有效期才算。取消和酒吧酒水收回到原有效期与今晚闭店较晚者，用掉的收到今晚闭店，只缩短不延长。`TicketFaultExtensions` 供核销、我的票、到期提醒、转赠、退票与到期未核销款处理共用：补偿补发的不受首场次约束；延期的人份不受登记与该次故障解除两者较晚的那个营业日（还没解除取此刻，`affectedUntil`）及以前开过的首场次约束（第十八批 GY 段第 1259 条），其中酒吧入场和酒水只限该人份头一回来用的营业日（`usedBefore`）；单次票来过一次，剩下的检票类权益都算用完（`checkInUsedUp`，登记条件、延哪些行、延期游乐免检票三处共用）。坐标不落库、不进留痕。
- **核销挂钩**（`TicketVerificationService`）：补偿行成功核销 → 不发 `PointsConfirmRequestedEvent`、`sumOrderUnits` 排除补偿行；经 `ticketing.CompensationFulfillmentPort`（amusement 实现 `AmusementCompensationFulfillmentAdapter`）把核销记录、时点、结算价锁定到补偿记录（issued → used，一次）。 本段不重复计分只适用于完整补发机会；仍符合资格、仅延长原核销权的未核票，原付款时产生的积分照旧有效，首次使用不再产生积分，成长值仍按原规则在核销时记入。
- **双岗位**：发起/确认沿用 V446 两个岗位权限码与 `requireSecondPerson`（同一人 403、同岗位 409）。
- **端点**：`GET/POST /api/v1/amusement/compensation-policies/{project_id}`、`GET/POST /api/v1/amusement/park-wide-faults/{fault_id}/compensation-batches`、`POST /api/v1/amusement/compensation-batches/{batch_id}/confirm`、`GET /api/v1/amusement/compensation-batches/{batch_id}/items`。后台页 ADM-AMU-007。
- **展示及费用承接**：客人端“我的票”须逐受影响人份或次份展示补偿标注及其实际有效期，不只展示原票首项有效期、不新增短信或专用通知渠道。完整补偿新增履约费用由决定补偿的具体域主管公司承担，按补偿实际履约时生效的内部价及规则版本锁定，原履约与结算不回改；现有 bearer_company_id 及履约记录仅为承接基础，结算与展示是否完成仍须实施验证。

## 16. 验收标准

P0 完成时必须满足：

- 可以创建游乐项目。
- 可以配置场次安排和单个项目运营/安全容量；场次、时段、点位或设备不得另设容量。
- 安卓端或接口可以核销游乐权益。
- 只能在线核销；离线核销、电子预约排队、快速通道和人工放行入口均不可用。
- 重复核销会失败。
- 项目暂停后不能普通核销。
- ~~人工放行有权限、有原因、有事件~~（**已废止·见文首口径**，改为反向验收：任何岗位都不得放行不满足规则的核销，见 p0-end-to-end AC-AMU-02）。
- 每次核销成功或失败都能在事件中心查询。
- 后台能查看项目、场次、核销记录。
- ~~容量校验可按三维度（项目/场次/点位设备）取最小值放行，任一维度满即拒绝~~（**已废止·见文首口径**）；现行：容量只按该项目的实时在玩人数判定，安全容量硬上限满即阻断并自动停运，运营容量软上限告警放行。
- 出口设备感应匹配有效入场记录后自动减一；重复经过、无入场记录不扣减，任何岗位不得手工修改在玩人数。
- 项目状态和场次状态对外严格映射 HTML 七态；场次“已满员”只能自动推算。
- 巡检按点位顺序完成，缺点位不得完成；补录附证据并经主管复核；警告不误阻断，阻断进入整改、复检、主管恢复链。
- 设备按关键/辅助和依赖关系决定停运范围，分类变更有工程/安全审批留痕。
- 定期检修可记录检修单位（复用供应商）、工程师、检修时间、结果、异常说明、来源终端、点位。
- 主管确认前项目/设备不能从检修中恢复营业；确认后写 resume_business_at 并产生 amusement.project.resumed 事件。
- 游乐“当天/每天”按每个综合体统一的游乐营业日及所在地时区计算；不同综合体分别配置，不用全平台单键、单项设备配置或服务器默认时区替代。
- 全园故障按 §6.8 停新销售、停待付、拒绝尚未受理晚回流并核实退款，已受理单重复回调不另退；仅停游乐核销，正常酒吧权益保留。故障解除后才原入场者取消补偿，已原入场受影响者解除后使用补偿仍可；补偿有效期 1～3650 天、默认一年、逐份展示，局部故障不得直接发补偿通票。
- 实际清场后才可提前结束单个游乐项目场次并由事件清零；未清场不能借此清零，不终结整张通票或正常酒吧权益，清零来源与执行结果在记录页可查。
- 平台成功扣次后的现场未放行或交付争议进入异常复核并保留原成功事实；普通规则拒绝和明确设备/网络失败保持原状态，不自动退款。
- 游乐商户只能访问授权数据，结算输出含实际服务商户与已批准规则版本。

## 17. 已确认排期与后续供应商/法务资料事项

已确认：

1. 只支持现场实体排队和员工辅助入场；电子预约、电子排队、叫号、过号不进入任何后续 P 级。
2. 快速通道与离线游乐核销均废止，不进入后续 P 级。
3. ⚠️ 2026-07-04 作废：原"闸机/NFC 保留接口与硬件采购"取消——现场核销统一二维码扫码，不再采购 NFC 读卡器/闸机 NFC/NFC 手环。
4. 只有阻断结论或设备分类/依赖规则要求时自动停相关设备或项目；重大严重度负责通知升级，不单凭名称自动阻断；恢复营业必须主管确认。
5. 团体/包场是现行业务；P1/P2 增强范围及不得绕过的边界以 §14 James 2026-09-01 批准文本为准。

后续供应商/法务资料：

1. ⚠️ 2026-07-04 作废：原"真实闸机/NFC 厂商 SDK/API"取消（现场核销统一二维码扫码，无需 NFC 厂商适配）。
2. HTML 已列安全告知的正式文本由运营与法务提供；当前不新增电子免责或深度事故工单能力。

## 18. 变更日志

| 日期 | 类型 | 位置 | 内容 | 原因/依据 |
|---|---|---|---|---|
| 2026-12-25 | 改 | 抬头、§15B | V0.29：第十八批 GY 段第 1257、1259 条：补发快照按人份去重，取最近一次入场；延期不受原首场次约束的起点改为登记与故障解除两者较晚的时刻 | ENUM:148；BSM:800、801；待开发清单第 1257、1259 条 |
| 2026-12-25 | 改 | 抬头、§6.8、§15B | V0.28：第十八批 GJ 段第 1214、1238 条：没入园的客人故障当天到场登记延期，补发快照不含未核销人份；写明登记、取消、收回与不受原场次终结限制的落点 | ENUM:148；BSM:800、801；规矩 117；待开发清单第 1214、1238 条 |
| 2026-12-23 | 实现现状 | 抬头、§6.4.2 | V0.27：第十八批 FY 段第 1059 条 1059-R2——每个综合体自带出厂营业日版本，游乐核销与场次不用先配营业日（V993） | BSM:1683；待开发清单第 1059 条 |
| 2026-12-22 | 改 | 抬头、§6.8、§15B | V0.26：第十八批 FP 段第 884 条：未核延期的票首次使用只记成长值，积分付款时已记、不再产生 | ENUM:148「延期后使用不再产生积分；成长值仍按原规则正常计算」；规矩 83（操作员 2026-12-22 积分铁律）；待开发清单第 884 条 |
| 2026-12-22 | 实现现状 | §6.4、§7.9、§7.15、§7.16、§8.8 | V0.25：第十八批 EF 段第 474、475、537、642 条——登记收游客争议且不进统一异常表；两表加退场留存三列（V951）；停运停用记录带判定全文与姓名；不依赖的关键设备整项目停止只看另一台有没有未放行故障（V950 更新列说明） | BSM:1264、BSM:1272、BSM:1273；待开发清单第 474、475、537、642 条 |
| 2026-12-22 | 改 | source_terminal | 终端由 10 端改为 11 端（含独立经销商 Web 门户 `dealer_portal`） | PGM「受控的十一类终端」；待开发清单第 787 条 |
| 2026-11-24 | 改 | 抬头、§6.4.2 | V0.24：第十八批 CZ 段第 434 条 434-R1、434-R2：最高权限本人提交的综合体营业日版本即批准、不建复核单（同一时点已有已批准版本 409），「营业日配置」页对最高权限本人按钮写明提交即批准、不显示组织链最终审批人 | BSM:576「持授权 U 盘密钥的最高权限本人发起的操作，不需要经过任何审批。」；BSM:1682；待开发清单第 434 条 |
| 2026-11-24 | 改 | 抬头、§5.1.1、§6.6.2、§7.9、§7.13、§7.14a、§7.15、§7.16、§8.7、§8.8 | V0.23：第十八批 CV 段第 442、443、444 条：巡检动作行记操作人（V828），批准恢复营业与检修确认禁止本单经手人单人闭环，巡检人与检修填写人取提交账号；关键设备停运、辅助设备停用事件表（V829）由巡检到期作业补记，新增 1 个接口；事故与设备故障登记区分类型、核项目与设备，设备故障并入停用来源；工作手机登记与处理；按 2026-12-04 操作员答复 10、15，设备故障可登记为整个项目（`PROJECT_FAULT_STOPPED`），主管可改登记设备（V831 `amusement_incident_actions` 加前后设备码、CHECK 加 `device_changed`，新增 1 个接口）；按答复 9、14，后台网页同样可办，阻断、重大事故自动暂停后由主管批准恢复营业（V831 CHECK 加 `reopen_approved`，新增 1 个接口） | BSM:940；BSM:1270；BSM:1271；BSM:1272；BSM:1300；BSM:1301；第十八批裁决 97⑨⑩⑭⑮；待开发清单第 442、443、444 条 |
| 2026-11-24 | 改 | 抬头、§6.4.2 | V0.22：第十八批 CC 段：第 399 条 399-R1、399-R2 游乐权益模板指定游乐项目（V770）、提供方按项目经营商户校验，核销只认指定项目；第 400 条 400-R1、400-R2 游乐类模板新建即 `unlimited_in_day`，当天首次入场照判本场检票，同一人份各设施合计营业日数封顶 | BSM:784；BSM:1033；BSM:800；第十八批裁决 83；待开发清单第 399、400 条 |
| 2026-11-24 | 改 | 抬头、§6.4、§6.6.2、§7.9、§7.18、§8.7 | V0.21：第十八批 CF 段第 404、405、406、407、409 条：点位缺扫码补录（V768 走点表 `backfill_id`）；开放判定巡检一段按当日（上一个闭店时点起）合格巡检与全部未复检或待批准阻断项判；设备分级与依赖关系、分级申请与历史、辅助设备继续运行判定（V769）与按分级判停用范围；新增 5 个接口；「仅提示」不落软上限事件，核销结果带已达运营容量提示 | BSM:1267；BSM:1271；BSM:1300；PGM:528；第十八批裁决 84；待开发清单第 404、405、406、407、409 条 |
| 2026-11-20 | 改 | 抬头、§7.18、§8.7 | V0.20：第十八批 BS 段第 373 条：游乐项目巡检点位清单与走点表（V727）、营业中抽检间隔与当班未抽检记录两表（V728）、新增 6 个接口、巡检到期任务作业判当班未抽检；配了点位的项目新建巡检须先走完全部点位 | BSM:1300；第十八批裁决 76；待开发清单第 373 条 |
| 2026-11-18 | 改 | 抬头、§15B | V0.19：第十八批 AW 段第 296 条 296-R1：full_reissue 改按原票该人份售出时所发权益逐行补发，不读票种现绑定 | ENUM:148；待开发清单第 296 条 |
| 2026-11-11 | 改 | 抬头、文首已落地清单、§6.4.2、§7.7 索引 | V0.18：第十八批 AH 段第 219 条 219-R1：票内游乐消费与预览扣次前判本场已检票、一份封顶；第 239 条 239-R1：游乐侧有效期闸只拦未生效，票面到期由票务侧按本场已检票例外复核；第 219 条补充：V619 删除 `uk_amusement_verifications_active_entry`，§7.7 索引清单删去该行 | BSM:800「该票所含的各项权益（各酒吧入场、酒水赠饮、游乐、餐饮券、零售券等），只能在完成检票环节所在的那一个场次内核销……」；ENUM:46；BSM:780「按可用次数逐次核销（每用一次扣一次，剩余为 0 才算用完）」；V619 迁移 |
| 2026-11-11 | 改 | 抬头、§7.15、§7.16 | V0.17：第十八批 AG 段第 255 条 255-R3：游乐事故上报人（`amusement_incidents.reported_by_user_id`）与事故处置动作操作人（`amusement_incident_actions.operator_user_id`，含新建、追加处置、关闭）改取登录人，请求体里的 `reported_by_user_id`、`operator_user_id`、`closed_by_user_id` 不再读；系统超容事故上报人仍记 `system` | PGM:899「谁发起、谁销售、谁服务、谁第一个处理异常、为什么、谁审批、结果是什么，都要能查到。」；决策台账 18AE 198-R3「服务端操作人一律取登录人」先例；AmusementSafetyService 现码 |
| 2026-11-04 | 改 | 抬头、§8.5 | V0.16：第十八批 Q 段第 146 条安卓工作手机「游乐核销」屏改走票务核销入口 `POST /api/v1/ticketing/verifications`，删去「场次（可选）」输入、补扫码核销，不再调游乐直连入口；项目由入口点位或设备定位，场次取当前开放场次，员工不选项目与场次 | BSM:552「进场之后，工作手机扫客人二维码核销各酒吧入场、赠饮、游乐等场内权益」；BSM:766「和游乐相连，票里的游乐权益到项目入口核销。」 |
| 2026-11-03 | 改 | 抬头、§6.4.2、§8.5、§10.1、§12.2 | V0.15：第十八批 O 段第 129 条下线游乐离线核销（安卓离线核销队列与同步入口、后端离线同步与离线权益包接口删除），端侧现状、离线核销下线口径、核销 API 表与 §10.1 核销员、§12.2 安卓端承接的离线排队现状改为已下线；验证边界删去离线拒绝记录范围隔离两处说法（所依据的用例已随通道删除） | BSM:800「……核销必须在线、不做离线核销。……」 |
| 2026-10-17 | 改 | §16 | V0.10：验收清单明确为故障解除后才原入场者取消补偿，与 §6.8 及 C09 一致，不扩大至故障期间已经原入场并受影响者 | C09 最终裁决及本轮逐句核验 |
| 2026-10-26 | 增 | §6.4.2 | V0.14：`amusement_business_day_configs` 即综合体营业日、补闭店时点及上下限（V553）；酒吧逐家另配；页面改名「营业日配置」 | ENUM L187、BSM L1682、DEC-BIZDAY-001 |
| 2026-10-18 | 改/增 | §6.4、§15C | V0.13：同步项目实时容量、巡检恢复、综合体审批营业日版本、实际清场与按原入场事实释放；两入口真实日窗激活及关联票务、凭证验签和设备来源区分，保留未完成验收范围 | 已批准业务规则；TK-15/16/17/18，V483/V484/V487 |
| 2026-10-17 | 改/增 | §5.2/5.5、§6.4/6.8、§15A—C、§16 | V0.09：同步核销五态、履约争议复核、每综合体营业日、清场后提前结束及展示、停售晚回流处理、权益级停核销、补偿资格/范围/展示；既有实现与批准目标分别说明 | 本轮已批准 BSM/ENUM 对应条目，C03/C08/C09及附件32/34/35/40/43/45 |
| 2026-10-17 | 增 | 抬头、§15C | V0.08：CG-03 在玩人数系统自动清零作业、留痕表、两条清零规则与审计事件 | BSM「出场自动扣减」「在玩人数不允许人工调整」条；迁移 V448 |
| 2026-10-17 | 增 | 抬头、§15B | V0.07：CG-08b 补偿通票数据模型、快照与发放规则、核销挂钩、端点与后台页 | ENUM「全园故障与补偿通票」条；迁移 V447 |
| 2026-10-17 | 增 | 抬头、§15A | V0.06：CG-08a 全园故障状态表、岗位→权限码、服务与错误码、票务售票闸、后台页 | ENUM「全园故障与补偿通票」条；迁移 V446 |
| 2026-09-01 | 改 | 文首、§18 | V0.05 门禁同步：把 BSM 经营看板引用补全为唯一条目名；业务正文与范围不变 | `verify:entry-anchors` 唯一锚点要求 |
| 2026-09-01 | 改 | §9 | V0.04 Grok 只读复审返修：游乐报表改回现行 P0 经营看板，不再把现行客流、核销、容量和异常看板误标为 P2 | M07 同一 Grok 会话第二次复审阻断项 1；BSM「连接经营看板，管理层看项目客流、容量和异常」及 A §8 |
| 2026-09-01 | 改 | §2.1、§8、§9、§12.2、§14、§17 | V0.03 Grok 只读复审返修：P1 增强只保留动态容量；事故/故障/投诉记录、设备状态和现场核验留痕改回现行业务；删除未获 HTML 批准的电子免责与深度工单增强；准确登记 `approveReopen` 只联动 `maintenance/closed → open`、不强翻 `paused` 的代码缺口 | M07 同一 Grok 会话复审阻断项 1-2；ENUM「游乐增强阶段」、BSM「后续增强能力」及 `AmusementInspectionService.reopenProjectIfBlocked` |
| 2026-09-01 | 改/删/增 | 全文 | V0.02 M07 收口：容量改单项目实时在玩人数；电子预约排队、快速通道、离线核销、人工放行与扫码出场登记下线；对齐项目/场次/巡检状态、设备分级、点位顺序巡检、全园故障、营业日/时区、游乐商户结算与隔离；代码事实核到 V385；写入 James 批准的 P1/P2 增强边界 | M07 Codex/Grok 双审及交叉审计；James 2026-09-01 裁决与三份 HTML 精确文本批准 |
| 2026-06-07 | 增 | §4.2 核心对象 | 新增 AmusementMaintenanceRecord、AmusementCapacityConfig 对象 | 检修记录与点位/设备容量第三维需有承载对象（amuse-1/amuse-2/kiosk-4） |
| 2026-06-07 | 改 | §4.1 设备与巡检聚合 | 聚合说明补"定期检修记录" | 检修纳入设备与巡检聚合（amuse-2/kiosk-4） |
| 2026-06-07 | 改 | §5.1 项目状态机 | 补 unopened/abnormal 两态，给中英双列映射，明确 maintenance 归并口径与流转 | 与 PRD/字段字典 6 态对齐（fielddb-5、基准 D7） |
| 2026-06-07 | 增 | §5.1.1 | 新增检修恢复营业状态机硬约束"主管确认前不可恢复营业" | kiosk-4 建议、PRD §11 已确认规则 |
| 2026-06-07 | 改 | §6.4 核销流程 | 新增三维度容量校验取最小值规则，第 6 步补刷新点位/设备容量快照 | 三维度容量第三维落地（amuse-1、PRD §11） |
| 2026-06-07 | 改 | §6.6.1 检修流程 | 明确检修单位=复用供应链 suppliers 主数据（maintenance_vendor_id 外键、supplier_category=maintenance/service） | amuse-3、基准 D7 供应商口径 |
| 2026-06-07 | 改 | §7.1 amusement_project | status 列出完整 CHECK 取值并补 unopened/abnormal | fielddb-5 |
| 2026-06-07 | 改 | §7.9 amusement_device | 增 capacity/max_concurrent 字段 | amuse-1 点位/设备维度容量 |
| 2026-06-07 | 增 | §7.14a/§7.14b/§7.14c | 新增 amusement_maintenance_record、amusement_capacity_config、amusement_capacity_snapshot 三表及字段字典 | amuse-1/amuse-2/kiosk-4；容量快照物化口径落地 |
| 2026-06-07 | 增 | §8.7.1 | 新增"提交检修""主管确认恢复营业"两个 API | amuse-2/kiosk-4 |
| 2026-06-07 | 增 | §11 事件留痕 | 补主管确认恢复与项目恢复事件，现已统一为 `amusement.safety_inspection.reopened`、`amusement.project.resumed` | kiosk-4；命名遵基准 D4 |
| 2026-06-07 | 改 | §13 风控表 | 补"检修未确认即恢复""检修中产生核销"异常处理 | kiosk-4 状态机约束 |
| 2026-06-07 | 改 | §14 P0、§16 验收 | 检修记录与主管确认恢复营业归 P0，补三维度容量与检修验收项 | PRD §9 验收口径 |
| 2026-06-07 | 改 | §15 Java 模块 | 增 capacity、maintenance 子包 | 与新增表/能力对齐 |
| 2026-06-08 对抗式复核 | 改 | §5.5/§11/§12.1/§13/§18 | 将离线核销待同步、离线冲突和对应事件/风险项统一标注为 P1 预留、P0 不启用 | 避免实施方把游乐离线核销误做成 P0 功能；对齐票务二维码必须在线核验、截图无效的已拍板规则 |
| 2026-06-10 审计收口执行 | 改 | §1/§2/§9/§14/§18 | 明确 P0 只做项目、场次、容量、在线核销、人工放行、安全巡检、整改复检和主管恢复；巡检模板/记录改 P0；安全告知/事故工单 P1；游客自助预约排队、团体/包场和集团视图 P2 | 总控确认按推荐执行，修复游乐 P0 安全巡检与旧 P1 页面/排期冲突 |
| 2026-06-12 默认方案收口 | 改 | §8 | 删除 `/api/amusement` 和相对路径作为当前开发依据，统一改为 `docs/openapi/openapi-p0.yaml` 已定义的 `/api/v1/amusement/*`；预约排队、离线同步、项目状态细分动作和独立规则 CRUD 标为后续扩展 | 执行“OpenAPI 为接口唯一事实源”的默认收口方案，避免游乐域前后端按旧路径开发 |
| 2026-06-13 OpenAPI 追溯闸口 | 改 | §8 | 游乐 P0 接口必须同时对齐 OpenAPI、operation 验收矩阵和 `p0-openapi-contract-closure-appendix-v0.1.md`；未进入追溯附录不得生成 Controller、SDK/mock 或接口自动化 | 防止游乐核销、容量、状态、安全巡检和恢复审批遗漏权限、事件、终端或样例准入追溯 |
| 2026-06-18 D6 字段口径统一 | 改 | §6.4/§7.4/§7.12/§7.13/§7.14 | 以真实迁移 V014 为准：容量计数列统一 `used_capacity`（弃用 `checked_in_count`）；`amusement_safety_inspections` 列出真实列并把 `session_id/device_id/inspector_id/reviewed_by` 标为「目标增补字段（P0，尚未迁移）」；`amusement_safety_inspection_items`、`amusement_safety_template_items`（含 `severity`）标为整表目标增补；与 `amusement-p0-safety-inspection-spec` §4 口径一致 | 消除文档「声称已存在」与真实迁移不符的假象（三方字段口径统一） |
| 2026-06-18 D11 游乐现状标注 | 增 | 顶部横幅后 | 新增 D11 现状补强：①现场核销未校验票务权益 ②approveReopen 不联动 open_status、无项目级 pause/resume 端点 ③检修表/`/maintenance-records`/`/confirm-resume` 缺失 ④三维度容量仅场次单维（capacity_config/snapshot 未实现），每条写「现状→目标→候选验收口径（已升正式验收）」 | 让 §6/§7/§8/§16 中「声称已落地」但真实缺失的能力对齐真实迁移/代码 |
| 2026-06-19 R5业务HTML缺口审计 F11 | 增/改 | §6.4/§7.15/§11/§13 | 超容/争议口径对齐(P0)：incident_type 增 over_capacity 独立枚举；超容除报警/拒绝外必须落 amusement.incident.over_capacity 事件；游客争议 complaint 入口+状态机确认 P0；与 F2 统一异常责任链衔接 source_domain=amusement；补验收与"硬阻断 vs 仅告警留痕"待业务确认 | 业务HTML #amusement 把超容/游客争议列 P0，但代码超容仅报警不落事件、incident_type 无 over_capacity（Grep 佐证：§7.15 枚举、JdbcAmusementRepository 安全上限维 check、V024 无 incident_type CHECK） |
| 2026-06-22 已实现修复回写 | 注 | §6.4 | F-OPS-03：硬安全容量禁 warn_only 旁路——warn_only 仅作用软上限告警放行，硬上限任何处置模式都阻断核销；over_capacity 事件 severity 恒 high 触发自动停运 open→paused | 回写 .160 已编译通过的修复（F-OPS-03） |
| 2026-06-22 已实现修复回写 | 注/增 | §6.6.1/§7.9/§8.6 | F-OPS-04：新增 amusement_devices 主数据 + 每设备 safety_check_interval_hours（空回退项目级 24h）；evaluateOpenEligibility 增"最近 PASS 巡检须在设备周期内有效"判定，过期返回 SAFETY_INSPECTION_EXPIRED 阻断核销；PASS 刷新 last_pass_inspection_at；新表 amusement_inspection_tasks + 薄 @Scheduled AmusementInspectionTaskJob（当时标为阶段4待实现，M07 已核实任务生成逻辑现已实现）；新增设备 CRUD 端点 GET/POST /api/v1/amusement/projects/{id}/devices（权限 amusement.device.view/manage） | 回写 .160 已编译通过的修复（F-OPS-04 + §6.6.1） |
| 2026-07-04 逻辑一致性修订 | 改 | §3/§6.4/§7.7/§7.9/§10.1/§12.2/§12.3/§16/§17 | 现场核销统一二维码扫码：作废 NFC 腕带/手环核销、闸机 NFC 联动；核销 method 弃 nfc/gate，设备类型弃 nfc/gate；硬件 NFC 读卡器/NFC 手环标不再采购 | 用户 2026-07-04 决定：现场核销统一二维码扫码，免采购 NFC 读卡器，客人凭证统一二维码（私人手机身份 Keystore 凭证与本次无关，保持不动） |
| 2026-07-27 v7审计 R-12 | 增/改 | §8.6a/§18 | 项目↔权益绑定由物理删改软删（迁移 V341）：加 archived_at/archived_by/archive_reason/delete_status/delete_requested_by/delete_requested_at/delete_reason 字段族（对齐 V271）+ CHECK + 生效偏索引；新增 archive/unarchive/delete-request/delete-approve 四端点，/remove 保留但语义改为存档；存档与删除理由必填、须先存档再申请删除、申请人禁自审、审批权 amusement.project_entitlement.approve 只授 role_platform_admin；核销绑定校验与管理列表只认生效绑定，墓碑行留库可恢复 | 删除铁律（删除=存库+前台不显+可恢复+分类+填理由+最高权限批准）；v7 审计 R-12 判 P0 守，见 docs/dev-plan-v7-audit-20260722.md |
