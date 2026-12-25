package com.complex.platform.bar;

// 文件版本：V0.01

import static com.complex.platform.bar.BarBillRecords.billAdjustmentSnapshot;
import static com.complex.platform.bar.BarBillRecords.billSlug;
import static com.complex.platform.bar.BarBillRecords.billWithAmounts;
import static com.complex.platform.bar.BarUnpaidCloseTodoService.money;
import static com.complex.platform.bar.BarValidation.safeList;
import static com.complex.platform.bar.BarValidation.trimToNull;

import com.complex.platform.access.AccessActor;
import com.complex.platform.access.AuthorizationService;
import com.complex.platform.access.staff.JdbcStaffRepository;
import com.complex.platform.common.api.ApiException;
import com.complex.platform.common.money.MoneyRounding;
import com.complex.platform.evidence.AuditEventService;
import com.complex.platform.evidence.AuditedOperation;
import com.complex.platform.evidence.AuditedOperationExecutor;
import com.complex.platform.gate.GuardedAction;
import com.complex.platform.governance.MerchantOwnerAccounts;
import com.complex.platform.governance.TicketPrincipalReview;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * 第 1122 条（BSM:1070「现场打折，由店长、主理人、营销负责人、夜班值班经理、娱乐平台公司负责人、项目负责人及更高层级当场给予」「现场打折按整单执行」
 * 「让利一律由该商户自行承担」）：整单打折、改折、撤销。只减账单应付，不生成平台补贴；提成在结账时按折后算。
 */
@Service
public class BarOnSiteDiscountService {

    private static final String PERMISSION = "bar.bill.on_site_discount";
    private static final String STORE_MANAGER = "bar.bill.hang_escalation";
    private static final AuditedOperation VIEW_OPTIONS = AuditedOperation.of("bar.discount_options.viewed", "bar.discount_options.view_failed",
            "bar.order.view", "bar_bill");
    private static final int FULL_PRICE_BPS = 10_000;

    /**
     * 收银台打折前看的；没有打折岗位的只有 allowed＝false，其余为空。lockedReason 是现在不能改的原因；
     * retainedDiscountCent 是留款那部分在别的账单上已经打掉的，整单打折时不重复减。
     */
    public record Options(boolean allowed, Integer lowestRatioBps, Long goodsAmountCent, Long onSiteDiscountCent, Long retainedDiscountCent,
            Long remainingDiscountCent, List<String> reasonCategories, String lockedReason) {
    }

    /** 本人凭哪个岗位打折、最低能打到几折。 */
    private record Giver(BarDiscountRules.Rule rule, String position, int lowestBps) {
    }

    private final BarRepository repository;
    private final BarBillingService billing;
    private final BarDiscountRules rules;
    private final AuthorizationService authorization;
    private final MerchantOwnerAccounts owners;
    private final JdbcStaffRepository staff;
    private final TicketPrincipalReview platformHeads;
    private final BarOperationExecutor executor;
    private final AuditedOperationExecutor operations;
    private final AuditEventService audit;
    private final JdbcTemplate jdbc;

    public BarOnSiteDiscountService(BarRepository repository, BarBillingService billing, BarDiscountRules rules, AuthorizationService authorization,
            MerchantOwnerAccounts owners, JdbcStaffRepository staff, TicketPrincipalReview platformHeads, BarOperationExecutor executor,
            AuditedOperationExecutor operations, AuditEventService audit, JdbcTemplate jdbc) {
        this.repository = repository;
        this.billing = billing;
        this.rules = rules;
        this.authorization = authorization;
        this.owners = owners;
        this.staff = staff;
        this.platformHeads = platformHeads;
        this.executor = executor;
        this.operations = operations;
        this.audit = audit;
        this.jdbc = jdbc;
    }

    public Options options(String billId) {
        return operations.readSingle(VIEW_OPTIONS, () -> {
            BarBillRecord bill = found(repository.findBillById(billId));
            Giver giver = giver(bill).orElse(null);
            if (giver == null) {
                return new Options(false, null, null, null, null, null, null, null);
            }
            BarBillStanding standing = BarBillStanding.of(billing, bill);
            long given = given(bill, standing);
            long remaining = Math.min(standing.floorRoom(giver.rule().floorBps()), Math.min(standing.discountAt(giver.lowestBps()) - given,
                    bill.payableAmountCent() - bill.paidAmountCent()));
            String locked = null;
            try {
                requireOpen(bill, given);
            } catch (ApiException refused) {
                locked = refused.getMessage();
            }
            return new Options(true, giver.lowestBps(), standing.goods(), Math.max(0L, given), standing.borrowed() + standing.lent(),
                    Math.max(0L, remaining), giver.rule().reasonCategories(), locked);
        }, ignored -> billId);
    }

    /** 留款里当初优惠掉、客人没付的：keptCent 是这张收款账单名下留款的，applied 是它抵用的每一笔（调整记录编号）的；积分、成长值按客人实付算。 */
    public record RetainedDiscounts(long keptCent, Map<String, Long> applied) {
    }

    public RetainedDiscounts retainedDiscounts(String billId) {
        BarBillRecord bill = found(repository.findBillById(billId));
        return new RetainedDiscounts(BarBillStanding.of(billing, bill).kept() - BarBillStanding.keptPaid(billing, bill), BarBillStanding.borrowedBy(billing, bill));
    }

    @GuardedAction(capability = "bar.bill.adjust")
    @Transactional
    public BarBillAdjustmentRecord apply(String billId, BarBillAdjustmentRequest request) {
        // 岗位闸在幂等前面：没有岗位的人拿别人用过的幂等键重放也要拒。
        Giver giver = operations.recordingFailure(BarWriteOperation.APPLY_BILL_ADJUSTMENT.failureEvent(), PERMISSION, "bar_bill", billId,
                request.idempotencyKey(), () -> {
                    Giver allowed = giver(found(repository.findBillById(billId))).orElseThrow(() -> ApiException.forbidden("BAR_DISCOUNT_POSITION_REQUIRED",
                            "现场打折只能由本店店长、主理人、营销负责人、当班的夜班值班经理、娱乐平台公司负责人、项目负责人及以上给"));
                    // 靠权限码认的岗位可能只授了一次：打成一次扣一次，打不成随请求回滚（PGM:662）。
                    switch (allowed.position()) {
                        case "store_manager" -> authorization.requirePermission(STORE_MANAGER);
                        case "marketing_head", "project_head_or_above" -> authorization.requirePermission(PERMISSION);
                        default -> { }
                    }
                    return allowed;
                });
        return executor.executeWrite("adjustBarBill:" + billId, request.idempotencyKey(), request, BarBillAdjustmentRecord.class,
                BarWriteOperation.APPLY_BILL_ADJUSTMENT, () -> discount(billId, request, giver));
    }

    private BarBillAdjustmentRecord discount(String billId, BarBillAdjustmentRequest request, Giver giver) {
        Integer ratio = request.payableRatioBps();
        if (ratio == null || ratio < 1 || ratio > FULL_PRICE_BPS) {
            throw ApiException.badRequest("VALIDATION_FAILED", "payable_ratio_bps is invalid");
        }
        if (request.amountCent() != null) {
            throw ApiException.badRequest("VALIDATION_FAILED", "现场打折只选打几折，不填金额");
        }
        String category = trimToNull(request.reasonCategory());
        if (category == null ? ratio < FULL_PRICE_BPS : !giver.rule().reasonCategories().contains(category)) {
            throw ApiException.badRequest("VALIDATION_FAILED", "请选择打折原因：" + String.join("、", giver.rule().reasonCategories()));
        }
        String reason = Stream.of(category, trimToNull(request.reason())).filter(Objects::nonNull).collect(Collectors.joining("："));
        if (reason.length() > 500) {
            throw ApiException.badRequest("VALIDATION_FAILED", "打折说明太长，请写短一些");
        }
        BarBillRecord bill = found(repository.findBillByIdForUpdate(billId));
        BarBillStanding standing = BarBillStanding.of(billing, bill);
        long given = given(bill, standing);
        requireOpen(bill, given);
        if (ratio < giver.lowestBps()) {
            throw ApiException.conflict("BAR_DISCOUNT_BELOW_POSITION", "您最低只能打 " + folds(giver.lowestBps()) + " 折");
        }
        long more = standing.discountAt(ratio) - given;
        if (more == 0L) {
            throw ApiException.badRequest("VALIDATION_FAILED", "折扣没有变化");
        }
        long room = standing.floorRoom(giver.rule().floorBps());
        if (more > room) {
            throw ApiException.conflict("BAR_DISCOUNT_BELOW_FLOOR",
                    "连同用过的券和留款里打过的折，最低只能打 " + folds(giver.rule().floorBps()) + " 折，最多还能减 " + money(room));
        }
        long unpaid = bill.payableAmountCent() - bill.paidAmountCent();
        if (more > unpaid) {
            throw ApiException.conflict("BAR_BILL_NOT_ADJUSTABLE", "还没付的只有 " + money(unpaid) + "，不够减");
        }
        long after = bill.payableAmountCent() - more;
        String type = more > 0 ? "on_site_discount" : "on_site_discount_reversal";
        String key = request.idempotencyKey();
        String actor = authorization.currentActor().id();
        Instant now = Instant.now();
        Map<String, Object> details = new LinkedHashMap<>();
        details.put("bar_id", bill.barId());
        details.put("position", giver.position());
        details.put("reason_category", category);
        details.put("payable_ratio_bps", ratio);
        details.put("floor_bps", standing.seated() ? giver.rule().floorBps() : null);
        details.put("rule_id", giver.rule().id());
        details.put("goods_amount_cent", standing.goods());
        details.put("internal_cost_cent", billing.goodsCost(bill));
        details.put("responsible_user_id", actor);
        details.put("approved_by", actor);
        BarBillStanding.spread(billing, bill, more);
        String snapshot = billAdjustmentSnapshot(bill, after, bill.paymentStatus(), bill.settlementStatus(), null);
        repository.saveBill(billWithAmounts(bill, bill.subtotalAmountCent(), bill.discountAmountCent() + more, bill.depositDeductAmountCent(), after,
                bill.paidAmountCent(), bill.paymentStatus(), bill.settlementStatus(), now));
        BarBillAdjustmentRecord saved = repository.saveBillAdjustment(new BarBillAdjustmentRecord(
                "bill_adjustment_" + billSlug(bill.id() + ":on_site_discount:" + key), bill.id(), type, Math.abs(more), bill.payableAmountCent(), after,
                reason.isEmpty() ? "撤销现场打折" : reason, actor, false, "applied", key, safeList(request.evidenceAttachmentIds()), null,
                snapshot.substring(0, snapshot.length() - 1) + "," + BarBillingService.JSON.valueToTree(details).toString().substring(1), now, null));
        details.put("adjustment_type", type);
        details.put("amount_cent", Math.abs(more));
        details.values().removeIf(Objects::isNull);
        audit.recordSuccess("bar.bill_on_site_discounted", PERMISSION, "bar_bill", bill.id(), null, key, details);
        return saved;
    }

    /** 几个岗位都占的，按能打得最低的那个算；一样低的先用不靠权限码认的，省下只授了一次的。 */
    private Optional<Giver> giver(BarBillRecord bill) {
        BarDiscountRules.Rule rule = rules.rule(bill);
        AccessActor actor = authorization.currentActor();
        if (authorization.isMasterAuthority(actor)) {
            return Optional.of(new Giver(rule, "project_head_or_above", rule.floorBps()));
        }
        return positions(actor, bill.merchantId(), rules.project(bill)).stream()
                .map(position -> new Giver(rule, position, rule.positionFloors().get(position))).min(Comparator.comparingInt(Giver::lowestBps));
    }

    private List<String> positions(AccessActor actor, String bar, String project) {
        Instant now = Instant.now();
        boolean own = bar.equals(actor.merchantId());
        List<String> held = new ArrayList<>();
        if (owners.isOwnerOf(actor.id(), bar, now)) {
            held.add("owner");
        }
        if (project != null && staff.findCurrentNightDuty(actor.id(), project, now).isPresent()) {
            held.add("night_duty_manager");
        }
        if (platformHeads.eligible(bar, "bar.bill_on_site_discount", actor.id(), "customer.blacklist.approve", 0)) {
            held.add("entertainment_company_head");
        }
        if (own && authorization.currentActorHasPermission(STORE_MANAGER)) {
            held.add("store_manager");
        }
        if (authorization.currentActorHasPermission(PERMISSION)) {
            if (own) {
                held.add("marketing_head");
            } else if (actor.merchantId() == null && authorization.projectReach(actor, PERMISSION).covers(project)) {
                held.add("project_head_or_above");
            }
        }
        return held;
    }

    /** 收过款的账单，打过的折不能再动，否则已付的钱对不上哪次折扣。 */
    private void requireOpen(BarBillRecord bill, long given) {
        BarBillingService.requireNotAbnormalOrVoid(bill);
        String why = switch (bill.settlementStatus()) {
            case "settled" -> "账单已结清，要改折扣请先反结";
            case "merged" -> "账单已并入别的账单，请到收款的那张上打折";
            case "receivable" -> "账单已挂账，不能再打折";
            default -> !jdbc.queryForList("SELECT 1 FROM bar_order_suspensions WHERE (order_id = ? OR bill_id = ?) AND status <> 'settled'",
                    bill.orderId(), bill.id()).isEmpty() ? "挂单还没处理完，不能打折" : null;
        };
        if (why != null) {
            throw ApiException.conflict("BAR_BILL_NOT_ADJUSTABLE", why);
        }
        if (bill.paidAmountCent() > 0 && given > 0) {
            throw ApiException.conflict("BAR_DISCOUNT_LOCKED", "已收过款，打折已锁定；要改请先结清、反结后再改");
        }
    }

    /**
     * 账单上现有的现场折扣：优惠去掉用券抵的那份；退货把留款里带来的优惠也带走了的是负数。不按打折记录合计：拆出来的账单带着折扣，却没有自己的打折记录。
     * shortcut: 用过券、反结后再拆的账单，拆出去的那张认不出哪部分是券抵的，都当现场折扣；要分清得在拆单时把券抵额一起拆过去。
     */
    private long given(BarBillRecord bill, BarBillStanding standing) {
        if (standing.left() <= 0L) {
            return standing.left();
        }
        long coupons = BarMinSpend.family(repository, bill.id()).stream().mapToLong(id -> jdbc.queryForObject(
                "SELECT COALESCE(sum(deduction_amount_cent), 0) FROM voucher_redemption_records WHERE bill_type = 'bar_bill' AND bill_id = ?", Long.class, id)).sum();
        return Math.max(0L, standing.left() - MoneyRounding.prorate(coupons, standing.left(), bill.discountAmountCent()));
    }

    private static String folds(int bps) {
        return BigDecimal.valueOf(bps, 3).stripTrailingZeros().toPlainString();
    }

    private static BarBillRecord found(Optional<BarBillRecord> bill) {
        return bill.orElseThrow(() -> ApiException.notFound("BAR_BILL_NOT_FOUND", "账单不存在或已被删除"));
    }
}
