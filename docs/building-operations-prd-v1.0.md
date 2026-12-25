# 楼宇运营业务域 PRD（V1.30·据需求重建）

> **锚点口径（2026-08-05 R7·GAP-36 锚点重建）**：本文引用三份业务 HTML（BSM＝`business-system-map-for-operations-v0.1.html`／PGM＝`platform-governance-map-for-operations-v0.1.html`／ENUM＝`business-enum-quick-reference-v0.1.html`）时，一律采用**「条目名主锚点 + 行号辅助」**；标注「实测 L…」的行号为 **2026-08-05** 按现行 HTML `sed -n 'Np'` 逐条实测值，**以条目名为主锚点**，行号漂移不影响条目效力。变更日志章及既有「锚点复核」块内的历史行号为当时记录，一律不改写。

> 权限边界：本 PRD 只提供产品细化；三份业务 HTML 拥有最终业务解释权。其他文档、配置、代码和数据结构均不得覆盖 HTML；HTML 未记载的新规则须经用户批准并写入 HTML 后方可生效。

> 生成：2026-06-27。依据：M1 需求采集 §3-§6 + 业务 HTML §十（地产运营：设备/物业工单/能耗/巡检枚举）+ `platform-governance-map-for-operations-v0.1.html`「楼宇运营」+ `business-system-map-for-operations-v0.1.html`「物业服务/楼宇运营」+ V165-V168 迁移 + `com.complex.platform.facility` / `com.complex.platform.energy` Controller 与 Service。本文向业务 HTML §十对齐；冲突以业务 HTML 为最终解释权，本文同时逐字登记本轮真实 DB CHECK 与实际端点。
> 重建动因：据需求重建，旧骨架枚举漂移(设备3→6态/工单类型3→6/表计3→4/巡检4技术态→7业务态)已纠正。楼宇本体运营不能继续混在员工工作设备、游乐设备或旧商户服务工单里；V165-V168 已把楼宇机电设备、维保/物业工单、楼宇巡检、能耗抄表拆成独立领域骨架，尚不等于权威业务闭环全部完成，本文补齐产品/技术基线，避免后续再用旧 V022 工单或游乐安全巡检替代楼宇域。

## 0. 定位与边界
- 楼宇运营 = 综合体建筑本身的机电设备台账、维保/物业工单、楼宇巡检、能耗抄表与能源费应收。
- 数据隔离口径 = 综合体/项目级。表上保留 `project_id`，多数写路径在 Service 层调用 `authorizationService.requirePlatformScope()`；设施工单与商户服务工单彻底分表，商户侧自助提单应走 V022 `merchant_service_work_orders`，当前 V166 仍允许 `source=merchant_self` 的实现缺口见 §3/§6 C。
- 楼宇设备不同于员工工作设备、游乐设备：本域只管电梯/暖通/配电/给排水消防等建筑机电设施。
- **工单主表口径（2026-08-04 第三轮用户裁决 UD-06 / DEC-R6-26 定稿：彻底分表）**：**设施工单与商户服务工单分属两张表、各自独立状态链，不并主表**——
  - **设施工单**走 V166 `facility_work_orders`，承接设备告警、巡检异常、平台发起与现场工作人员报修，状态链见 §1 `status` 行（九态）；
  - **商户服务工单**走 `merchant_service_work_orders` / `merchant_service_work_order_actions`（V022），**恢复为该域主写表**，采用 ENUM「商户服务工单状态」条的**独立七态状态链**：已提交 / 已派单 / 处理中 / 待商户确认 / 已处理待关闭 / 已关闭 / 已取消（DB 侧为独立 ENUM／CHECK，不与设施工单九态混用）；
  - 看板按 ENUM「工单时效」要求**分行对照展示**，两类工单不合并计数、不互相映射状态。
  - **本条撤销 2026-08-04 F2 批的「统一主表、商户服务工单以 `source=merchant_self` 同表承接」口径**（该口径当时为待裁决登记项，现按用户裁决作废）。商户专区「我的工单」ADM-MER-004 继续走 `/api/v1/merchant-service/work-orders`，**无需向 `/api/v1/facility/work-orders` 收敛**；V022 的 7 值 CHECK 已存在，七态均可达，`cancelled` 的取消入口由第十八批 M 段第 111 条 111-R2 补上（第十八批裁决 27：派单前商户自己取消，派单后重复提或误提的由客户关怀部填原因取消；V586）；仍待对齐 V166 `merchant_self`、历史注释及看板分行指标，见 §3/§6 C。同一口径见 `real-estate-full-chain-domain-prd-v0.1.md` §3、`merchant-portal-zone-prd-v0.1.md` §3/§6。
- 能耗抄表独立归 `energy` 域；**（2026-08-04 第三轮用户裁决 UD-04 / DEC-R6-12 定稿）** 楼宇巡检类型**四类**——安防、消防、设施设备、环境卫生，**删除「能耗抄表」**，能耗抄表一律走**能耗域独立抄表流程**（按 PGM「巡检计划支持按类型模板自动排、主管手动排、按点位路线排三种」口径收口）。ENUM「楼宇巡检类型」条已同批改为四类，原五类口径作废。**DB CHECK 现为 4 值**（`security`/`fire`/`facility`/`environment`），与本裁决一致，**无需改造**。
- 不做：具体 IoT 协议接入、第三方远程表厂商对接、备件库存采购闭环；这些只保留字段或上下游连接点。

## 1. 业务对象与状态枚举（对齐 HTML §十；当前原值与目标待建分列）
| 对象 | 枚举/字段 | 当前 DB CHECK / 服务校验原值 | 目标业务口径与待建缺口 |
|---|---|---|---|
| 设施设备 `facility_equipment` | `equipment_type` | `elevator` / `hvac` / `power` / `water_fire` | 电梯扶梯 / 暖通空调 / 配电供电 / 给排水消防 |
| 设施设备 `facility_equipment` | `status` | `normal` / `alarm` / `fault` / `maintenance` / `disabled` / `retired` | 正常 / 告警 / 故障 / 维保中 / 停用 / 报废 |
| 设施设备 `facility_equipment` | `alarm_source` | `manual` / `iot` | 人工上报 / 远程或物联自动采集；仅告警时填写；后台状态变更入口为员工人工上报只记 `manual`，`iot` 留给物联设备真实接入后的记录 |
| 工单策略 `facility_work_order_policy`、工单 `facility_work_orders` | `work_order_type` | `repair` / `cleaning` / `complaint` / `rectification` / `inspection` / `internal_collaboration` / `other`（V550 起两处 CHECK 与 `FacilityWorkOrderService.TYPES` 均为 7 值） | 报修 / 保洁 / 投诉 / 整改 / 巡检 / 内部协作工单（内部部门间发起与流转） / 其他服务请求（ENUM「物业工单类型」）。内部协作工单的出厂策略照「其他」类型的出厂行种一份（V551，操作员裁决补充第 1 条：normal、响应 240 分钟、处理 2880 分钟、不需验收、处理人完成即结），开箱即可建单，之后可在「类型×优先级」策略矩阵后台改；商户自助不能提（只收报修、保洁、投诉、其他）。 |
| 工单策略/工单 | `priority` | `urgent` / `high` / `normal` | 用于匹配 SLA「类型 × 优先级」 |
| 工单策略 | `acceptance_by` | `handler` / `supervisor` / `reporter` | 处理人完成即结 / 主管验收 / 提单方确认。复杂类（大型设备报修）的主管验收＋提单方确认两道不是可配的验收方式：关联了设备的报修单一律两道，没关联设备的普通报修按此配置（HP-F02，V531；第十二批操作员裁决 2026-10-21 第 12 条，见 §3） |
| 工单 `facility_work_orders` | `source` | `merchant_self` / `platform` / `equipment_alarm` / `inspection` / `customer` / `lending_overdue`（V564 起 CHECK 与 `FacilityWorkOrderService.SOURCES` 均为 6 值） | 商户自助 / 平台 / 设备告警 / 巡检异常 / 客人投诉（V540，只经客人端建单） / 借用逾期未归还（第十八批第 18 条，V564，系统自动生成）；后两类后台人工建单 400 `VALIDATION_FAILED`。 |
| 工单 `facility_work_orders` | `status` | `pending_assign` / `assigned` / `processing` / `pending_review` / `pending_acceptance` / `accepted` / `closed` / `suspended` / `overtime` | 待派单 / 已派单 / 处理中 / 待回访 / 待验收 / 已验收 / 已关闭 / 已挂起 / 已超时；`accepted`＝主管已验收、待提单方确认（HP-F02，V531 起可达）。**（2026-08-04 第三轮用户裁决 UD-05 / DEC-R6-13 定稿）** 九态**按工单类型分支适用，不是全类顺序链**——①**保洁等无争议类**：处理人完成即结（`processing` → `closed`）；②**投诉类**：须**提单方确认**（`processing` → `pending_review` → `closed`），客人端投诉的提单方即客人；③**复杂类**（大型设备报修等）：须**主管验收 ＋ 提单方确认双闸**——现行实现：关联设备的报修完工进 `pending_acceptance`，主管验收与提单方确认先后不限，主管先验收为 `accepted`，两项齐全才 `closed`，不经 `pending_review`。原「待回访 → 待验收全类顺序链」读法作废。「复杂类」判定口径按第十二批操作员裁决 2026-10-21 第 12 条为关联设备的报修，见 §3 |
| 巡检模板/任务 | `inspection_type` | `security` / `fire` / `facility` / `environment` | 安防 / 消防 / 设施设备 / 环境卫生；**能耗抄表不属巡检类型**，走能耗域独立抄表流程（2026-08-04 第三轮用户裁决 UD-04 / DEC-R6-12 定稿为四类，ENUM「楼宇巡检类型」条已同批改为四类，见 §0）。DB CHECK 4 值与裁决一致，无需改造 |
| 巡检模板 | `abnormal_mode` | `light` / `to_work_order` | 「轻记录/重转整改工单」分级 / 全部转整改工单（PGM:846，见 §4） |
| 巡检任务 `facility_inspection_tasks` | `status` | `pending` / `in_progress` / `normal` / `abnormal` / `rectifying` / `rechecked` / `closed` | 待执行 / 执行中 / 正常 / 发现异常 / 整改中 / 已复检 / 已关闭 |
| 巡检任务 | `schedule_mode` | `template` / `manual` / `route` | 模板自动排 / 主管手动排 / 点位路线排 |
| 巡检记录 `facility_inspection_records` | `result` | `normal` / `abnormal` | 正常 / 异常 |
| 设备维保 `facility_equipment` | `last_maintenance_type`（维保完成参数 `maintenance_type`） | `scheduled_maintenance` / `routine_inspection` / `fault_repair` / `safety_test` / `part_replacement`（V550 CHECK，可空＝尚未登记过维保） | 定期保养 / 例行巡检 / 故障维修 / 安全检测 / 部件更换（ENUM「设备维保类型」逐字）。维保完成必选其一，台账记最近一次维保类型，每次类型随维保完成审计留痕。 |
| 能耗表计 `energy_meters` | `meter_type` | `electricity` / `water` / `gas` / `heat_cold` | 电表 / 水表 / 燃气表 / 冷热量表 |
| 能耗表计 `energy_meters` | `gather_object` | `public_area` / `merchant` / `equipment_circuit` | 公共区域 / 商户 / 设备或回路 |
| 能耗表计/读数 | `read_mode` | `remote` / `manual` | 远程自动读 / 人工抄表 |
| 抄表读数 `energy_meter_readings` | `status` | `pending` / `recorded` / `reviewed` / `abnormal` | 待抄 / 已抄录 / 已审核 / 异常 |
| 抄表读数 `energy_meter_readings` | `abnormal_reason` | `surge` / `drop` / `zero` / `reverse` | 突增 / 突降 / 零读数 / 读数倒走 |
| 合同 `contracts` | `energy_fee_basis` | 写入与 V480 DB CHECK 仅接受 `none` / `by_contract` | 无代收约定 / 独表实际费用代收；公区及水电损包含在物业费中。详见§5。 |

> **工单分表口径（2026-08-04 第三轮用户裁决 UD-06 / DEC-R6-26 定稿，见 §0）**：上表的 `facility_work_orders`（V166）只是**设施工单**主表；**商户服务工单彻底分表**，主写 `merchant_service_work_orders`（V022），采用 ENUM「商户服务工单状态」条的**独立七态状态链**（已提交/已派单/处理中/待商户确认/已处理待关闭/已关闭/已取消），并按 ENUM「工单时效」在看板上**分行对照**展示。上表 `facility_work_orders.status` 九态**不适用于商户服务工单**。原 F2 批「统一主表、`source=merchant_self` 同表承接」口径已撤销。

## 2. 设施设备台账（V165）
**业务规则**
- 建台账时记录名称、4 分类、安装空间、品牌、型号、供应/厂商、责任人、项目/商户归属；初始状态固定为 `normal`。
- **新建设备须带所属综合体项目（第十六批第 8 条，2026-10-26；PGM「所有基础对象都要带“综合体项目归属”」、BSM「楼宇设备告警由楼宇保安/物业中正在当班且承担接警任务的人员统一首接」）**：`POST /api/v1/facility/equipment` 新建时 `project_id` 必填，缺失 400 `VALIDATION_FAILED` 且不落库；后台新增设备弹窗加「所属综合体项目」下拉（有项目查看权限 `governance.project.view` 的取可见项目清单；没有该权限或取不到清单时只列本人项目；默认本人项目，没有可选项目不能提交），设备告警按设备项目解析当班接警人。存量无项目的设备不回填。
- **设备维保类型（第十六批第 36 条，2026-10-26，V550；ENUM「设备维保类型」、BSM「维保分定期保养、例行巡检、故障维修、安全检测、部件更换」）**：维保完成登记须选本次维保类型（五类之一），台账字段 `last_maintenance_type` 记最近一次；存量设备不回填。维保记录与设施工单的关联未建，见 §6 G。
- 每台设备单独配置 `maintenance_cycle_days`。下次维保到期 `next_maintenance_due` 由 `install_date` 或最近一次 `last_maintenance_at` 加周期派生并固化；`GET /maintenance-due` 读取到期清单，已批准删除的设备不列出，已存档的、申请删除待批的照列，不想再提醒的改停用（第十八批 EM 段第 596 条 596-R1；BSM:571「把数据转入后台留存、前台各处不再显示」；第十八批裁决 104④）。
- **到期维保单业务目标**：到期提醒自动生成维保单。当前 `FacilityEquipmentService` 只提供到期清单查询和 `maintenance-done` 回写，未见到期扫描/自动创建设施工单的服务或定时任务，列入 §6 I 待建。
- 状态改为 `alarm` 时必须带 `alarm_source`；此入口为员工人工上报，只收 `manual`，带 `iot` 或缺失拒绝（`VALIDATION_FAILED`，不落接警单），后台工作台不再提供告警来源下拉、固定按手工提交；物联来源须经真实设备接入，不能自行声明（第十四批 OBS-13-06，PGM「告警来源支持人工上报与远程/物联自动采集两种」）；离开 `alarm` 会清空告警源、备注和告警时间。
- 状态改为 `alarm` 或 `fault` 时必须带优先级 `priority=urgent|high|normal`（紧急/高/普通，由上报人或物联网上报当场选；第十二批操作员裁决 2026-10-21 第 1 条），缺失或取值不对拒绝（`VALIDATION_FAILED`）。
- 状态改为 `alarm` 或 `fault` 时发布 `FacilityEquipmentAlarmedEvent`（带设备项目、位置、四组台账分类、负责人与上报优先级），工单服务监听后自动生成 `repair` 工单：优先级取上报优先级，项目与位置取设备台账，`source=equipment_alarm`，标题为“设备告警: 设备名”；同一事务落接警单并首次派发（见 §3「自动告警接警」实现现状）。
- 维保完成调用 `maintenance-done`：须带 `maintenance_type`（缺失或不在五类内 400 `VALIDATION_FAILED`），写 `last_maintenance_at=now` 与 `last_maintenance_type`，状态回 `normal`，按维保周期重算 `next_maintenance_due`；审计 `facility.equipment_maintained` 载荷记维保类型。设备编辑、状态变更与维修工单关闭回写不改最近维保类型。后台设备行「维保完成」先选维保类型再确认，设备明细显示最近维保类型。
- **已存档设备的存档标记（实现现状，2026-12-01 第十八批 CY 段第 455 条 455-R1；BSM:569「点"存档"就从各处的选择列表里隐藏，不再被新业务选用；但历史照样能查、能对账。」）**：已存档设备的状态变更、维保完成（`FacilityEquipmentService.withStatus`）、编辑（`FacilityEquipmentService.update`）与维修工单关闭回写（`FacilityWorkOrderService.resetEquipmentIfClosed`）都沿用原存档时间、存档人、存档理由与删除申请（状态、申请人、申请时间、理由），不再清掉；要恢复仍点「取消存档」。
- **设备报废（HP-F03，V532）**：BSM「楼宇设备报废由设备所有权主体确认」。报废不能经状态变更直接置（`FACILITY_EQUIPMENT_SCRAP_APPROVAL_REQUIRED`），须提交报废申请（报废原因、处置方式，可指定最终审批人）进统一审批（`action_type=facility.equipment.scrap`，审批策略 `facility_equipment_scrap` 恒阻断、发起人沿直接上级链到其指定的最终审批人；设备台账只由平台／项目物业方维护，所有权主体即该方）；审批通过才把设备置 `retired` 并记批准人（终审人），驳回设备照常在用、可重新申请；同一设备同时只能有一张待审批申请。已报废设备不能经状态变更、维保完成或维修工单关闭改回在用（`FACILITY_EQUIPMENT_RETIRED`）。
  - 报废单 `facility_equipment_scraps` 分别记三项事实：审批（状态、批准人、批准时间、处置方式）；实物处置（批准后单独登记，须附已上传且绑定本报废单的凭证，`EVIDENCE_REQUIRED` / `EVIDENCE_BINDING_MISMATCH`，凭证只收真实文件上传）；款项（批准后财务登记一次残值与损失：残值记对回收方的应收 `source_type=facility_equipment_scrap`，收款走应收应付既有登记收付款，收足才算结清；损失记内部核算 `source_type=facility_equipment_scrap_loss`，登记即确认；两项均关联本报废单并归原设备项目）。清单按审批／实物处置／款项分列，实物已处置且款项已结清才算全部收尾；标报废不等于实物处置或款项完成。
  - 借入设备的报废按库存借用流程（FS-019）的双方确认、实物归还与赔偿款分别收尾办理，不进本表。
  - 后台楼宇运营工作台：设备行「申请报废」，状态变更下拉不再提供「报废」；「⑤ 报废处置」页签列审批、实物处置、款项与是否全部收尾，可登记实际处置（先上传凭证）与财务登记残值／损失（按元录入，`finance.ar_ap.manage`）；审批人待办识别「楼宇设备报废」。
  - 依据：BSM「楼宇设备报废由设备所有权主体确认」；ENUM「设备报废的审批、实际处置及款项记录，按业务系统地图的楼宇机电设备报废规则执行」；决策台账 2026-10-17 第 13 项 Q19。

**关键端点（实际 Controller）**
- `GET /api/v1/facility/equipment`
- `GET /api/v1/facility/equipment/maintenance-due`
- `POST /api/v1/facility/equipment`
- `POST /api/v1/facility/equipment/{equipment_id}`
- `POST /api/v1/facility/equipment/{equipment_id}/status`
- `POST /api/v1/facility/equipment/{equipment_id}/maintenance-done?idempotency_key=...&maintenance_type=...`
- `POST /api/v1/facility/equipment/{equipment_id}/scrap-requests`（报废申请，`facility.equipment.manage`）
- `GET /api/v1/facility/equipment-scraps`（报废处置清单，`facility.equipment.manage` 或 `finance.ar_ap.manage`）
- `POST /api/v1/facility/equipment-scraps/{scrap_id}/disposal`（登记实际处置，`facility.equipment.manage`）
- `POST /api/v1/facility/equipment-scraps/{scrap_id}/finance`（财务登记残值／损失，`finance.ar_ap.manage`）

**迁移 / 表 / 权限**
- 迁移：`V165__facility_equipment.sql`；报废 `V532__facility_equipment_scraps.sql`
- 表：`facility_equipment`；报废单 `facility_equipment_scraps`
- 权限：`facility.equipment.manage`（`domain=platform`、`risk_level=medium`、`requires_approval=false`）

## 3. 设施工单（V166）
**业务规则**
- **自动告警接警与休息边界**：当班且承担接警任务的人员主动确认“已收到并接手”，送达、响铃或接听均不等于确认；未确认按已配置告警类型、优先级和当班名单升级，自动语音仅催接正在当班且承担该任务的人。设备负责人休息时只收系统消息，下一工作时段确认，休息期间不计响应超时、不电话催促。设备停用或继续使用按专业负责人及维保单位预先确认的故障规则处理，未覆盖由当班专业人员判定；不等于授权平台直接远程停机。涉及人身安全立即按应急流程处置，不等待负责人上班或系统确认。接警后继续派修和跟踪，换班未结事项由下一班明确接手。
  - **实现现状（HP-F01，V529）**：
    - 接警单：告警自动建工单的同一事务内落 `facility_alarms`（待明确接手 `awaiting_takeover` / 已明确接手 `taken_over`）。响应时限按「告警类型×优先级」矩阵 `facility_alarm_response_policies` 计：告警类型＝设备四组台账（电梯扶梯/暖通空调/配电供电/给排水消防），优先级紧急/高/普通，后台逐格配置（不预置出厂数值；第十八批 GB 段第 1100 条 1100-R9 起，启用的格子须连同响应时限的下限、上限一起填，1 ≤ 下限 ≤ 时限 ≤ 上限（分钟），缺一个或越界 400 `VALIDATION_FAILED`，停用的不要求；保存按幂等键，失败记 `facility.alarm_policy_save_failed`）；该格未配置时拒绝上报（`POLICY_NOT_FOUND`）。
    - 接警值守安排：`facility_alarm_duty_assignments` 在已发布且未结束的班次上指定主接、备用、物业主管、项目负责人、专业处置人员及联系电话，项目取班次所属项目，同班同角色只能有一条有效安排；当班人沿顶班记录解析为此刻实际当班的人（与夜班值班经理同一份顶班解析），班次未开始或已结束＝休息，不联系。不做全天覆盖或缺岗补位。
    - 首次派发：当班主接逐人发员工系统消息、短信（`NotificationService`）并经外部语音服务端口 `VoiceCallSender` 呼叫（外部语音供应商接入前每次呼叫如实记呼叫失败 `VOICE_PROVIDER_NOT_CONFIGURED`、不记已拨出；短信供应商接入前短信不会显示已送出（总开关关时记未发送，开时记发送失败 `SMS_PROVIDER_NOT_CONFIGURED`），故此期间主接都按发送失败立即转当班备用），三条逐次写入 `facility_alarm_contact_attempts`、结果取通道真实返回（系统消息里优先级写紧急／高／普通，响应时限按本地时间显示）；此刻无当班主接，或每个主接短信未送出且语音呼叫失败，同一次上报内立即转当班备用并记转备用时间。设备负责人只收一条系统消息，不发短信、不打语音。
    - 明确接手：`POST /api/v1/facility/alarms/{alarm_id}/take-over` 是唯一改变接警状态的动作，只有此刻当班的主接、备用、物业主管或项目负责人可接，写 `facility_alarm_takeovers`（确认人、班次、角色、时间）；消息送达或已读、拨通、响铃、接听都不改接警状态。接手不改工单状态，接手人按原派单流程派维修；接警单仍待明确接手（含换班后回到待接手、须下一班明确接手）时，该自动工单拒绝派单（`ALARM_TAKEOVER_REQUIRED`，被拒记 `facility.work_order_assign_failed`，依据 BSM「接警不等于维修完成，接手后派相应维修人员并跟踪处理和验收」）。
    - 超时升级（V529＋定时作业 `FacilityAlarmEscalationJob`，prod 开启、默认每分钟一轮）：待接手且已到响应时限的，轮次加一，向此刻当班的主接、备用、物业主管、项目负责人发系统消息＋短信＋语音，响应时限按同一格顺延，下一轮按届时的当班范围继续升级；值守安排内此刻无人当班的，不联系安排外的人、不叫醒休息人员，只留「无人接手」事实（`facility.alarm_unclaimed`）。任何一轮都不把告警或工单置为已响应、已完成。
    - 换班交接：已接手的告警，接手人那一段班次（原班或顶班时段）结束，或领班给那一段追加了此刻生效的临时顶班（班中顶班）而工单未关闭的，回到待明确接手、清持有人（接手历史留在 `facility_alarm_takeovers`），重新计响应时限并向此刻当班主接派发（失败转当班备用）；下一班须经「已收到并接手」明确接手（记为换班接手），查看清单不算接手。工单已关闭的不进交接。
    - 故障处置规则（V530 `facility_fault_handling_rules`）：按单台设备或按项目×设备四组台账分类登记故障场景与处置要求，须设备专业负责人（平台员工）与维保单位（外包维保账号，限本项目）两方确认才生效，可停用。告警落单时无生效规则覆盖的标「未覆盖」，并向此刻当班的专业处置人员发系统消息＋短信（不在语音催接之列）。处置要求记录 `POST /api/v1/facility/alarms/{alarm_id}/disposition`：按覆盖该设备的生效规则处理的由此刻当班的接警值守人员记所按规则，未按已确认规则处理的须由此刻当班的专业处置人员记判定（停用或继续使用等）；每张接警单只记一次，只落记录，不调用任何设备控制、不改设备状态，不等于授权平台远程停机。
    - 前端与手机入口：后台楼宇运营工作台「④ 设备接警」页签含我的接警（「已收到并接手」、记录处置要求）、接警记录（联系与接手明细、覆盖规则）、接警值守安排、告警类型×优先级响应时限、故障处置规则登记/专业负责人确认/停用；设备状态变更表单在告警/故障时须当场选优先级。外包维保工单页可对本项目待确认规则作维保单位确认。员工手机首页「我的接警（已收到并接手）」列出待接手与本人持有的告警并可明确接手，待办与消息中心列待接警；公告「确认已读」不触发接手。
    - 依据：BSM「连接物业服务，设备告警与巡检异常自动生成物业工单，派单到人」条；第十二批操作员裁决 2026-10-21 第 1 条。
- **系统事件提单确认**：设备或点位在岗责任人承接确认；责任人不在岗或本人负责此次维修，由物业主管指定其他人员并留痕。复杂工单仍须主管／物业验收与提单责任人确认两项通过才关闭；接警不等于维修完成。
- 当前设施工单类型为 7 类（第十六批第 35 条 V550 补内部协作工单 `internal_collaboration`，按现有派单、转派与所配验收方式流转）、优先级 3 类；BSM「内部工单」条的指定受理部门、转其他部门协助与闭环流程未在设施工单上实现。SLA 不硬编码在服务里，按 `facility_work_order_policy(work_order_type, priority)` 查响应时限和处理时限，唯一约束 `uq_fwop_type_priority`。第十八批 GB 段第 1100 条 1100-R9（2026-12-24；BSM:521；BSM:1386；规矩 112）起，启用的格子须把响应、处理两个时限各自的下限和上限一起填，1 ≤ 下限 ≤ 时限 ≤ 上限（分钟），缺一个或越界 400 `VALIDATION_FAILED`，停用的不要求；出厂带的格子只有时限，上下限由人补。保存是整格覆盖：设施工作台的时限表单不预填时限和验收方，换类型或优先级时清空，时限、上下限和验收方填齐才能保存。
- 默认策略（**2026-08-04 对齐 BSM「运营细则（已确认）」条**）：保洁/巡检/其他按**处理人完成即结**（无争议类）；投诉按**提单方确认**（一律须提单方确认才能关闭）；**报修/整改按主管验收**，其中**复杂类（大型设备报修）须「主管/物业验收**并且**提单方确认」双闸——两者都通过才能关闭，缺任一不得关闭**。后台可通过 `POST /policies` 调整。
  - **实现现状（HP-F02，V531；第十二批操作员裁决 2026-10-21 第 12 条「关联设备的报修才两道」）**：关联了设备（`equipment_id` 非空）的报修单（含设备告警自动生成的）一律走主管验收＋提单方确认两道，不看所配验收方式；没关联设备的普通报修按后台配置的 `acceptance_by`（种子为主管验收），`POST /policies` 的验收方式只收 `handler`／`supervisor`／`reporter`；整改维持主管验收。两道工单完工进 `pending_acceptance`；主管／物业验收（`verified_at`/`verifier_id`）与提单方确认（`reporter_confirmed_at`/`reporter_confirmed_by`，满意度由提单方评）分别留存、先后不限：主管先验收为 `accepted`（已验收、待提单确认），两项齐全才 `closed` 并回写设备；提单方确认只能一次。`accepted` 计入活动态，未关闭的继续按原处理时限标超时；每次完工开始新一轮验收，旧确认作废。
  - 自动生成的大型维修工单（`source=equipment_alarm`）提单确认承接人 `confirmer_id` 取设备（点位）责任人，提单方仍记为系统；确认时承接人须为本项目在岗员工（有效员工账号且停岗／离职未生效，休息不算不在岗）、不是本次维修人，并由其本人确认（否则 `CONFIRMER_DESIGNATION_REQUIRED` / `CONFIRMER_MISMATCH`）；承接人缺失、不在岗或就是本次维修人时，物业主管经 `POST /{work_order_id}/confirmer` 指定本项目其他在岗员工并留痕（审计记原承接人（设备未登记责任人时无原承接人）、新承接人与原因），其余情形不允许另行指定（`CONFIRMER_DESIGNATION_NOT_ALLOWED`）。提单确认（`/review`）与退回返工（`/rework`）：持 `facility.work_order.manage`，或本人即该自动工单（或下条员工手工建的关联设备报修单）的提单确认承接人（凭承接身份，不需另持 manage）；两者都不是的 403（提单确认被拒记 `facility.work_order_review_failed`）。退回返工、指定确认人按幂等键防重，同键重放返回第一次的结果。主管验收、提单确认、退回返工、指定确认人以及开始、完成、挂起、恢复、转派读工单时都锁行，同时操作串行、后提交的一方按最新处理人与状态校验，不以旧数据覆盖转派等改动。
  - 员工手工建的关联设备报修单（第十二批操作员裁决 2026-10-21 第 15 条「提单员工本人（推荐）」：「和告警单一样，提单员工就是承接人，在手机「我的工单」里确认或退回；提单人就是本次维修人时，由物业主管指定他人并留痕」）：后台建单（`POST /api/v1/facility/work-orders`）为关联设备的报修、提单方类型为员工（`reporter_type=staff`）的，提单员工＝在后台点「新建工单」的当前登录员工（服务端取当前登录账号记为 `reporter_id`，不取请求体里的 `reporter_id`；后台建单表单本无提单人输入），建单即记为提单确认承接人 `confirmer_id`；承接人在岗按工单项目判，建单未带项目的同告警单取设备台账的项目。此类单与自动工单同一套承接规则：提单确认只许承接人本人做（持 manage 的旁人 `CONFIRMER_MISMATCH`），主管验收照旧；承接人不在岗或就是本次维修人（派单或转派给提单人本人）时须由物业主管经 `/confirmer` 指定本项目其他在岗员工并留痕（`CONFIRMER_DESIGNATION_REQUIRED`，审计原因 `is_repairer`／`not_on_duty`／`missing`）；进承接人手机「我的工单」的待我提单确认。实现：`FacilityWorkOrderService.create`／`createInternal`／`confirmerBound`／`review`／`rework`／`designateConfirmer`。
  - 员工自有手机「我的工单」（第十二批操作员裁决 2026-10-21 第 13 条）：`GET /api/v1/facility/work-orders/assigned-to-me`（`facility.work_order.view_assigned`）给出派给本人的全部工单、不设条数上限（第十八批 EP 段第 480 条 480-R1），一并列出「待我提单确认」的单（本人是提单确认承接人、关联设备的报修、提单确认未做、待验收或已验收）；点选后带「确认」「退回返工」两个按钮，分别调 `/review`（提单确认）与 `/rework`（须填不通过原因），承接人凭承接身份即可操作，做完即不再列出。
  - 外包维保工单页（ADM-VND-001；第十八批 EP 段第 664 条 664-R3，V970；操作员 2026-12-01「允许外包账户看、处理派给自己的商户工单」；PGM:681）：物业工单之外另有「派给我的商户工单」区块，列派给本人的商户服务工单（`GET /api/v1/merchant-service/work-orders/assigned-to-me`），可看明细，选处理后状态（处理中、待商户确认、已处理待关闭）并填处理说明提交（`POST /api/v1/merchant-service/work-orders/{id}/actions`）；用料、费用承担方、关单、取消仍由平台员工办。物业工单区块凭 `facility.work_order.view_assigned`、商户工单区块凭 `merchant.service_work_order.process_assigned` 各自显示，持任一码即可进页。后一个码只进外包维保权限模板 `tpl_outsourced_facility`，不直挂外包角色；派单与处理口径见 `merchant-portal-zone-prd-v0.1.md` §4。
  - 验收不通过（第十二批操作员裁决 2026-10-21 第 2 条「退回原维修人返工」）：待验收或已验收时经 `POST /{work_order_id}/rework` 填不通过原因，工单回 `processing` 由原维修人继续修，另一方已做的确认作废，修好后两方重新确认；处理时限不重算、超时照常升级。裁决所称换人用「转派」（见下条）。第十二批操作员裁决 2026-10-21 第 16 条「只许承接人本人（推荐）」：设备告警自动工单与员工手工建的关联设备报修单主管已验收（`accepted`）后只剩提单确认这一道，退回返工也只许承接人本人（同提单确认的承接人校验：旁人 403 `CONFIRMER_MISMATCH`，承接人不在岗或就是本次维修人 409 `CONFIRMER_DESIGNATION_REQUIRED`），被拒记 `facility.work_order_rework_failed`；待验收时主管验收不通过的退回照旧。实现：`FacilityWorkOrderService.rework`。
  - 转派（第十二批操作员裁决 2026-10-21 第 9 条「补转派」）：已派单或处理中时，物业主管（持 `facility.work_order.manage`）经 `POST /{work_order_id}/reassign` 填新处理人与原因（原因必填）改派他人；只换处理人，状态、响应／处理时限、派单时间与超时标记都不动（时限不重算、超时照常升级）；按幂等键防重，成功留痕原处理人、新处理人和原因（`facility.work_order_reassigned`），被拒记 `facility.work_order_reassign_failed`；不能改派给原处理人。后台工单行在已派单／处理中显示「转派」，新处理人填在处理人 id、原因填在转派原因。依据：BSM「派单、转派、升级、关闭都要留痕」。
  - 后台工作台：验收方下拉为处理人／主管／报告人（报修默认主管）；工单行按状态显示验收，关联设备的报修另显示提单确认、退回返工，设备告警自动工单与员工手工建的关联设备报修单另显示指定确认人；设备告警自动工单与员工手工建的关联设备报修单的「提单确认」只给承接人本人且其不是本次维修人时显示，持 manage 的旁人与身兼本次维修人的承接人不显示（后端对其分别 403 `CONFIRMER_MISMATCH`、409 `CONFIRMER_DESIGNATION_REQUIRED`，后者由物业主管指定确认人；BSM L1385、裁决第 15 条）；这两类单已验收后的「退回返工」同样只给不是本次维修人的承接人本人显示，待验收时照常显示（裁决第 16 条）；明细列主管验收人／时间、提单确认承接人、提单确认人／时间。
  - 依据：BSM「复杂类（大型设备报修）需主管/物业验收，并且一律须提单方确认才能关闭」；ENUM「复杂类（大型设备报修等）须主管验收＋提单方确认双闸」；DEC-R3B-2026-08-04-25、DEC-R6-13；决策台账 2026-10-17 第 12 项 Q17；第十二批操作员裁决 2026-10-21 第 2、12、13、15、16 条。
- 创建工单时根据策略写 `response_due_at`、`handle_due_at`。超时自动升级通知主管（第 77 条 77-R1，V576＋定时作业 `FacilityWorkOrderEscalationJob`，prod 开启、默认每分钟一轮）：响应超时（待派单、已派单且未开始处理、已过响应时限；设备告警来源的接警响应按告警条另行升级，不进本作业）与处理超时（待派单至已验收六个在办态、已过处理时限，含维修与验收未完成）各升级一次——置 `overtime=true`，按条件写 `response_escalated_at`／`handle_escalated_at` 防重（只作防重，不对外返回），给可触及该单项目的物业主管（在用、不带商户归属、不是外包账号、有员工档案、有效持 `facility.work_order.manage`）各发一条员工系统通知（标题「工单超时：工单编号」，正文含标题、类型、优先级、超过的时限（北京时间）、处理超时另含当前状态与处理人），逐单留痕 `facility.work_order_escalated`（kind＝response｜handle、项目、通知人数）。不改优先级、不自动转派、不周期性重复催办、不发短信语音；挂起期间不在在办态内、不升级，恢复后已过时限照常升级；借用逾期工单（`lending_overdue`）走同一作业。后台「标记逾期」（`mark-overdue`）对可触及项目内已到期的单走同一升级（同类不重复），另记汇总留痕 `facility.work_order_overdue_marked`，返回本次升级的工单数；超时清单（`GET /overdue`）列出在办且已过处理时限、或（设备告警来源除外）未开始处理且已过响应时限的单，已升级的仍列出。实现：`FacilityWorkOrderService.escalateOverdue`／`markOverdue`，`JdbcFacilityWorkOrderRepository.listResponseEscalationDue`／`listHandleEscalationDue`／`markEscalated`／`listOverdue`。
- 设施工单的 `source` 当前仍允许 `merchant_self`；但现行业务裁决是商户服务工单由 V022 独立表承接，设施工单与商户服务工单彻底分表、各自状态链。故 `merchant_self` 在 V166 的当前允许值是待对齐缺口，不把它作为同表承接的业务口径；整改与巡检仍由平台、设备告警或巡检异常发起。
- 主流程：`pending_assign` → `assigned` → `processing`。完成时关联了设备的报修单一律进 `pending_acceptance`（两道：主管先验收为 `accepted`，两项齐全才关闭）；其余按 `acceptance_by` 分流：`handler` 直接 `closed`，`supervisor` 进 `pending_acceptance`，`reporter` 进 `pending_review`。
- 单闸下 `accept` / `review` 可记录 `satisfaction` 1-5，关闭时写 `verified_at`、`verifier_id`；两道（关联设备的报修）下主管验收（`accept`）写 `verified_at`／`verifier_id`、不评满意度，提单确认（`review`）写 `reporter_confirmed_at`／`reporter_confirmed_by` 并由提单方评满意度。关闭时对关联 `equipment_id` 的设备回写 `normal`。
- 支持 `suspend` / `resume`；只有活动态可挂起。恢复时有处理人的回 `processing`；待派单时挂起、没有处理人的回 `pending_assign`，派单仍只走 `assign`（设备告警自动工单仍须接警单明确接手才能派单）。
- 事件解耦：设备 `alarm/fault` 自动转 `repair`（优先级取上报优先级，项目与位置取设备台账）并落接警单；巡检异常 `to_work_order` 自动转 `rectification/normal` 并把 `work_order_id` 回写巡检任务。

**工单用料与费用承担方（2026-08-04 对齐 BSM「派单到具体人员或班组」条）**
- 工单**用料必须从指定库房出库**，并**按当前平均进货价计成本**（平均进货价口径：每次新进货后把新到的货与原有库存合并算出新的平均单价，出库即按该均价计成本）。
- 工单上**必须标明费用承担方**：**公区设施与楼宇主体设备**的用料**由物业承担**；**商户自有设施、以及因商户责任导致损坏**的用料**由该商户承担，并自动生成一笔应收进入其费用账单**。
- **承担方有争议的，工单挂起转上级判定**（复用既有 `suspend`/`resume`），**判定结果与依据留痕后才能结案**。
- **实现现状（2026-11-01 第十八批 M 段第 117 条 117-R1～R3、117-R5，V587）**：设施工单处理中登记一次用料即从所选本项目平台库房的库位出库一次（`POST /api/v1/facility/work-orders/{work_order_id}/materials`；出库流水 `business_type=facility_work_order`、`business_id`＝工单；成本取出库流水的移动加权均价，不另设领料审批）；按工单标一个费用承担方（`POST …/cost-bearer`：`property` 物业承担、`merchant` 商户承担＋商户；表 `work_order_cost_bearers`，设施工单与商户服务工单共用）；用了库房物料而未标承担方的不能完工（409 `WORK_ORDER_MATERIAL_BEARER_REQUIRED`）；商户承担的工单关闭时按用料合计生成一笔应收（`source_type=work_order_material`，归工单项目，到期日＝落账当日营业日）进商户综合账单「工单用料费（商户承担）」，业务提交后短信通知商户（`merchant_amount.work_order_material`，写明金额、原因与异议截止日期，不可关闭）；物业承担不另出台账（成本已在出库流水上）。承担方有争议的（`POST …/bearer-dispute`，须已标承担方、原因必填）工单置已挂起并进统一审批（策略 `work_order_bearer_dispute`，两类工单共用，一级上级，可指定最终审批人）；上级在审批链判定，审批意见必填即判定依据，批准按主张改定承担方、驳回维持原承担方，判定人、时间与依据记入 `work_order_bearer_disputes`（两类工单共用）；判定前不能恢复、不能改承担方（409 `WORK_ORDER_BEARER_DISPUTE_PENDING`），判定后工单仍为已挂起，由物业人员恢复后照常完工结案。`GET …/materials` 返回用料明细与合计、承担方、争议记录及库存与经营商户下拉。楼宇运营工作台工单行「用料」面板（117-R3）：用料明细与合计、领用出库（处理中）、标明费用承担方、承担方争议与争议记录。商户专区报的单（商户服务工单，117-R5；BSM:1372 算进统一工单）同样登记用料（已派单、处理中、待商户确认）、标明承担方（商户承担即提单商户）、用了物料须先标承担方才能转已处理待关闭或关闭、商户承担的关闭时生成一笔应收（`GET/POST /api/v1/merchant-service/work-orders/{id}/materials`、`POST …/cost-bearer`、`POST …/bearer-dispute`，只给平台员工，后台商户服务工单页「用料」）；承担方争议按第十八批裁决 29「不加状态，停在原状态」：单子停在原状态转上级判定（与设施工单同一审批策略与判定回写），判定前不能转已处理待关闭、不能关闭（员工关单与商户确认）、不能改承担方，判定结果与依据留痕后照常往下走。

**客诉闭环机制（2026-08-04 对齐 BSM「运营细则（已确认）」条）**
- **工单由客户关怀部负责处理**；**响应时限与处理时限对商户公开**（即 `facility_work_order_policy` 的「类型 × 优先级」时限对商户侧可见）。
- **投诉类一律须提单方确认才能关闭**；提单方在后台配置的时限内未确认的**视为默认关闭**（业务参数，按工单类型可配），但**单独统计为「未确认关闭」**，不与正常确认关闭混计。
- **所有客诉必须有跟进、有记录、有结果，直至形成闭环**；**客诉须经客户关怀部确认后方可视为形成闭环**，未经其确认的一律不算闭环。
- **系统每周自动生成客诉周报**，列明当周客诉的**笔数、类型、处理进度与闭环情况**——**店内的报送该店主理人与店长，各公司的报送该公司最高负责人与平台最高负责人**。
- **升级铁律**：**一个月内，同一类投诉由三个不同的人分别提出的，立即上升到项目负责人、娱乐平台负责人与公司最高负责人**；**是否属于同一类由客户关怀部认定**（人工认定，系统只负责识别候选与推送）。
- **当前实现缺口**：无——客户关怀确认闭环、客诉周报、客户关怀部认定同类与“三个不同的人”升级推送已由第十八批 M 段第 111 条、第 118 条落（见下方 2026-11-01 实现现状）；系统自动识别同类候选不做（HTML 只写「是否属于同一类由客户关怀部认定」）。
- **实现现状（2026-10-22 第十三批 ROOT-03 B 段 B-account，V540）**：工单来源闭集加 `customer`（客人在官方 App、小程序提交，客人即提单方，只经客人端建单，后台新建不收此来源）；客人投诉附件（照片、视频、语音）为真实文件，后台按工单查看权限受控查看。客人投诉转为关闭时须记录客人反馈（`customer_feedback`，缺则 409 `COMPLAINT_CUSTOMER_FEEDBACK_REQUIRED`），不要求客人在端上确认（台账「两类投诉稿」已批准：BSM「客户关怀部记录问题解决方案及客人反馈后可以关闭」，取代上条「投诉类一律须提单方确认才能关闭」对消费客人投诉的适用）；满意度由客人本人在客人端评（BSM「满意度在回访/验收时由提单方评分」），员工回访、验收不改写。后台工作台关闭弹窗对客人投诉加「客人反馈」必填框、明细可查看客人附件。客诉周报与三人升级仍为缺口（§6 M）。
- **实现现状（2026-10-28 第十八批第 18 条，V564）**：工单来源闭集加 `lending_overdue`——跨主体借用超过约定归还时间仍未归还的，定时作业逐单生成一张「其他×普通」物业工单（待派单，由客户关怀部派单处理；记借出方与其项目，时限按策略矩阵），同单只建一次，并给借出方持「门店主管」码的员工发系统通知；全部归还或实物处置完成后系统自动关闭（审计 `facility.work_order_closed_by_system`）；超时与其他工单同走超时清单与标记（BSM「按与其他工单相同的超时升级路径继续催办」），后台人工建单不收此来源。超时自动升级通知主管与其他物业工单走同一超时升级作业（第 77 条 77-R1，`FacilityWorkOrderEscalationJob`），超时通知可触及该单项目的物业主管。
- **实现现状（2026-11-01 第十八批 M 段第 111 条 111-R3，V586）**：客诉须经客户关怀部确认方算闭环——关单本身不算闭环；物业工单链（客人投诉与员工新建的投诉）与商户服务工单链（商户投诉）共用客诉跟进表 `complaint_followups`（每张投诉单至多一行），客户关怀部对已关闭的投诉单独确认闭环、记确认人与时间（`GET /api/v1/complaint-followups/{chain}/{work_order_id}`、`POST …/loop-confirm`；链闸同该链员工关单：物业链持 `facility.work_order.manage`、商户链持 `merchant.service_work_order.close`，越范围 403 `CROSS_PROJECT_FORBIDDEN`；未关闭 409 `INVALID_STATE`、已确认 409 `LOOP_ALREADY_CONFIRMED`、不是投诉 409 `NOT_A_COMPLAINT`），后台楼宇运营工作台与商户服务工单页的投诉行有「客诉跟进」弹窗；两条链现有关单规则不改。
- **实现现状（2026-11-01 第十八批 M 段第 111 条 111-R4、第 118 条 118-R1，V586）**：客诉周报——定时作业 `ComplaintWeeklyReportJob`（prod 开启，北京时间每周一 08:00）按建单时间取上周一 00:00 至本周一 00:00 提出的客诉（物业工单链的投诉记「消费客人投诉」，商户服务工单链的投诉记「商户投诉」，已批准删除的商户工单不计），列笔数、类型、处理进度（按状态分列）与闭环情况（经客户关怀部确认的才算闭环）；收件人按新权限码「接收客诉周报」（`complaint.weekly_report.receive`，运营授给主理人、店长与公司最高负责人、平台最高负责人）取：商户账号收本店的（第十八批裁决 28：标了本店的客人投诉，加上本店在商户专区提的投诉），平台员工收该码可触及项目的；每人每周一条员工系统通知（编号按周与员工档案固定，重跑只覆盖不重发），没有客诉的照发「本周无客诉」，审计 `complaint.weekly_report_sent`。涉及门店（第十八批裁决 28「客人投诉时自己选涉及的门店（选填），客户关怀部可以更正」）：客人在 App、小程序投诉时可选该综合体的在营商户（`GET /api/v1/customer/complaints/store-options`，提交带 `store_merchant_id`，不在选项内的 400），记进客诉跟进 `complaint_followups.store_merchant_id`；客户关怀部在「客诉跟进」弹窗更正或清除（物业工单链；商户投诉的门店就是提单商户）。同类投诉上升——客户关怀部在「客诉跟进」弹窗认定投诉类别（`PUT /api/v1/complaint-followups/{chain}/{work_order_id}`，1～64 字，记认定人与时间，可改认定；审计 `complaint.classified`）；类别有变化时按提出时间取同类、前后一个月内的客诉（两条链），本单提出人（客人投诉即客人、员工代录即录入员工、商户投诉即提单账号）在其中别的单里没出现过、且存在一段含本单、首尾不超过一个月、不同提出人不少于三人的集合，即给持「接收同类投诉上升通知」（`complaint.escalation.receive`，运营授给项目负责人、娱乐平台负责人与公司最高负责人）、可触及涉及项目的平台员工各发一条员工系统通知，审计 `complaint.same_class_escalated`；同一提出人再投诉同类不重复上升，第四位起每新增一人再上升一次。不做系统自动识别同类候选（HTML 只写「是否属于同一类由客户关怀部认定」），不预置类别字典，不建上升记录表。

**关键端点（实际 Controller）**
- `GET /api/v1/facility/work-orders`
- `GET /api/v1/facility/work-orders/overdue`
- `GET /api/v1/facility/work-orders/assigned-to-me`（员工自有手机「我的工单」，`facility.work_order.view_assigned`；含待我提单确认的单，不设条数上限）
- `GET /api/v1/facility/work-orders/{work_order_id}`
- `POST /api/v1/facility/work-orders`
- `POST /api/v1/facility/work-orders/{work_order_id}/assign`（设备告警自动工单须接警单已明确接手）
- `POST /api/v1/facility/work-orders/{work_order_id}/reassign`（已派单或处理中转派，`facility.work_order.manage`）
- `POST /api/v1/facility/work-orders/{work_order_id}/start`
- `POST /api/v1/facility/work-orders/{work_order_id}/complete`
- `POST /api/v1/facility/work-orders/{work_order_id}/accept`
- `POST /api/v1/facility/work-orders/{work_order_id}/review`（单闸回访；双闸下为提单方确认）
- `POST /api/v1/facility/work-orders/{work_order_id}/rework`（验收或提单确认不通过退回返工，`facility.work_order.manage`，或本人即设备告警自动工单、员工手工建的关联设备报修单的提单确认承接人；这两类单已验收后只许承接人本人，第十二批操作员裁决第 16 条）
- `POST /api/v1/facility/work-orders/{work_order_id}/confirmer`（指定提单确认人，`facility.work_order.manage`）
- `POST /api/v1/facility/work-orders/{work_order_id}/suspend`
- `POST /api/v1/facility/work-orders/{work_order_id}/resume`
- `POST /api/v1/facility/work-orders/mark-overdue`
- `POST /api/v1/facility/work-orders/policies`
- `POST /api/v1/facility/alarms/policies`（告警响应时限一格，`facility.alarm.manage`）
- `GET /api/v1/facility/alarms`（接警记录带逐次联系与接手明细，`facility.alarm.manage`）
- `GET /api/v1/facility/alarms/mine`（我的接警，`facility.alarm.take_over`）
- `POST /api/v1/facility/alarms/{alarm_id}/take-over`（明确接手，`facility.alarm.take_over`）
- `GET /api/v1/facility/alarm-duties`、`POST /api/v1/facility/alarm-duties`、`POST /api/v1/facility/alarm-duties/{duty_id}/cancel`（接警值守安排，`facility.alarm.manage`）
- `POST /api/v1/facility/alarms/{alarm_id}/disposition`（处置要求记录，`facility.alarm.take_over`）
- `GET /api/v1/facility/fault-rules`（平台侧 `facility.alarm.manage`；维保单位 `facility.fault_rule.confirm`，只看本项目）、`POST /api/v1/facility/fault-rules`、`POST /api/v1/facility/fault-rules/{rule_id}/retire`（`facility.alarm.manage`）、`POST /api/v1/facility/fault-rules/{rule_id}/confirm`（`facility.fault_rule.confirm`）

**迁移 / 表 / 权限**
- 迁移：`V166__facility_work_orders.sql`；双闸 `V531__facility_work_order_dual_confirmation.sql`（`facility_work_orders` 加 `confirmer_id`、`reporter_confirmed_at`、`reporter_confirmed_by`；验收策略不改）
- 表：`facility_work_order_policy`、`facility_work_orders`
- **商户服务工单表（分表，2026-08-04 第三轮用户裁决 UD-06 / DEC-R6-26）**：`merchant_service_work_orders` / `merchant_service_work_order_actions`（V022）是**商户服务工单的主写表**，与设施工单彻底分表、各自状态链；商户专区「我的工单」ADM-MER-004 继续走 `/api/v1/merchant-service/work-orders`（`MerchantServiceController` → V022），**不向 `/api/v1/facility/work-orders` 收敛**。V022 的 7 值 CHECK 已存在；七态均可达，`MerchantServiceService` 已实现创建、派单、处理、待商户确认、已处理待关闭、关闭和逾期打标/动作留痕；`cancelled` 的取消入口由第十八批 M 段第 111 条 111-R2 补上（第十八批裁决 27：派单前商户自己取消，派单后重复提或误提的由客户关怀部填原因取消；V586）。仍待对齐 V166 现仍接受 `merchant_self`、其历史迁移注释还称 V022 停止写入、设施/商户工单看板分行对照及商户工单不显示首次响应指标。本轮只改 PRD 口径，**不改 CSV、不改代码、不改迁移**。
- **商户服务工单关闭类入口的重复提交与两端同时办（实现现状，第十八批 BI 段第 261 条 261-B17-R1）**：员工关单、商户确认已解决、商户取消、员工取消、处理人标已处理即关闭，同一请求编号重复提交返回第一次的结果并提示已完成、不多记动作；换新的请求编号再办已关闭或已取消的单照旧 409 `WORK_ORDER_CLOSED`。派单、处理、关单、商户确认、取消都先锁工单行再判状态，两端同时办时后到的一笔读到先到者提交后的状态、按原状态规则被拒，不覆盖先到者的结果（如员工关单与商户确认同时发生只认先到的一笔）。依据 PGM:528「⑤同一笔操作重复提交不重复生效（重复点击、网络重发、渠道重复回调都只算一次）」、PGM:303「同一次操作重复提交时，返回第一次的结果并提示已完成。」；PGM:303「两个操作同时发生冲突时，一律以“先处理成功”的那个为准」；BSM:1385。
- **设施工单写入口的重复提交与同时派单（实现现状，第十八批 BJ 段第 261 条 261-B18-R1）**：新建、派单、开始、完成、主管验收、提单确认、挂起、恢复，同一请求编号重复提交返回第一次的结果并提示已完成，不多建工单、不多记留痕；换新的请求编号再办照旧按状态规则判（如验收后再验收 400 `INVALID_STATE`）。派单与转派、开始、完成一样先锁工单行再判状态：两名主管同时派单只认先到的一笔，后到的读到已派单被拒，不覆盖先到者的处理人。范围校验在此之前判。依据 PGM:528「⑤同一笔操作重复提交不重复生效（重复点击、网络重发、渠道重复回调都只算一次）」、PGM:303「同一次操作重复提交时，返回第一次的结果并提示已完成。」；PGM:303「两个操作同时发生冲突时，一律以“先处理成功”的那个为准」。
- 权限：`facility.work_order.manage`（`domain=platform`、`risk_level=medium`、`requires_approval=false`）
- 接警（V529 `V529__facility_alarm_takeover.sql`）：表 `facility_alarm_response_policies`、`facility_alarms`、`facility_alarm_duty_assignments`、`facility_alarm_contact_attempts`、`facility_alarm_takeovers`；权限 `facility.alarm.manage`、`facility.alarm.take_over`（`domain=facility`、`risk_level=medium`，授予现持 `facility.work_order.manage` 的角色与权限模板）
- 故障处置规则（V530 `V530__facility_alarm_fault_rules.sql`）：表 `facility_fault_handling_rules`，`facility_alarms` 加 `applied_rule_id`、`disposition_note`、`disposition_by`、`disposition_at`；权限 `facility.fault_rule.confirm`（`domain=facility`、`risk_level=medium`，授予现持 `facility.work_order.manage` 的角色与权限模板，另进外包维保权限模板 `tpl_outsourced_facility`（本项目范围，按 V181 限时授权范式））

## 4. 楼宇巡检（V167）
**业务规则**
- 巡检模板记录类型、周期、异常模式、检查清单、范围说明；`cycle_days` 为正数才参与自动排程。
- 三种排程方式：`template` 需要 `template_id`；`manual` 手动创建任务；`route` 必须提供 `route_points`。
- 定时排程由 `FacilityInspectionScheduleJob` 承担，开关为 `facility.inspection.scheduled.enabled=true`，默认固定延迟 `${facility.inspection.scheduled.fixed-delay-ms:300000}`。
- 现场留痕落 `facility_inspection_records`：照片 `photos`、二维码 `qr_code`、GPS `gps_lat/gps_lng`、检查清单结果 `checklist_result`、备注、异常说明、巡检人（取提交账号，请求体不收巡检人；第十八批 AP 段第 229 条 229-R8）、记录时间。
- 正常记录：任务从 `in_progress` 写 `normal` 后立即 `closed`。
- 异常记录必须填 `abnormal_note`。模板 `abnormal_mode=light`（「轻记录/重转整改工单」分级，不挂模板的任务同此）时，提交异常记录与上报异常须带 `abnormal_level`（`light` 轻记录、`heavy` 重转整改工单，由发现异常的巡检人提交时选），缺或非法 400 `VALIDATION_FAILED`，记录不落、任务状态不变；`light` 写 `abnormal` 后停在发现异常、不建工单，由主管确认 `supervisor-confirm` → `closed`（第十八批 CV 段第 427 条 427-R1，第十八批裁决 86「只有异常要确认」），或由主管转整改工单 `convert-to-work-order` → `rectifying`（`convertFacilityInspectionToWorkOrder`，第十八批裁决 97①：做法同巡检人选重，自动建整改工单，提单方记原巡检人、说明取该轻记录的异常说明，之后照旧复检、主管确认关闭；其他状态 400 `INVALID_STATE`）；`heavy` 与 `to_work_order`（全部转整改工单，不读 `abnormal_level`）同走 `abnormal` → `rectifying`，发布 `FacilityInspectionAbnormalEvent` 自动生成整改工单（外包巡检账号对派给本人的任务提交异常记录或上报异常同样自动生成，提单方记该账号；第十八批 BS 段第 379 条），整改完成后 `recheck` → `rechecked`，主管确认 `supervisor-confirm` → `closed`。后台「楼宇运营工作台」巡检记录区与「外包巡检任务」页在分级模式下由巡检人选「轻记录」或「重转整改工单」，未选不提交（第十八批 CG 段第 410 条，PGM:846）。主管确认（`confirmFacilityInspectionSupervisor`）只收已复检（`rechecked`）与停在发现异常（`abnormal`）的任务，其余状态 400 `INVALID_STATE`；后台「楼宇运营工作台」巡检任务表对这两种任务行都出「主管确认」（第十八批 CV 段第 427 条，PGM:844「楼宇巡检与游乐设备安全巡检分开管理，但都要主管确认闭环。」），停在发现异常的任务行另出「转整改工单」。轻记录停在发现异常、整改后已复检的，都由 `FacilityInspectionConfirmTodoJob` 列进本项目物业主管（持 `facility.work_order.manage`、范围覆盖该项目）的待办并发员工系统通知（待办表 `facility_inspection_confirm_todos`，V830，V965 起发现异常与已复检各记一行；期限前者从巡检人提交时刻、后者从复检时刻起算；列入与提醒不发给本任务的巡检人、整改人、复检人；开关 `facility.inspection-confirm-todo.scheduled.enabled=true`，默认每分钟一轮）；超审批时限 `facility.inspection.supervisor_confirm`（「楼宇巡检主管确认」，不涉钱出厂 3 个工作日，在主管复核与违规阻断页审批时限区块可改）仍未确认的先提醒物业主管，再超同样时限通知其直接上级（直接上级本人是本任务经手人的，再往上一级，比照审批链跳过申请人推出），只升级一次，之后保持待办、不自动关闭；主管确认与转整改工单由三种人办：持 `facility.inspection.manage` 的、持 `facility.work_order.manage` 的（两项权限逐个判，该权限的项目范围要覆盖本任务，单次授权只扣一次），以及待办已升级给本人的直接上级，后者不持楼宇巡检权限、不核项目范围也能办（第十八批 EM 段第 473 条 473-R2；第十八批裁决 97②，PGM:529「……系统自动提醒并升级到该节点的上一级」）。本任务的巡检人不能自己主管确认（操作员 2026-12-01 判-5），整改人（所挂整改工单的处理人）、复检人比照游乐安全巡检同样不能，被升级的直接上级是经手人的也一样，报 409 `SINGLE_HAND_CLOSE_FORBIDDEN`；最高权限本人除外，平台管理员没有例外；转整改工单不是最后确认，巡检人可以转自己的轻记录（473-R1；复检人记在任务的 `rechecked_by`，V965）。后台「楼宇巡检待确认」页（ADM-FAC-004，`/admin/facility/inspection-confirm`，接口 `listFacilityInspectionConfirmTodos`）平台内部账号登录即可进，只列当前账号能办的任务，本人经手的「主管确认」置灰并写原因，三段通知都指向这一页；「楼宇运营工作台」的巡检按钮被拒时显示中文原因（473-R3）。发现异常与转整改中（含 `heavy`、`to_work_order`）都记完成时刻＝巡检人提交时刻，外包这份算做完、外包巡检任务页不再算「待记录」；主管确认关闭照旧把完成时刻写成确认时刻（第十八批裁决 97③）。
- 巡检闭环与游乐安全巡检分离；本域只覆盖楼宇安防/消防/设施设备/环境卫生。

**关键端点（实际 Controller）**
- `GET /api/v1/facility/inspections/templates`
- `POST /api/v1/facility/inspections/templates`
- `GET /api/v1/facility/inspections/tasks`
- `GET /api/v1/facility/inspections/tasks/{task_id}`
- `POST /api/v1/facility/inspections/tasks`
- `POST /api/v1/facility/inspections/tasks/{task_id}/start`
- `POST /api/v1/facility/inspections/tasks/{task_id}/records`
- `GET /api/v1/facility/inspections/tasks/{task_id}/records`
- `POST /api/v1/facility/inspections/tasks/{task_id}/recheck`
- `POST /api/v1/facility/inspections/tasks/{task_id}/supervisor-confirm`
- `POST /api/v1/facility/inspections/tasks/{task_id}/convert-to-work-order`
- `GET /api/v1/facility/inspections/confirm-todos`

**迁移 / 表 / 权限**
- 迁移：`V167__facility_inspection.sql`
- 表：`facility_inspection_templates`、`facility_inspection_tasks`、`facility_inspection_records`
- 权限：`facility.inspection.manage`（`domain=platform`、`risk_level=medium`、`requires_approval=false`）
- **巡检写入口的重复提交（实现现状，第十八批 BJ 段第 261 条 261-B18-R2）**：新建模板、新建任务、开始、提交记录、上报异常、复检、主管确认，同一请求编号重复提交返回第一次的结果并提示已完成——不多插一条巡检记录、不重复建整改工单、不多建模板与任务。范围校验在此之前判（新建模板、新建任务的入参校验也在此之前）。依据 PGM:528「⑤同一笔操作重复提交不重复生效（重复点击、网络重发、渠道重复回调都只算一次）」、PGM:303「同一次操作重复提交时，返回第一次的结果并提示已完成。」

## 5. 能耗抄表与实际费用（HP-E01／E02／E03）

**计量与换表**
- 表计保留电、水、燃气、冷热量四类和公区、商户、设备回路三类归集。远程读表为主，真实设备接入仍须单独完成，员工抄表入口不能自行声明为远程；人工补充必须说明原因并上传绑定本表计的真实表底照片。人工抄表人、第二核表人、审核人均取当前登录的真实人员，不能代填他人身份。
- 表计启用先登记实际初值、时点、说明及照片；缺初值不得默认零。原始读数照录并保持异常、原起点及原用量为空，待第二人核实和主管确认。既有原读数不回填或覆盖。
- 换表关联旧表终值、新表初值、实际交接时点、原计费对象、凭据和旧段读数；旧表停用，新表按自己的初值计量。总表更换时保留分表交接事实与生效时间，历史总分表查询按当时绑定关系计算。不得跨表相减或恢复旧表继续计量。
- 永久停用登记真实终值、实际停用时点与照片，沿原读数链审核和处理异常，不强制创建替代表。已投入计量的表不能靠普通启用开关停用；原停用期仍核实全部计量及实际费用，后续期间停止催抄，永久停用表不得重新启用。未启用且没有读数的表仍可维护启用开关。
- 已审核的前段终值作为下段起点；上一段待核时不能录入下一段。异常阈值先取本综合体最新已批准的那一份，没有批准过或那一份没带阈值的按系统自带的 50%（第十八批 FY 段第 1091 条 1091-R11）；没有配置单价或计量起点时不得猜默认值。表计维度允许同月多个真实计量区间。

**异常核实**
- 原四种异常原因不变；未知起点以异常状态及缺失原起点表示。正常读数由具备权限的人员审核，不另加必须第二人的条件；普通审核不能放行异常。第二人实际复抄或到场核表，提交核实终值、必要时的缺失起点、原因及真实照片，再沿现有主管复核链确认。
- 异常确认主管须为本项目在岗且持有异常确认岗位权限；原抄表人和本次核表人不能审批自身事实，审批时再次核验当前项目权限。原件、核实记录、驳回历史、审批单和附件均可查。
- 核实期限按项目审批，页面预填7天，上下限及真实能耗主管必须填齐。到期未核系统建立指向该主管的超期待办；主管在能源页发现待办并指派原抄表人之外的在岗复抄人。超期、缺配置或已经指派均不解除出账阻断。
- **异常阈值（第十八批 FY 段第 1091 条 1091-R11，2026-12-23，迁移 V995；PGM:834「异常阈值后台按表计类型分别配置」；BSM:521）**：和核实期限同一份、同一道审批。电表、水表、燃气表、冷热量表四类都要填突增、突降百分比和一对上下限，缺了或越界不能提交（409 `ENERGY_CONFIRMATION_REQUIRED`）。批准后只管本综合体；以前批准的那几份没有阈值，由上线流程提示补填。
- 同项目同商户当期任何未审核读数、应抄表缺记录或独表实际账单未齐，均阻止整期能源应收，不能只结正常的部分。漏抄的月份，这只表后面的月份已经抄过的不算缺记录，用量计在后一次读数（第十八批 GW 段第 1263 条）。看板的用量汇总仅纳入已审核的有效用量，异常列表包括缺初值记录。

**收费与往来**
- 公区及电损、水损只用于成本分析，相关费用包含在已批准的物业费中，不单独创建公摊、水电损或改名服务费应收。
- 商户独表仅按有效期覆盖该月、约定独表实费代收的合同代收实际费用。合同之后到期、变更或终止的，末月账单照常登记和出账，其中已终止的只登记到退租日所在月；结算不再复核合同状态，一份失效合同不挡住同批其他合同出账（第十八批 FL 段第 861 条；ENUM:252「退租对应期间的全部相关单据收齐并核对完成后，才允许退租结算最后审批通过」）。合同写入仅接受 `none` 与 `by_contract`，其中后者表示独表实费代收，不再读取固定 `rent_terms.energyFeeCent`，也不把用量乘默认单价。旧分摊合同不获新的收费授权。
- 获授权人员核对供能账单号、绑定本表计的真实凭据、已审核各段用量、实际费用与供能单位最后付款日，记录后锁定该表该期计量事实；不增加独立的实际费用审批流程。
- 齐单后在同商户同项目账期锁内按合同汇总实际费用。应收 `source_type=energy_fee` 并写入实际项目归属，按本项目财务可见、其他项目不得收款；来源键含商户、合同、账期，重试不重复生成。零费用保留核结记录而不造零元应收。实际单据和费用与应收互相可追溯；供能到期日沿用实际凭据。
- 能源为代收代缴往来，不纳入城市项目公司经营收入。物业费按综合体单价乘计租面积另外出账（第十八批 GT 段第 1206 条起合同里不能写死物业费），不能重收能源公摊。

**入口与存储**
- 既有表计、抄表、普通审核、总分表差额与能源结算端点保留。
- 新增 `POST /api/v1/energy/meters/{meter_id}/opening`、`/replacement`、`/retirement`；`GET /meters/{meter_id}/history` 及 `/attachments/{attachment_id}/file`。
- 新增 `POST /api/v1/energy/readings/{reading_id}/verification`、`/assignment`；`GET /api/v1/energy/escalations`。
- 新增 `GET/POST /api/v1/energy/actual-charges`、`GET/POST /api/v1/energy/projects/{project_id}/review-settings`。
- V480 将合同能源依据约束收敛为 `none` / `by_contract`，不自动改判合同。V478 建立启用、换表、父表交接、原始凭据、核实、实际费用、期限和升级指派记录；V482 仅增加永久停用时点及终段读数关联，凭据与人员沿用原读数证据链；原事实只追加，审核状态与首次账务关联仅按合法转换更新。历史读数缺证据不伪造回填。
- 管理、抄表及主管确认岗位按项目读取；各写入仍使用专用权限。证据上传额外要求附件权限与能源权限同时覆盖本表项目，下载只允许该表及实际换表关联原件。异常确认权限为 `energy.reading.approve`，不得通过自动授予全平台管理员绕过真实岗位。
- 页面为能源工作台：启用与换表、异常核表、独表实际费用、核实期限、计量原件与处置记录；主管确认沿现有主管复核页办理。代码完成不表示各项目初值、账单或配置已由运营人员确认。空间、商户、项目三个下拉各自读取，缺其中一项权限的只在那个下拉旁写明没有权限，表计与读数照常显示（2026-12-25 第十八批 GZ 段第 1309 条 1309-R1）。

## 5A. 施工完工、整改与验收（HP-F04）

- 供应商只可对指派给本人、处于施工中或整改中的报备上传真实文件并提交完工材料；未提供材料不能申请验收。整改重提须包含本轮新增材料，原材料与验收意见保留。
- 每次完工提交、验收通过或要求整改，分别记录操作者、时间、材料、意见及顺序号。验收引用当前所见的完工提交序号；没有待验收提交、引用旧序号或重复处置均拒绝，重复请求返回首次结果，不重复追加历史。
- 物业人员在“进场审批”与“施工验收”入口分别按对应权限及项目范围办理；供应商只能看本人报备。材料下载核对原报备、真实文件与操作者范围，不公开文件路径。
- `facility_site_entry_history` 由 V467 建立，只追加不可回改。报备状态更新与历史追加在同一事务，并锁定报备以避免整改、重新提交和验收互相覆盖。
- 端点沿用 `/api/v1/facility/site-entry-reports/{report_id}` 的提交和验收，新增 `/history`、真实文件 `/attachments` 与 `/attachments/{attachment_id}/file`；验收请求增加必填 `completion_sequence`。页面为 ADM-FAC-002、ADM-FAC-003 及供应商原进场报备页。
- **进场报备新建、提交进场、审核的重复提交（实现现状，第十八批 BJ 段第 261 条 261-B18-R3）**：与上传完工材料、验收一样按请求编号只认一次，同一请求编号重复提交返回第一次的结果并提示已完成，新建不多建一张；外包或物业身份与范围校验在此之前判。契约里新建、提交进场、审核、验收、上传完工材料与巡检上报异常补 409。依据 PGM:528「⑤同一笔操作重复提交不重复生效（重复点击、网络重发、渠道重复回调都只算一次）」、PGM:303「同一次操作重复提交时，返回第一次的结果并提示已完成。」

## 6. 待建一览（M08 现状登记）

> 本表保留各项历史归类；能源 A/D/J/K 的本批实现状态已同步，其他项按原登记；CSV 与业务 HTML 仅限 James V0.06 已批准的 PGM H1–H3 及入口注册表、规则账本、覆盖矩阵机械镜像。

| 编号 | 待建/待对齐项 | 现状 | 需要的动作 | 依据 |
|---|---|---|---|---|
| A | **电损、水损归入物业费** | HP-E01 已停止单列公摊应收 | 物业费按综合体单价乘计租面积另外出账，独表实费与物业费分开；不补造历史事实（见§5） | Q21；现行能源与物业费 HTML 条款 |
| B | **复杂类工单「主管验收 + 提单方确认」双闸** | HP-F02（V531）已实现：关联设备的报修单一律双闸，没关联设备的普通报修按配置验收（第十二批操作员裁决 2026-10-21 第 12 条） | 无（见 §3 实现现状） | BSM「运营细则（已确认）」条 |
| C | **商户服务工单分表独立七态**（2026-08-04 裁决改向：原「收敛到 V166」已撤销） | V022 的 7 值 CHECK 已存在；七态均可达，`cancelled` 的取消入口由第十八批 M 段第 111 条 111-R2 补上（第十八批裁决 27：派单前商户自己取消，派单后重复提或误提的由客户关怀部填原因取消；V586） | 对齐 V166 `merchant_self` 当前仍可写入、V166 历史注释称 V022 停止写入，以及设施/商户看板分行对照与商户单不显示首次响应指标（见 §3） | M08-CX-019/020；ENUM「商户服务工单状态」「工单时效」条 |
| D | **能源代收依据** | 写入、结算及 V480 DB CHECK 已收敛为 none/by_contract；后者仅独表实费 | 不自动改判历史合同，实际费用仍须真实独表与单据（见§5） | UD-07 / DEC-R6-28；HP-E01 |
| E | **工单来源补 `customer`** | `facility_work_orders.source` CHECK 现 4 值、无 `customer` | CHECK 扩 `customer`；客人端投诉直接落工单、客人为提单方、关闭须其确认（见 §1 `source` 行） | 第三轮用户裁决 UD-03 / DEC-R6-14；BSM 物业服务章·主要功能 |
| F | **工单九态分支语义落地** | HP-F02（V531）已实现复杂类双闸，`accepted` 可达（主管已验收、待提单确认） | 无（与本表 B 项同一改造，见 §3） | 第三轮用户裁决 UD-05 / DEC-R6-13；ENUM「物业工单状态」条 |
| G | **设备维保五类及记录承载** | V550 已实现维保完成必选五类、台账记最近维保类型、审计留痕（第十六批第 36 条）；无单独维保记录表，维保与设施工单未关联 | 维保记录/工单关联待建 | GROK-M08-028；ENUM「设备维保类型」条 |
| H | **设施工单超时通知与升级主管** | 第 77 条 77-R1 已实现：定时作业 `FacilityWorkOrderEscalationJob`（V576）对响应超时、处理超时各升级一次，置超时标记、通知可触及该单项目的物业主管并逐单留痕；手动标记逾期走同一升级 | 无（见 §3） | GROK-M08-029；BSM「按响应时限和处理时限统计时效，超时自动升级通知主管」条；待开发清单 2026-10-25 第 77 条 |
| I | **设备到期自动生成维保单** | `FacilityEquipmentService` 仅有 `maintenance-due` 查询与 `maintenance-done` 回写，无到期扫描/自动创建设施工单 | 补到期扫描、按设备生成维保单及幂等/留痕链路 | GROK-M08-030；PGM「设备分电梯扶梯、暖通空调、配电供电、给排水消防四组台账」条 |
| J | **远程抄表与公区归集** | HP-E01/E03 已实现人工原因和真实照片要求；公区不形成应收 | 运营按真实表计和接口接入；无数据不得估抄（见§5） | PGM 能耗条款 |
| K | **异常核表闸门** | HP-E03 已实现第二人、主管确认、原件留痕、期限审批、超期指派及整期暂缓 | 项目启用前补齐真实配置与岗位，未核异常始终不出账（见§5） | BSM 能耗抄表条款 |
| L | **设施工单用料与费用闭环** | 设施工单的用料出库、当前平均进货价计成本、承担方、完工闸、结案应收与短信、承担方争议挂起转上级判定留痕已由第十八批 M 段第 117 条 117-R1～R3 落（V587，见 §3）；商户服务工单同样登记用料、标承担方、结案应收，承担方争议按第十八批裁决 29 停在原状态转上级判定（117-R5） | 无 | M08-CX-025；BSM「派单到具体人员或班组」条 |
| M | **客诉周报与三人升级** | 客户关怀确认闭环由第十八批 M 段第 111 条 111-R3 落；客诉周报（含客人自选、客户关怀部可更正的涉及门店）由 111-R4、客户关怀部认定同类与一个月内三个不同提出人即上升由第 118 条 118-R1 落（V586，见 §3 客诉闭环机制） | 无（系统自动识别同类候选不做） | M08-CX-026；BSM「运营细则（已确认）」条 |

**已裁决清单（原 B 类五项，2026-08-04 第三轮用户裁决逐项定稿）**

1. **客人投诉进入工单域的落点** —— **已裁决（UD-03 / DEC-R6-14）**：`source` **补 `customer`**，客人端投诉直接落工单，客人即提单方、关闭须其确认。CHECK 扩值列入排期（见 §1 `source` 行、本节待建一览 E）。
2. **巡检类型是否含「能耗抄表」** —— **已裁决（UD-04 / DEC-R6-12）**：**四类**（安防、消防、设施设备、环境卫生），**删「能耗抄表」**，抄表走能耗域独立流程。DB 现为 4 值，与裁决一致，无需改造（见 §0、§1 `inspection_type` 行）。
3. **工单九态语义** —— **已裁决（UD-05 / DEC-R6-13）**：**按类型分支适用**——无争议类完成即结、投诉类须提单方确认、复杂类须主管验收 ＋ 提单方确认双闸；`accepted` 在复杂类分支下可达。双闸取值与「复杂类」判定口径改造列入排期（见 §1 `status` 行、本节待建一览 B/F）。
4. **商户服务工单是否与设施工单同表** —— **已裁决（UD-06 / DEC-R6-26）**：**彻底分表、独立七态**，撤销原「统一主表」口径；商户服务工单主写 V022，看板分行对照。V022 的 7 值 CHECK 已存在，七态均可达，`cancelled` 的取消入口由第十八批 M 段第 111 条 111-R2 补上（第十八批裁决 27：派单前商户自己取消，派单后重复提或误提的由客户关怀部填原因取消；V586）；待对齐 V166 `merchant_self`、历史注释及看板指标（见 §0、§1 表后说明、§3、本节待建一览 C）。
5. **`by_area`/`by_usage` 存量合同处置** —— **已裁决（UD-07 / DEC-R6-28）**：研发环境**无存量数据**、测试数据可直接清理，**直接收敛 DB 取值**为 `none`/`by_contract`，不为历史迁移／回填单独立项（见 §1 `energy_fee_basis` 行、§5、本节待建一览 D）。

> 落地批次：`docs/prd-audit-fix-change-log-20260804.md` §12（第三轮裁决落地 R6-B）；裁决原文见 `docs/prd-audit/business-decision-ledger.md`「第三轮裁决」节。

## 7. M08 变更日志

| 日期 | 类型 | 位置 | 内容 | 原因/依据 |
|---|---|---|---|---|
| 2026-09-01 | 改 | 全文版本、§1、§5、§6 A | 版本升至 V1.01；电损费/水损费配置删除无出处的启用/停用开关，保留合法计费方式、数值、项目配置、强制上下限与超界拒绝 | M08-CX-006；James V0.06；BSM「能耗抄表」条 |
| 2026-09-01 | 改 | §1、§3、§6 C | 设施工单补 ENUM 的内部协作工单为待实现；商户服务工单改按 V022 两表、7 值 CHECK、状态动作与逾期留痕写实，未对齐项只列 V166 `merchant_self`、历史注释与看板指标 | M08-CX-011/019/020；GROK-M08-027/032；ENUM「物业工单类型」「商户服务工单状态」「工单时效」条 |
| 2026-09-01 | 改 | §1、§2、§6 G | 新增设备维保类型当前原值与目标待建分列；目标逐字采用定期保养、例行巡检、故障维修、安全检测、部件更换，登记 V165 字段/约束/关联缺口 | GROK-M08-028；ENUM「设备维保类型」条 |
| 2026-09-01 | 改 | §2、§3、§6 H–I | 补超时工单自动通知/升级主管和设备到期自动生成维保单的业务目标，并按 `markOverdue`、到期清单查询的当前实现登记具体缺口 | GROK-M08-029/030；BSM/PGM 楼宇运营条 |
| 2026-09-01 | 改 | §1、§5、§6 D/J | `public_area` 改为公区成本归集/分析；明确当前仍允许 `by_area`/`by_usage` 且仍生成公区商户应收，登记写入、结算与 CHECK 收敛待建；远程抄表为主、人工为异常/补充目标 | M08-CX-021/022/023；GROK-M08-033/034/037/038；BSM/PGM 能耗条 |
| 2026-09-01 | 改 | §5、§6 K | 异常抄表的照片、第二人复抄/到场核表、原因、主管确认、限期复核与账单暂缓均保留为业务目标；按 V168 DTO/服务登记未实现 | M08-CX-024；GROK-M08-039/040；BSM「能耗抄表」条 |
| 2026-09-01 | 改 | §3、§6 L–M | 用料指定库房、当前平均进货价、费用承担方/争议挂起，以及客诉周报/三人升级改按当前工单模型和服务缺口登记 | M08-CX-025/026；BSM「派单到具体人员或班组」「运营细则（已确认）」条 |
| 2026-09-01 | 改 | §1 全表 | DB CHECK 表头改为「当前原值」与「目标业务口径/待建缺口」分列，`customer` 仅列目标待建、不混入 V166 当前来源 CHECK | GROK-M08-047；V166 当前 CHECK |
| 2026-09-01 | 改 | 全文版本、§6 范围声明 | 版本升至 V1.02；范围声明改为不改代码、迁移与 OpenAPI，CSV/业务 HTML 仅限 James V0.06 已批准内容及机械镜像 | M08-FINAL-CX-02；Grok 交叉确认 |
| 2026-09-01 | 改 | 全文版本、§0、§3、§6 C/裁决 4 | 版本升至 V1.03；将 V022 当前实现校正为 7 值 CHECK 已存在、应用仅六态可达，`cancelled` 无取消入口并列入待建 | M08 最终双席复核（二次） |
| 2026-09-02 | 改 | 全文版本、重建动因 | 版本升至 V1.04；将 V165–V168 从“独立闭环”校正为独立领域骨架，并明确尚不等于权威业务闭环全部完成 | M08 Codex/Grok 全量终审双确认 |
| 2026-10-21 | 改 | 全文版本、§2、§3 | 版本升至 V1.08；告警/故障上报须当场选优先级，自动工单取上报优先级与设备项目、位置；登记接警单、告警类型×优先级响应时限、接警值守安排、首次派发留痕与转备用、明确接手、超时只在当班范围升级、换班须下一班明确接手、故障处置规则两方确认与未覆盖转当班专业处置人员判定、处置要求只记录不远程停机，及后台接警页签、外包维保规则确认与员工手机接手入口的实现现状 | HP-F01；BSM「连接物业服务，设备告警与巡检异常自动生成物业工单，派单到人」条；决策台账 2026-10-17 第 12 项 Q17A/B、Q17C、Q17D；第十二批操作员裁决 2026-10-21 第 1 条 |
| 2026-10-21 | 改 | §1、§3、§6 B/F | 同批 V1.08；复杂类大型设备报修「主管验收＋提单方确认」双闸（报修类一律）、两项分别留存齐全才关闭、已验收仍按原时效升级、自动大型维修工单提单确认由设备在岗责任人承接及物业主管指定确认人留痕、验收不通过退回原维修人返工的实现现状 | HP-F02；BSM「复杂类（大型设备报修）需主管/物业验收，并且一律须提单方确认才能关闭」；第十二批操作员裁决 2026-10-21 第 2 条 |
| 2026-10-21 | 改 | §2 | 同批 V1.08；设备报废须所有权主体审批后才置报废、禁止直接改报废与报废后复活，报废单分记审批、实物处置凭证与残值／损失款项，财务关联原报废单与设备项目，后台报废处置页签的实现现状 | HP-F03；BSM「楼宇设备报废由设备所有权主体确认」；决策台账 2026-10-17 第 13 项 Q19 |
| 2026-10-21 | 改 | §2、§3 | 同批 V1.08（复核修正）：接手人班中被临时顶班即进换班交接；响应时限保存接幂等与失败审计；接警消息优先级与时限改中文／本地时间；自动大型维修工单的提单确认承接人不持 manage 也可确认与退回返工；双闸写操作锁行；故障处置规则确认权限对外包维保的授予方式写实为权限模板 | HP-F01、HP-F02 复核；BSM「换班时未结告警须由下一班明确确认接手」「由该设备或点位的在岗责任人承接提单确认」；第十二批操作员裁决 2026-10-21 第 1、2 条 |
| 2026-10-21 | 改 | §3 | 同批 V1.08：补设施工单转派（已派单或处理中由物业主管改派他人，原因必填，处理时限不重算、超时照常升级，留痕原处理人、新处理人和原因）；设备告警自动工单在接警单被明确接手前不派单；设备未登记责任人时物业主管指定提单确认人的留痕不含原承接人 | HP-F02、HP-F01 复核；BSM「派单、转派、升级、关闭都要留痕」「接警不等于维修完成，接手后派相应维修人员并跟踪处理和验收」；第十二批操作员裁决 2026-10-21 第 9 条 |
| 2026-10-21 | 改 | §1、§3、§6 B | 同批 V1.08：改为关联设备的报修单（含设备告警自动工单）才走主管验收＋提单方确认两道，没关联设备的普通报修按后台配置验收，验收方式不再有「主管验收＋提单方确认」可选、V531 不再改报修策略；员工自有手机「我的工单」一并列出待我提单确认的单，可确认或退回返工 | HP-F02；第十二批操作员裁决 2026-10-21 第 12、13 条 |
| 2026-10-21 | 改 | §1、§3 | 同批 V1.08（复核修正）：§1 工单状态行按现行实现改写（`accepted`＝主管已验收、待提单确认，两道先后不限、两项齐全才关闭、不经 `pending_review`，复杂类判定口径已定）；§3 两道下主管验收与提单确认分写字段；待派单时挂起的工单恢复回待派单（派单仍须过告警接手闸）；开始、完成、挂起、恢复与转派同锁工单行；派单、提单确认被拒留失败审计；退回返工、指定确认人同键重放返回首次结果；端点清单退回返工补承接人本人 | HP-F02 复核；BSM「接警不等于维修完成，接手后派相应维修人员并跟踪处理和验收」；BSM「派单、转派、升级、关闭都要留痕」；第十二批操作员裁决 2026-10-21 第 2、9、12 条 |
| 2026-10-21 | 改 | §3 | 同批 V1.08：员工在后台手工建的关联设备报修单，提单员工即提单确认承接人（建单即记，建单未带项目的取设备台账项目），提单确认与提单确认不通过退回只许承接人本人做、主管验收照旧，进其手机「我的工单」待我提单确认；提单人就是本次维修人时由物业主管指定他人并留痕；后台工作台对此类单只给承接人本人显示「提单确认」，另显示指定确认人 | HP-F02；第十二批操作员裁决 2026-10-21 第 15 条「提单员工本人（推荐）」 |
| 2026-10-21 | 改 | §3 | 同批 V1.08（复核修正）：提单员工＝在后台点「新建工单」的当前登录员工，服务端取当前登录账号记为 `reporter_id`（后台建单表单本无提单人输入，不取请求体里的值），建单即记为提单确认承接人；后台工作台的「提单确认」对设备告警自动工单与员工手工建的关联设备报修单只给不是本次维修人的承接人本人显示 | HP-F02；第十二批操作员裁决 2026-10-21 第 15 条「和告警单一样，提单员工就是承接人」；BSM L1385 |
| 2026-10-21 | 改 | §3 | 同批 V1.08：设备告警自动工单与员工手工建的关联设备报修单主管已验收后，退回返工只许承接人本人（旁人 403 `CONFIRMER_MISMATCH` 并记失败审计），待验收时主管验收不通过的退回照旧；后台工作台对这类已验收单的「退回返工」只给不是本次维修人的承接人本人显示；端点清单同步 | HP-F02；第十二批操作员裁决 2026-10-21 第 16 条「只许承接人本人（推荐）」 |
| 2026-10-21 | 改 | 版本、§2 | 版本升至 V1.09：第十三批 ROOT-05——外部语音与短信未接供应商时如实记失败、不记已拨出／已发送，接警首次派发因此即转当班备用的实现现状 | BSM「外部语音服务按既有第三方接入规则对接，不自研语音通道」；第十三批任务 ROOT-05 |
| 2026-10-22 | 改 | 版本、§3 | 版本升至 V1.10：第十三批 ROOT-03 B 段 B-account——工单来源加 customer（客人投诉）、客人投诉附件受控查看、客人投诉关闭须记录客人反馈、满意度由客人本人评的实现现状 | BSM「客户关怀部记录问题解决方案及客人反馈后可以关闭」；BSM「满意度在回访/验收时由提单方评分」；BSM「投诉与反馈：客人可在官方 App、小程序提交投诉，支持文字留言、照片、视频与语音」 |
| 2026-10-25 | 改 | 版本、§1、§2 | 版本升至 V1.11：第十四批 OBS-13-06——后台设备状态变更是员工人工上报，告警来源只收手工（`manual`），自报物联网（`iot`）拒绝且不落接警单，工作台去掉告警来源下拉；`iot` 取值与展示留给物联设备真实接入 | PGM「告警来源支持人工上报与远程/物联自动采集两种」「餐饮、零售、机器人、视频、设备都按接口资料逐步接」 |
| 2026-10-26 | 改 | §1、§2、§3、§6 G | 同批 V1.12：第十六批第 35 条——设施工单类型补内部协作工单（V550 两处 CHECK、服务校验、OpenAPI、后台工单与策略下拉；操作员裁决补充第 1 条 V551 照「其他」出厂行种内部协作工单出厂策略）；第 36 条——维保完成必选五类维保类型、台账记最近维保类型（V550 `last_maintenance_type`）、审计留痕，后台先选类型再确认、明细显示 | ENUM「物业工单类型」「设备维保类型」；BSM「物业服务」「楼宇运营」机电设备条；待开发清单 2026-10-25 第 35、36 条 |
| 2026-10-26 | 改 | 版本、§2 | 版本升至 V1.12：第十六批第 8 条——后台新建设备必须带所属综合体项目（接口 `project_id` 必填、新增弹窗选项目，无项目查看权限的员工默认且只列本人项目），设备告警按设备项目解析当班接警人 | PGM「所有基础对象都要带“综合体项目归属”」；BSM「楼宇运营」告警条；待开发清单 2026-10-25 第 8 条 |
| 2026-10-28 | 改 | 版本、§2、§3 | 版本升至 V1.13：第十八批第 18 条——工单来源加 `lending_overdue`（借用逾期未归还，系统自动生成，V564），其他×普通、待派单、记借出方与其项目，全部归还或实物处置完成后系统自动关闭；后台人工建单不收此来源 | BSM「跨主体流转」条（L1201）、「物业服务」条（L1372、L1385）；待开发清单 2026-10-25 第 18 条 |
| 2026-10-29 | 改 | 版本、§3、§6 H | 版本升至 V1.14：第 77 条 77-R1——物业工单响应超时、处理超时由定时作业自动升级通知主管（V576 按类记升级时刻防重、置超时标记、给可触及该单项目的物业主管发员工系统通知、逐单留痕；设备告警来源的响应超时按告警条；挂起不升级；借用逾期工单同一作业），手动标记逾期走同一升级，超时清单含已升级与响应超时的单 | BSM「物业服务」条（L1382、L1385）；ENUM「工单时效」条；BSM「跨主体流转」条（L1201）；待开发清单 2026-10-25 第 77 条 |
| 2026-11-01 | 改 | 版本、§0、§1、§3、§6 C/M、裁决 4 | 版本升至 V1.15：第十八批 M 段第 111 条——111-R2 商户服务工单取消（第十八批裁决 27：派单前商户在商户专区填原因取消，派单后重复提或误提的由客户关怀部在后台填原因取消；V586 动作类型加 `cancelled`），七态均可达；111-R3 客诉须经客户关怀部确认方算闭环（V586 `complaint_followups`，物业工单链与商户服务工单链共用，关单后单独确认） | 待开发清单 2026-10-25 第 111 条；第十八批裁决 27；BSM:1385；ENUM:264；PGM:502 |
| 2026-11-01 | 改 | §3、§6 M | V1.15（续）：第十八批 M 段第 111 条 111-R4——客诉周报每周一自动生成，按接收码报送门店账号（本店）与平台员工（可触及项目），客人投诉自选涉及门店、客户关怀部可更正（第十八批裁决 28）；第 118 条 118-R1——客户关怀部认定投诉类别，一个月内同类三个不同提出人即通知持上升接收码的负责人（V586 续写：`store_merchant_id`、两个接收码） | 待开发清单 2026-10-25 第 111、118 条；第十八批裁决 28；BSM:1385；BSM:869；DEC-R4-2026-08-04-12 |
| 2026-11-01 | 改 | §3、§6 L | V1.15（续）：第十八批 M 段第 117 条 117-R1、117-R2——设施工单登记用料即从本项目平台库房库位出库、按移动加权均价计成本；按工单标费用承担方，用了物料须先标承担方才能完工；商户承担的结案生成一笔工单用料费应收进综合账单并短信；承担方争议挂起转一级上级判定，意见即判定依据，判定前不能恢复（V587） | BSM「派单到具体人员或班组」条（L1380）；BSM:1165、1597、1598；ENUM:256；PGM:528 |
| 2026-11-01 | 改 | §3、§6 L | V1.15（续）：第十八批 M 段第 117 条 117-R3、117-R5——楼宇运营工作台工单行「用料」面板；商户服务工单同样登记用料、标承担方、完工闸与结案应收；承担方争议表与审批策略改两类工单共用（`work_order_bearer_disputes`、策略 `work_order_bearer_dispute`、错误码 `WORK_ORDER_BEARER_DISPUTE_PENDING`），商户服务工单争议停在原状态转上级判定，判定前不能转已处理待关闭、不能关闭（V587） | BSM「派单到具体人员或班组」条（L1380）、L1372；第十八批裁决 29 |
| 2026-11-16 | 改 | 版本、§4 楼宇巡检现场留痕 | 版本升至 V1.16：第十八批 AP 段第 229 条 229-R8——外包巡检记录 `POST /api/v1/facility/inspections/tasks/{task_id}/records` 的巡检人取提交账号（同异常上报），请求体不再收 `inspector_id`（契约删该属性与必填）；外包巡检页与楼宇运营工作台巡检记录区删巡检人输入框 | BSM:940 |
| 2026-11-20 | 改 | 版本、§3 商户服务工单 | 版本升至 V1.17：第十八批 BI 段第 261 条 261-B17-R1——商户服务工单关闭类入口同一请求编号重复提交返回第一次的结果并提示已完成；派单、处理、关单、商户确认、取消先锁工单行再判状态，两端同时办只认先到的一笔 | PGM:528⑤；PGM:303；BSM:1385；第十八批裁决 50；待开发清单第 261 条 |
| 2026-11-20 | 改 | 版本、§3、§4、§5A | 版本升至 V1.18：第十八批 BJ 段第 261 条 261-B18-R1～R3——设施工单八个写入口、楼宇巡检七个写入口、进场报备新建与提交进场与审核，同一请求编号重复提交返回第一次的结果并提示已完成；设施工单派单改为先锁工单行，两名主管同时派单只认先到的一笔 | PGM:528⑤；PGM:303；第十八批裁决 50；待开发清单第 261 条 |
| 2026-11-20 | 改 | 版本、§4 楼宇巡检异常记录 | 版本升至 V1.19：第十八批 BS 段第 379 条 379-R1——巡检异常自动建整改工单的账号口径同发布方：外包巡检员对派给本人的「转工单」模板任务提交异常记录或上报异常，照常落记录并自动建整改工单（提单方记该账号；此前整笔 403 回滚） | BSM:657「……设备告警与巡检异常自动转工单。」；PGM:842「巡检任务分派到人，现场扫码或定位留痕，发现异常生成整改工单。」；PGM:681；待开发清单第 379 条 |
| 2026-11-20 | 改 | 版本、§1 巡检模板 `abnormal_mode` 行、§4 异常记录条 | 版本升至 V1.20：第十八批 CG 段第 410 条 410-R1、410-R2——巡检模板「轻记录/重转整改工单」分级模式（`light`，不挂模板的任务同此）下，提交异常记录与上报异常须由巡检人选 `abnormal_level`（缺或非法 400），轻记录写 `abnormal` 后关闭、不建工单，重转整改工单与全部转整改工单（`to_work_order`）同走 `rectifying` 并自动生成整改工单；后台楼宇运营工作台巡检记录区与外包巡检任务页在分级模式下选轻重；两种模式显示名按 HTML 原词 | PGM:846；PGM:842；待开发清单第 410 条 |
| 2026-11-24 | 改 | 版本、§4 楼宇巡检异常记录条与关键端点 | 版本升至 V1.21：第十八批 CV 段第 427 条 427-R1——分级模式下记轻记录的任务停在发现异常（`abnormal`）、不建工单，由主管确认（`confirmFacilityInspectionSupervisor`）后关闭；主管确认只收已复检与发现异常的任务，其余 400 `INVALID_STATE`；后台楼宇运营工作台对发现异常的任务行出「主管确认」；结果为正常的仍一提交就关闭。（续，2026-12-04 第十八批裁决 97①②③）主管可在发现异常的轻记录上转整改工单（`convertFacilityInspectionToWorkOrder`），做法同巡检人选重；轻记录停在发现异常时列进本项目物业主管待办，超审批时限 `facility.inspection.supervisor_confirm` 先提醒、再超同样时限通知其直接上级（`FacilityInspectionConfirmTodoJob`，V830），升级后直接上级在该任务上可直接主管确认或转整改工单；发现异常与转整改中都记完成时刻＝提交时刻，外包这份算做完 | PGM:844；PGM:846；PGM:529；PGM:681；第十八批裁决 86、97；待开发清单第 427 条 |
| 2026-12-01 | 改 | 版本、§2 | 版本升至 V1.22：第十八批 CY 段第 455 条 455-R1——已存档设备的状态变更、维保完成、编辑与维修工单关闭回写沿用存档与删除申请字段，不再清掉存档标记与待审批的删除申请 | BSM:569；BSM:570；BSM:577；待开发清单第 455 条 |
| 2026-12-22 | 改 | 版本、§5 收费与往来 | 版本升至 V1.23：第十八批 FL 段第 861 条——独表实际费用登记只要求合同有效期覆盖该月，合同之后到期、变更或终止的末月账单照常登记出账（已终止的只到退租日所在月），结算不再复核合同状态 | ENUM:252；整仓审计；待开发清单第 861 条 |
| 2026-12-22 | 改 | 版本、§2 维保到期清单、§4 异常记录条与关键端点 | 版本升至 V1.24：第十八批 EM 段第 473 条 473-R1～R3——楼宇巡检的巡检人、整改人、复检人不能自己主管确认（最高权限本人除外），主管确认与转整改工单由持楼宇巡检管理权、持工单管理权或已被升级的直接上级办，已复检的任务同样列待办、提醒、升级，新增「楼宇巡检待确认」页（V965）；第 596 条 596-R1——维保到期清单不列已批准删除的设备 | PGM:844；PGM:846；PGM:529；BSM:571；操作员 2026-12-01 判-5；第十八批裁决 97、104④；待开发清单第 473、596 条 |
| 2026-12-22 | 改 | 版本、§3 | 版本升至 V1.25：第十八批 EP 段第 480 条 480-R1——员工手机「我的工单」不设条数上限；第 664 条 664-R3——外包维保工单页加「派给我的商户工单」区块，凭只进外包维保权限模板的 `merchant.service_work_order.process_assigned` 查看和处理派给自己的商户工单 | BSM:1467「我的工单：只看派给自己的工单和处理进度。」；操作员 2026-12-01「允许外包账户看、处理派给自己的商户工单」；PGM:681；待开发清单第 480、664 条 |
| 2026-12-23 | 改 | 版本、§4 异常核实与读数起点 | 版本升至 V1.26：第十八批 FY 段第 1091 条 1091-R11——能耗异常阈值按四类表计分别填，跟核实期限同一份、同一道审批，批准后先取本综合体的，没有的按系统自带 50% | PGM:834；BSM:521；待开发清单第 1091 条 |
| 2026-12-24 | 改 | 版本、§2 接警单、§3 | 版本升至 V1.27：第十八批 GB 段第 1100 条 1100-R9——设备告警响应时限、设施工单响应与处理时限，启用的格子须连同上下限一起填 | BSM:521、BSM:1386、BSM:1418；规矩 112；待开发清单第 1100 条 |
| 2026-12-25 | 改 | 版本、§5、§6 A 项 | 版本升至 V1.28：第十八批 GT 段第 1206 条——合同里不能写死物业费，物业费只按综合体单价乘计租面积出账 | BSM:1689；BSM:1759；待开发清单第 1206 条 |
| 2026-12-25 | 改 | 版本、§5 | 版本升至 V1.29：第十八批 GW 段第 1263 条——漏抄的月份后面已经抄过的不再挡能源费核结，用量计在后一次读数 | BSM:1410；BSM:1775；待开发清单第 1263 条 |
| 2026-12-25 | 改 | 版本、§5 能源工作台 | 版本升至 V1.30：第十八批 GZ 段第 1309 条 1309-R1——能源工作台三个下拉各自读取，少一项无关权限不再整页空白 | 待开发清单第 1309 条 |
