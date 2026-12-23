# 四类主体唯一绑定开发设计 V0.16

> 版本：V0.16 ｜ 最后更新：2026-12-22 ｜ 状态：现行开发设计
> 业务最终解释权：`business-system-map-for-operations-v0.1.html`、`platform-governance-map-for-operations-v0.1.html`、`business-enum-quick-reference-v0.1.html`。代码、迁移和接口只说明当前实现，不得覆盖三份 HTML。

文档类型：Implementation  
适用范围：商户档案、四类主体绑定，以及合同、结算、权限、看板和第三方接入对绑定的引用。

## 1. 业务定义

| 名称 | 含义 |
|---|---|
| 经营对象 | 平台内部识别的商户经营单元 |
| 运营主体 | 实际负责运营的人或公司 |
| 合同主体 | 与平台签署合同的主体 |
| 结算主体 | 实际收款、付款、开票或对账的主体 |
| 四类主体绑定 | 上述四类主体在同一经营对象下的唯一生效组合 |

业务关系遵循三条同时生效的规则：

1. 四类主体可分属不同公司，但同一经营对象下只能有一组生效绑定；合同、结算、权限、看板和第三方接入都引用同一组绑定。
2. 物理项目与运营公司是多对多协作，不是固定的“平台→项目公司→域公司→商户”行政隶属链；一个运营公司可服务多个项目，一个项目也可由多家运营公司分域负责。
3. 当前先落一个综合体，但主体及其他基础对象必须保留综合体项目归属，支持未来集团视图和跨项目汇总；项目归属不得被固定父级链替代。

酒吧股权、牌照、场地和资金分别记录。牌照登记在实际经营法律主体名下，娱乐平台公司不会因持股自动成为牌照主体；场地和资金按真实合同、内部协议或借款关系分别留痕。

## 2. 业务原则

1. 招商意向转商户时，四类主体默认可指向同一公司；后续需要拆分时，通过主体与权责配置形成新的生效关系。
2. 公司级配置只管理财务、税务和管理权三类权责；其中财务权责包括销售主体、合同主体、收款主体、收入主体、成本主体和结算主体。收款方、结算方或收入归属方变更，只能通过公司主体与权责配置办理，不得由后台普通开关或运营操作改动。财税主体调整由平台财务、税务、法务并行审核；管理权调整由顶层平台公司终审；申请人不得审批自己提交的调整；紧急调整同样不能绕过审批。
3. 调整只对生效时间之后的业务有效，不追溯改变历史合同、订单、票据和结算快照。历史迁移须另行完成移交、公司间资金结算和完整审批。
4. 合同、结算、权限、看板和第三方接入不得各存一套相互漂移的主体文本；业务必须解析同一组四类主体绑定。
5. 配置类主体档案支持存档、取消存档和审批后软删除。存档后从各处选择列表隐藏，不再被新业务选用，历史仍可查、可对账；后台“已存档内容”页展示全部已存档对象，支持按分类查阅和逐条恢复。存档或删除须填写理由；要删除须先存档，再申请删除。逐条存档属日常操作，不用审批；一次性存档超过后台配置条数，或整店、整类存档，须经审批后执行，该条数按综合体可配且须同时配置上下限。软删除不物理抹除；删前检查合同、账单、结算等占用；历史仍可查、可审计、可恢复。删除一般须由最高权限审批且申请人不得自审；持授权 U 盘密钥的最高权限本人发起时不再经过审批。

## 3. 当前数据模型与差距

### 3.1 `business_entities`

当前迁移：V005 基表 + V354 `archive_reason` 与 `entity_role` CHECK + V410 删除 `parent_entity_id` 并把 `entity_role` 白名单收窄为 `platform` / `project_company` / `management_company`（V318 的父链列已由 V410 删除，只作历史）；V432 另建 `business_entity_projects` 多对多项目关联表，主体表本身仍无 `project_id` 列。

| 当前字段 | 类型/约束 | 用途 |
|---|---|---|
| `id` | `VARCHAR(64)` PK | 工商主体标识 |
| `entity_name` | `VARCHAR(120)` NOT NULL | 主体名称 |
| `entity_role` | `VARCHAR(32)` + CHECK（V410：platform / project_company / management_company） | 当前代码角色（`PlatformService.BUSINESS_ENTITY_ROLES` 同三值） |
| `unified_social_credit_code` | `VARCHAR(128)` | 统一社会信用代码 |
| `legal_representative` | `VARCHAR(255)` | 法定代表人 |
| `bank_account_ref` | `TEXT` | 银行账户引用 |
| `status` | `VARCHAR(32)` | 当前代码状态，尚无 DB CHECK；服务只接受 `pending_admission` / `active` / `suspended` / `terminated` / `blacklisted`；建档以后改状态只走 §3.3 的申请 |
| `archive_reason` | `TEXT` | 存档/下线理由 |
| `created_at/updated_at` | `TIMESTAMPTZ` | 时间留痕 |

实现差距：

- V318 曾把 `parent_entity_id` 用作固定层级、V354 的角色白名单曾含 HTML 没有的代码值；V410 已删除该列并把白名单收为 HTML 三角色，代码按 HTML 的多对多协作关系收敛，业务读取不得据历史列推导固定行政隶属链。OpenAPI `BusinessEntityRequest.entity_role` 枚举仍是旧六值（operation / contract / settlement / invoice / payment / other），与服务白名单不一致，属契约缺口（M013-009，归 OpenAPI 契约模块处理），不得当作活闭集；同一 schema 的 `status` 枚举仍是 draft / active / suspended / archived，与服务可设五值不一致，同属契约缺口（M013-023，归 OpenAPI 契约模块处理）。
- 当前表没有 `project_id`、主体联系电话、证照附件或证照有效期字段。项目归属由 V432 `business_entity_projects` 多对多关联承载：创建主体时关联当前项目（持授权 U 盘密钥的最高权限可指定已存在项目），列表按当前项目过滤。证照、资质和保险由合规到期台账承载，不得在本文虚构这些现行列。
- HTML 的商户/运营主体业务状态为待准入、正常、暂停、终止、归档、黑名单；试运营是商户自己的经营状态，系统不记录。暂停与列入黑名单由运营部门决定。退出不立即生效，须进入按项目可配的缓冲期（上下限出厂为 30 至 60 天，出厂默认 30 天）；缓冲期内向该商户客人说明情况，并给出转到其他酒吧、客人自行取走或退款三种处理方式。公司改状态已按 §3.3 走申请与审批，暂停、列入黑名单只要运营部门同意（第十八批 EV 段第 775 条 775-R2）。当前 `status` 没有归档值，退出缓冲期闭环仍未实现。

### 3.2 `business_entity_bindings`

当前迁移：V002 基表 + V010 四类主体扩展。

| 当前字段 | 说明 |
|---|---|
| `id` | UUID 主键 |
| `source_entity_type/source_entity_id` | 通用来源对象；当前四方绑定写 `merchant`/商户 ID |
| `target_entity_type/target_entity_id` | 通用目标对象；当前四方绑定写 `business_entity`/合同主体 ID |
| `binding_type` | 当前四方绑定写 `four_party` |
| `merchant_id` | 经营对象，即商户 |
| `operation_entity_id` | 运营主体 |
| `contract_entity_id` | 合同主体 |
| `settlement_entity_id` | 结算主体 |
| `effective_from/effective_to` | 生效/失效日期 |
| `change_reason` | 变更原因 |
| `status` | 当前服务只接受 `active/inactive/suspended` |
| `created_at/updated_at` | 时间留痕 |

唯一约束 `uq_business_entity_bindings_active_merchant` 保证每个商户至多一条 `active` 记录。

当前没有 `project_id`、`binding_no`、`version`、`created_by`、`reviewed_by`、`reviewed_at`，也没有 `business_entity_binding_usages` 表。当前创建按 `effective_from` 相对北京时间当天判断：未来日期写 `inactive`，不提前同步商户三主体；已到日期写 `active` 并同步。待生效的到生效日由定时作业自动启用并同步（见 §4.1，第十八批 EV 段第 770 条 770-R1）。已有生效或未结束待生效绑定时拒绝重复；已有商户三主体不得经此接口替换。状态变更还受生效期间及财税变更守卫限制（见 §5）。完整主体权责配置审批、新旧关系切换和下游统一引用闭环仍未实现。

### 3.3 公司改状态申请 `business_entity_status_requests`

当前迁移：V979（第十八批 EV 段第 775 条 775-R2）。只记申请与结论，批准（或最高权限本人提交）才改公司状态。

| 内容 | 契约 |
|---|---|
| 申请编号 | 每张申请唯一 |
| 公司 | 必须是已存在的公司主体；同一公司同时只能有一张待审批的申请 |
| 原状态、目标状态 | 原状态取申请时的公司状态；目标状态只能是待准入、正常、暂停、终止、黑名单，且不能与原状态相同 |
| 理由 | 必填，最多 500 字 |
| 申请状态 | 待审批、已批准、已驳回、已撤回；只有待审批的能变 |
| 审批单 | 统一审批的复核单编号；最高权限本人提交即生效的为空 |
| 申请人与申请时间 | 必有 |
| 处理人与处理时间 | 批准、驳回时记作出最终结论的人；最高权限本人提交即生效的记本人；撤回的为空 |

同一迁移新增审批线「运营审核线」（`operation_review`），起点人出厂留空，由平台管理员在组织层级与审批线页按实际组织填写。没填时改成暂停、黑名单提交不了，返回 `APPROVAL_LINE_NOT_CONFIGURED`：这类单子没有直接上级主线，起点人空着就只剩申请人自己指定的那一个人，保证不了是运营部门在批。

## 4. 目标流程与当前差距

### 4.1 首次绑定

1. 建立商户档案，并绑定空间、业态、合同和经营范围。
2. 转商户时，经营对象、运营主体、合同主体、结算主体默认可指向同一公司。
3. 经适用审批生效后，下游合同、结算、权限、看板和第三方接入引用同一绑定。

当前差距：`POST /api/v1/platform/business-entity-bindings` 按生效日期创建 `active` 或待生效 `inactive` 记录，只有生效时才同步商户三主体；待生效记录不是审批草稿，尚无完整草稿、审批和复核流程。到生效日（北京日）由 `BusinessEntityBindingActivationJob` 逐家商户自动启用并写入商户档案（第十八批 EV 段第 770 条 770-R1；开关 `governance.entity-binding-activation.scheduled.enabled`，生产开启，每 5 分钟一轮，周期键 `governance.entity-binding-activation.scheduled.cron`）。到日时商户已存档或已删除、三个主体有不在用的、运营主体不合规矩 63，或与商户档案现有主体不一致（须走财税权责变更审核）的，保持待生效，之后每轮再试，一家没成不影响别家。

### 4.2 主体或权责调整

1. 发起主体与权责配置调整，记录原因、生效时间和变更前后内容。
2. 财务、税务和管理权按 HTML 约束配置；财务权责包括销售、合同、收款、收入、成本和结算主体，不得由后台普通开关或运营操作改变收款方、结算方或收入归属方。财税主体走财务、税务、法务并行审核；管理权走顶层平台公司终审；提交人不得自审，紧急调整同样不能绕过审批。
3. 审批后只影响生效时间之后的新业务；历史合同、订单、票据、结算和快照保持原值。
4. 下游新业务切到新绑定，历史引用继续可追溯。

当前差距：`POST /api/v1/platform/business-entity-bindings/{id}/change` 只接受状态动作并校验生效期间；生效中绑定不得直接停用或暂停，已结束期间不得重开，未到生效日不得启用或结束。该接口不能提交新的三主体组合，也没有上述审批链和历史版本切换；待生效的绑定到生效日由系统自动启用（见 §4.1），没能自动启用的可在这里启用，会写明原因。

### 4.3 准入与引用

| 场景 | HTML 业务动作 | 当前实现状态 |
|---|---|---|
| 无生效绑定 | 不得让合同、结算、权限、看板或第三方接入各自绕开统一绑定 | 尚无统一下游强制引用闭环 |
| 合同主体与绑定不一致 | 业务必须引用同一组绑定 | 合同主体列与 active binding 无强制一致校验 |
| 结算主体调整 | 走公司主体与权责配置审批，只影响未来业务 | 当前绑定状态接口不承载主体调整 |
| 公司暂停、终止、列入黑名单或待准入 | 暂停与列入黑名单由运营部门决定（ENUM「商户/运营主体状态」） | 不能再用于新建商户、新建或启用绑定、起草合同（含招商签约）与到日自动启用，返回 `BUSINESS_ENTITY_NOT_ACTIVE`；名下在营的店照常营业，代交员工注册、酒吧分配规则、照已批准的供应合同下采购单与送审、退款责任主体都不核公司在用，新签供应合同仍核（第十八批 EV 段第 775 条 775-R3，规矩 12）。名下还有在营的店时不能改成终止 |
| 主体档案存档/删除 | 存档后不再出现在选择列表且不得用于新业务；“已存档内容”页按分类查阅并可逐条恢复；填理由；删除前先存档；逐条存档免审，超过可配条数或整店、整类存档须审批；占用检查、历史保留；删除一般须最高权限审批且申请人不得自审，持授权 U 盘密钥的最高权限本人发起时免审 | `business_entities` 有 `archive_reason`，完整存档/删除流程未在当前接口落地 |

## 5. 当前 API

| API | 方法 | 当前能力 |
|---|---|---|
| `/api/v1/platform/business-entities` | GET | 真分页查询主体档案 |
| `/api/v1/platform/business-entities` | POST | 创建主体档案 |
| `/api/v1/platform/business-entities/{entity_id}` | PUT | 改公司名称、统一社会信用代码、法定代表人、银行账户，理由必填，提交即生效；角色与状态不在这里改（第十八批 EV 段第 775 条 775-R1） |
| `/api/v1/platform/business-entities/{entity_id}/shops-in-use` | GET | 名下有没有在营的店与店名；本人可触及综合体以外的只报家数 |
| `/api/v1/platform/business-entities/{entity_id}/status-requests` | POST | 申请改公司状态。暂停、黑名单只要运营审核线同意（须指定这条线的最终审批人；这条线没配起点人返回 `APPROVAL_LINE_NOT_CONFIGURED`，指定的人不在线上返回 `FINAL_APPROVER_NOT_IN_CHAIN`），其余目标状态由申请人直接上级批，最高权限本人提交即生效；已有待审批的申请返回 `BUSINESS_ENTITY_STATUS_REQUEST_PENDING`，改成终止而名下还有在营的店返回 `BUSINESS_ENTITY_IN_USE`，批准时再核一次 |
| `/api/v1/platform/business-entities/status-requests` | GET | 真分页查询改状态申请，新的在前，待审批的带当前等谁批 |
| `/api/v1/platform/business-entities/status-requests/{request_id}/withdraw` | POST | 申请人本人或最高权限撤回待审批的申请，审批人那边的复核单一并撤掉；不是本人返回 `BUSINESS_ENTITY_STATUS_REQUEST_NOT_REQUESTER`，已有结论返回 `BUSINESS_ENTITY_STATUS_REQUEST_NOT_WITHDRAWABLE` |
| `/api/v1/platform/business-entities/{entity_id}/projects` | POST | 为主体追加项目关联（须平台范围且由持授权 U 盘密钥的最高权限执行） |
| `/api/v1/platform/business-entity-bindings` | GET | 真分页查询四类主体绑定 |
| `/api/v1/platform/business-entity-bindings` | POST | 未来 `effective_from` 写 `inactive` 且不提前同步商户三主体；已到日期写 `active` 并同步。已有 `active` 或 `inactive` 且 `effective_to` 为空的绑定返回 `ACTIVE_BINDING_EXISTS`；替换商户既有三主体返回 `BINDING_FINANCIAL_CHANGE_REQUIRES_REVIEW`；商户合作方式不是自营（含未定）而运营主体是平台自己的公司（城市项目公司、娱乐平台、游乐、传媒、中央餐饮）的返回 `MERCHANT_OPERATION_ENTITY_NOT_ALLOWED`（规矩 63，第十八批 DQ 段第 716 条 716-R3a，`MerchantOperationEntityGate`）；三个主体有不在用的返回 `BUSINESS_ENTITY_NOT_ACTIVE`（775-R3） |
| `/api/v1/platform/business-entity-bindings/{id}/change` | POST | 接受 active、inactive、suspended 并必填原因；已结束期间返回 `BINDING_PERIOD_ENDED`，生效中绑定停用/暂停返回 `BINDING_FINANCIAL_CHANGE_REQUIRES_REVIEW`，未到生效日返回 `BINDING_NOT_EFFECTIVE`。启用还检查商户、三主体、未完成绑定槽位及既有财税主体不被替换，以及非自营（含未定）商户的运营主体不是平台自己的公司（`MERCHANT_OPERATION_ENTITY_NOT_ALLOWED`，716-R3a）、三个主体都在用（`BUSINESS_ENTITY_NOT_ACTIVE`，775-R3） |

当前不存在 `/active?businessObjectId=` 和 `/{id}/usages` 两条接口；公司主体可新建、改资料、申请改状态，没有存档与删除接口。文档不得调用不存在的端点。

## 6. 权限与留痕

| 动作 | 当前权限 | 业务要求/差距 |
|---|---|---|
| 查看主体和绑定 | `entity.binding.view` | 只能在授权范围查看；敏感页及导出适用统一审批、暗纹和留痕规则 |
| 创建主体或改变绑定状态 | `entity.binding.manage` | 当前权限为高风险且 requires approval，但服务未实现主体权责配置的完整业务审批链 |
| 改公司资料、申请或撤回改状态 | `entity.binding.manage` | 范围按公司所关联的综合体判，平台管理员与最高权限不限。改资料留痕 `business_entity.updated`，记改了哪几项与理由，并记名称、统一社会信用代码、法定代表人改前改后的值（`before`、`after`），银行账户只记已改、不记值；改状态留痕 `business_entity.status_change.requested`、`approved`、`rejected`、`withdrawn`。撤回只许申请人本人或最高权限 |
| 到生效日自动启用绑定 | 系统作业 | 与人工启用同一留痕 `entity_binding.changed`，标明是定时启用 |
| 导出 | 统一导出授权 | 查看权不自动包含导出权；逐次留痕、文件加密码、页面及文件带暗纹 |

## 7. 验收检查

| 检查 | 通过条件 |
|---|---|
| 唯一绑定 | 同一商户不能同时存在两条 active 绑定 |
| 同源引用 | 合同、结算、权限、看板和第三方接入解析同一绑定，不接受各自覆盖主体 |
| 默认与拆分 | 转商户时可默认同公司；拆分须走主体与权责配置审批 |
| 项目归属 | 主体及其他基础对象保留综合体项目归属；运营公司与物理项目按多对多协作，不从固定父级链推断 |
| 未来生效 | 调整不回写历史合同、订单、票据、结算和快照 |
| 主体权责 | 公司级只配置财务、税务、管理权；财务六类主体完整，收款方、结算方、收入归属方不得由普通开关或运营操作改动 |
| 审批分离 | 财税三线并审、管理权终审、申请人不得自审，紧急调整同样不能绕过审批 |
| 存档删除 | 存档后从选择列表隐藏且不再用于新业务；“已存档内容”页可按分类查阅并逐条恢复；填理由；删除前先存档；逐条存档免审，超过后台可配条数或整店、整类存档须审批，条数按综合体可配并有上下限；先查占用、历史可查；删除不物理抹除，一般须最高权限审批且申请人不得自审；持授权 U 盘密钥的最高权限本人发起时免审 |
| 退出缓冲 | 状态词表完整；退出缓冲按项目可配，默认与上下限准确，期间向客人说明并提供三种处理方式 |
| 实现诚实 | 当前不存在的字段、状态、表、端点和审批链明确标为差距 |

## 8. 依据

- PGM「物理项目与运营公司：多对多协作，不是固定隶属层级」
- PGM「管理商户、运营主体、联系人、合作方式和业务范围」
- `platform-governance-map-for-operations-v0.1.html` 商户档案段的四类主体唯一绑定与主体权责配置条款
- PGM「酒吧股权、牌照、场地和资金必须分别记录」
- BSM「配置数据可以存档、也可以删除（删除要审批）」
- ENUM「四类主体」「经营主体关系」「商户/运营主体状态」
- 当前实现：V002、V005、V010、V318、V354、V410（删父链、角色三值）、V432（主体项目关联）、V979（公司改状态申请与运营审核线）；`PlatformController`、`PlatformService`、`JdbcPlatformRepository`、`BusinessEntityMaintenanceController`、`BusinessEntityMaintenanceService`、`BusinessEntityBindingActivationJob`、`MerchantOperationEntityGate`
