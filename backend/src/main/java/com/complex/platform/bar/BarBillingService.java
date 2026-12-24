package com.complex.platform.bar;

// 文件版本：V0.28

import static com.complex.platform.bar.BarBillRecords.*;
import static com.complex.platform.bar.BarValidation.*;

import com.complex.platform.access.AuthorizationService;
import com.complex.platform.common.api.ApiException;
import com.complex.platform.common.idempotency.IdempotentReplayContext;
import com.complex.platform.common.money.MoneyRounding;
import com.complex.platform.evidence.AuditEventService;
import com.complex.platform.finance.PaymentChannelPolicy;
import com.complex.platform.finance.PaymentIntentRecord;
import com.complex.platform.finance.RefundAuthorizationService;
import com.complex.platform.finance.dto.PaymentIntentRequest;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.springframework.stereotype.Service;

@Service
public class BarBillingService {

    private static final String CURRENCY_CNY = "CNY";
    /** 留存流水 ID 前缀：作废或反结时被已登记退款占用、不冲正的那部分收款（见 {@link #reverseUnrefundedCollections}）。 */
    static final String KEPT_SETTLEMENT = "settle_kept_";
    @org.springframework.beans.factory.annotation.Autowired
    BarPayrollSourceService payrollSources;
    @org.springframework.beans.factory.annotation.Autowired
    BarPayrollRefundService payrollRefunds;
    // 第十批 TK-24-R3、第十八批 EI 段 741-R2：账单结清后判定金退回（字段注入免改构造点；单测手工置位）。
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    BarDepositSettlementService depositSettlements;
    // 第十八批 DE 段第 461 条 461-R2：账单奖励对不挂商户的项目侧账号按账单所属酒吧的项目核（字段注入免改构造点；单测未注入即照旧核商户）。
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    BarProjectReadScope projectReads;
    @org.springframework.beans.factory.annotation.Autowired
    BarCommissionResettlement commissionResettlement;
    private final BarRepository repository;
    private final BarReceivableLedgerService receivableLedgerService;
    private final AuthorizationService authorizationService;
    private final AuditEventService auditEventService;
    // Stage B（审计 A2，适用所有退款）：退款分级授权引擎 + 功能标志（默认关）。字段注入以免改构造点；
    // 可为 null（旧构造/单测未注入）；包私有便于单测置位。开标志后超额酒吧退款须复核（见 requireRefundTierAuthorized）。
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    RefundAuthorizationService refundAuthorizationService;
    // AUD-061 结账-储值支付：结账渠道选「储值支付」时扣发卡商户的储值卡余额（复用 StoredValueService.consumeInternal）。
    // 字段注入（required=false）以免改构造点/单测；bar 依赖 customer 无构造环（StoredValueService 不依赖 bar bean）。
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    com.complex.platform.customer.StoredValueService storedValueService;
    @org.springframework.beans.factory.annotation.Autowired
    com.complex.platform.customer.CustomerService customerService;
    // P0-D/CFG-01（V340）：卡座提成率改后台可配（消灭 15%/10% 写死）。字段注入免改构造点（同上两例）；
    // 生产由 Spring 恒注入 JdbcCommissionPointsConfigRepository。资金级 fail-closed：为 null 即拒绝计提
    // （见 requireCommissionRateBp），绝不静默回落硬编码常量——回落常量正是本批要根除的东西。
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    BarCommissionRateConfigPort commissionRateConfigPort;
    // G/V349：提成角色档改按【员工岗位】判（员工档案的「销售岗」标识），不再按「这单挂没挂销售归属人」判。
    // 字段注入免改构造点（同上三例）；生产由 Spring 恒注入 JdbcStaffRepository。
    // bar → access.staff 是既有的向下依赖（本类已依赖 access.AuthorizationService），无需再造端口。
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    com.complex.platform.access.staff.JdbcStaffRepository staffRepository;
    // 第十批 TK-28-R1（ENUM L81「商户折扣券——到对应商户抵扣」）：结账时核销本商户折扣券并原子抵扣应付。
    // 字段注入免改构造点（同上各例）；null＝旧构造/单测未注入，带券结账即拒绝。
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    com.complex.platform.voucher.VoucherService voucherService;
    // 第十一批 TK-04-a：结账识别会员、结清后（已全部送达时）生成商户消费待确认积分与成长值。null＝旧构造/单测未注入，不生成。
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    com.complex.platform.customer.MerchantConsumptionRewardService merchantRewards;
    // 第十六批第 16 条（ENUM L101）：退款成功后置部分退款／已退款。null＝旧构造/单测未注入，不改状态。
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    BarBillRefundStatusService refundStatus;
    // 第十八批第 1 条（ENUM:187）：结账营业日按该酒吧的营业日判锁。null 不会出现（默认无库出厂口径，Spring 注入实例）。
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    com.complex.platform.common.BusinessDayResolver businessDays = new com.complex.platform.common.BusinessDayResolver();
    // 第十八批 T 段第 157 条 157-R2：挂起订单结清联动、合单改指（字段注入免改构造点；单测未注入即不联动）。
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    BarOrderSuspensionService suspensions;
    // 第十八批裁决 45：反结与作废共用「只冲正没被已登记退款占用的收款」（字段注入免改构造点；null＝旧构造/单测内存双子，整笔冲正）。
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    org.springframework.jdbc.core.JdbcTemplate jdbc;

    public BarBillingService(
            BarRepository repository,
            BarReceivableLedgerService receivableLedgerService,
            AuthorizationService authorizationService,
            AuditEventService auditEventService
    ) {
        this.repository = repository;
        this.receivableLedgerService = receivableLedgerService;
        this.authorizationService = authorizationService;
        this.auditEventService = auditEventService;
    }

    /**
     * 分级授权闸（适用所有退款）：退款额按 {@link RefundAuthorizationService#classify} 判档——额度内/规则既定放行，
     * 超额（REVIEW_REQUIRED）因单步退款无独立复核状态机而直接拒（REFUND_REVIEW_REQUIRED），须由额度内的授权人办理。
     *
     * <p>AUD-007 fail-closed：不再受功能标志控制、不再对平台管理员隐式旁路——闸常在；引擎缺失
     * （仅旧兼容/单测构造，生产恒注入）时拒绝而非放行。如需给管理员更高额度，走同一 (subject, domain, project) 显式额度配置 + 审计。
     * <p>AUD-008：projectId 为权威综合体归属，由调用方从原账单/操作者 scope 推导传入，不信任请求体。
     */
    private void requireRefundTierAuthorized(String domain, long amountCent, String projectId) {
        if (refundAuthorizationService == null) {
            throw ApiException.forbidden("REFUND_AUTHORIZATION_UNAVAILABLE",
                    "退款分级授权引擎不可用，超限退款不能自助处理");
        }
        var actor = authorizationService.currentActor();
        if (refundAuthorizationService.classify(domain, amountCent, actor.id(), null, projectId)
                == RefundAuthorizationService.RefundTier.REVIEW_REQUIRED) {
            throw ApiException.forbidden("REFUND_REVIEW_REQUIRED",
                    "退款金额超过自助授权限额，须由有权限的审批人处理");
        }
    }

    /**
     * 第十八批 AK 段第 222 条 222-R1（PGM:303「同一次操作重复提交时，返回第一次的结果并提示已完成。」；PGM:528「⑤同一笔操作重复提交不重复生效」）：
     * 本单已开出的账单＝未作废的最早一张（拆出的账单开得比原单晚；客人扫码已付单成单时随单记的已结清账单也算）。已作废的不算已开——
     * 作废并冲正后再开不是重复提交；并入的主单已作废的同样不算（第 1054 条）。订单不存在或不属于本商户的返回空，由 {@link #createBill} 照旧拒绝并留失败痕。
     * 第 1108 条：还有消费没有账单在收、或作废过的账单带走的服务费还没补上的，也返回空，由 {@link #createBill} 只开那部分；拆出、补足的账单排在后面，再点一次返回重开的那张。
     */
    Optional<BarBillRecord> issuedBill(String orderId) {
        BarOrderRecord order = repository.findOrderById(orderId).orElse(null);
        if (order == null) {
            return Optional.empty();
        }
        try {
            checkMerchantOwnership(order.merchantId());
        } catch (ApiException outOfScope) {
            return Optional.empty();
        }
        // 先算覆盖额、后读账单：倒过来的话，中间别人刚开出一张，会把拆出的那张当成已开的返回。
        Map<String, Long> covered = payrollSources == null ? Map.of() : payrollSources.covered(order.id());
        List<BarBillRecord> bills = repository.listBillsByOrderIds(List.of(order.id()));
        Optional<BarBillRecord> issued = bills.stream().filter(this::collecting)
                .min(java.util.Comparator.comparing((BarBillRecord b) -> b.id().startsWith("bill_split_") || b.id().startsWith("bill_topup_"))
                        .thenComparing(BarBillRecord::createdAt));
        if (payrollSources == null) {
            return issued;
        }
        long coveredCent = covered.values().stream().mapToLong(Long::longValue).sum();
        if (orderedCent(order.id()) > coveredCent || bills.stream().anyMatch(bill -> !collecting(bill))
                && payrollSources.chargeDue(order.id(), order.tableId(), coveredCent) > 0) {
            return Optional.empty();
        }
        // 合过又拆的，收着本单的可能是挂在别桌订单名下的子单。
        return issued.or(() -> covered.keySet().stream().findFirst().flatMap(repository::findBillById));
    }

    /** 第 925 条（BSM:823「已取消或已退款部分按原规则从有效消费中排除」）：订单没撤的明细合计。 */
    private long orderedCent(String orderId) {
        return repository.listOrderItems(orderId).stream().filter(item -> !item.voided()).mapToLong(BarOrderItemRecord::amountCent).sum();
    }

    /**
     * 第 925 条：退品的金额落到现在还收这笔钱的账单——指定的账单（或它并入的主单）已作废的，找本单在 after 之后开出的；已合入主单的，跟到主单（BSM:1079）。没有返回 null。
     * 第 1108 条（PGM:303）：要减掉的 returnedCent（加回的传 0）抵得过还没有账单在收的消费的，也返回 null——拆出的子单作废还没重开，从别的账单减会减到别桌头上。
     */
    String liveBillId(String billId, String orderId, Instant after, long returnedCent) {
        BarBillRecord bill = billId == null ? null : repository.findBillById(billId).orElse(null);
        if (bill != null && !billsOrder(mergedInto(bill).orElse(bill), orderId)) {
            return billId;
        }
        if (returnedCent > 0 && payrollSources != null && returnedCent
                <= orderedCent(orderId) - payrollSources.covered(orderId).values().stream().mapToLong(Long::longValue).sum()) {
            return null;
        }
        if (bill == null || !collecting(bill)) {
            bill = repository.listBillsByOrderIds(List.of(orderId)).stream()
                    .filter(b -> collecting(b) && b.createdAt().isAfter(after))
                    .min(java.util.Comparator.comparing(BarBillRecord::createdAt)).orElse(null);
        }
        return bill == null ? null : mergedInto(bill).map(BarBillRecord::id).orElse(null);
    }

    /** 账单收的是不是这张订单的钱：订单自己的账单，或订单的账单已合入它。 */
    boolean billsOrder(BarBillRecord bill, String orderId) {
        return orderId.equals(bill.orderId()) || repository.listBillsByOrderIds(List.of(orderId)).stream()
                .anyMatch(b -> mergedInto(b).filter(primary -> primary.id().equals(bill.id())).isPresent());
    }

    /** 账单还收着这笔钱：自己没作废；已合单的看最终并入的主单。 */
    boolean collecting(BarBillRecord bill) {
        return mergedInto(bill).filter(primary -> !"void".equals(primary.settlementStatus())).isPresent();
    }

    /** 最终并入的主单，没合单的就是自己。 */
    Optional<BarBillRecord> mergedInto(BarBillRecord bill) {
        Optional<BarBillRecord> current = Optional.of(bill);
        while (current.isPresent() && "merged".equals(current.get().settlementStatus())) {
            String merged = current.get().id();
            current = repository.listBillOperations(merged).stream()
                    .filter(operation -> "merge".equals(operation.operationType()) && merged.equals(operation.secondaryBillId()))
                    .findFirst().flatMap(operation -> repository.findBillById(operation.primaryBillId()));
        }
        return current;
    }

    /**
     * 第 925 条：撤单期间开出的账单没算这条，驳回撤单后补进小计与应付，卡座类台位按新小计补收服务费差额（BSM:1077「按每笔账单打折、扣券之前的消费额的固定比例收取」）。
     * shortcut: 拆过或合过的账单只补消费额、不补服务费（服务费按客人原账单登记，拆合后的小计核不上），要补时先让服务费登记支持按原账单补差。
     */
    void addRestoredItem(BarBillRecord bill, String orderId, long amountCent, String key, String reason) {
        Map<String, Long> shares = shares(bill);
        if (shares.size() > 1) {
            shares.merge(sourceOf(shares, orderId), amountCent, Long::sum);
            payrollSources.saveShares(bill.id(), shares);
        }
        BarBillRecord restored = repository.saveBill(billWithAmounts(bill, bill.subtotalAmountCent() + amountCent, bill.discountAmountCent(),
                bill.depositDeductAmountCent(), bill.payableAmountCent() + amountCent, bill.paidAmountCent(),
                bill.paymentStatus(), bill.settlementStatus(), Instant.now()));
        if (payrollSources == null || repository.listBillOperations(bill.id()).stream()
                .anyMatch(operation -> List.of("split", "merge").contains(operation.operationType()))) {
            return;
        }
        long serviceFee = payrollSources.requiredCharge(restored);
        if (serviceFee > 0) {
            applyBillAdjustment(bill.id(), new BarBillAdjustmentRequest(key + ":service-fee", null, List.of(), "service_fee", serviceFee,
                    reason, authorizationService.currentActor().id()));
        }
    }

    BarBillRecord createBill(String orderId, BarOrderBillCreateRequest request) {
        requireRequest(request);
        // 第 1108 条（PGM:303）：同时点两次的排队，后到的按先开出的账单重算，不开第二张。
        if (jdbc != null) jdbc.queryForList("SELECT id FROM bar_orders WHERE id = ? FOR UPDATE", orderId);
        BarOrderRecord order = repository.findOrderById(orderId)
                .orElseThrow(() -> ApiException.notFound("BAR_ORDER_NOT_FOUND", "酒吧订单不存在或已被删除"));
        checkMerchantOwnership(order.merchantId());
        Optional<BarBillRecord> issued = issuedBill(order.id());
        if (issued.isPresent()) {
            return issued.get();
        }
        long subtotal = Math.max(0L, orderedCent(order.id()) - (payrollSources == null ? 0L
                : payrollSources.covered(order.id()).values().stream().mapToLong(Long::longValue).sum()));
        // 第十批 TK-24-R1（BSM L889「定金不抵扣消费、不计入最低消费累计」；DEC-R6-05）：开单不再抵扣订台定金，
        // deposit_deduct_amount_cent 恒 0（历史账单只读保留）；定金达标后由 BarDepositSettlementService 原路退回。
        // 第十批 TK-25-R2（BSM L1064「以该笔留款抵付的部分不重复收款、不重复确认收入」）：台组未抵用留款先抵本单应付。
        long retainedApplied = repository.findSessionIdByOrderId(order.id())
                .map(sessionId -> Math.min(BarMinSpend.retainedBalanceCent(repository, sessionId), subtotal))
                .orElse(0L);
        long payable = subtotal - retainedApplied;
        Instant now = Instant.now();
        // G/V349：开单即把提成角色档【按销售归属人的员工岗位】快照进账单，计提时直接读这一列。
        // 快照而非计提时现查：账单上写的角色档、提成台账里的角色档、对账页上看到的角色档必须是同一个值；
        // 人事此后改岗位只影响之后新开的单，不悄悄改写已开账单的历史提成。
        String salesRoleType = resolveSalesRoleType(order.salesStaffId());
        BarBillRecord created = repository.saveBill(new BarBillRecord(
                "bill_" + billSlug(order.id() + ":" + now.toEpochMilli()),
                "BILL" + now.toEpochMilli(),
                order.id(),
                order.barId(),
                order.merchantId(),
                order.tableId(),
                order.reservationId(),
                subtotal,
                0L,
                0L,
                payable,
                0L,
                CURRENCY_CNY,
                "unpaid",
                "unsettled",
                order.salesStaffId(),
                salesRoleType,
                now,
                now
        ));
        if (retainedApplied > 0) {
            repository.saveBillAdjustment(new BarBillAdjustmentRecord(
                    "bill_adjustment_" + billSlug(created.id() + ":min_spend_retained_applied:" + request.idempotencyKey()),
                    created.id(), "min_spend_retained_applied", retainedApplied, subtotal, payable,
                    "留款抵用：以台组未抵用留款抵付本单消费，不重复收款", authorizationService.currentActor().id(),
                    false, "applied", request.idempotencyKey() + ":retained", List.of(), null,
                    billAdjustmentSnapshot(created, payable, "unpaid", "unsettled", null), now, null));
        }
        if (payrollSources != null) {
            long serviceFee = payrollSources.requiredCharge(created);
            if (serviceFee > 0) {
                applyBillAdjustment(created.id(), new BarBillAdjustmentRequest(request.idempotencyKey()+":service-fee",
                    request.operatorNote(), request.evidenceAttachmentIds(), "service_fee", serviceFee,
                    "按本营业日已批准收费规则计算", authorizationService.currentActor().id()));
                return repository.findBillById(created.id()).orElseThrow();
            }
        }
        return created;
    }

    PaymentIntentRecord createBillPayIntent(String billId, PaymentIntentRequest request) {
        PaymentIntentRequest actual = requireRequest(request);
        BarBillRecord bill = repository.findBillById(billId)
                .orElseThrow(() -> ApiException.notFound("BAR_BILL_NOT_FOUND", "账单不存在或已被删除"));
        checkMerchantOwnership(bill.merchantId());
        requireNotAbnormalOrVoid(bill);
        String businessOrderType = requireText(actual.businessOrderType(), "business_order_type");
        String businessOrderId = requireText(actual.businessOrderId(), "business_order_id");
        if (!"bar_bill".equals(businessOrderType) || !bill.id().equals(businessOrderId)) {
            throw ApiException.badRequest("VALIDATION_FAILED", "支付意向的业务订单必须与账单一致");
        }
        long amountCent = positive(actual.amountCent(), "amount_cent");
        if (amountCent != bill.payableAmountCent() + bill.tipAmountCent() - bill.paidAmountCent()) {
            throw ApiException.badRequest("VALIDATION_FAILED", "支付意向金额必须与账单应付金额一致");
        }
        Instant now = Instant.now();
        return repository.savePaymentIntent(new PaymentIntentRecord(
                "pay_intent_" + billSlug(actual.idempotencyKey()),
                businessOrderType,
                businessOrderId,
                amountCent,
                trimToDefault(actual.currency(), CURRENCY_CNY),
                PaymentChannelPolicy.requirePaymentIntentChannel(actual.channel()),
                "created",
                now,
                now
        ));
    }

    void requestStoredValueCode(String billId, String phone) {
        BarBillRecord bill = repository.findBillById(billId)
                .orElseThrow(() -> ApiException.notFound("BAR_BILL_NOT_FOUND", "账单不存在或已被删除"));
        checkMerchantOwnership(bill.merchantId());
        if ("settled".equals(bill.settlementStatus())) {
            throw ApiException.conflict("BAR_BILL_ALREADY_SETTLED", "账单已结账，请勿重复操作");
        }
        if (customerService == null) {
            throw ApiException.conflict("CUSTOMER_OTP_PROVIDER_UNAVAILABLE", "短信验证服务不可用");
        }
        staffSideOtp(() -> {
            customerService.requestStoredValueCode(resolveBillCustomerId(bill), phone);
            return null;
        });
    }

    /**
     * 第十八批 AU 段第 328 条 328-R1（BSM:1066 支付方式「储值卡」；PGM:287「……提示、报错……必须全部为中文」）：员工侧核客人报出的储值手机号与验证码
     * （储值发码、储值结账），手机号非会员或验证码不正确、已过期 409 CUSTOMER_OTP_INVALID（文案照原文）。不回 401：401 只表示员工自己的登录会话失效，
     * 后台网页收到会续期重放后送回登录页（同 18AP 存酒员工侧核码）。客人自助场景仍走 CustomerService 原口径。
     */
    private static <T> T staffSideOtp(java.util.function.Supplier<T> call) {
        try {
            return call.get();
        } catch (ApiException exception) {
            if (!"CUSTOMER_OTP_INVALID".equals(exception.code())) {
                throw exception;
            }
            throw ApiException.conflict("CUSTOMER_OTP_INVALID", exception.getMessage());
        }
    }

    BarBillRecord settleBill(String billId, BarBillSettleRequest request) {
        BarBillSettleRequest actual = requireRequest(request);
        // 2c-2：行锁读取账单，序列化并发结算（配合 settled 守卫防 TOCTOU 重复结算）。
        BarBillRecord bill = repository.findBillByIdForUpdate(billId)
                .orElseThrow(() -> ApiException.notFound("BAR_BILL_NOT_FOUND", "账单不存在或已被删除"));
        checkMerchantOwnership(bill.merchantId());
        // 第十八批 T 段第 157 条 157-R6⑤（BSM:1108「取消后迟到到账进入待退款」）：挂起已取消的订单账单已作废，此后收到的款照常登记、原路待退。
        if (suspensions != null && suspensions.cancelledFor(bill)) {
            return settleLatePayment(bill, actual);
        }
        requireNotAbnormalOrVoid(bill);
        if ("settled".equals(bill.settlementStatus())) {
            throw ApiException.conflict("BAR_BILL_ALREADY_SETTLED", "账单已结账，请勿重复操作");
        }
        // 2c-1 低消硬阻断（用户裁定 + PRD §617/716）：未满足最低消费不可结账。
        // 低消基数 = 实际消费 subtotal + 已补差 min_spend_top_up（运营补足低消的手段），不含 tip/deposit/service_fee。
        // 第十批 TK-24-R2（BSM L1079 并台合计 / 转台结转；DEC-SEAT-MERGE-001、DEC-R8-95）：有开台会话归属的账单按台组
        // （当前有效并台链）合计阈值与累计进度判；无会话归属的账单沿用台位口径（subtotal + 补足）。
        // 第十八批 AU 段第 283 条 283-R1：阈值与进度的算法移入 BarMinSpend.gapCent，与订单列表账单摘要的低消差额共用。
        if (BarMinSpend.gapCent(repository, bill) > 0) {
            throw ApiException.conflict("BAR_MIN_CONSUMPTION_NOT_MET",
                    "未达到订台最低消费，请先加购消费或补足低消差额再结账");
        }
        requireText(actual.paymentId(), "payment_id");
        // 第十一批 TK-04-R2（BSM L822「POS、现金等其他付款方式，由收银在收款时现场录入会员号累计」；PGM L878）：
        // 录入会员手机号即发起一次客人查询，留痕；查无会员整笔结账拒绝（不代建会员）。
        String memberPhone = trimToNull(actual.memberPhone());
        if (memberPhone != null) {
            merchantRewards.identifyByPhone(com.complex.platform.customer.MerchantConsumptionRewardService.BAR_BILL, bill.id(),
                    memberPhone, "finance.payment.register", actual.idempotencyKey());
        }
        // 第十批 TK-28-R1：本次结账带一张本商户折扣券 → 同事务核销并抵扣应付（ENUM L81；PGM L303 任一步失败整体回滚、券回 issued）。
        // 抵扣上限＝应付−已付（不含小费：服务费/小费基数不受扣券影响，BSM L1076）；面值多出部分不找零（ENUM L83）；
        // 抵扣进 discount_amount_cent：提成基数=subtotal−discount（ENUM L108），低消进度看 subtotal 不看 discount（BSM L1064）。
        // 操作员裁决（2026-10-20）「一次结账一张」：券码与券编号同填即拒绝，其余留到下次结账再带。
        String voucherCode = trimToNull(actual.voucherCode());
        String voucherInstanceId = trimToNull(actual.voucherInstanceId());
        if (voucherCode != null || voucherInstanceId != null) {
            if (voucherCode != null && voucherInstanceId != null) {
                throw ApiException.badRequest("VOUCHER_ONE_PER_SETTLEMENT", "每次结账只能使用一张折扣券，其余留到下次结账");
            }
            if (voucherService == null) {
                throw ApiException.conflict("VOUCHER_SERVICE_UNAVAILABLE", "折扣券核销服务不可用");
            }
            com.complex.platform.voucher.VoucherRedemptionEntryRecord voucherEntry = voucherService.redeemForBill(
                    voucherCode, voucherInstanceId, bill.merchantId(), "bar_bill", bill.id(),
                    bill.payableAmountCent() - bill.paidAmountCent());
            long deduction = voucherEntry.deductionAmountCent();
            bill = billWithAmounts(bill, bill.subtotalAmountCent(), bill.discountAmountCent() + deduction,
                    bill.depositDeductAmountCent(), bill.payableAmountCent() - deduction, bill.paidAmountCent(),
                    bill.paymentStatus(), bill.settlementStatus(), Instant.now());
            auditEventService.recordSuccess("bar.bill.voucher_deducted", "finance.payment.register", "bar_bill",
                    bill.id(), null, actual.idempotencyKey(),
                    Map.of("voucher_instance_id", voucherEntry.voucherInstanceId(), "deduction_cent", deduction));
        }
        // V091：结算应收含小费（payable + tip）。小费为代收（归属服务员/交班结算），不计入低消/提成基数。
        long settleTotal = bill.payableAmountCent() + bill.tipAmountCent();
        // AUD-009 续付累计：本次金额按「剩余未付」校验并累计入 paidAmount，不再按原始总额校验/覆盖——
        // 否则部分付款后二次付全额会超收（流水累计>应收但账单标 settled），或续付覆盖掉首付金额致账实不符。
        long existingPaid = bill.paidAmountCent();
        long remaining = settleTotal - existingPaid;
        // 复核修正（P2）：全免单/押金全抵/减免后剩余应收≤0 的账单必须能关——此路径「结账=关单」，
        // 不产生收款流水（0 元无收款），否则免单账单永远停在未结。
        if (remaining <= 0) {
            if (actual.settlementAmountCent() != null && actual.settlementAmountCent() != 0) {
                throw ApiException.badRequest("VALIDATION_FAILED",
                        "结账金额不能超过剩余未付金额");
            }
            Instant closeNow = Instant.now();
            BarBillRecord closedBill = repository.saveBill(billWithAmounts(
                    bill,
                    bill.subtotalAmountCent(),
                    bill.discountAmountCent(),
                    bill.depositDeductAmountCent(),
                    bill.payableAmountCent(),
                    existingPaid,
                    "paid",
                    "settled",
                    closeNow
            ));
            if (bill.orderId() != null) {
                repository.findOrderById(bill.orderId())
                        .filter(o -> o.paidAt() == null)
                        .ifPresent(o -> repository.saveOrder(new BarOrderRecord(
                                o.id(), o.barId(), o.merchantId(), o.tableId(), o.reservationId(), o.customerId(),
                                o.orderSource(), o.status(), o.totalAmountCent(), o.currency(), o.createdTerminal(),
                                o.deviceId(), o.salesStaffId(), o.createdAt(), o.updatedAt(), o.orderType(), closeNow)));
            }
            if (merchantRewards != null) merchantRewards.tryCreateForBarBill(bill.id());
            resettleCommission(closedBill);
            if (suspensions != null) suspensions.onBillSettled(closedBill);
            if (depositSettlements != null) depositSettlements.onBillSettled(closedBill.id());
            return closedBill;
        }
        long settlementAmount = actual.settlementAmountCent() == null
                ? remaining
                : nonNegative(actual.settlementAmountCent(), "settlement_amount_cent");
        if (settlementAmount <= 0) {
            throw ApiException.badRequest("VALIDATION_FAILED", "结账金额必须大于 0");
        }
        if (settlementAmount > remaining) {
            throw ApiException.badRequest("VALIDATION_FAILED", "结账金额不能超过剩余未付金额");
        }
        Instant now = Instant.now();
        // A2/A3：结算渠道（统一词表，与 finance 对账归并）+ 现金/POS 收款留痕 + D4 权威事件。
        String channel = PaymentChannelPolicy.requireSettlementChannel(actual.paymentChannel(), "aggregate_pay");
        // 第十八批 S 段第 169 条 169-R1（BSM:1066「POS（记流水号+收款人）」；ENUM:107 同句）：POS 收款必填流水号，缺了整笔不结账（400）。
        String posNo = "pos".equals(channel) ? requireText(actual.posTransactionNo(), "pos_transaction_no") : null;
        if ("cash".equals(channel) && bill.tipAmountCent() > 0) {
            if (payrollSources == null) throw ApiException.conflict("BAR_CASH_TIP_DIRECT_TO_STAFF", "现金小费直接交给服务人员，不进入公司代收");
            payrollSources.validateCashCollection(bill, settlementAmount);
        }
        // AUD-061 储值支付：扣该客人在本发卡商户的储值卡余额（复用 StoredValueService.consumeInternal；
        // platform_collect 卡消费即逐笔挂应付商户，merchant_prepaid 卡无跨主体分录）。余额不足则整单结账失败（同事务回滚）。
        if ("stored_value".equals(channel)) {
            if (storedValueService == null) {
                throw ApiException.conflict("STORED_VALUE_UNAVAILABLE", "储值支付当前不可用");
            }
            if (customerService == null) {
                throw ApiException.conflict("CUSTOMER_OTP_PROVIDER_UNAVAILABLE", "短信验证服务不可用");
            }
            BarBillRecord payingBill = bill;
            String svCustomerId = staffSideOtp(() -> customerService.verifyStoredValueCustomer(
                    resolveBillCustomerId(payingBill), actual.phone(), actual.smsCode())).id();
            // 第十八批 BD 段第 367 条 367-R1（BSM:833「①综合体通用卡：综合体内各商户通用」「消费时按客人指定的某一张卡扣减，不自动跨卡」；
            // BSM:1066 酒吧支付方式含通用卡）：客人指定通用卡时扣账单所在综合体（桌台所挂铺位的项目；修复项 F06：没挂空间的台位（建台位必选
            // 空间之前建的，或不经后台接口写入的）、吧台直点不经开台——取酒吧商户所属项目，与同入口定位闸 BarService.settleBill 同口径）的那张；否则照旧扣本酒吧商户卡。
            // 幂等键同一个 barsv_，反结与退款回卡沿用。
            boolean generalCard = actual.storedValueCard() != null && "general".equals(actual.storedValueCard().trim());
            String cardProject = generalCard ? jdbc.queryForList(
                    "SELECT s.project_id FROM bar_tables t JOIN spaces s ON s.id = t.space_id WHERE t.id = ?",
                    String.class, bill.tableId()).stream().findFirst()
                    .orElseGet(() -> businessDays.projectOfMerchant(payingBill.barId())) : null;
            storedValueService.consumeInternal(svCustomerId, cardProject, generalCard ? null : bill.merchantId(), settlementAmount,
                    "酒吧结账-储值支付 账单" + bill.id(), "barsv_" + slug(actual.idempotencyKey()));
            if (memberPhone == null && merchantRewards != null) {
                merchantRewards.bindIfAbsent(com.complex.platform.customer.MerchantConsumptionRewardService.BAR_BILL, bill.id(), svCustomerId);
            }
        }
        // 第十八批 O 段第 127 条 127-R3（BSM:940「收银……收款……按执行该动作的设备绑定与该次登录会话定位到操作人」；BSM:1066「扫客人付款码的收款记操作员为收款人」）：
        // 各渠道收款人一律取执行结账的那一次登录会话的操作人，不读请求的 cashier_staff_id；交班对账按它归入收银员（BSM:1081）。
        String cashier = authorizationService.currentActor().id();
        repository.saveBillSettlement(new BarBillSettlementRecord(
                "settle_" + slug(actual.idempotencyKey()),
                bill.id(),
                channel,
                cashier,
                posNo,
                settlementAmount,
                bill.merchantId(),
                now
        ));
        if ("cash".equals(channel)) {
            auditEventService.recordSuccess("payment.cash_received", "bar.bill.settle", "bar_bill",
                    bill.id(), null, actual.idempotencyKey(),
                    Map.of("amount_cent", settlementAmount, "cashier_staff_id", cashier));
        } else if ("pos".equals(channel)) {
            auditEventService.recordSuccess("payment.pos_received", "bar.bill.settle", "bar_bill",
                    bill.id(), null, actual.idempotencyKey(),
                    Map.of("amount_cent", settlementAmount, "pos_transaction_no", posNo));
        }
        // AUD-009：paidAmount=历史已付+本次；状态按累计后金额判定。
        long newPaid = existingPaid + settlementAmount;
        BarBillRecord settledBill = repository.saveBill(billWithAmounts(
                bill,
                bill.subtotalAmountCent(),
                bill.discountAmountCent(),
                bill.depositDeductAmountCent(),
                bill.payableAmountCent(),
                newPaid,
                newPaid >= settleTotal ? "paid" : "partial_paid",
                newPaid >= settleTotal ? "settled" : "partial_settled",
                now
        ));
        // V231：酒吧订单本身无支付生命周期，支付走账单结算；结账成功即回填链上订单 paid_at（首次为空才写，与账单同事务）。
        if (bill.orderId() != null) {
            repository.findOrderById(bill.orderId())
                    .filter(o -> o.paidAt() == null)
                    .ifPresent(o -> repository.saveOrder(new BarOrderRecord(
                            o.id(), o.barId(), o.merchantId(), o.tableId(), o.reservationId(), o.customerId(),
                            o.orderSource(), o.status(), o.totalAmountCent(), o.currency(), o.createdTerminal(),
                            o.deviceId(), o.salesStaffId(), o.createdAt(), o.updatedAt(), o.orderType(), now)));
        }
        // 第十八批 T 段第 157 条 157-R2：本单账单全部结清即挂起置已结清（同一事务）。
        resettleCommission(settledBill);
        if (suspensions != null) suspensions.onBillSettled(settledBill);
        if (depositSettlements != null) depositSettlements.onBillSettled(settledBill.id());
        // 第十一批 TK-04-R3（BSM L823「仅完成支付都不视为……履约完成」）：结清时若出品已全部送达才生成，否则待最后一项送达。
        if ("settled".equals(settledBill.settlementStatus()) && merchantRewards != null) {
            merchantRewards.tryCreateForBarBill(bill.id());
        }
        return settledBill;
    }

    /**
     * 第十八批 T 段第 157 条 157-R6⑤（BSM:1108「取消后迟到到账进入待退款，不得恢复订单或继续出品」；DEC-R8-94-37「迟到到账须进入待退款并按原支付路径退款」）：
     * 挂起订单取消生效后又到账的款，照常落该笔收款流水（渠道、POS 流水号与收款人同正常结账，到账金额必填），同一事务按作废并冲正同一口径
     * （{@link BarReceivableLedgerService#createRefundPayable}，后收的先退）挂原路退款应付，该笔流水置冲正；账单不改（仍作废）、不进营业额与分红；挂起置待退款。
     */
    private BarBillRecord settleLatePayment(BarBillRecord bill, BarBillSettleRequest actual) {
        requireText(actual.paymentId(), "payment_id");
        long amount = positive(actual.settlementAmountCent(), "settlement_amount_cent");
        String channel = PaymentChannelPolicy.requireSettlementChannel(actual.paymentChannel(), "aggregate_pay");
        String posNo = "pos".equals(channel) ? requireText(actual.posTransactionNo(), "pos_transaction_no") : null;
        String settlementId = "settle_" + slug(actual.idempotencyKey());
        repository.saveBillSettlement(new BarBillSettlementRecord(settlementId, bill.id(), channel, authorizationService.currentActor().id(),
                posNo, amount, bill.merchantId(), Instant.now()));
        BarOrderRecord order = repository.findOrderById(bill.orderId())
                .orElseThrow(() -> ApiException.notFound("BAR_ORDER_NOT_FOUND", "酒吧订单不存在或已被删除"));
        String refund = receivableLedgerService.createRefundPayable(bill, order, settlementId, amount, actual.idempotencyKey(),
                "挂起订单取消后迟到到账原路退回", List.of());
        suspensions.onLatePayment(bill, settlementId, amount, refund);
        return repository.findBillById(bill.id()).orElseThrow();
    }

    /**
     * 第十一批 TK-04-b（BSM L823「退款成功时取消对应尚待确认积分」「已可用积分后来发生特殊退款的，仍按原追回及待追回积分规则处理」）：
     * 退款调整生效后对本单商户消费奖励对账；应付尚未实际退出时奖励不动，待财务结清时再对账。
     * 第十七批：异常账单作废并冲正也走这里（作废即全额冲回，见 MerchantConsumptionRewardService#reconcileBarBill）。
     */
    void reconcileRewards(String billId) {
        if (merchantRewards != null) merchantRewards.reconcileBarBill(billId);
    }

    /**
     * 第十七批（操作员裁决补充第 1 条「作废时系统自动把已收款项登记为原路待退（走现有退款链）」）：异常账单作废并冲正时，
     * 实收减已退的部分整笔交给退款原路分配（{@link BarReceivableLedgerService#createRefundPayable}，TK-20-R2）——按收款倒序逐笔，
     * 储值部分当场回原卡，其余渠道合并挂一笔退款应付（source_id＝账单 ID）由财务实付结清。不另记账单退款调整：收款流水已按反结冲正、
     * 不计营收，再记一笔退款会在日结、分红与经营分析的退款口径里重复冲减。返回作废前已登记的退款净额（作废只冲正未退部分的收款，
     * 见 BarBillAnomalyService）。挂账应收已由财务登记收回的部分（onAccountCollectedCent，不回写账单实收）一并原路待退：
     * 不在结算流水里、没有可回的卡，并入同一笔退款应付。
     */
    long refundCollectedOnVoid(BarBillRecord bill, String reason, long onAccountCollectedCent) {
        long refunded = refundedNetCent(bill.id());
        // 第十八批裁决 45：反结时已留存的收款（被反结前的退款占用）不在重结后的实收里，已退额先扣留存，只按新收款算未退部分。
        long collected = bill.paidAmountCent() - (refunded - keptCollectedCent(bill.id())) + onAccountCollectedCent;
        if (collected <= 0) {
            return refunded;
        }
        BarOrderRecord order = repository.findOrderById(bill.orderId())
                .orElseThrow(() -> ApiException.notFound("BAR_ORDER_NOT_FOUND", "酒吧订单不存在或已被删除"));
        receivableLedgerService.createRefundPayable(bill, order, bill.id(), collected, bill.id(), reason, List.of());
        return refunded;
    }

    /** 已登记退款净额（applied 的 refund 减 refund_reversal，含财务尚未实付的退款应付）：作废与反结同一取法。 */
    long refundedNetCent(String billId) {
        return repository.listBillAdjustments(billId).stream()
                .filter(a -> "applied".equals(a.status()))
                .mapToLong(a -> "refund".equals(a.adjustmentType()) ? a.amountCent()
                        : "refund_reversal".equals(a.adjustmentType()) ? -a.amountCent() : 0L)
                .sum();
    }

    /** 本单留存流水合计：作废或反结时被已登记退款占用、不冲正的收款，之后不再冲正、不再退。 */
    long keptCollectedCent(String billId) {
        return repository.listBillSettlements(billId).stream().filter(s -> s.id().startsWith(KEPT_SETTLEMENT))
                .mapToLong(BarBillSettlementRecord::settlementAmountCent).sum();
    }

    /**
     * 第十七批⑤（作废）与第十八批裁决 45（反结「只把没退的 2500 收款作废」）共用：已退额按退款原路同序（TK-20-R2「后收的先退」）占在最后几笔收款上，
     * 本单收款流水整体置冲正，被已退额占用的部分按原收款时点、渠道另记一笔不冲正的留存流水（收款营业日即结账营业日，调用方已校验未锁日结）。
     * 之前作废或反结已留存的部分即已退款占用，原样保留，已退额先扣它，只在其余收款上再占（反结重结后再作废、再反结时不重复冲减）。
     */
    void reverseUnrefundedCollections(String billId, long refunded) {
        if (jdbc == null) {
            repository.markBillSettlementsReversed(billId);
            return;
        }
        List<Object[]> kept = new java.util.ArrayList<>();
        long left = refunded - keptCollectedCent(billId);
        for (Map<String, Object> s : jdbc.queryForList("""
                SELECT id, settlement_amount_cent FROM bar_bill_settlements
                 WHERE bill_id = ? AND NOT reversed AND left(id, 12) <> 'settle_kept_' ORDER BY settled_at DESC, id DESC""", billId)) {
            if (left <= 0) {
                break;
            }
            long part = Math.min(left, ((Number) s.get("settlement_amount_cent")).longValue());
            left -= part;
            kept.add(new Object[] {part, s.get("id")});
        }
        jdbc.update("UPDATE bar_bill_settlements SET reversed = TRUE WHERE bill_id = ? AND NOT reversed AND left(id, 12) <> 'settle_kept_'",
                billId);
        for (Object[] k : kept) {
            jdbc.update("""
                    INSERT INTO bar_bill_settlements (id, bill_id, settle_channel, cashier_staff_id, pos_transaction_no,
                            settlement_amount_cent, merchant_id, settled_at)
                    SELECT 'settle_kept_' || md5(id), bill_id, settle_channel, cashier_staff_id, pos_transaction_no, ?, merchant_id, settled_at
                      FROM bar_bill_settlements WHERE id = ?""", k);
        }
    }

    /** 第十一批 TK-04-R5（ENUM L77「从消费单据可以反查该单产生的积分与成长值记录」）：账单端查看本单商户消费奖励，限本商户。 */
    java.util.List<com.complex.platform.customer.MerchantConsumptionRewardService.RewardView> listBillRewards(String billId) {
        BarBillRecord bill = repository.findBillById(billId)
                .orElseThrow(() -> ApiException.notFound("BAR_BILL_NOT_FOUND", "账单不存在或已被删除"));
        // 第十八批 AY 段第 344 条 344-R1（第十八批裁决 71「既然是最高权限，不应该什么都能看到吗？」；BSM:576）：最高权限读任一酒吧账单的奖励，不核商户。
        // 第十八批 DE 段第 461 条 461-R2（PGM:682「内部稽核可查看本综合体全部数据」）：不挂商户的项目侧账号（内部稽核、项目侧员工、外部审计）
        // 按账单所属酒吧的项目核，越界 403 CROSS_PROJECT_FORBIDDEN；外审数据时段随账单（账单只能从按下单时刻筛过的订单清单拿到），不另筛。
        if (projectReads != null) {
            projectReads.requireBar(bill.barId(), bill.merchantId(), BarReadOperation.LIST_BILL_REWARDS.permissionCode());
        } else if (!authorizationService.isMasterAuthority(authorizationService.currentActor())) {
            checkMerchantOwnership(bill.merchantId());
        }
        return merchantRewards == null ? java.util.List.of()
                : merchantRewards.listForSource(com.complex.platform.customer.MerchantConsumptionRewardService.BAR_BILL, bill.id());
    }

    /** 结账-储值支付：账单本身不带 customerId，经链上订单解析下单客人。 */
    private String resolveBillCustomerId(BarBillRecord bill) {
        if (bill.orderId() == null) {
            return null;
        }
        return repository.findOrderById(bill.orderId()).map(BarOrderRecord::customerId).orElse(null);
    }

    BarBillAdjustmentRecord applyBillAdjustment(String billId, BarBillAdjustmentRequest request) {
        BarBillAdjustmentRequest actual = requireRequest(request);
        BarBillRecord bill = repository.findBillByIdForUpdate(billId)
                .orElseThrow(() -> ApiException.notFound("BAR_BILL_NOT_FOUND", "账单不存在或已被删除"));
        boolean master = authorizationService.isMasterAuthority(authorizationService.currentActor());
        if (!master) {
            checkMerchantOwnership(bill.merchantId());
        }
        String type = requireText(actual.adjustmentType(), "adjustment_type");
        boolean settled = "settled".equals(bill.settlementStatus());
        // refund（退款）是结账后操作，必须在已结算账单上执行；其余调整（加项/免单/挂账）只能在未结算前执行。
        if ("refund".equals(type)) {
            if (!settled) {
                throw ApiException.conflict("BAR_BILL_NOT_REFUNDABLE", "只有已结账的账单才能退款");
            }
        } else if (settled) {
            throw ApiException.conflict("BAR_BILL_NOT_ADJUSTABLE", "已结账的账单不能再调整");
        }
        String reason = requireText(actual.reason(), "reason");
        String requestedBy = authorizationService.currentActor().id();
        long beforePayable = bill.payableAmountCent();
        long amount = nonNegative(actual.amountCent(), "amount_cent");
        long afterPayable;
        String arApItemId = null;
        String paymentStatus = bill.paymentStatus();
        String settlementStatus = bill.settlementStatus();
        Instant refundedAt = null;
        long afterTip = bill.tipAmountCent();
        Map<String, Long> retained = Map.of();
        java.util.List<BarBillAdjustmentRequest.RefundLine> refundLines = java.util.List.of();
        if ("service_fee".equals(type) || "min_spend_top_up".equals(type)) {
            if ("service_fee".equals(type)) {
                var table = repository.findTableById(bill.tableId()).orElse(null);
                if (table == null || !java.util.Set.of("card_seat", "vip").contains(table.tableType())) {
                    throw ApiException.conflict("BAR_SERVICE_FEE_TABLE_NOT_ELIGIBLE", "服务费只向卡座类台位收取，散台和吧台不收取");
                }
            }
            amount = positive(actual.amountCent(), "amount_cent");
            // 第十八批 AY 段第 346 条 346-R1（BSM:1064「结账补足的差额」「结账时累计消费多出的不退」）：补足不再经主管复核，金额须等于当前低消差额，
            // 挡住页面差额过时（同时加单使差额变小或归零）造成的多收。
            if ("min_spend_top_up".equals(type)) {
                long gap = BarMinSpend.gapCent(repository, bill);
                if (amount != gap) {
                    throw ApiException.conflict("BAR_MIN_SPEND_TOP_UP_AMOUNT_MISMATCH",
                            "补足金额须等于本台当前低消差额 " + java.math.BigDecimal.valueOf(gap, 2).toPlainString() + " 元，请刷新后重试");
                }
            }
            if ("service_fee".equals(type) && payrollSources != null) payrollSources.recordComponent(bill, type, amount, "charge:" + actual.idempotencyKey());
            afterPayable = beforePayable + amount;
        } else if ("waiver".equals(type)) {
            // 免单/减免：结账前减应付。后续结算金额本就更低 → 不作为独立 net 冲减（已体现在更低实收）。
            amount = positive(actual.amountCent(), "amount_cent");
            if (amount > beforePayable) {
                throw ApiException.badRequest("VALIDATION_FAILED", "减免金额不能超过应付金额");
            }
            afterPayable = beforePayable - amount;
        } else if ("refund".equals(type)) {
            // 退款：结账后退钱，需独立高危权限（区别于结账前 bar.bill.adjust）。
            authorizationService.requirePermission("bar.bill.refund");
            // 记退款时点，聚合按 refunded_at 落经营日窗口冲减当日 net。
            amount = positive(actual.amountCent(), "amount_cent");
            if (amount > beforePayable + bill.tipAmountCent()) {
                throw ApiException.badRequest("VALIDATION_FAILED", "退款金额不能超过尚可退的商品、服务费及小费总额");
            }
            if (payrollRefunds != null) refundLines = payrollRefunds.validate(bill, actual.refundLines(), amount);
            long tipRefund = refundLines.stream().filter(l -> "tip".equals(l.componentType())).mapToLong(BarBillAdjustmentRequest.RefundLine::amountCent).sum();
            // 第十批 TK-25-R1（BSM L1064「退款后该台位累计消费将低于……最低消费的，不退款——该笔金额留在本台位账上」）：
            // 商品部分按台组低消进度拆可退/留款；留款单独记 min_spend_retained（不减应付、不出金），从对应商品行扣减。
            retained = minSpendRetained(bill, refundLines, amount);
            if (!retained.isEmpty()) {
                amount -= retained.values().stream().mapToLong(Long::longValue).sum();
                refundLines = reduceGoodsLines(refundLines, retained);
                if (amount == 0L) {
                    BarBillAdjustmentRecord kept = saveMinSpendRetained(bill, retained, beforePayable, reason, requestedBy, actual.idempotencyKey(), Instant.now());
                    reconcileRewards(bill.id());
                    return kept;
                }
            }
            afterTip = Math.subtractExact(bill.tipAmountCent(), tipRefund);
            // 第 1137 条（BSM:806、BSM:2019）：主管批过的按批的办，最高权限本人直接办，都不判申请人额度。
            // 没经复核放行的（如准入策略停用后）照旧按额度拒（AUD-007）；AUD-008 综合体取操作者授权 scope，平台/无组织 → null=仅全局配置。
            if (!master && !IdempotentReplayContext.consumedAdmissionRelease()) {
                requireRefundTierAuthorized("bar", amount,
                        authorizationService.currentProjectScopeQuietly().orElse(null));
            }
            swapShares(bill, refundLines.stream().filter(l -> "goods".equals(l.componentType())).collect(java.util.stream.Collectors.toMap(
                    BarBillAdjustmentRequest.RefundLine::sourceBillId, BarBillAdjustmentRequest.RefundLine::amountCent)));
            afterPayable = beforePayable - amount + tipRefund;
            refundedAt = Instant.now();
            // RC1①：退款过账到 finance ar_ap 台账（direction=payable, source_type=refund），表示"应退/已退"。
            // 同事务执行：过账失败抛出 → 回滚整个退款（账单减项 + 调整记录），保证财务台账强一致。
            BarOrderRecord refundOrder = repository.findOrderById(bill.orderId())
                    .orElseThrow(() -> ApiException.notFound("BAR_ORDER_NOT_FOUND", "酒吧订单不存在或已被删除"));
            String refundAdjustmentId =
                    "bill_adjustment_" + billSlug(bill.id() + ":" + type + ":" + actual.idempotencyKey());
            arApItemId = receivableLedgerService.createRefundPayable(
                    bill,
                    refundOrder,
                    refundAdjustmentId,
                    amount,
                    requireText(actual.idempotencyKey(), "idempotency_key"),
                    reason,
                    safeList(actual.evidenceAttachmentIds())
            );
        } else if ("on_account".equals(type)) {
            if (amount != 0L) {
                throw ApiException.badRequest("VALIDATION_FAILED", "挂账操作的金额必须为 0");
            }
            afterPayable = beforePayable;
            paymentStatus = "on_account";
            settlementStatus = "receivable";
            if ("on_account".equals(bill.paymentStatus()) || "receivable".equals(bill.settlementStatus())) {
                throw ApiException.conflict("BAR_BILL_ALREADY_ON_ACCOUNT", "账单已挂账，请勿重复操作");
            }
            BarOrderRecord order = repository.findOrderById(bill.orderId())
                    .orElseThrow(() -> ApiException.notFound("BAR_ORDER_NOT_FOUND", "酒吧订单不存在或已被删除"));
            arApItemId = receivableLedgerService.createReceivableForOnAccountBill(
                    bill,
                    order,
                    requireText(actual.idempotencyKey(), "idempotency_key"),
                    reason,
                    safeList(actual.evidenceAttachmentIds())
            );
        } else {
            throw ApiException.badRequest("VALIDATION_FAILED", "不支持的账单调整类型");
        }
        Instant now = Instant.now();
        repository.saveBill(billWithAmounts(
                billWithTip(bill, afterTip),
                bill.subtotalAmountCent(),
                bill.discountAmountCent(),
                bill.depositDeductAmountCent(),
                afterPayable,
                bill.paidAmountCent(),
                paymentStatus,
                settlementStatus,
                now
        ));
        BarBillAdjustmentRecord savedAdjustment = repository.saveBillAdjustment(new BarBillAdjustmentRecord(
                "bill_adjustment_" + billSlug(bill.id() + ":" + type + ":" + actual.idempotencyKey()),
                bill.id(),
                type,
                amount,
                beforePayable,
                afterPayable,
                reason,
                requestedBy,
                true,
                "applied",
                requireText(actual.idempotencyKey(), "idempotency_key"),
                safeList(actual.evidenceAttachmentIds()),
                arApItemId,
                // 补足归补足的那桌，整单减免各桌按比例担；退款有分项，不另记。
                List.of("waiver", "min_spend_top_up").contains(type)
                        ? sourced(bill, "waiver".equals(type) ? null : bill.orderId(), amount,
                                billAdjustmentSnapshot(bill, afterPayable, paymentStatus, settlementStatus, arApItemId))
                        : billAdjustmentSnapshot(bill, afterPayable, paymentStatus, settlementStatus, arApItemId),
                now,
                refundedAt
        ));
        if ("refund".equals(type) && payrollRefunds != null) payrollRefunds.record(savedAdjustment, refundLines);
        if (!retained.isEmpty()) saveMinSpendRetained(bill, retained, afterPayable, reason, requestedBy, actual.idempotencyKey(), now);
        if ("refund".equals(type)) {
            resettleCommission(bill);
            reconcileRewards(bill.id());
        }
        if ("refund".equals(type) && refundStatus != null) refundStatus.refresh(bill.id());
        return savedAdjustment;
    }

    BarBillOperationRecord splitBill(String billId, BarBillSplitRequest request) {
        BarBillSplitRequest actual = requireRequest(request);
        // 第十八批 AU 段第 282 条 282-R1（PGM:303「两个操作同时发生冲突时，一律以“先处理成功”的那个为准」）：行锁读取账单（同 settleBill），
        // 与结账同时发生时按结账后的账单处理，不把已结账单整行写回未结。
        BarBillRecord source = repository.findBillByIdForUpdate(billId)
                .orElseThrow(() -> ApiException.notFound("BAR_BILL_NOT_FOUND", "账单不存在或已被删除"));
        checkMerchantOwnership(source.merchantId());
        requireBillMovable(source, "BAR_BILL_NOT_SPLITTABLE");
        long amount = positive(actual.splitAmountCent(), "split_amount_cent");
        if (payrollSources != null) payrollSources.validateSplit(source, amount);
        if (amount >= source.payableAmountCent()) {
            throw ApiException.conflict("BAR_BILL_SPLIT_AMOUNT_INVALID", "拆单金额必须小于应付金额");
        }
        String reason = requireText(actual.reason(), "reason");
        String requestedBy = authorizationService.currentActor().id();
        String key = requireText(actual.idempotencyKey(), "idempotency_key");
        Instant now = Instant.now();
        String generatedBillId = "bill_split_" + billSlug(source.id() + ":" + key);
        BarBillRecord updatedSource = billWithAmounts(
                source,
                source.subtotalAmountCent() - amount,
                source.discountAmountCent(),
                source.depositDeductAmountCent(),
                source.payableAmountCent() - amount,
                source.paidAmountCent(),
                source.paymentStatus(),
                source.settlementStatus(),
                now
        );
        BarBillRecord generated = new BarBillRecord(
                generatedBillId,
                splitBillNo(source.billNo(), key),
                source.orderId(),
                source.barId(),
                source.merchantId(),
                source.tableId(),
                source.reservationId(),
                amount,
                0L,
                0L,
                amount,
                0L,
                source.currency(),
                "unpaid",
                "unsettled",
                source.salesStaffId(),
                source.salesRoleType(),
                now,
                now
        );
        repository.saveBill(updatedSource);
        repository.saveBill(generated);
        if (payrollSources != null) payrollSources.recordSplit(source, generated.id(), amount, commissionBases(source));
        return repository.saveBillOperation(new BarBillOperationRecord(
                "bill_operation_" + billSlug(source.id() + ":split:" + key),
                "split",
                source.id(),
                generated.id(),
                generated.id(),
                amount,
                reason,
                requestedBy,
                "applied",
                key,
                safeList(actual.evidenceAttachmentIds()),
                billOperationSnapshot(source, updatedSource, generated),
                now
        ));
    }

    BarBillOperationRecord mergeBills(String billId, BarBillMergeRequest request) {
        BarBillMergeRequest actual = requireRequest(request);
        String secondaryBillId = requireText(actual.mergedBillId(), "merged_bill_id");
        if (billId.equals(secondaryBillId)) {
            throw ApiException.conflict("BAR_BILL_MERGE_SAME_BILL", "账单不能与自身合并");
        }
        // 第十八批 AU 段第 282 条 282-R1（PGM:303「两个操作同时发生冲突时，一律以“先处理成功”的那个为准」）：行锁读取账单（同 settleBill），
        // 与结账同时发生时按结账后的账单处理，不把已结账单整行写回未结。
        BarBillRecord primary = repository.findBillByIdForUpdate(billId)
                .orElseThrow(() -> ApiException.notFound("BAR_BILL_NOT_FOUND", "主账单不存在或已被删除"));
        checkMerchantOwnership(primary.merchantId());
        BarBillRecord secondary = repository.findBillByIdForUpdate(secondaryBillId)
                .orElseThrow(() -> ApiException.notFound("BAR_BILL_NOT_FOUND", "副账单不存在或已被删除"));
        checkMerchantOwnership(secondary.merchantId());
        requireBillMovable(primary, "BAR_BILL_NOT_MERGEABLE");
        requireBillMovable(secondary, "BAR_BILL_NOT_MERGEABLE");
        if (!primary.barId().equals(secondary.barId())) {
            throw ApiException.conflict("BAR_BILL_MERGE_BAR_MISMATCH", "合并的账单必须属于同一家酒吧");
        }
        String reason = requireText(actual.reason(), "reason");
        String requestedBy = authorizationService.currentActor().id();
        String key = requireText(actual.idempotencyKey(), "idempotency_key");
        long amount = secondary.payableAmountCent();
        Instant now = Instant.now();
        BarBillRecord updatedPrimary = billWithAmounts(
                primary,
                primary.subtotalAmountCent() + secondary.subtotalAmountCent(),
                primary.discountAmountCent() + secondary.discountAmountCent(),
                primary.depositDeductAmountCent() + secondary.depositDeductAmountCent(),
                primary.payableAmountCent() + secondary.payableAmountCent(),
                primary.paidAmountCent(),
                primary.paymentStatus(),
                primary.settlementStatus(),
                now
        );
        updatedPrimary = billWithTip(updatedPrimary, Math.addExact(primary.tipAmountCent(), secondary.tipAmountCent()));
        BarBillRecord mergedSecondary = billWithTip(billWithAmounts(secondary, 0L, 0L, 0L, 0L, 0L, "merged", "merged", now), 0L);
        if (payrollSources != null) payrollSources.recordMerge(primary, secondary);
        repository.saveBill(updatedPrimary);
        repository.saveBill(mergedSecondary);
        if (suspensions != null) suspensions.onBillsMerged(primary.id(), secondary.id());
        // 第 1106 条：副单已计提的跟到主单，归谁、费率、金额不变；主单已有同一张原账单那行的（拆出去的又并回来），副单那行冲掉作废。
        List<BarCommissionCalculationRecord> moved = commissions(secondary);
        if (!moved.isEmpty()) {
            commissionResettlement.follow(updatedPrimary, mergedSecondary, moved,
                    commissions(primary).stream().map(BarCommissionCalculationRecord::sourceBillId).toList(), requestedBy);
        }
        return repository.saveBillOperation(new BarBillOperationRecord(
                "bill_operation_" + billSlug(primary.id() + ":merge:" + secondary.id() + ":" + key),
                "merge",
                primary.id(),
                secondary.id(),
                null,
                amount,
                reason,
                requestedBy,
                "applied",
                key,
                safeList(actual.evidenceAttachmentIds()),
                billOperationSnapshot(primary, updatedPrimary, secondary),
                now
        ));
    }

    // ========================================================================
    // 第 1106 条（BSM:1080「合单时，销售提成归订台人员、小费归服务人员，依据各付款客人各自所属的台位分别确定」）：
    // 一张收款账单里各张客人原账单各占多少、各扣多少；只有一张原账单时就是账单自己的数。
    // ========================================================================
    private static final String GOODS_BY_SOURCE = "goods_by_source";
    private static final ObjectMapper JSON = new ObjectMapper();

    private Map<String, Long> shares(BarBillRecord bill) {
        return payrollSources == null ? new LinkedHashMap<>(Map.of(bill.id(), bill.subtotalAmountCent())) : payrollSources.shares(bill);
    }

    /** 这张订单在收款账单里的那张原账单；对不上的算自己那桌。 */
    private String sourceOf(Map<String, Long> shares, String orderId) {
        return repository.listBillsByOrderIds(List.of(orderId)).stream().map(BarBillRecord::id).filter(shares::containsKey)
                .findFirst().orElseGet(() -> shares.keySet().iterator().next());
    }

    /** 第 1107 条（BSM:1065「因退品形成的留款在原台位账单中分别记录留款金额」）：这张订单的留款记在哪张账单上——合到别桌收款的记在它自己那张原账单上。 */
    String ownBillId(BarBillRecord bill, String orderId) {
        return orderId.equals(bill.orderId()) ? bill.id() : sourceOf(shares(bill), orderId);
    }

    /** 收的不只是自己这张原账单的钱时，把一笔减免、补足或退品落在哪张原账单、各多少写进它的快照；orderId 为空＝整单减免，按此刻各桌净商品额比例分。 */
    String sourced(BarBillRecord bill, String orderId, long amountCent, String snapshot) {
        Map<String, Long> shares = shares(bill);
        if (shares.keySet().equals(java.util.Set.of(bill.id()))) {
            return snapshot;
        }
        Map<String, Long> split = orderId == null ? spread(amountCent, sourceNets(bill)) : Map.of(sourceOf(shares, orderId), amountCent);
        return snapshot.substring(0, snapshot.length() - 1) + split.entrySet().stream()
                .map(e -> "\"" + jsonText(e.getKey()) + "\":" + e.getValue())
                .collect(java.util.stream.Collectors.joining(",", ",\"" + GOODS_BY_SOURCE + "\":{", "}}"));
    }

    /** 一笔调整各张原账单担多少；快照没写的归它所在的账单，那张不是原账单的归第一张。 */
    private static Map<String, Long> goodsBySource(BarBillAdjustmentRecord adjustment, Map<String, Long> shares) {
        String first = shares.keySet().iterator().next();
        Map<String, Long> split = new LinkedHashMap<>();
        try {
            JSON.readTree(trimToDefault(adjustment.snapshotJson(), "{}")).path(GOODS_BY_SOURCE).fields().forEachRemaining(e ->
                    split.merge(shares.containsKey(e.getKey()) ? e.getKey() : first, e.getValue().asLong(), Long::sum));
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("bar bill adjustment snapshot is not json: " + adjustment.id(), e);
        }
        return split.isEmpty() ? Map.of(shares.containsKey(adjustment.billId()) ? adjustment.billId() : first, adjustment.amountCent()) : split;
    }

    /** 按比例分到各原账单，四舍五入到分，最后一张取余数；都没有净额时归第一张。 */
    private static Map<String, Long> spread(long amountCent, Map<String, Long> weights) {
        Map<String, Long> out = new LinkedHashMap<>();
        long left = amountCent;
        long total = weights.values().stream().mapToLong(w -> Math.max(0L, w)).sum();
        for (Map.Entry<String, Long> weight : weights.entrySet()) {
            long part = total == 0L ? left : MoneyRounding.prorate(left, Math.max(0L, weight.getValue()), total);
            out.put(weight.getKey(), part);
            left -= part;
            total -= Math.max(0L, weight.getValue());
        }
        return out;
    }

    /** 收款账单和一路合进它的各张账单。 */
    private List<String> family(String billId) {
        List<String> family = new ArrayList<>(List.of(billId));
        for (int i = 0; i < family.size(); i++) {
            String id = family.get(i);
            repository.listBillOperations(id).stream()
                    .filter(operation -> "merge".equals(operation.operationType()) && id.equals(operation.primaryBillId()))
                    .forEach(operation -> family.add(operation.secondaryBillId()));
        }
        return family;
    }

    /**
     * 各张原账单的净商品额（未扣赠品成本，可为负）＝份额 − 减免、留款抵用、退款 ＋ 它们的冲销与低消补足。
     * 裁决#4 / 开发文档 §6.9A.2：提成基数 = 可计提消费额 − 排除项合计，只统计 applied 态记录；抹零经业主确认无此业务，
     * 通票免费酒水/票务权益赠饮在核销环节即为 0 元平台赠饮单、不进 subtotal，无需在此扣除。
     * shortcut: 整单券只存一个折扣额，用券以后又反结、再拆合或再减免的，按新的净额重新分摊；要按用券那刻分，先把用券时的分摊记下来。
     */
    private Map<String, Long> sourceNets(BarBillRecord bill) {
        Map<String, Long> shares = shares(bill);
        Map<String, Long> nets = new LinkedHashMap<>(shares);
        Map<String, Long> refunds = new LinkedHashMap<>();
        List<String> family = family(bill.id());
        family.stream().flatMap(id -> repository.listBillAdjustments(id).stream()).filter(a -> "applied".equals(a.status())).forEach(a -> {
            switch (a.adjustmentType()) {
                // 第十批 TK-25-R2（Q28「不重复收款、收入或奖励」）：留款抵用部分原账单已计提，不再计入本单基数。
                case "waiver", "min_spend_retained_applied" -> goodsBySource(a, shares).forEach((s, cent) -> nets.merge(s, -cent, Long::sum));
                // 第十八批 AU 段收尾复核（BSM:1064「结账补足的差额按普通消费计入该商户营业额、营业额抽成基数与销售提成基数」；ENUM:117；
                // 决策台账 B-08「补足差额按普通消费计入营业额、抽成和提成基数」）：补足额不在 subtotal 里，在此加回提成基数。
                case "waiver_reversal", "min_spend_top_up" -> goodsBySource(a, shares).forEach((s, cent) -> nets.merge(s, cent, Long::sum));
                case "refund_reversal" -> goodsBySource(a, shares).forEach((s, cent) -> refunds.merge(s, cent, Long::sum));
                case "refund" -> {
                    if (a.id().startsWith(BarMinSpend.ITEM_VOID_ADJUSTMENT_PREFIX)) {
                        goodsBySource(a, shares).forEach((s, cent) -> refunds.merge(s, -cent, Long::sum));
                    }
                }
                default -> { }
            }
        });
        // 第 819 条。账单级退款里的服务费和小费本来就不在提成基数里，只减商品部分。
        java.util.Set<String> refundable = new java.util.LinkedHashSet<>(shares.keySet());
        refundable.addAll(family);
        for (String source : refundable) {
            repository.listRefundGoods(source).stream().filter(refund -> family.contains(refund.collectionBillId())).forEach(refund ->
                    refunds.merge(shares.containsKey(source) ? source : shares.keySet().iterator().next(), -refund.amountCent(), Long::sum));
        }
        // 券在结账时抵，按退款前的净额分（ENUM:83）。
        spread(bill.discountAmountCent(), nets).forEach((s, cent) -> nets.merge(s, -cent, Long::sum));
        refunds.forEach((s, cent) -> nets.merge(s, cent, Long::sum));
        return nets;
    }

    private Map<String, Long> commissionBases(BarBillRecord bill) {
        Map<String, Long> bases = sourceNets(bill);
        bases.replaceAll((source, net) -> Math.max(0L, net - giftCost(bill, source)));
        return bases;
    }

    /** 各张原账单还能换走多少：不超过它在这张账单里的份额，也不超过还计着提成的部分。 */
    private Map<String, Long> spare(BarBillRecord bill, Map<String, Long> shares) {
        Map<String, Long> spare = commissionBases(bill);
        spare.replaceAll((source, base) -> Math.min(base, shares.get(source)));
        return spare;
    }

    /**
     * 第 1106、1108 条（BSM:1071「不计提成项含……退款」；PGM:303）：合单又拆以后，某桌退的（returned：原账单 → 退多少）比它在本单剩的份额多，
     * 差额先拿本单别桌的份额，向还在收这桌的别张账单换过来，各张应付不变。不换的话差额没处减，提成多发，本单再作废也会多开。
     * 对方算过的提成当即重算，本单的由调用方落账后重算。
     */
    private void swapShares(BarBillRecord bill, Map<String, Long> returned) {
        if (payrollSources == null) return;
        Map<String, Long> here = shares(bill);
        Map<String, Long> spare = spare(bill, here);
        returned.forEach((source, cent) -> spare.merge(source, -cent, Long::sum));
        List<String> tables = List.copyOf(spare.keySet());
        for (String lacking : tables) {
            if (spare.get(lacking) >= 0L) continue;
            String orderId = repository.findBillById(lacking).orElse(bill).orderId();
            for (String id : payrollSources.covered(orderId).keySet()) {
                if (id.equals(bill.id())) continue;
                BarBillRecord other = repository.findBillByIdForUpdate(id).orElseThrow();
                Map<String, Long> there = shares(other);
                String its = sourceOf(there, orderId);
                long left = spare(other, there).get(its);
                for (String table : tables) {
                    long cut = Math.min(Math.min(left, -spare.get(lacking)), spare.get(table));
                    if (cut <= 0L) continue;
                    move(here, table, lacking, cut);
                    move(spare, table, lacking, cut);
                    move(there, its, table, cut);
                    left -= cut;
                }
                payrollSources.saveShares(bill.id(), here);
                payrollSources.saveShares(other.id(), there);
                resettleCommission(other);
            }
        }
    }

    /** 退品只知道是哪张订单的：先看本单里有没有它的原账单，拆得本单一分都不剩的，看还在收它的别张账单。 */
    void swapShares(BarBillRecord bill, String orderId, long amountCent) {
        if (payrollSources == null) return;
        List<String> own = repository.listBillsByOrderIds(List.of(orderId)).stream().map(BarBillRecord::id).toList();
        java.util.stream.Stream.concat(java.util.stream.Stream.of(bill.id()), payrollSources.covered(orderId).keySet().stream())
                .flatMap(id -> shares(repository.findBillById(id).orElseThrow()).keySet().stream()).filter(own::contains).findFirst()
                .ifPresent(source -> swapShares(bill, Map.of(source, amountCent)));
    }

    private static void move(Map<String, Long> cents, String from, String to, long cent) {
        cents.merge(from, -cent, Long::sum);
        cents.merge(to, cent, Long::sum);
    }

    /**
     * F-TXN-05 赠菜扣提成：吧台随单赠送项(is_gift)对客 amount_cent=0 已不计入 subtotal，其成本再按
     * 商品内部结算价(V152 internal_settlement_price_cent)× 数量从提成基数扣除——即赠送项成本不计提成。
     * 商品未录内部价时该项不扣（orElse 0，向后兼容既有商品）。一张订单只扣一次（第 1106 条）：
     * 算在它最早一张还在收、不是拆出来的账单上，没有就算在最早一张还在收的上。
     */
    private long giftCost(BarBillRecord bill, String source) {
        String orderId = source.equals(bill.id()) ? bill.orderId()
                : repository.findBillById(source).map(BarBillRecord::orderId).orElse(bill.orderId());
        long cost = repository.listOrderItems(orderId).stream()
                .filter(BarOrderItemRecord::isGift)
                .mapToLong(it -> repository.findProductById(it.productId())
                        .map(BarProductRecord::internalSettlementPriceCent)
                        .map(price -> price * it.quantity())
                        .orElse(0L))
                .sum();
        return cost == 0L ? 0L : repository.listBillsByOrderIds(List.of(orderId)).stream().filter(this::collecting)
                .min(java.util.Comparator.comparing((BarBillRecord b) -> b.id().startsWith("bill_split_")).thenComparing(BarBillRecord::createdAt))
                .flatMap(this::mergedInto).filter(bearer -> bearer.id().equals(bill.id())).map(bearer -> cost).orElse(0L);
    }

    /** 这张收款账单的提成行，每张原账单一行。 */
    private List<BarCommissionCalculationRecord> commissions(BarBillRecord bill) {
        return repository.listCommissionsByBillIds(List.of(bill.id())).stream().filter(c -> bill.id().equals(c.billId())).toList();
    }

    /** 给一张原账单落提成行。销售与岗位档：和收款账单同一订单的取收款账单快照，否则取原账单快照；没有销售归属的不产生提成。 */
    private Optional<BarCommissionCalculationRecord> newCommission(BarBillRecord bill, String source, String id, long base, Instant createdAt) {
        BarBillRecord sold = repository.findBillById(source).filter(b -> !b.orderId().equals(bill.orderId())).orElse(bill);
        if (trimToNull(sold.salesStaffId()) == null) {
            return Optional.empty();
        }
        // G/V349：角色档读账单上开单时快照的 sales_role_type（该列此前建了却没人读，判档逻辑与 createBill 重复了一遍）。
        // 改前是【反的】：按「挂没挂 salesStaffId」判——挂了人就 sales 拿 15%、没挂人才 10%；
        // 而 PRD §5b 说的是「非销售人员售卖【或被归属为】卡座销售按 10%」，即被归属的人要按其岗位判，
        // 原实现等于把「有归属」当成「是销售岗」，非销售岗员工被挂上归属反而多拿 5 个点。
        String roleType = requireSalesRoleType(sold);
        // P0-D/CFG-01（V340）：提成率由「结算配置中心 → 卡座提成费率」按 项目公司 × 商户 × 角色档 下发，
        // 不再写死 sales?1500:1000。出厂种子 = 原写死值（销售 1500bp / 非销售 1000bp）→ 本次改造零行为改变。
        // 依据：bar PRD §4/§8/§11「卡座提成率后台可配（默认销售 15%/非销售 10%）」+ DEC-CFG-ALL-NUMERIC-001。
        int rateBp = requireCommissionRateBp(sold, roleType);
        // R-7(D15.1「提成」明列):提成额四舍五入到分,旧 `base * rateBp / 10_000` 整除截断使员工恒少拿。
        return Optional.of(repository.saveCommissionCalculation(new BarCommissionCalculationRecord(id, bill.id(), sold.salesStaffId(), roleType,
                base, rateBp, MoneyRounding.bpsOf(base, rateBp), "calculated", createdAt, source)));
    }

    /**
     * 第 819、823 条。结清、退款和退款冲销落账后都调，基数或按现行岗位费率算出的金额变了才记差额。
     * 第 1106 条：逐张原账单重算；计提后才合进来的那桌先补一行 0，再记 0 到应计的差额。一行都没计提过的不动。
     */
    void resettleCommission(BarBillRecord bill) {
        if (!"settled".equals(bill.settlementStatus())) return;
        List<BarCommissionCalculationRecord> rows = commissions(bill);
        List<BarCommissionCalculationRecord> live = new ArrayList<>(rows.stream()
                .filter(c -> !List.of("void", "cancelled").contains(c.status())).toList());
        if (live.isEmpty()) return;
        Map<String, Long> bases = commissionBases(bill);
        Instant createdAt = live.getFirst().createdAt();
        bases.keySet().stream().filter(source -> rows.stream().noneMatch(c -> source.equals(c.sourceBillId()))).forEach(source ->
                newCommission(bill, source, "commission_" + billSlug(bill.id() + ":" + source), 0L, createdAt).ifPresent(live::add));
        // 逐人锁工资，按人排序免得两张账单交叉等锁。
        live.sort(java.util.Comparator.comparing(BarCommissionCalculationRecord::salesStaffId));
        for (BarCommissionCalculationRecord c : live) {
            long base = bases.getOrDefault(c.sourceBillId(), 0L);
            long amount = MoneyRounding.bpsOf(base, c.commissionRateBp());
            if (base != c.commissionBaseCent() || amount != c.commissionAmountCent()) {
                commissionResettlement.record(bill, c, base, amount, authorizationService.currentActor().id());
            }
        }
    }

    BarCommissionCalculationRecord calculateCommission(String billId, CommissionCalculateRequest request) {
        CommissionCalculateRequest actual = requireRequest(request);
        String bodyBillId = trimToNull(actual.billId());
        if (bodyBillId != null && !billId.equals(bodyBillId)) {
            throw ApiException.badRequest("VALIDATION_FAILED", "请求体中的账单编号必须与路径一致");
        }
        BarBillRecord requested = repository.findBillById(billId)
                .orElseThrow(() -> ApiException.notFound("BAR_BILL_NOT_FOUND", "账单不存在或已被删除"));
        checkMerchantOwnership(requested.merchantId());
        // 2c-2：行锁读取账单，序列化并发计提。第 1106 条：点到已合并的副单，按它最终并入的主单计。
        BarBillRecord collecting = requested;
        do {
            collecting = mergedInto(collecting).flatMap(b -> repository.findBillByIdForUpdate(b.id()))
                    .orElseThrow(() -> ApiException.notFound("BAR_BILL_NOT_FOUND", "账单不存在或已被删除"));
        } while ("merged".equals(collecting.settlementStatus()));
        BarBillRecord bill = collecting;
        // 第十七批（操作员裁决补充第 1 条「作废时……冲回已发积分、成长值和提成（工资单不再挂待定）」）：作废并冲正的账单不再计提成
        // （作废时已有的提成同一事务置 void，见 BarBillAnomalyService）。
        if ("void".equals(bill.paymentStatus())) {
            throw ApiException.conflict("BAR_BILL_VOIDED", "账单已作废");
        }
        // 第十八批 T 段第 157 条 157-R3（BSM:1111「转坏账核销的订单不产生销售提成……已核销结案后又收回的款项按收回时点单独入账，不追溯重开提成」）：
        // 所属订单已确认坏账的账单不计提（转坏账时已有的提成同一事务置 void，见 BarOrderSuspensionService），结案后收回结清也不重开。
        if (suspensions != null && suspensions.badDebtConfirmed(bill)) {
            throw ApiException.conflict("BAR_BILL_BAD_DEBT", "该账单所属订单已确认坏账，不产生销售提成");
        }
        // 2c-2 提成防重：同一账单已计提则返回已有（幂等），不重复建提成台账与 finance 应付，杜绝多幂等键刷提成；只补还没有的那几桌。
        List<BarCommissionCalculationRecord> rows = new ArrayList<>(commissions(bill));
        Instant now = Instant.now();
        commissionBases(bill).forEach((source, base) -> {
            if (rows.stream().noneMatch(c -> source.equals(c.sourceBillId()))) {
                newCommission(bill, source, "commission_" + billSlug(actual.idempotencyKey() + (rows.isEmpty() ? "" : ":" + source)), base, now)
                        .ifPresent(rows::add);
            }
        });
        // 第十八批 I 段 86-R4（BSM 第 1070 行「一张账单的提成只计一次、只归帮该客人预订的那个人；自来客不产生销售提成」；DEC-R8-95）：
        // 账单没有销售归属（自来客等）即不产生销售提成，不落提成行。
        if (rows.isEmpty()) {
            throw ApiException.conflict("BAR_COMMISSION_NO_SALES", "该账单没有帮客人预订的销售人员（自来客等），不产生销售提成");
        }
        // CG-07（BSM「营销人员的归属与报酬」「派驻人员的成本与报酬」）：提成不再按单对员工本人挂 finance 应付；
        // 金额留在 bar_commission_calculations，由工资单按月汇总，并由酒吧按月拨付人员所属主体（StaffService 提成月结）。
        String own = sourceOf(shares(bill), requested.orderId());
        return rows.stream().filter(c -> own.equals(c.sourceBillId())).findFirst().orElse(rows.getFirst());
    }

    /**
     * P0-D/CFG-01（V340）取提成率（万分比）。资金级 fail-closed：配置端口缺失（仅旧构造/未注入的单测，生产恒注入）
     * 时<b>拒绝计提</b>而非回落硬编码——「零硬编码全后台可改」母铁律 + DEC-CFG-ALL-NUMERIC-001 的落地方式。
     *
     * <p>第 724 条：读取下单时按实际酒吧和项目锁定的版本，不再按计提操作人的项目重选费率。
     */
    /**
     * G/V349 提成角色档 = 销售归属人的员工岗位。
     *
     * <p>业务 HTML 真源：「设有『销售岗』标识的员工按销售人员费率计提，其余按非销售人员费率计提……
     * 员工是否为销售岗在员工档案里维护，不按单次是否指派销售人员临时判断。」
     *
     * <p>三种情形：①这单没挂销售归属人 → 无人可判岗 → 非销售档；②挂了人但员工档案里查无此人 → 「其余」→ 非销售档；
     * ③挂了人且档案标了销售岗 → 销售档。解析键 = staff_profiles.user_id（bar_bills.sales_staff_id 与
     * access_users.id 同名值空间，提成应付/薪酬各表也都按 user_id 归集）。
     *
     * <p>档案仓储缺失（仅未注入的旧构造/单测，生产恒注入）时<b>拒绝开单</b>而非默认非销售档：
     * 判不出岗位却照发提成，正是本批要根除的那类静默错档。
     *
     * <p>第十八批 F 段第 14 条 14-R3：销售归属补录批准时对未结清账单按新归属重取岗位档，复用本方法（包级可见）。
     */
    String resolveSalesRoleType(String salesStaffId) {
        String staffId = trimToNull(salesStaffId);
        if (staffId == null) {
            return "non_sales";
        }
        if (staffRepository == null) {
            throw ApiException.badRequest("STAFF_PROFILE_LOOKUP_UNAVAILABLE",
                    "员工档案不可用，无法判定销售归属人是否为销售岗，提成角色档不可确定");
        }
        return staffRepository.findProfileByUserId(staffId)
                .filter(com.complex.platform.access.staff.StaffProfileRecord::salesPosition)
                .isPresent() ? "sales" : "non_sales";
    }

    /** G/V349：计提只认账单上快照的角色档；缺失/非法（非本系统开出的单）即拒绝计提，不猜。 */
    private static String requireSalesRoleType(BarBillRecord bill) {
        String roleType = trimToNull(bill.salesRoleType());
        if (!"sales".equals(roleType) && !"non_sales".equals(roleType)) {
            throw ApiException.badRequest("BAR_BILL_SALES_ROLE_UNKNOWN",
                    "账单未记录销售角色档，无法计提；请核对该账单的销售归属与员工档案后重新开单");
        }
        return roleType;
    }

    /** 第十八批 K 段 95-R2：销售归属改派时未结清账单上的提成行取下单时锁定的新岗位档费率，复用本方法（包级可见）。 */
    int requireCommissionRateBp(BarBillRecord bill, String roleType) {
        if (commissionRateConfigPort == null) {
            throw ApiException.badRequest("COMMISSION_RATE_CONFIG_UNAVAILABLE",
                    "提成费率配置不可用，无法计提；请先在结算配置中心配置卡座提成费率并复核转正");
        }
        return commissionRateConfigPort.lockedCommissionRateBp(bill.orderId(), bill.merchantId(), roleType);
    }

    // ========================================================================
    // V091 反结：settled→reopened→重结的状态机。需高危权限 + 原因 + 审批；与 T7 日结锁定协同。
    // ========================================================================
    BarBillOperationRecord reopenBill(String billId, BarBillReopenRequest request) {
        BarBillReopenRequest actual = requireRequest(request);
        BarBillRecord bill = repository.findBillById(billId)
                .orElseThrow(() -> ApiException.notFound("BAR_BILL_NOT_FOUND", "账单不存在或已被删除"));
        checkMerchantOwnership(bill.merchantId());
        requireNotAbnormalOrVoid(bill);
        if (!"settled".equals(bill.settlementStatus())) {
            throw ApiException.conflict("BAR_BILL_NOT_REOPENABLE", "只有已结账的账单才能重新打开");
        }
        requireSettleDayUnlocked(bill);
        String reason = requireText(actual.reason(), "reason");
        String requestedBy = authorizationService.currentActor().id();
        String key = requireText(actual.idempotencyKey(), "idempotency_key");
        Instant now = Instant.now();
        BarBillRecord reopened = BarBillRecords.billReopened(bill, requestedBy, reason, now);
        repository.saveBill(reopened);
        // 2c-3 reopen 冲正：把原结算流水标 reversed，使 finance 对账聚合 + analytics 营收聚合排除，
        // 避免反结→重结后原结算与重结算同窗口双计入对账/net。
        // 第十八批 AA 段第 202 条 202-R1（第十八批裁决 39「反结生效时储值部分当场回原卡；现金、POS 等收款记录作废，收银按更正后的账单重新收款」）：
        // 原收款里经储值支付的部分同一事务当场回原卡（任一失败整笔回滚）；其余渠道随下面冲正作废，不挂退款应付。
        receivableLedgerService.refundStoredValueOnReopen(bill);
        // 第十八批裁决 45（「已登记的 500 退款照常由财务付出；反结只把没退的 2500 收款作废，再按更正后的账单重收」）：同第十七批⑤作废，
        // 被反结前已登记退款（含财务未实付的退款应付）占用的收款另记不冲正的留存，只冲正没退的部分；储值上被占用的部分已由退款回卡，上面不再退。
        reverseUnrefundedCollections(bill.id(), refundedNetCent(bill.id()));
        auditEventService.recordSuccess("bar.bill_reopened", "bar.bill.reopen", "bar_bill",
                bill.id(), null, key,
                Map.of("reopen_count", reopened.reopenCount(), "payable_amount_cent", reopened.payableAmountCent()));
        return repository.saveBillOperation(new BarBillOperationRecord(
                "bill_operation_" + billSlug(bill.id() + ":reopen:" + key),
                "reopen",
                bill.id(),
                null,
                null,
                bill.payableAmountCent(),
                reason,
                requestedBy,
                "applied",
                key,
                safeList(actual.evidenceAttachmentIds()),
                billOperationSnapshot(bill, reopened, bill),
                now));
    }

    /**
     * 与 T7 日结锁定协同：若账单结算经营日已纳入锁定日结，冲正收款须走补录审批 → 硬拦截 DAY_CLOSE_LOCKED。
     * 反结与第十六批第 16 条异常账单「作废并冲正」（{@link BarBillAnomalyService}）共用。
     */
    void requireSettleDayUnlocked(BarBillRecord bill) {
        BarBillSettlementRecord latestSettlement = repository.listBillSettlements(bill.id()).stream()
                .reduce((first, second) -> second)
                .orElse(null);
        LocalDate settleDay = businessDays.businessDate(null, bill.barId(),
                latestSettlement != null && latestSettlement.settledAt() != null ? latestSettlement.settledAt() : Instant.now());
        // 第十八批 Z 段第 187 条 187-R1：按账单所属酒吧商户判锁（等于 bar 日结的 scope_id），不按操作人范围。
        if (receivableLedgerService.isBusinessDayLocked(settleDay, bill.merchantId())) {
            throw ApiException.conflict("DAY_CLOSE_LOCKED",
                    "结账营业日 " + settleDay + " 已锁定，请走补录调整流程");
        }
    }

    // ========================================================================
    // V091 小费：向账单追加小费（额/比例之一），计入 payable 与结算（代收，不计低消/提成基数）。
    // ========================================================================
    BarBillRecord addTip(String billId, BarBillTipRequest request) {
        BarBillTipRequest actual = requireRequest(request);
        // 第十八批 AU 段第 282 条 282-R1（PGM:303「两个操作同时发生冲突时，一律以“先处理成功”的那个为准」）：行锁读取账单（同 settleBill），
        // 与结账同时发生时按结账后的账单处理，不把已结账单整行写回未结。
        BarBillRecord bill = repository.findBillByIdForUpdate(billId)
                .orElseThrow(() -> ApiException.notFound("BAR_BILL_NOT_FOUND", "账单不存在或已被删除"));
        checkMerchantOwnership(bill.merchantId());
        if ("settled".equals(bill.settlementStatus()) || "merged".equals(bill.settlementStatus())) {
            // 第十八批 AY 段第 348 条 348-R1（BSM:1079「账单合并称为“合单”，不等同于台位“并台”。」）：副单状态与状态字典同叫「已合并」。
            throw ApiException.conflict("BAR_BILL_NOT_TIPPABLE", "已结账或已合并的账单不能再加小费");
        }
        long tip;
        if (actual.tipAmountCent() != null) {
            tip = positive(actual.tipAmountCent(), "tip_amount_cent");
        } else if (actual.tipRatioBps() != null) {
            int ratioBps = actual.tipRatioBps();
            if (ratioBps <= 0) {
                throw ApiException.badRequest("VALIDATION_FAILED", "小费比例必须大于 0");
            }
            // R-7:按比例小费四舍五入到分(旧整除截断)。
            tip = MoneyRounding.bpsOf(bill.payableAmountCent(), ratioBps);
            if (tip <= 0) {
                throw ApiException.badRequest("VALIDATION_FAILED", "计算出的小费金额必须大于 0");
            }
        } else {
            throw ApiException.badRequest("VALIDATION_FAILED", "小费金额或小费比例必须至少填写一项");
        }
        Instant now = Instant.now();
        long newTip = Math.addExact(bill.tipAmountCent(), tip);
        if (payrollSources != null) payrollSources.recordTip(bill, actual.sourceBillId(), tip, "tip:" + actual.idempotencyKey(), repository);
        BarBillRecord updated = new BarBillRecord(
                bill.id(), bill.billNo(), bill.orderId(), bill.barId(), bill.merchantId(),
                bill.tableId(), bill.reservationId(), bill.subtotalAmountCent(), bill.discountAmountCent(),
                bill.depositDeductAmountCent(), bill.payableAmountCent(), bill.paidAmountCent(),
                bill.currency(), bill.paymentStatus(), bill.settlementStatus(), bill.salesStaffId(),
                bill.salesRoleType(), bill.createdAt(), now,
                bill.reopened(), bill.reopenedByUserId(), bill.reopenedAt(), bill.reopenReason(),
                bill.reopenCount(), newTip);
        BarBillRecord saved = repository.saveBill(updated);
        auditEventService.recordSuccess("bar.bill_tip_added", "bar.bill.tip", "bar_bill",
                bill.id(), null, actual.idempotencyKey(),
                Map.of("tip_amount_cent", tip, "tip_total_cent", newTip));
        return saved;
    }

    /**
     * 第十批 TK-25-R1：退款的商品金额按台组低消进度拆出留款额，返回各原账单留多少；无开台会话归属的不留（沿用全额退）。
     * 第 1107 条（BSM:1065「该笔金额留在本台位账上」）：退哪桌的酒看哪桌的低消；同一桌有几张原账单的先合计再判，从末尾那张往前留。
     */
    private Map<String, Long> minSpendRetained(BarBillRecord bill, List<BarBillAdjustmentRequest.RefundLine> lines, long amountCent) {
        Map<String, Long> goods = new LinkedHashMap<>();
        if (lines.isEmpty()) goods.put(bill.id(), amountCent);
        lines.stream().filter(l -> "goods".equals(l.componentType())).forEach(l -> goods.put(l.sourceBillId(), l.amountCent()));
        Map<String, List<String>> tables = new LinkedHashMap<>();
        goods.keySet().forEach(source -> repository.findBillById(source).map(BarBillRecord::orderId).flatMap(repository::findSessionIdByOrderId)
                .ifPresent(session -> tables.computeIfAbsent(BarMinSpend.rootSessionId(repository, session), key -> new ArrayList<>()).add(source)));
        Map<String, Long> retained = new LinkedHashMap<>();
        tables.forEach((session, sources) -> {
            long refund = sources.stream().mapToLong(goods::get).sum();
            long left = refund - BarMinSpend.refundableCent(BarMinSpend.consumedCent(repository, session),
                    BarMinSpend.thresholdCent(repository, session), refund);
            for (String source : sources.reversed()) {
                long cut = Math.min(left, goods.get(source));
                if (cut > 0) retained.put(source, cut);
                left -= cut;
            }
        });
        return retained;
    }

    /** 留款记录：不动应付、不出金，仍计入低消进度，供后续账单抵用（createBill）。几桌都有留款的各存一行，返回第一行；同一张订单的几份记在同一张账单上，合计成一行。 */
    private BarBillAdjustmentRecord saveMinSpendRetained(BarBillRecord bill, Map<String, Long> retained, long payableCent,
            String reason, String requestedBy, String idempotencyKey, Instant now) {
        Map<String, Long> kept = new LinkedHashMap<>();
        retained.forEach((source, cent) -> kept.merge(ownBillId(bill, repository.findBillById(source).orElse(bill).orderId()), cent, Long::sum));
        return kept.entrySet().stream().map(own -> repository.saveBillAdjustment(new BarBillAdjustmentRecord(
                "bill_adjustment_" + billSlug(own.getKey() + ":min_spend_retained:" + idempotencyKey),
                own.getKey(), "min_spend_retained", own.getValue(), payableCent, payableCent,
                "退款留款（低消）: " + reason, requestedBy, true, "applied", idempotencyKey + ":retained", List.of(), null,
                billAdjustmentSnapshot(bill, payableCent, bill.paymentStatus(), bill.settlementStatus(), null), now, null))).toList().getFirst();
    }

    /** 留款从对应原账单的商品分项扣减（分项合计须等于实际退款额，供薪资退款分项核对）。 */
    private static java.util.List<BarBillAdjustmentRequest.RefundLine> reduceGoodsLines(
            java.util.List<BarBillAdjustmentRequest.RefundLine> lines, Map<String, Long> retained) {
        return lines.stream().map(l -> !"goods".equals(l.componentType()) ? l : new BarBillAdjustmentRequest.RefundLine(
                l.sourceBillId(), l.componentType(), l.amountCent() - retained.getOrDefault(l.sourceBillId(), 0L)))
                .filter(l -> l.amountCent() > 0).toList();
    }

    /**
     * 第十六批第 16 条（ENUM「异常状态的统一出口」）：异常账单只能经主管「更正后恢复」或「作废并冲正」离开，期间不收款、不反结；
     * 作废的账单不再收款（见 {@link BarBillAnomalyService}）。
     */
    private static void requireNotAbnormalOrVoid(BarBillRecord bill) {
        if ("abnormal".equals(bill.paymentStatus())) {
            throw ApiException.conflict("BAR_BILL_ABNORMAL", "账单处于异常，须先由主管处置（更正后恢复或作废并冲正）");
        }
        if ("void".equals(bill.paymentStatus())) {
            throw ApiException.conflict("BAR_BILL_VOIDED", "账单已作废");
        }
    }

    private void checkMerchantOwnership(String resourceMerchantId) {
        Optional<String> scope = authorizationService.currentMerchantScope();
        if (scope.isPresent() && !scope.get().equals(resourceMerchantId)) {
            throw ApiException.forbidden("CROSS_MERCHANT_FORBIDDEN", "无权操作其他商户的数据");
        }
    }

}
