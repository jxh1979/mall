package com.complex.platform.finance;

// 文件版本：V0.81

import com.complex.platform.access.AuthorizationService;
import com.complex.platform.common.Hashing;
import com.complex.platform.common.ParameterBounds;
import com.complex.platform.common.api.ApiException;
import com.complex.platform.common.api.PageResponse;
import com.complex.platform.common.money.MoneyRounding;
import com.complex.platform.evidence.AuditEventService;
import com.complex.platform.evidence.AuditedOperation;
import com.complex.platform.evidence.AuditedOperationExecutor;
import com.complex.platform.finance.dto.ArApAdjustmentRequest;
import com.complex.platform.finance.dto.ArApItemRequest;
import com.complex.platform.finance.dto.ArApPaymentConfirmationRequest;
import com.complex.platform.finance.dto.ArApPaymentRequest;
import com.complex.platform.finance.dto.PropertyFeeBillRequest;
import com.complex.platform.finance.dto.PropertyFeeRateRequest;
import com.complex.platform.finance.dto.DailyCloseActionRequest;
import com.complex.platform.finance.dto.DailyCloseRequest;
import com.complex.platform.finance.dto.DepositActionRequest;
import com.complex.platform.finance.dto.InventoryVariancePostRequest;
import com.complex.platform.finance.dto.TurnoverRentBillRequest;
import com.complex.platform.finance.dto.TurnoverRentRuleRequest;
import com.complex.platform.finance.dto.OfflinePaymentConfirmRequest;
import com.complex.platform.finance.dto.PaymentIntentRequest;
import com.complex.platform.finance.dto.ReconciliationDifferenceRequest;
import com.complex.platform.finance.dto.RefundRequest;
import com.complex.platform.finance.dto.RefundOperationRequest;
import com.complex.platform.finance.dto.RefundResultConfirmRequest;
import com.complex.platform.finance.dto.RefundExecutionRequest;
import com.complex.platform.finance.gateway.PaymentGatewayRequest;
import com.complex.platform.finance.gateway.PaymentGatewayResult;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.Supplier;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import static com.complex.platform.common.Strings.trimToNull;
import static com.complex.platform.common.Strings.requireText;

@Service
public class FinanceService implements TerminationSettlementPort {

    private static final int DEFAULT_PAGE = 1;
    private static final int DEFAULT_PAGE_SIZE = 50;
    private static final String CURRENCY_CNY = "CNY";
    private static final Set<String> DIRECTIONS = Set.of("receivable", "payable");
    // P1#13/#14 + R1-LOOP-01：库存差异、综合体计费三源、卡座销售提成入账来源。
    private static final Set<String> SOURCE_TYPES = Set.of(
            "contract", "order", "refund", "manual", "settlement", "bar_bill",
            "employee_commission", "inventory_difference", "turnover_rent", "cam", "deposit",
            "property_fee", "pass_drink_settlement", "ticket_distribution", "dividend_payout",
            "dividend_reserve_withheld", "dividend_reserve_released", "termination_penalty", "deposit_refund",
            // CG-10：采购入库确认形成的供应商应付（BSM「应收应付台账」来源「含采购入库形成的供应商应付」）。
            "purchase_inbound",
            // CG-11b 经销订单应收（BSM:1230「尾款持续列入该订单应收账款」）
            "dealer_order",
            // D7 超池特批·超额 C 口径(甲标签法):池内额过 ticket_distribution(项目公司承担)、超出总池的超额部分过
            //   platform_incentive_subsidy(L3 娱乐平台公司承担)。DB 层 source_type 自由 VARCHAR 无 CHECK,零迁移。
            "platform_incentive_subsidy",
            // CG-07：派驻/营销人员提成由酒吧按月拨付人员所属主体的内部结算应付（StaffService 提成月结写入）。
            "dispatch_commission_transfer",
            // 第六批：酒吧小费/服务费月结分配跨主体拨付（BSM「派驻人员的成本与报酬」：应付本人的提成、服务费等报酬由该酒吧按月拨付给人员所属主体；
            //   BarPayrollAllocationService 月结按 allocation 逐条写入，正额应付/负额应收）。
            "bar_payroll_transfer",
            // HP-C03：面积/位置变更子合同押金补退差额（BSM L1353「批准生效后登记应收或应退」）。
            "deposit_adjustment",
            // FS-013：单一酒吧门票综合服务费按计费月汇总后单独挂酒吧应收（结算过账写入；退款重算的应退同来源 direction=payable）。
            "single_bar_service_fee",
            // 第十批 TK-24-R3：订台定金达标原路退回的应付退款项（BSM L1062「达标时，各笔定金分别原路退回」）。
            "bar_deposit_refund",
            // FS-021-R1：通票分账负额明细（向商户追回）单独挂追收应收，不与应付轧差（BSM L755）。
            "ticket_distribution_recovery",
            // 第十八批 U 段第 155 条 155-R1（ENUM:257「在退款发生的当期生成冲正」）：跨期退款按原账期档位费率冲回的营业额抽成，挂商户应付。
            "turnover_rent_reversal",
            // 第十八批 AI 段 214-R1、214-R2（ENUM:32「其余各域份额自收款之日起即为应付给对应域主管公司的款项」；BSM:755「不得轧差」；
            //   ENUM:49「其一，到期未核销票款」）：月结过账挂娱乐平台公司与游乐公司、城市项目公司等之间的组合通票域间份额、餐饮零售代付与到期未核销归属。
            "pass_domain_share", "pass_domain_direct_settlement", "pass_unverified_attribution");
    // P1#13 库存差异原因（与 V108 chk_inventory_variance_reason 一致）。
    private static final Set<String> INVENTORY_VARIANCE_REASONS = Set.of("damage", "shortage", "overage", "supplier_fault");
    // P1#14 保证金四动作（与 V110 chk_deposit_ledger_action 一致）。
    private static final Set<String> DEPOSIT_ACTIONS = Set.of("collect", "refund", "deduct", "forfeit");
    // P2#④ 退款方向统一维度（与 V118 chk_finance_refunds_direction 一致）。默认 original。
    private static final Set<String> REFUND_DIRECTIONS = Set.of("original", "cash", "third_party", "mixed");
    private static final String DEFAULT_REFUND_DIRECTION = "original";
    // 第十八批 S 段第 161 条 161-R3（第十八批裁决 35「酒吧逐店逐日查；游乐等按综合体逐日查」）：票务、游乐由综合体的 project 范围日结覆盖，不再单独出日结。
    private static final Set<String> DAILY_CLOSE_SCOPES = Set.of("project", "merchant", "bar");
    /** 第十八批 R 段 143-R2：日结五类最终标记的数据类别与 ENUM:190 原词（按原句顺序）；143-R3 逾期待办同用（FinanceFinalMarkOverdueService）；
     *  第十八批 V 段 159-R1 起 public，下游闸调用方要全部五类传 keySet()，要部分类别直接写类别键。 */
    public static final Map<String, String> FINAL_MARK_CATEGORIES = new java.util.LinkedHashMap<>();
    static {
        FINAL_MARK_CATEGORIES.put("orders_verifications", "当日订单与核销记录");
        FINAL_MARK_CATEGORIES.put("refunds_reversals", "当日退款与冲正记录");
        FINAL_MARK_CATEGORIES.put("production_handover", "当日出品与物品交接记录");
        FINAL_MARK_CATEGORIES.put("attendance", "当日考勤记录");
        FINAL_MARK_CATEGORIES.put("anomaly_resolutions", "当日异常处置记录");
    }
    // 第四轮裁决第 3 条：退租结算押金抵扣销账的收款方式（财务结算 PRD L945 押金动作「抵扣（offset）」；同 dividend_offset 范式）。
    private static final String DEPOSIT_OFFSET_METHOD = "deposit_offset";
    // R5 T7：七源（与 finance_daily_close_summaries.chk_fdcs_source 一致；第十八批 O 段第 126 条 126-R1 加订台定金 bar_deposit；
    // 第十八批 Y 段第 182 条 182-R1 加低价值未关闭差异 low_value_difference，含上期带入）。
    static final List<String> DAILY_CLOSE_SOURCES = List.of(
            "official_ticket", "channel_ticket", "bar", "amusement", "supply_cost", "thirdparty_reflow", "bar_deposit",
            "low_value_difference");
    // 第十八批 AL 段第 245 条 245-R1：锁账补录统一审批的动作名（finance. 开头按涉钱 1 个工作日）与复核摘要里的补录类型中文名。
    static final String LOCKED_BACKFILL_REVIEW = "finance.locked_backfill.review";
    private static final Map<String, String> ADJUSTMENT_KIND_LABELS = Map.of("amount", "金额调整", "payment", "收付款补录", "refund", "退款补录");
    private static final Set<String> ADJUSTMENT_KINDS = Set.of("amount", "payment", "refund");
    // P0#7 / R6-D07：对账差异四类枚举（与 V105 chk_frd_difference_type 一致）。
    private static final Set<String> DIFFERENCE_TYPES = Set.of("amount", "count", "status", "missing");
    // 取数来源：system=平台侧系统取数；manual=第三方侧未接入手工录入进复核（与 V105 chk_frd_source 一致）。
    private static final Set<String> DIFFERENCE_SOURCES = Set.of("system", "manual");

    // i18n：AR/AP 台账 CSV 数据行的用户可见枚举列（收付方向/来源类型/状态）后端翻中文；未知值原样输出不吞值（ponytail: 就近小映射，非全域枚举表）。
    private static final Map<String, String> AR_AP_DIRECTION_LABELS = Map.of(
            "receivable", "应收", "payable", "应付", "internal_accounting", "内部核算");
    private static final Map<String, String> AR_AP_STATUS_LABELS = Map.of(
            "pending_collection", "待收款", "pending_payment", "待付款",
            "partial_paid", "部分收付", "settled", "已结清",
            // P0-B（V344）锁定后补录红冲：冲正行状态（原行金额的严格取反凭证，不参与收付）。
            "reversed", "已红冲");
    static final Map<String, String> AR_AP_SOURCE_TYPE_LABELS = Map.ofEntries(
            Map.entry("contract", "合同"), Map.entry("order", "订单"), Map.entry("refund", "退款"),
            Map.entry("manual", "手工录入"), Map.entry("settlement", "结算"), Map.entry("bar_bill", "酒吧账单"),
            Map.entry("employee_commission", "员工提成"), Map.entry("inventory_difference", "库存差异"),
            Map.entry("turnover_rent", "营业额抽成租金"), Map.entry("cam", "公共区域维护费"),
            Map.entry("deposit", "押金"), Map.entry("property_fee", "物业费"),
            Map.entry("pass_drink_settlement", "通票酒水结算"), Map.entry("ticket_distribution", "通票分账"),
            Map.entry("dividend_payout", "持股分红发放"), Map.entry("dividend_reserve_withheld", "分红留存待释放"),
            Map.entry("dividend_reserve_released", "分红留存已释放"), Map.entry("dealer_order", "经销订单"),
            // 第十八批 AX 段第 273 条 273-R1（PGM:436）：公司向酒吧借款登记后挂的酒吧应付（归还本息），付款确认支付类型同名。
            Map.entry("bar_loan", "借款还款"),
            // 第十八批 AZ 段 350-R1（BSM:1704）：长沙项目公司就通用卡消费对票款收款主体的月度应付与跨月退款追收，付款确认支付类型同名。
            Map.entry("general_card_consume", "通用卡消费结算"),
            // 第十八批 BR 段 357-R3（BSM:753、1673）：游乐公司按内部结算价对游乐商户的月度应付与跨月撤销追收，付款确认支付类型同名。
            Map.entry("amusement_domain_settlement", "游乐域内结算"),
            Map.entry("termination_penalty", "退租违约金"), Map.entry("deposit_refund", "退租押金退还"),
            Map.entry("platform_incentive_subsidy", "平台激励补贴"),
            Map.entry("bar_deposit_refund", "订台定金达标退回"),
            Map.entry("ticket_points_issuance", "门票积分发行月结"),
            Map.entry("staff_payroll", "员工工资"),
            // 第十八批 DH 段第 395 条 EC-R2 七：卡座提成追溯扣回转成的离职员工应收。
            Map.entry("staff_retro_recovery", "离职员工提成追收"),
            Map.entry("staff_bar_recovery", "离职员工酒吧收入追收"),
            // 第十八批 DH 段第 395 条 E1-R13：开票清单追溯补退组的来源键（导出来源单号列取名）。
            Map.entry("retro_adjustment", "追溯调整"),
            Map.entry("dispatch_commission_transfer", "派驻提成月结拨付"),
            Map.entry("bar_payroll_transfer", "酒吧报酬月结拨付"),
            Map.entry("former_payer_transfer", "原公司报酬往来"),
            Map.entry("deposit_adjustment", "变更押金补退差额"),
            // 第十八批 AZ 段 285-R1（BSM:1361「押金……按合同口径形成应收」）：合同生效挂的押金应收。
            Map.entry("contract_deposit", "合同押金"),
            // FS-012：补偿新增履约由补偿批次承担主体对实际提供方的补偿应付（AmusementCompensationFulfillmentAdapter 写入）。
            Map.entry("compensation_fulfillment", "补偿新增履约结算"),
            // 裁决 2026-10-19 第二轮第 5 条：补偿应付已付部分在该次核销撤销后对提供方的追收应收。
            Map.entry("compensation_fulfillment_recovery", "补偿应付已付追收"),
            // FS-017（BSM L1072）：存酒作废补存/赔付的经营损失（internal_accounting，承担方=原门店或接收后的娱乐平台公司）；
            // 平台垫付后向原门店追收的应收（receivable，经统一回写点结清时回写补存/赔付记录的追收状态）。
            Map.entry("saved_bottle_remedy", "存酒补存/赔付损失"),
            Map.entry("saved_bottle_remedy_recovery", "存酒退出承接垫付追收"),
            Map.entry("single_bar_service_fee", "单店门票综合服务费"),
            // 第十八批 DH 段第 395 条 SVC-R8：开票清单单店门票综合服务费追溯补收那一组的来源名。
            Map.entry("single_bar_service_fee_retro", "单店门票综合服务费追溯补收"),
            Map.entry("ticket_distribution_recovery", "通票分账追收"),
            // 第十八批 U 段第 155 条 155-R1（PGM:287「界面全中文（所有终端零英文）」）。
            Map.entry("turnover_rent_reversal", "营业额抽成冲正"),
            // 第十八批 AI 段 214-R1、214-R2：组合通票各域份额主体间往来（与前端 FinanceArApLedgerPage、InternalPayDaysPanel 同名）。
            Map.entry("pass_domain_share", "通票域间份额"), Map.entry("pass_domain_direct_settlement", "通票指定店代付"),
            Map.entry("pass_unverified_attribution", "通票到期未核销归属"),
            // 第十八批 M 段第 117 条（ENUM:256、BSM:1380）：商户承担的工单用料费应收。
            Map.entry("work_order_material", "工单用料费（商户承担）"),
            // 第十八批 R 段第 142 条 142-R1（BSM:1081「长款当期计入该商户营业外收入并单独留痕可查」）。
            Map.entry("bar_shift_overage", "收银长款（营业外收入）"),
            // HP-P01（BSM L1437 账单类型「车位月租」；L1445「停车费收入归城市项目公司」）：合同车位月租应收、客人停车费内部核算。
            Map.entry("contract_parking_monthly", "车位月租"),
            Map.entry("parking_fee", "停车费"),
            Map.entry("parking_voucher", "停车抵免券购买"),
            // 第 886 条（BSM:1437「获赠券的成本由该卡座所属酒吧承担，按内部结算价与城市项目公司按月结算」）：城市项目公司对酒吧的停车抵免成本应收。
            Map.entry("parking_credit_cost", "停车抵免成本"),
            // 第十八批 AL 段第 223 条 223-R1（BSM:1751）：对账差异复核通过、按认定结果入账的应收或应付。
            Map.entry("reconciliation_difference", "对账差异"),
            // 第十八批 AM 段第 241 条 241-R1（第十八批裁决 65「按台账来源逐个分」）：付款确认按台账来源定支付类型、取本表中文名。采购三项同前端
            // FinanceArApLedgerPage SOURCE_TYPE_LABELS；其余四项前后端原无中文名，取裁决 65、68 题面用词。
            Map.entry("purchase_inbound", "采购入库"), Map.entry("purchase_prepayment", "采购预付款"),
            Map.entry("purchase_consignment", "寄售结算"), Map.entry("inventory_transfer", "门店要货货款"),
            // 第十八批 CD 段第 402 条 402-R3（BSM:1201）：开票清单台账来源组的键（台账来源仍是 inventory_transfer）——商户之间借调买断货款与借用物赔偿，
            // 开票清单导出的来源单号列经 sourceTypeLabel 取名，同前端 KEY_VALUE_LABELS.source_type。
            Map.entry("inventory_lending", "商户借调货款与赔偿"),
            Map.entry("media_performance_settlement", "传媒演出结算"), Map.entry("stored_value_consume", "平台代收商户卡消费"),
            Map.entry("partner_voucher", "内部价券结算"),
            // 第十八批 AV 段第 317 条 317-R1（PGM:287「界面全中文（所有终端零英文）」）：合同租金、合同物业费、能源费与采购两类退款，与前端 KEY_VALUE_LABELS.source_type 同名。
            Map.entry("contract_rent", "合同租金"), Map.entry("contract_property_fee", "物业费"), Map.entry("energy_fee", "能源费"),
            Map.entry("purchase_return_refund", "供应商退货退款"), Map.entry("purchase_prepayment_refund", "采购未用预付款退款"),
            // 第十八批 AV 段收尾复核（PGM:287「……枚举取值……导出文件表头与内容……必须全部为中文」）：正常业务写进台账、此前前后端都缺的五个来源，
            // 与前端 KEY_VALUE_LABELS.source_type 同名——楼宇设备报废残值应收与损失内部核算（BSM:1408「残值或损失由财务记录并关联原设备」）、
            // 通用卡充值与票务订单在线付款的内部核算行（recordInternalAccountingRevenue 以支付意图业务类型作来源）、服务点单收款（同 ParkingWorkbenchPage）。
            Map.entry("facility_equipment_scrap", "楼宇设备报废残值"), Map.entry("facility_equipment_scrap_loss", "楼宇设备报废损失"),
            Map.entry("stored_value_topup", "通用卡储值充值"), Map.entry("ticket_order", "票务订单"), Map.entry("service_order", "服务点单"));

    @org.springframework.beans.factory.annotation.Autowired
    private org.springframework.context.ApplicationEventPublisher refundEvents;
    @org.springframework.beans.factory.annotation.Autowired
    private com.complex.platform.dealer.JdbcDealerOrderRepository dealerRefunds;
    @org.springframework.beans.factory.annotation.Autowired
    private com.complex.platform.dealer.JdbcDealerRepository refundDealers;
    @org.springframework.beans.factory.annotation.Autowired
    private org.springframework.jdbc.core.JdbcTemplate ticketPointsJdbc;

    /** 积分中心月结桥：唯一数据源是已公布、异议期完成的月账单，不接受操作者提供金额和主体。 */
    @Transactional
    public String recordTicketPointsIssuanceBill(String billId) {
        record Fact(String seller,String merchant,String receiver,String project,long amount,LocalDate due,LocalDate month) {}
        List<Fact> facts=ticketPointsJdbc.query("""
            SELECT b.* FROM ticket_points_monthly_bills b
            WHERE b.id=? AND b.visible_at IS NOT NULL AND b.objection_deadline IS NOT NULL
              AND b.objection_deadline<=?
              AND b.due_date>=b.objection_deadline
              AND NOT EXISTS(SELECT 1 FROM ticket_points_bill_objections o WHERE o.bill_id=b.id AND o.status='open')
            FOR UPDATE
            """,(rs,n)->new Fact(rs.getString("seller_entity_id"),rs.getString("seller_merchant_id"),rs.getString("receiver_entity_id"),rs.getString("project_id"),rs.getLong("amount_cent"),rs.getObject("due_date",LocalDate.class),rs.getObject("billing_month",LocalDate.class)),billId,LocalDate.now(com.complex.platform.common.LocalZone.ID));
        if(facts.size()!=1)throw ApiException.conflict("POINTS_BILL_NOT_READY","积分账单尚未满足正式入账条件");
        Fact f=facts.getFirst();String id="arap_"+billId;
        if(repository.findArApItemById(id).isPresent())return id;
        if(f.amount()<=0 || f.seller()==null || f.receiver()==null || f.project()==null)throw ApiException.conflict("POINTS_BILL_FACTS_INCOMPLETE","积分账单缺少真实金额或双方主体");
        Instant now=Instant.now();
        LocalDate date=businessDayResolver.businessDate(f.project(),null,now);
        if(repository.lockedDailyCloseExistsForDate(date,f.merchant(),f.project()))throw ApiException.conflict("DAY_CLOSE_LOCKED","当前业务日已封账，积分账单保留待入账");
        repository.saveArApItem(new ArApItemRecord(id,"POINTS-"+billId,"receivable",f.seller(),"ticket_points_issuance",billId,f.amount(),0,f.amount(),CURRENCY_CNY,f.due(),f.month().toString().substring(0,7),"pending_collection",now,now,f.merchant(),f.project()));
        repository.saveArApItemSource(new ArApItemSourceRecord("src_"+billId,id,"ticket_points_issuance",billId,f.amount(),now));
        auditEventService.recordSuccess("ticket.points.issuance.posted",null,"ar_ap_item",id,f.merchant(),billId,Map.of("seller_entity_id",f.seller(),"receiver_entity_id",f.receiver(),"project_id",f.project(),"amount_cent",f.amount(),"due_date",f.due().toString()));
        return id;
    }

    @org.springframework.beans.factory.annotation.Autowired
    private FinancePayrollService payrollFinance;

    @Transactional
    public ArApItemRecord ensurePayrollPayable(String statementId) {
        return payrollFinance.ensurePayrollPayable(statementId);
    }

    private java.util.Set<String> payrollVisibleItems(String permission) {
        return payrollFinance == null ? java.util.Set.of() : payrollFinance.visiblePayableIds(permission);
    }

    /** 第十八批 E 段 20-R3（治理地图第 659 行；XM-M001-D 答复 3 第 10 条「一个商户账号能看到各项目里本商户的数据」）：查看类列表的项目集合——
     *  平台管理员与商户账号（merchant 非空）为 null＝不按项目过滤（商户账号只按商户）；其余按可触及项目。写入口不走这里。 */
    private static java.util.Set<String> readProjects(AuthorizationService.ProjectReach reach, String merchant) {
        return reach.platformAdmin() || merchant != null ? null : reach.organizationIds();
    }

    private final FinanceRepository repository;
    @org.springframework.beans.factory.annotation.Autowired
    private com.complex.platform.settlement.InternalPayDayService merchantPayDays;
    private final AuditedOperationExecutor operations;
    private final AuditEventService auditEventService;
    private final AuthorizationService authorizationService;
    private final com.complex.platform.common.BusinessDayResolver businessDayResolver;
    private final com.complex.platform.finance.gateway.PaymentGatewayRouter paymentGateway;
    // 跨模块闭环②a：MDM 高风险门控（terminal 模块 public 服务）。依赖方向 finance→terminal 无环
    // （finance 已先引用 terminal.TerminalDeviceRepository 为证；terminal 不引用 finance）。
    // 可为 null=门控未接（旧构造/兼容路径）。
    private final com.complex.platform.terminal.MdmService mdmService;
    // 第三轮裁决第 4 条：登记收付款后回调合同域推进「押金抵扣中」「欠费追缴中」结算单（合同域实现）。构造器 @Lazy 注入防初始化环
    // （与合同域注入 TerminationSettlementPort 同范式）；旧构造传 null＝不回调（不接合同域的单测）。
    private final TerminationSettlementProgressPort settlementProgress;

    // Stage B（审计 A2，适用所有退款）：退款分级授权引擎 + 功能标志（默认关）。用字段注入以免改既有多处构造点；
    // 可为 null（旧构造/单测未注入）；包私有便于单测置位。开标志后超额财务退款须复核（见 requireRefundTierAuthorized）。
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    RefundAuthorizationService refundAuthorizationService;

    // 第十八批 BK 段第 384 条 384-R2（PGM:664「单店层面的财务工作——……差异认定……由该酒吧对应的财务 BP 负责」）：库存差异过账按盘点单范围闸
    // （商户账号按本商户，不挂商户的账号按过账码可触及盘点库房所在综合体），台账行带该综合体。字段注入以免改既有构造点；
    // 为空（旧构造/单测未注入）时照旧按商户比对、台账行不带项目。
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    com.complex.platform.inventory.InventoryProjectScope stocktakeScope;

    // FS-017：存酒退出承接垫付追收回写端口（inventory 域实现；@Lazy 防初始化环；可为 null＝不回写）。
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    @org.springframework.context.annotation.Lazy
    SavedBottleRemedyRecoveryPort savedBottleRemedyRecovery;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    com.complex.platform.evidence.EvidenceAttachmentValidator refundEvidenceValidator;

    // 第十八批 AV 段第 305 条 305-R1：登记对账差异时取业务单号的平台侧归属（同包仓储，本类只加注入）；包内可见便于单测置桩。
    @org.springframework.beans.factory.annotation.Autowired
    JdbcReconciliationBusinessRefRepository reconciliationBusinessRefs;

    // 第十八批第 13 条（BSM 第 1597、1598 行）：商户应收应付金额变化短信（业务提交后发）。@Lazy 防初始化环；可为 null（单测手工构造）＝不发。
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    @org.springframework.context.annotation.Lazy
    com.complex.platform.merchantbilling.MerchantAmountChangeNotifier merchantAmountNotifier;

    // 第十八批 S 段第 158 条 158-R1（ENUM:191「以该笔差异所涉金额与「高价值判定」条所配的同一金额阈值比较」）：复用全平台高价值阈值，不另设配置；
    // 可为 null（单测手工构造）＝按阈值未配置处理（ENUM:191「阈值未配置一律按高价值处理」）。
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    com.complex.platform.inventory.HighValueThresholdPort highValueThresholds;

    // 第十八批 AL 段第 245 条 245-R1（ENUM:190「日结锁定后的补录须上级审批」；PGM:528；PGM:529）：锁账补录进统一审批（建复核单、回读审批链）。
    // @Lazy 防初始化环；包私有便于单测置位。
    @org.springframework.beans.factory.annotation.Autowired
    @org.springframework.context.annotation.Lazy
    com.complex.platform.governance.review.SupervisorReviewService reviews;
    @org.springframework.beans.factory.annotation.Autowired
    @org.springframework.context.annotation.Lazy
    private com.complex.platform.customer.StoredValueCounterTopupService counterTopups;

    @org.springframework.beans.factory.annotation.Autowired
    @org.springframework.context.annotation.Lazy
    com.complex.platform.governance.review.SupervisorReviewRepository supervisorReviews;

    // 第十八批 AL 段第 253 条 253-R2（BSM:1642「必须写原因和责任人」）：锁账补录责任人核账号存在（同人工补录）。
    @org.springframework.beans.factory.annotation.Autowired
    com.complex.platform.access.AccessRepository accessRepository;

    // 第十八批 AM 段第 241 条 241-R1（BSM:1803「审批通过后的发放进入应付款项台账，走付款确认」；第十八批裁决 55「所有应付都先走付款确认」）：
    // 出款闸与台账发起付款确认。包私有便于单测置位；手工构造未注入时出款一律 409 PAYMENT_CONFIRMATION_REQUIRED（fail-closed）。
    @org.springframework.beans.factory.annotation.Autowired
    PaymentConfirmationService paymentConfirmations;

    // 第十八批 ET 段第 753 条 753-R3（BSM:1804）：封账前逐类核对四流。@Lazy 防初始化环。
    @org.springframework.beans.factory.annotation.Autowired
    @org.springframework.context.annotation.Lazy
    FinanceFourFlowCheckService fourFlowChecks;

    // 第 828 条：查看台账的人所属公司，与换账户审批认收款公司同一取法。
    @org.springframework.beans.factory.annotation.Autowired
    private com.complex.platform.settlement.InternalPriceScope payeeCompanies;

    /** 往来来源类型中文名（未知值原样）。 */
    public static String sourceTypeLabel(String sourceType) {
        return arApLabel(AR_AP_SOURCE_TYPE_LABELS, sourceType);
    }

    /** 往来对方是商户才发（通知器内判定）；visibleOn 为空＝不写异议截止日。181-R1 起包内可见，对账差异复核通过后发认定结果同用。 */
    void notifyMerchantAmount(String counterpartyId, String event, long amountCent, String reason, LocalDate visibleOn,
                                      String projectId, String refKey) {
        if (merchantAmountNotifier != null) {
            merchantAmountNotifier.notifyAfterCommit(counterpartyId, event, amountCent, reason, null, visibleOn, projectId, refKey);
        }
    }

    private static LocalDate today() {
        return LocalDate.now(com.complex.platform.common.LocalZone.ID);
    }

    private org.springframework.transaction.support.TransactionTemplate refundTransactions;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setRefundTransactionManager(org.springframework.transaction.PlatformTransactionManager manager) {
        refundTransactions = new org.springframework.transaction.support.TransactionTemplate(manager);
        refundTransactions.setPropagationBehavior(org.springframework.transaction.TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    }

    private <T> T refundTransaction(Supplier<T> action) {
        if (refundTransactions == null) {
            throw ApiException.conflict("REFUND_TRANSACTION_UNAVAILABLE", "退款事务管理器不可用，不能发起外部出款");
        }
        return refundTransactions.execute(status -> action.get());
    }

    @org.springframework.beans.factory.annotation.Autowired
    public FinanceService(
            FinanceRepository repository,
            AuditedOperationExecutor operations,
            AuditEventService auditEventService,
            AuthorizationService authorizationService,
            com.complex.platform.common.BusinessDayResolver businessDayResolver,
            com.complex.platform.finance.gateway.PaymentGatewayRouter paymentGateway,
            com.complex.platform.terminal.MdmService mdmService,
            @org.springframework.context.annotation.Lazy TerminationSettlementProgressPort settlementProgress
    ) {
        this.repository = repository;
        this.operations = operations;
        this.auditEventService = auditEventService;
        this.authorizationService = authorizationService;
        this.businessDayResolver = businessDayResolver;
        this.paymentGateway = paymentGateway;
        this.mdmService = mdmService;
        this.settlementProgress = settlementProgress;
    }

    /** 兼容构造（第三轮前的七参形）：不接合同域回调。 */
    public FinanceService(
            FinanceRepository repository,
            AuditedOperationExecutor operations,
            AuditEventService auditEventService,
            AuthorizationService authorizationService,
            com.complex.platform.common.BusinessDayResolver businessDayResolver,
            com.complex.platform.finance.gateway.PaymentGatewayRouter paymentGateway,
            com.complex.platform.terminal.MdmService mdmService
    ) {
        this(repository, operations, auditEventService, authorizationService, businessDayResolver, paymentGateway,
                mdmService, null);
    }

    /**
     * 向后兼容构造：未提供支付渠道路由 / MDM 门控时，使用"开关关"语义占位路由且门控未接（mdmService=null）。
     * 供既有单测构造（开关默认关，行为与生产默认一致）。
     */
    public FinanceService(
            FinanceRepository repository,
            AuditedOperationExecutor operations,
            AuditEventService auditEventService,
            AuthorizationService authorizationService,
            com.complex.platform.common.BusinessDayResolver businessDayResolver,
            com.complex.platform.finance.gateway.PaymentGatewayRouter paymentGateway
    ) {
        this(repository, operations, auditEventService, authorizationService, businessDayResolver,
                paymentGateway, null);
    }

    /**
     * 向后兼容构造：未提供支付渠道路由时，使用"开关关"语义的占位路由（不调外部渠道）。
     * 供既有单测构造（开关默认关，行为与生产默认一致）。
     */
    public FinanceService(
            FinanceRepository repository,
            AuditedOperationExecutor operations,
            AuditEventService auditEventService,
            AuthorizationService authorizationService,
            com.complex.platform.common.BusinessDayResolver businessDayResolver
    ) {
        this(repository, operations, auditEventService, authorizationService, businessDayResolver,
                com.complex.platform.finance.gateway.PaymentGatewayRouter.alwaysDisabled(), null);
    }

    public PageResponse<ArApItemRecord> listArApItems(String keyword, int page, int size) {
        return listArApItems(keyword, null, page, size);
    }

    /** 第十八批 R 段 143-R4：lockedDayCloseId 非空时只列被该日结锁定的台账（日结页面「本日结锁定的台账」），范围同上。 */
    public PageResponse<ArApItemRecord> listArApItems(String keyword, String lockedDayCloseId, int page, int size) {
        // 服务端真分页:租户 scope(currentMerchantScope)决定 merchant_id 谓词,keyword 跨 单号/方向/状态 服务端筛选。
        return operations.readPageResult(
                AuditedOperation.of(
                        "finance_ar_ap.viewed", "finance_ar_ap.view_failed",
                        "finance.ar_ap.view", "ar_ap_item"),
                () -> {
                    authorizationService.requirePermission("finance.ar_ap.view");
                    var actor = authorizationService.currentActor();
                    var reach = authorizationService.projectReach(actor, "finance.ar_ap.view");
                    String merchant = reach.platformAdmin() ? null : trimToNull(actor.merchantId());
                    Set<String> projects = readProjects(reach, merchant);
                    return repository.listArApItemsForProjects(merchant, projects,
                            projects == null ? null : payeeCompanies.companyOfUser(actor.id()),
                            keyword, page, size, payrollVisibleItems(FinancePayrollService.VIEW), trimToNull(lockedDayCloseId));
                }
        );
    }

    /** 第 23 条 23-R3 导出文件生成（带密码、不可复制不可编辑、带暗纹的 PDF，PGM:687）。 */
    @org.springframework.beans.factory.annotation.Autowired
    com.complex.platform.security.ExportFileService exportFiles;

    private static final List<String> AR_AP_EXPORT_COLUMNS = List.of("单据编号", "收付方向", "往来对象编号", "来源类型", "来源编号",
            "金额(分)", "已收付金额(分)", "未收付金额(分)", "币种", "到期日", "账期", "状态");

    /** 导出取数结果与所按的范围（商户号、项目集合；null＝不按该项收窄）。 */
    private record ArApExport(List<ArApItemRecord> items, String merchant, Set<String> projects) {
    }

    /** 导出所取的行（导出权限＋可触及范围，取全不分页）。 */
    public List<ArApItemRecord> listArApItemsForExport() {
        return arApExport("finance.ar_ap.export", FinancePayrollService.EXPORT).items();
    }

    /** 第 23 条 23-R4 可编辑版重取：按查看往来台账的权限与范围（finance.ar_ap.view）取全，不再要导出权限。 */
    public com.complex.platform.security.ExportFileService.Table arApViewTable() {
        return arApTable(arApExport("finance.ar_ap.view", FinancePayrollService.VIEW));
    }

    /** 按入口权限码（导出或查看）的可触及范围取全；工资类往来按同一入口的工资权限可见。 */
    private ArApExport arApExport(String permission, String payrollPermission) {
        authorizationService.requirePermission(permission);
        var actor = authorizationService.currentActor();
        var reach = authorizationService.projectReach(actor, permission);
        String merchant = reach.platformAdmin() ? null : trimToNull(actor.merchantId());
        Set<String> projects = readProjects(reach, merchant);
        List<ArApItemRecord> items = new java.util.ArrayList<>();
        for (int page=1;;page++) {
            var result = repository.listArApItemsForProjects(merchant,
                    projects, null, null, page, 200, payrollVisibleItems(payrollPermission), null);
            items.addAll(result.items());
            if (result.items().isEmpty() || items.size() >= result.total()) break;
        }
        return new ArApExport(items, merchant, projects);
    }

    public com.complex.platform.security.ExportFileService.ExportFile exportArApItems() {
        try {
            ArApExport data = arApExport("finance.ar_ap.export", FinancePayrollService.EXPORT);
            var table = arApTable(data);
            var file = exportFiles.create("finance_ar_ap_ledger", table.title(), table.filters(), table.columns(), table.rows());
            auditEventService.recordSuccess(
                    "finance_ar_ap.exported",
                    "finance.ar_ap.export",
                    "ar_ap_export",
                    file.id(),
                    "req_" + UUID.randomUUID(),
                    null,
                    Map.of("row_count", data.items().size(), "format", "pdf", "export_file_id", file.id())
            );
            return file;
        } catch (RuntimeException exception) {
            auditEventService.recordFailure(
                    "finance_ar_ap.export_failed",
                    "finance.ar_ap.export",
                    "ar_ap_export",
                    "unknown",
                    "req_" + UUID.randomUUID(),
                    null,
                    exception instanceof ApiException apiException ? apiException.code() : "INTERNAL_ERROR"
            );
            throw exception;
        }
    }

    /** 导出内容：十二列同 AR_AP_EXPORT_COLUMNS；导出记录 filters 记 merchant_id 与 project_ids（null＝不按该项收窄）。 */
    private static com.complex.platform.security.ExportFileService.Table arApTable(ArApExport data) {
        Map<String, Object> filters = new java.util.LinkedHashMap<>();
        filters.put("merchant_id", data.merchant());
        filters.put("project_ids", data.projects() == null ? null : new java.util.TreeSet<>(data.projects()));
        // 第十八批 BX 段 372-R4（第十八批裁决 77）：导出记录与可编辑版重取记下所用外审数据时段（无时段为空）
        filters.put("data_window", com.complex.platform.access.AuditDataWindow.current().map(com.complex.platform.access.AuditDataWindow::label).orElse(null));
        return new com.complex.platform.security.ExportFileService.Table("应收应付台账", filters, AR_AP_EXPORT_COLUMNS,
                data.items().stream().map(FinanceService::arApExportRow).toList());
    }

    /** 导出一行（列同 AR_AP_EXPORT_COLUMNS；枚举翻中文；内部核算行 source_id 记付款单号，来源编号同台账页取业务单号）。 */
    private static List<String> arApExportRow(ArApItemRecord item) {
        return java.util.Arrays.asList(item.itemNo(), arApLabel(AR_AP_DIRECTION_LABELS, item.direction()), item.counterpartyId(),
                arApLabel(AR_AP_SOURCE_TYPE_LABELS, item.sourceType()),
                "internal_accounting".equals(item.direction()) && item.sourceDoc() != null ? item.sourceDoc() : item.sourceId(),
                String.valueOf(item.amountCent()),
                String.valueOf(item.paidAmountCent()), String.valueOf(item.unpaidAmountCent()), item.currency(),
                item.dueDate() == null ? null : item.dueDate().toString(), item.accountingPeriod(),
                arApLabel(AR_AP_STATUS_LABELS, item.status()));
    }

    /** 枚举列翻中文：命中映射用中文，未知值（含 null）原样返回不吞值。 */
    private static String arApLabel(Map<String, String> labels, String raw) {
        return raw == null ? null : labels.getOrDefault(raw, raw);
    }

    @com.complex.platform.gate.GuardedAction(capability = "finance.ar_ap.manage", admissionAction = "finance.locked_backfill", objectType = "ar_ap_item")
    @Transactional
    public ArApItemRecord createArApItem(ArApItemRequest request) {
        return executeWrite(
                "createArApItem",
                request == null ? null : request.idempotencyKey(),
                request,
                ArApItemRecord.class,
                "finance_ar_ap.created",
                "finance_ar_ap.create_failed",
                "finance.ar_ap.manage",
                "ar_ap_item",
                () -> createItem(request, false, null, null)
        );
    }

    /**
     * 🔴 P2:显式项目归属过账(覆盖 token 项目域)。结算过账用:ticket_distribution 传 bill.projectId、
     * platform_incentive_subsidy 传 null(平台域)——不继承过账人 token 域,保项目公司聚合口径正确。
     * explicitProjectId 可为 null(=平台域)。鉴权/审计/幂等同 createArApItem(request)。
     */
    public ArApItemRecord createArApItem(ArApItemRequest request, String explicitProjectId) {
        return executeWrite(
                "createArApItem",
                request == null ? null : request.idempotencyKey(),
                request,
                ArApItemRecord.class,
                "finance_ar_ap.created",
                "finance_ar_ap.create_failed",
                "finance.ar_ap.manage",
                "ar_ap_item",
                () -> createItem(request, true, explicitProjectId, null)
        );
    }

    /**
     * 第十八批 AK 段第 225 条 225-R1（PGM:664「单店层面的财务工作——……异常单据处置……——由该酒吧对应的财务 BP 负责」）：显式商户与项目归属过账。
     * 没有商户号的平台侧财务 BP 处置酒吧账单异常「作废并冲正」挂退款应付时用——按账单所属酒吧及其综合体落账、判锁，与商户侧主管办理时
     * 落的归属相同；不取过账人的商户范围（其没有商户号，取即 403 MERCHANT_SCOPE_REQUIRED）。准入闸、审计、幂等同 createArApItem(request)。
     */
    @com.complex.platform.gate.GuardedAction(capability = "finance.ar_ap.manage", admissionAction = "finance.locked_backfill", objectType = "ar_ap_item")
    @Transactional
    public ArApItemRecord createArApItem(ArApItemRequest request, String explicitMerchantId, String explicitProjectId) {
        return executeWrite(
                "createArApItem",
                request == null ? null : request.idempotencyKey(),
                request,
                ArApItemRecord.class,
                "finance_ar_ap.created",
                "finance_ar_ap.create_failed",
                "finance.ar_ap.manage",
                "ar_ap_item",
                () -> createItem(request, true, explicitProjectId, requireText(explicitMerchantId, "merchant_id"))
        );
    }

    @com.complex.platform.gate.GuardedAction(capability = "finance.payment.register")
    @Transactional
    public ArApPaymentResponse registerArApPayment(String arApItemId, ArApPaymentRequest request) {
        String itemId = requireText(arApItemId, "ar_ap_item_id");
        requireArApBeforeReplay(itemId, "finance.payment.register", "finance_payment.register_failed",
                request == null ? null : request.idempotencyKey());
        return executeWrite(
                "createArApPayment:" + itemId,
                request == null ? null : request.idempotencyKey(),
                request,
                ArApPaymentResponse.class,
                "finance_payment.registered",
                "finance_payment.register_failed",
                "finance.payment.register",
                "ar_ap_payment",
                () -> registerPayment(itemId, request)
        );
    }

    /**
     * 第十八批 AM 段第 241 条 241-R1（BSM:1803「付款确认按全平台统一的审批模型执行——发起时指定这条主线的最终审批人……」；第十八批裁决 55、65、68
     * 「同收款方、同类型、同综合体可勾选合发」）：台账勾选款项合并发起一张付款确认。范围闸放在幂等之前：逐笔沿用登记付款的 requireArApBeforeReplay
     * （项目与商户范围、工资应付须走工资专用入口、采购应付须为当前有效应付）；写内按单号顺序锁台账行，未付额 ≤ 0 时 409 AR_AP_ITEM_SETTLED（页面
     * 未刷新时会遇到）。分红应付的直接受益人为主理人（PGM:529「申请人与直接受益人不得审批与自己相关的申请」）。
     */
    @com.complex.platform.gate.GuardedAction(capability = "finance.payment.register")
    @Transactional
    public PaymentConfirmationService.Confirmation requestArApPaymentConfirmation(ArApPaymentConfirmationRequest request) {
        String key = request == null ? null : request.idempotencyKey();
        List<String> ids = request == null || request.arApItemIds() == null ? List.of() : request.arApItemIds().stream()
                .map(id -> trimToNull(id)).filter(java.util.Objects::nonNull).distinct().sorted().toList();
        for (String id : ids) {
            requireArApBeforeReplay(id, "finance.payment.register", "finance.payment_confirmation.request_failed", key);
        }
        return executeWrite(
                "createArApPaymentConfirmation",
                key,
                request,
                PaymentConfirmationService.Confirmation.class,
                "finance.payment_confirmation.requested",
                "finance.payment_confirmation.request_failed",
                "finance.payment.register",
                "payment_confirmation",
                () -> {
                    ArApPaymentConfirmationRequest actual = requireRequest(request);
                    if (ids.isEmpty()) {
                        throw ApiException.badRequest("VALIDATION_FAILED", "ar_ap_item_ids is required");
                    }
                    List<PaymentConfirmationService.Target> targets = new java.util.ArrayList<>();
                    for (String id : ids) {
                        ArApItemRecord item = repository.findArApItemByIdForUpdate(id)
                                .orElseThrow(() -> ApiException.notFound("AR_AP_ITEM_NOT_FOUND", "应收应付款项不存在或已被删除"));
                        if (item.unpaidAmountCent() <= 0) {
                            throw ApiException.conflict("AR_AP_ITEM_SETTLED", "该笔应付已结清");
                        }
                        String type = PaymentConfirmationService.arApPaymentType(item.sourceType());
                        targets.add(new PaymentConfirmationService.Target(type, "ar_ap_item", item.id(), item.unpaidAmountCent(), item.projectId(),
                                item.merchantId(), item.counterpartyId(), type.startsWith("dividend_") ? item.counterpartyId() : null,
                                item.itemNo() + "（" + (item.displayLabel() != null ? item.displayLabel() : sourceTypeLabel(item.sourceType())) + "）"
                                        + java.math.BigDecimal.valueOf(item.unpaidAmountCent(), 2).toPlainString() + " 元，"
                                        + (item.dueDate() == null ? "到期日未定" : "到期 " + item.dueDate()),
                                "receivable".equals(item.direction())));
                    }
                    return paymentConfirmations.request(targets, actual.idempotencyKey(), actual.reason(), actual.finalApproverId(),
                            actual.parallelLines());
                }
        );
    }

    /**
     * S6：按 (direction, source_type, source_id) 判断分录是否存在。
     * 供 bar 域赠饮冲销前判断「原应付到底挂没挂出」——商户让利型/自营吧核销时不挂应付,
     * 冲正若不查存在性会凭空造一笔反向分录(商户平白欠平台一笔钱)。
     */
    @Transactional(readOnly = true)
    public boolean arApItemExistsBySource(String direction, String sourceType, String sourceId) {
        return repository.existsArApItemBySource(direction, sourceType, sourceId);
    }

    /**
     * R5 T7 协同：判断某经营日是否已被锁定日结纳入（status='locked'）。
     * 供其他域（如 bar 反结）在改动结账后金额前校验，锁定则须走补录审批，不得直接冲减锁定日 net。
     * 第十八批 Z 段第 187 条 187-R1（ENUM:190「日结锁定后的补录须上级审批，且不改动已锁定的日结金额」；18R 143-R7、18S 161-R1）：
     * 按调用方传入的账单所属商户判（该酒吧 merchant、bar 范围日结），不再取操作人的商户范围——平台管理员处置时不被别家的封账拦住。
     */
    @Transactional(readOnly = true)
    public boolean isBusinessDayLocked(LocalDate businessDate, String merchantId) {
        if (businessDate == null) {
            return false;
        }
        return repository.lockedDailyCloseExistsForDate(businessDate, merchantId);
    }

    /**
     * 第十八批 R 段第 143 条 143-R1（ENUM:190「待生成、待确认、有差异、已确认、已锁定、已归档」；BSM:1682「按营业日生成日结批次。」）：
     * 生成日结＝待确认，防同日同范围重复并按七源汇总；日结闸在确认与锁定时拦（{@link #requireDailyCloseGates}），台账在锁定时才打锁。
     * 范围闸在幂等之前（{@link #requireDailyCloseScope}）。
     */
    @com.complex.platform.gate.GuardedAction(capability = "finance.daily_close.lock")
    @Transactional
    public DailyCloseRecord createDailyClose(DailyCloseRequest request) {
        DailyCloseRequest actual = requireRequest(request);
        requireDailyCloseScope(requireEnum(actual.scopeType(), DAILY_CLOSE_SCOPES, "scope_type"),
                requireText(actual.scopeId(), "scope_id"), "finance.daily_close.lock");
        return executeWrite(
                "createDailyClose",
                actual.idempotencyKey(),
                actual,
                DailyCloseRecord.class,
                "finance_daily_close.generated",
                "finance_daily_close.generate_failed",
                "finance.daily_close.lock",
                "finance_daily_close",
                () -> generateDailyClose(actual)
        );
    }

    /**
     * 143-R1 确认日结（PGM:664「单店层面的财务工作——日结确认与锁定……由该酒吧对应的财务 BP 负责」）：只收待确认；跑日结闸；
     * 按当前数据重算七源汇总；记确认时间。
     */
    @com.complex.platform.gate.GuardedAction(capability = "finance.daily_close.lock")
    @Transactional
    public DailyCloseRecord confirmDailyClose(String dailyCloseId, DailyCloseActionRequest request) {
        DailyCloseRecord dailyClose = requireDailyCloseInScope(dailyCloseId, "finance.daily_close.lock");
        return executeWrite(
                "confirmDailyClose:" + dailyClose.id(),
                request == null ? null : request.idempotencyKey(),
                request,
                DailyCloseRecord.class,
                "finance_daily_close.confirmed",
                "finance_daily_close.confirm_failed",
                "finance.daily_close.lock",
                "finance_daily_close",
                () -> {
                    if (!"pending_confirm".equals(dailyClose.status())) {
                        throw ApiException.conflict("DAILY_CLOSE_NOT_PENDING", "该日结当前状态不能确认");
                    }
                    DailyCloseWindow w = requireDailyCloseGates(dailyClose);
                    Instant now = Instant.now();
                    summarizeDailyClose(dailyClose.id(), dailyClose.businessDate(), now, dailyClose.scopeType(), dailyClose.scopeId(),
                            w.dayFrom(), w.dayTo(), w.barFrom(), w.barTo(), w.barWindows());
                    return repository.saveDailyClose(new DailyCloseRecord(dailyClose.id(), dailyClose.businessDate(),
                            dailyClose.scopeType(), dailyClose.scopeId(), "confirmed",
                            dailyClose.lockedAt(), dailyClose.createdAt(), now, dailyClose.archivedAt(),
                            dailyClose.finalMarkCategories()));
                });
    }

    /**
     * 143-R1 锁定日结（BSM:2023「日结锁定后不能直接补录影响金额，必须上级审批通过后补录。」）：只收已确认；再跑一遍日结闸
     * （确认与锁定两处都拦）；记锁定时间，并给当日台账打锁。
     */
    @com.complex.platform.gate.GuardedAction(capability = "finance.daily_close.lock")
    @Transactional
    public DailyCloseRecord lockDailyClose(String dailyCloseId, DailyCloseActionRequest request) {
        DailyCloseRecord dailyClose = requireDailyCloseInScope(dailyCloseId, "finance.daily_close.lock");
        return executeWrite(
                "lockDailyClose:" + dailyClose.id(),
                request == null ? null : request.idempotencyKey(),
                request,
                DailyCloseRecord.class,
                "finance_daily_close.locked",
                "finance_daily_close.lock_failed",
                "finance.daily_close.lock",
                "finance_daily_close",
                () -> {
                    if (!"confirmed".equals(dailyClose.status())) {
                        throw ApiException.conflict("DAILY_CLOSE_NOT_CONFIRMED", "该日结当前状态不能锁定");
                    }
                    requireDailyCloseGates(dailyClose);
                    Instant now = Instant.now();
                    DailyCloseRecord locked = repository.saveDailyClose(new DailyCloseRecord(dailyClose.id(),
                            dailyClose.businessDate(), dailyClose.scopeType(), dailyClose.scopeId(),
                            "locked", now, dailyClose.createdAt(), dailyClose.confirmedAt(), dailyClose.archivedAt(),
                            dailyClose.finalMarkCategories()));
                    // R5 T7：把当日属于本 scope 的 ar_ap_items 打上 locked_day_close_id。第十八批 R 段 143-R7（ENUM:190「在原营业日的日结锁定表单上
                    // 关联显示该笔补录的金额与情况」；PGM:664 单店日结由该酒吧对应的财务 BP 负责）：merchant、bar 范围只锁该日结商户（scope_id，
                    // 与 dailyCloseProject 同把它当商户）的台账，平台侧财务锁某家酒吧的日结不再把别家当日台账锁到这一张上；
                    // 第 161 条 161-R3 删去 ticketing、amusement 范围（第十八批裁决 35「游乐等按综合体逐日查」），不再有按操作人商户范围打锁的日结。
                    // 第十八批 S 段第 161 条 161-R2（第十八批裁决 35「酒吧逐店逐日查；游乐等按综合体逐日查」；PGM:664）：project 范围＝该综合体除酒吧外的业务，
                    // 只锁属该综合体（台账项目，空则取商户所属项目）且商户不是酒吧的当日台账，不再取操作人商户范围
                    // （平台侧财务不再 403 MERCHANT_SCOPE_REQUIRED，平台管理员不再把全平台当日台账锁到这一张上）。
                    if ("project".equals(dailyClose.scopeType())) {
                        repository.lockProjectArApItemsForDailyClose(dailyClose.id(), dailyClose.businessDate(), dailyClose.scopeId());
                        return locked;
                    }
                    repository.lockArApItemsForDailyClose(dailyClose.id(), dailyClose.businessDate(), dailyClose.scopeId());
                    return locked;
                });
    }

    /**
     * 第十八批 R 段第 143 条 143-R2（ENUM:190「需要逐类标记为最终的数据集有五类：……由各域主管公司的财务岗在该营业日闭店之后完成核对并逐类标记」
     * 「标记后不可撤销，事后发现错误只能走冲正，不得改回未最终。」）：待确认的日结按类标记为最终——闭店之后才能标（闭店时刻按日结所属综合体，
     * 酒吧按该酒吧，{@link com.complex.platform.common.BusinessDayResolver#closeAt}），每类只标一次，不提供撤销或修改；标记人由统一留痕记录。
     */
    @com.complex.platform.gate.GuardedAction(capability = "finance.daily_close.lock")
    @Transactional
    public DailyCloseRecord markDailyCloseFinal(String dailyCloseId, DailyCloseActionRequest request) {
        DailyCloseRecord dailyClose = requireDailyCloseInScope(dailyCloseId, "finance.daily_close.lock");
        return executeWrite(
                "markDailyCloseFinal:" + dailyClose.id(),
                request == null ? null : request.idempotencyKey(),
                request,
                DailyCloseRecord.class,
                "finance_daily_close.final_marked",
                "finance_daily_close.final_mark_failed",
                "finance.daily_close.lock",
                "finance_daily_close",
                () -> {
                    String category = requireEnum(request == null ? null : request.category(), FINAL_MARK_CATEGORIES.keySet(),
                            "category");
                    if (!"pending_confirm".equals(dailyClose.status())) {
                        throw ApiException.conflict("DAILY_CLOSE_NOT_PENDING", "该日结当前状态不能标记为最终");
                    }
                    String scopeType = dailyClose.scopeType();
                    String scopeId = dailyClose.scopeId();
                    String bar = "bar".equals(scopeType) ? scopeId
                            : "merchant".equals(scopeType) ? businessDayResolver.barOfMerchant(scopeId) : null;
                    Instant now = Instant.now();
                    if (now.isBefore(businessDayResolver.closeAt(dailyCloseProject(scopeType, scopeId), bar,
                            dailyClose.businessDate()).toInstant())) {
                        throw ApiException.conflict("FINAL_MARK_BEFORE_CLOSE", "该营业日尚未闭店，闭店之后才能标记");
                    }
                    if (dailyClose.finalMarkCategories().contains(category)) {
                        throw ApiException.conflict("FINAL_MARK_EXISTS", "该类数据已标记为最终，不可撤销");
                    }
                    // 第十八批 V 段第 159 条 159-R6（BSM:1777「该预览单在上月最后一个营业日的五类数据……全部标记为最终之后自动生成，不设固定生成时点」；
                    // DEC-R8-45；第十八批裁决 35「酒吧逐店逐日查；游乐等按综合体逐日查」）：营业日按起算日命名（ENUM:190），当月最后一个营业日即该月最后
                    // 一个日历日。本次标记让该单位（酒吧按该店，综合体按 project 范围；非酒吧商户的 merchant 范围不是检查单位）这一天五类齐全时，
                    // 提交后发事件由分红出该月预览；同日另一张日结已标过该类的不重发，幂等重放不重跑本闭包。
                    LocalDate day = dailyClose.businessDate();
                    String unitProject = bar == null && "project".equals(scopeType) ? scopeId : null;
                    boolean monthEnd = day.plusDays(1).getDayOfMonth() == 1 && (bar != null || unitProject != null);
                    Set<String> unitMarked = monthEnd
                            ? new java.util.HashSet<>(repository.finalMarkCategoriesByDay(bar, unitProject, day, day).getOrDefault(day, Set.of()))
                            : Set.of();
                    repository.saveDailyCloseFinalMark(dailyClose.id(), category, now);
                    if (monthEnd && refundEvents != null && unitMarked.add(category)
                            && unitMarked.containsAll(FINAL_MARK_CATEGORIES.keySet())) {
                        refundEvents.publishEvent(new MonthEndBusinessDayFinal(bar, unitProject, java.time.YearMonth.from(day)));
                    }
                    return withShiftDifference(repository.findDailyCloseById(dailyClose.id()).orElseThrow());
                });
    }

    /**
     * 第十八批 V 段第 159 条 159-R6（BSM:1777；DEC-R8-45）：某单位（barId 非空＝该酒吧；否则 projectId＝该综合体）当月最后一个营业日的五类数据
     * 刚全部标记为最终；标记提交后由分红监听出该月预览（{@code DividendService#onMonthEndBusinessDayFinal}）。
     */
    public record MonthEndBusinessDayFinal(String barId, String projectId, java.time.YearMonth month) {
    }

    /**
     * 第十八批 R 段第 143 条 143-R5（第十八批裁决 33「锁定后，由该店持日结锁定权限的财务 BP 点「归档」；归档后只读可查，
     * 锁定后补录照常走上级审批。与设备「报废后可归档」同一办法。」；ENUM:190「……已锁定、已归档」）：只收已锁定，记归档时间；
     * 不动七源汇总与台账锁（归档日照样拦直接改账，补录照常走审批）。已归档为终态，确认、锁定、标记、归档对它都按状态拒。
     */
    @com.complex.platform.gate.GuardedAction(capability = "finance.daily_close.lock")
    @Transactional
    public DailyCloseRecord archiveDailyClose(String dailyCloseId, DailyCloseActionRequest request) {
        DailyCloseRecord dailyClose = requireDailyCloseInScope(dailyCloseId, "finance.daily_close.lock");
        return executeWrite(
                "archiveDailyClose:" + dailyClose.id(),
                request == null ? null : request.idempotencyKey(),
                request,
                DailyCloseRecord.class,
                "finance_daily_close.archived",
                "finance_daily_close.archive_failed",
                "finance.daily_close.lock",
                "finance_daily_close",
                () -> {
                    if (!"locked".equals(dailyClose.status())) {
                        throw ApiException.conflict("DAILY_CLOSE_NOT_LOCKED", "只有已锁定的日结可以归档");
                    }
                    return repository.saveDailyClose(new DailyCloseRecord(dailyClose.id(), dailyClose.businessDate(),
                            dailyClose.scopeType(), dailyClose.scopeId(), "archived",
                            dailyClose.lockedAt(), dailyClose.createdAt(), dailyClose.confirmedAt(), Instant.now(),
                            dailyClose.finalMarkCategories()));
                });
    }

    @com.complex.platform.gate.GuardedAction(capability = "finance.payment_intent.create")
    @Transactional
    public PaymentIntentRecord createPaymentIntent(PaymentIntentRequest request) {
        return executeWrite(
                "createPaymentIntent",
                request == null ? null : request.idempotencyKey(),
                request,
                PaymentIntentRecord.class,
                "payment.intent_created",
                "payment.intent_failed",
                "finance.payment_intent.create",
                "finance_payment_intent",
                () -> createIntent(request)
        );
    }

    public Optional<PaymentIntentRecord> findPaymentIntentForUpdate(String paymentIntentId) {
        return repository.findPaymentIntentByIdForUpdate(paymentIntentId);
    }

    /**
     * ROOT-03-R18 客人重新发起付款前查旧单（只读，不改任何记录）：待付单已有渠道单号且渠道查单报已收款＝true（调用方按到账处理）；
     * 渠道未启用、付款单不存在或不在待付、尚无渠道单号（不可能付成）、渠道报未付＝false（可重新拉起）。渠道查不了（未配置）照常抛出，调用方不重新拉起。
     */
    public boolean gatewayReportsPaid(String paymentIntentId) {
        if (paymentGateway == null || !paymentGateway.isGatewayEnabled()) {
            return false;
        }
        PaymentIntentRecord intent = repository.findPaymentIntentById(paymentIntentId).orElse(null);
        if (intent == null || !"created".equals(intent.status()) || intent.gatewayRef() == null || intent.gatewayRef().isBlank()
                || intent.gatewayProvider() == null || "reserved".equals(intent.gatewayProvider())) {
            return false;
        }
        var result = paymentGateway.queryStatus(intent.gatewayRef());
        if (result == null || result.requiresInternalFallback()) {
            throw ApiException.conflict("PAYMENT_GATEWAY_UNAVAILABLE", "支付渠道未配置，暂不能重新发起付款");
        }
        return result.status() == com.complex.platform.finance.gateway.PaymentGatewayResult.Status.SUCCEEDED;
    }

    /** M006-027：仅信任已启用渠道的服务端查询结果，不能用内部成功标志代替收款。 */
    @Transactional
    public PaymentIntentRecord confirmOnlinePaymentIntent(String paymentIntentId, String payeeMerchantId, String fundMode) {
        if (paymentGateway == null || !paymentGateway.isGatewayEnabled()) {
            throw ApiException.conflict("PAYMENT_GATEWAY_UNAVAILABLE", "支付渠道未启用");
        }
        PaymentIntentRecord intent = repository.findPaymentIntentByIdForUpdate(paymentIntentId)
                .orElseThrow(() -> ApiException.notFound("PAYMENT_INTENT_NOT_FOUND", "支付意向不存在"));
        if (!Set.of("wechat", "alipay", "unionpay").contains(intent.channel())
                || intent.gatewayRef() == null || intent.gatewayRef().isBlank()
                || intent.gatewayProvider() == null || intent.gatewayProvider().isBlank()
                || "reserved".equals(intent.gatewayProvider())) {
            throw ApiException.conflict("PAYMENT_GATEWAY_UNAVAILABLE", "支付渠道尚未返回有效支付单");
        }
        var result = paymentGateway.queryStatus(intent.gatewayRef());
        if (result == null || result.requiresInternalFallback()) {
            throw ApiException.conflict("PAYMENT_GATEWAY_UNAVAILABLE", "支付渠道未配置");
        }
        if (result.status() != com.complex.platform.finance.gateway.PaymentGatewayResult.Status.SUCCEEDED) {
            throw ApiException.conflict("PAYMENT_NOT_SUCCEEDED", "支付渠道尚未确认收款成功");
        }
        var confirmed = result.confirmedPayment();
        if (confirmed == null
                || !java.util.Objects.equals(intent.gatewayProvider(), result.gatewayProvider())
                || !java.util.Objects.equals(intent.gatewayRef(), result.gatewayRef())
                || !java.util.Objects.equals(intent.gatewayRef(), confirmed.gatewayRef())
                || !intent.businessOrderType().equals(confirmed.businessOrderType())
                || !intent.businessOrderId().equals(confirmed.businessOrderId())
                || intent.amountCent() != confirmed.amountCent()
                || !intent.currency().equals(confirmed.currency())
                || !intent.channel().equals(confirmed.channel())
                || !java.util.Objects.equals(payeeMerchantId, confirmed.payeeMerchantId())
                || !java.util.Objects.equals(fundMode, confirmed.fundMode())) {
            throw ApiException.conflict("PAYMENT_CONFIRMATION_MISMATCH", "支付渠道确认与本次充值单不一致");
        }
        if ("succeeded".equals(intent.status())) return intent;
        if (!"created".equals(intent.status())) {
            throw ApiException.conflict("PAYMENT_INTENT_NOT_PENDING", "支付意向不在待支付状态");
        }
        recordInternalAccountingRevenue(intent.id(), intent.businessOrderType(), intent.businessOrderId(), intent.amountCent());
        return repository.savePaymentIntent(new PaymentIntentRecord(intent.id(), intent.businessOrderType(),
                intent.businessOrderId(), intent.amountCent(), intent.currency(), intent.channel(), "succeeded",
                result.gatewayProvider(), result.gatewayRef(), result.status().name(), intent.createdAt(), Instant.now()));
    }

    /** 按 id 查支付意图（储值充值/会员开通：入账前校验支付意图存在且已成功）。 */
    public Optional<PaymentIntentRecord> findPaymentIntent(String paymentIntentId) {
        if (paymentIntentId == null || paymentIntentId.isBlank()) {
            return Optional.empty();
        }
        return repository.findPaymentIntentById(paymentIntentId);
    }

    /**
     * 将支付意图标记为成功（占位代替真实支付渠道回调）。储值充值 / 付费会员开通在测试与本地联调期
     * 通过本方法把绑定的支付意图置 succeeded，再由各自服务校验后入账，保证"无支付不入账"。
     * 真实支付渠道接入后由渠道回调驱动此状态。
     */
    @Transactional
    public PaymentIntentRecord markPaymentIntentSucceeded(String paymentIntentId) {
        PaymentIntentRecord intent = repository.findPaymentIntentById(paymentIntentId)
                .orElseThrow(() -> ApiException.notFound("PAYMENT_INTENT_NOT_FOUND", "支付意向不存在或已被删除"));
        if ("succeeded".equals(intent.status())) {
            return intent;
        }
        if (!"created".equals(intent.status())) {
            throw ApiException.conflict("PAYMENT_INTENT_NOT_PENDING", "支付意向不在待支付状态");
        }
        // F2 内部核算归集：支付意图确认成功（created→succeeded，本方法早返回保证单次）即为收入确认点——
        // 票务/储值/会员（及经票务权益的游乐）收入按 direction=internal_accounting 写内部核算台账，供对账/内部核算下钻。
        // 按裁定 C1，internal_accounting 不并入 revenue.net（net 仍取业务表）。同事务（@Transactional）写入。
        recordInternalAccountingRevenue(intent.id(), intent.businessOrderType(), intent.businessOrderId(), intent.amountCent());
        return repository.savePaymentIntent(new PaymentIntentRecord(
                intent.id(),
                intent.businessOrderType(),
                intent.businessOrderId(),
                intent.amountCent(),
                intent.currency(),
                intent.channel(),
                "succeeded",
                intent.createdAt(),
                Instant.now()));
    }

    /**
     * F2 内部核算归集：每笔成功支付意图生成一条 direction=internal_accounting 的内部核算台账（平台自营经营收入归集）。
     * 幂等键 = paymentIntentId（每笔支付意图唯一，markPaymentIntentSucceeded 早返回保证单次触发）——
     * 修正此前用 businessOrderType+businessOrderId 派生 id 的缺陷：储值/会员的 businessOrderId=customerId，
     * 同客户多次充值/开通会命中同一 id 被 ON CONFLICT DO UPDATE 覆盖、少计收入。台账行按来源唯一（uq_ar_ap_items_direction_source），source_id 同样记支付意图号，
     * 否则同一订单第二笔到账（旧付款单迟到、要原路待退的）或同一客人第二次充值入账就撞键回滚；业务单号记在来源明细供追溯。
     * 内部核算=已确认收入，paid=amount、unpaid=0、settled；不并入 revenue.net（C1）；无 merchant scope（平台口径）。
     */
    private void recordInternalAccountingRevenue(String paymentIntentId, String sourceType, String sourceId, long amountCent) {
        String type = trimToNull(sourceType);
        String id = trimToNull(sourceId);
        String intentId = trimToNull(paymentIntentId);
        if (type == null || id == null || intentId == null || amountCent <= 0) {
            return;
        }
        // AUD-059：商户卡充值(stored_value_topup_merchant)不是平台经营收入——商户预收模式钱归商户、平台代收模式为平台预收负债，
        // 二者都不得计入平台内部核算收入。此处跳过；平台代收的消费结算由 recordStoredValueMerchantPayable 逐笔挂应付商户。
        // 第十八批 P 段第 132 条：订台定金(bar_reservation_deposit)同样跳过——BSM:1062 与 DEC-R3-2026-08-04-04「定金直接进该卡座所属的酒吧商户」，
        // 决策台账 §16「顶层平台公司不直接取得酒吧消费收入」，ENUM:103 达标原路退回、付款时不是收入；商户侧以订台行进日结订台定金源，
        // 没收后按第 131 条计入该商户营业额与抽成基数。
        // 第十八批 Q 段第 139 条：客人扫码点单线上付(bar_scan_order)同样跳过——决策台账 §17「客人仍向酒吧全额付款，酒吧确认对客收入」，
        // §16「顶层平台公司不直接取得酒吧消费收入」；酒吧消费收入归该酒吧商户，以成单时账单的 aggregate_pay 收款计入酒吧收入。
        if ("stored_value_topup_merchant".equals(type) || "bar_reservation_deposit".equals(type) || "bar_scan_order".equals(type)) {
            return;
        }
        String key = slug(intentId);
        String itemId = "arap_internal_" + key;
        Instant now = Instant.now();
        // F-OPS-02：内部核算入账须遵守日结锁，禁止向已封账经营日补写收入（与 createArApItem/recordInboundAr 同口径）。
        // F-OPS-09：内部核算=平台口径（merchant_id=null，见上方方法注释），按平台口径判锁（受任一封账约束）。
        // 第十八批第 1 条：按营业日（ENUM:187）；支付意图推不出综合体，按出厂营业日。
        java.time.LocalDate businessDate = businessDayResolver.businessDate(null, null, now);
        if (repository.lockedDailyCloseExistsForDate(businessDate, null)) {
            throw ApiException.conflict("DAY_CLOSE_LOCKED",
                    "营业日 " + businessDate + " 已锁定，请走补录调整流程");
        }
        repository.saveArApItem(new ArApItemRecord(
                itemId,
                "INTACC-" + key,
                "internal_accounting",
                "platform_self",
                type,
                intentId,
                amountCent,
                amountCent,
                0L,
                CURRENCY_CNY,
                businessDate,
                null,
                "settled",
                now,
                now,
                null
        ));
        repository.saveArApItemSource(new ArApItemSourceRecord(
                "arap_src_internal_" + key, itemId, type, id, amountCent, now));
    }

    @com.complex.platform.gate.GuardedAction(capability = "finance.payment.register", admissionAction = "finance.offline_payment_confirm", objectType = "finance_offline_payment_confirmation")
    @Transactional
    public OfflinePaymentConfirmationRecord confirmOfflinePayment(
            String paymentId,
            OfflinePaymentConfirmRequest request
    ) {
        String pathPaymentId = requireText(paymentId, "payment_id");
        if (request != null && trimToNull(request.arApItemId()) != null)
            requireArApBeforeReplay(request.arApItemId(), "finance.payment.register", "finance_payment.register_failed", request.idempotencyKey());
        return executeWrite(
                "confirmOfflinePayment:" + pathPaymentId,
                request == null ? null : request.idempotencyKey(),
                request,
                OfflinePaymentConfirmationRecord.class,
                "finance_payment.registered",
                "finance_payment.register_failed",
                "finance.payment.register",
                "finance_offline_payment_confirmation",
                () -> confirmOffline(pathPaymentId, request)
        );
    }

    /**
     * 第十八批 Y 段第 180 条 180-R2（PGM:778「本商户订单回流、券核销、对账差异、结算依据、看板。」；PGM:528 红线④「看不到别的商户和别的项目的数据」）：
     * 对账批次与差异按批次范围读，同 {@link #listDailyCloses}——平台管理员看全部，商户账号只看本商户的 merchant、bar 范围，其余按可触及项目。
     */
    public PageResponse<ReconciliationBatchRecord> listReconciliationBatches() {
        return readPage(
                "finance.reconciliation_batch.viewed",
                "finance.reconciliation_batch.viewed_failed",
                "finance.reconciliation.view",
                "finance_reconciliation_batch",
                () -> {
                    var actor = authorizationService.currentActor();
                    var reach = authorizationService.projectReach(actor, "finance.reconciliation.view");
                    String merchant = reach.platformAdmin() ? null : trimToNull(actor.merchantId());
                    return repository.listReconciliationBatches(merchant, readProjects(reach, merchant));
                }
        );
    }

    public PageResponse<ReconciliationDifferenceRecord> listReconciliationDifferences() {
        return readPage(
                "finance_reconciliation.difference_found",
                "finance_reconciliation.view_failed",
                "finance.reconciliation.view",
                "finance_reconciliation_difference",
                () -> {
                    var actor = authorizationService.currentActor();
                    var reach = authorizationService.projectReach(actor, "finance.reconciliation.view");
                    String merchant = reach.platformAdmin() ? null : trimToNull(actor.merchantId());
                    return repository.listReconciliationDifferences(merchant, readProjects(reach, merchant));
                }
        );
    }

    /**
     * 对账差异写入口商户账号不得办（180-R2 起读入口按批次范围过滤，不走这里）；181-R1 起包内可见，识别、提交复核同用。
     * 第十八批 Y 段控制席并入（PGM:664「跨主体与平台层面的财务工作——三方对账……由财务中心负责」「单店层面的财务工作——……差异认定……由该酒吧对应的
     * 财务 BP 负责」）：只拦商户账号——取商户编号用不抛错的 {@link AuthorizationService#currentMerchantIdQuietly}，平台侧不带商户编号的员工按批次范围闸放行。
     */
    void requirePlatformReconciliationAccess() {
        if (authorizationService.currentMerchantIdQuietly().isPresent()) {
            throw ApiException.forbidden(
                    "RECONCILIATION_PLATFORM_ONLY",
                    "对账数据为平台级数据，商户账号无权查看");
        }
    }

    /**
     * 第十八批 Y 段第 180 条 180-R2（PGM:664「单店层面的财务工作——日结确认与锁定、商户费用账单出账、差异认定……由该酒吧对应的财务 BP 负责」；
     * PGM:528 红线④「看不到别的商户和别的项目的数据」）：按批次号取批次（无则 404）再按批次范围过范围闸——批次随日结生成，范围即日结范围，
     * 闸同 {@link #requireDailyCloseScope}；在幂等之前调。
     */
    private void requireReconciliationBatchInScope(String batchId, String permission) {
        ReconciliationBatchRecord batch = repository.findReconciliationBatchById(requireText(batchId, "batch_id"))
                .orElseThrow(() -> ApiException.notFound("RECONCILIATION_BATCH_NOT_FOUND", "对账批次不存在或已被删除"));
        requireDailyCloseScope(batch.scopeType(), batch.scopeId(), permission, "对账差异");
    }

    /** 180-R2：按差异号取差异（无则 404）再按其所属批次过范围闸；在幂等之前调。181-R1 起包内可见，识别、提交复核同用。 */
    void requireReconciliationDifferenceInScope(String differenceId, String permission) {
        ReconciliationDifferenceRecord difference = repository.findReconciliationDifferenceById(requireText(differenceId, "difference_id"))
                .orElseThrow(() -> ApiException.notFound("RECONCILIATION_DIFFERENCE_NOT_FOUND", "对账差异不存在或已被删除"));
        requireReconciliationBatchInScope(difference.batchId(), permission);
    }

    /**
     * P0#7 / R6-D07：创建对账差异（强制化）。
     * <ul>
     *   <li>平台侧 expected 由系统取数（按 business_ref 聚合平台权威台账）——不接受请求体手填 expected。</li>
     *   <li>source=system：以系统取数 expected 比对申报 actual，写差额；无系统取数支撑则拒绝。</li>
     *   <li>source=manual：第三方侧未接入，允许录入 actual，但必须有平台侧系统取数支撑（否则纯手填→拒绝）。</li>
     *   <li>第十八批 Y 段第 181 条 181-R1：不论来源一律进待识别（pending_identification），负责人为登记人；强制复核由四态里的复核审批满足。</li>
     * </ul>
     */
    @com.complex.platform.gate.GuardedAction(capability = "finance.reconciliation.difference.create")
    @Transactional
    public ReconciliationDifferenceRecord createReconciliationDifference(ReconciliationDifferenceRequest request) {
        ReconciliationDifferenceRequest actual = requireRequest(request);
        // 180-R2：差异必须挂在已建对账批次下，按批次范围过范围闸（在幂等之前）。
        requireReconciliationBatchInScope(actual.batchId(), "finance.reconciliation.difference.create");
        return executeWrite(
                "createReconciliationDifference",
                actual.idempotencyKey(),
                actual,
                ReconciliationDifferenceRecord.class,
                "finance.reconciliation.difference_created",
                "finance.reconciliation.difference_create_failed",
                "finance.reconciliation.difference.create",
                "finance_reconciliation_difference",
                () -> createDifference(actual));
    }

    private ReconciliationDifferenceRecord createDifference(ReconciliationDifferenceRequest actual) {
        // 对账差异写入口商户角色不得办。
        requirePlatformReconciliationAccess();

        String batchId = requireText(actual.batchId(), "batch_id");
        String differenceType = requireEnum(actual.differenceType(), DIFFERENCE_TYPES, "difference_type");
        String businessRef = requireText(actual.businessRef(), "business_ref");
        String source = requireEnum(actual.source(), DIFFERENCE_SOURCES, "source");
        // 第十八批 Y 段第 180 条 180-R2（ENUM:189「缺失差异（单边缺失）」）：缺失差异第三方侧可为 0，其余类型照旧须大于 0。
        boolean missing = "missing".equals(differenceType);
        long actualAmountCent = missing && Long.valueOf(0L).equals(actual.actualAmountCent())
                ? 0L : requirePositive(actual.actualAmountCent(), "actual_amount_cent");
        // 180-R2（ENUM:202「渠道接入前的人工录入必须同时上传渠道提供的对账单原件作为凭证……无原件的录入不得进入对账结论，只能挂为待补凭证」）：
        // 对账单原件须真实上传并随差异落库；不带原件照收（待补凭证），不得进入对账结论的拦截在提交复核处。
        List<String> evidenceAttachmentIds = actual.evidenceAttachmentIds() == null ? List.of() : List.copyOf(actual.evidenceAttachmentIds());
        if (!evidenceAttachmentIds.isEmpty()) {
            refundEvidenceValidator.requireExisting(evidenceAttachmentIds, "evidence_attachment_ids");
        }

        // 第十八批 AV 段第 305 条 305-R1（PGM:528「④看不到别的商户和别的项目的数据」；PGM:664「差异认定……由该酒吧对应的财务 BP 负责」；ENUM:191「高价值差异
        // 所涉营业日的日结不得确认锁定」）：业务单号在平台侧查得到的须属所选批次的日结范围（口径同 161-R2），否则拒且不回显金额；查不到的照旧按取数为 0 处理。
        var owner = reconciliationBusinessRefs.findOwner(businessRef);
        if (owner.isPresent()) {
            ReconciliationBatchRecord batch = repository.findReconciliationBatchById(batchId).orElseThrow();
            if (!owner.get().within(batch.scopeType(), batch.scopeId())) {
                throw ApiException.badRequest("RECONCILIATION_BUSINESS_REF_OUT_OF_BATCH",
                        "业务单号 " + businessRef + " 不属于所选对账批次的范围，请在该单号所属酒吧或综合体的对账批次下登记");
            }
        }

        // 平台侧 expected 一律系统取数（不接受请求体手填）。0=无系统取数支撑。
        long expectedAmountCent = repository.aggregatePlatformExpectedForBusinessRef(businessRef);
        if (expectedAmountCent <= 0 && !(missing && actualAmountCent > 0)) {
            // 纯手填差异（无平台侧系统取数支撑）一律拒绝，无论 source；缺失差异平台侧缺失（第三方侧有数）除外，两边都为 0 仍拒。
            throw ApiException.badRequest("RECONCILIATION_NO_SYSTEM_EXPECTED",
                    "差异登记被拒绝：业务单号 " + businessRef + " 无平台侧系统收款，不允许仅手工登记的差异");
        }

        // 180-R2：差额为 0 不建只对金额差异（数量、状态差异两边金额可以相等）。
        long differenceAmountCent = Math.abs(expectedAmountCent - actualAmountCent);
        if ("amount".equals(differenceType) && differenceAmountCent == 0) {
            throw ApiException.badRequest("RECONCILIATION_NO_DIFFERENCE",
                    "应收与实收一致，无差异可登记");
        }
        // 第十八批 Y 段第 181 条 181-R1（ENUM:191「差异处理状态 待识别、待处理、待复核、已关闭」「各阶段由财务岗全程负责」）：不论来源一律进待识别，
        // 负责人为登记人；BSM:1746「强制复核」由四态里的复核审批满足（FinanceReconciliationDifferenceService）。
        String status = "pending_identification";

        Instant now = Instant.now();
        ReconciliationDifferenceRecord saved = repository.saveReconciliationDifference(new ReconciliationDifferenceRecord(
                // 第十八批 AV 段第 308 条 308-R1（ENUM:191「待识别、待处理、待复核、已关闭」；BSM:1751「同一差异只入账一次」）：批次号已 44 位，旧写法截到 40 位后
                // 同批次各笔同号、后登记覆盖先登记；改用定长摘要，同批次多笔各自独立，同幂等键重放仍返回首次结果。
                "recon_diff_" + stableToken("reconciliation_difference", batchId + ":" + actual.idempotencyKey()),
                batchId,
                differenceType,
                businessRef,
                differenceAmountCent,
                expectedAmountCent,
                actualAmountCent,
                source,
                status,
                now,
                evidenceAttachmentIds,
                authorizationService.currentActor().id(),
                now,
                null,
                null,
                null,
                false,
                null));

        // 留痕：executeWrite 已写 finance.reconciliation.difference_created（操作级）。
        // 这里额外写一条带取数明细（expected/actual/source/status）的强制化留痕，便于审计平台侧系统取数来源，
        // 与 summarizeDailyClose 额外发 finance.daily_close_summarized 的做法一致；复用既有 recordSuccess 不改签名。
        auditEventService.recordSuccess(
                "finance_reconciliation.difference_hardened",
                "finance.reconciliation.difference.create",
                "finance_reconciliation_difference",
                saved.id(),
                null,
                actual.idempotencyKey(),
                Map.of(
                        "difference_type", differenceType,
                        "source", source,
                        "expected_amount_cent", expectedAmountCent,
                        "actual_amount_cent", actualAmountCent,
                        "status", status));
        return saved;
    }

    // ── P1#13 库存差异 → AR/AP（R6-D08）─────────────────────────────────────────

    /**
     * 库存差异经复核入账：把 review_status='approved' 的 inventory_variance 行入账成 ar_ap_items。
     * 科目方向（R6-D08）：
     * <ul>
     *   <li>报损 damage / 盘亏 shortage（variance_qty &lt; 0）→ 计损益，方向 receivable（向责任方/内部损益挂应收冲减口径）。</li>
     *   <li>盘盈 overage（variance_qty &gt; 0）→ 冲成本，方向 payable（账面成本回冲）。</li>
     *   <li>供应商责任 supplier_fault → 向供应商挂应付索赔 payable（counterparty=供应商）。</li>
     * </ul>
     * 已入账（posted_ar_ap_item_id 非空）幂等返回原台账项；未复核通过拒绝。
     */
    @com.complex.platform.gate.GuardedAction(capability = "finance.inventory_variance.post", admissionAction = "finance.inventory_variance_post", objectType = "ar_ap_item")
    @Transactional
    public ArApItemRecord postInventoryVariance(InventoryVariancePostRequest request) {
        // 384-R2：范围闸在幂等之前（同号重放也先过）；差异取不到不判，交给方法体 404。
        if (stocktakeScope != null && request != null && request.inventoryVarianceId() != null) {
            repository.findInventoryVarianceById(request.inventoryVarianceId().trim()).ifPresent(variance ->
                    stocktakeScope.requireStocktake(variance.stocktakeId(), "finance.inventory_variance.post"));
        }
        return executeWrite(
                "postInventoryVariance",
                request == null ? null : request.idempotencyKey(),
                request,
                ArApItemRecord.class,
                "finance.inventory_variance.posted",
                "finance.inventory_variance.post_failed",
                "finance.inventory_variance.post",
                "ar_ap_item",
                () -> postInventoryVarianceInternal(request));
    }

    // ── P1#14 营业额抽成计费 ─────────────────────────────────────────────────────

    /**
     * 营业额抽成计费引擎：按抽成规则 × 回流营业额生成应收 ar_ap_items(source_type='turnover_rent')。
     * rent = clamp(turnover × rateBps / 10000, minAmountCent, maxAmountCent)；turnover 由回流营业额只读取数，酒吧商户另加本账期没收的订台定金。
     */
    @com.complex.platform.gate.GuardedAction(capability = "finance.turnover_rent.bill", admissionAction = "finance.turnover_rent_bill", objectType = "ar_ap_item")
    @Transactional
    public ArApItemRecord billTurnoverRent(TurnoverRentBillRequest request) {
        return executeWrite(
                "billTurnoverRent",
                request == null ? null : request.idempotencyKey(),
                request,
                ArApItemRecord.class,
                "finance.turnover_rent.billed",
                "finance.turnover_rent.bill_failed",
                "finance.turnover_rent.bill",
                "ar_ap_item",
                () -> billTurnoverRentInternal(request));
    }

    /**
     * 建提成租金规则(填合同条款时):挂合同 + 阶梯超额累进 + 保底(无封顶)。
     *
     * <p><b>P0-E（v7 审计·抽成规则草案闸）</b>：本端点<b>只落草案</b>（is_draft=TRUE），落库后对结算<b>零影响</b>——
     * 读侧 {@code findActiveTurnoverRentRuleByContract} 只认 is_draft=FALSE。要让新规则生效，须由
     * <b>另一位</b>持 {@code settlement.config.manage} 的同事在结算配置中心复核转正：
     * {@code POST /api/v1/settlement/config/turnover_rent_rule/{id}/activate}（差人守卫，起草人不得自审）。
     * 转正时同合同 + 同商户的旧生效规则被软替换为 inactive（留库可追溯），草案翻为生效。
     */
    public TurnoverRentRuleRecord createTurnoverRentRule(TurnoverRentRuleRequest request) {
        return executeWrite(
                "createTurnoverRentRule",
                request == null ? null : request.idempotencyKey(),
                request,
                TurnoverRentRuleRecord.class,
                "finance_turnover_rent_rule.created",
                "finance_turnover_rent_rule.create_failed",
                "finance.turnover_rent.bill",
                "turnover_rent_rule",
                () -> createTurnoverRentRuleInternal(request));
    }

    // ── P1#14 保证金四动作台账 ───────────────────────────────────────────────────

    /** 保证金台账动作：collect 收取 / refund 退还 / deduct 抵扣 / forfeit 没收，维护运行余额。 */
    @com.complex.platform.gate.GuardedAction(capability = "finance.deposit.manage", admissionAction = "finance.deposit_action", objectType = "deposit_ledger")
    @Transactional
    public DepositLedgerRecord recordDepositAction(DepositActionRequest request) {
        return executeWrite(
                "recordDepositAction",
                request == null ? null : request.idempotencyKey(),
                request,
                DepositLedgerRecord.class,
                "finance.deposit.action_recorded",
                "finance.deposit.action_failed",
                "finance.deposit.manage",
                "deposit_ledger",
                () -> recordDepositActionInternal(request));
    }

    // ── P1#14 CAM 权重分摊 ───────────────────────────────────────────────────────

    // ── F-OPS-08 物业费固定计费（替代已废止 CAM）─────────────────────────────────

    /** 维护物业费费率（项目级、可按期 upsert）。effectivePeriod 为空=设为该项目默认费率（精确期未命中时回退）。 */
    @com.complex.platform.gate.GuardedAction(capability = "finance.property_fee.manage")
    @Transactional
    public PropertyFeeRateRecord createPropertyFeeRate(PropertyFeeRateRequest request) {
        // 1100-R2：成功审计写明单价和上下限；审计元数据不收空值，停用没填上下限的不写。
        Map<String, Object> audited = new java.util.LinkedHashMap<>();
        return operations.executeWrite(
                "createPropertyFeeRate",
                request == null ? null : request.idempotencyKey(),
                request,
                PropertyFeeRateRecord.class,
                AuditedOperation.of("finance_property_fee.rate_set", "finance_property_fee.rate_set_failed", "finance.property_fee.manage",
                        "property_fee_rate"),
                () -> {
                    PropertyFeeRateRecord saved = createPropertyFeeRateInternal(request);
                    audited.put("rate_per_square_meter_cent", saved.ratePerSquareMeterCent());
                    if (saved.minRatePerSquareMeterCent() != null) {
                        audited.put("min_rate_per_square_meter_cent", saved.minRatePerSquareMeterCent());
                        audited.put("max_rate_per_square_meter_cent", saved.maxRatePerSquareMeterCent());
                    }
                    return saved;
                },
                this::businessId,
                audited);
    }

    /**
     * 列出某项目的物业费费率（含默认与各期）。第十八批 BC 段 368-R1（PGM:659「所有业务数据默认按项目隔离……数据的项目与商户隔离不提供关闭开关」；
     * PGM:744「前端隐藏只是辅助，后端接口必须独立校验。」）：项目须在 finance.property_fee.manage 可触及范围内，否则 403 CROSS_PROJECT_FORBIDDEN。
     */
    public List<PropertyFeeRateRecord> listPropertyFeeRates(String projectId) {
        return repository.listPropertyFeeRates(authorizationService.requireReachableProject(requireText(projectId, "project_id"),
                "finance.property_fee.manage", "无权查看其他项目的物业费费率"));
    }

    /**
     * 物业费按期计费：对 projectId 下运营提供的 merchantIds，按「每平米固定单价 × 商户面积」逐户生成应收，
     * 不退不补、按 (项目,期,商户) 幂等。面积缺失/已计费的商户跳过。
     */
    @com.complex.platform.gate.GuardedAction(capability = "finance.property_fee.manage", admissionAction = "finance.property_fee_bill", objectType = "property_fee_bill")
    @Transactional
    public List<PropertyFeeBillRecord> billPropertyFee(PropertyFeeBillRequest request) {
        @SuppressWarnings("unchecked")
        List<PropertyFeeBillRecord> result = executeWrite(
                "billPropertyFee",
                request == null ? null : request.idempotencyKey(),
                request,
                (Class<List<PropertyFeeBillRecord>>) (Class<?>) List.class,
                "finance_property_fee.billed",
                "finance_property_fee.bill_failed",
                "finance.property_fee.manage",
                "property_fee_bill",
                () -> billPropertyFeeInternal(request));
        return result;
    }

    @com.complex.platform.gate.GuardedAction(capability = "finance.refund.create", admissionAction = "finance.refund", objectType = "finance_refund")
    public FinanceRefundRecord createRefund(RefundRequest request) {
        FinanceRefundRecord prepared = executeWrite(
                "createFinanceRefund",
                request == null ? null : request.idempotencyKey(),
                request,
                FinanceRefundRecord.class,
                "finance_refund.created",
                "finance_refund.create_failed",
                "finance.refund.create",
                "finance_refund",
                () -> refund(request, "finance.refund.create")
        );
        return dispatchPreparedRefund(prepared);
    }

    /**
     * AUD-060 储值退款打款台账：储值退款在渠道未真正兑付（RESERVED/NOT_CONFIGURED/PENDING）时登记一笔
     * status=requested 的退款待办（内部/手工确认打款），复用 finance_refunds 状态机。target_id 承载储值账户 id
     * （该列无外键）。不复用 {@link #createRefund}：其内部强制 target 为 ar_ap_payment 单据，储值退款无 ar_ap 单据。
     * 仅供储值域服务内部调用（调用方已过 customer.stored_value.refund 权限闸并在同一事务/审计留痕），不暴露控制器入口。
     * 幂等：id 由储值退款幂等键派生；重放先核对原来源及金额，保留原支付状态，不能重置已经兑付的待办。
     * 第十八批 BC 段 366-R1（BSM:833「账户关闭的，储值本金退还本人。对需要退还本金的注销或拉黑事项，系统自动生成应退本金事项」；ENUM:68「黑名单全平台通用」）：
     * accountClosure＝账户关闭（拉黑、注销）时由系统按卡自身的商户与项目登记待退，与客人自助注销同口径，不按操作人本人的商户、项目范围拦。
     */
    public String recordStoredValuePayoutRefund(String accountId, long payoutCent, String reason,
            String merchantId, String projectId, String idempotencyKey, boolean accountClosure) {
        String targetId = requireText(accountId, "account_id");
        long amount = requirePositive(payoutCent, "payout_cent");
        String sourceProject = trimToNull(projectId);
        // TK-21-R3：客人自助注销（客人 token 主体）为系统路径，按本人卡登记待退，不过员工的商户/项目范围闸。
        boolean customerSelfService = "customer".equals(authorizationService.currentActor().accountType());
        boolean systemPath = customerSelfService || accountClosure; // 366-R1：账户关闭同为系统路径
        // 第十八批 BD 段 376-R1（PGM:659「在所分配的权限内可以查看、处理该角色可查看项目的数据」；ENUM:86「余额管理与退款均由长沙项目公司负责」）：
        // 项目按退卡码可触及的项目判（含可跨项目角色勾选的项目），口径同本类财务退款执行台的 projectReach(...).covers；平台管理员不限。
        java.util.function.Consumer<String> projectGate = resourceProject -> {
            if (!systemPath && resourceProject != null && authorizationService.currentProjectScopeQuietly().isPresent()
                    && !authorizationService.projectReach(authorizationService.currentActor(), "customer.stored_value.refund").covers(resourceProject)) {
                throw ApiException.forbidden("CROSS_PROJECT_FORBIDDEN", "无权操作其他项目的财务数据");
            }
        };
        // 第十八批 AZ 段 278-R1（ENUM:86「余额管理与退款均由长沙项目公司负责」）：只拦别的商户的账号，不挂商户的项目侧账号可登记本项目通用卡的待退；
        // 项目仍由下面的 projectGate 核。商户编号取不抛错的 currentMerchantIdQuietly（同 requirePlatformReconciliationAccess）。
        String callerMerchant = systemPath ? null : authorizationService.currentMerchantIdQuietly().orElse(null);
        if (callerMerchant != null && !callerMerchant.equals(merchantId)) {
            throw ApiException.forbidden("CROSS_MERCHANT_FORBIDDEN", "无权操作其他商户的数据");
        }
        String reasonText = trimToDefault(reason, "储值本金待退");
        String id = storedValuePayoutRefundId(idempotencyKey);
        Optional<FinanceRefundRecord> existing = repository.findRefundById(id, true);
        if (existing.isPresent()) {
            FinanceRefundRecord original = existing.get();
            if (!"stored_value_account".equals(original.sourceType()) || !targetId.equals(original.targetId())
                    || original.refundAmountCent() != amount || !reasonText.equals(original.reason())
                    || !java.util.Objects.equals(merchantId, original.merchantId())
                    || (sourceProject != null && !sourceProject.equals(original.projectId()))) {
                throw ApiException.conflict("IDEMPOTENCY_KEY_CONFLICT", "该退款编号已用于其他来源或金额");
            }
            projectGate.accept(original.projectId());
            return original.id();
        }
        String project = sourceProject;
        if (project == null && trimToNull(merchantId) != null) {
            List<String> projects = repository.listMerchantOperatingProjectIds(merchantId);
            if (projects.size() == 1) project = projects.getFirst();
        }
        // 商户卡可无独立项目。无法唯一归属时登记待核实，不拿调用者项目补写原卡，也不允许出款。
        projectGate.accept(project);
        Instant now = Instant.now();
        FinanceRefundRecord saved = repository.saveRefund(new FinanceRefundRecord(
                id, targetId, amount, reasonText, "original", DEFAULT_REFUND_DIRECTION, "requested", now,
                "stored_value_account", merchantId, project,
                authorizationService.currentActor().id(), null, null, null, now, null));
        return saved.id();
    }

    private String storedValuePayoutRefundId(String idempotencyKey) {
        return "refund_sv_" + stableToken("stored_value_refund", requireText(idempotencyKey, "idempotency_key"));
    }

    /** TK-21：按储值退款幂等键找已登记的储值待退事项（账户关闭/注销登记的 svclose_ 事项），无则空。仅供储值域内部调用。 */
    public Optional<FinanceRefundRecord> findStoredValuePayoutRefund(String idempotencyKey) {
        return repository.findRefundById(storedValuePayoutRefundId(idempotencyKey), false)
                .filter(refund -> "stored_value_account".equals(refund.sourceType()));
    }

    /**
     * TK-21-R2（BSM「储值」：「沿原退款审批和原收款路径执行；实际退款成功才结清」；CG-06b 第 16 条「商户按原退款流程实际退款」）：
     * 发卡商户柜台退卡成功＝该商户卡待退事项的实际退款成功，事项置 success（gateway_ref＝兑付凭证号、succeeded_at＝现在），
     * 并留一条 confirm 办理记录。只在储值域柜台退卡事务内调用；不触碰客人账号状态。
     */
    public FinanceRefundRecord settleStoredValuePayoutRefundAtCounter(FinanceRefundRecord pending, String redemptionVoucherNo) {
        FinanceRefundRecord refund = repository.findRefundById(pending.id(), true).orElse(pending);
        if ("success".equals(refund.status())) return refund;
        String voucher = requireText(redemptionVoucherNo, "redemption_voucher_no");
        repository.appendRefundAttempt(new FinanceRefundAttemptRecord(
                "refund_attempt_" + UUID.randomUUID().toString().replace("-", ""), refund.id(),
                "confirm", "success", "merchant_counter", voucher, "发卡商户柜台退卡结清",
                voucher, authorizationService.currentActor().id(), null, List.of(), Instant.now()));
        return saveRefundState(refundState(refund, "success", "merchant_counter", voucher));
    }

    /** 经销域已完成原审批及到账核实；仅登记待办，执行和结果仍走统一财务凭证流程。 */
    @Transactional
    public String recordDealerOrderRefund(String dealerRefundId, long amountCent, String channel,
            String originalPaymentRef, String projectId, String reason) {
        String target = requireText(dealerRefundId, "经销退款编号");
        String project = requireText(projectId, "经销退款所属项目");
        String sourcePermission = dealerRefundExecutionPermission(target, project, false);
        authorizationService.requirePermission(sourcePermission);
        if (!authorizationService.canReachProject(authorizationService.currentActor(), project, sourcePermission)) {
            throw ApiException.forbidden("CROSS_PROJECT_FORBIDDEN", "经销退款不在授权项目范围内");
        }
        long amount = requirePositive(amountCent, "退款金额");
        String route = requireEnum(channel, Set.of("bank_transfer", "platform_online"), "原收款渠道");
        String reference = requireText(originalPaymentRef, "原收款流水号");
        String id = "refund_dealer_" + stableToken("dealer_order_refund", target);
        repository.lockRefundSource(id);
        Optional<FinanceRefundRecord> existing = repository.findRefundById(id, true);
        if (existing.isPresent()) {
            FinanceRefundRecord original = existing.get();
            if (!"dealer_order_refund".equals(original.sourceType()) || !target.equals(original.targetId())
                    || amount != original.refundAmountCent() || !route.equals(original.refundChannel())
                    || !reference.equals(original.originalPaymentRef()) || !project.equals(original.projectId())) {
                throw ApiException.conflict("DEALER_REFUND_SOURCE_MISMATCH", "同一经销退款的原收款、金额或项目不一致");
            }
            return original.id();
        }
        Instant now = Instant.now();
        return repository.saveRefund(new FinanceRefundRecord(id, target, amount, requireText(reason, "reason"), route, "original",
                "requested", now, "dealer_order_refund", null, project, authorizationService.currentActor().id(), reference, null, null, now, null)).id();
    }

    /** 停售后已收款只登记原路待退，未知渠道结果仍由财务凭证双人核实。内部调用与拒单同事务。 */
    @Transactional
    public String recordRejectedTicketPaymentRefund(String sourceType, String sourceId, long amountCent,
            String channel, String originalPaymentRef, String merchantId, String originalBarId, String reason) {
        return recordRejectedTicketPaymentRefund(sourceType, sourceId, amountCent, channel,
                originalPaymentRef, merchantId, originalBarId, null, reason);
    }

    /** originalProjectId 只能来自原订单售票快照或本次渠道票种的受信项目解析。 */
    @Transactional
    public String recordRejectedTicketPaymentRefund(String sourceType, String sourceId, long amountCent,
            String channel, String originalPaymentRef, String merchantId, String originalBarId,
            String originalProjectId, String reason) {
        // ROOT-03-R19 订台定金到账时台位已被先付者占（ENUM 第 100 行「冲突时先支付定金者得」）、ROOT-03-R7 扫码点单付款成功时该桌已结束接待
        // （BSM 第 1025 行「付款成功订单才成立」）、第 886 条停车费（没用于本次停车的付款、退掉没用过的停车抵免券）：同样只登记原路待退。
        String source = requireEnum(sourceType, Set.of("ticket_payment_rejection", "channel_ticket_rejection",
                "bar_deposit_rejection", "bar_scan_order_rejection", "parking_refund"), "退款来源");
        String target = requireText(sourceId, "原付款记录");
        long amount = requirePositive(amountCent, "原收款金额");
        String route = requireText(channel, "原收款渠道");
        String reference = trimToNull(originalPaymentRef);
        String project = trimToNull(originalProjectId);
        // ROOT-03-R17/R20：客人确认付款（客人会话）与服务端结算/超时作业（无登录上下文）按原订单登记原路待退，不过员工的商户/项目范围闸。
        String internalRequester = internalTicketRefundRequester();
        // 第十八批 EI 段第 741 条 741-R4：订台定金显式带综合体的只有财务处置冻结定金，调用方已核过可触及综合体；不挂商户的平台侧财务也能办。
        boolean scopeChecked = internalRequester != null || "bar_deposit_rejection".equals(source) && project != null;
        if (!scopeChecked) checkMerchantOwnership(merchantId);
        String id = "refund_rejected_" + stableToken(source, target);
        repository.lockRefundSource(id);
        Optional<FinanceRefundRecord> existing = repository.findRefundById(id, true);
        if (existing.isPresent()) {
            FinanceRefundRecord original = existing.get();
            if (!source.equals(original.sourceType()) || !target.equals(original.targetId())
                    || amount != original.refundAmountCent() || !route.equals(original.refundChannel())
                    || !java.util.Objects.equals(merchantId, original.merchantId())
                    || !java.util.Objects.equals(reference, original.originalPaymentRef())) {
                throw ApiException.conflict("IDEMPOTENCY_KEY_CONFLICT", "同一原付款的退款来源或金额不一致");
            }
            if (!scopeChecked) checkProjectScope(original.projectId());
            return original.id();
        }
        String originalScopeMerchant = trimToNull(originalBarId) != null ? originalBarId : merchantId;
        if (project == null && trimToNull(originalScopeMerchant) != null) {
            List<String> projects = repository.listMerchantOperatingProjectIds(originalScopeMerchant);
            if (projects.size() == 1) project = projects.getFirst();
        }
        if (!scopeChecked) checkProjectScope(project);
        Instant now = Instant.now();
        return repository.saveRefund(new FinanceRefundRecord(id, target, amount, requireText(reason, "退款原因"),
                route, "original", "requested", now, source, merchantId, project,
                internalRequester != null ? internalRequester : authorizationService.currentActor().id(),
                reference, null, null, now, null)).id();
    }

    /** 客人会话 → 客人编号；无登录上下文（定时作业）→ system；员工 → null（照常过范围闸、记员工编号）。 */
    private String internalTicketRefundRequester() {
        com.complex.platform.access.AccessActor actor;
        try {
            actor = authorizationService.currentActor();
        } catch (ApiException unauthenticated) {
            if ("UNAUTHENTICATED".equals(unauthenticated.code())) return "system";
            throw unauthenticated;
        }
        return "customer".equals(actor.accountType()) ? actor.id() : null;
    }

    /**
     * AUD-059 平台代收商户卡消费逐笔结算：platform_collect 模式商户卡消费时，生成一条「平台应付商户」台账（逐笔可追溯）。
     * 复用 ar_ap_items（direction=payable、counterparty=merchantId、source_type=stored_value_consume、source_id=消费流水id）；
     * 幂等靠 uq_ar_ap_items_direction_source（direction,source_type,source_id）+ id 派生自消费流水，重放零重复分录；
     * merchant scope=该发卡商户；遵守日结锁（与 recordInternalAccountingRevenue 同口径，按该商户 scope 判锁）。
     * 仅供储值域服务内部调用（调用方已过 customer.stored_value.consume / 结账权限闸并在同一事务/审计留痕），不暴露控制器入口。
     */
    public ArApItemRecord recordStoredValueMerchantPayable(String merchantId, String consumeTxnId,
                                                           long amountCent, String idempotencyKey) {
        String mid = trimToNull(merchantId);
        String txnId = trimToNull(consumeTxnId);
        if (mid == null || txnId == null || amountCent <= 0) {
            return null;
        }
        String key = slug(txnId);
        String itemId = "arap_svpay_" + key;
        Instant now = Instant.now();
        // 第十八批第 1 条：发卡商户是酒吧按该酒吧营业日，否则按其所属综合体（BSM:1682）。
        LocalDate businessDate = businessDayResolver.merchantBusinessDate(null, mid, now);
        // 遵守日结锁：已封账经营日禁止新增应付，走补录审批（按该商户 scope 判锁，与内部核算/createItem 同口径）。
        if (repository.lockedDailyCloseExistsForDate(businessDate, mid)) {
            throw ApiException.conflict("DAY_CLOSE_LOCKED",
                    "营业日 " + businessDate + " 已锁定，请走补录调整流程");
        }
        ArApItemRecord saved = repository.saveArApItem(new ArApItemRecord(
                itemId,
                "SVPAY-" + key,
                "payable",
                mid,
                "stored_value_consume",
                txnId,
                amountCent,
                0L,
                amountCent,
                CURRENCY_CNY,
                businessDate,
                null,
                "pending_payment",
                now,
                now,
                mid));
        repository.saveArApItemSource(new ArApItemSourceRecord(
                "arap_src_svpay_" + key, itemId, "stored_value_consume", txnId, amountCent, now));
        return saved;
    }

    /**
     * TK-20-R1 平台代收商户卡消费退款回卡：按回冲额对原「平台应付商户」追加一条冲正行（V344 红冲范式：回指原行 origin_item_id、
     * 沿用原行方向/往来对象/来源单据、金额严格取反、status=reversed），原行不动；按来源聚合即净成扣除回冲后的应付。
     * 原消费未挂应付（商户预收 / 旧卡未定格）则无可冲，返回 null。仅供储值域服务内部调用。
     */
    public ArApItemRecord recordStoredValueMerchantPayableReversal(String merchantId, String consumeTxnId,
                                                                   String reversalTxnId, long amountCent) {
        String mid = trimToNull(merchantId);
        String txnId = trimToNull(consumeTxnId);
        if (mid == null || txnId == null || amountCent <= 0) {
            return null;
        }
        ArApItemRecord origin = repository.findArApItemById("arap_svpay_" + slug(txnId)).orElse(null);
        if (origin == null) {
            return null;
        }
        Instant now = Instant.now();
        LocalDate businessDate = businessDayResolver.merchantBusinessDate(null, mid, now);  // 钱账按营业日（ENUM L187；酒吧按该酒吧）
        if (repository.lockedDailyCloseExistsForDate(businessDate, mid)) {
            throw ApiException.conflict("DAY_CLOSE_LOCKED",
                    "营业日 " + businessDate + " 已锁定，请走补录调整流程");
        }
        String key = slug(requireText(reversalTxnId, "reversal_txn_id"));
        return repository.appendArApItem(new ArApItemRecord(
                "arap_svrev_" + key,
                "SVREV-" + key,
                origin.direction(),
                origin.counterpartyId(),
                origin.sourceType(),
                origin.sourceId(),
                -amountCent,
                0L,
                -amountCent,
                CURRENCY_CNY,
                businessDate,
                origin.accountingPeriod(),
                "reversed",
                now,
                now,
                origin.merchantId(),
                origin.projectId(),
                origin.id(),
                null));
    }

    /**
     * TK-29-R3（BSM L1145 三种情形分别按锁定合同出账；L1144 ①由娱乐平台公司售票收款后分给传媒公司）：某场某费项的结算行出账——
     * 应付传媒公司（counterparty=传媒公司主体 be_media）；②③付方是酒吧（merchantId=酒吧，挂酒吧账本），①付方是娱乐平台公司（merchantId 为空）。
     * source_type=media_performance_settlement、source_id=结算行 id；id 由结算行 id 派生，重放命中既有行即返回（零重复分录）；
     * 遵守日结锁（按付方商户 scope 判锁）。仅供结算域服务内部调用（调用方已过 media.performance.settle 权限闸并在同一事务）。
     * 第 926 条：paidCent＝调整前已付的钱（首次出账为 0），新应付承接它、只剩差额待付；已付多于新额的，多出部分另挂向传媒公司收回的应收
     * （BSM:755「应收应付，一律按总额收付、收支两条线，不得轧差」），新额为 0 时只有这笔应收、返回 null。
     */
    public ArApItemRecord postMediaPerformancePayable(String settlementId, String payeeEntityId, String payerMerchantId,
                                                       String projectId, long amountCent, long paidCent) {
        String key = slug(requireText(settlementId, "settlement_id"));
        String itemId = "arap_mps_" + key;
        Optional<ArApItemRecord> existing = repository.findArApItemById(itemId);
        if (existing.isPresent()) {
            return existing.get();
        }
        if (amountCent < 0 || amountCent == 0 && paidCent == 0) {
            throw ApiException.badRequest("VALIDATION_FAILED", "演出结算出账金额必须大于 0");
        }
        String payee = requireText(payeeEntityId, "payee_entity_id");
        String merchantId = trimToNull(payerMerchantId);
        Instant now = Instant.now();
        LocalDate businessDate = businessDayResolver.merchantBusinessDate(trimToNull(projectId), merchantId, now);  // 按营业日（ENUM L187；付方是酒吧按该酒吧）
        if (repository.lockedDailyCloseExistsForDate(businessDate, merchantId, trimToNull(projectId))) {
            throw ApiException.conflict("DAY_CLOSE_LOCKED",
                    "营业日 " + businessDate + " 已锁定，请走补录调整流程");
        }
        if (paidCent > amountCent) {
            persistDerivedArApItem("receivable", payee, "media_performance_settlement", settlementId, paidCent - amountCent, settlementId,
                    merchantId, null, null, trimToNull(projectId));
        }
        if (amountCent == 0) {
            return null;
        }
        long carried = Math.min(paidCent, amountCent);
        ArApItemRecord saved = repository.saveArApItem(new ArApItemRecord(
                itemId, "MPS-" + key, "payable", payee, "media_performance_settlement", settlementId,
                amountCent, carried, amountCent - carried, CURRENCY_CNY, businessDate, null,
                carried == amountCent ? "settled" : "pending_payment", now, now, merchantId, trimToNull(projectId)));
        repository.saveArApItemSource(new ArApItemSourceRecord(
                "arap_src_mps_" + key, itemId, "media_performance_settlement", settlementId, amountCent, now));
        return saved;
    }

    /**
     * TK-29-R3（BSM L1145「已形成结算需要调整时，关联原记录并按既有历史调整规则办理，不覆盖原结果」）：调整时对原演出结算应付按 V344
     * 红冲范式追加冲正行（回指原行 origin_item_id、金额严格取反、status=reversed），原行不动；新金额由新结算行另挂。
     * 第 926 条：已付、未付同样取反（原额补录过的取当前有效的重述行），已付由新应付承接。
     */
    public ArApItemRecord reverseMediaPerformancePayable(String originItemId, String adjustingSettlementId) {
        ArApItemRecord origin = LockedBackfillCurrentItem.lock(ticketPointsJdbc, repository,
                repository.findArApItemByIdForUpdate(requireText(originItemId, "origin_item_id"))
                        .orElseThrow(() -> ApiException.notFound("AR_AP_ITEM_NOT_FOUND", "原演出结算应付不存在")));
        String key = slug(requireText(adjustingSettlementId, "adjusting_settlement_id"));
        Optional<ArApItemRecord> existing = repository.findArApItemById("arap_mpsrev_" + key);
        if (existing.isPresent()) {
            return existing.get();
        }
        Instant now = Instant.now();
        LocalDate businessDate = businessDayResolver.merchantBusinessDate(origin.projectId(), origin.merchantId(), now);  // 按营业日（ENUM L187；付方是酒吧按该酒吧）
        if (repository.lockedDailyCloseExistsForDate(businessDate, origin.merchantId(), origin.projectId())) {
            throw ApiException.conflict("DAY_CLOSE_LOCKED",
                    "营业日 " + businessDate + " 已锁定，请走补录调整流程");
        }
        return repository.appendArApItem(new ArApItemRecord(
                "arap_mpsrev_" + key, "MPSREV-" + key, origin.direction(), origin.counterpartyId(), origin.sourceType(),
                origin.sourceId(), -origin.amountCent(), -origin.paidAmountCent(), -origin.unpaidAmountCent(), CURRENCY_CNY, businessDate,
                origin.accountingPeriod(), "reversed", now, now, origin.merchantId(), origin.projectId(), origin.id(), null));
    }

    public PageResponse<DailyCloseSummaryRecord> listDailyCloseSummaries(String dailyCloseId) {
        String id = requireText(dailyCloseId, "daily_close_id");
        return readPage(
                "finance.daily_close_summary.viewed",
                "finance.daily_close_summary.view_failed",
                "finance.daily_close.manage",
                "finance_daily_close_summary",
                () -> {
                    // 第十八批 R 段 143-R1：与日结写入同一范围闸（商户账号只看本商户的日结，其余按可触及项目）。
                    requireDailyCloseInScope(id, "finance.daily_close.manage");
                    return repository.listDailyCloseSummaries(id);
                });
    }

    /**
     * 第十八批 R 段第 143 条 143-R4（ENUM:190「日结锁定后的补录须上级审批，且不改动已锁定的日结金额：补录金额归入当期，并在补录记录上标明其所属的
     * 原营业日；同时在原营业日的日结锁定表单上关联显示该笔补录的金额与情况，两边互相可查。」；财务 PRD §5.4 日结页面直接展示补录人、补录原因、
     * 批准人含时间）：按日结号查挂在该日结上的锁定后补录，范围同按日结号查汇总。
     */
    public PageResponse<ArApAdjustmentRecord> listDailyCloseAdjustments(String dailyCloseId) {
        String id = requireText(dailyCloseId, "daily_close_id");
        return readPage(
                "finance.daily_close_adjustment.viewed",
                "finance.daily_close_adjustment.view_failed",
                "finance.daily_close.manage",
                "ar_ap_adjustment",
                () -> {
                    requireDailyCloseInScope(id, "finance.daily_close.manage");
                    return repository.listAdjustmentsByDailyClose(id);
                });
    }

    /**
     * 第十八批 P 段第 133 条 133-R2（BSM:1848「财务看退款、差异、日结和结算依据。」、BSM:1682「按营业日生成日结批次。」）：
     * 日结批次按营业日倒序分页。范围同查看类列表（{@link #readProjects}）：平台管理员看全部，商户账号只看本商户，其余按可触及项目。
     * 第十八批 R 段 143-R1：可再按营业日、范围类型、范围编号过滤，页面据此在查不到时显示「待生成」（不入库）。
     * 143-R6：待确认的行有差异时返回 has_difference（{@link #withShiftDifference}）。
     */
    public PageResponse<DailyCloseRecord> listDailyCloses(LocalDate businessDate, String scopeType, String scopeId, int page, int size) {
        return operations.readPageResult(
                AuditedOperation.of(
                        "finance.daily_close.viewed", "finance.daily_close.view_failed",
                        "finance.daily_close.manage", "finance_daily_close"),
                () -> {
                    authorizationService.requirePermission("finance.daily_close.manage");
                    var actor = authorizationService.currentActor();
                    var reach = authorizationService.projectReach(actor, "finance.daily_close.manage");
                    String merchant = reach.platformAdmin() ? null : trimToNull(actor.merchantId());
                    PageResponse<DailyCloseRecord> result = repository.listDailyCloses(merchant, readProjects(reach, merchant),
                            businessDate, trimToNull(scopeType), trimToNull(scopeId), page, size);
                    // ponytail: 143-R6 待确认的行逐行查班次（每页不超过 200 行），慢了再改成一条 SQL。
                    return new PageResponse<>(result.items().stream().map(this::withShiftDifference).toList(),
                            result.page(), result.pageSize(), result.total());
                }
        );
    }

    @com.complex.platform.gate.GuardedAction(capability = "finance.locked_backfill.request")
    @Transactional
    public ArApAdjustmentRecord requestAdjustment(ArApAdjustmentRequest request) {
        return executeWrite(
                "requestArApAdjustment",
                request == null ? null : request.idempotencyKey(),
                request,
                ArApAdjustmentRecord.class,
                "finance.locked_backfill_requested",
                "finance.locked_backfill_request_failed",
                "finance.locked_backfill.request",
                "ar_ap_adjustment",
                () -> createAdjustment(request));
    }

    private ArApAdjustmentRecord createAdjustment(ArApAdjustmentRequest request) {
        ArApAdjustmentRequest actual = requireRequest(request);
        String itemId = requireText(actual.arApItemId(), "ar_ap_item_id");
        // 第十八批 Z 段第 186 条 186-R1（ENUM:190「日结锁定后的补录须上级审批……」；BSM:2023；第七批裁决 19「人工登记收款仍受锁定拦截。」）：
        // 收付款补录（kind=payment）金额为正、收付方式同登记收款，批准后登记收付款；缺省为金额调整（amount）。
        // 186-R2（控制席并入，同根；BSM:1323「……先按原值付款，异议成立后多退少补」）：退款补录（kind=refund）金额为正，收付方式照原收款记录。
        String kind = trimToNull(actual.kind()) == null ? "amount" : requireEnum(actual.kind(), ADJUSTMENT_KINDS, "kind");
        boolean payment = "payment".equals(kind);
        boolean refund = "refund".equals(kind);
        long amountCent = payment || refund ? requirePositive(actual.adjustmentAmountCent(), "adjustment_amount_cent")
                : requireNonZero(actual.adjustmentAmountCent(), "adjustment_amount_cent");
        String paymentMethod = payment ? PaymentChannelPolicy.requireReceiptChannel(actual.paymentMethod(), "payment_method") : null;
        String reason = requireText(actual.reason(), "reason");

        ArApItemRecord item = repository.findArApItemByIdForUpdate(itemId)
                .orElseThrow(() -> ApiException.notFound("AR_AP_ITEM_NOT_FOUND", "应收应付款项不存在或已被删除"));
        rejectPayrollMutation(item);
        // FS-021-R6：锁账补录按项目范围与商户交集办理。
        requireArApScope(item, "finance.locked_backfill.request");
        requireCurrentPurchasePayable(item);

        // 补录只针对已锁定台账（未锁定应直接改账，不走审批）。
        String lockedDayCloseId = repository.findArApItemLockedDayCloseId(itemId)
                .orElseThrow(() -> ApiException.badRequest("AR_AP_ITEM_NOT_LOCKED",
                        "该应收应付款项未被锁定，请直接修改，无需补录调整"));
        if (payment && amountCent > item.unpaidAmountCent()) {
            throw ApiException.badRequest("VALIDATION_FAILED", "支付金额超过未付金额");
        }
        if (!payment && !refund) {
            LockedBackfillCurrentItem.lock(ticketPointsJdbc, repository, item);   // 第 862 条：没有当前有效的一条即 409
        }
        if (refund) {
            // 186-R2：只退应收（同退款路径 REFUND_REQUIRES_RECEIVABLE）；可退余额按所退的那笔原收款算，已退及待退都占额（同退款路径）。
            if (!"receivable".equals(item.direction())) {
                throw ApiException.badRequest("REFUND_REQUIRES_RECEIVABLE", "仅已实际收到的款项可在本入口向原付款人退款");
            }
            ArApPaymentRecord original = refundBackfillTarget(itemId);
            long refunded = repository.sumRefundedAmountByTargetId(original.id());
            if (amountCent > original.amountCent() - refunded) {
                throw ApiException.badRequest("VALIDATION_FAILED",
                        "退款金额超过可退余额（支付金额：" + original.amountCent() + "，已退及待退：" + refunded + "）");
            }
            paymentMethod = original.paymentMethod();
        }

        // 第十八批 AL 段第 253 条 253-R1（BSM:1642「补录必须附原始记录凭证（微信截图、通话录音等）并经审核」；第十八批裁决 56「三种锁账补录提交时必须上传
        // 原始凭证（银行回单、转账截图、异议处理结论等）并写责任人；「业务发生后 3 天内」不套。」）：三种补录一律去空去重后至少一份，且须真实存在（同人工补录）。
        List<String> evidence = actual.evidenceAttachmentIds() == null ? List.of() : actual.evidenceAttachmentIds().stream()
                .filter(java.util.Objects::nonNull).map(String::trim).filter(id -> !id.isEmpty()).distinct().toList();
        if (evidence.isEmpty()) {
            throw ApiException.badRequest("MANUAL_BACKFILL_EVIDENCE_REQUIRED", "补录必须附原始记录凭证（银行回单、转账截图、异议处理结论等）");
        }
        refundEvidenceValidator.requireExisting(evidence, "evidence_attachment_ids");
        // 253-R2（BSM:1642「必须写原因和责任人」）：责任人须为已存在账号（同人工补录，不另核在岗、岗位与权限）。
        String responsible = requireText(actual.responsibleStaffId(), "responsible_staff_id");
        if (accessRepository.findUserById(responsible).isEmpty()) {
            throw ApiException.badRequest("VALIDATION_FAILED", "责任人账号不存在");
        }

        String id = "arap_adj_" + stableToken("ar_ap_adjustment", itemId + ":" + actual.idempotencyKey());
        // 143-R4（ENUM:190「在补录记录上标明其所属的原营业日」）：锁定该台账的日结的营业日。
        LocalDate originalBusinessDate = repository.findDailyCloseById(lockedDayCloseId).map(DailyCloseRecord::businessDate).orElse(null);
        // 245-R1（ENUM:190「日结锁定后的补录须上级审批」；PGM:528；PGM:529）：提交即进统一审批，申请人沿直接上级链到所指定的最终审批人（不填＝直接上级）逐级
        // 审批，涉钱按 1 个工作日到期、超时提醒并升级；全部通过才落账（lockedBackfillDecided）。253-R2（BSM:1642「涉及金额……或责任认定的补录，须由被影响方
        // 之外的主管复核」）：责任人以直接受益人登记，审批链与超时升级都跳过其本人，本人审批被拒。
        String reviewId = reviews.evaluate(new com.complex.platform.governance.review.SupervisorReviewEvaluateRequest(
                actual.idempotencyKey() + ":review", reason, evidence, LOCKED_BACKFILL_REVIEW, "ar_ap_adjustment", id, Math.abs(amountCent),
                "日结锁定后补录：台账 " + item.itemNo() + "，" + ADJUSTMENT_KIND_LABELS.get(kind) + "，金额 "
                        + java.math.BigDecimal.valueOf(amountCent, 2).toPlainString() + " 元，原营业日 " + originalBusinessDate + "，责任人 " + responsible
                        + "；原因 " + reason,
                trimToNull(actual.finalApproverId()), List.of(), responsible)).reviewId();
        return repository.saveArApAdjustment(new ArApAdjustmentRecord(id, itemId, lockedDayCloseId, amountCent, "pending",
                authorizationService.currentActor().id(), null, reason, Instant.now(), null, item.itemNo(), originalBusinessDate, kind, paymentMethod,
                reviewId, evidence, responsible));
    }

    /**
     * 第十八批 AL 段第 245 条 245-R1（ENUM:190「日结锁定后的补录须上级审批」；PGM:528「任一节点驳回则整单退回起草人」）：锁账补录复核单的审批结论回写
     * （照 {@link FinanceReconciliationDifferenceService#decided}）。只认本动作与对象，补录须仍待审且复核单号相符（防重放）；通过即按类型落账（原批准三分支，
     * 落账失败整笔批准回滚、补录与复核单保持待审），驳回不改账；都记批准人＝终审或驳回节点审批人、决定时刻。审批人身份、申请人与受益人不得审批由统一审批链
     * 承担，不再另判审批人范围与自审；退款补录的退款分级授权闸照旧按当前操作人（终审人）的退款额度判（控制席判定）。
     */
    @org.springframework.context.event.EventListener
    @Transactional
    public void lockedBackfillDecided(com.complex.platform.governance.review.SupervisorReviewDecisionRecord decision) {
        if (!LOCKED_BACKFILL_REVIEW.equals(decision.actionType()) || !"ar_ap_adjustment".equals(decision.objectType())) {
            return;
        }
        boolean approve = "approved".equals(decision.reviewStatus());
        if (!approve && !"rejected".equals(decision.reviewStatus())) {
            return;
        }
        ArApAdjustmentRecord adjustment = repository.findArApAdjustmentByIdForUpdate(decision.objectId()).orElse(null);
        if (adjustment == null || !"pending".equals(adjustment.approvalStatus()) || !decision.reviewId().equals(adjustment.reviewId())) {
            return;
        }

        ArApItemRecord item = repository.findArApItemByIdForUpdate(adjustment.arApItemId())
                .orElseThrow(() -> ApiException.notFound("AR_AP_ITEM_NOT_FOUND", "应收应付款项不存在或已被删除"));
        rejectPayrollMutation(item);

        Instant now = Instant.now();
        String approver = authorizationService.currentActor().id();

        if (approve && "payment".equals(adjustment.kind())) {
            // 186-R1：收付款补录批准即登记收付款，不红冲重述、不发金额变动通知；付款时间取批准时刻（ENUM:190「补录金额归入当期」），台账锁与日结汇总不动。
            // 审批人由统一审批按组织层级定（第十八批 AL 段 245-R1）；permission 传 null 只为跳过 requireNotLocked（与裁决 19 的系统落账同一入口），
            // 押金退还、积分发行费的到期闸与已冲正闸、采购应付闸仍在 settleArApItem 里照判。
            settleArApItem(item.id(), adjustment.adjustmentAmountCent(), adjustment.paymentMethod(), now, null,
                    "adj_" + adjustment.id(), null);
        } else if (approve && "refund".equals(adjustment.kind())) {
            // 186-R2（控制席并入，同根）：退款补录批准即按所退的原收款走现有原路退款路径建退款待办，台账、台账锁与日结汇总不动。
            // 审批人由统一审批按组织层级定（第十八批 AL 段 245-R1）；permission 传 null 只为跳过 requireNotLocked（同 186-R1），
            // 可退余额、分级授权、只退应收、沿原收款渠道、后收先退各闸仍在 refund 里照判；现场渠道设备闸（控制席判定）不在后台审批时判，
            // 现金、刷卡的待办在退款办理处登记执行与核实时照判。
            refund(new RefundRequest("adj_" + adjustment.id(), null, List.of(), refundBackfillTarget(item.id()).id(),
                    adjustment.adjustmentAmountCent(), adjustment.reason(), adjustment.paymentMethod(), DEFAULT_REFUND_DIRECTION), null);
        } else if (approve) {
            requireCurrentPurchasePayable(item);
            item = LockedBackfillCurrentItem.lock(ticketPointsJdbc, repository, item);   // 第 862 条：以下「原行」＝当前有效的那条
            // P0-B（V344）红冲：审批通过不再改写原行，改为「原行不动 + 追加一条严格取反的冲正行
            // + 追加一条重述行（原额 + 补录额）」。三行相加恒等于补录后的应有金额（守恒），
            // 且原行的金额与其所属封账经营日永久留痕、事后可逐笔复核。
            // （改造前是直接 UPDATE 原行；且那条 UPDATE 的 SET 列表不含 amount_cent，
            //   真库会落出 paid+unpaid<>amount 从而被 V159 账平 CHECK 拒绝——该路径在真库从未跑通。）
            long restatedAmountCent = item.amountCent() + adjustment.adjustmentAmountCent();
            if (restatedAmountCent <= 0) {
                throw ApiException.badRequest("VALIDATION_FAILED", "调整后金额将为负数，不允许");
            }
            long restatedUnpaidCent = restatedAmountCent - item.paidAmountCent();
            if (restatedUnpaidCent < 0) {
                throw ApiException.badRequest("VALIDATION_FAILED", "调整后未付金额将为负数，不允许");
            }
            // ① 冲正行：原行三个金额列的严格取反（DB 侧 chk_ar_ap_items_amount_balance 对正负两侧同样成立）。
            repository.appendArApItem(correctionItem(item, adjustment, now, true,
                    -item.amountCent(), -item.paidAmountCent(), -item.unpaidAmountCent()));
            // ② 重述行：补录后的应有金额；已收付部分原样承接，未收付部分随之重算。
            ArApItemRecord restated = correctionItem(item, adjustment, now, false,
                    restatedAmountCent, item.paidAmountCent(), restatedUnpaidCent);
            repository.appendArApItem(restated);
            // 第三轮裁决第 4 条「差额收齐后→「已结清」」：红冲＋重述同样改了未清额（如 BSM L1322 账单异议「异议成立后多退少补」），
            // 与登记收付款同一事务回调合同域复核退租结算单（回调入参＝重述行）。
            if (settlementProgress != null) {
                settlementProgress.onArApItemPaid(restated);
            }
            notifyMerchantAmount(item.counterpartyId(), "adjustment", adjustment.adjustmentAmountCent(),
                    (item.displayLabel() != null ? item.displayLabel() : sourceTypeLabel(item.sourceType())) + "调整：" + adjustment.reason(),
                    today(), item.projectId(), adjustment.id());
        }
        // reject：不改账，只标状态。
        repository.updateArApAdjustment(new ArApAdjustmentRecord(adjustment.id(), adjustment.arApItemId(), adjustment.lockedDayCloseId(),
                adjustment.adjustmentAmountCent(), approve ? "approved" : "rejected", adjustment.requestedBy(), approver, adjustment.reason(),
                adjustment.createdAt(), now, adjustment.itemNo(), adjustment.originalBusinessDate(), adjustment.kind(), adjustment.paymentMethod(),
                adjustment.reviewId(), adjustment.evidenceAttachmentIds(), adjustment.responsibleStaffId()));
        // 审计事件名沿用旧审批口径；审批码已退役，权限参数记申请码。
        auditEventService.recordSuccess(approve ? "finance.locked_backfill_approved" : "finance.locked_backfill_rejected",
                "finance.locked_backfill.request", "ar_ap_adjustment", adjustment.id(), null, null, Map.of("review_id", decision.reviewId()));
    }

    /**
     * 第十八批 AL 段第 253 条 253-R1（BSM:1642「补录必须附原始记录凭证……并经审核」）：不带商户编号的账号回读锁账补录原始凭证时，引用该附件的补录里有一笔——
     * 本人是其复核单链上任一节点审批人或被转发人，或能过按日结查补录的同一道范围闸（finance.daily_close.manage 可触及该日结）——即可看（证据附件回读调；
     * 照 {@link FinanceReconciliationDifferenceService#canViewStatement}）。
     */
    public boolean canViewLockedBackfillEvidence(String attachmentId) {
        String actorId = authorizationService.currentActor().id();
        for (ArApAdjustmentRecord adjustment : repository.listArApAdjustmentsByEvidenceAttachment(attachmentId)) {
            if (adjustment.reviewId() != null && supervisorReviews.listChainNodes(adjustment.reviewId()).stream()
                    .anyMatch(node -> actorId.equals(node.approverId()) || actorId.equals(node.forwardedTo()))) {
                return true;
            }
            try {
                requireDailyCloseInScope(adjustment.lockedDayCloseId(), "finance.daily_close.manage");
                return true;
            } catch (ApiException outOfScope) {
                // 不可触及这笔补录的日结：看下一笔。
            }
        }
        return false;
    }

    /**
     * 第十八批 Z 段 186-R2：退款补录退的原收款——该台账最后一笔尚未退完（按退款成功计）的收款，即现有退款路径「须先退完该单后收的款项」
     * （REFUND_LATEST_PAYMENT_FIRST）唯一放行的那笔；没有可退的收款 400。
     */
    private ArApPaymentRecord refundBackfillTarget(String itemId) {
        return repository.listArApPayments(itemId).stream()
                .filter(payment -> repository.sumSucceededRefundAmountByTargetId(payment.id()) < payment.amountCent())
                .findFirst()
                .orElseThrow(() -> ApiException.badRequest("VALIDATION_FAILED", "该台账没有可退的收款"));
    }

    /**
     * P0-B（V344）红冲派生行构造：冲正行（reversal=true，金额取反）与重述行（reversal=false，补录后金额）。
     * 两行都刻意沿用原行的收付方向 / 往来对象 / 来源单据 / 到期日 / 会计期间 / 商户与项目归属——
     * 这样按任一维度聚合时「原行 + 冲正行 + 重述行」天然净成补录后的金额，下游报表零改动即正确；
     * 唯一识别靠 origin_item_id（回指原行）与 adjustment_id（回指补录工单）。
     * 派生行不继承 locked_day_close_id：它们是当期新增的更正凭证，可继续正常收付，不再被原封账锁冻结。
     * 第十八批 S 段第 160 条 160-R1：经营看板按批准当日计补录差额（ENUM:190「补录金额归入当期」），见 JdbcAnalyticsRepository 两条合同应收取数
     * （sumContractRentReceivableByMerchant、sumContractRentReceivableByMerchantProject）；到期日仍沿用原行（缴费期限不变）。
     */
    private ArApItemRecord correctionItem(ArApItemRecord origin, ArApAdjustmentRecord adjustment, Instant now,
                                          boolean reversal, long amountCent, long paidCent, long unpaidCent) {
        String status = reversal
                ? "reversed"
                : (unpaidCent == 0
                        ? "settled"
                        : ("receivable".equals(origin.direction()) ? "pending_collection" : "pending_payment"));
        return new ArApItemRecord(
                (reversal ? "arap_rev_" : "arap_res_") + adjustment.id(),
                correctionItemNo(origin.itemNo(), reversal ? "-CZ-" : "-BL-", adjustment.id()),
                origin.direction(),
                origin.counterpartyId(),
                origin.sourceType(),
                origin.sourceId(),
                amountCent,
                paidCent,
                unpaidCent,
                origin.currency(),
                origin.dueDate(),
                origin.accountingPeriod(),
                status,
                now,
                now,
                origin.merchantId(),
                origin.projectId(),
                origin.id(),
                adjustment.id());
    }

    /** 派生行单据号 = 原单据号 + 红冲/重述标记 + 工单 id（工单 id 全局唯一 → 单据号天然不撞）；超长退化为不带原单据号的短式。 */
    private String correctionItemNo(String originItemNo, String marker, String adjustmentId) {
        String candidate = (originItemNo == null || originItemNo.isBlank() ? "ARAP" : originItemNo)
                + marker + adjustmentId;
        return candidate.length() <= 128 ? candidate : ("ARAP" + marker + adjustmentId);
    }

    private void requireNotLocked(String arApItemId) {
        if (repository.findArApItemLockedDayCloseId(arApItemId).isPresent()) {
            throw ApiException.conflict("DAY_CLOSE_LOCKED",
                    "该应收应付款项已被日结锁定，请走补录调整流程");
        }
    }

    private long requireNonZero(Long value, String fieldName) {
        if (value == null) {
            throw ApiException.badRequest("VALIDATION_FAILED", fieldName + " is required");
        }
        if (value == 0) {
            throw ApiException.badRequest("VALIDATION_FAILED", fieldName + " 不能为 0");
        }
        return value;
    }

    private ArApItemRecord createItem(ArApItemRequest request, boolean overrideProjectScope, String overrideProjectId,
            String overrideMerchantId) {
        ArApItemRequest actual = requireRequest(request);
        String direction = requireEnum(actual.direction(), DIRECTIONS, "direction");
        String sourceType = optionalEnum(actual.sourceType(), SOURCE_TYPES, "source_type");
        long amountCent = requirePositive(actual.amountCent(), "amount_cent");
        // 第 839 条：按月结的赠饮往来不预设到期日，由 MerchantFeePostings 补定。
        LocalDate dueDate = "pass_drink_settlement".equals(sourceType) && actual.accountingPeriod() != null
                ? actual.dueDate() : requireDate(actual.dueDate(), "due_date");
        // F-OPS-09：用本条目将落账的 merchant scope 判锁，与下方 ArApItemRecord.merchantId 同口径——
        // 商户 scope 仅受本商户封账约束，平台口径受任一封账约束。
        // 225-R1：调用方显式给了落账商户的（平台侧财务 BP 处置酒吧账单异常），按它落账、判锁，不取过账人的商户范围。
        Optional<String> scope = overrideMerchantId != null
                ? Optional.of(overrideMerchantId) : authorizationService.currentMerchantScope();
        // P1-A：落账即写入综合体维度(与 merchantId 同来源=创建方 token 的 scope),历史行由 V243 回填。
        // 🔴 P2(2026-07-21):调用方可显式指定项目归属覆盖 token 项目域——结算过账按 source_type 派生
        //   (ticket_distribution=bill.projectId、platform_incentive_subsidy=平台域 NULL),不再继承过账人 token 域,
        //   防项目域管理员经网关过账把 td/pis 两类行错打成其项目(下游项目公司聚合会误吸补贴/错算)。
        //   Optional.ofNullable 天然表达「显式平台 NULL」:override=true 且 overrideProjectId=null → empty → project_id=NULL。
        Optional<String> projectScope = overrideProjectScope
                ? Optional.ofNullable(overrideProjectId)
                : authorizationService.currentProjectScopeQuietly();
        // R5 T7 硬拦截：禁止向已锁定经营日新增/回填台账，必须走补录审批。
        if (dueDate != null && repository.lockedDailyCloseExistsForDate(dueDate, scope.orElse(null), projectScope.orElse(null))) {
            throw ApiException.conflict("DAY_CLOSE_LOCKED",
                    "营业日 " + dueDate + " 已锁定，请走补录调整流程");
        }
        Instant now = Instant.now();
        String slug = slug(actual.idempotencyKey());
        String id = "arap_" + slug;
        // 第十八批 AV 段 321-R1：item_no 取完整 slug（≤40，ARAP＋毫秒＋-＋slug 不超 varchar(128)），同派生入账 persistDerivedArApItem：
        // 只取前 12 字符时幂等键前缀相同的两笔（如结算过账 settle-td-＋摘要）在同一毫秒写入即撞 ar_ap_items_item_no_key。
        ArApItemRecord item = new ArApItemRecord(
                id,
                "ARAP" + now.toEpochMilli() + "-" + slug,
                direction,
                requireText(actual.counterpartyId(), "counterparty_id"),
                sourceType,
                trimToNull(actual.sourceId()),
                amountCent,
                0L,
                amountCent,
                CURRENCY_CNY,
                dueDate,
                trimToNull(actual.accountingPeriod()),
                "receivable".equals(direction) ? "pending_collection" : "pending_payment",
                now,
                now,
                scope.orElse(null),
                projectScope.orElse(null)
        );
        ArApItemRecord saved = repository.saveArApItem(item);
        if (saved.sourceId() != null && saved.sourceType() != null) {
            repository.saveArApItemSource(new ArApItemSourceRecord(
                    "arap_src_" + slug(actual.idempotencyKey()),
                    saved.id(),
                    saved.sourceType(),
                    saved.sourceId(),
                    saved.amountCent(),
                    now
            ));
        }
        return saved;
    }

    private ArApPaymentResponse registerPayment(String arApItemId, ArApPaymentRequest request) {
        ArApPaymentRequest actual = requireRequest(request);
        long amountCent = requirePositive(actual.amountCent(), "amount_cent");
        // 跨模块闭环②a：登记收付款=资金动作高风险，接入 MDM 门控。
        // 现场/工作机收款时请求携带 deviceId → 触发硬门控；后台台账类登记无设备上下文 → 留空安全跳过。
        requireManagedDeviceForFinanceAction(actual.deviceId(), "finance.payment");

        return settleArApItem(
                arApItemId,
                amountCent,
                PaymentChannelPolicy.requireReceiptChannel(actual.paymentMethod(), "payment_method"),
                actual.paymentTime(),
                trimToNull(actual.bankFlowRef()),
                actual.idempotencyKey(), "finance.payment.register");
    }

    /**
     * ar_ap 台账结算回写公共逻辑（FOR UPDATE 行锁防并发双扣 + 跨商户校验 + 锁定日拦截 + 登记 payment + 回写 paid/unpaid/status）。
     * 供 registerPayment（在线/后台登记收付款）与 F1 confirmOffline（线下确认收款关联应收）共用，保证回款口径一致。
     * permission 为 null 仅限系统按结算清单自动落账（退租押金抵扣销账），不按操作人权限范围复核，也不受日结锁定拦截（见下）；
     * 第十八批 Z 段 186-R1 锁定后收付款补录经上级批准后也传 null（第十八批 AL 段 245-R1 起审批人由统一审批按组织层级定，见 lockedBackfillDecided）。
     */
    ArApPaymentResponse settleArApItem(
            String arApItemId, long amountCent, String paymentMethod,
            Instant paymentTime, String bankFlowRef, String idempotencyKey, String permission) {
        ArApItemRecord current = repository.findArApItemByIdForUpdate(arApItemId)
                .orElseThrow(() -> ApiException.notFound("AR_AP_ITEM_NOT_FOUND", "应收应付款项不存在或已被删除"));
        // 第十八批 ED 段第 641 条（看-21「允许当班收银当场退现金」）：只此一处用收银权限码，范围与第二人确认已由 BarDepositCashRefundService 判，不等付款确认。
        boolean counterDepositRefund = "bar_deposit_refund".equals(current.sourceType()) && "bar.shift.manage".equals(permission);
        if (permission != null && !counterDepositRefund) {
            requireArApScope(current, permission);
        }
        requireCurrentPurchasePayable(current);
        // R5 T7 硬拦截：已锁定台账禁止直接登记收付款，必须走补录审批。系统按终止结算清单自动落账（permission 为 null）不在此限：
        // BSM L2023「日结锁定后不能直接补录影响金额，必须上级审批通过后补录」——终止结算多级审批全部通过即该上级审批，财务结算 PRD L957
        // 「系统按清单自动落账……不另设独立抵扣审批或手动确认入口」；被押金覆盖的欠费正是到期日已日结的账单，拦下即终审整笔回滚。
        if (permission != null) {
            requireNotLocked(current.id());
        }
        // 第四轮裁决第 2 条「作废……尚未收款的预排租金/物业费应收（留痕）」：已有冲正/重述行回指的原行不再是有效款项，不可再登记收付
        // （所有登记入口经此统一回写点：登记收付款、线下确认、押金抵扣、分红抵扣）。
        if (repository.hasCorrectionItems(current.id())) {
            throw ApiException.conflict("AR_AP_ITEM_REVERSED", "该应收应付已被冲正作废，请使用当前有效款项");
        }
        if ("ticket_points_issuance".equals(current.sourceType())) {
            // 月结异议可能在正式台账生成后、当日付款前提出；来源账单仍须保留付款拦截。
            var bill=ticketPointsJdbc.queryForMap("SELECT id,project_id,due_date,visible_at FROM ticket_points_monthly_bills WHERE id=? FOR UPDATE",current.sourceId());
            LocalDate due=current.dueDate();
            LocalDate paymentDay=(paymentTime==null?Instant.now():paymentTime).atZone(com.complex.platform.common.LocalZone.ID).toLocalDate();
            if(paymentDay.isBefore(due) || LocalDate.now(com.complex.platform.common.LocalZone.ID).isBefore(due))
                throw ApiException.conflict("POINTS_BILL_NOT_DUE","尚未到积分账单已锁定的可付日");
            if(ticketPointsJdbc.queryForObject("SELECT count(*) FROM ticket_points_bill_objections WHERE bill_id=? AND status='open'",Integer.class,current.sourceId())>0
                    || ticketPointsJdbc.queryForObject("SELECT count(*) FROM ticket_points_portal_outages WHERE project_id=? AND status='pending_review' AND unavailable_to>?",Integer.class,bill.get("project_id"),bill.get("visible_at"))>0)
                throw ApiException.conflict("POINTS_BILL_REVIEW_PENDING","积分账单有未结异议或门户不可用事实待复核，暂不可登记付款");
        }
        // HP-C06（BSM L1352／ENUM L252「以退租结算算账完成为准执行支付，且不早于等待期届满」「押金退还支付不受三个付账日与账单异议期约束」）：
        // 到期日＝合同域算好的 max(算账完成日, 最后审批完成日＋等待期)；所在地今天、或所登记的付款时间（缺省 now，换所在地日期；第三轮控制席约定，
        // 照 POINTS_BILL_NOT_DUE）早于到期日均拒绝登记付款，不另挂付账日/异议期闸。
        if ("deposit_refund".equals(current.sourceType())) {
            LocalDate paymentDay = (paymentTime == null ? Instant.now() : paymentTime)
                    .atZone(com.complex.platform.common.LocalZone.ID).toLocalDate();
            if (paymentDay.isBefore(current.dueDate())
                    || LocalDate.now(com.complex.platform.common.LocalZone.ID).isBefore(current.dueDate())) {
                throw ApiException.conflict("DEPOSIT_REFUND_NOT_DUE", "押金退还不早于 " + current.dueDate()
                        + " 支付（等待期届满或退租结算算账完成之日），届时方可登记付款");
            }
        }
        // V304 硬拦截：分红发放保护线留存（待释放）应付未释放前禁止付款——「待释放」是真锁不是标签，
        // 须先经释放（re-tag 为 dividend_reserve_released）才可发放给主理人，否则绕过释放规则提前发放留存。
        if ("dividend_reserve_withheld".equals(current.sourceType())) {
            throw ApiException.conflict("DIVIDEND_RESERVE_NOT_RELEASED",
                    "该应付为分红发放保护线留存（待释放），需先释放才能发放给主理人");
        }
        // 第十八批 AM 段第 241 条 241-R1（第十八批裁决 55「所有应付都先走付款确认」；BSM:1803「主线与各条平行线都通过才完成付款确认」）：应付登记付款前
        // 须有已通过的付款确认。登记付款、线下确认关联应付、锁账收付款补录批准都经此一处，不看 permission（补录未确认时终审 409、补录与复核单保持待审）。
        // 241-R9（第十八批裁决 69「付款方是平台主体的应收，登记收款前也须付款确认」）：付款方是平台主体的来源的应收同样过闸；分红抵欠款、退租押金
        // 抵扣不是出款，不判。
        if (!counterDepositRefund && "payable".equals(current.direction()) || ("receivable".equals(current.direction())
                && PaymentConfirmationService.PLATFORM_PAYER_RECEIVABLE_SOURCES.contains(current.sourceType())
                && !"dividend_offset".equals(paymentMethod) && !DEPOSIT_OFFSET_METHOD.equals(paymentMethod))) {
            requirePaymentConfirmed("ar_ap_item", current.id());
        }
        if (amountCent > current.unpaidAmountCent()) {
            throw ApiException.badRequest("VALIDATION_FAILED", "支付金额超过未付金额");
        }
        Instant now = Instant.now();
        String paymentId = "arap_pay_" + stableToken("ar_ap_payment", arApItemId + ":" + idempotencyKey);
        // HP-C03-2（BSM L1353「实际收款或退款成功后才更新已收押金余额……不将未来应收视为到账」）：变更押金补退差额按每笔实收/实付
        // 写 deposit_ledger collect/refund 行并更新已收押金余额；退还超余额拒绝（与押金四动作同一校验）。
        // 第十八批 AZ 段 285-R1（BSM:1353 同句）：合同生效挂的押金应收（contract_deposit）按每笔实收同样写 collect 行。
        if ("deposit_adjustment".equals(current.sourceType()) || "contract_deposit".equals(current.sourceType())) {
            recordDepositAdjustmentLedger(current, amountCent, paymentId, now);
        }
        // 主键纳入 arApItemId，同一幂等键用于不同台账项产生不同 paymentId，避免 ON CONFLICT 覆盖。
        ArApPaymentRecord payment = repository.saveArApPayment(new ArApPaymentRecord(
                paymentId,
                current.id(),
                amountCent,
                paymentMethod,
                paymentTime == null ? now : paymentTime,
                bankFlowRef,
                now
        ));
        long paidAmountCent = current.paidAmountCent() + amountCent;
        long unpaidAmountCent = current.amountCent() - paidAmountCent;
        String status = unpaidAmountCent == 0 ? "settled" : "partial_paid";
        ArApItemRecord updated = repository.updateArApItemLedger(new ArApItemRecord(
                current.id(),
                current.itemNo(),
                current.direction(),
                current.counterpartyId(),
                current.sourceType(),
                current.sourceId(),
                current.amountCent(),
                paidAmountCent,
                unpaidAmountCent,
                current.currency(),
                current.dueDate(),
                current.accountingPeriod(),
                status,
                current.createdAt(),
                now,
                current.merchantId(),
                current.projectId(),
                current.originItemId(),
                current.adjustmentId()
        ));
        // 第三轮裁决第 4 条：同一事务内回调合同域推进「押金抵扣中」「欠费追缴中」的退租结算单。
        if (settlementProgress != null) {
            settlementProgress.onArApItemPaid(updated);
        }
        // FS-017：存酒退出承接垫付追收应收结清 → 同一事务内回写补存/赔付记录的追收状态（对客结案不读此状态）。
        if (savedBottleRemedyRecovery != null && "saved_bottle_remedy_recovery".equals(updated.sourceType())
                && "settled".equals(updated.status())) {
            savedBottleRemedyRecovery.onRecoverySettled(updated);
        }
        // 复核 money I2（BSM L1062「退款处理中的记录继续关联原付款，只有实际退款成功才记为已退」）：订台定金达标原路退款应付
        // 实付结清 → 同一事务回写定金为「达标已原路退回」（挂应付时只是退款处理中，定金仍为已支付）。
        if (ticketPointsJdbc != null && "bar_deposit_refund".equals(updated.sourceType()) && "settled".equals(updated.status())) {
            int refunded = ticketPointsJdbc.update("""
                    UPDATE bar_reservations SET deposit_status='settled', deposit_settlement='refunded_on_threshold',
                           deposit_settled_at=now(), updated_at=now()
                     WHERE id=? AND deposit_status='paid'
                    """, updated.sourceId());
            // 第十四批 OBS-13-03（BSM L1596「定金原路退回通知」）：实际退回后才发。
            if (refunded == 1 && refundEvents != null) {
                refundEvents.publishEvent(new BarDepositRefunded(updated.sourceId()));
            }
        }
        // 第十一批 TK-04-b（BSM L823「退款成功时取消对应尚待确认积分」）：退款应付实付结清＝退款已实际退出，同一事务通知来源域回写。
        if (refundEvents != null && "refund".equals(updated.sourceType()) && "payable".equals(updated.direction())
                && "settled".equals(updated.status())) {
            refundEvents.publishEvent(new RefundPayableSettled(updated.id(), updated.sourceId()));
        }
        // FS-021-R5（BSM L1683「每笔应付的实际到账结果回写该笔应付」）：确认到账即回写在途那次付款为到账。
        if (ticketPointsJdbc != null) {
            ticketPointsJdbc.update("""
                    UPDATE internal_payable_payment_attempts SET status='succeeded',resolved_at=now(),resolved_by=?
                     WHERE ar_ap_item_id=? AND status='initiated'
                    """, permission == null ? "system" : authorizationService.currentActor().id(), current.id());
        }
        return new ArApPaymentResponse(payment, updated);
    }

    private void recordDepositAdjustmentLedger(ArApItemRecord item, long amountCent, String paymentId, Instant now) {
        String merchantId = item.counterpartyId();
        long balance = repository.currentDepositBalanceForUpdate(merchantId);
        boolean collect = "receivable".equals(item.direction());
        if (!collect && amountCent > balance) {
            throw ApiException.badRequest("DEPOSIT_INSUFFICIENT", "押金退还 " + amountCent + " 超过余额 " + balance);
        }
        repository.saveDepositLedger(new DepositLedgerRecord("deposit_adj_" + stableToken("deposit_adjustment", paymentId),
                merchantId, collect ? "collect" : "refund", amountCent, collect ? balance + amountCent : balance - amountCent,
                item.id(), "contract_deposit".equals(item.sourceType()) ? "合同押金实收" : "变更押金补退差额", now));
    }

    /** 日结所属综合体：merchant/bar 范围取其所属项目（酒吧即业态为酒吧的商户），其余范围的 scope_id 即项目。 */
    private String dailyCloseProject(String scopeType, String scopeId) {
        return "merchant".equals(scopeType) || "bar".equals(scopeType) ? businessDayResolver.projectOfMerchant(scopeId) : scopeId;
    }

    /**
     * 第十八批 V 段第 159 条 159-R1（ENUM:190「非最终快照的数据一律不得进入结算、分红、正式提成计算和对账关账」「「最终快照」指某一营业日的某一类数据
     * 在该营业日结束后不再变动的状态。」；第十八批裁决 35「酒吧逐店逐日查；游乐等按综合体逐日查」；18R 143-R3 复核修复补记「……
     * 酒吧与综合体都跳过建档之前的营业日」）：下游取数前列出 from～to（含两端）里所给类别尚未标记为最终的营业日。第十八批 AZ 段 356-R1：酒吧不论在营、
     * 停用或存档都是检查单位，存档时刻所在营业日之后、关停结算最后营业日之后不再查（{@link FinanceRepository.FinalMarkUnit#owes}）。单位：商户是酒吧按该酒吧，
     * 否则按综合体（projectId，为空取商户所属综合体）；不在逾期待办同一检查单位集合（{@link FinanceRepository#listFinalMarkUnits}）里的单位
     * 没有标记义务，返回空。建档之前的营业日不查；今天及以后还不能标的营业日照算未最终。每行「yyyy-MM-dd 单位名：类别原词、类别原词」，
     * 按营业日升序；空＝全部已最终。不开事务、不抛业务异常、不判登录人与范围（系统作业与不持日结权限的月结操作人都调）。
     */
    public List<String> nonFinalDays(String merchantId, String projectId, LocalDate from, LocalDate to,
            java.util.Collection<String> categories) {
        String bar = businessDayResolver.barOfMerchant(merchantId);
        String project = bar != null ? null : projectId != null ? projectId : businessDayResolver.projectOfMerchant(merchantId);
        return repository.listFinalMarkUnits().stream()
                .filter(unit -> bar != null ? bar.equals(unit.bar()) : unit.bar() == null && unit.id().equals(project))
                .findFirst().map(unit -> unitNonFinalDays(unit, from, to, categories)).orElse(List.of());
    }

    /** 159-R1：projectId 为空取全部检查单位，否则取该综合体及其下各酒吧（356-R1 起含停用、存档）；逐单位同 {@link #nonFinalDays}，按单位、营业日拼接。 */
    public List<String> nonFinalDaysAllUnits(String projectId, LocalDate from, LocalDate to, java.util.Collection<String> categories) {
        return repository.listFinalMarkUnits().stream().filter(unit -> projectId == null || projectId.equals(unit.project()))
                .flatMap(unit -> unitNonFinalDays(unit, from, to, categories).stream()).toList();
    }

    /**
     * 第十八批 AQ 段第 243 条 243-R1（ENUM:190；BSM:1787「酒吧关闭须完成关停结算，依法核清本次分红」）：已登记关停结算的酒吧按该店查 from～to 的
     * 未最终营业日，停用、存档后照查；逐日同 {@link #unitNonFinalDays}（356-R1：存档时刻所在营业日之后不再查）。
     */
    public List<String> nonFinalDaysOfBar(String barId, LocalDate from, LocalDate to, java.util.Collection<String> categories) {
        return repository.findBarFinalMarkUnit(barId).map(unit -> unitNonFinalDays(unit, from, to, categories)).orElse(List.of());
    }

    /** 159-R1：未最终营业日的提示文案——各行以「；」连接，最多列 10 行，超出时末尾加「等，共 N 条」。 */
    public static String describeNonFinalDays(List<String> lines) {
        String shown = String.join("；", lines.subList(0, Math.min(lines.size(), 10)));
        return lines.size() > 10 ? shown + "等，共 " + lines.size() + " 条" : shown;
    }

    /**
     * 第十八批 Z 段第 188 条 188-R1（BSM:1803「封账由财务部门执行，条件是账目已算清楚、经确认无误、四流一致。」；PGM:664「跨主体与平台层面的财务工作——
     * 三方对账、分账复核、封账、开票、付款执行、守恒校验不通过时的追查——由财务中心负责。」；ENUM:190「非最终快照的数据一律不得进入结算、分红、正式提成计算和对账关账」；
     * 第十八批裁决 41「财务中心按综合体＋月份在平台办理；只放行该月每天五类数据都已最终、日结都已锁定的月份……
     * 封账不能撤销，不另加拦截」；第十八批 ET 段第 753 条 753-R3，BSM:1804「封账时对本期实际发生的每一类业务逐项核对，缺少生效配置、缺任一项核对结果或差异未清的，
     * 一律不得封账」）：按综合体＋月份封账。范围闸同日结的 project 范围（{@link #requireDailyCloseScope}：商户账号 403，综合体须在可触及范围内），
     * 在幂等之前；之后依次拦——该月检查单位（{@link #nonFinalDaysAllUnits}）有未最终营业日 409 PERIOD_CLOSE_DATA_NOT_FINAL；
     * 有营业日没有已锁定或已归档的日结 409 PERIOD_CLOSE_DAY_NOT_LOCKED（单位与建档前跳过同 {@link #unitNonFinalDays}）；已封过 409 PERIOD_ALREADY_CLOSED；
     * 四流逐类核对没过 409 PERIOD_CLOSE_FOUR_FLOW_*（{@link FinanceFourFlowCheckService#requireCleared}）。
     * 不提供撤销，也不另加写入拦截（该月营业日已全部锁定，锁定后补录照常归入当期）。
     */
    @com.complex.platform.gate.GuardedAction(capability = "finance.period_close.execute")
    @Transactional
    public PeriodCloseRecord closePeriod(com.complex.platform.finance.dto.PeriodCloseRequest request) {
        com.complex.platform.finance.dto.PeriodCloseRequest actual = requireRequest(request);
        String projectId = requireText(actual.projectId(), "project_id");
        requireDailyCloseScope("project", projectId, "finance.period_close.execute", "封账");
        return executeWrite(
                "closePeriod",
                actual.idempotencyKey(),
                actual,
                PeriodCloseRecord.class,
                "finance_period.closed",
                "finance_period.close_failed",
                "finance.period_close.execute",
                "finance_period_close",
                () -> {
                    java.time.YearMonth month;
                    try {
                        month = java.time.YearMonth.parse(requireText(actual.periodMonth(), "period_month"));
                    } catch (java.time.DateTimeException exception) {
                        throw ApiException.badRequest("VALIDATION_FAILED", "封账月份格式不正确，应为 YYYY-MM");
                    }
                    LocalDate from = month.atDay(1);
                    LocalDate to = month.atEndOfMonth();
                    List<String> notFinal = nonFinalDaysAllUnits(projectId, from, to, FINAL_MARK_CATEGORIES.keySet());
                    if (!notFinal.isEmpty()) {
                        throw ApiException.conflict("PERIOD_CLOSE_DATA_NOT_FINAL",
                                "以下营业日数据尚未标记为最终，不能封账：" + describeNonFinalDays(notFinal));
                    }
                    List<String> unlocked = repository.listFinalMarkUnits().stream().filter(unit -> projectId.equals(unit.project()))
                            .flatMap(unit -> repository.unlockedCloseDays(unit.bar(), unit.bar() == null ? unit.id() : null, from, to)
                                    .stream()
                                    .filter(day -> unit.owes(day, businessDayResolver.start(unit.project(), unit.bar(), day),
                                            businessDayResolver.end(unit.project(), unit.bar(), day)))
                                    .map(day -> day + " " + unit.name()))
                            .toList();
                    if (!unlocked.isEmpty()) {
                        throw ApiException.conflict("PERIOD_CLOSE_DAY_NOT_LOCKED",
                                "以下营业日的日结尚未锁定，不能封账：" + describeNonFinalDays(unlocked));
                    }
                    if (repository.periodCloseExists(projectId, from)) {
                        throw ApiException.conflict("PERIOD_ALREADY_CLOSED", "该综合体该月已封账，封账不能撤销");
                    }
                    fourFlowChecks.requireCleared(projectId, month);
                    return repository.savePeriodClose(new PeriodCloseRecord(
                            "period_close_" + stableToken("period_close", projectId + ":" + month), projectId, month.toString(),
                            authorizationService.currentActor().id(), Instant.now()));
                });
    }

    /**
     * 188-R1：已封账月份，按月份倒序。范围同日结列表（{@link #listDailyCloses}）：平台管理员看全部；商户账号只看本商户范围，封账按综合体办，没有可看的；
     * 其余按 finance.period_close.execute 可触及的项目。projectId 非空再按综合体过滤。
     */
    public PageResponse<PeriodCloseRecord> listPeriodCloses(String projectId) {
        return readPage("finance_period.viewed", "finance_period.view_failed", "finance.period_close.execute", "finance_period_close",
                () -> {
                    authorizationService.requirePermission("finance.period_close.execute");
                    var actor = authorizationService.currentActor();
                    var reach = authorizationService.projectReach(actor, "finance.period_close.execute");
                    Set<String> projects = reach.platformAdmin() ? null
                            : trimToNull(actor.merchantId()) != null ? Set.of() : reach.organizationIds();
                    return repository.listPeriodCloses(projects, trimToNull(projectId));
                });
    }

    private List<String> unitNonFinalDays(FinanceRepository.FinalMarkUnit unit, LocalDate from, LocalDate to,
            java.util.Collection<String> categories) {
        // 整段营业日都在建档之前：不查标记（先判区间末日，省掉逐单位查库）。
        if (!businessDayResolver.end(unit.project(), unit.bar(), to).isAfter(unit.created())) {
            return List.of();
        }
        Map<LocalDate, Set<String>> marked = repository.finalMarkCategoriesByDay(unit.bar(), unit.bar() == null ? unit.id() : null,
                from, to);
        List<String> lines = new java.util.ArrayList<>();
        for (LocalDate day = from; !day.isAfter(to); day = day.plusDays(1)) {
            // 第十八批 AZ 段 356-R1：建档之前、存档时刻所在营业日之后、关停结算最后营业日之后的营业日不查。
            if (!unit.owes(day, businessDayResolver.start(unit.project(), unit.bar(), day),
                    businessDayResolver.end(unit.project(), unit.bar(), day))) {
                continue;
            }
            Set<String> done = marked.getOrDefault(day, Set.of());
            List<String> missing = FINAL_MARK_CATEGORIES.entrySet().stream()
                    .filter(e -> categories.contains(e.getKey()) && !done.contains(e.getKey())).map(Map.Entry::getValue).toList();
            if (!missing.isEmpty()) {
                lines.add(day + " " + unit.name() + "：" + String.join("、", missing));
            }
        }
        return lines;
    }

    /**
     * 143-R1 日结范围闸（PGM:664「单店层面的财务工作——日结确认与锁定……由该酒吧对应的财务 BP 负责」；PGM:659「所有业务数据默认按项目隔离，
     * 普通岗位没有跨项目查看权」）：写法同 {@link #requireArApScope}——商户账号只认本商户的 merchant、bar 范围；其余账号按该码可触及的项目
     * 覆盖日结所属综合体（{@link #dailyCloseProject}）。
     */
    private void requireDailyCloseScope(String scopeType, String scopeId, String permission) {
        requireDailyCloseScope(scopeType, scopeId, permission, "日结");
    }

    /** 180-R2：对账批次与差异（批次随日结生成，范围即日结范围）也过这道闸，subject 只改报错里的对象名；753-R2 封账核对同用（包内可见）。 */
    void requireDailyCloseScope(String scopeType, String scopeId, String permission, String subject) {
        authorizationService.requirePermission(permission);
        var actor = authorizationService.currentActor();
        var reach = authorizationService.projectReach(actor, permission);
        if (!reach.platformAdmin() && trimToNull(actor.merchantId()) != null) {
            if (!("merchant".equals(scopeType) || "bar".equals(scopeType)) || !actor.merchantId().equals(scopeId)) {
                throw ApiException.forbidden("CROSS_MERCHANT_FORBIDDEN", "无权操作其他商户的" + subject);
            }
            return;
        }
        if (!reach.covers(dailyCloseProject(scopeType, scopeId))) {
            throw ApiException.forbidden("CROSS_PROJECT_FORBIDDEN", "无权操作其他项目的" + subject);
        }
    }

    /** 143-R1：按日结号办理或查看前先取日结（无则 404）再过范围闸；在幂等之前调。第 395 条 E1-R16 日结上的追溯差额同用（包内可见）。 */
    DailyCloseRecord requireDailyCloseInScope(String dailyCloseId, String permission) {
        DailyCloseRecord dailyClose = repository.findDailyCloseById(requireText(dailyCloseId, "daily_close_id"))
                .orElseThrow(() -> ApiException.notFound("DAILY_CLOSE_NOT_FOUND", "日结记录不存在或已被删除"));
        requireDailyCloseScope(dailyClose.scopeType(), dailyClose.scopeId(), permission);
        return dailyClose;
    }

    private DailyCloseRecord generateDailyClose(DailyCloseRequest actual) {
        LocalDate businessDate = requireDate(actual.businessDate(), "business_date");
        String scopeType = requireEnum(actual.scopeType(), DAILY_CLOSE_SCOPES, "scope_type");
        String scopeId = requireText(actual.scopeId(), "scope_id");

        // P1 fix: prevent duplicate closes for the same date + scope using different keys
        if (repository.dailyCloseExists(businessDate, scopeType, scopeId)) {
            throw ApiException.conflict("DAILY_CLOSE_EXISTS",
                    "该营业日该范围已生成日结：日期 " + businessDate + "，范围 " + scopeType + "/" + scopeId);
        }
        Instant now = Instant.now();
        String dailyCloseId = "daily_close_" + slug(actual.idempotencyKey());
        DailyCloseRecord saved = repository.saveDailyClose(new DailyCloseRecord(
                dailyCloseId,
                businessDate,
                scopeType,
                scopeId,
                "pending_confirm",
                null,
                now,
                null,
                null,
                List.of()
        ));
        // R5 T7：七源汇总写入 finance_daily_close_summaries（口径见 r5-aggregation-metrics-draft §1.2，待财务复核）。
        DailyCloseWindow w = dailyCloseWindow(businessDate, scopeType, scopeId);
        summarizeDailyClose(dailyCloseId, businessDate, now, scopeType, scopeId,
                w.dayFrom(), w.dayTo(), w.barFrom(), w.barTo(), w.barWindows());
        // 第十八批 Y 段第 180 条 180-R1（BSM:1729「三方对账按日进行」；BSM:1682「按营业日生成日结批次。」；ENUM:188「按日结」）：
        // 随日结生成该营业日该范围的财务对账批次，一营业日一范围一批（同日同范围日结已唯一，见上方 DAILY_CLOSE_EXISTS）。
        String batchToken = stableToken("reconciliation_batch", dailyCloseId);
        repository.saveReconciliationBatch(new ReconciliationBatchRecord("recon_batch_" + batchToken, "RB-" + batchToken,
                scopeType, scopeId, businessDate, "open", now));
        return saved;
    }

    /** 日结窗口：非酒吧来源用日结所属综合体的窗口 [dayFrom, dayTo)，酒吧来源逐家用 barWindows（其余酒吧出厂窗 [barFrom, barTo)）。 */
    private record DailyCloseWindow(Instant dayFrom, Instant dayTo, Instant barFrom, Instant barTo, Map<String, Instant[]> barWindows) {
    }

    /** 第十八批第 1 条（ENUM:187 按每个项目、每家酒吧可配）：非酒吧来源用日结所属综合体的窗口，酒吧来源逐家用各自窗口。 */
    private DailyCloseWindow dailyCloseWindow(LocalDate businessDate, String scopeType, String scopeId) {
        String dayProject = dailyCloseProject(scopeType, scopeId);
        return new DailyCloseWindow(businessDayResolver.start(dayProject, null, businessDate),
                businessDayResolver.end(dayProject, null, businessDate),
                businessDayResolver.start(null, null, businessDate), businessDayResolver.end(null, null, businessDate),
                businessDayResolver.barWindows(businessDate));
    }

    /**
     * 第十八批 R 段 143-R1：日结确认与锁定共用的闸，两处都拦（ENUM:190「所属数据未标记为最终之前，日结不得确认、不得锁定」；
     * ENUM:221「异常单据未处置完毕，所属日结不得确认锁定」）。现挂票务核销异常、酒吧账单异常、未结清酒吧账单三道，158-R1 未关闭的高价值对账差异一道；
     * 142-R2「营业日班次未交接完成不得日结」与 143-R2 五类最终标记也挂在这里——按 dailyClose 的营业日（businessDate）、
     * 范围（scopeType/scopeId）与本方法算出的窗口 w 取数。返回该窗口，确认时用它重算七源汇总。
     */
    private DailyCloseWindow requireDailyCloseGates(DailyCloseRecord dailyClose) {
        String scopeType = dailyClose.scopeType();
        String scopeId = dailyClose.scopeId();
        DailyCloseWindow w = dailyCloseWindow(dailyClose.businessDate(), scopeType, scopeId);
        Instant dayFrom = w.dayFrom();
        Instant dayTo = w.dayTo();
        Instant barFrom = w.barFrom();
        Instant barTo = w.barTo();
        Map<String, Instant[]> barWindows = w.barWindows();
        // TK-14（ENUM「异常状态的统一出口」：异常单据未处置完毕，所属日结不得确认锁定）：票务核销异常待主管处置时拒锁。
        if (repository.openTicketVerificationAnomalyExists(dayFrom, dayTo, scopeType, scopeId)) {
            throw ApiException.conflict("DAY_CLOSE_ANOMALY_PENDING",
                    "该营业日有待主管处置的票务核销异常，处置完毕后才能确认日结锁定");
        }
        // 第十六批第 16 条：同一条 ENUM 规则接酒吧账单异常（开单或收款落在该营业日、仍待主管处置）。
        if (repository.openBarBillAnomalyExists(barFrom, barTo, scopeType, scopeId, barWindows)) {
            throw ApiException.conflict("DAY_CLOSE_ANOMALY_PENDING",
                    "该营业日有待主管处置的酒吧账单异常或已入场未开台的邀请复核，处置完毕后才能确认日结锁定");
        }
        // 第十八批 Q 段第 144 条（BSM:1106「未结清订单阻止交班和日结」；PGM:931「未结清时阻止交班和日结」）：开单落在该营业日、仍未结清的
        // 酒吧账单拒锁；与关台闸同口径——结清、被合单、主管「作废并冲正」之外都算未结清。
        List<String> unsettledBills = repository.unsettledBarBillNos(barFrom, barTo, scopeType, scopeId, barWindows);
        if (!unsettledBills.isEmpty()) {
            throw ApiException.conflict("DAY_CLOSE_UNSETTLED_BILL",
                    "该营业日有未结清的酒吧账单，结清后才能日结：账单号 " + String.join("、", unsettledBills));
        }
        // 第十八批 S 段第 158 条 158-R1（ENUM:191「差异未关闭期间，高价值差异所涉营业日的日结不得确认锁定」）：未关闭的高价值对账差异拒确认、拒锁定。
        if (highValueDifferenceOpen(dailyClose)) {
            throw ApiException.conflict("DAY_CLOSE_DIFFERENCE_PENDING",
                    "该营业日有未关闭的高价值对账差异，差异关闭后才能确认、锁定日结");
        }
        // 第十八批 R 段第 142 条 142-R2（ENUM:190「日结的确认与锁定：由当班收银员完成现金清点与盘收银，接班人与其对接完成交接，并由财务跟班跟进交接完成」；
        // BSM:1081「当班收银员与接班人双方确认签字……财务跟班见证后归档」）：开班落在该营业日、财务尚未见证归档的收银班次存在时拒确认、拒锁定。
        if (repository.unfinishedBarShiftExists(barFrom, barTo, scopeType, scopeId, barWindows)) {
            throw ApiException.conflict("DAY_CLOSE_SHIFT_PENDING",
                    "该营业日有收银班次未完成交接（未班结、未平账、未签字或财务未见证）");
        }
        // 第十八批 R 段 143-R2（ENUM:190「所属数据未标记为最终之前，日结不得确认、不得锁定。」）：五类数据须逐类标记为最终，原文列出缺的类别。
        List<String> notFinal = FINAL_MARK_CATEGORIES.entrySet().stream()
                .filter(e -> !dailyClose.finalMarkCategories().contains(e.getKey())).map(Map.Entry::getValue).toList();
        if (!notFinal.isEmpty()) {
            throw ApiException.conflict("DAY_CLOSE_NOT_FINAL",
                    "以下数据尚未标记为最终，日结不得确认、不得锁定：" + String.join("、", notFinal));
        }
        return w;
    }

    /**
     * 第十八批 R 段第 143 条 143-R6（ENUM:190「待生成、待确认、有差异、已确认、已锁定、已归档」；ENUM:115「有差异待复核」；
     * BSM:1081「出现任何金额的差额一律进复核、定位责任，不设容差」）：库内待确认的日结，本营业日本范围还有有差异待复核的收银班次
     * （窗口与范围同 {@link #requireDailyCloseGates} 的班次交接闸）时返回 has_difference，只改返回值、不入库；平账后回到待确认。
     * 第十八批 S 段第 158 条 158-R1（ENUM:191「差异未关闭期间，高价值差异所涉营业日的日结不得确认锁定」）：本营业日本范围有未关闭的高价值对账差异
     * （口径同 {@link #requireDailyCloseGates} 的对账差异闸）时同样返回 has_difference，差异关闭后回到待确认。
     * 有差异的日结确认必被班次交接闸（DAY_CLOSE_SHIFT_PENDING）或对账差异闸（DAY_CLOSE_DIFFERENCE_PENDING）拦，五类标记照常。
     */
    private DailyCloseRecord withShiftDifference(DailyCloseRecord d) {
        if (!"pending_confirm".equals(d.status())) {
            return d;
        }
        DailyCloseWindow w = dailyCloseWindow(d.businessDate(), d.scopeType(), d.scopeId());
        return repository.unbalancedBarShiftExists(w.barFrom(), w.barTo(), d.scopeType(), d.scopeId(), w.barWindows())
                || highValueDifferenceOpen(d)
                ? new DailyCloseRecord(d.id(), d.businessDate(), d.scopeType(), d.scopeId(), "has_difference",
                        d.lockedAt(), d.createdAt(), d.confirmedAt(), d.archivedAt(), d.finalMarkCategories())
                : d;
    }

    /** 第十八批 S 段第 158 条 158-R1：该日结的营业日、范围有未关闭的高价值对账差异（口径见 {@link FinanceRepository#openHighValueReconciliationDifferenceExists}）。 */
    private boolean highValueDifferenceOpen(DailyCloseRecord d) {
        return repository.openHighValueReconciliationDifferenceExists(d.businessDate(), d.scopeType(), d.scopeId(), highValueThreshold());
    }

    /** 对账差异高低价值判定用「高价值判定」条的同一金额阈值（ENUM:191），未配置为 null。 */
    private Long highValueThreshold() {
        return highValueThresholds == null ? null : highValueThresholds.findHighValueThresholdCent();
    }

    /**
     * 七源汇总聚合（official_ticket / channel_ticket / bar / amusement / supply_cost / thirdparty_reflow / bar_deposit），
     * 每源一行写入 finance_daily_close_summaries。聚合公式按聚合草案保守取值，口径未定处见草案 §四"待财务复核"。
     */
    private void summarizeDailyClose(String dailyCloseId, LocalDate businessDate, Instant now,
                                    String scopeType, String scopeId, Instant from, Instant to,
                                    Instant barFrom, Instant barTo, Map<String, Instant[]> barWindows) {
        // 时间戳类源表统一用 [from, to) 分桶（日结所属综合体的营业日窗）；official_ticket 主金额以 visit_date 为营业日；
        // 酒吧源与订台定金源逐家按各自营业日窗（barWindows 之外的酒吧按出厂窗 [barFrom, barTo)）。
        for (String source : DAILY_CLOSE_SOURCES) {
            FinanceRepository.DailyCloseSourceTotals totals = switch (source) {
                case "official_ticket" -> repository.aggregateOfficialTicket(businessDate, from, to, scopeType, scopeId);
                case "channel_ticket" -> repository.aggregateChannelTicket(businessDate, from, to, scopeType, scopeId);
                case "bar" -> repository.aggregateBar(businessDate, barFrom, barTo, scopeType, scopeId, barWindows);
                case "amusement" -> repository.aggregateAmusement(businessDate, from, to, scopeType, scopeId);
                case "supply_cost" -> repository.aggregateSupplyCost(businessDate, from, to, scopeType, scopeId);
                case "thirdparty_reflow" -> repository.aggregateThirdpartyReflow(businessDate, from, to, scopeType, scopeId);
                case "bar_deposit" -> repository.aggregateBarDeposit(businessDate, barFrom, barTo, scopeType, scopeId, barWindows);
                // 第十八批 Y 段第 182 条 182-R1（ENUM:191「低价值差异单独列示带账进入下期」）：营业日不晚于本日、本范围仍未关闭的低价值对账差异。
                case "low_value_difference" -> repository.lowValueOpenDifferenceTotals(businessDate, scopeType, scopeId, highValueThreshold());
                default -> FinanceRepository.DailyCloseSourceTotals.empty();
            };
            repository.saveDailyCloseSummary(new DailyCloseSummaryRecord(
                    "fdcs_" + stableToken("daily_close_summary", dailyCloseId + ":" + source),
                    dailyCloseId,
                    source,
                    totals.amountCent(),
                    totals.refundCent(),
                    totals.orderCount(),
                    now
            ));
        }
        auditEventService.recordSuccess(
                "finance.daily_close_summarized",
                "finance.daily_close.manage",
                "finance_daily_close_summary",
                dailyCloseId,
                null,
                null,
                Map.of("source_count", DAILY_CLOSE_SOURCES.size()));
    }

    private PaymentIntentRecord createIntent(PaymentIntentRequest request) {
        PaymentIntentRequest actual = requireRequest(request);
        // 跨模块闭环②a：支付意图创建=支付高风险动作，接入 MDM 门控。
        // 现场/工作机发起时请求携带 deviceId → 触发硬门控；后台/服务端无设备上下文 → 留空安全跳过。
        requireManagedDeviceForFinanceAction(actual.deviceId(), "finance.payment");
        Instant now = Instant.now();
        String businessOrderType = requireText(actual.businessOrderType(), "business_order_type");
        String businessOrderId = requireText(actual.businessOrderId(), "business_order_id");
        long amountCent = requirePositive(actual.amountCent(), "amount_cent");
        String currency = trimToDefault(actual.currency(), CURRENCY_CNY);
        String channel = PaymentChannelPolicy.requirePaymentIntentChannel(actual.channel());

        // 支付渠道开关（payment.gateway.enabled，后台可配，默认关）。
        //   关 → 不调外部渠道，支付意图标 reserved（占位，由 markPaymentIntentSucceeded 内部确认，不阻塞）。
        //   开 → 路由到 PaymentGatewayPort（当前无真实厂商=占位 NOT_CONFIGURED，留接缝，不崩）。
        // AUD-013：网关请求携带收款商户与定格资金模式（无则为 null=平台收款），真实适配器据此路由收款主体。
        // ROOT-03-R18：付款端取门禁派生的可信终端（客人会话锁定的登录端），只认 app、miniapp，供适配器签发对应端的拉起参数。
        String terminal = com.complex.platform.gate.TerminalIdentityHolder.trustedTerminalType(null);
        com.complex.platform.finance.gateway.PaymentGatewayResult gw = paymentGateway.initiatePayment(
                new com.complex.platform.finance.gateway.PaymentGatewayRequest(
                        businessOrderType, businessOrderId, amountCent, currency, channel, null,
                        trimToNull(actual.payeeMerchantId()), trimToNull(actual.fundMode()),
                        "app".equals(terminal) || "miniapp".equals(terminal) ? terminal : null,
                        // 比 CustomerOnlinePaymentSettlementJob 的 24 小时查单范围早 1 小时失效，最后一刻付成的也查得到。
                        now.plus(java.time.Duration.ofHours(23))));

        return repository.savePaymentIntent(new PaymentIntentRecord(
                "pay_intent_" + slug(actual.idempotencyKey()),
                businessOrderType,
                businessOrderId,
                amountCent,
                currency,
                channel,
                "created",
                gw.gatewayProvider(),
                gw.gatewayRef(),
                gw.status().name(),
                now,
                now,
                gw.requiresInternalFallback() ? null : gw.paymentUrl(),
                gw.requiresInternalFallback() ? null : gw.clientLaunch()
        ));
    }

    private OfflinePaymentConfirmationRecord confirmOffline(
            String pathPaymentId,
            OfflinePaymentConfirmRequest request
    ) {
        OfflinePaymentConfirmRequest actual = requireRequest(request);
        String bodyPaymentId = requireText(actual.paymentId(), "payment_id");
        if (!pathPaymentId.equals(bodyPaymentId)) {
            throw ApiException.badRequest("VALIDATION_FAILED", "请求体中的支付编号必须与路径一致");
        }
        // 2d-2 修复（用户裁定：必须关联内部支付意图）：确认线下收款必须对应一个真实支付意图，
        // 且金额一致——堵"凭空对任意 paymentId 字符串伪造已确认线下收款（任意金额）"。
        // 归属为平台财务口径（payment_intents 无 merchant 列），靠 finance.payment.register 权限治理不授商户角色。
        PaymentIntentRecord intent = repository.findPaymentIntentById(bodyPaymentId)
                .orElseThrow(() -> ApiException.notFound("PAYMENT_INTENT_NOT_FOUND", "支付意向不存在或已被删除"));
        // PGM:528，储值支付意图的线下确认也会立即入账。只限制新确认，不影响其他收款及幂等重放。
        if (intent.businessOrderType() != null && intent.businessOrderType().startsWith("stored_value_topup")) {
            counterTopups.requireCounterOperator();
        }
        long confirmedAmount = requirePositive(actual.amountCent(), "amount_cent");
        if (confirmedAmount != intent.amountCent()) {
            throw ApiException.badRequest("VALIDATION_FAILED", "确认金额必须等于支付意向金额");
        }
        Instant now = Instant.now();
        String paymentMethod = PaymentChannelPolicy.requireReceiptChannel(actual.paymentMethod(), "payment_method");
        OfflinePaymentConfirmationRecord confirmation = repository.saveOfflinePaymentConfirmation(
                new OfflinePaymentConfirmationRecord(
                        "offline_confirm_" + slug(actual.idempotencyKey()),
                        pathPaymentId,
                        confirmedAmount,
                        paymentMethod,
                        actual.confirmedAt() == null ? now : actual.confirmedAt(),
                        actual.evidenceAttachmentIds() == null ? List.of() : List.copyOf(actual.evidenceAttachmentIds()),
                        "confirmed",
                        now
                ));
        // F1 财务统一台账：线下确认收款若显式关联应收应付台账项，则同事务回写 ar_ap（登记 payment + paid/unpaid/status），
        // 闭合"线下确认与回款台账平行、ar_ap 永不回写"的资金缺口。回写口径与 registerArApPayment 完全一致（共用 settleArApItem）。
        String arApItemId = trimToNull(actual.arApItemId());
        if (arApItemId != null) {
            settleArApItem(arApItemId, confirmedAmount, paymentMethod,
                    actual.confirmedAt(), null, actual.idempotencyKey(), "finance.payment.register");
        }
        // AUD-014：柜台确认收款=该笔支付成功——同事务内把支付意图 created→succeeded（CAS，已成功幂等跳过），
        // 否则储值充值等依赖意图状态的入账链永远停留 created/409（生产无其他成功触发器）。
        if ("created".equals(intent.status())) {
            markPaymentIntentSucceeded(bodyPaymentId);
        }
        return confirmation;
    }

    /**
     * 跨模块闭环②a：finance 高风险动作（支付意图/退款/高价值兑付）MDM 门控接入点。
     *
     * <p><b>门控语义（device 存在则强制、为空则安全跳过）</b>：相关请求 DTO
     * （{@link RefundRequest}/{@link PaymentIntentRequest}/{@link ArApPaymentRequest}）已携带可空
     * 操作设备标识 {@code deviceId}。按"device_id 存在则门控、不存在则安全跳过"接入（不伪造假值）：
     * <ul>
     *   <li><b>前台现场场景</b>（工作机/现场设备发起退款/收款）请求携带真实 deviceId →
     *       <b>真实启用</b>硬门控：MdmService 开关开 + 设备未纳管/blocked/lost → 硬拒绝；</li>
     *   <li><b>后台台账类场景</b>（服务端/后台财务操作）无设备上下文，deviceId 为 null/空 →
     *       跳过门控，不阻断财务主链（这些操作本就无现场设备，跳过是正确语义而非占位）。</li>
     * </ul>
     * mdmService 为 null（旧兼容构造/未接门控路径）时整体跳过。
     */
    private void requireManagedDeviceForFinanceAction(String deviceId, String actionType) {
        if (mdmService == null) {
            return;
        }
        String id = trimToNull(deviceId);
        if (id == null) {
            // 后台台账类操作无现场设备上下文，安全跳过（不伪造假值）。
            return;
        }
        mdmService.requireManagedForHighRiskAction(id, actionType);
    }

    /**
     * 分级授权闸（适用所有退款）：把退款额按 {@link RefundAuthorizationService#classify} 判档——额度内/规则既定放行，
     * 超额（REVIEW_REQUIRED）因单步退款无独立复核状态机而直接拒（REFUND_REVIEW_REQUIRED），须由额度内的授权人办理。
     *
     * <p>AUD-007 fail-closed：不再受功能标志控制、不再对平台管理员隐式旁路——闸常在；引擎缺失
     * （仅旧兼容/单测构造，生产恒注入）时拒绝而非放行。如需给管理员更高额度，走同一 (subject, domain, project) 显式额度配置 + 审计。
     * <p>AUD-008：projectId 为权威综合体归属，由调用方从原支付/单据的项目归属传入，不信任请求体。
     */
    private void requireRefundTierAuthorized(String domain, long amountCent, String projectId) {
        // AUD-007 fail-closed：不再受功能标志控制、不再对平台管理员隐式旁路——闸常在；引擎缺失
        //   （仅旧兼容/单测构造，生产恒注入）时拒绝而非放行。管理员更高额度走同一显式额度配置 + 审计。
        if (refundAuthorizationService == null) {
            throw ApiException.forbidden("REFUND_AUTHORIZATION_UNAVAILABLE",
                    "退款分级授权引擎不可用，超限退款不能自助处理");
        }
        var actor = authorizationService.currentActor();
        // AUD-008：projectId 由调用方从原支付/单据的权威综合体归属传入，不信任请求体。
        if (refundAuthorizationService.classify(domain, amountCent, actor.id(), null, projectId)
                == RefundAuthorizationService.RefundTier.REVIEW_REQUIRED) {
            throw ApiException.forbidden("REFUND_REVIEW_REQUIRED",
                    "退款金额超过自助授权限额，须由有权限的审批人处理");
        }
    }

    /**
     * permission 为 null 仅限第十八批 Z 段 186-R2 锁定后退款补录经上级批准（第十八批 AL 段 245-R1 起审批人由统一审批按组织层级定，见 lockedBackfillDecided），
     * 只跳过本处范围闸与日结锁定拦截（同 settleArApItem），以及现场渠道设备闸（控制席判定：设备闸管「钱当面退出去」那一步，
     * 补录批准只建退款待办；现金、刷卡的待办登记执行与核实时仍由 requireRefundExecutionAuthority 照判），其余各闸照判。
     */
    private FinanceRefundRecord refund(RefundRequest request, String permission) {
        RefundRequest actual = requireRequest(request);
        String targetId = requireText(actual.targetId(), "target_id");
        long refundAmountCent = requirePositive(actual.refundAmountCent(), "refund_amount_cent");
        // P3：现场渠道(cash/pos)退款由服务端强制要求设备上下文，缺 deviceId 直接拒（不靠请求体可空绕过设备门控）。
        // 186-R2 补录批准（permission 为 null）只建待办，不在后台审批时判，见方法注释。
        if (permission != null) requireDeviceContextForOnsiteChannel(actual.refundChannel(), actual.deviceId());
        // 跨模块闭环②a：退款=高价值兑付高风险动作，接入 MDM 门控。
        // 现场/工作机退款时请求携带 deviceId → 触发硬门控；后台台账类退款无设备上下文 → 留空安全跳过。
        requireManagedDeviceForFinanceAction(actual.deviceId(), "finance.refund");

        // P1 fix: validate target payment exists.
        // P1 修复（TOCTOU）：对 target payment 行加 FOR UPDATE 行锁后再做累计校验，使并发退款串行化，
        // 避免多笔退款各读旧的 sumRefundedAmount 合计后均通过校验、最终退款合计超过 payment 金额。
        ArApPaymentRecord payment = repository.findArApPaymentById(targetId)
                .orElseThrow(() -> ApiException.notFound("PAYMENT_NOT_FOUND", "支付记录不存在：" + targetId));
        // 同一台账先锁主单再锁收款，后收先退与并发收款使用同一锁顺序。
        ArApItemRecord item = repository.findArApItemByIdForUpdate(payment.arApItemId())
                .orElseThrow(() -> ApiException.notFound("AR_AP_ITEM_NOT_FOUND", "应收应付款项不存在或已被删除"));
        payment = repository.findArApPaymentByIdForUpdate(targetId)
                .orElseThrow(() -> ApiException.notFound("PAYMENT_NOT_FOUND", "支付记录不存在：" + targetId));
        rejectPayrollMutation(item);
        // FS-021-R6（BSM L1673「所有数据默认按项目隔离」；PGM L664 付款执行由财务中心负责）：按项目范围与商户交集办理，
        //   项目财务没有商户编号也能办本项目的退款；他项目拒绝，商户账号仍只限本商户。
        if (permission != null) {
            requireArApScope(item, permission);
            // R5 T7 硬拦截：已锁定台账禁止直接退款（影响金额），必须走补录审批（186-R2 退款补录）。
            requireNotLocked(item.id());
        }

        // P1 fix: prevent refunding more than the original payment (cumulative check)
        long alreadyRefunded = repository.sumRefundedAmountByTargetId(targetId);
        if (alreadyRefunded < 0 || alreadyRefunded > payment.amountCent()
                || refundAmountCent > payment.amountCent() - alreadyRefunded) {
            throw ApiException.badRequest("VALIDATION_FAILED",
                    "退款金额超过可退余额（支付金额：" + payment.amountCent() + "，已退及待退：" + alreadyRefunded + "）");
        }

        // Stage B 分级授权（功能标志默认关）：超额度财务退款须复核。财务退款为单步台账动作、无独立审批环节，
        // 故超额（REVIEW_REQUIRED）直接拒（REFUND_REVIEW_REQUIRED），由额度内的授权人办理。
        // AUD-008 权威综合体：projectId 取自原支付对应 AR/AP 单据的归属（item.projectId()），而非请求体/页面筛选器。
        requireRefundTierAuthorized("finance", refundAmountCent, item.projectId());

        if (!"receivable".equals(item.direction())) {
            throw ApiException.badRequest("REFUND_REQUIRES_RECEIVABLE", "仅已实际收到的款项可在本入口向原付款人退款");
        }
        String channel = requireText(payment.paymentMethod(), "原收款渠道");
        String requestedChannel = trimToNull(actual.refundChannel());
        if (requestedChannel != null && !channel.equals(requestedChannel)) {
            throw ApiException.conflict("REFUND_CHANNEL_MISMATCH", "退款必须沿原收款渠道办理");
        }
        String direction = optionalEnum(actual.refundDirection(), REFUND_DIRECTIONS, "refund_direction");
        if (direction == null) direction = DEFAULT_REFUND_DIRECTION;
        if (!"original".equals(direction) && !("cash".equals(direction) && "cash".equals(channel))) {
            throw ApiException.conflict("REFUND_ORIGINAL_PATH_REQUIRED", "本入口不得改用非原收款路径退款");
        }
        if (permission != null) requireDeviceContextForOnsiteChannel(channel, actual.deviceId());
        // 混合收款后收先退；未结退款也占额，不能改编号重复申请。
        for (ArApPaymentRecord later : repository.listArApPayments(item.id())) {
            if (later.id().equals(payment.id())) break;
            if (repository.sumSucceededRefundAmountByTargetId(later.id()) < later.amountCent()) {
                throw ApiException.conflict("REFUND_LATEST_PAYMENT_FIRST", "须先退完该单后收的款项");
            }
        }
        Instant now = Instant.now();
        FinanceRefundRecord saved = repository.saveRefund(new FinanceRefundRecord(
                "refund_" + stableToken("finance_refund", actual.idempotencyKey()), targetId, refundAmountCent,
                requireText(actual.reason(), "reason"), channel, direction, "requested", now,
                "ar_ap_payment", item.merchantId(), item.projectId(), authorizationService.currentActor().id(),
                trimToNull(payment.bankFlowRef()), null, null, now, null));
        repository.appendRefundAttempt(new FinanceRefundAttemptRecord(
                "refund_attempt_" + UUID.randomUUID().toString().replace("-", ""), saved.id(), "submit", "requested",
                null, null, saved.reason(), saved.originalPaymentRef(), saved.requestedBy(), null,
                actual.evidenceAttachmentIds(), now));
        return saved;
    }

    public PageResponse<FinanceRefundRecord> listFinanceRefunds() {
        authorizationService.requirePermission("finance.ar_ap.view");
        // FS-021-R6：可触及项目与商户交集在 SQL 内过滤（与应收应付列表同口径）。
        return readPage("finance_refund.listed", "finance_refund.list_failed", "finance.ar_ap.view", "finance_refund", () -> {
            var actor = authorizationService.currentActor();
            var reach = authorizationService.projectReach(actor, "finance.ar_ap.view");
            String merchant = reach.platformAdmin() ? null : trimToNull(actor.merchantId());
            return repository.listRefundsForProjects(merchant, readProjects(reach, merchant));
        });
    }

    public FinanceRefundDetailRecord getFinanceRefund(String refundId) {
        authorizationService.requirePermission("finance.ar_ap.view");
        return operations.readSingle(AuditedOperation.of("finance_refund.viewed", "finance_refund.view_failed",
                "finance.ar_ap.view", "finance_refund"), () -> {
            FinanceRefundRecord refund = scopedRefund(refundId, false);
            return new FinanceRefundDetailRecord(refund, repository.listRefundAttempts(refund.id()));
        }, value -> ((FinanceRefundDetailRecord) value).refund().id());
    }

    public PageResponse<ArApPaymentRecord> listArApPayments(String itemId) {
        authorizationService.requirePermission("finance.ar_ap.view");
        return readPage("ar_ap_payment.listed", "ar_ap_payment.list_failed", "finance.ar_ap.view", "ar_ap_payment", () -> {
            ArApItemRecord item = repository.findArApItemById(itemId)
                    .orElseThrow(() -> ApiException.notFound("AR_AP_ITEM_NOT_FOUND", "应收应付款项不存在"));
            requireArApScope(item, "finance.ar_ap.view");
            return repository.listArApPayments(item.id());
        });
    }

    @com.complex.platform.gate.GuardedAction(capability = "finance.refund.create", admissionAction = "finance.refund", objectType = "finance_refund")
    public FinanceRefundRecord retryFinanceRefund(String refundId, RefundOperationRequest request) {
        authorizationService.requirePermission("finance.refund.create");
        RefundOperationRequest actual = requireRequest(request);
        FinanceRefundRecord prepared = executeWrite("retryFinanceRefund:" + refundId, actual.idempotencyKey(),
                actual, FinanceRefundRecord.class, "finance_refund.retried", "finance_refund.retry_failed",
                "finance.refund.create", "finance_refund", () -> {
                    FinanceRefundRecord refund = scopedRefund(refundId, true, "finance.refund.create");
                    requireRefundOpenForExecution(refund);
                    requireRefundExecutionAuthority(refund, actual.deviceId());
                    // 第十八批 AM 段第 241 条 241-R5（第十八批裁决 55「所有应付都先走付款确认……退款……」）：重试派发前须有已通过的付款确认。
                    requirePaymentConfirmed("finance_refund", refund.id());
                    if (!canDispatchRefund(refund)) {
                        throw ApiException.conflict("REFUND_ROUTE_UNAVAILABLE", "尚无可自动执行的原收款路线，请核实原路退款待办");
                    }
                    if (repository.findReadyRefundAttempt(refund.id()).isEmpty()) {
                        repository.appendRefundAttempt(new FinanceRefundAttemptRecord(
                                "refund_attempt_" + UUID.randomUUID().toString().replace("-", ""),
                                refund.id(), "retry", "requested", null, null, actual.operatorNote(),
                                refund.originalPaymentRef(), authorizationService.currentActor().id(), null,
                                actual.evidenceAttachmentIds(), Instant.now()));
                    }
                    return saveRefundState(refundState(refund, "requested", null, null));
                });
        return dispatchPreparedRefund(prepared);
    }

    /**
     * 第十八批 AM 段第 241 条 241-R5（BSM:1803「付款确认按全平台统一的审批模型执行——发起时指定这条主线的最终审批人……」；第十八批裁决 55「退款……
     * 要设流程」、65（财务退款待办按来源各一个支付类型 finance_refund_＋来源）、68「退款……按单发起」）：财务退款待办发起付款确认，金额取退款金额，
     * 收款方取原付款方（原收款退款为原应收的付款方，其余为原付款记录）。范围闸放在幂等之前，照 requireDealerRefundBeforeReplay 记失败：按
     * finance.refund.create 的项目与商户范围取退款单；经销退款另核来源、业务订单与原收款两个项目的办理权限（不带执行人、核实人的职责分离）。
     */
    @com.complex.platform.gate.GuardedAction(capability = "finance.refund.create")
    @Transactional
    public PaymentConfirmationService.Confirmation requestRefundPaymentConfirmation(String refundId,
            com.complex.platform.finance.dto.PaymentConfirmationRequest request) {
        authorizationService.requirePermission("finance.refund.create");
        String key = request == null ? null : request.idempotencyKey();
        try {
            requireDealerRefundSource(scopedRefund(refundId, false, "finance.refund.create"), false, false);
        } catch (RuntimeException error) {
            auditEventService.recordFailure("finance.payment_confirmation.request_failed", "finance.refund.create", "finance_refund", refundId,
                    null, key, error instanceof ApiException api ? api.code() : "INTERNAL_ERROR");
            throw error;
        }
        return executeWrite("createFinanceRefundPaymentConfirmation:" + refundId, key, request,
                PaymentConfirmationService.Confirmation.class, "finance.payment_confirmation.requested",
                "finance.payment_confirmation.request_failed", "finance.refund.create", "payment_confirmation", () -> {
                    var actual = requireRequest(request);
                    FinanceRefundRecord refund = scopedRefund(refundId, true, "finance.refund.create");
                    String type = "finance_refund_" + refund.sourceType();
                    String payer = "ar_ap_payment".equals(refund.sourceType())
                            ? repository.findArApPaymentById(refund.targetId()).flatMap(payment -> repository.findArApItemById(payment.arApItemId()))
                                    .map(ArApItemRecord::counterpartyId).orElse(refund.targetId())
                            : refund.targetId();
                    return paymentConfirmations.request(List.of(new PaymentConfirmationService.Target(type, "finance_refund", refund.id(),
                                    refund.refundAmountCent(), refund.projectId(), refund.merchantId(), payer, null,
                                    "退款单 " + refund.id() + "（" + PaymentConfirmationService.PAYMENT_TYPES.getOrDefault(type, type) + "，原路渠道 "
                                            + PaymentConfirmationService.channelLabel(refund.refundChannel()) + "）" + java.math.BigDecimal.valueOf(refund.refundAmountCent(), 2).toPlainString()
                                            + " 元，退款事由 " + refund.reason())),
                            actual.idempotencyKey(), actual.reason(), actual.finalApproverId(), actual.parallelLines());
                });
    }

    @com.complex.platform.gate.GuardedAction(capability = "finance.ar_ap.view")
    @Transactional
    public FinanceRefundRecord queryFinanceRefund(String refundId, RefundOperationRequest request) {
        authorizationService.requirePermission("finance.ar_ap.view");
        RefundOperationRequest actual = requireRequest(request);
        return executeWrite("queryFinanceRefund:" + refundId, actual.idempotencyKey(), actual,
                FinanceRefundRecord.class, "finance_refund.queried", "finance_refund.query_failed",
                "finance.ar_ap.view", "finance_refund", () -> {
                    FinanceRefundRecord refund = scopedRefund(refundId, true);
                    if ("success".equals(refund.status()) || "requested".equals(refund.status())) return refund;
                    FinanceRefundAttemptRecord submission = latestRefundExecution(refund.id());
                    if (submission == null || "execution".equals(submission.operation())) {
                        throw ApiException.conflict("REFUND_QUERY_UNAVAILABLE", "本退款须按已登记的执行凭证核实");
                    }
                    PaymentGatewayResult result;
                    try {
                        result = paymentGateway.queryRefund(refundGatewayRequest(refund, submission), refund.gatewayRef());
                    } catch (RuntimeException exception) {
                        result = null;
                    }
                    return applyRefundGatewayResult(refund, submission, result, true);
                });
    }

    @com.complex.platform.gate.GuardedAction(capability = "finance.refund.create", admissionAction = "finance.refund", objectType = "finance_refund")
    @Transactional
    public FinanceRefundRecord recordFinanceRefundExecution(String refundId, RefundExecutionRequest request) {
        authorizationService.requirePermission("finance.refund.create");
        RefundExecutionRequest actual = requireRequest(request);
        requireDealerRefundBeforeReplay(refundId, true, actual.idempotencyKey());
        return executeWrite("recordFinanceRefundExecution:" + refundId, actual.idempotencyKey(), actual,
                FinanceRefundRecord.class, "finance_refund.execution_recorded", "finance_refund.execution_failed",
                "finance.refund.create", "finance_refund", () -> {
                    requireNotMerchantCounterOnlyRefund(refundId);
                    FinanceRefundRecord refund = scopedRefund(refundId, true, "finance.refund.create");
                    requireRefundOpenForExecution(refund);
                    requireDealerRefundSource(refund, true, false);
                    requireRefundExecutionAuthority(refund, actual.deviceId());
                    requireRefundEvidence(refund, actual.evidenceAttachmentIds());
                    String reference = requireText(actual.paymentReference(), "原路执行流水号");
                    requireText(actual.operatorNote(), "执行说明");
                    // 第十八批 AM 段第 241 条 241-R5（第十八批裁决 55「所有应付都先走付款确认……退款……」）：登记原路执行（现金、刷卡现场退亦然）前
                    // 须有已通过的付款确认。
                    requirePaymentConfirmed("finance_refund", refund.id());
                    repository.findReadyRefundAttempt(refund.id()).ifPresent(attempt -> repository.claimRefundAttempt(attempt.id()));
                    String operator = authorizationService.currentActor().id();
                    repository.appendRefundAttempt(new FinanceRefundAttemptRecord(
                            "refund_attempt_" + UUID.randomUUID().toString().replace("-", ""), refund.id(),
                            "execution", "processing", null, null, actual.operatorNote(), reference, operator, null,
                            actual.evidenceAttachmentIds(), Instant.now()));
                    return saveRefundState(refundState(refund, "processing", null, null));
                });
    }

    @com.complex.platform.gate.GuardedAction(capability = "finance.refund.create", admissionAction = "finance.refund", objectType = "finance_refund")
    @Transactional
    public FinanceRefundRecord confirmFinanceRefundResult(String refundId, RefundResultConfirmRequest request) {
        authorizationService.requirePermission("finance.refund.create");
        authorizationService.requirePermission("finance.payment.register");
        RefundResultConfirmRequest actual = requireRequest(request);
        requireDealerRefundBeforeReplay(refundId, false, actual.idempotencyKey());
        return executeWrite("confirmFinanceRefundResult:" + refundId, actual.idempotencyKey(), actual,
                FinanceRefundRecord.class, "finance_refund.confirmed", "finance_refund.confirm_failed",
                "finance.payment.register", "finance_refund", () -> {
                    requireNotMerchantCounterOnlyRefund(refundId);
                    FinanceRefundRecord refund = scopedRefund(refundId, true, "finance.payment.register");
                    requireDealerRefundSource(refund, false, true);
                    if ("success".equals(refund.status())) return refund;
                    requireRefundExecutionAuthority(refund, actual.deviceId());
                    String status = requireEnum(actual.status(), Set.of("success", "failed"), "退款结果");
                    if (requirePositive(actual.amountCent(), "退款金额") != refund.refundAmountCent()) {
                        throw ApiException.conflict("REFUND_RESULT_AMOUNT_MISMATCH", "核实金额必须等于本退款金额");
                    }
                    FinanceRefundAttemptRecord execution = latestRefundExecution(refund.id());
                    if (execution == null || !"execution".equals(execution.operation())
                            || !"processing".equals(refund.status())
                            || !java.util.Objects.equals(execution.paymentOperatorId(), actual.paymentOperatorId())
                            || !java.util.Objects.equals(execution.paymentReference(), actual.paymentReference())) {
                        throw ApiException.conflict("REFUND_EXECUTION_MISMATCH", "须关联原执行人员本人登记的同笔退款凭证");
                    }
                    String verifier = authorizationService.currentActor().id();
                    if (verifier.equals(execution.paymentOperatorId())
                            || ("cash".equals(refund.refundChannel()) && verifier.equals(refund.requestedBy()))) {
                        throw ApiException.forbidden("REFUND_SELF_CONFIRM_FORBIDDEN", "退款经办人与结果复核人必须分离");
                    }
                    requireRefundEvidence(refund, actual.evidenceAttachmentIds());
                    requireText(actual.operatorNote(), "核实说明");
                    repository.appendRefundAttempt(new FinanceRefundAttemptRecord(
                            "refund_attempt_" + UUID.randomUUID().toString().replace("-", ""), refund.id(),
                            "confirm", status, "manual_verified", actual.paymentReference(), actual.operatorNote(),
                            actual.paymentReference(), execution.paymentOperatorId(), verifier,
                            actual.evidenceAttachmentIds(), Instant.now()));
                    return saveRefundState(refundState(refund, status, "manual_verified", actual.paymentReference()));
                });
    }

    /**
     * 复核 authz I2（BSM L833「商户卡仍由发卡商户直接收款和退款，生成待退事项不代表平台已经付款」）：账户关闭 / 注销为商户卡登记的
     * 待退本金事项（svclose_）只能由发卡商户柜台退卡结清（StoredValueService.counterRefund），财务登记执行与结果确认一律拒绝，
     * 防止财务结清后柜台再付一次。
     */
    private void requireNotMerchantCounterOnlyRefund(String refundId) {
        repository.findRefundById(refundId, false)
                .filter(refund -> "stored_value_account".equals(refund.sourceType()) && trimToNull(refund.merchantId()) != null)
                .filter(refund -> findStoredValuePayoutRefund("svclose_" + refund.targetId())
                        .map(pending -> pending.id().equals(refund.id())).orElse(false))
                .ifPresent(refund -> {
                    throw ApiException.conflict("STORED_VALUE_MERCHANT_COUNTER_ONLY",
                            "商户卡待退本金由发卡商户柜台退卡结清，不在财务退款中办理");
                });
    }

    private void requireRefundEvidence(FinanceRefundRecord refund, List<String> attachments) {
        if (attachments == null || attachments.isEmpty() || refundEvidenceValidator == null) {
            throw ApiException.badRequest("REFUND_EVIDENCE_REQUIRED", "须上传真实退款执行或核实凭证");
        }
        // 经销退款已按真实项目及原收款核权；附件仍须绑定本笔退款并核实真实文件。
        // FS-021-R6：项目/平台财务（无商户编号）不按商户过滤，商户账号仍限本商户的凭证。
        String merchantScope = "dealer_order_refund".equals(refund.sourceType())
                ? null : authorizationService.currentMerchantIdQuietly().orElse(null);
        refundEvidenceValidator.requireRefundEvidence(attachments, refund.id(), merchantScope);
    }

    private FinanceRefundRecord scopedRefund(String refundId, boolean lock) {
        return scopedRefund(refundId, lock, "finance.ar_ap.view");
    }

    private FinanceRefundRecord scopedRefund(String refundId, boolean lock, String permission) {
        if (lock && dealerRefunds != null) {
            FinanceRefundRecord snapshot = repository.findRefundById(requireText(refundId, "退款编号"), false)
                    .orElseThrow(() -> ApiException.notFound("REFUND_NOT_FOUND", "退款记录不存在"));
            if ("dealer_order_refund".equals(snapshot.sourceType())) {
                var returned = dealerRefunds.findReturnRefundSource(snapshot.targetId());
                if (returned.isPresent()) {
                    var source = returned.get();
                    if (!authorizationService.canReachProject(authorizationService.currentActor(), snapshot.projectId(), "finance.ar_ap.view")) {
                        throw ApiException.forbidden("CROSS_PROJECT_FORBIDDEN", "无权处理其他项目的经销退款");
                    }
                    if (source.projectId() == null || !source.projectId().equals(snapshot.projectId()) || refundDealers == null) {
                        throw ApiException.conflict("DEALER_REFUND_SOURCE_MISMATCH", "退货退款与原订单项目关联不一致");
                    }
                    var order = dealerRefunds.findOrder(source.orderId())
                            .orElseThrow(() -> ApiException.conflict("DEALER_REFUND_SOURCE_MISSING", "退货退款原订单缺失"));
                    // 与退货准备退款共用客户信用、原订单、退款的锁序。
                    refundDealers.lockDealerCredit(order.dealerId()).orElseThrow();
                    dealerRefunds.lockOrder(order.id()).orElseThrow();
                }
            }
        }
        FinanceRefundRecord refund = repository.findRefundById(requireText(refundId, "退款编号"), lock)
                .orElseThrow(() -> ApiException.notFound("REFUND_NOT_FOUND", "退款记录不存在"));
        if ("dealer_order_refund".equals(refund.sourceType())) {
            if (!authorizationService.canReachProject(authorizationService.currentActor(), refund.projectId(), "finance.ar_ap.view")) {
                throw ApiException.forbidden("CROSS_PROJECT_FORBIDDEN", "无权处理其他项目的经销退款");
            }
            com.complex.platform.access.AuditDataWindow.requireCovers(refund.createdAt()); // 372-R4：过完项目闸再判外审数据时段
            return refund;
        }
        // FS-021-R6：按该动作权限码的可触及项目办理；商户账号仍只限本商户。
        var actor = authorizationService.currentActor();
        var reach = authorizationService.projectReach(actor, permission);
        boolean merchantAccount = !reach.platformAdmin() && trimToNull(actor.merchantId()) != null;
        if (merchantAccount && !actor.merchantId().equals(refund.merchantId())) {
            throw ApiException.forbidden("CROSS_MERCHANT_FORBIDDEN", "无权操作其他商户的数据");
        }
        // 第十八批 CL 段 421-R3（第十八批裁决 79，BSM:833「平台各岗位（含最高权限）一律看不到商户级卡的卡号、持卡人、余额与充值、退款流水」）：
        // 商户级卡待退本金事项对不挂商户的账号按查无此单处理（详情、查询、重试、付款确认发起、执行登记、结果确认共用）。
        if (!merchantAccount && "stored_value_account".equals(refund.sourceType()) && trimToNull(refund.merchantId()) != null) {
            throw ApiException.notFound("REFUND_NOT_FOUND", "退款记录不存在");
        }
        // 第十八批 E 段 20-R3：商户账号查看退款详情（不取锁、finance.ar_ap.view）只按商户；取锁回写状态的查询结果与执行照旧只到本人项目
        boolean merchantRead = merchantAccount && !lock && "finance.ar_ap.view".equals(permission);
        if (!merchantRead && !reach.covers(refund.projectId())) {
            throw ApiException.forbidden("CROSS_PROJECT_FORBIDDEN", "无权处理其他项目或归属未明的退款");
        }
        com.complex.platform.access.AuditDataWindow.requireCovers(refund.createdAt()); // 372-R4：过完项目与商户闸再判外审数据时段
        return refund;
    }

    private void requireRefundOpenForExecution(FinanceRefundRecord refund) {
        if (!Set.of("requested", "failed").contains(refund.status())) {
            throw ApiException.conflict("REFUND_NOT_RETRYABLE", "退款结果未明或已经成功，不得再次执行");
        }
    }

    private void requireRefundExecutionAuthority(FinanceRefundRecord refund, String deviceId) {
        if (!"ar_ap_payment".equals(refund.sourceType()) && trimToNull(refund.projectId()) == null) {
            throw ApiException.conflict("REFUND_PROJECT_UNRESOLVED", "待退款尚未确认唯一项目归属，不得执行或核实出款");
        }
        requireDeviceContextForOnsiteChannel(refund.refundChannel(), deviceId);
        requireManagedDeviceForFinanceAction(deviceId, "finance.refund");
        if ("dealer_order_refund".equals(refund.sourceType())) {
            requireDealerRefundSource(refund, false, false);
        } else {
            requireRefundTierAuthorized("finance", refund.refundAmountCent(), refund.projectId());
        }
    }

    private void requireDealerRefundBeforeReplay(String refundId, boolean execution, String key) {
        var snapshot = repository.findRefundById(refundId, false).orElse(null);
        if (snapshot == null || !"dealer_order_refund".equals(snapshot.sourceType())) return;
        try {
            requireDealerRefundSource(scopedRefund(refundId, false), execution, !execution);
        } catch (RuntimeException error) {
            auditEventService.recordFailure(execution ? "finance_refund.execution_failed" : "finance_refund.confirm_failed",
                    execution ? "finance.refund.create" : "finance.payment.register", "finance_refund", refundId, null, key,
                    error instanceof ApiException api ? api.code() : "INTERNAL_ERROR");
            throw error;
        }
    }

    private void requireDealerRefundSource(FinanceRefundRecord refund, boolean execution, boolean confirmation) {
        if (!"dealer_order_refund".equals(refund.sourceType())) return;
        String sourcePermission = dealerRefundExecutionPermission(refund.targetId(), refund.projectId(), execution);
        var source = dealerRefunds.findRefundByFinanceId(refund.id())
                .orElseThrow(() -> ApiException.conflict("DEALER_REFUND_SOURCE_MISSING", "经销退款来源关联缺失"));
        var payment = dealerRefunds.findPayment(source.paymentId()).orElseThrow();
        String paymentProject = dealerRefunds.findOrderProjectId(payment.orderId())
                .orElseThrow(() -> ApiException.conflict("DEALER_REFUND_SOURCE_MISSING", "经销原收款项目缺失"));
        String[] permissions = confirmation
                ? new String[]{sourcePermission, "finance.refund.create", "finance.payment.register"}
                : new String[]{sourcePermission, "finance.refund.create"};
        for (String permission : permissions) authorizationService.requirePermission(permission);
        if (!authorizationService.canReachProject(authorizationService.currentActor(), refund.projectId(), permissions)
                || !authorizationService.canReachProject(authorizationService.currentActor(), paymentProject, permissions)) {
            throw ApiException.forbidden("CROSS_PROJECT_FORBIDDEN", "经销退款须同时具备业务订单和原收款项目的办理权限");
        }
        if (!refund.targetId().equals(source.id()) || !Set.of("approved", "processing", "failed", "refunded").contains(source.status())
                || source.reviewId() == null || !"verified".equals(payment.status()) || source.amountCent() != refund.refundAmountCent()
                || !java.util.Objects.equals(payment.referenceNo(), refund.originalPaymentRef())
                || !payment.method().equals(refund.refundChannel())) {
            throw ApiException.conflict("DEALER_REFUND_SOURCE_MISMATCH", "须核实经销退款原审批、原收款与原路信息");
        }
        if (execution && authorizationService.currentActor().id().equals(payment.verifiedBy())) {
            throw ApiException.forbidden("DEALER_SOD_SAME_PERSON", "退款执行人与原到账核验人必须分离");
        }
        if (confirmation) {
            var executed = latestRefundExecution(refund.id());
            if (executed != null && authorizationService.currentActor().id().equals(executed.paymentOperatorId())) {
                throw ApiException.forbidden("REFUND_SELF_CONFIRM_FORBIDDEN", "退款经办人与结果复核人必须分离");
            }
        }
    }

    private String dealerRefundExecutionPermission(String sourceId, String projectId, boolean execution) {
        if (dealerRefunds == null) {
            throw ApiException.conflict("DEALER_REFUND_SOURCE_MISSING", "经销退款来源不可核验");
        }
        var refund = dealerRefunds.findRefund(sourceId)
                .orElseThrow(() -> ApiException.conflict("DEALER_REFUND_SOURCE_MISSING", "经销退款来源缺失"));
        String businessProject = dealerRefunds.findOrderProjectId(refund.orderId())
                .orElseThrow(() -> ApiException.conflict("DEALER_REFUND_SOURCE_MISSING", "经销退款业务订单项目缺失"));
        var payment = dealerRefunds.findPayment(refund.paymentId()).orElseThrow();
        String paymentProject = dealerRefunds.findOrderProjectId(payment.orderId())
                .orElseThrow(() -> ApiException.conflict("DEALER_REFUND_SOURCE_MISSING", "经销原收款项目缺失"));
        var returned = dealerRefunds.findReturnRefundSource(sourceId);
        if (!businessProject.equals(projectId)
                || returned.isPresent() && !businessProject.equals(returned.get().projectId())) {
            throw ApiException.conflict("DEALER_REFUND_SOURCE_MISMATCH", "退款与所属业务订单项目关联不一致");
        }
        String permission = returned.isPresent() ? "dealer.return.refund.execute" : "dealer.order.refund.execute";
        authorizationService.requirePermission(permission);
        if (!authorizationService.canReachProject(authorizationService.currentActor(), businessProject, permission)
                || !authorizationService.canReachProject(authorizationService.currentActor(), paymentProject, permission)) {
            throw ApiException.forbidden("CROSS_PROJECT_FORBIDDEN", "经销退款须同时具备业务订单和原收款项目的办理权限");
        }
        if (execution && returned.isPresent() && authorizationService.currentActor().id().equals(returned.get().inspectedBy())) {
            throw ApiException.forbidden("DEALER_SOD_SAME_PERSON", "退货验收人与退款执行人必须分离");
        }
        return permission;
    }

    private boolean canDispatchRefund(FinanceRefundRecord refund) {
        return "ar_ap_payment".equals(refund.sourceType())
                && trimToNull(refund.originalPaymentRef()) != null
                && !ONSITE_REFUND_CHANNELS.contains(refund.refundChannel());
    }

    private FinanceRefundAttemptRecord latestRefundExecution(String refundId) {
        List<FinanceRefundAttemptRecord> attempts = repository.listRefundAttempts(refundId);
        for (int i = attempts.size() - 1; i >= 0; i--) {
            if (Set.of("submit", "retry", "execution").contains(attempts.get(i).operation())) return attempts.get(i);
        }
        return null;
    }

    private PaymentGatewayRequest refundGatewayRequest(FinanceRefundRecord refund, FinanceRefundAttemptRecord attempt) {
        return new PaymentGatewayRequest("finance_refund", attempt.id(), refund.refundAmountCent(),
                CURRENCY_CNY, refund.refundChannel(), refund.originalPaymentRef());
    }

    private FinanceRefundRecord dispatchPreparedRefund(FinanceRefundRecord prepared) {
        // 外层业务未提交时不调用渠道；已提交的原单可经 retry 继续同一个待派发尝试。
        // 第十八批 AM 段第 241 条 241-R5（第十八批裁决 55）：付款确认通过之前不派发网关——建单时一律不派，确认通过后经重试派发。
        if (!canDispatchRefund(prepared) || paymentConfirmations == null || !paymentConfirmations.hasApproved("finance_refund", prepared.id())
                || org.springframework.transaction.support.TransactionSynchronizationManager.isActualTransactionActive()) return prepared;
        FinanceRefundAttemptRecord claimed = refundTransaction(() -> {
            FinanceRefundRecord current = scopedRefund(prepared.id(), true);
            if (!"requested".equals(current.status())) return null;
            var ready = repository.findReadyRefundAttempt(current.id());
            if (ready.isEmpty() || !repository.claimRefundAttempt(ready.get().id())) return null;
            saveRefundState(refundState(current, "processing", null, null));
            return ready.get();
        });
        if (claimed == null) return repository.findRefundById(prepared.id(), false).orElse(prepared);
        PaymentGatewayResult result;
        try {
            result = paymentGateway.refund(refundGatewayRequest(prepared, claimed));
        } catch (RuntimeException exception) {
            result = null;
        }
        PaymentGatewayResult actualResult = result;
        return refundTransaction(() -> applyRefundGatewayResult(
                scopedRefund(prepared.id(), true), claimed, actualResult, false));
    }

    private FinanceRefundRecord applyRefundGatewayResult(FinanceRefundRecord refund,
            FinanceRefundAttemptRecord attempt, PaymentGatewayResult result, boolean query) {
        if ("success".equals(refund.status())) return refund;
        FinanceRefundAttemptRecord latest = latestRefundExecution(refund.id());
        if (latest == null || !latest.id().equals(attempt.id())) return refund;
        String status = "processing";
        String provider = refund.gatewayProvider();
        String reference = refund.gatewayRef();
        String message = "渠道结果未明，保持未结，不得重复出款";
        if (result != null) {
            message = result.message();
            if (result.requiresInternalFallback()) {
                status = query ? refund.status() : "requested";
                message = "渠道未配置或未启用，退款尚未兑付";
            } else {
                boolean bound = result.confirmedPayment() != null
                        && result.confirmedPayment().equals(refundGatewayRequest(refund, attempt))
                        && trimToNull(result.gatewayProvider()) != null
                        && trimToNull(result.gatewayRef()) != null
                        && (!query || ((refund.gatewayProvider() == null || java.util.Objects.equals(refund.gatewayProvider(), result.gatewayProvider()))
                                && (refund.gatewayRef() == null || java.util.Objects.equals(refund.gatewayRef(), result.gatewayRef()))));
                if (bound && result.status() == PaymentGatewayResult.Status.SUCCEEDED) status = "success";
                if (bound && result.status() == PaymentGatewayResult.Status.FAILED) status = "failed";
                if (bound) {
                    provider = result.gatewayProvider();
                    reference = result.gatewayRef();
                }
                if (!bound && result.status() != PaymentGatewayResult.Status.PENDING) {
                    message = "渠道返回与本次退款未完成一致性核实，保持未结";
                }
            }
        }
        repository.appendRefundAttempt(new FinanceRefundAttemptRecord(
                "refund_attempt_" + UUID.randomUUID().toString().replace("-", ""), refund.id(), "query",
                status, provider, reference, message, refund.originalPaymentRef(), attempt.paymentOperatorId(),
                null, List.of(), Instant.now()));
        return saveRefundState(refundState(refund, status, provider, reference));
    }

    FinanceRefundRecord saveRefundState(FinanceRefundRecord value) {
        FinanceRefundRecord saved = repository.saveRefund(value);
        if ("dealer_order_refund".equals(saved.sourceType())) {
            if (refundEvents == null) throw ApiException.conflict("DEALER_REFUND_SYNC_UNAVAILABLE", "经销退款结果同步不可用");
            refundEvents.publishEvent(new FinanceRefundStateChanged(saved));
        }
        // 第十四批 OBS-13-03（BSM L1062「只有实际退款成功才记为已退」）：订台定金原路待退核实成功 → 同一事务通知酒吧域回写已退还并发短信。
        if (refundEvents != null && "bar_deposit_rejection".equals(saved.sourceType()) && "success".equals(saved.status())) {
            refundEvents.publishEvent(new BarDepositRefunded(saved.targetId()));
        }
        return saved;
    }

    FinanceRefundRecord refundState(FinanceRefundRecord refund, String status, String provider, String reference) {
        Instant now = Instant.now();
        return new FinanceRefundRecord(refund.id(), refund.targetId(), refund.refundAmountCent(),
                refund.reason(), refund.refundChannel(), refund.refundDirection(), status, refund.createdAt(),
                refund.sourceType(), refund.merchantId(), refund.projectId(), refund.requestedBy(),
                refund.originalPaymentRef(), provider, reference, now, "success".equals(status) ? now : null);
    }

    // ── P1#13/#14 内部实现 ──────────────────────────────────────────────────────

    /**
     * FS-017（BSM L1072「由原门店承担的作废酒品价值按内部结算价计入该酒吧的经营损失」「补酒成本计入该酒吧的经营损失」
     * 「接收后因该娱乐平台公司保管造成的损失由该公司承担」）：补存/赔付经营损失记内部核算台账（范式同 postInventoryVariance damage 分支）。
     * counterparty=承担方（原门店商户 id 或娱乐平台公司主体 id）；merchantId=原门店承担时挂原门店账本，平台承担时不挂商户。
     */
    @Transactional
    public ArApItemRecord postSavedBottleRemedyLoss(String remedyId, String bearerId, String merchantId, long amountCent, String idempotencyKey) {
        return persistDerivedArApItem("internal_accounting", requireText(bearerId, "bearer_id"), "saved_bottle_remedy",
                requireText(remedyId, "remedy_id"), amountCent, requireText(idempotencyKey, "idempotency_key"), merchantId);
    }

    /**
     * HP-F03（BSM L1408「残值或损失由财务记录并关联原设备」）：楼宇设备报废残值＝对回收方的应收，来源关联原报废单、归原设备项目；
     * 收款走既有登记收付款（registerArApPayment→settleArApItem），款项独立跟进到实际收清。
     */
    public ArApItemRecord postFacilityEquipmentScrapResidual(String scrapId, String counterpartyId, String projectId,
            long amountCent, String idempotencyKey) {
        return persistDerivedArApItem("receivable", requireText(counterpartyId, "residual_counterparty_id"),
                "facility_equipment_scrap", requireText(scrapId, "scrap_id"), amountCent,
                requireText(idempotencyKey, "idempotency_key"), null, null, null, projectId);
    }

    /** HP-F03：楼宇设备报废损失＝承担方的内部核算（登记即确认），来源关联原报废单、归原设备项目。 */
    public ArApItemRecord postFacilityEquipmentScrapLoss(String scrapId, String bearerId, String projectId,
            long amountCent, String idempotencyKey) {
        return persistDerivedArApItem("internal_accounting", requireText(bearerId, "bearer_id"),
                "facility_equipment_scrap_loss", requireText(scrapId, "scrap_id"), amountCent,
                requireText(idempotencyKey, "idempotency_key"), null, null, null, projectId);
    }

    /**
     * 第十八批 M 段第 117 条（BSM:1380「商户自有设施、以及因商户责任导致损坏的用料由该商户承担，并自动生成一笔应收进入其费用账单」；ENUM:256
     * 「工单用料费（商户承担）」；BSM:1597、1598）：工单结案按最终承担方挂应收，来源关联工单，归工单项目。
     * 记账即通知金额和原因，异议期与到期日待项目月结出账时确定。
     */
    public ArApItemRecord postWorkOrderMaterial(String workOrderId, String reason, String merchantId, String projectId,
            long amountCent) {
        // 幂等键取工单号：派生台账 id 只取「来源_键」规整后的前 40 位，键再带业务类型前缀会把工单号截掉。
        ArApItemRecord saved = persistDerivedArApItem("receivable", merchantId, "work_order_material", workOrderId, amountCent,
                workOrderId, merchantId, null, null, projectId);
        notifyMerchantAmount(merchantId, "work_order_material", amountCent, reason, null, projectId, saved.id());
        return saved;
    }

    /**
     * 第十八批 AL 段第 223 条 223-R1（BSM:1751「高价值差异复核通过才入账、同一差异只入账一次」；ENUM:191「应收应付台账「高价值差异复核通过才入账」按本判定执行。」）：
     * 对账差异复核通过且提交时勾选入账的，按认定方向向原往来方记一笔应收或应付（source_type=reconciliation_difference，来源＝差异号，往来方、商户、项目同原台账，
     * 不填冲正原行）。台账号由来源＋差异号摘要确定、与方向无关，按编号覆盖写，同一差异至多一行；调用方（审批结论回写）只在差异真正转已关闭时调一次。
     */
    ArApItemRecord postReconciliationDifference(String differenceId, String direction, ArApItemRecord origin, long amountCent) {
        return persistDerivedArApItem(direction, origin.counterpartyId(), "reconciliation_difference", differenceId, amountCent,
                derivedKeyDigest(differenceId), origin.merchantId(), null, null, origin.projectId());
    }

    /**
     * 第十八批 R 段第 142 条 142-R1（BSM:1081「长款当期计入该商户营业外收入并单独留痕可查，不得留存钱箱、不得用于冲抵其他班次的短款」）：
     * 财务复核平账的收银长款记该酒吧内部核算台账（source_type=bar_shift_overage，来源与幂等键＝班次，往来方与归属商户＝该酒吧，
     * 归酒吧所属项目）；内部核算登记即确认，落账日为该酒吧当前营业日即当期。
     */
    @Transactional
    public ArApItemRecord postBarShiftOverageIncome(String shiftId, String barId, long amountCent) {
        return persistDerivedArApItem("internal_accounting", barId, "bar_shift_overage", shiftId, amountCent, shiftId, barId,
                null, null, businessDayResolver.projectOfMerchant(barId));
    }

    /** FS-017（BSM L1072「该娱乐平台公司可经审批先垫付并向原门店追收」）：对原门店挂追收应收，经统一回写点 settleArApItem 收回。 */
    @Transactional
    public ArApItemRecord postSavedBottleRemedyRecovery(String remedyId, String originalMerchantId, long amountCent, String idempotencyKey) {
        String merchantId = requireText(originalMerchantId, "original_merchant_id");
        return persistDerivedArApItem("receivable", merchantId, "saved_bottle_remedy_recovery",
                requireText(remedyId, "remedy_id"), amountCent, requireText(idempotencyKey, "idempotency_key"), merchantId);
    }

    private ArApItemRecord postInventoryVarianceInternal(InventoryVariancePostRequest request) {
        InventoryVariancePostRequest actual = requireRequest(request);
        String varianceId = requireText(actual.inventoryVarianceId(), "inventory_variance_id");
        String counterpartyId = requireText(actual.counterpartyId(), "counterparty_id");

        InventoryVarianceRecord variance = repository.findInventoryVarianceById(varianceId)
                .orElseThrow(() -> ApiException.notFound("INVENTORY_VARIANCE_NOT_FOUND", "库存差异不存在或已被删除"));
        // 384-R2：体内重核同一道盘点单范围闸；未注入时照旧按商户比对。
        if (stocktakeScope != null) {
            stocktakeScope.requireStocktake(variance.stocktakeId(), "finance.inventory_variance.post");
        } else {
            checkMerchantOwnership(variance.merchantId());
        }

        // 幂等：已入账直接返回原台账项，不重复生成。
        if (variance.postedArApItemId() != null) {
            return repository.findArApItemById(variance.postedArApItemId())
                    .orElseThrow(() -> ApiException.conflict("INVENTORY_VARIANCE_ALREADY_POSTED",
                            "库存差异已过账但缺少台账条目，请联系管理员"));
        }
        // 只有复核通过的差异才能入账。
        if (!"approved".equals(variance.reviewStatus())) {
            throw ApiException.badRequest("INVENTORY_VARIANCE_NOT_APPROVED",
                    "库存差异须审核通过后才能过账，当前状态：" + variance.reviewStatus());
        }
        if (!INVENTORY_VARIANCE_REASONS.contains(variance.reason())) {
            throw ApiException.badRequest("VALIDATION_FAILED", "库存差异原因不正确");
        }
        // 科目方向（用户裁定 C3 对齐 §6D）：
        //   supplier_fault → 向供应商挂应付索赔 payable（真实对外债务）；
        //   overage（盘盈，冲成本）→ payable（账面成本回冲）；
        //   damage/shortage（报损/盘亏）→ internal_accounting 内部核算损耗成本（非对外债权债务，不并入 net）。
        String direction;
        if ("supplier_fault".equals(variance.reason()) || "overage".equals(variance.reason())) {
            direction = "payable";
        } else {
            direction = "internal_accounting";
        }
        long amountCent = Math.abs(variance.varianceAmountCent());
        if (amountCent <= 0) {
            throw ApiException.badRequest("VALIDATION_FAILED", "库存差异金额为 0，无需过账");
        }

        // 384-R2（PGM:959「保证所有对象带综合体项目归属」）：台账行带盘点库房所在综合体——不挂商户的财务 BP 的往来台账按可触及项目列、
        // 登记收付款也核台账项目，不带的话过完账自己查不到。
        ArApItemRecord saved = persistDerivedArApItem(
                direction,
                counterpartyId,
                "inventory_difference",
                variance.id(),
                amountCent,
                actual.idempotencyKey(),
                variance.merchantId(),
                null,
                null,
                stocktakeScope == null ? null : stocktakeScope.stocktakeProject(variance.stocktakeId()));
        // P1 修复：条件回填（仅当 posted_ar_ap_item_id IS NULL 才 UPDATE）。并发双开时后到者命中 0 行返回 false，
        // 说明该 variance 已被他人入账，抛冲突，避免重复挂应付台账（前面 persistDerivedArApItem 凭 idempotencyKey 幂等不重复落项）。
        boolean posted = repository.markInventoryVariancePostedIfUnposted(variance.id(), saved.id());
        if (!posted) {
            throw ApiException.conflict("INVENTORY_VARIANCE_ALREADY_POSTED",
                    "库存差异已被并发请求过账，请勿重复操作");
        }
        return saved;
    }

    private TurnoverRentRuleRecord createTurnoverRentRuleInternal(TurnoverRentRuleRequest request) {
        TurnoverRentRuleRequest actual = requireRequest(request);
        String merchantId = requireText(actual.merchantId(), "merchant_id");
        // 第十八批 AZ 段 349-R1（PGM:420 城市项目公司「只负责资产、场地、物业、租赁、直接管理的第三方商户」）：商户账号照旧只限本商户；
        // 不挂商户的账号须可触及合同所属项目（合同或其项目为空按不可触及，同 316-R2），不再一律 403 MERCHANT_SCOPE_REQUIRED。
        if (authorizationService.currentMerchantIdQuietly().isPresent()) {
            checkMerchantOwnership(merchantId);
        } else {
            String contractId = trimToNull(actual.contractId());
            String contractProject = contractId == null ? null : repository.findContractProjectId(contractId);
            if (!authorizationService.projectReach(authorizationService.currentActor(), "finance.turnover_rent.bill")
                    .covers(contractProject)) {
                throw ApiException.forbidden("CROSS_PROJECT_FORBIDDEN", "无权为其他项目的合同建抽成规则");
            }
        }
        String ruleName = requireText(actual.ruleName(), "rule_name");
        LocalDate effectiveFrom = requireDate(actual.effectiveFrom(), "effective_from");
        LocalDate effectiveTo = actual.effectiveTo();
        if (effectiveTo != null && effectiveTo.isBefore(effectiveFrom)) {
            throw ApiException.badRequest("VALIDATION_FAILED", "生效结束日期不能早于生效开始日期");
        }
        List<TurnoverRentRuleRequest.TierInput> tierInputs = actual.tiers();
        if (tierInputs == null || tierInputs.isEmpty()) {
            throw ApiException.badRequest("VALIDATION_FAILED", "至少需要一个阶梯");
        }
        long prevUpper = 0L;
        for (int i = 0; i < tierInputs.size(); i++) {
            TurnoverRentRuleRequest.TierInput t = tierInputs.get(i);
            boolean last = i == tierInputs.size() - 1;
            Integer rate = t.rateBps();
            if (rate == null || rate < 0 || rate > 10000) {
                throw ApiException.badRequest("VALIDATION_FAILED", "阶梯费率（rate_bps）必须在 0 到 10000 之间");
            }
            if (last) {
                if (t.upperBoundCent() != null) {
                    throw ApiException.badRequest("VALIDATION_FAILED", "最高阶梯不能设置上限");
                }
            } else {
                Long upper = t.upperBoundCent();
                if (upper == null || upper <= prevUpper) {
                    throw ApiException.badRequest("VALIDATION_FAILED", "阶梯上限金额必须为正且逐级递增");
                }
                prevUpper = upper;
            }
        }
        Instant now = Instant.now();
        // 第十八批 BH 段第 261 条 261-B14-R4（BSM:1673「影响结算的规则由各自责任主体在系统中配置、审批和版本化」）：商户号已 40 位，
        // 旧写法把「商户号＋请求编号」截到 40 位后只剩商户号，同一商户第二条规则撞号被拒；改用定长摘要，同一请求编号重放仍落同一条。
        String ruleId = "trr_" + stableToken("turnover_rent_rule", merchantId + ":" + actual.idempotencyKey());
        // P0-E：一律落草案 + 记起草人（差人复核转正的守卫依据），草案对结算零影响。
        TurnoverRentRuleRecord rule = repository.saveTurnoverRentRuleDraft(new TurnoverRentRuleRecord(
                ruleId,
                actual.contractId(),
                merchantId,
                ruleName,
                0,
                actual.minAmountCent(),
                null,
                effectiveFrom,
                effectiveTo,
                "active",
                now), authorizationService.currentActor().id());
        int seq = 1;
        for (TurnoverRentRuleRequest.TierInput t : tierInputs) {
            repository.saveTurnoverRentRuleTier(new TurnoverRentRuleTierRecord(
                    ruleId + "_t" + seq, ruleId, seq, t.upperBoundCent(), t.rateBps()));
            seq++;
        }
        if (refundEvents != null && authorizationService.isMasterAuthority(authorizationService.currentActor())) {
            refundEvents.publishEvent(new TurnoverRentRuleDrafted(ruleId)); // 第 600 条：最高权限本人提交即转正
        }
        return rule;
    }

    /** 月账单采用该期间唯一、完整覆盖的已复核版本，并把版本交给账单固化。 */
    public PeriodTurnoverRent computePeriodTurnoverRentSnapshot(String merchantId, String contractId, String period) {
        requireText(contractId, "contract_id");
        requireText(merchantId, "merchant_id");
        java.time.YearMonth month;
        try {
            month = java.time.YearMonth.parse(requireText(period, "period"));
        } catch (java.time.DateTimeException exception) {
            throw ApiException.badRequest("VALIDATION_FAILED", "账期格式不正确，应为 YYYY-MM");
        }
        TurnoverRentRuleRecord rule = requirePeriodTurnoverRentRule(
                contractId, merchantId, month.atDay(1), month.atEndOfMonth());
        TurnoverCalc calc = calculateTurnoverRent(rule, month.atDay(1), month.atEndOfMonth());
        return new PeriodTurnoverRent(rule.id(), calc.rent(), calc);
    }

    public long computePeriodTurnoverRent(String merchantId, String contractId, String period) {
        return computePeriodTurnoverRentSnapshot(merchantId, contractId, period).amountCent();
    }

    /** 第十八批 U 段第 155 条 155-R1：calc＝本期抽成明细，出账时经 postTurnoverRentLedger 同事务落地；只组合月租的构造 calc 为空。 */
    public record PeriodTurnoverRent(String ruleId, long amountCent, TurnoverCalc calc) {
        public PeriodTurnoverRent(String ruleId, long amountCent) {
            this(ruleId, amountCent, null);
        }
    }

    /**
     * 155-R1：rent＝本期抽成（含规则保底）；ruleMinApplied＝规则保底生效（不含保底的抽成额严格小于保底）；snapshots＝本期逐笔销售快照；
     * reversals＝本期退成的跨期退款按原账期档位费率的冲回额。
     */
    public record TurnoverCalc(long rent, boolean ruleMinApplied, List<FinanceRepository.TurnoverSaleSnapshot> snapshots,
            List<TurnoverReversal> reversals) {
    }

    /** 155-R1：一笔跨期退款（退款单）按原账期档位费率的冲回额。 */
    public record TurnoverReversal(String refundId, long amountCent) {
    }

    /**
     * 第十八批 U 段第 155 条 155-R1（ENUM:257「在退款发生的当期生成冲正，不回改历史月份……多笔退款逐笔分别冲正，不合并折算。」；DEC-R8-54；
     * 第十八批裁决 36）：出账同一事务里写本期逐笔快照（带本期是否按保底收租），跨期退款冲回额逐笔挂应付（payable，对手方与 merchant_id＝商户，
     * source_type=turnover_rent_reversal，source_id＝退款单，归本期），一笔退款只一行、重出不重挂。调用方先授权（同 computePeriodTurnoverRentSnapshot）。
     */
    public void postTurnoverRentLedger(String merchantId, String projectId, String period, TurnoverCalc calc,
            boolean billedByMinimum) {
        repository.insertTurnoverSaleSnapshots(merchantId, period, calc.snapshots(), billedByMinimum);
        for (TurnoverReversal reversal : calc.reversals()) {
            if (reversal.amountCent() > 0
                    && !repository.existsArApItemBySource("payable", "turnover_rent_reversal", reversal.refundId())) {
                persistDerivedArApItem("payable", merchantId, "turnover_rent_reversal", reversal.refundId(), reversal.amountCent(),
                        derivedKeyDigest(reversal.refundId()), merchantId, period, null, projectId);
            }
        }
    }

    /**
     * 派生台账幂等键＝来源单号的定长摘要（SHA-256 十六进制前 17 位）。冲正应付的退款单号（bill_adjustment_…；ENUM:257「多笔退款逐笔分别冲正」）
     * 与对账差异入账的差异号（recon_diff_…；第十八批 AL 段 223-R1）同用。
     */
    private static String derivedKeyDigest(String sourceId) {
        try {
            return java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256")
                    .digest(sourceId.getBytes(java.nio.charset.StandardCharsets.UTF_8))).substring(0, 17);
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException("derived ar/ap key hashing unavailable", e);
        }
    }

    private TurnoverRentRuleRecord requirePeriodTurnoverRentRule(
            String contractId, String merchantId, LocalDate periodStart, LocalDate periodEnd) {
        List<TurnoverRentRuleRecord> rules = repository.findTurnoverRentRulesForPeriod(
                contractId, merchantId, periodStart, periodEnd);
        if (rules.size() != 1) {
            throw ApiException.conflict("TURNOVER_RENT_RULE_PERIOD_UNRESOLVED",
                    "账期须由唯一已复核且未人工下线的抽成规则完整覆盖；请核实规则生效期间后再出账");
        }
        return rules.getFirst();
    }

    private TurnoverCalc calculateTurnoverRent(TurnoverRentRuleRecord rule, LocalDate billedFrom, LocalDate periodEnd) {
        // 第 825 条：首版月中起用的那个月，营业额从起日起算（保底仍按整月）。
        LocalDate periodStart = rule.effectiveFrom().isAfter(billedFrom) ? rule.effectiveFrom() : billedFrom;
        // 第十八批 V 段第 159 条 159-R4（ENUM:190「非最终快照的数据一律不得进入结算、分红、正式提成计算和对账关账」；ENUM:257「营业额＝该商户当期在本综合体内
        // 含税实收成交总额，减去当期已成功的退款金额」）：取数之前，账期内该商户检查单位（酒吧按该店，其他商户按所属综合体）的「当日订单与核销记录」
        // 「当日退款与冲正记录」须已全部标记为最终；三个出账入口都经本方法，抛出时快照、冲正应付与账单都还没写。
        List<String> notFinal = nonFinalDays(rule.merchantId(), null, periodStart, periodEnd,
                List.of("orders_verifications", "refunds_reversals"));
        if (!notFinal.isEmpty()) {
            throw ApiException.conflict("TURNOVER_DATA_NOT_FINAL",
                    "以下营业日数据尚未标记为最终，不能出营业额抽成账单：" + describeNonFinalDays(notFinal));
        }
        // 第十八批 Q 段第 140 条（BSM:1682「酒吧仍按每家酒吧配置」）：一次算窗口，酒吧商户的全部来源按该酒吧营业日窗，
        // 其他商户按所属综合体（同 DividendService 三来源同窗）。
        String bar = businessDayResolver.barOfMerchant(rule.merchantId());
        String project = bar == null ? businessDayResolver.projectOfMerchant(rule.merchantId()) : null;
        Instant from = businessDayResolver.start(project, bar, periodStart);
        Instant to = businessDayResolver.end(project, bar, periodEnd);
        List<TurnoverRentRuleTierRecord> tiers = repository.listTurnoverRentRuleTiers(rule.id());
        // 第十八批 U 段第 155 条 155-R3（ENUM:257「不论收款走平台还是走商户自有渠道、不论线上线下均计入」；BSM:1330「餐饮和零售商户的 POS 结果回流到平台」）：
        // 餐饮、零售回流订单与退款逐笔取（退款带所退原订单），与其他来源统一按时点累计定位。
        List<FinanceRepository.TurnoverSourceRow> rows = new java.util.ArrayList<>();
        List<FinanceRepository.TurnoverSourceRow> refunds = new java.util.ArrayList<>();
        for (FinanceRepository.TurnoverSourceRow row : repository.listMerchantReflowTurnoverRows(rule.merchantId(), from, to)) {
            ("reflow_refund".equals(row.kind()) ? refunds : rows).add(row);
        }
        // 第十八批 P 段第 131 条（ENUM:103、BSM:1062「因爽约、超时取消或到店未达最低消费而没收的定金，按爽约发生当日所属的营业日归属账期」，
        // 没收的定金「全额归该卡座所属的酒吧商户，作为空置补偿计入该商户营业额与营业额抽成基数」；BSM:1682「酒吧仍按每家酒吧配置」）：
        // 酒吧商户另计本账期没收的订台定金，以没收时点按该酒吧营业日归期。
        // 第十八批 Q 段第 138 条 138-R1（BSM:1347「不论收款走平台还是走商户自有渠道均计入」「减去当期已成功的退款金额」；BSM:1076「月结定格的扣留部分，
        // 扣留金额计入该商户营业额、抽成基数」；BSM:1111「挂起订单在结清前不计入……结清后按实际结清金额计入，归属结清所在营业日」；ENUM:257「营业额抽成账单
        // 在该账期的薪资月结完成、该账期月结定格时确定的服务费应发数与扣留数定数之后出账」）：酒吧商户再计平台内酒吧收入——整单已确认商品实收（按结清时点）
        // ＋月结服务费扣留−已退成商品分项，来源未定 409 BAR_REVENUE_PENDING。合计为负按 0 计。
        if (bar != null) {
            rows.addAll(repository.listForfeitedBarDepositRows(rule.merchantId(), from, to));
            // 第十八批 Q 段第 138 条 138-R4（BSM:1122「所有服务费由公司统一收款……全额进公司账」；BSM:1714「点舞等专项服务的收款主体为该服务发生地所属的
            // 酒吧商户」；决策台账 §17「客人仍向酒吧全额付款，酒吧确认对客收入」）：再计该酒吧已完成的服务点单全额，以下单时点按该酒吧营业日窗归期。
            rows.addAll(repository.listCompletedServiceOrderRows(rule.merchantId(), from, to));
            for (FinanceRepository.TurnoverSourceRow row : repository.listBarPlatformTurnoverRows(rule.merchantId(), from, to,
                    periodStart, periodEnd.plusDays(1))) {
                if ("bar_withheld_fee".equals(row.kind())) {
                    rows.add(row.withAt(businessDayResolver.start(null, bar, row.businessDate())));
                } else {
                    ("bar_goods_refund".equals(row.kind()) ? refunds : rows).add(row);
                }
            }
        } else {
            // 第十八批 Q 段第 138 条 138-R3（ENUM:257「未计收服务费的商户（餐饮、零售等），其通票或券核销划归本商户并已完成结算的部分计入」；
            // DEC-R8-98-06「券核销结算金额＝平台按内部结算价付给核销商户的钱，对未计收服务费的商户按既有裁决计入其营业额」）：非酒吧商户再计
            // 按内部结算价已付讫的券与通票合作方券结算金额，以付款时点按所属综合体营业日归期；酒吧是计收门票综合服务费的商户（ENUM:57），不计。
            // 第十八批 X 段第 175 条 175-R1：另计已付讫的通票分账专属直付与补偿履约结算（同一取数）。
            // 第十八批 DH 段第 395 条 E1P-R8（追-180「补按当月档，退按原月档」；ENUM:257「冲正金额一律按该笔款项在其原账期实际计费时所适用的档位与费率原额冲回」）：
            // 付款逐笔按付款编号留档位快照；追收的实际收回对得上原付款的（voucher_recovery）与退款同走下面的同期相减、跨期按原月快照冲回，对不上的照旧在收回当月相抵。
            for (FinanceRepository.TurnoverSourceRow row : repository.listSettledVoucherSettlementRows(rule.merchantId(), from, to)) {
                ("voucher_recovery".equals(row.kind()) ? refunds : rows).add(row);
            }
        }
        // 第十八批 U 段第 155 条 155-R1、155-R3（ENUM:257「减去当期已成功的退款金额」「在退款发生的当期生成冲正，不回改历史月份」）：所退那笔在本窗内的
        // 同期退款从那笔里减；所退那笔在本窗之前的是跨期退款，不进本期基数，按原账期快照逐笔冲正；回流退款在本系统查不到原订单的不计。
        List<FinanceRepository.TurnoverSourceRow> crossPeriod = new java.util.ArrayList<>();
        for (FinanceRepository.TurnoverSourceRow refund : refunds) {
            if (refund.originId() == null) {
                continue;
            }
            if (refund.originAt() != null && refund.originAt().isBefore(from)) {
                // 第十八批 DQ 段第 717 条 717-R1（追-180「补按当月档」）：退品被驳回、钱追回的是补（正数行），按本期档计入本期，不按原月快照冲回。
                if (refund.amountCent() > 0) {
                    rows.add(refund);
                    continue;
                }
                crossPeriod.add(refund);
                continue;
            }
            int sale = -1;
            for (int i = 0; i < rows.size(); i++) {
                if (saleKindOf(refund.kind()).equals(rows.get(i).kind()) && rows.get(i).id().equals(refund.originId())) {
                    sale = i;
                }
            }
            if (sale < 0) {
                rows.add(refund);
            } else {
                rows.set(sale, rows.get(sale).plus(refund.amountCent()));
            }
        }
        // 155-R1、155-R3（DEC-R8-54「超额累进下逐段拆分」；财务 PRD:904「按其在当月累计中的位置逐段拆分」）：全部来源按 (时点, 类型, id) 累计，
        // 净额为正的每张酒吧整单、每笔回流订单、每笔券与通票结算付款（E1P-R8）记一条快照；规则没有阶梯行时按规则费率一档。
        rows.sort(java.util.Comparator.comparing(FinanceRepository.TurnoverSourceRow::at)
                .thenComparing(FinanceRepository.TurnoverSourceRow::kind)
                .thenComparing(FinanceRepository.TurnoverSourceRow::id));
        List<TurnoverRentRuleTierRecord> segmentTiers = tiers.isEmpty()
                ? List.of(new TurnoverRentRuleTierRecord(null, rule.id(), 1, null, rule.rateBps()))
                : tiers;
        long turnover = 0L;
        List<FinanceRepository.TurnoverSaleSnapshot> snapshots = new java.util.ArrayList<>();
        for (FinanceRepository.TurnoverSourceRow row : rows) {
            if (("bar_bill".equals(row.kind()) || "reflow_order".equals(row.kind()) || "voucher_settlement".equals(row.kind()))
                    && row.amountCent() > 0) {
                snapshots.add(new FinanceRepository.TurnoverSaleSnapshot(row.kind(), row.id(), row.amountCent(),
                        TurnoverRentMath.segments(turnover, row.amountCent(), segmentTiers)));
            }
            turnover = Math.addExact(turnover, row.amountCent());
        }
        List<TurnoverReversal> reversals = reverseCrossPeriodRefunds(rule, crossPeriod);
        turnover = Math.max(0L, turnover);
        long rent = tiers.isEmpty()
                ? clampRent(turnover, rule.rateBps(), rule.minAmountCent(), rule.maxAmountCent())
                : TurnoverRentMath.tieredRent(turnover, tiers, rule.minAmountCent());
        // 155-R1（第十八批裁决 36）：规则保底生效＝不含保底的抽成额严格小于保底，与 tieredRent、clampRent 的「rent < minAmountCent」同口径。
        long withoutMinimum = tiers.isEmpty()
                ? clampRent(turnover, rule.rateBps(), null, rule.maxAmountCent())
                : TurnoverRentMath.tieredRent(turnover, tiers, null);
        boolean ruleMinApplied = rule.minAmountCent() != null && withoutMinimum < rule.minAmountCent();
        // ENUM:257「“保底与抽成取高”按自然月逐月比较、不跨月合并」：冲正不并入本期抽成与保底比较。
        return new TurnoverCalc(rent, ruleMinApplied, List.copyOf(snapshots), reversals);
    }

    /**
     * 155-R1 跨期退款逐笔处理（一笔退款单一条）。所退那笔有原账期快照的：原月按保底收租的不冲回（第十八批裁决 36「原月按保底收租的，该月销售跨月退款
     * 不冲回」），否则按原档位费率原额冲回（「原月按抽成额收租的，照档位费率冲回」；ENUM:257「原账期已定格的账单与档位不因冲正而重算」，不以原月超出保底的
     * 差额为限）。没有快照而原账期有抽成规则的，原账期抽成还没出，409 先出原账期（不拦则冲回静默丢失）；原账期没有抽成规则的，原月没按抽成计费，不冲回。
     */
    private List<TurnoverReversal> reverseCrossPeriodRefunds(TurnoverRentRuleRecord rule,
            List<FinanceRepository.TurnoverSourceRow> refunds) {
        List<TurnoverReversal> reversals = new java.util.ArrayList<>();
        for (FinanceRepository.TurnoverSourceRow refund : refunds) {
            Optional<FinanceRepository.BilledTurnoverSale> billed = repository.findTurnoverSaleSnapshot(saleKindOf(refund.kind()), refund.originId());
            if (billed.isPresent()) {
                FinanceRepository.TurnoverSaleSnapshot sale = billed.get().sale();
                if (!billed.get().billedByMinimum()) {
                    reversals.add(new TurnoverReversal(refund.id(),
                            TurnoverRentMath.reversalCent(-refund.amountCent(), sale.netAmountCent(), sale.segments())));
                }
                continue;
            }
            LocalDate originDay = businessDayResolver.merchantBusinessDate(null, rule.merchantId(), refund.originAt());
            java.time.YearMonth origin = java.time.YearMonth.from(originDay);
            // 第 825 条：首版月中起用的那个月，起日之前的单没按抽成计费，同「原账期没有抽成规则」。
            if (repository.findTurnoverRentRulesForPeriod(rule.contractId(), rule.merchantId(), origin.atDay(1), origin.atEndOfMonth())
                    .stream().anyMatch(r -> !originDay.isBefore(r.effectiveFrom()))) {
                throw ApiException.conflict("TURNOVER_RENT_ORIGIN_UNBILLED",
                        "退款或追收所属原账期 " + origin + " 的营业额抽成尚未出账，请先出原账期");
            }
        }
        return List.copyOf(reversals);
    }

    /** 155-R1、155-R3：退款行所退那笔销售的来源类型（回流退款退回流订单，酒吧商品退款退酒吧整单；E1P-R8 追收收回冲券与通票结算付款）。 */
    private static String saleKindOf(String refundKind) {
        return switch (refundKind) {
            case "reflow_refund" -> "reflow_order";
            case VoucherRecoveryRows.KIND -> "voucher_settlement";
            default -> "bar_bill";
        };
    }

    /**
     * V299 持股分红发放端口：审批通过的分红计算单按主理人净发放额（代扣后）挂应付
     * (payable, counterparty=主理人账户, source_type='dividend_payout', source_id=计算单 id——
     * (direction,source_type,source_id) 部分唯一索引防一单重挂；幂等键取计算单 id 使派生 id 确定)。
     * 211-R2：到期日 dueDate＝方案发放付账日（第十八批裁决 44「审批通过后给主理人的应付……落在当天或之后第一个该付账日」）。
     */
    public String createDividendPayoutPayable(
            String principalUserId, String merchantId, long netAmountCent, String statementId, LocalDate dueDate) {
        ArApItemRecord item = persistDerivedArApItem(
                "payable", principalUserId, "dividend_payout", statementId, netAmountCent, statementId, merchantId, null, dueDate);
        return item.id();
    }

    /** 第十八批 AM 段第 241 条 241-R3：分红标记发放前读主理人分红应付的未付额；找不到 404 AR_AP_ITEM_NOT_FOUND。 */
    public long arApUnpaidCent(String itemId) {
        return repository.findArApItemById(itemId).map(ArApItemRecord::unpaidAmountCent)
                .orElseThrow(() -> ApiException.notFound("AR_AP_ITEM_NOT_FOUND", "应收应付款项不存在或已被删除"));
    }

    /**
     * 第十八批 AQ 段第 234 条 234-R2：其他股东分红应付（payable，应付对方与来源都是计算单股东实发行 id，source_type='dividend_payout'，部分唯一索引
     * 按行防重挂）。幂等键取行 id 的稳定散列：各行各挂一笔、不与主理人那笔撞号。
     */
    public String createShareholderDividendPayable(String lineId, String merchantId, long amountCent, LocalDate dueDate) {
        String key = UUID.nameUUIDFromBytes(lineId.getBytes(java.nio.charset.StandardCharsets.UTF_8)).toString().replace("-", "");
        return persistDerivedArApItem("payable", lineId, "dividend_payout", lineId, amountCent, key, merchantId, null, dueDate).id();
    }

    /** 第十八批 AQ 段第 234 条 234-R2：分红标记发放前读其他股东分红应付（来源＝计算单股东实发行 id）的未付额合计。 */
    public long unpaidDividendPayoutCent(List<String> sourceIds) {
        return repository.sumUnpaidArApBySources("payable", "dividend_payout", sourceIds);
    }

    /**
     * V303 发放保护线留存 → 欠主理人的待释放负债（非平台白拿）：挂应付
     * (payable, counterparty=主理人, source_type='dividend_reserve_withheld', source_id=计算单 id 一单一挂)。
     * 状态沿用 pending_payment（source_type 即待释放标识）；释放规则/端点/UI 为后续独立构建 R。
     */
    public String createDividendReserveWithholdingPayable(
            String principalUserId, String merchantId, long reserveCent, String statementId) {
        ArApItemRecord item = persistDerivedArApItem(
                "payable", principalUserId, "dividend_reserve_withheld", statementId, reserveCent, statementId,
                merchantId);
        return item.id();
    }

    /**
     * V304 发放保护线留存·释放：把该计算单的待释放留存应付 re-tag 为已释放（source_type flip，金额不变）。
     * FOR UPDATE 行锁串行化并发释放 + 前态守卫（仅 dividend_reserve_withheld 可翻）幂等：
     * 已释放（他线程先翻 / 无待释放应付）返回 empty，由分红侧抛 DIVIDEND_RESERVE_ALREADY_RELEASED。
     * released 应付走既有付款流程真正发放给主理人（不再被待释放支付守卫拦截）。
     * 211-R2：翻类型同时把到期日改为 dueDate（方案发放付账日，第十八批裁决 44「留存释放的应付……落在当天或之后第一个该付账日」）。
     */
    public java.util.Optional<DividendReserveReleaseRef> releaseDividendReserveWithholding(String statementId, LocalDate dueDate) {
        java.util.Optional<ArApItemRecord> withheld = repository.findReserveWithheldByStatementForUpdate(statementId);
        if (withheld.isEmpty()) {
            return java.util.Optional.empty();
        }
        ArApItemRecord item = withheld.get();
        int flipped = repository.retagArApItemSourceType(
                item.id(), "dividend_reserve_withheld", "dividend_reserve_released", dueDate, Instant.now());
        if (flipped == 0) {
            return java.util.Optional.empty();   // 并发下已被他线程释放
        }
        return java.util.Optional.of(new DividendReserveReleaseRef(
                item.id(), item.amountCent(), item.counterpartyId(), item.merchantId()));
    }

    /**
     * V303 欠款抵扣：该商户未清应收快照（direction=receivable, unpaid>0），按 created_at 升序=先欠先抵。
     * 供分红计算单冻结欠款抵扣额与逐项留痕（只读，不改台账）。
     */
    public List<DividendArrearsItem> listOutstandingReceivables(String merchantId) {
        List<ArApItemRecord> items = repository.listArApItemsByMerchant(merchantId);
        // 已被冲正/重述的原行（第四轮裁决第 2 条作废的预排账单、V344 补录红冲原行）不是有效欠款：派生行沿用原行商户，同一列表内即可排除。
        Set<String> corrected = items.stream().map(ArApItemRecord::originItemId).filter(java.util.Objects::nonNull)
                .collect(java.util.stream.Collectors.toSet());
        return items.stream()
                .filter(i -> "receivable".equals(i.direction()) && i.unpaidAmountCent() > 0 && !corrected.contains(i.id()))
                .sorted(java.util.Comparator.comparing(ArApItemRecord::createdAt)
                        .thenComparing(ArApItemRecord::id))
                .map(i -> new DividendArrearsItem(i.id(), i.itemNo(), i.unpaidAmountCent(), i.counterpartyId()))
                .toList();
    }

    /**
     * V303 欠款抵扣：审批时按冻结抵扣额对主理人本人欠该酒吧公司的未清应收（该商户台账里往来方为 principalUserId 的未清应收）逐项结算（先欠先抵，
     * dividend_offset 收款）。第十八批 AX 段第 330 条 330-R1（BSM:1781「主理人这期该得的钱，按有效协议先抵其对相应法律主体尚未结清的欠款」）：
     * 酒吧公司自己的租金等应收、客人挂账应收不抵。
     * 逐项复用 settleArApItem（FOR UPDATE 行锁 + 跨商户/项目校验 + 锁定拦截 + 登记收款 + 回写 paid/unpaid/status）。
     * 返回实际结算总额；调用方（DividendService.approve）在同一事务内断言 == 冻结抵扣额，不等则回滚并要求作废重算。
     */
    public long applyDividendOffsetToReceivables(String merchantId, String principalUserId, long offsetCent, String statementId) {
        if (offsetCent <= 0) {
            return 0L;
        }
        List<DividendArrearsItem> items = listOutstandingReceivables(merchantId).stream()
                .filter(item -> principalUserId.equals(item.counterpartyId())).toList();
        long available = items.stream().mapToLong(DividendArrearsItem::unpaidCent).sum();
        // 原子性 by construction：当前未清应收不足冻结抵扣额（抵扣期间被并发清偿）时一分不结算，直接返回实况，
        // 由调用方抛 DIVIDEND_ARREARS_CHANGED 干净回退——不依赖事务回滚就不会留半结（executeWrite 非独立事务）。
        if (available < offsetCent) {
            return available;
        }
        Instant now = Instant.now();
        long remaining = offsetCent;
        long settled = 0L;
        for (DividendArrearsItem item : items) {
            if (remaining <= 0) {
                break;
            }
            long apply = Math.min(remaining, item.unpaidCent());
            // idempotencyKey 纳入 statementId + 台账项 id：审批一次一结算，重放不重扣（settleArApItem 主键含两者）。
            // ponytail: 先欠先抵到 offsetCent 封顶；预检已确保总额充足，逐笔 FOR UPDATE 仍防单笔并发（罕见单笔被清则抛超额、随本单事务回滚）。
            settleArApItem(item.arApItemId(), apply, "dividend_offset", now, statementId, statementId, "finance.dividend.manage");
            remaining -= apply;
            settled += apply;
        }
        return settled;
    }

    // ponytail: 提成租金/第三方券结算/分红发放三个单实现端口接口已拆并入本类(one impl),嵌套 record 随迁。
    /** 释放引用:被 re-tag 的应付项 id / 留存额(分)/ 主理人账户 / 归属商户。 */
    public record DividendReserveReleaseRef(String arApItemId, long reserveCent, String principalUserId, String merchantId) {
    }

    /** 未清应收明细(供逐项留痕):台账项 id / 单号 / 未清额(分) / 往来方(330-R1 欠款抵扣只取往来方为主理人账户的项)。 */
    public record DividendArrearsItem(String arApItemId, String itemNo, long unpaidCent, String counterpartyId) {
    }

    /**
     * 退租应退押金落台账（#3② 多合同超退根治）：FOR UPDATE 锁定权威余额（并发退租串行化）→ 按锁定余额封顶（race-safe）→
     * 挂 ar_ap 应付（source_type='deposit_refund'）+ 写 deposit_ledger refund 行扣减余额，使同一商户后续合同读到已减余额、不叠加超退。
     * 幂等键=结算单 id；返回实退值（≤ 请求净额）。第十八批 AV 段 310-R0：台账行挂出租合同所属项目（BSM:1673）。
     */
    @Override
    public long createDepositRefundPayable(String merchantId, long netRefundCent, String settlementId, LocalDate dueDate,
            String projectId) {
        long lockedBalance = repository.currentDepositBalanceForUpdate(merchantId);
        long effectiveRefund = Math.min(Math.max(0L, netRefundCent), Math.max(0L, lockedBalance));
        if (effectiveRefund <= 0) {
            return 0L;   // 余额已被其它合同退租消费殆尽：不挂应付、不写台账
        }
        ArApItemRecord item = persistDerivedArApItem(
                "payable", merchantId, "deposit_refund", settlementId, effectiveRefund, settlementId, merchantId, null, dueDate,
                projectId);
        repository.saveDepositLedger(new DepositLedgerRecord(
                "deposit_refund_" + slug(settlementId), merchantId, "refund", effectiveRefund,
                lockedBalance - effectiveRefund, item.id(), "退租应退押金结算", Instant.now()));
        notifyMerchantAmount(merchantId, "deposit_refund", effectiveRefund, "退租应退押金（结算单 " + settlementId + "）", today(), null,
                settlementId);
        return effectiveRefund;
    }

    /** 提前退租违约金挂应收（source_type='termination_penalty'）。幂等键=结算单 id。第十八批 AZ 段 352-R1：台账行挂出租合同所属项目（BSM:1673）。 */
    @Override
    public String createTerminationPenaltyReceivable(String merchantId, long penaltyCent, String settlementId, String projectId) {
        ArApItemRecord item = persistDerivedArApItem(
                "receivable", merchantId, "termination_penalty", settlementId, penaltyCent, settlementId, merchantId, null, null,
                projectId);
        notifyMerchantAmount(merchantId, "penalty", penaltyCent, "提前退租违约金（结算单 " + settlementId + "）", null, projectId,
                settlementId);
        return item.id();
    }

    /**
     * HP-C03-2：变更押金补退差额登记（差额&gt;0 应收补缴、&lt;0 应付退还，取绝对值；到期日＝办理期限；来源和幂等键均为该次变更的编号（contract_changes.id））。
     * 只挂台账、不写 deposit_ledger——已收押金余额等实际收退（settleArApItem）才更新。第十八批 AZ 段 352-R1：台账行挂原合同所属项目（BSM:1673）。
     */
    @Override
    public ArApItemRecord registerDepositAdjustment(String merchantId, String childContractId, String changeId,
            long deltaCent, LocalDate deadline, String projectId) {
        ArApItemRecord item = persistDerivedArApItem(deltaCent > 0 ? "receivable" : "payable", merchantId, "deposit_adjustment",
                changeId, Math.abs(deltaCent), changeId, merchantId, null, deadline, projectId);
        notifyMerchantAmount(merchantId, deltaCent > 0 ? "deposit_supplement" : "deposit_refund", Math.abs(deltaCent),
                deltaCent > 0 ? "面积/位置变更押金补缴" : "面积/位置变更押金应退", today(), null, changeId);
        return item;
    }

    /**
     * 第四轮裁决第 3 条退租结算押金抵扣销账（见端口说明）：锁押金余额（与退还/补退串行）→ 逐笔锁台账项按未收额经 settleArApItem 以 deposit_offset 销账 →
     * 一条 deduct 行（id 由结算单 id 派生）。系统按结算清单自动落账（财务结算 PRD L957「不另设独立抵扣审批或手动确认入口」），不按当前操作人权限范围复核；
     * 销账同样回调合同域（此刻结算单仍在「待结算」，状态由终审落账按押金够不够分流，回调不推进）。
     */
    @Override
    public List<DepositOffset> offsetReceivablesWithDeposit(String merchantId, String settlementId, Map<String, Long> limits,
            long offsetCent) {
        long balance = repository.currentDepositBalanceForUpdate(merchantId);
        long remaining = Math.min(offsetCent, balance);
        Instant now = Instant.now();
        List<DepositOffset> offsets = new java.util.ArrayList<>();
        for (var entry : limits.entrySet()) {
            String id = entry.getKey();
            if (remaining <= 0) {
                break;
            }
            long apply = Math.min(Math.min(remaining, entry.getValue()),
                    repository.findArApItemByIdForUpdate(id).orElseThrow().unpaidAmountCent());
            if (apply > 0) {
                settleArApItem(id, apply, DEPOSIT_OFFSET_METHOD, now, settlementId, settlementId, null);
                offsets.add(new DepositOffset(id, apply));
                remaining -= apply;
            }
        }
        long total = offsets.stream().mapToLong(DepositOffset::amountCent).sum();
        if (total > 0) {
            repository.saveDepositLedger(new DepositLedgerRecord("deposit_offset_" + slug(settlementId), merchantId, "deduct", total,
                    balance - total, null, "退租结算押金抵扣（结算单 " + settlementId + "）", now));
            notifyMerchantAmount(merchantId, "deposit_deduct", total, "退租结算押金抵扣（结算单 " + settlementId + "）", today(), null,
                    "deposit_offset_" + slug(settlementId));
        }
        return offsets;
    }

    /** 应退押金封顶=min(合同固化额, 该商户押金台账实收余额)。只读余额（无锁），无台账=0。 */
    @Override
    public long effectiveRefundableDeposit(String merchantId, long contractDepositCent) {
        long balance = repository.currentDepositBalance(merchantId);
        return Math.min(contractDepositCent, balance);
    }

    private ArApItemRecord billTurnoverRentInternal(TurnoverRentBillRequest request) {
        TurnoverRentBillRequest actual = requireRequest(request);
        String ruleId = requireText(actual.ruleId(), "rule_id");
        LocalDate periodStart = requireDate(actual.periodStart(), "period_start");
        LocalDate periodEnd = requireDate(actual.periodEnd(), "period_end");
        if (periodEnd.isBefore(periodStart)) {
            throw ApiException.badRequest("VALIDATION_FAILED", "期间结束日期不能早于开始日期");
        }

        TurnoverRentRuleRecord rule = repository.findTurnoverRentRuleById(ruleId)
                .orElseThrow(() -> ApiException.notFound("TURNOVER_RENT_RULE_NOT_FOUND", "营业额抽成规则不存在或已被删除"));
        checkMerchantOwnership(rule.merchantId());
        if (repository.isTurnoverRentRuleDraft(ruleId)) {
            throw ApiException.badRequest("TURNOVER_RENT_RULE_NOT_ACTIVATED",
                    "抽成规则仍是待复核草案，须经结算配置中心复核转正后才能计费");
        }
        TurnoverRentRuleRecord periodRule = requirePeriodTurnoverRentRule(
                rule.contractId(), rule.merchantId(), periodStart, periodEnd);
        if (!ruleId.equals(periodRule.id())) {
            throw ApiException.conflict("TURNOVER_RENT_RULE_PERIOD_MISMATCH",
                    "指定的抽成规则不是该账期应采用的版本");
        }
        TurnoverCalc calc = calculateTurnoverRent(periodRule, periodStart, periodEnd);
        long rent = calc.rent();
        if (rent <= 0) {
            throw ApiException.badRequest("TURNOVER_RENT_ZERO", "计算出的营业额抽成为 0，无需生成账单");
        }
        String period = java.time.YearMonth.from(periodStart).toString();
        String projectId = repository.findContractProjectId(rule.contractId());
        // 第十八批 U 段第 155 条 155-R1：同一事务写本期逐笔快照、挂跨期退款冲正；本入口只出抽成应收、不读合同收租方式，原月是否按保底只看规则保底。
        postTurnoverRentLedger(rule.merchantId(), projectId, period, calc, calc.ruleMinApplied());
        // 营业额抽成应收：counterparty=商户。V299 起落 accounting_period=期间起始月——
        // 租金自动挂接（费用台账→分红基数）按 accounting_period 归期；历史行无期间标记不挂接（如实边界）。
        // 18F 第 80 条（PGM:413；裁决 M737-iter4 说明（三）「跨项目经营商户的金额按项目拆分」）：应收带合同所属项目。
        return persistDerivedArApItem(
                "receivable",
                rule.merchantId(),
                "turnover_rent",
                rule.id(),
                rent,
                actual.idempotencyKey(),
                rule.merchantId(),
                period,
                null,
                projectId);
    }

    /**
     * rent = clamp(round_half_up(turnover × rateBps / 10000), min, max)。min/max 为 null 时不夹。
     *
     * <p>R-7(D15.1「提成」明列):旧 {@code Math.floorDiv(turnover*rateBps, 10000)} 是向下取整,
     * 营业额抽成租金恒少收且余数无留痕;改公共入口 HALF_UP。
     */
    private long clampRent(long turnover, int rateBps, Long minAmountCent, Long maxAmountCent) {
        long rent = MoneyRounding.bpsOf(turnover, rateBps);
        if (minAmountCent != null && rent < minAmountCent) {
            rent = minAmountCent;
        }
        if (maxAmountCent != null && rent > maxAmountCent) {
            rent = maxAmountCent;
        }
        return rent;
    }

    private DepositLedgerRecord recordDepositActionInternal(DepositActionRequest request) {
        DepositActionRequest actual = requireRequest(request);
        String merchantId = requireText(actual.merchantId(), "merchant_id");
        checkMerchantOwnership(merchantId);
        String action = requireEnum(actual.action(), DEPOSIT_ACTIONS, "action");
        long amountCent = requirePositive(actual.amountCent(), "amount_cent");

        // P1 修复：余额读取改对该商户 deposit_ledger 最新行加 FOR UPDATE 行锁，使并发 collect/deduct 串行化，
        // 在锁内读取权威余额并完成超额校验，避免读旧余额各自 append 导致 balance_after 互覆盖丢更新、超额校验被绕过。
        long balance = repository.currentDepositBalanceForUpdate(merchantId);
        long newBalance;
        if ("collect".equals(action)) {
            newBalance = balance + amountCent;
        } else {
            // refund / deduct / forfeit 均减少余额，不得超额（不可为负）。
            if (amountCent > balance) {
                throw ApiException.badRequest("DEPOSIT_INSUFFICIENT",
                        "押金操作 " + action + " 金额 " + amountCent + " 超过余额 " + balance);
            }
            newBalance = balance - amountCent;
        }

        // deduct/forfeit 联动生成应收（向商户索赔/没收入账）；collect/refund 不生成台账项。
        String arApItemId = null;
        if ("deduct".equals(action) || "forfeit".equals(action)) {
            ArApItemRecord item = persistDerivedArApItem(
                    "receivable",
                    merchantId,
                    "deposit",
                    "deposit_" + action + "_" + slug(actual.idempotencyKey()),
                    amountCent,
                    actual.idempotencyKey(),
                    merchantId);
            arApItemId = item.id();
        }

        Instant now = Instant.now();
        DepositLedgerRecord saved = repository.saveDepositLedger(new DepositLedgerRecord(
                "deposit_" + slug(merchantId + "_" + actual.idempotencyKey()),
                merchantId,
                action,
                amountCent,
                newBalance,
                arApItemId,
                trimToNull(actual.reason()),
                now));
        if (!"collect".equals(action)) {
            String label = switch (action) {
                case "deduct" -> "押金扣除";
                case "forfeit" -> "押金没收";
                default -> "押金退还";
            };
            notifyMerchantAmount(merchantId, "refund".equals(action) ? "deposit_refund" : "deposit_deduct", amountCent,
                    trimToNull(actual.reason()) == null ? label : label + "：" + actual.reason().trim(), today(), null, saved.id());
        }
        return saved;
    }

    /**
     * 由派生计费/差异流程直接生成一条 ar_ap_items（不经请求体 createItem，但同样遵守锁定经营日硬拦截）。
     * dueDate 取当日（经营日落账），sourceType ∈ SOURCE_TYPES。
     */
    private ArApItemRecord persistDerivedArApItem(
            String direction,
            String counterpartyId,
            String sourceType,
            String sourceId,
            long amountCent,
            String idempotencyKey,
            String merchantId) {
        return persistDerivedArApItem(direction, counterpartyId, sourceType, sourceId, amountCent,
                idempotencyKey, merchantId, null);
    }

    private ArApItemRecord persistDerivedArApItem(
            String direction,
            String counterpartyId,
            String sourceType,
            String sourceId,
            long amountCent,
            String idempotencyKey,
            String merchantId,
            String accountingPeriod) {
        return persistDerivedArApItem(direction, counterpartyId, sourceType, sourceId, amountCent, idempotencyKey, merchantId,
                accountingPeriod, null);
    }

    /** dueDate：台账到期日（null＝落账当日营业日；HP-C03 押金补退差额＝办理期限）。锁定判定按落账当日营业日。 */
    private ArApItemRecord persistDerivedArApItem(
            String direction,
            String counterpartyId,
            String sourceType,
            String sourceId,
            long amountCent,
            String idempotencyKey,
            String merchantId,
            String accountingPeriod,
            LocalDate dueDate) {
        return persistDerivedArApItem(direction, counterpartyId, sourceType, sourceId, amountCent, idempotencyKey,
                merchantId, accountingPeriod, dueDate, null);
    }

    /**
     * projectId：派生台账的项目归属（HP-F03 报废残值/损失归原设备项目，供项目财务收款与隔离）；其余派生方传 null。
     * 第十八批 AZ 段 285-R1：包内可见，供同包 {@link ContractDepositReceivableService} 挂合同押金应收。
     */
    ArApItemRecord persistDerivedArApItem(
            String direction,
            String counterpartyId,
            String sourceType,
            String sourceId,
            long amountCent,
            String idempotencyKey,
            String merchantId,
            String accountingPeriod,
            LocalDate dueDate,
            String projectId) {
        // 第十八批第 1 条：落账当日按营业日（ENUM:187）——商户是酒吧按该酒吧，否则取本条项目，未给项目取商户所属项目，都没有按出厂营业日。
        Instant now = Instant.now();
        boolean turnover = "turnover_rent".equals(sourceType) || "turnover_rent_reversal".equals(sourceType);
        boolean accrual = "receivable".equals(direction) && MerchantFeePostings.accrual(sourceType);
        if ((turnover || accrual) && projectId == null) projectId = businessDayResolver.projectOfMerchant(merchantId);
        LocalDate today = businessDayResolver.merchantBusinessDate(projectId, merchantId, now);
        var schedule = turnover
                ? merchantPayDays.merchantFeeSchedule(true, projectId, java.time.YearMonth.parse(accountingPeriod).atDay(1), now)
                : null;
        if (schedule != null) {
            dueDate = schedule.dueDate();
        } else if (accrual) {
            if (accountingPeriod == null) accountingPeriod = java.time.YearMonth.from(now.atZone(com.complex.platform.common.LocalZone.ID)).toString();
            dueDate = null;
        } else if (dueDate == null && !("partner_voucher".equals(sourceType) && accountingPeriod != null)) {
            // 第 839 条：按月结的内部价券同样由 MerchantFeePostings 补定到期日。
            dueDate = today;
        }
        // F-OPS-09：派生台账按本条目归属 merchantId 判锁（与下方 ArApItemRecord.merchantId 同口径）；
        // merchantId 为空（平台口径派生）则受任一封账约束。
        if (repository.lockedDailyCloseExistsForDate(today, merchantId, projectId)) {
            throw ApiException.conflict("DAY_CLOSE_LOCKED",
                    "营业日 " + today + " 已锁定，请走补录调整流程");
        }
        String slug = slug(sourceType + "_" + idempotencyKey);
        String id = "arap_" + slug;
        // internal_accounting（内部核算损耗/归集）非对外债权债务：登记即已确认，paid=amount、unpaid=0、settled；
        // receivable/payable 维持待收/待付（unpaid=amount）。
        boolean internalAccounting = "internal_accounting".equals(direction);
        long paidAmountCent = internalAccounting ? amountCent : 0L;
        long unpaidAmountCent = internalAccounting ? 0L : amountCent;
        String status = internalAccounting ? "settled"
                : ("receivable".equals(direction) ? "pending_collection" : "pending_payment");
        // item_no 取完整 slug（≤40，ARAP＋毫秒＋-＋slug 不超 varchar(128)）：只取前 12 字符时同前缀的派生台账（如 turnover_rent 与
        // turnover_rent_reversal）在同一毫秒写两条即撞 ar_ap_items_item_no_key。
        ArApItemRecord item = new ArApItemRecord(
                id,
                "ARAP" + now.toEpochMilli() + "-" + slug,
                direction,
                counterpartyId,
                sourceType,
                sourceId,
                amountCent,
                paidAmountCent,
                unpaidAmountCent,
                CURRENCY_CNY,
                dueDate,
                accountingPeriod,
                status,
                now,
                now,
                merchantId,
                projectId);
        ArApItemRecord saved = repository.saveArApItem(item);
        repository.saveArApItemSource(new ArApItemSourceRecord(
                "arap_src_" + slug,
                saved.id(),
                sourceType,
                sourceId,
                amountCent,
                now));
        if (schedule != null) merchantPayDays.record(saved, schedule, projectId);
        return saved;
    }

    private PropertyFeeRateRecord createPropertyFeeRateInternal(PropertyFeeRateRequest request) {
        PropertyFeeRateRequest actual = requireRequest(request);
        // 第十八批 BC 段 368-R1（PGM:659、PGM:744）：费率没有商户维度，所有账号一律按 finance.property_fee.manage 可触及的项目判；
        // 闸在执行体内，失败同样落 rate_set_failed 留痕（同出账 349-R1 的位置）。
        String projectId = authorizationService.requireReachableProject(requireText(actual.projectId(), "project_id"),
                "finance.property_fee.manage", "无权设置其他项目的物业费费率");
        Long rateBoxed = actual.ratePerSquareMeterCent();
        if (rateBoxed == null || rateBoxed < 0) {
            throw ApiException.badRequest("VALIDATION_FAILED", "每平米费率必须大于等于 0");
        }
        String effectivePeriod = trimToNull(actual.effectivePeriod());   // null=该项目默认费率
        String status = requireEnum(trimToDefault(actual.status(), "active"),
                Set.of("active", "inactive"), "status");
        Long min = actual.minRatePerSquareMeterCent();
        Long max = actual.maxRatePerSquareMeterCent();
        // 第 1100 条 1100-R2（BSM:521「超出该区间的配置一律拒绝生效，未填写上下限的参数不得上线」）：在用的必填；停用的可以都不填，填了照核。
        if ("active".equals(status) || min != null || max != null) {
            ParameterBounds.require("物业费单价（分每平方米每月）", 0, min, rateBoxed, max, null);
        }
        Instant now = Instant.now();
        String id = "pfr_" + stableToken("property_fee_rate",
                projectId + "|" + (effectivePeriod == null ? "__default__" : effectivePeriod));
        return repository.savePropertyFeeRate(new PropertyFeeRateRecord(
                id, projectId, effectivePeriod, rateBoxed, min, max, status, now, now));
    }

    private List<PropertyFeeBillRecord> billPropertyFeeInternal(PropertyFeeBillRequest request) {
        PropertyFeeBillRequest actual = requireRequest(request);
        String projectId = requireText(actual.projectId(), "project_id");
        String period = requireText(actual.period(), "period");
        // 期格式强校验（yyyy-MM）：错格式期会生成商户费用台账/AR 都对不上的孤儿账期，入口即拒。
        try {
            java.time.YearMonth.parse(period);
        } catch (java.time.format.DateTimeParseException e) {
            throw ApiException.badRequest("VALIDATION_FAILED", "账期格式不正确，应为 yyyy-MM（如 2026-07）");
        }
        List<String> merchantIds = actual.merchantIds();
        if (merchantIds == null || merchantIds.isEmpty()) {
            throw ApiException.badRequest("VALIDATION_FAILED", "merchant_ids is required");
        }
        // 费率按 项目+期 解析一次（精确期优先、回退默认）；无生效费率直接拒绝整批。
        PropertyFeeRateRecord rate = repository.findEffectivePropertyFeeRate(projectId, period)
                .orElseThrow(() -> ApiException.badRequest("PROPERTY_FEE_RATE_NOT_FOUND",
                        "项目 " + projectId + " 在账期 " + period + " 未配置生效的物业费率"));
        long rateCent = rate.ratePerSquareMeterCent();
        // 第十八批 AZ 段 349-R1（PGM:664「商户费用账单出账……由该酒吧对应的财务 BP 负责」；PGM:420）：商户账号照旧只限本商户；
        // 不挂商户的账号须可触及所出账项目（平台管理员恒覆盖），不再一律 403 MERCHANT_SCOPE_REQUIRED。
        boolean merchantAccount = authorizationService.currentMerchantIdQuietly().isPresent();
        if (!merchantAccount && !authorizationService.projectReach(authorizationService.currentActor(), "finance.property_fee.manage")
                .covers(projectId)) {
            throw ApiException.forbidden("CROSS_PROJECT_FORBIDDEN", "无权为其他项目出物业费账单");
        }
        Instant now = Instant.now();
        List<PropertyFeeBillRecord> result = new java.util.ArrayList<>();
        for (String rawMerchantId : merchantIds) {
            String merchantId = requireText(rawMerchantId, "merchant_id");
            if (merchantAccount) checkMerchantOwnership(merchantId);
            // 不退不补 + 幂等：该 (项目,期,商户) 已计过费则跳过（含跨请求重复计费，不二次挂账）。
            if (repository.propertyFeeBillExists(projectId, period, merchantId)) {
                continue;
            }
            java.math.BigDecimal area = repository.findMerchantAreaSquareMeter(merchantId);
            if (area == null || area.signum() <= 0) {
                // 面积缺失/非正，无法按面积计费——跳过（运营补面积后重跑，已计费的不重复）。
                continue;
            }
            long amountCent = java.math.BigDecimal.valueOf(rateCent)
                    .multiply(area)
                    .setScale(0, java.math.RoundingMode.HALF_UP)
                    .longValueExact();
            if (amountCent <= 0) {
                continue;   // rate=0 等导致 0 额，不挂 0 元应收。
            }
            // ar_ap 幂等键按 (项目,期,商户) 稳定派生（与 bills 行同源），跨请求重复计费 upsert 同一台账行、不重复挂账。
            // 第十八批 AZ 段 349-R1（BSM:1758「生成的物业费账单在应收应付台账按「来源＝物业费」查询」）：应收挂所出账项目，供项目财务查看与收款。
            String naturalKey = projectId + "|" + period + "|" + merchantId;
            ArApItemRecord item = persistDerivedArApItem(
                    "receivable",
                    merchantId,
                    "property_fee",
                    "property_fee_" + naturalKey,
                    amountCent,
                    stableToken("property_fee", naturalKey),
                    merchantId,
                    period,
                    null,
                    projectId);
            PropertyFeeBillRecord bill = repository.savePropertyFeeBill(new PropertyFeeBillRecord(
                    "pfb_" + stableToken("property_fee_bill", naturalKey),
                    projectId,
                    period,
                    merchantId,
                    area,
                    rateCent,
                    amountCent,
                    item.id(),
                    now));
            result.add(bill);
        }
        return result;
    }

    /** 由稳定自然键派生确定性、抗截断的幂等令牌（名字 UUID v3，跨请求一致；用于物业费 ar_ap/留痕行 id）。 */
    private String stableToken(String namespace, String naturalKey) {
        return java.util.UUID.nameUUIDFromBytes(
                (namespace + ":" + naturalKey).getBytes(java.nio.charset.StandardCharsets.UTF_8))
                .toString().replace("-", "");
    }

    private void requireArApBeforeReplay(String id, String permission, String failureEvent, String key) {
        try {
            authorizationService.requirePermission(permission);
            var item=repository.findArApItemById(id).orElseThrow(()->ApiException.notFound("AR_AP_ITEM_NOT_FOUND","应收应付款项不存在或已被删除"));
            requireArApScope(item, permission);
            requireCurrentPurchasePayable(item);
        } catch (RuntimeException error) {
            auditEventService.recordFailure(failureEvent,permission,"ar_ap_item",id,null,key,
                    error instanceof ApiException api ? api.code() : "INTERNAL_ERROR");
            throw error;
        }
    }

    /** 第十八批 AM 段第 241 条 241-R1：出款闸——该付款对象须有已通过的付款确认；未注入（手工构造）一律拒（fail-closed）。 */
    private void requirePaymentConfirmed(String objectType, String objectId) {
        if (paymentConfirmations == null) {
            throw ApiException.conflict("PAYMENT_CONFIRMATION_REQUIRED", "该笔付款须先完成付款确认（主线与财务、法务等各条平行线全部审批通过）");
        }
        paymentConfirmations.requireApproved(objectType, objectId);
    }

    private void rejectPayrollMutation(ArApItemRecord item) {
        if ("staff_payroll".equals(item.sourceType())) throw ApiException.conflict("PAYROLL_DEDICATED_WORKFLOW_REQUIRED",
                "工资须由原工资单形成应付并在工资银行付款入口核实，不能用普通收付、退款或调账改写");
    }

    private void requireCurrentPurchasePayable(ArApItemRecord item) {
        if (Set.of("purchase_inbound", "purchase_consignment", "purchase_prepayment").contains(item.sourceType())
                && (item.amountCent() <= 0 || "reversed".equals(item.status()) || repository.isPurchasePayableReplaced(item.id())
                    || repository.findCurrentPurchasePayable(item.sourceType(), item.sourceId())
                        .filter(current -> current.id().equals(item.id())).isEmpty())) {
            throw ApiException.conflict("PURCHASE_PAYABLE_REPLACED", "采购应付已被更正或属于红冲记录，请使用当前有效应付");
        }
    }

    /** FS-021-R5 内部应付执行状态同用此范围闸（同包）。 */
    void requireArApScope(ArApItemRecord item, String permission) {
        authorizationService.requirePermission(permission);
        if ("staff_payroll".equals(item.sourceType())) {
            if (!"finance.ar_ap.view".equals(permission)) rejectPayrollMutation(item);
            if (payrollFinance == null) throw ApiException.forbidden("PAYROLL_FINANCE_PERMISSION_REQUIRED", "工资需单独授权查看");
            payrollFinance.requireReadScope(item.sourceId(), FinancePayrollService.VIEW);
        }
        var actor=authorizationService.currentActor();
        // 第十八批 BA 段第 314 条 314-R1（BSM:576；第十八批裁决 71）：最高权限不按项目闸收窄——批欠款抵扣大于 0 的分红单时结算应收不再 403。
        if (authorizationService.isMasterAuthority(actor)) return;
        var reach=authorizationService.projectReach(actor,permission);
        boolean merchantAccount = !reach.platformAdmin() && trimToNull(actor.merchantId())!=null;
        if (merchantAccount && !actor.merchantId().equals(item.merchantId()))
            throw ApiException.forbidden("CROSS_MERCHANT_FORBIDDEN","无权操作其他商户的数据");
        // 第十八批 E 段 20-R3：商户账号查看（finance.ar_ap.view：收付款记录、内部应付执行状态）只按商户；各写码照旧只到本人项目
        if (!(merchantAccount && "finance.ar_ap.view".equals(permission)) && !reach.covers(item.projectId())
                // 第 828 条：平台月结单挂给公司的应付，台账行没有项目；收款公司的人按付款时点固化的项目查看，写码不放开
                && !(item.projectId() == null && "finance.ar_ap.view".equals(permission) && "payable".equals(item.direction())
                    && item.counterpartyId().equals(payeeCompanies.companyOfUser(actor.id()))
                    && repository.findInternalPayableProject(item.id()).filter(reach::covers).isPresent()))
            throw ApiException.forbidden("CROSS_PROJECT_FORBIDDEN","无权操作其他项目或缺少项目归属的财务数据");
    }

    private void checkMerchantOwnership(String resourceMerchantId) {
        Optional<String> scope = authorizationService.currentMerchantScope();
        if (scope.isPresent() && !scope.get().equals(resourceMerchantId)) {
            throw ApiException.forbidden("CROSS_MERCHANT_FORBIDDEN",
                    "无权操作其他商户的数据");
        }
    }

    /**
     * P1-A 财务项目级隔离(与 checkMerchantOwnership 同范式,两维并存):
     * 项目 scope 调用方(currentProjectScopeQuietly 非空,即带综合体归属的项目财务员)不得读写他项目台账。
     * 平台/无项目归属调用方返回 empty→不拦(全量);资源 project_id 为 null(历史未回填行)→不拦(不误伤,依赖 merchant 维)。
     */
    private void checkProjectScope(String resourceProjectId) {
        Optional<String> scope = authorizationService.currentProjectScopeQuietly();
        if (scope.isPresent() && resourceProjectId != null && !scope.get().equals(resourceProjectId)) {
            throw ApiException.forbidden("CROSS_PROJECT_FORBIDDEN",
                    "无权操作其他项目的财务数据");
        }
    }

    /**
     * P3 现场渠道退款设备门控(服务端判定,非请求体可空 deviceId):
     * 现场终端渠道(cash/pos=线下现金/刷卡,天然发生在现场设备)退款必须携带 deviceId 走 MDM 门控;
     * 缺设备上下文=fail-closed 拒绝,堵"现场退款不带 deviceId 即绕过设备门控"。
     * 后台/线上渠道(manual/第三方等)无现场设备语义,不强制。
     */
    private static final Set<String> ONSITE_REFUND_CHANNELS = Set.of("cash", "pos");

    private void requireDeviceContextForOnsiteChannel(String refundChannel, String deviceId) {
        String channel = trimToNull(refundChannel);
        if (channel != null && ONSITE_REFUND_CHANNELS.contains(channel.toLowerCase())
                && trimToNull(deviceId) == null) {
            throw ApiException.forbidden("DEVICE_CONTEXT_REQUIRED",
                    "现场渠道退款必须在运营设备上操作（缺少设备标识）");
        }
    }

    private <T> PageResponse<T> readPage(
            String successEvent,
            String failureEvent,
            String permissionCode,
            String businessType,
            Supplier<List<T>> action
    ) {
        return operations.readPage(
                AuditedOperation.of(successEvent, failureEvent, permissionCode, businessType),
                action
        );
    }

    private <T> T executeWrite(
            String operationId,
            String idempotencyKey,
            Object request,
            Class<T> responseType,
            String successEvent,
            String failureEvent,
            String permissionCode,
            String businessType,
            Supplier<T> action
    ) {
        return operations.executeWrite(
                operationId,
                idempotencyKey,
                request,
                responseType,
                AuditedOperation.of(successEvent, failureEvent, permissionCode, businessType),
                action,
                this::businessId,
                Map.of()
        );
    }

    private <T> T requireRequest(T request) {
        if (request == null) {
            throw ApiException.badRequest("VALIDATION_FAILED", "请求内容不能为空");
        }
        return request;
    }

    private LocalDate requireDate(LocalDate value, String fieldName) {
        if (value == null) {
            throw ApiException.badRequest("VALIDATION_FAILED", fieldName + " is required");
        }
        return value;
    }

    private long requirePositive(Long value, String fieldName) {
        if (value == null) {
            throw ApiException.badRequest("VALIDATION_FAILED", fieldName + " is required");
        }
        if (value <= 0) {
            throw ApiException.badRequest("VALIDATION_FAILED", fieldName + " 必须大于 0");
        }
        return value;
    }

    private String requireEnum(String value, Set<String> allowed, String fieldName) {
        String trimmed = requireText(value, fieldName);
        if (!allowed.contains(trimmed)) {
            throw ApiException.badRequest("VALIDATION_FAILED", fieldName + " is invalid");
        }
        return trimmed;
    }

    private String optionalEnum(String value, Set<String> allowed, String fieldName) {
        String trimmed = trimToNull(value);
        if (trimmed == null) {
            return null;
        }
        if (!allowed.contains(trimmed)) {
            throw ApiException.badRequest("VALIDATION_FAILED", fieldName + " is invalid");
        }
        return trimmed;
    }

    private String trimToDefault(String value, String defaultValue) {
        String trimmed = trimToNull(value);
        return trimmed == null ? defaultValue : trimmed;
    }

    private String slug(String value) {
        String slug = trimToDefault(value, UUID.randomUUID().toString())
                .toLowerCase(Locale.ROOT)
                .replaceAll("[^a-z0-9]+", "_")
                .replaceAll("^_+|_+$", "");
        String fallback = UUID.randomUUID().toString().replace("-", "");
        String resolved = slug.isEmpty() ? fallback : slug;
        // 第十八批 ED 段第 893 条：截断会让前缀相同的两笔撞同一号、后一笔盖掉前一笔，超长改取定长摘要。
        return resolved.length() > 40 ? Hashing.idempotencyCode(resolved) : resolved;
    }

    private String businessId(Object value) {
        if (value instanceof ArApItemRecord record) {
            return record.id();
        }
        if (value instanceof ArApPaymentResponse response) {
            return response.payment().id();
        }
        if (value instanceof DailyCloseRecord record) {
            return record.id();
        }
        if (value instanceof PaymentIntentRecord record) {
            return record.id();
        }
        if (value instanceof OfflinePaymentConfirmationRecord record) {
            return record.id();
        }
        if (value instanceof FinanceRefundRecord record) {
            return record.id();
        }
        if (value instanceof ArApAdjustmentRecord record) {
            return record.id();
        }
        if (value instanceof ReconciliationDifferenceRecord record) {
            return record.id();
        }
        if (value instanceof DepositLedgerRecord record) {
            return record.id();
        }
        if (value instanceof PeriodCloseRecord record) {
            return record.id();
        }
        if (value instanceof PaymentConfirmationService.Confirmation confirmation) {
            return confirmation.confirmationId();
        }
        return null;
    }
}
