# 应收应付台账开发设计 V0.32

> 版本：V0.32 ｜ 最后更新：2026-12-25（第十八批 GT 段：§14.2 营业额抽成的回流营业额按合同所在综合体取。第十八批 GY 段第 1240 条：`pass_unverified_attribution` 净额为负时挂 receivable。第十八批 GP 段第 1194 条：派驻人员所属公司就是酒吧自己结算公司的，`dispatch_commission_transfer` 不写。第十八批 GM 段：§14.2 营业额抽成只从合同页出账，应收来源改为 `contract_rent`。第十八批 GH 段：§14.4 物业费按合同计租面积、按天按段算；没按约定回传的月份怎么计租、跨期退款冲抽成租金封顶改准。第十八批 GF 段：§6.5 补全是自收单据的费率追溯不用登记对方结清。第十八批 GG 段第 1166 条：`bar_payroll_transfer` 加派驻人员服务点单份额的月结拨付。第十八批 GD 段：§14.4 物业费单价改按版本取，账单记所用版本。第十八批 FH 段写明通票送酒、内部价券出账日前到期日为空。第十八批 FK 段：§6.4 客人在线到账的内部核算行来源编号记付款单号。第十八批 FG 段更新盘点差异落地列：加清点时刻、去掉批次号。第十八批 ED 段补 `bar_deposit_refund` 来源与收银台当场退的例外。第十八批 FF 段第 889 条：加 `former_payer_transfer` 来源。第十八批 FL 段第 862 条：P0-B 红冲补连续补录的底数行。第十八批 EA 段更新两类跨主体拨付、赠饮及内部价券追溯付款时点。第十八批 DZ 段更新离职员工应收来源。第十八批 DU 段：`single_bar_service_fee` 计费月与所用服务费版本对美团、抖音回流带客人付款时刻的单按那一刻，补渠道晚到的作废重开与补收行，`single_bar_service_fee_adjustments` 补 `refund_carried_cent`、`late_carried_cent` 说明；第十八批 DT 段：`pass_domain_direct_settlement` 显示名改「通票指定店代付」、含「其他」商户档案主管公司代付回收，组合通票往来的「其他」行按主管公司分；第十八批 BK 段：§6D.3 补库存差异过账范围与台账项目归属；第十八批 AV 段：`compensation_fulfillment`、`compensation_fulfillment_recovery` 会计期间改按提供方营业日定月；第十八批 AL 段：§4.3 F-OPS-07 补更正，锁定后补录审批改走统一审批；第十八批 AI 段补 `pass_domain_share`、`pass_domain_direct_settlement`、`pass_unverified_attribution` 来源，`single_bar_service_fee` 计费月改按该酒吧营业日；第九批补 `saved_bottle_remedy`、`saved_bottle_remedy_recovery` 来源；第八批补 `compensation_fulfillment`、`compensation_fulfillment_recovery`、`single_bar_service_fee`、`ticket_distribution_recovery` 来源）｜ 覆盖迁移基线：见各小节迁移号（最新 V124）｜ 状态：现行
> 新功能承接见 docs/v099-v124-feature-implementation-and-acceptance-spec-v0.1.md
> <!-- 文档goalP3(2026-06-20)：补版本/日期/覆盖迁移头，未改正文 -->

> **✅ R7 复审上修标注（2026-06-19，只读核验真实迁移/代码后回填）**
> R5 横幅原标注的"日结锁定补录审批零落地"已在本会话 P0 实现并落库（V069），以下上修；盘点/报损对账、聚合口径财务复核保持开放。
> - **日结锁定 + 补录审批 + 六源汇总已落地（V069）**：`ar_ap_items` 补 `locked_day_close_id`（指向 `finance_daily_closes`），新建 `ar_ap_adjustments`（`locked_day_close_id` + `approval_status` 三态 `pending/approved/rejected`）——锁定后直接改影响金额被硬拦截，须走补录审批通过后方可补录并留痕；新建日结六源汇总表 `finance_daily_close_sources`（`source_stream` 六源 CHECK + `uq_fdcs_close_source` 唯一键），日结金额来自真实多源流水汇总，不再是空壳。退款联动 `ar_ap` + `revenue.net`（V079/V078 口径）。
> - **聚合口径**：T7 六源与 `revenue.net`（= 自营售票实付 + 酒吧实收 − 退款，bar 仅取 `bar_bill_settlements` 现场消费实收）口径已定稿、日切可配；通票收入业态拆分另设展示口径 `revenue.ticket_bar_share/ticket_amusement_share`(V078)，不并入 net。
> - **盘点/报损对账已收口（V108，2026-06-24 复核）**：stocktake/inventory_variance 表 + 服务（createStocktake/recordVariance/reviewVariance）+ 端点 + FinanceService 入账已落地（见 §6D），库存差异→AR/AP 链条贯通。聚合口径最终值仍待财务复核确认（草案见 `r5-aggregation-metrics-draft-20260618.md`）。
> - **验收口径（已正式）**：锁定日结后直接改影响金额被拒，走上级审批通过后方可补录并留痕；日结金额来自真实多源流水汇总。

文档类型：Implementation  
适用范围：P0 财务经营子域。  
上游口径：`finance-settlement-product-prd-v0.1.md`、`p0-implementation-task-list.md`、`pm-critic-and-acceptance-criteria-20260610.md`。  
目标：把“P0 完整应收应付台账”从产品口径落成可编码、可验收、可审计的数据模型和流程。

## 1. 定位

P0 不替代正式财务软件的总账、凭证、报税和复杂税票自动化。P0 必须把综合体经营事实整理成内部可追款、可付款、可复核、可追溯的台账。

应收应付台账覆盖：

| 类型 | 示例 | P0 处理 |
|---|---|---|
| 应收 | 租金、物业费（固定单价×面积，公摊/CAM 分摊已废止 F-OPS-08）、能源费、保证金、渠道应收、商户分成应收 | 生成台账、收款状态、账龄、附件、调整留痕 |
| 应付 | 供应商货款、服务商结算、渠道应付、商户分成应付、退款责任款项 | 生成台账、付款状态、账龄、附件、调整留痕 |
| 员工提成/内部薪酬依据 | 卡座销售提成、授权员工业务提成 | P0 生成可复核应付或内部薪酬台账；工资发放、个税和复杂绩效后置 |
| 差异 | 对账差异、库存差异影响金额、退款异常、第三方回流不一致 | 先进入差异复核，不得直接改锁定日结 |
| 内部核算 | 平台自营酒吧/游乐内部经营成本和收入归集 | 形成内部核算台账，不等同外部付款 |

## 2. P0 非范围

| 不做 | 原因 | 后续 |
|---|---|---|
| 商户账单门户、催缴和费用异议自助处理 | P0 先保证内部财务台账准确 | P1 |
| 总账凭证、税务申报、发票全自动开具 | 需要财务软件或税控系统边界 | P1/P2 或外部系统 |
| 复杂公式规则引擎 | 先支持模板化固定费、分成、服务费和手工调整 | P1 |
| 自动密码/密钥轮换系统 | P0 已定为人工台账 + 到期提醒 + Runbook | P1/P2 |

## 3. 核心对象

| 对象 | 说明 |
|---|---|
| `ar_ap_items` | 应收应付主台账，一条记录对应一笔待收/待付/内部核算事项 |
| `ar_ap_item_sources` | 来源明细，可关联合同、订单、核销、退款、采购、库存差异、人工调整 |
| `ar_ap_payments` | 收款/付款登记，可支持部分收付款 |
| `ar_ap_adjustments` | 调整、冲正、减免、坏账、补录申请 |
| `ar_ap_attachments` | 合同、发票、付款凭证、对账单、差异说明等附件 |
| `ar_ap_audit_logs` | 金额、状态、主体、附件、调整等审计记录 |

## 4. 表设计建议

### 4.1 `ar_ap_items`

| 字段 | 类型 | 必填 | 说明 |
|---|---|---|---|
| `id` | uuid | 是 | 主键 |
| `project_id` | uuid | 是 | 综合体项目 |
| `item_no` | varchar | 是 | 台账编号，唯一 |
| `direction` | enum | 是 | `receivable` 应收、`payable` 应付、`internal_accounting` 内部核算 |
| `business_entity_binding_id` | uuid | 是 | 四类主体绑定关系，见 `business-entity-binding-development-design-v0.1.md` |
| `responsible_subject_id` | uuid | 是 | 责任主体 |
| `settlement_subject_id` | uuid | 是 | 收付款主体 |
| `counterparty_subject_id` | uuid | 否 | 对方主体 |
| `amount_total` | bigint | 是 | 总金额，单位分 |
| `amount_paid` | bigint | 是 | 已收/已付金额，单位分 |
| `amount_unpaid` | bigint | 是 | 未收/未付金额，单位分 |
| `currency` | varchar | 是 | 默认 `CNY` |
| `due_date` | date | 是 | 到期日。通票送酒、按月结的内部价券与发生时入账的商户费用，挂账后到出账日之前为空，由每日出账在出账日补定（第十八批 FH 段第 839 条） |
| `aging_days` | int | 是 | 按未收/未付余额计算 |
| `status` | enum | 是 | 见 §5 |
| `source_type` | enum | 是 | `contract_fee`、`order`、`verification`、`refund`、`purchase`、`inventory_difference`、`employee_commission`、`manual_adjustment`、`third_party_reconciliation`、`pass_drink_settlement`（通票免费酒水平台↔酒吧结算，F-TXN-03 piece③b）、`dispatch_commission_transfer`（CG-07 派驻/营销人员提成由酒吧按月拨付人员所属主体的内部结算应付：direction=payable、counterparty=所属主体、merchant=酒吧、source_id=`bar_commission_settlements.id`、会计期间=该月、到期按该来源的已批指派、项目异议期及银行工作日推算；由 `StaffService.closeCommissionSettlement` 追加写入，同（月, 酒吧, 主体）不重复；提成计提本身不再写 `employee_commission` 逐单应付；所属主体就是酒吧自己结算主体的不写，重结差额与费率追溯也不写，第十八批 GP 段第 1194 条）、`bar_payroll_transfer`（第六批：酒吧小费/服务费月结分配跨主体拨付，按 allocation 逐条写入：正额 direction=payable、负额（退款差额）单列 direction=receivable，counterparty=人员所属主体、merchant=酒吧、source_id=`bar_payroll_allocations.id`、会计期间=该月、到期按该来源的已批指派、项目异议期及银行工作日推算；由 `BarPayrollAllocationService.close` 追加写入，发薪主体即酒吧结算主体时不写、不轧差；派驻人员服务点单份额的月结拨付也用本来源：一家酒吧、一个所属主体、一个月一笔，source_id=`bar_commission_settlements.id`、款项名「派驻服务点单份额拨付」，由 `StaffService.closeCommissionSettlement` 写入，所属主体就是酒吧自己结算主体的不写，第十八批 GG 段第 1166 条）、`former_payer_transfer`（原公司报酬往来，第十八批 FF 段第 889 条，迁移 V978：员工换了发薪公司后，新公司工资单替原公司扣回或补发提成、小费、服务费的，工资单定格时按原公司、按方向各写一笔，扣回的 direction=payable、补发的 direction=receivable，counterparty=原公司、project 与 merchant 取该工资单、source_id=工资单编号加原公司散列、逐笔来源为该工资单、会计期间=工资所属月，到期按该来源的已批指派推算并固化；由 `FormerPayer.book` 写入，不轧差；只有当时由另一家公司的工资单发过这笔钱的才算换公司）、`compensation_fulfillment`（FS-012 补偿新增履约结算：全园故障／场次提前结束完整补偿补发的权益每次实际履约，按履约时内部结算价目录生效价锁价，由补偿批次承担主体对实际提供方写 direction=payable、counterparty=提供方商户、merchant 不填（承担方是批次承担主体而非任一商户，承担主体记在履约行上）、project=批次项目、source_id=`amusement_compensation_fulfillments.id`、会计期间=履约时刻所属提供方营业日的月（提供方是酒吧按该酒吧，否则按综合体；付账日推算的义务月同此，第十八批 AV 段 262-R1）、到期日按该钱路财务指定付账日、次月出账日起的异议期与银行工作日推算并固化（`internal_payable_schedules`，同 FS-021-R4）；零元、无内部结算价或提供方即承担主体时不写；该次核销冲正时按 V344 追加严格取反的冲正行；由 `AmusementCompensationFulfillmentAdapter` 追加写入）、`compensation_fulfillment_recovery`（操作员裁决 2026-10-19 第二轮第 5 条「已付部分另挂追收」：补偿应付已付部分在该次核销撤销后，原行不动、按 V344 追加严格取反的冲正行与承接已付部分的重述行（已结清），并对提供方写 direction=receivable、counterparty=提供方商户、merchant 不填、project=批次项目、source_id=该次冲正行 id（幂等键）、会计期间=撤销时刻所属提供方营业日的月（同上，第十八批 AV 段 262-R1）、到期日按该钱路财务指定付账日规则推算并固化（`internal_payable_schedules`）；全部未付时只追加冲正行、不挂追收；经统一回写点 `settleArApItem` 收回；由 `AmusementCompensationFulfillmentAdapter` 追加写入）、`single_bar_service_fee`（FS-013 单一酒吧门票综合服务费：出票时逐票锁定计费基数（订单客人实付按张均分）与费率/固定额、计费月＝付款成功时刻所属该酒吧营业日的月（第十八批 AI 段 213-R1，BSM:1682；第十八批 DU 段第 513 条起美团、抖音回流带客人付款时刻的单按那一刻，所用服务费版本同取那一刻生效的）、该月首张票锁定月度封顶；月结过账时按 min(Σ未退票逐票费, 锁定封顶) 写 direction=receivable、counterparty=酒吧、project=计费月锁定的售票项目、source_id=`single_bar_service_fee_months.id`，与票款应付分别收付不轧差；整张退款成功回原计费月重算，只登记台账未覆盖差额：先对原应收未收部分追加冲正行＋重述行（会计期间＝当前账期，即当前时刻所属该酒吧营业日的月），超出部分写 direction=payable 应退（source_id=退款单 id），差额记录见 `single_bar_service_fee_adjustments`；由 `SettlementPostingService.postBill` 与 `SingleBarServiceFeeService` 写入；第十八批 DH 段第 395 条 SVC-R2、SVC-R5 起门票综合服务费追溯另有三种行：追溯补收与作废重开（已出账没付的原应收作废、按追溯后总额重开一张，部分付的只搬没付部分；已付清的另挂补收；`single_bar_service_fee_adjustments` 的 supplement_item_id、reopened_cent）、追溯应退（调低冲不完的部分，retro_due_item_id），以及之后整张退票时补收或重开里已付的追溯部分「追溯冲回」（`SingleBarServiceFeeService.reverseRetro` 经 `RetroLedger.postReversal`）；冲减时写冲正行与重述行，重述行抄一份原付款时点（`internal_payable_schedules`），付款日与异议截止用原来的（`SingleBarServiceFeeService.cut`）；第十八批 DU 段第 513 条起另有渠道晚到行：回流单按客人付款时刻落进已过账的计费月、月额因此增加的，原月应收还有没付的作废重开（连这笔，只管没付的部分），付清的另挂补收（`SBF-WD-`，source_id＝调整编号，会计期间与付账日按收到那个月；`single_bar_service_fee_adjustments` 的 supplement_item_id、reopened_cent，`SingleBarServiceFeeLateArrival`）；`single_bar_service_fee_adjustments.refund_carried_cent`（第 517 条，跨月整张退票的原锁定费部分）与 `late_carried_cent`（第 513 条，晚到增加的部分）只供分红、主体收入与利润改计到 accounting_period 那个月单列，不另写台账行）、`ticket_distribution_recovery`（FS-021-R1/R2 通票分账追收：结算明细负额（含原月已结付后撤销核销的单列追收明细）过账为 direction=receivable、counterparty=酒吧、source_id=结算明细 id，不与应付轧差；到期日按该钱路财务指定付账日推算并固化（`internal_payable_schedules`）；由 `SettlementPostingService.postBill` 写入）、`pass_domain_share`（第十八批 AI 段 214-R1「通票域间份额」：结算单过账时按业态份额行 `settlement_bill_format_shares.inter_entity_net_cent` 挂娱乐平台公司与该业态归属主体（游乐公司、传媒公司、城市项目公司；第十八批 DT 段第 504 条起另含「其他」商户档案主管公司）之间的往来，正额 direction=payable、负额 receivable，counterparty=归属主体、project=结算单项目、source_id=结算单 id 与业态拼接（「其他」再拼主管公司）（原月已过账后撤销的追收取 `recovery_net_cent`、加 rcv 后缀）；到期日按该钱路财务指定付账日推算并固化（`internal_payable_schedules`）；由 `SettlementPostingService.postBill` 写入）、`pass_domain_direct_settlement`（同 214-R1「通票指定店代付」，第十八批 DT 段第 525 条起改为此名：餐饮、零售业态行与「其他」行（主管公司就是娱乐平台公司的不挂）按内部结算价应直付额 `internal_settled_cent`（追收取 `recovery_internal_settled_cent`、加 rcv 后缀），娱乐平台公司代城市项目公司或「其他」商户档案主管公司直付商户，正额 receivable、负额 payable，与域间份额分笔不轧差）、`pass_unverified_attribution`（214-R2「通票到期未核销归属」：业态份额行 `unverified_net_cent` 正额 payable、负额 receivable（已结付的份额后来又被用掉，第十八批 GY 段第 1240 条），source_id 加 ue 后缀；这三条钱路过账时没有已生效付账日规则即整单 409 `PAY_DAY_NOT_CONFIGURED`，有金额而归属主体未定即整单 409 `SETTLEMENT_DOMAIN_ENTITY_MISSING`）、`saved_bottle_remedy`（FS-017 存酒作废后对客补存/赔付形成的经营损失：BSM L1072「由原门店承担的作废酒品价值按内部结算价计入该酒吧的经营损失」「补酒成本计入该酒吧的经营损失」，direction=payable（internal_accounting）、counterparty=承担方主体（bearer_type=original_merchant 为原门店、platform_company 为接收后的娱乐平台公司）、merchant=原门店承担时挂原门店、source_id=`saved_bottle_remedies.id`；由 `InventoryService` 在补存登记 / 赔付结案（实物或赔款实际交付）时经 `FinanceService.postSavedBottleRemedyLoss`→`persistDerivedArApItem` 写入，第九批）、`saved_bottle_remedy_recovery`（FS-017 平台垫付后向原门店的追收：BSM L1072 ④「原店应承担的替代赔付费用，仍由原门店承担，该娱乐平台公司可经审批先垫付并向原门店追收」，direction=receivable、counterparty=原门店、source_id=`saved_bottle_remedies.id`；由平台垫付审批 + 对客结案后经 `FinanceService.postSavedBottleRemedyRecovery` 写入，经统一回写点 `settleArApItem` 结清时回写 `saved_bottle_remedies.recovery_status=recovered`，第九批）、`staff_bar_recovery`（离职员工酒吧收入追收：酒吧普通提成、负额服务费和小费经离职结算仍未收足的员工应收，员工换过发薪公司的记在原公司名下，按原来源扣除已收、已挂金额，后续新增部分另记，不走追溯专用坏账入口）、`staff_retro_recovery`（第十八批 DH 段第 395 条 EC-R2、EC-R10 离职员工提成追收：卡座提成追溯扣回在离职结算里扣不完、或执行时已办完离职结算的，记 direction=receivable、往来对方＝员工、merchant_id 空、source_id＝工资单编号:散列，逐笔来源 `staff_commission_ledger`，到期为下一付账日，款项名「离职员工某某的提成（卡座提成费率追溯追收）」，由 `CommissionRetroRecovery.bookReceivables` 写入，原账单作废时 `cancelReceivable` 取消未收部分；财务「转坏账」追加冲正行 `arap_rux_` 与重述行 `arap_rus_`、逐笔来源 `staff_retro_uncollectible`，每次一行记进 `staff_retro_bad_debts`（V777），最高权限撤销追加 `arap_rvx_`／`arap_rvs_`（`CommissionRetroRecovery.writeOff`、`revokeWriteOff`）；可只转一部分，不审批，已被日结锁定的也直接转、只追加不改锁定金额）、`bar_deposit_refund`（订台定金达标退回，direction=payable、counterparty=客人、source_id＝订台号，由 `FinanceBarReceivableLedgerService.createDepositRefundPayable` 写入；财务原路办理先走付款确认，经统一回写点 `settleArApItem` 结清；现金付的可由收银台当场退，第十八批 ED 段第 641 条：当班收银登记、另一人确认后以现金结清，不走付款确认，已发起付款确认或所属营业日已日结锁定的不能由收银台退）、`purchase_inbound`（采购入库确认形成的供应商应付，CG-10，2026-10-17）、`dealer_order`（经销订单应收，CG-11b：审核通过通知付款时建、到账核验回写、尾款逾期置 overdue、取消置 cancelled；CG-11c 退货验收后按退货金额同单冲减 `amount_cent` 与 `unpaid_amount_cent`（不跨订单抵扣，冲至 0 置 settled），超出未收货款的部分走退款不动台账；权威集合见 `FinanceService.SOURCE_TYPES`） |
| `source_id` | uuid/varchar | 否 | 来源对象 |
| `contract_id` | uuid | 否 | 关联合同 |
| `space_id` | uuid | 否 | 关联铺位/点位/区域 |
| `merchant_id` | uuid | 否 | 关联商户 |
| `description` | text | 否 | 摘要 |
| `display_label` | varchar | 否 | 款项中文名（第十八批 DH 段第 395 条，V772）：结算配置追溯差额行写「原款项名（某费追溯补付／追溯追收／追溯冲回）」，由 `RetroLedger` 写入；空＝按来源类型取名。台账列表凭证格下与详情「款项名称」显示（`ArApItemRecord.displayLabel`、`JdbcFinanceRepository.appendArApItem`） |
| `created_by` | uuid | 是 | 创建人 |
| `created_at` | timestamp | 是 | 创建时间 |
| `updated_at` | timestamp | 是 | 更新时间 |
| `locked_day_close_id` | uuid | 否 | 已纳入锁定日结时写入 |
| `deleted_at` | timestamp | 否 | 软删除 |

### 4.2 `ar_ap_payments`

| 字段 | 类型 | 必填 | 说明 |
|---|---|---|---|
| `id` | uuid | 是 | 主键 |
| `ar_ap_item_id` | uuid | 是 | 台账 |
| `payment_direction` | enum | 是 | `inbound`、`outbound` |
| `amount` | bigint | 是 | 金额，单位分 |
| `payment_channel` | enum | 是 | 聚合支付、现金、POS、银行转账、第三方渠道、其他 |
| `paid_at` | timestamp | 是 | 实际收付款时间 |
| `operator_id` | uuid | 是 | 登记人 |
| `attachment_id` | uuid | 否 | 凭证 |
| `note` | text | 否 | 说明 |

### 4.3 `ar_ap_adjustments`

| 字段 | 类型 | 必填 | 说明 |
|---|---|---|---|
| `id` | uuid | 是 | 主键 |
| `ar_ap_item_id` | uuid | 是 | 台账 |
| `adjustment_type` | enum | 是 | `increase`、`decrease`、`write_off`、`reversal`、`bad_debt`、`manual_correction` |
| `amount_delta` | bigint | 是 | 调整金额，可正可负 |
| `reason` | text | 是 | 调整原因 |
| `approval_status` | enum | 是 | `draft`、`pending_review`、`approved`、`rejected`、`cancelled` |
| `reviewer_id` | uuid | 否 | 复核人 |
| `reviewed_at` | timestamp | 否 | 复核时间 |
| `created_by` | uuid | 是 | 创建人 |

> **✅ 已实现修复（F-OPS-07，2026-06-22，已在 .160 编译通过）**：补录/调整审批 `decideAdjustment`（finance 域唯一涉资金审批链）落地**职责分离（SoD）**——审批人 `approver`（写入 `reviewer_id`）**不得等于**发起人 `requested_by`（`created_by`），**自审自批抛 `SELF_APPROVAL_FORBIDDEN`**。与 §7「发起调整 / 审批调整」分属不同权限、§8 反模式「日结锁定后直接改金额→走调整/冲正审批」一致：影响金额的调整必须经第二人复核，发起人不能给自己的调整单放行。**第十八批 AL 段第 245 条 245-R1 更正（2026-11-15）**：`decideAdjustment` 与旧审批接口已删，锁定后补录提交即进统一审批（动作类型 `finance.locked_backfill.review`），审批结论由 `FinanceService.lockedBackfillDecided` 回写；职责分离改由统一审批承担——申请人不能审批自己发起的复核单，补录责任人登记为直接受益人、不得审批（均 403 `SUPERVISOR_SELF_REVIEW_FORBIDDEN`），不再抛 `SELF_APPROVAL_FORBIDDEN`；批准人写 `approved_by`（终审或驳回节点审批人）。详见 `finance-settlement-product-prd-v0.1.md` §5.4。

| 状态 | 含义 | 可进入条件 |
|---|---|---|
| `draft` | 草稿 | 人工创建未提交 |
| `pending_confirm` | 待确认 | 来源数据齐全，等待财务确认 |
| `pending_collection` | 待收款 | 应收已确认且未全额收款 |
| `pending_payment` | 待付款 | 应付已确认且未全额付款 |
| `partial_paid` | 部分收/付款 | 已登记部分收付款 |
| `settled` | 已结清 | 未收/未付余额为 0 |
| `in_dispute` | 有差异/争议 | 对账、合同、主体或金额异常 |
| `pending_adjustment_review` | 调整待复核 | 影响金额的调整已提交 |
| `written_off` | 已核销/坏账 | 经审批核销 |
| `cancelled` | 已取消 | 误建或来源撤销 |

硬规则：

1. `amount_unpaid = amount_total - amount_paid + approved_adjustments`，不得由前端手工输入。
2. 已锁定日结关联的台账不得直接改金额，只能走 `ar_ap_adjustments`；**审批通过也不改原行**，一律红冲（原行不动 + 冲正行 + 重述行，见下方 P0-B）。
3. 缺少 `business_entity_binding_id`、`settlement_subject_id`、`due_date`、`amount_total` 时不得进入确认态（还没到出账日的通票送酒、内部价券与发生时入账的商户费用，到期日按上文留空）。
4. 同一 `source_type + source_id + direction` 默认不得重复生成，重复必须走调整或冲正。

> **✅ 已实现修复（F-OPS-01 / F-OPS-09，2026-06-22，已在 .160 编译通过）**：
> - **F-OPS-01 运行期权威台账 append-only（`delete_only` 口径）**：`ar_ap_items` 纳入 append-only 保护，但口径为 **`delete_only`——仅禁物理 `DELETE`，保留合法 `UPDATE`** 供 `amount_paid`/`amount_unpaid`/`status` 等收付款回写（与硬规则 1 的余额公式、§5 状态机流转一致）。**金额修正一律走冲正分录**（`ar_ap_adjustments`，§4.3 `reversal`/`manual_correction`），不得物理删除原行重建。即：台账行只增不删、状态/已收付金额可合法 UPDATE 回写、金额修正走调整冲正。
> **✅ 已实现修复（P0-B 资金台账 append-only 破防 · 红冲，2026-07-28，迁移 V344）**：**锁定后补录审批通过不再改写原行金额**，改为红字冲销三行制——
> ① 原行**永久不动**（金额与其所属封账经营日都留在原样，事后可逐笔复核）；
> ② 追加一条**冲正行**：原行 `amount_cent` / `paid_amount_cent` / `unpaid_amount_cent` 三列的**严格取反**，状态 `reversed`（已红冲）；
> ③ 追加一条**重述行**：金额 = 原额 + 补录额，已收付部分原样承接，未收付部分随之重算。
> 同一台账再补录的（第十八批 FL 段第 862 条），①～③ 里的「原行」取当前有效的那条重述行（`LockedBackfillCurrentItem` 从补录单所指的原行沿 `origin_item_id` 逐级加锁找到），派生行因此逐级回指；补录单仍记原行。只剩冲正行、没有当前有效款项的，申请与终审都拒 409 `AR_AP_ITEM_REVERSED`。
> 两条派生行经新增列 `origin_item_id`（回指原行）+ `adjustment_id`（回指补录工单）溯源，并刻意沿用原行的收付方向 / 往来对象 /
> 来源单据 / 到期日 / 会计期间 / 商户与项目归属——**按任一维度聚合时三行天然净成补录后的金额**，下游报表零改动即正确；
> 单据号 = 原单据号 + `-CZ-`（冲正）/ `-BL-`（重述）+ 工单 id，工单 id 全局唯一故单据号天然不撞。
> 派生行**不继承** `locked_day_close_id`（它们是当期新增的更正凭证，可继续正常收付，不再被原封账锁冻结）。
> DB 侧同步硬化：金额符号约束改为「符号自洽」——负额行**必须**挂 `origin_item_id`，否则拒写（杜绝绕过补录审批凭空红字）；
> 账平恒等 `paid + unpaid = amount` 保持不变、对正负两侧同时成立，故三行相加逐列守恒、无舍入漂移。
> 唯一索引 `uq_ar_ap_items_direction_source` 加 `origin_item_id IS NULL` 条件（派生行不是新的来源单据，幂等改由确定性主键
> `arap_rev_` / `arap_res_` + 工单 id 与审批状态机承担），否则沿用原来源单据的红冲行根本落不下去。
> **同时修掉一个真库从未跑通的缺陷**：改造前 `updateArApItemLedger` 的 `SET` 列表根本不含 `amount_cent`，只写 `paid` / `unpaid` / `status`，
> 实跑会落出 `paid + unpaid <> amount` 的行、被 `chk_ar_ap_items_amount_balance` 直接拒绝（单测用内存假仓、假仓把 `amount` 一起改了，故长期绿灯掩盖）。
>
> - **F-OPS-09 日结判锁加 merchant scope 过滤**：日结判锁 `lockedDailyCloseExistsForDate` 加 **merchant scope 过滤**——`finance_daily_closes` 以 `scope_type`/`scope_id` 表达封账归属，**仅 `scope_type='merchant'` 才约束该商户**，与锁定落账 `lockArApItemsForDailyClose` 口径一致：仅商户级封账冻结该商户台账，**非 merchant scope（如平台/门店级）封账不跨冻**该商户。消除"任意 scope 的当日封账都冻结全部台账"的过冻。

## 6. 生成流程

### 6.1 合同固定费用

1. 合同生效并配置固定费用模板。
2. 定时任务按周期生成应收/应付。
3. 系统写入合同、空间、经营对象、结算主体和到期日快照。
4. 财务确认后进入待收款/待付款。

### 6.2 订单、核销和第三方回流

1. 票务、酒吧、游乐或第三方回流形成结算依据。
2. 系统检查合同规则、主体绑定、金额、来源对象是否完整。
3. 完整则生成台账；不完整进入差异复核。
4. 差异复核通过后再生成台账或调整单。

### 6.3 库存差异和退款异常

1. 库存差异先生成独立差异批次。
2. 财务日结只显示潜在影响金额，不自动改锁定日结。
3. 经审批后进入应收应付或财务调整台账。

### 6.4 内部核算入账（已实现修复）

> **✅ 已实现修复（F-OPS-02，2026-06-22，已在 .160 编译通过）**：内部核算入账 `recordInternalAccountingRevenue`（平台自营酒吧/游乐内部经营收入归集，对应 §1「内部核算」行、§4.1 `direction=internal_accounting`）**写台账前校验日结锁**——若目标经营日已封账（存在该经营日的锁定日结，判锁口径见 §5 硬规则 F-OPS-09 的 merchant scope 过滤），**禁止向已封账经营日补写内部核算收入**，与硬规则 2「已锁定日结关联的台账不得直接改金额」同源：已封账日的内部核算收入修正同样须走 `ar_ap_adjustments` 补录审批（§4.3），不得直接补写绕过封账。
>
> **来源编号（第十八批 FK 段第 868 条，2026-12-22）**：客人在线到账生成的内部核算行，`source_id` 记付款单号，业务单号记在来源明细 `ar_ap_item_sources`，台账页「来源单据」与台账导出（带密码 PDF 与可编辑版）的「来源编号」都取来源明细、仍显示业务单号（`ArApListLabels`、`FinanceService.arApExportRow`）。原来记业务单号，同一订单第二笔到账（旧付款单迟到、要原路待退的）会撞来源唯一约束、整笔回滚。

### 6.5 结算配置追溯补退（第十八批 DH 段第 395 条，2026-12-03，V772）

- 结算配置追溯申请执行后的差额一律经 `RetroLedger.post` 写台账：沿用原来那类来源（正额取补的那类、负额取退的那类，如 `ticket_distribution`／`ticket_distribution_recovery`、`compensation_fulfillment`／`compensation_fulfillment_recovery`），补一条、退一条、绝不净额，会计期间一律执行月，款项中文名写 `display_label`，来源对象记 `settlement_config_retro_application`＋申请编号；商户要退的另挂应收，不判准入与商户状态。
- 到期日走一条可配的付账日规则「追溯补退」（route `retro_adjustment`，`InternalPayDayService.ROUTE_RETRO_ADJUSTMENT`，补付、追收、冲回共用，在内部付账日页按项目配置）并写付款时点固化行（`internal_payable_schedules`）；涉及的综合体按执行月推不出的，批准与执行 409 `PAY_DAY_NOT_CONFIGURED`（`InternalPayDayService.requireRetroRoute`）。卡座提成费率追溯的派驻拨付仍取下一个付账日。通票送酒与商户内部价券的追溯补退及冲回使用 `retro_adjustment`，原单分别使用 `pass_drink_settlement` 与 `partner_voucher`。
- 每笔另记追溯台账 `settlement_config_retro_ledger`（申请、entry 调整 adjust／冲回 reversal、base_side 补 pay／收 collect、款项、所属原月、所冲的台账行），开票的 retro_adjustment 组与日结的追溯差额都从它取。执行之后原单冲正、作废或退票的，已执行的差额另记冲回一行（`RetroLedger.postReversal`、`reverse`，方向取反、记冲回当月，款项名「……追溯冲回」；同一被冲行与冲回键重放不双冲）。
- 支付通路费、第三方平台佣金两类须财务登记对方结清（`settlement_config_retro_counterparty_settlements`：对方真退回、我们真补付，或「对方已按此费率结过」0 元登记，带结清日与凭证），按登记金额等比例分到逐单（`RetroCounterpartyAllocation`）。有影响的单据全是各收款方自己收的不用登记；门票以外收款的手续费差额归收款方自己，不挂应收应付（第十八批 GF 段第 1113 条）。
- 预览（提交、改交）在保存点里跑，不推付账日、不写固化行，取到结果即回滚。

## 6D. 库存差异→应收应付资金回写（stocktake/variance→AP）

> ✅ 收口（2026-06-24 复核）：本节链条**已由 V108 完整落地**——`stocktake`（盘点单）/`inventory_variance`（差异明细）两表建表（`V108__inventory_variance_to_ap.sql`），供应链域 `InventoryService.createStocktake`/`recordVariance`/`reviewVariance`（+`listStocktakes`/`getStocktake`）写盘点与差异、域内主管复核，复核通过（`review_status=approved`）后由 `FinanceService` 经 `POST /api/v1/finance/inventory-variances/post`（权限 `finance.inventory_variance.post`）生成 `ar_ap_items`（`source_type=inventory_difference`，`posted_ar_ap_item_id` 幂等防重；盘盈纠账守恒账本同事务补流水）。端点：`GET/POST /api/v1/inventory/stocktakes`、`POST /stocktakes/{id}/variances`、`POST /stocktakes/{id}/variances/{vid}/review`。下方"待落地"措辞均已失效，仅留作历史。
>
> 历史（2026-06-19 R5 F5，已失效）：曾自认"盘点/报损对账无 stocktake/variance 表或代码、链条未落地"，当时 `stocktake` 在 migration 零命中。V108 已据本节表设计建议落地。

### 6D.1 业务问题

- （✅ V108 已收口）报损、盘点差异、高价值酒水异常经"盘点单→差异明细→主管复核→入账"链进入财务台账：`stocktake`/`inventory_variance` 表已建、`source_type=inventory_difference` 已有生成代码（FinanceService post），库存差异影响金额可回写应收应付。
- 业务HTML #finance 要求的"核对采购入库、库存消耗、报损、盘点差异"在财务侧已形成可追款/可付款/可入账的台账项（盘亏→AP 应付损失、盘盈→纠账，守恒账本同事务补流水）。

### 6D.2 表设计（✅ V108 已落地）

> V108 实际落地列（权威）：`stocktake`(stocktake_no/warehouse_id/merchant_id/business_date/status[counting/reviewing/closed])；`inventory_variance`(stocktake_id/item_id/book_qty/counted_qty/variance_qty/variance_amount_cent/reason[damage/shortage/overage/supplier_fault]/supplier_id/review_status[pending/approved/rejected]/posted_ar_ap_item_id)。下表为原"建议"草案，留作设计背景。

| 表 | 用途 | 关键字段（建议） |
|---|---|---|
| `stocktake` 盘点单 | 一次盘点动作的主单 | `id`、`project_id`、`scope`（仓/区/点位）、`business_date`、`status`、`reviewer_id`、`created_by`、审计字段 |
| `inventory_variance` 差异明细 | 盘点/报损差异逐项 | `id`、`stocktake_id`、`item_id`、`batch_id`、`qty_diff`（数量差）、`amount_diff_cent`（金额差，分）、`reason`（报损/盘亏/盘盈/异常）、`review_status`（差异生成/复核/入账/驳回）、`high_value_flag`、审计字段 |

> 与既有结构衔接：高价值判定复用 `inventory_high_value_reviews`（V085，`subject_type IN ('damage_report','stock_variance','saved_bottle_void')`）与 V094 阈值字段，报损/盘点差异经域内复核后再桥接财务。

### 6D.3 桥接：库存差异→ar_ap_items

- 高价值报损 / 盘点差异经**主管复核**（`inventory_variance.review_status=入账`）后 →生成 `ar_ap_items`，`source_type=inventory_difference`，`source_id` 指向 `inventory_variance.id`。
- 方向：损失类（盘亏/报损）按应付/调整分录登记；盘盈或回收类按应收/冲减登记（具体科目方向见待确认项）。
- 来源明细写入 `ar_ap_item_sources`（关联库存差异），金额来自 `amount_diff_cent`，不得前端手填。
- 实现现状（第十八批 BK 段第 384 条 384-R2）：过账（`postInventoryVariance`，`finance.inventory_variance.post`）按盘点单范围闸——最高权限与平台管理员不限；商户账号只过本商户盘点单的差异（否则 403 `CROSS_MERCHANT_FORBIDDEN`）；不挂商户的账号（酒吧财务 BP、平台库房库管）按过账码可触及盘点库房所在综合体办（否则 403 `CROSS_PROJECT_FORBIDDEN`），范围闸在幂等之前。生成的 `ar_ap_items.project_id` 取盘点库房所在综合体，`merchant_id` 取盘点单商户（即库房商户，平台库房为空）。

### 6D.4 状态流转

```
差异生成（inventory_variance 创建）
  → 复核（主管/高价值复核，inventory_high_value_reviews）
    → 入账（生成 ar_ap_items，source_type=inventory_difference）
    或 驳回（不入账，留痕原因）
```

- 入账前仅在财务日结显示潜在影响金额，不自动改锁定日结（承接 §6.3 现状口径）。

### 6D.5 事件

- `inventory.variance.posted_to_ap`：库存差异复核通过并生成应收应付/调整分录后发出，供日结、对账、台账下游订阅。

### 6D.6 与供应链高价值复核 / V094 阈值衔接

- 报损 / 盘点差异是否走高价值复核由 V094 阈值字段判定；超阈值进入 `inventory_high_value_reviews`（V085）域内复核。
- 仅域内复核通过的高价值差异方可桥接财务入账，避免低于阈值的小额差异淹没台账。

### 6D.7 验收

- 高价值报损审批通过后，可在 AR/AP 台账查到对应**应付/调整分录**（`source_type=inventory_difference`，金额=差异金额）。
- 存酒"已售未取"余额作为**预收/负债口径**登记（承接 F 审计"存酒余额→AR/AP 项"），标 **P1**：将 `saved_bottle` 已售未取余额作为平台对客负债，按预收/待履约口径登记入 AR/AP，履约（取酒）或核销后冲减。

> **已确认（R6-D08，2026-06-19）**：按差异原因定方向——报损、盘亏记损益调整；盘盈冲减成本；到货短缺、质量等供应商责任记应付调整；存酒已售未取记预收负债。系统按原因码给出方向，财务复核后入账。

---

## 7. 权限与审计

| 动作 | 权限 | 审计要求 |
|---|---|---|
| 创建台账 | 财务经营编辑 | 记录创建人、来源、主体、金额 |
| 确认台账 | 财务确认 | 记录确认人、时间、确认意见 |
| 登记收付款 | 财务收付款 | 记录渠道、凭证、金额、操作人 |
| 发起调整 | 财务调整申请 | 记录原因、差额、附件 |
| 审批调整 | 财务主管/管理层 | 记录审批结果和意见 |
| 导出 | 财务导出 | 二次确认并写导出审计 |

## 8. 反模式

| 不要这样做 | 应该这样做 | 原因 |
|---|---|---|
| 只做结算单，不做应收应付余额 | 建 `ar_ap_items` 并记录余额、账龄、状态 | P0 已明确要完整台账 |
| 用商户名文本做收付款主体 | 引用主体绑定和结算主体 ID | 名称会变，结算责任不能漂移 |
| 日结锁定后直接改金额 | 走调整/冲正审批 | 防止财务口径被悄悄改写 |
| 第三方字段不完整也自动入账 | 进入差异复核 | 避免错账 |
| 附件上传失败仍标记完成 | 保持待补充或保存失败 | 凭证缺失会影响审计 |

## 9. 测试用例规格

| 测试 ID | 场景 | 输入 | 期望 |
|---|---|---|---|
| FIN-ARAP-UT-001 | 固定租金生成应收 | 生效合同 + 月租金模板 | 生成一条应收，绑定合同/空间/结算主体 |
| FIN-ARAP-UT-002 | 部分收款 | 应收 10000 分，收款 4000 分 | 状态为 `partial_paid`，未收 6000 分 |
| FIN-ARAP-UT-003 | 重复来源防重 | 同一核销记录重复生成 | 阻止重复或提示走调整 |
| FIN-ARAP-UT-004 | 锁定日结调整 | 已锁定台账尝试改金额 | 拒绝直接修改，要求调整审批 |
| FIN-ARAP-UT-005 | 主体缺失 | 无结算主体保存 | 拒绝保存并提示字段 |
| FIN-ARAP-IT-001 | 合同费用端到端 | 合同生效到收款登记 | 台账、收款、审计完整 |
| FIN-ARAP-IT-002 | 第三方差异 | 回流金额不一致 | 进入差异复核，不自动入账 |
| FIN-ARAP-IT-003 | 库存差异入账 | 高价值报损审批通过 | 生成调整或应收应付记录 |

## 10. 错误处理矩阵

| 错误 | 检测 | 响应 | 留痕 |
|---|---|---|---|
| 主体绑定缺失 | 保存/生成前校验 | 阻断并提示补主体绑定 | 操作审计 |
| 金额为负或单位错误 | 后端校验金额分 | 阻断 | 错误日志 |
| 来源重复 | 唯一键/幂等键 | 返回重复提示 | 审计 |
| 附件上传失败 | 对象存储错误 | 提示重试，不进入完成态 | 错误日志 |
| 日结已锁定 | `locked_day_close_id` 不为空 | 要求调整审批 | 调整申请 |
| 第三方字段不完整 | 字段完整性校验 | 进入差异复核 | 差异记录 |

## 11. 验收标准

采用 `pm-critic-and-acceptance-criteria-20260610.md §3.1` 的 Given/When/Then 作为 P0 验收门槛。补充两条：

1. Given 财务人员导出台账，When 导出字段包含主体、金额、账龄和状态，Then 系统必须记录导出人、时间、筛选条件和文件摘要。
2. Given 台账进入争议状态，When 争议关闭，Then 系统必须记录关闭结论、责任方、处理金额和附件。

## 14. 综合体计费 AR/AP 开发设计（P1）

> 新增说明（R6 全闭环(2026-06-19)，市场标杆审计后回填，只读核验真实迁移/代码后追加，未改代码）：相对成熟商场/综合体系统，"营业额租金/扣点（turnover rent）、押金专项台账、CAM 公摊分摊"在全库迁移/字段层**零命中**（`turnover_rent`/`deposit_ledger`/`cam_allocations`/`true-up` 在 migration 与 docs 表设计层均无 `CREATE TABLE`，仅 `business-module-mature-system-gap-analysis.md` 以市场标杆口径提及）；§4.1 `source_type` 枚举亦无 `turnover_rent`/`cam` 取值。存酒"已售未取"负债当前仅 §6D.7 标 P1，未入 AR/AP 实链。本节承接产品口径 `finance-settlement-product-prd-v0.1.md §13`，补三类综合体计费的 AR/AP 落库与计费引擎开发设计。全部为 P1（CAM true-up 为 P2）。科目方向（entry 方向）引用决议 `business-decision-log` R6-D08（科目方向）。

### 14.1 表设计建议（待落地）

#### 14.1.1 `turnover_rent_rules` 营业额租金规则

| 字段 | 类型 | 必填 | 说明 |
|---|---|---|---|
| `id` | uuid | 是 | 主键 |
| `project_id` | uuid | 是 | 综合体项目 |
| `contract_id` | uuid | 是 | 关联合同 |
| `merchant_id` | uuid | 是 | 关联商户 |
| `base_rent_cent` | bigint | 是 | 固定租金，单位分 |
| `turnover_rate_bp` | int | 是 | 扣率（基点 bp，万分之一，避免浮点） |
| `floor_rent_cent` | bigint | 否 | 保底租金，单位分（空=无保底） |
| ~~`cap_rent_cent`~~ | — | — | **已废止**：营业额抽成没有封顶（ENUM「营业额抽成模式」条） |
| `calc_mode` | enum | 是 | 四种模式：保底与抽成取高 / 固定比例 / 阶梯比例 / 保底加抽成叠加，按合同选定（ENUM「营业额抽成模式」条；算法见 `finance-settlement-product-prd-v0.1.md` §13.1） |
| `settlement_cycle` | enum | 是 | `monthly`/`quarterly`，默认 `monthly` |
| `enabled` | boolean | 是 | 营业额回流开关，默认 `false`（第三方未接入前置灰，依决议日志 §2） |
| 审计字段 | — | 是 | created_by/created_at/updated_by/updated_at/deleted_at |

#### 14.1.2 `deposit_ledger` 押金专项台账

| 字段 | 类型 | 必填 | 说明 |
|---|---|---|---|
| `id` | uuid | 是 | 主键 |
| `project_id` | uuid | 是 | 综合体项目 |
| `contract_id` | uuid | 是 | 关联合同 |
| `merchant_id` | uuid | 是 | 关联商户 |
| `action_type` | enum | 是 | `charge` 收取 / `refund` 退还 / `offset` 抵扣（没收已删除，见 §14.3） |
| `amount_cent` | bigint | 是 | 动作金额，单位分（恒正，方向由 action_type 决定） |
| `balance_after_cent` | bigint | 是 | 动作后押金余额，单位分（系统算，不前端填） |
| `linked_ar_ap_item_id` | uuid | 否 | offset 时指向被抵扣的租金应收 `ar_ap_items.id` |
| `reason` | text | 否 | 退还/抵扣原因 |
| `approval_status` | enum | 是 | `pending`/`approved`/`rejected`（抵扣随终止／清退结算的多级审批，见 §14.3） |
| 审计字段 | — | 是 | created_by/created_at/updated_by/updated_at/deleted_at |

> 余额硬规则：`balance_after = Σcharge − Σrefund − Σoffset`，由系统算；退还/抵扣不得使余额为负。

#### 14.1.3 `cam_allocations` CAM 公摊分摊

> 修订说明（2026-06-22，F-OPS-08）：CAM 权重分摊已**整体废止**，改为物业费每平米固定计费（见 §14.4）。本表 `cam_allocations` 与 `cam_trueup_*`（V110/V121）仅作**历史只读**保留，应用层不再新写。现行物业费用新表 `property_fee_rates`/`property_fee_bills`（V150）。

| 字段 | 类型 | 必填 | 说明 |
|---|---|---|---|
| `id` | uuid | 是 | 主键 |
| `project_id` | uuid | 是 | 综合体项目 |
| `cost_pool_period` | varchar | 是 | 费用池周期标识（如 `2026-06`） |
| `cost_pool_amount_cent` | bigint | 是 | 本周期物业/能源/公共费用池总额，单位分 |
| `merchant_id` | uuid | 是 | 被分摊商户 |
| `contract_id` | uuid | 否 | 关联合同 |
| `alloc_basis` | enum | 是 | `lease_area` 建筑面积 / `agreed_ratio` 约定比例，默认 `lease_area` |
| `alloc_weight_bp` | int | 是 | 该商户分摊权重（基点 bp） |
| `allocated_amount_cent` | bigint | 是 | 分摊额=四舍五入到分(费用池×权重)（系统算；**尾差归项目公司/平台并单列留痕，不挂任一分摊方**——2026-07-22 D15.1 拍板，原「挂最大分摊方」口径作废） |
| `is_prepaid` | boolean | 是 | 是否周期预收（P1=true） |
| `trueup_year` | int | 否 | 年度 true-up 归属年（P2 使用） |
| `trueup_diff_cent` | bigint | 否 | true-up 差额（多退为负/少补为正，P2） |
| 审计字段 | — | 是 | created_by/created_at/updated_by/updated_at/deleted_at |

> §4.1 `ar_ap_items.source_type` 枚举须扩 `turnover_rent`、`cam`、`deposit`（落地时由 DB 任务细化 CHECK 约束）。

### 14.2 营业额抽成计费引擎

- 输入：第三方回流营业额（按 `merchant_id` + 合同所在综合体 + 结算周期聚合，第十八批 GT 段第 1211 条；营业额＝含税实收成交总额 − 当期已成功退款 − 由该商户以外的出资方承担的赠送与补贴，见 ENUM「营业额抽成模式」条）+ `turnover_rent_rules`。
- 计费：按合同选定的四种模式之一计算（保底与抽成取高、固定比例、阶梯比例按超额累进、保底加抽成叠加），没有封顶；算法与上下限校验见 `finance-settlement-product-prd-v0.1.md` §13.1。
- 输出：由合同页按期出账或生成单期租金时生成 `ar_ap_items`，`source_type=contract_rent`，金额不前端手填；原按规则单独出账的接口（`source_type=turnover_rent`）已由第十八批 GM 段第 1243 条删除。
- 门控：`turnover_rent_rules.enabled=false`（开关 off / 接口未接入）时引擎不产出应收，仅试算草稿不入账。
- 周期内回流增量重算走 `ar_ap_adjustments`（增减抽成），不直接改已确认/锁定台账。

### 14.3 押金专项台账（收/退/抵扣 → ar_ap 联动）

- `charge`（收取）：登记 `deposit_ledger`，余额↑；不直接进损益，作平台对客负债/暂收口径（科目方向引用 R6-D08）。
- `refund`（退还）：余额↓至 0；退还 ≤ 当前余额，存在欠费/未结抵扣时阻断或提示先抵扣。
- `offset`（抵扣欠费与违约金）：只在退租、合同到期、提前终止的结算清单内发生，经营期不得动用押金；多级审批全部通过后由系统按清单自动落账，`deposit_ledger` 余额↓，同时被抵扣应收 `ar_ap_items` 的 `amount_paid`↑/`amount_unpaid`↓（经 `linked_ar_ap_item_id` 关联），二者金额一致可对账。
- 不设没收：商户违约按合同计违约金，随终止结算从押金抵扣，不足部分继续追缴（BSM「签约与合同」条「只有清退时押金才能抵扣欠费与违约金」）。代码与库约束里的 `forfeit` 取值各端没有入口，待下线，不得新增调用。

### 14.4 物业费固定计费 → 应收（V150 替代 CAM 分摊 / 年度 true-up，F-OPS-08）

> 修订说明（2026-06-22，F-OPS-08）：用户 2026-06 裁决——CAM「按权重分摊 + 年度 true-up 多退少补」**整体废止**，改为物业费「每平米固定单价 × 商户面积」按期计费、**不退不补**。下为现行口径；旧 CAM 口径（§14.1.3 表）仅作历史保留，`cam_allocations`/`cam_trueup_*` 只读不再新写，应用层 `allocateCam`/`runCamTrueUp` 改抛 `CAM_ALLOCATION_ABOLISHED`/`CAM_TRUEUP_ABOLISHED`。

- **费率（`property_fee_rates`，项目级、按版本留存）**：`rate_per_square_meter_cent`（分/㎡/期）。每版带生效起始日期 `effective_from`、草案标志 `is_draft` 和状态（在用、待生效、已替换或撤回），草案由另一人在结算配置中心转正。按账期取版：当月 1 号及之前起用的最晚一版，没有的取当月内起用的最早一版，同一天起用的取后批准的；草案不算（第十八批 GD 段第 1136 条，2026-12-24；原 `effective_period` 精确期与默认费率两级取法已撤）。维护端点 `POST /finance/property-fee/rates`、列出 `GET /finance/property-fee/rates?project_id=`。
- **计费（`property_fee_bills` + 应收）**：端点 `POST /finance/property-fee/bills`，对运营提供的 `merchant_ids` 逐户按当月在租的各份合同分段计费，每段＝单价 × 合同计租面积 × 天数 ÷ 当月天数，四舍五入到分后相加（第十八批 GH 段第 1115、1116 条），生成 `ar_ap_items`，`source_type=property_fee`、`direction=receivable`、`counterparty_id=merchant_id`；同一（项目、期、商户）只计一笔、幂等，**一经计费即固定、不退不补**（费率事后调整不影响已计费行，所用版本记在 `property_fee_bills.rate_id`，分段记在 `property_fee_bills.segments`）。账期没过完的 409 `PROPERTY_FEE_PERIOD_NOT_ENDED`；有商户没有生效合同、当月不在租、合同没登记计租面积或面积为 0 的，整批不出，409 `PROPERTY_FEE_MERCHANT_NOT_BILLABLE` 逐家点名。出账前的名单见 `GET /finance/property-fee/areas`。
- **取数**：`merchants` 无 `project_id`，商户名单由运营显式提供（类比旧 CAM shares）；费率按请求 `project_id` 和账期解析。无生效费率整批拒绝 `PROPERTY_FEE_RATE_NOT_FOUND`。
- **不退不补的含义**：取消「实际 vs 预收」差额对账（true-up），三层口径矛盾随之消解；后续费率变化只影响**未来期**计费，不回溯已计费期。

### 14.5 存酒"已售未取"→ 预收负债登记口径收口（承接 §6D.7 / F5）

> 承接 R7 横幅、§6D.7 P1 与 R5 业务HTML缺口审计 F5："存酒余额→AR/AP 项"。本节明确 entry 方向并收口登记口径，科目方向引用决议 `business-decision-log` R6-D08（科目方向）。

- 登记口径：`saved_bottle` 已售未取余额作为**平台对客负债（预收/待履约）**登记入 `ar_ap_items`，`source_type` 取 `deposit`（或落地时新增 `saved_bottle_liability` 专用枚举，DB 任务细化），`direction` 取负债侧。
- **entry 方向（引用 R6-D08）**：售出（已售未取）时按"预收负债增加"登记（贷负债方向）；履约（取酒）或核销/作废（`saved_bottle_void`，对应 V085 `subject_type`）后按"负债减少/冲减"登记（借负债方向），余额随取酒进度冲减至 0。
- 金额来自存酒已售未取余额对应金额，不前端手填；与酒吧账单 / 库存口径可对账。

### 14.6 事件、状态流转、验收

**事件**

- `finance.turnover_rent.posted`：营业额抽成应收生成后发出（仅开关 on）。
- `finance.deposit.action_posted`：押金收/退/抵扣动作完成后发出（含 action_type）。
- ~~`finance.cam.allocation_posted` / `finance.cam.trueup_posted`~~（**已废止**，V150 起不再发出）；改发 `finance_property_fee.billed`：物业费按期计费完成后发出。
- `finance.saved_bottle_liability.posted` / `.released`：存酒负债登记 / 取酒核销冲减后发出。

**状态流转**

```
营业额回流(开关on) → 抽成试算(草稿) → 财务确认(应收, source_type=contract_rent) → 周期锁定
押金: charge → 终止结算多级审批通过 → offset 联动欠费与违约金应收 → refund(余额→0)
物业费(V150): 项目费率各版(property_fee_rates) → 按账期取版计费 round(单价×面积) → 应收(source_type=property_fee, 不退不补)  [旧 CAM 分摊/true-up 已废止]
存酒负债: 售出→预收负债登记 → 取酒/核销→负债冲减(R6-D08 方向)
```

**验收**

- 高价值报损审批后入应付可查（承接 §6D.7）：`source_type=inventory_difference` 应付/调整分录可在台账查到，金额=差异金额。
- 营业额抽成可对账：开关 on 时按规则生成 `source_type=contract_rent` 应收，可关联合同/商户/周期，与合同所选抽成模式的计算结果一致；开关 off 不入账。
- 押金三类动作余额自洽：余额=Σcharge−Σrefund−Σoffset，offset 与被抵扣应收金额一致可对账。
- 物业费可对账（V150）：`source_type=property_fee` 应收金额 = 账单各段金额之和，每段按项目费率 × 合同计租面积 × 天数 ÷ 当月天数算，按 (项目,期,商户) 幂等不重复挂账；~~原 CAM 分摊额之和=费用池总额 / P2 true-up 多退少补~~ 已废止。
- 存酒已售未取负债登记后可查，取酒/核销后冲减至 0，entry 方向符合 R6-D08。

### 14.7 已确认口径（原待业务确认项）

| 事项 | 口径 |
|---|---|
| 营业额扣率 / 保底取值 | 按合同与已复核生效的抽成规则取值，没有封顶；第三方收银未按约定回流的，按合同保底额两倍与合同保底额加参照期内最高一个月抽成额中高的计租，不另计违约金（第十八批 GH 段第 1120 条）。跨期退款冲抽成租金，累计最多冲到原账期该月保底为止，冲正应付记原账期 `ar_ap_items.origin_period`（第十八批 GH 段第 1187 条） |
| 抽成模式 `calc_mode` | 保底与抽成取高、固定比例、阶梯比例、保底加抽成叠加四种，按合同选定（ENUM「营业额抽成模式」条） |
| 营业额口径 | 含税实收成交总额 − 当期已成功退款 − 由该商户以外的出资方承担的赠送与补贴，全平台统一（ENUM「营业额抽成模式」条） |
| 押金抵扣触发 | 只作为终止／清退结算清单的一部分，多级审批全部通过后由系统自动落账；不设没收 |
| ~~CAM 分摊权重~~ | **已废止（V150，F-OPS-08）**：CAM 权重分摊取消，改物业费每平米固定单价×面积、不退不补 |
| ~~CAM true-up 周期~~ | **已废止（V150，F-OPS-08）**：年度 true-up 多退少补取消（物业费不退不补、无对账差额） |
| 库存差异 / 存酒负债 entry 科目方向 | 按 R6-D08：报损、盘亏记损益调整，盘盈冲减成本，供应商责任记应付调整，存酒已售未取记预收负债 |

---

## 12. 引用

| 主题 | 文档 |
|---|---|
| 财务产品口径 | `finance-settlement-product-prd-v0.1.md §10-§11` |
| 综合体计费产品口径 | `finance-settlement-product-prd-v0.1.md §13`（R6 全闭环(2026-06-19)） |
| 科目方向决议 | `business-decision-log` R6-D08（科目方向） |
| P0 任务清单 | `p0-implementation-task-list.md §18` |
| 主体绑定 | `business-entity-binding-development-design-v0.1.md` |
| PM critic 验收 | `pm-critic-and-acceptance-criteria-20260610.md §3.1` |
| 运维备份与密钥 | `server-160-runbook-v0.2.md` |
