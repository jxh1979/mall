# T1 员工三表 可编码开发规格 V0.26（2026-06-18）

> **任务**：R5 backlog **T1（员工档案/设备凭证/通知三表）**，W0 底座，**解锁 T9（Android 设备凭证）**。
> **裁决依据**：R5 裁决⑨——员工三表 + Android 端凭证本期 P0；MDM 自有侧字段暂缓。
> **关键边界**：本规格的 `staff_device_credentials`（员工私人手机 Keystore 公钥/不可逆指纹）与既有 `terminal_device_credentials`（V011，kiosk 一体机随机 token）是**两套完全不同实体**，互不复用、互不串值。
> **工程约定**（对齐既有迁移）：`id VARCHAR(64)` 主键；`TIMESTAMPTZ ... DEFAULT now()`；CHECK 命名 `chk_<表>_<字段>`、唯一 `uq_<表>_<列>`；隔离列 `project_id VARCHAR(64) NOT NULL`、`merchant_id VARCHAR(64)`（NULL=平台员工）；姓名、手机号与证件使用既有 PiiCipher 加密存放；phone/id_doc 接收原值，日常 HTTP 响应强制脱敏，不从旧哈希恢复。
> **迁移**：三表最初由 V066 建立；本次员工域迁移以 main 已应用的 V410 之后连续编号为 V411—V422（原稿 V400—V409 低于 V410，按 U10-001 重编号；V421 为寄存柜扫码凭证表、V422 为顶班记录表）；测试用 `MigrationVersions.latest()` 动态读版本（R3 已去硬钉，无需改 12 处 JDBC 测试）。落地后把 `matrix-migration-claims.json` 中 `staff_profiles`/`staff_device_credentials`/`employee_notices` 由 absent 改 present。

## M010 当前实现（2026-09-08）

- 注册分两条路径：商户通过 `/staff/registrations` 代提交，员工所属公司（发薪主体）＝该商户当前生效的运营主体（main 主体拓扑为三角色多对多，无固定父链；该公司被暂停或列入黑名单的，在营的店照常代交，第十八批 EV 段第 775 条 775-R3），审批域公司按商户业态另定（第十八批 DT 段第 721 条起：酒吧娱乐平台公司、游乐游乐公司、演出传媒公司、餐饮零售为注册单所填项目的城市项目公司、「其他」为商户档案主管公司，没填主管公司的提交即 409 `MERCHANT_SUPERVISING_COMPANY_MISSING`）；公司员工在私人手机 App 安装时由 Keystore 生成设备密钥，以私人手机通道（终端类型 `staff_private_phone`）调用公开 `/staff/self-registrations` 本人提交，请求必须携带该手机的设备公钥与指纹并随申请绑定本人（缺失、不符或指纹已绑他人即拒），公开入口按认证类频控；公司列表来自 `/staff/registration-companies`。合作方式为「自营」的商户视同公司自有，其员工使用公司员工路径。公开提交只返回申请编号与待审状态，审核前不产生账号。提交人不得自审；公司审批与商户提交分开。
- 姓名、手机号和证件由现有 PiiCipher 加密；日常接口固定脱敏手机和证件。任职状态独立保存待入职、在职、试岗、停岗、离职，与审批、存档分开。通知和私人手机操作仅限本人；首次私人手机绑定直接生效，换机及异常后的复核保留。删除须先存档、最高权限批准且无现存引用；未结束排班和未取寄存物也属于引用。
- 单次或整周排班先完整验证，再通过现有主管上一级审批。批准前不写入已发布排班；修改由原发起人在班次开始前填写原因，前后快照和审批编号追加留存。审批单包含人员、前后时间、点位和原因。可见天数按经营主体设置，出厂含今天共七天，配置须同时填写上下限。
- 普通扣除合计按当月总薪资的比例封顶，默认20%；总薪资按 HTML 为基础工资、各项补贴、绩效工资与奖金之和（现行列只有固定工资与奖金两项先取全，补贴/绩效列落地后并入分母），提成不进入分母，事假单算。上限变更要求人事、财务、法务均通过，再由最高权限最终确认；已月结月份保留原上限快照。事假按已批准且覆盖实际排班的请假工时占当期总工时的比例，从当期应发薪资（个税与处罚另算）中扣减，下限为零；提成（含提成的追溯调整与冲回）和一次性奖金不因事假扣减（BSM:1481，第十八批裁决 88）。跨月班次按结束时点归属，月历只采用属于该班次的打卡。
- 柜机以已登记 kiosk 设备令牌（`X-Device-Token`）单端调用 `/api/v1/terminals/kiosks/{device_id}/locker-events` 上报扫码完成事件；员工身份只由本人手机会话申请的一次性短时扫码凭证（`POST /api/v1/staff/lockers/scan-token`，120 秒内有效）承载并由服务端换回，不要求同一请求带员工会话；`staff_locker_records` 留存格口和存取时刻。重复事件按幂等键返回原结果，未取空格口不能给他人使用，取空后可流动使用。员工不用另外填写登记表。此处完成的是软件事件记录；厂商扫码身份接入、物理开锁协议尚缺资料，未声称完成设备联调。


---

## 停离职生效与原业务交接（HP-H04，2026-10-18）

- 独立任职状态变更仍由直属领导发起并经既有人力会签、直属起共三级复核；可填 `effective_at`，留空取提交时点。全部批准且到生效时点才执行，未批准不可直接设置员工状态，同员工有未完成变更时不得再发起冲突排期。往上不足三级、由商户老板或最高权限本人发起的，见 `platform-governance-prd-v0.1.md` §12B「人事审批实现口径」第十八批 FG 段第 830 条。
- 到点判断同时检查员工现状和已批准未落地的停离职排期：角色、岗位派生、模板、临时和单独授权全部停止作为业务授权依据；原访问令牌、续期和新密码登录均阻断。调度逐笔撤除实体授权，未来生效的模板与临时授权同样撤除，显式拒绝保留；失败保留批准单待重试，不写已落地。恢复在职仍走原审批，不恢复已撤的授权。
- 没有接手人不延后撤权；设备归还、工资核算和依法结清由在岗获授权人员继续办理。档案的历史销售、收款、核销、审批人与已完成履约提成不改给接手人。
- 员工档案的“生效与业务交接”按原表实时查询未结责任，覆盖待批节点（含后续节点及已转交节点）、维修、巡检、商户工单、未完成服务订单、未签约招商线索、渠道对账差异、开台服务、统一异常处理九类。没有预建交接流水也能发现待办；闭合/取消/完成的历史记录不进入交接。
- 指派人须有 `staff.profile.review` 和对应业务指派/处理权限；接手员工须注册通过、在岗、账号有效，具备原业务执行权限与原项目/商户范围，且不得接收自己申请或直接受益的审批。人事审批的节点另须接手人批得了该节点，域公司审批节点只能交给该店所属经营域公司里合资格的人（第十八批 FG 段第 830 条）。最高权限节点即使曾转交给停职员工，也只能由最高权限本人再次逐单交接。项目无法确定的原事项显示待核实、禁止交接；真实全平台事项按全平台权限处理并允许项目为空，不补造项目编号。
- 交接事务比较原责任人、行版本和未结状态，只改变当前处理责任，不重置原进度；同幂等键重放返回原记录。卡座只改变服务员工并推进会话版本，保留原销售员工；交接记录保存原责任时段起止作为实际事实，小费金额算法在其专项中接入，本项不声称完成小费核算。
- API：`GET /api/v1/staff/profiles/{id}/handover` 返回状态排期、生效阻断状态、真实待办及范围内交接历史；`POST` 同路径接收 `idempotency_key/business_type/business_id/target_user_id/reason`，原业务更新和交接记录同事务提交。成功/失败事件为 `staff.business_handover.viewed/view_failed/assigned/assign_failed`，失败独立事务留痕。`staff.business_access.revoked` 记录授权撤除；设备、工资等结清事项不借此重新授权原员工。

## 1. 数据模型（Flyway V066 草案 DDL）

```sql
-- V066__p0_staff_profiles_and_device_credentials.sql

-- 1) 员工档案
CREATE TABLE IF NOT EXISTS staff_profiles (
    id VARCHAR(64) PRIMARY KEY,
    project_id VARCHAR(64) NOT NULL,                 -- 综合体归属（隔离）
    merchant_id VARCHAR(64),                         -- NULL=平台员工；非空=商户员工
    user_id VARCHAR(64),                             -- 审批通过后关联 access_users.id（生成角色）
    name TEXT NOT NULL,                         -- 姓名密文
    phone TEXT,                                     -- 手机号密文
    id_doc TEXT,                                    -- 证件密文（可选）
    staff_level_id VARCHAR(64) REFERENCES staff_levels(id),  -- 职级（V055）
    registration_status VARCHAR(32) NOT NULL DEFAULT 'submitted',
    approved_by VARCHAR(64),
    approved_at TIMESTAMPTZ,
    reject_reason VARCHAR(255),
    status VARCHAR(32) NOT NULL DEFAULT 'active',
    created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    CONSTRAINT chk_staff_profiles_reg CHECK (registration_status IN ('submitted','approved','rejected','suspended')),
    CONSTRAINT chk_staff_profiles_status CHECK (status IN ('active','inactive'))
);
CREATE INDEX IF NOT EXISTS idx_staff_profiles_scope ON staff_profiles(project_id, merchant_id);

-- 2) 员工私人手机设备凭证（Keystore 公钥 / 不可逆指纹）—— 区别于 kiosk 的 terminal_device_credentials
CREATE TABLE IF NOT EXISTS staff_device_credentials (
    id VARCHAR(64) PRIMARY KEY,
    staff_profile_id VARCHAR(64) NOT NULL REFERENCES staff_profiles(id) ON DELETE CASCADE,
    device_public_key TEXT NOT NULL,                 -- Android Keystore 设备公钥
    device_fingerprint_hash VARCHAR(64) NOT NULL,    -- 不可逆设备指纹哈希（不读手机本机 NFC 唯一标识，D8）
    bind_status VARCHAR(32) NOT NULL DEFAULT 'pending_review',
    supersedes_credential_id VARCHAR(64) REFERENCES staff_device_credentials(id),  -- 换机链：指向被替换旧凭证
    integrity_status VARCHAR(32) NOT NULL DEFAULT 'trusted',
    revoked_reason VARCHAR(255),
    bound_at TIMESTAMPTZ,
    revoked_at TIMESTAMPTZ,
    created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    CONSTRAINT chk_staff_dev_cred_bind CHECK (bind_status IN ('pending_review','active','superseded','revoked')),
    CONSTRAINT chk_staff_dev_cred_integrity CHECK (integrity_status IN ('trusted','root_detected','debug_detected','abnormal'))
);
-- 每个员工至多一条 active 凭证（换机先 superseded 旧的再 active 新的）
CREATE UNIQUE INDEX IF NOT EXISTS uq_staff_dev_cred_one_active
    ON staff_device_credentials(staff_profile_id) WHERE bind_status = 'active';
CREATE UNIQUE INDEX IF NOT EXISTS uq_staff_dev_cred_fingerprint
    ON staff_device_credentials(device_fingerprint_hash) WHERE bind_status IN ('pending_review','active');

-- 3) 员工通知 / 合规同意凭据（必须有写入方，避免"建而无写入方"）
CREATE TABLE IF NOT EXISTS employee_notices (
    id VARCHAR(64) PRIMARY KEY,
    staff_profile_id VARCHAR(64) NOT NULL REFERENCES staff_profiles(id) ON DELETE CASCADE,
    notice_type VARCHAR(48) NOT NULL,
    title VARCHAR(255) NOT NULL,
    body TEXT,
    consent_required BOOLEAN NOT NULL DEFAULT false,
    consent_status VARCHAR(32) NOT NULL DEFAULT 'pending',
    consented_at TIMESTAMPTZ,
    created_by VARCHAR(64) NOT NULL,                 -- 写入方（系统/审批人/合规模块）
    created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    CONSTRAINT chk_employee_notices_type CHECK (notice_type IN ('approval_result','status_change','compliance_consent','system_notice')),
    CONSTRAINT chk_employee_notices_consent CHECK (consent_status IN ('pending','acknowledged','consented','declined'))
);
CREATE INDEX IF NOT EXISTS idx_employee_notices_staff ON employee_notices(staff_profile_id);
```

---

## 2. 状态机

**注册** `staff_profiles.registration_status`
`submitted → approved`（生成 user_id + 默认角色，写 staff.approved 事件 + approval_result 通知）｜`submitted → rejected`（reject_reason 必填）｜`approved → suspended`（停用，撤销关联角色）。

**设备凭证** `staff_device_credentials.bind_status`
- 首次本人绑定：`(无) → active`，写 `bound_at`；不另加人工审批。换机及异常后重新绑定继续复核。
- 换机：新凭证 `pending_review` 且 `supersedes_credential_id=旧 active.id`；审批通过 → 新凭证 `active`、旧凭证 `superseded`（保证 `uq_staff_dev_cred_one_active`）。
- 失效：`active|pending_review → revoked`（解绑、或 integrity 检测异常），写 `revoked_at`/`revoked_reason`。
- 完整性：`integrity_status` 由 Android 端 report；`root_detected/debug_detected/abnormal` → 自动 `bind_status=revoked` + 写 staff_device.integrity_failed + 进库存域外的复核（沿用 supervisor_review 或仅通知，见下）。

> **换机口径**：先解绑旧、再绑新——通过"新凭证 pending_review + supersedes 链 + 审批后旧 superseded"实现"换机待审中间态"，符合 HTML"换手机必须先解绑旧再绑新"。

---

## 3. Service 方法（建议 `staff` 域）

`StaffProfileService`
- `submitRegistration(scope, req)` → 建 staff_profiles(submitted)；权限 `staff.profile.submit`。
- `reviewRegistration(scope, id, decision, reason)` → approve 生成 user_id 并分配"员工自助"角色 `role_staff_self`(V322) / reject 写 reason；权限 `staff.profile.review`（DENY 优先 + currentMerchantScope）。
- `suspend(scope, id)` / `listProfiles(scope)`（强制 currentMerchantScope 过滤）。

`StaffDeviceCredentialService`
- `bindCredential(scope, staffId, publicKey, fingerprintHash)` 校验本人归属；首次直接 active，已有凭证历史则 pending_review；已有 active 且指纹不同时置 supersedes，批准时先停旧再启新。
- `approveRebind(scope, credId)` → 新 active、旧 superseded；权限 `staff.device.review`。
- `reportIntegrity(staffId, credId, status)` → 非 trusted 即 revoke + 通知 + 事件；端侧上报。
- `revokeCredential(scope, credId, reason)` / `unbind(...)`；权限 `staff.device.revoke`。

`EmployeeNoticeService`
- `createNotice(staffId, type, title, body, consentRequired, createdBy)`（审批/状态变更/合规模块调用，保证有写入方）。
- `acknowledge(scope, noticeId, consent)` → consent_status 流转。

> 所有列表/查询注入 `currentMerchantScope`：平台角色见全量，商户角色仅见本 merchant_id 行。

---

## 4. API / OpenAPI 端点（P0）
| 方法 | 路径 | 权限点 | 说明 |
|---|---|---|---|
| POST | /api/v1/staff/registrations | staff.profile.submit | 商户代员工提交注册（merchant_id 必填；由商户业态对应的域公司按所填项目审批，员工所属公司仍为商户运营主体，第 721 条） |
| GET | /api/v1/staff/registration-companies | public | 公司员工自助注册可选公司列表 |
| POST | /api/v1/staff/self-registrations | public（私人手机通道，须带设备公钥/指纹，频控） | 公司员工本人提交注册，只返回申请编号与待审状态 |
| POST | /api/v1/staff/profiles/{id}/employment-status | staff.profile.review | 独立任职五态变更仅由该员工直属领导在有效权限及管理范围内发起；主线直属为第一级、共三个组织层级，HR 平行会签由系统按员工所属部门及组织/授权配置解析，不要求发起人随单指定 `hr_approver_id`；全部通过且达到 `effective_at` 后写入，返回复核单（幂等键必填）；留空生效时间取提交时点；注册审批形成初始状态、本人请假及申诉不受本项发起限制；持授权 U 盘密钥的最高权限本人也可发起，不经审批直接办理（第十八批 FG 段第 830 条） |
| POST | /api/v1/staff/payroll/adjustments | staff.payroll.manage | 奖惩（bonus/penalty）——CG-12 起只发起同档复核，通过后入账；返回复核单（object_id＝入账记录 id） |
| POST | /api/v1/staff/payroll/adjustments/{id}/appeals | staff.payroll.view_mine | 员工本人对已生效扣罚提出申诉，同链裁定，HR 会签人由系统按部门及合法组织/授权配置解析，不由员工指定；通过＝撤销冲回、驳回＝维持；已发工资的真实补差按本节专条进入下一次应发工资 |
| GET | /api/v1/staff/payroll/adjustments/appeals | staff.payroll.view_mine（按员工查看须 staff.payroll.manage） | 申诉清单（pending / upheld / revoked） |
| GET | /api/v1/staff/payroll/staff-options | staff.payroll.manage | 薪酬页按姓名选人与取名用的员工清单（`listStaffPayrollStaffOptions`，第 563 条）：范围与录奖惩同一判定，含停岗、离职、已存档的员工，不含派驻来的；商户账号另列本商户其他经营项目的员工，`adjustable` 为 false，只供取名与看申诉；每项 `user_id`、`name`、`employment_status`、`adjustable` |
| GET | /api/v1/staff/settings/shift-visible-days | staff.shift.manage | 读经营主体可见天数（缺行回落全局出厂行 7/1..31） |
| POST | /api/v1/staff/settings/shift-visible-days | staff.shift.manage | 设可见天数（值与上下限同填，幂等键必填） |
| POST | /api/v1/staff/lockers/scan-token | staff.profile.self | 本人申请寄存柜一次性扫码凭证 |
| POST | /api/v1/terminals/kiosks/{device_id}/locker-events | 柜机 X-Device-Token | 柜机单端上报格口存取事件 |
| POST | /api/v1/staff/shifts/{id}/cover | staff.shift.manage | 已开始班次的临时顶班记录（不走排班审批） |
| POST | /api/v1/staff/registrations/{id}/review | staff.profile.review | 后台审批通过/驳回（商户代交的另可由该商户业态域公司审批，登记项目须在可触及范围内，第 721 条） |
| GET | /api/v1/staff/profiles | staff.profile.view | 隔离列表；域公司的人另只读看本人项目里本域商户的全部员工，行带 `read_only`（第 721 条） |
| POST | /api/v1/staff/device-credentials | staff.device.bind | 本人首次绑定直接生效；换机/异常重新绑定待复核|
| POST | /api/v1/staff/device-credentials/{id}/approve-rebind | staff.device.review | 审批换机生效 |
| POST | /api/v1/staff/device-credentials/{id}/report-integrity | （端侧鉴权）| Root/调试上报 |
| POST | /api/v1/staff/device-credentials/{id}/revoke | staff.device.revoke | 解绑/失效 |
| GET | /api/v1/staff/device-credentials | staff.device.review 或 staff.device.revoke（任一） | 后台员工档案页私人手机列表：只列生效中与待批准换机，所属档案在任一所持码可触及范围内即返回；两码都没有 403 |
| GET | /api/v1/staff/notices | staff.notice.view | 通知/同意列表 |
| POST | /api/v1/staff/notices/{id}/acknowledge | staff.notice.view | 确认/同意 |
| POST | /api/v1/staff/shifts | staff.shift.manage | 主管排班（单个班次，同员工同开始时刻幂等覆盖）|
| POST | /api/v1/staff/shifts/batch | staff.shift.manage | 按周批量排班（一批员工 × 勾中的星期几 × 每日同一时段，一次排完整周）|
| POST | /api/v1/staff/dispatches | staff.profile.review | 仅平台侧获授权人员登记派驻，校验员工、目标商户及项目组织范围，不允许商户账号自行登记；员工 → 派驻酒吧，所属主体取自档案所属公司；同员工同酒吧只允许一条进行中，幂等键必填；不因平台管理员称谓自动获得授权、不限定顶层公司独占 |
| POST | /api/v1/staff/dispatches/{dispatch_id}/end | staff.profile.review | CG-07 结束派驻（结束日期缺省当日，事由必填，幂等键必填）|
| GET | /api/v1/staff/dispatches | staff.profile.view | CG-07 派驻记录列表（商户角色只见本商户）|
| POST | /api/v1/staff/commission-settlements/close | staff.payroll.manage | CG-07 提成月结拨付：按（酒吧 → 所属主体 → 月）汇总派驻人员提成，生成 `dispatch_commission_transfer` 应付；派驻人员的服务点单份额另成一行，生成 `bar_payroll_transfer` 应付（第十八批 GG 段第 1166 条）；所属主体就是这家酒吧自己结算主体的，提成与份额都不生成（第十八批 GP 段第 1194 条）；同组不重复挂账；只结本人授权范围内的组（本公司／可触及项目／本商户） |
| GET | /api/v1/staff/commission-settlements | staff.payroll.manage | CG-07 该月拨付记录（项目 `component`：卡座提成或服务点单份额，金额、笔数、人数、到期付账日、应付台账项），只见本人授权范围内的行（本公司／可触及项目／本商户）|

> **本轮批准口径及待实现边界（2026-10-17，PGM V0.41「员工和手机」「提成发放和人员服务治理」）**：人力操作及申诉的主线是员工直属领导起的三个组织层级（如领班、主管、部门经理），HR 另走平行线。不可自审、权限及组织范围校验不得改成剔除人员后向更高层另凑三人；配置缺失或不合法时保持待处理，按既有审批规则补齐。HR 持有 `staff.hr.review` 只是资格之一，须同时匹配员工所属部门和合法组织范围。已发工资月份的扣罚获准撤销后，按原月锁定计薪规则及原扣罚上限复算真实少发额，保留原工资单与付款，另记关联补差，在下一次应发工资单列补发，不机械补名义处罚全额，不延误法定支付时限及离职结清。以上为目标要求；旧实现的随单 HR 指定、派驻/状态发起校验和仅冲回原调整不能视为已经满足，须另行实现与验证。本次文档同步不修改代码或迁移。

> **排班口径（2026-08-02 用户拍板）：一次排一周，跨零点班只填时段。**
> 排班员的实际做法是一次性排出一周的班，而不是一人一天点一次，所以批量排班是主入口、单班保留作零星补改：
> 一次提交 = **一批员工 + 一个日期窗口（起始日期起 N 天，N 默认 7、上限 31）+ 勾选星期几（不勾＝窗口内每天都排）+ 每日同一时段**。
> **跨零点班（如 22:00-06:00）只填时段**：结束时刻不晚于开始时刻，系统即判定为跨零点，把班次结束自动顺延到次日，
> 排班员不用手动选日期；`work_date` 记班次**开始那天**，与单班排班同一语义。日期与时刻的折算一律按所在地（北京）时区，
> 与考勤按 `start_at`/`end_at` 区间配班用同一把尺子。重复排同一员工的同一开始时刻＝**覆盖修改**（唯一键 `(user_id, start_at)` 承接），
> 不新增第二条；返回新建/覆盖条数与逐条明细，排班员提交后能直接看到本次排出了什么。
> 一次生成上限 500 个班次（员工数 × 天数），拦「全选员工 × 31 天」的手滑。权限闸、项目隔离、审计留痕逐条复用单班排班同一条路径。

> **跨月／跨周／跨年班次的归属口径（2026-08-06，矛盾12 ＋ 矛盾11 联动；依据 BSM「请假扣薪」条、业务系统地图日结批次条、ENUM「运营营业日」条）**
> 班次起止跨越**月份、周或年度**边界的（如 1 月 31 日 22:00 至 2 月 1 日 06:00 的夜班、12 月 31 日 22:00 至次年 1 月 1 日 06:00 的夜班），
> 该班次的**工时、考勤、请假以及年假额度、全勤等年度指标，一律归属班次结束时点所在的月份与年度**；
> 法定节假日加班按**实际工作日期分段识别对应工时**，不得按下班日将整班统一认定；班次工时、考勤及薪资的月份/年度归属仍按上述班次结束时点规则办理，既有依法生效的更优约定继续遵守。此处同步已批准 HTML，计算实现仍须按分段要求验证。
> **这是营业日归口清单的唯一例外**：ENUM「运营营业日」条与 业务系统地图日结批次条的归口清单里，「考勤日期」一项**不按开台/下单时点所属营业日判定，而按班次结束时点判定**；
> 清单其余各项（日结批次、最低消费时段、票价日期类型、场次归属、巡检有效期、销售提成月份）一律**仍按营业日**，本例外不外溢。
> `work_date` 记班次**开始那天**只是排班表的排列键，**不构成考勤与薪资的归属月份**——归属月份一律由 `end_at` 推导；请假扣薪的分母取**归属月份**的当期总工时。

> OpenAPI json + yaml 同步（注意工具 `tools/apply-openapi-p0-examples.mjs` 需 `yaml` 包；若缺，手工镜像 yaml 并 pyyaml 校验）。

## 5. 事件（D4，点+下划线）
CG-12：`staff.profile.employment_status_change_requested`（发起）→ `staff.profile.employment_status_changed`（全部通过写入）；`staff.payroll.adjustment_requested` → `staff.payroll.adjustment_added`；`staff.payroll.adjustment_appeal_submitted` → `staff.payroll.adjustment_appeal_decided`（conclusion=upheld|revoked）＋ `staff.payroll.adjustment_reversed`（撤销冲回）。
`staff.registered`、`staff.approved`、`staff.rejected`、`staff.suspended`；`staff_device.bound`、`staff_device.rebind_requested`、`staff_device.rebound`、`staff_device.revoked`、`staff_device.integrity_failed`；`staff.notice_created`、`staff.notice_acknowledged`。

## 6. 权限点（D3，dot 风格，纳入 T13 全业务域最小颗粒度预置）
`staff.profile.submit/review/view`、`staff.device.bind/review/revoke`、`staff.notice.view`；CG-12 新增 `staff.hr.review`（人力会签复核：HR 岗位经角色持有，作为 `hr_review` 平行线会签人的资格码）。CG-12 出厂曾授 `role_platform_admin` 属实现记录，不表示任意平台管理员均可成为本单 HR 会签人；本轮须按第 4 节的部门、组织、授权及回避条件自动解析，配置缺失不得绕过会签。

> **员工自助角色（V322，2026-07-19 补链）**：审批通过除建 `access_users` 外，为新员工分配角色 `role_staff_self`（data_scope=self），授予 `staff.payroll.view_mine / staff.shift.view / staff.attendance.punch / staff.leave.submit / staff.notice.view / staff.profile.self`。此前缺此分配 → 真实员工（userType=staff）无 `user_roles` 行 → BYOD 自助端点（我的薪资/班次/考勤/请假/通知/打卡）对真实员工一律 403，仅 platform_admin 可用。自助端点按 `actor.id()` 自锁本人，商户/项目隔离由 `access_users.merchant_id/organization_id` 驱动（AuthorizationService 不读 role.data_scope）。

---

## 7. 验收口径（GWT）
- **注册**：Given 员工提交注册，When 有 `staff.profile.review` 的上级审批通过，Then 生成 user_id+默认角色并发 approval_result 通知；驳回必须带 reason。
- **绑定/换机**：Given 员工已有 active 凭证，When 用新设备绑定，Then 新凭证 pending_review 且 supersedes 指向旧 active；审批通过后新 active、旧 superseded，`uq_staff_dev_cred_one_active` 始终成立。
- **完整性**：Given 端侧上报 root_detected，When reportIntegrity，Then 凭证 revoked + 发 integrity_failed + 通知。
- **隔离**：Given 商户角色，When 查 profiles/notices，Then 仅返回本 merchant_id 行（跨商户不可见）。
- **实体区分**：staff_device_credentials 与 terminal_device_credentials 无外键/无串值。

## 8. 测试计划
- 迁移应用：`MigrationVersions.latest()` 动态读最新版本，不硬钉具体版号；CHECK 约束拒绝非法枚举。
- 状态机：注册 approve/reject、换机 supersede 链、一员工仅一 active（唯一索引冲突用例）、root→revoke。
- 隔离：商户 scope 只见自身；平台 scope 见全量；越权读他户被拒。
- `verify:matrix-vs-migration`：实现后三表 absent→present 触发闸口 → 更新 claims.json。
- `verify:p0-contract`、`verify:openapi` 绿；后端测试全绿。

## 9. 依赖与下游
- 依赖：`access_users`（生成角色）、`staff_levels`（V055 职级）。
- **解锁 T9**：Android App 注册/Keystore 指纹/Root 检测/换机解绑直接对接本三表与上述端点；MDM 自有侧字段本期暂缓（仅接口+开关占位）。

## 10. 变更日志
| 日期 | 内容 | 依据 |
|---|---|---|
| 2026-10-17 | CG-07（V445）：新增派驻记录表 `staff_dispatch_records`（user_id、company_id＝所属主体、merchant_id＝派驻酒吧、start_date/end_date、status active/ended、登记与结束留痕）与提成月结表 `bar_commission_settlements`（month、merchant_id、company_id、amount_cent、calculation_count、staff_count、ar_ap_item_id、due_date，UNIQUE(month, merchant_id, company_id)）；`staff_payroll_statements` 加 `payer_company_id`（发放主体＝人员所属主体，`closePayrollMonth` 取档案 company_id）；付账日出厂行表 `internal_settlement_pay_days`（global：5/15/25）。§4 补五个端点。提成计提不再按单对员工本人挂 `employee_commission` 应付 | BSM「营销人员的归属与报酬」「派驻人员的成本与报酬」「平台内部各主体之间的应收应付，每月有三个付账日」条；分支 fix/CG-07-dispatch-commission-settlement |
| 2026-06-18 | 新建 T1 员工三表可编码规格（V066 DDL+状态机+Service+API+事件+权限+验收+测试） | R5 backlog T1；裁决⑨；DDL 约定取自 V011/V055 |
| 2026-07-19 | 补 T1 缺口：审批通过分配"员工自助"角色 `role_staff_self`（V322，授自助权限点），修复真实员工（userType=staff）无 user_roles→BYOD 自助端点一律 403 | 既有缺口（非 Wave1 引入）；feature 分支 fix/byod-staff-self-service-role |
| 2026-07-19 | 修 authz 缺陷:`listNotices`（GET /notices，待办消息中心列表）实现漏 `@GuardedAction` 守卫（与 §4 API 表「staff.notice.view」承诺不符），且该注解被误扣在 `upsertShift` 上致排班多余要求 notice.view；已将 `staff.notice.view` 守卫归位到 listNotices，代码追平 §4 | 主计划会话审计发现；随 PR#180 一并修 |
| 2026-07-19 | 修 authz/PII 缺陷:`GET /staff/profiles` 实际调用的 `listProfiles(boolean)` 重载漏 `@GuardedAction`（守卫只加在无参重载、控制器未调它）→ 任何认证主体可列全员档案（含 phoneHash/idDocHash）；已给 boolean 重载补 `staff.profile.view` 守卫，代码追平 §4 | 主计划会话复核发现；随 PR#180 一并修 |
| 2026-08-02 | 新增按周批量排班 `POST /api/v1/staff/shifts/batch`（一批员工 × 勾中的星期几 × 每日同一时段，一次排完整周），跨零点班只填时段、班次结束自动顺延次日；单班 `POST /shifts` 与后台单班表单原样保留。§4 补两行接口与排班口径小节 | 2026-08-02 用户拍板「排班一般一次性排出一周的班，写清楚几月几日几点到几月几日几点」；feature 分支 feat/weekly-shift-batch-20260802 |
| 2026-10-17 | 版本升 V0.14；CG-12：员工状态任一变更与奖惩改为发起 `hr_three_levels_up` 档复核（主线＝该员工直属上级链前三级，平行线 hr_review＝HR 会签人）全部通过后写入/入账；新增员工扣罚申诉两端点、`staff.hr.review` 权限、`penalty_reversal` 冲回类型（迁移 V450，表 staff_employment_status_revisions / staff_payroll_adjustment_requests / staff_payroll_adjustment_appeals） | BSM:1478、BSM:1487、ENUM:283、PGM:658、PGM-1.7.1 |
| 2026-08-06 | 增 §4 跨月／跨周／跨年班次归属口径：工时、考勤、请假与年假额度/全勤等年度指标一律归**班次结束时点**所在月份与年度；法定节假日加班同按班次结束时点所在自然日整班认定、不拆半程；明确这是营业日归口清单里「考勤日期」一项的唯一例外，`work_date` 不构成归属月份 | 第四批草案 §F 落点 9/25/27（矛盾12 ＋ 矛盾11 联动）；用户 2026-08-06 裁决 |
| 2026-10-18 | 第六批复核修复：V492 `staff_leave_requests` 增 status=revoked（已销假）与 `revoked_by`/`revoked_at`/`revoke_reason`（销假留痕；`reviewed_by`/`review_note` 保留原审批），销假前取 staff-payroll:<user> 员工锁再判已定格月份 | BSM L1481「销假或撤销发生在已月结定格月份之后的，在当期薪资单冲正并注明来源，不回改已定格月份。只有主管批准的请假才参与扣薪」 |
| 2026-10-18 | 版本升 V0.17；第六批第二轮（取代上一行「主管直接销」）：V492 就地改为 V0.03——`staff_leave_requests` status 集增 `revoke_requested`（待销假审批）/`revoked`（已销假）；申请留痕三列 `revoke_requested_by`/`revoke_requested_at`/`revoke_request_reason`（员工本人；驳回后保留为最近一次申请痕迹，再次申请时覆盖），批准留痕 `revoked_by`/`revoked_at`/`revoke_reason`；`reviewed_by`/`review_note` 原审批留痕不覆盖。入口：`POST /api/v1/staff/leaves/{id}/revoke-request`（员工本人对自己已批准的假申请销假，理由必填，`staff.leave.submit`）与 `POST /api/v1/staff/leaves/{id}/revoke`（排班主管 decision=approve/reject，`staff.shift.manage`，仅对 revoke_requested 办理）；批准即生效：取 staff-payroll:<user> 员工锁后转 revoked，事假已计入定格月份的发 `leave_revoked` 补差在当期薪资单冲正并注明来源；驳回回到 approved、假仍有效 | 2026-10-18 操作员裁决补充第 1 条「销假：本人申请＋主管批准……原审批留痕不覆盖」；BSM L1481「只有主管批准的请假才参与扣薪」 |
| 2026-10-29 | 版本升 V0.18；第十八批 G 段第 82 条（82a-R2、82a-R3）：提成月结拨付清单与月结按码 `staff.payroll.manage` 同一范围——平台管理员全部；商户账号只本商户（酒吧）；其余人员本公司人事按收款主体（company_id）为本公司、经可跨项目角色持有本码的按派驻项目（project_id）在可触及项目内；月结只结范围内的组，范围外的组留给有权的人结；`JdbcStaffRepository.listCommissionSettlements` 去掉项目参数、只按月取，由服务层过滤 | `decisions/2026-10-18-cg-pending-decisions.md` 第 20 条；M738-iter1 所选选项原文一；XM-M001-D 答复 3 第 10 条；PGM L659；BSM L1143 |
| 2026-11-16 | 版本升 V0.19；第十八批 AN 段第 257 条（257-R1、257-R2）：新增 `GET /api/v1/staff/device-credentials`（持 `staff.device.review` 或 `staff.device.revoke` 任一，列所持码可触及范围内员工的生效中与待批准换机凭证），员工档案页据此显示「私人手机」列并提供「解绑」「批准换机」；批准换机后给员工发一条 `approval_result` 通知「换机已批准」 | PGM:585；PGM:906；BSM:938；第十八批裁决 70 |
| 2026-12-01 | 版本升 V0.20；第十八批 DI 段：事假扣薪句改为提成（含提成的追溯调整与冲回）和一次性奖金不因事假扣减 | BSM:1481；第十八批裁决 88 |
| 2026-12-15 | 版本升 V0.21；第十八批 DT 段第 721 条：商户代交注册的审批公司改按商户业态与所填项目定，员工所属公司（发薪主体）仍为商户运营主体，「其他」没填主管公司的提交即 409；域公司可审批本域商户代交的待审注册、只读查看本域商户员工（`read_only`） | BSM:1464；ENUM:195；规矩 65；PGM:659 |
| 2026-12-22 | 版本升 V0.22；第十八批 FG 段第 830 条：员工状态变更补不足三级、商户老板与最高权限本人发起时的审批，待批节点交接补域公司审批节点的接手人 | 规矩 74、3；待开发清单第 830 条 |
| 2026-12-22 | 版本升 V0.23；第十八批 FT 段第 563 条：新增 `GET /api/v1/staff/payroll/staff-options`，录奖惩与看申诉按姓名选人 | PGM:272；待开发清单第 563 条 |
| 2026-12-22 | 版本升 V0.24；第十八批 EV 段第 775 条 775-R3：运营主体公司被暂停或列入黑名单的，名下在营的店照常代交员工注册 | ENUM:238；规矩 12 |
| 2026-12-25 | 版本升 V0.25；第十八批 GG 段第 1166 条 1166-R1：`bar_commission_settlements` 加拨付项目 `component`（`bar_commission` 卡座提成、`service_share` 服务点单份额），同一（月、酒吧、所属主体、项目）只记一行；§4 拨付与清单两个端点补份额 | BSM:1139；BSM:1144；待开发清单第 1166 条 |
| 2026-12-25 | 版本升 V0.26；第十八批 GP 段第 1194 条：§4 提成月结拨付，所属主体就是这家酒吧自己结算主体的，卡座提成也不生成 | BSM:1144；待开发清单第 1194 条 |
