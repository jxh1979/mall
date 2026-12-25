package com.complex.platform.ticketing;

// 文件版本：V0.09

import static com.complex.platform.common.Strings.trimToNull;

import com.complex.platform.access.AccessActor;
import com.complex.platform.access.AccessRepository;
import com.complex.platform.access.AccessUser;
import com.complex.platform.access.AuthorizationService;
import com.complex.platform.common.api.ApiException;
import com.complex.platform.evidence.AuditEventService;
import com.complex.platform.governance.review.SupervisorReviewDecisionRecord;
import com.complex.platform.governance.review.SupervisorReviewEvaluateRequest;
import com.complex.platform.governance.review.SupervisorReviewService;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.PropertyNamingStrategies;
import java.math.BigDecimal;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;
import org.springframework.context.event.EventListener;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * 第十八批 AJ 段 236-R3 跨域组合通票票种规则版本（第十八批裁决 52 ②、裁决 61）。
 *
 * <p>依据：ENUM:32「跨域组合通票的定价与域间结算规则由项目之上的平台权限统一审批」；BSM:754「每次发布时把凑整差额金额及各域分摊数额记入票种规则版本、
 * 发布后不得再改」；PGM:528「发起单据时只需指定该事项的最终审批人，系统按组织层级自动补全从发起人到该最终审批人之间的全部直接上级节点……任一节点驳回则整单
 * 退回起草人」；决策台账第 75 条 18C 对同一原话「项目之上的平台权限」的落法（审批权限＋能看全部项目、不得自批）。
 *
 * <p>现表即当前生效版，草稿版与待审版只存本表；每票种至多 1 份生效＋1 份未结。锁序统一为「复核单→票种行」：审批回写在 approve 锁复核单之后才锁票种行，
 * 其余写由调用方（TicketingService 的 @Transactional 写方法）先锁票种行。
 *
 * <p>第十八批 AS 段 297-R1（第十八批裁决 63「跨域组合通票的派生价、动态价规则也要经项目之上的平台权限审批，并记入票种规则版本。」）：版本另记派生价与动态价
 * 两份清单，随提交审批；获批时草稿版里新建的派生价写入现表、发布的动态价置已发布。297-R3（BSM:576「持授权 U 盘密钥的最高权限本人发起的操作，
 * 不需要经过任何审批。」；第十八批裁决 71）：最高权限本人提交即生效。
 *
 * <p>第十八批 BP 段 300-R1（第十八批裁决 74「要审批也留版本」：与跨域组合通票同一做法，审批人换成该域主管公司的人，提交人不能自批；BSM:1673「影响结算的规则
 * 由各自责任主体在系统中配置、审批和版本化：域内规则由对应域主管公司负责，跨域规则由项目之上的平台权限审批」）：未挂酒吧的域内票（酒吧通票、纯游乐票与纯游乐通票、
 * 演出票）同走本版本，提交时按本版组成分流审批人。
 */
@Service
public class TicketTypeRuleVersionService {

    static final String ACTION_TYPE = "ticket.type.rule.publish";
    static final String OBJECT_TYPE = "ticket_type_rule_version";
    static final String APPROVE_PERMISSION = "ticket.product.publish.approve";
    private static final String MANAGE_PERMISSION = "ticket.product.manage";
    private static final TypeReference<List<TicketTypeRuleVersionView.Entitlement>> ENTITLEMENTS = new TypeReference<>() { };
    private static final TypeReference<List<TicketTypeRuleVersionView.DomainAllocation>> DOMAINS = new TypeReference<>() { };
    private static final TypeReference<List<TicketTypeRuleVersionView.PriceRule>> PRICE_RULES = new TypeReference<>() { };
    private static final TypeReference<List<TicketTypeRuleVersionView.DynamicPricingRule>> DYNAMIC_RULES = new TypeReference<>() { };
    /** 复核单摘要用的人群中文名（PGM:287「界面全中文」；同后台票务策略页派生价人群）。 */
    static final Map<String, String> VARIANT_NAMES = Map.of("member", "会员价", "new_customer", "新人票", "student", "学生票",
            "group", "多人票", "channel", "渠道价");
    /** 复核单摘要用的销售渠道中文名（动态价渠道取值同 TicketPricingService.SALES_CHANNELS，空为全部渠道）。 */
    private static final Map<String, String> CHANNEL_NAMES = Map.of("admin", "后台", "kiosk", "触摸屏一体机", "miniapp", "小程序",
            "app", "客人手机应用", "web", "网页", "channel", "第三方渠道");

    private final JdbcTemplate jdbc;
    private final ObjectMapper json;
    private final TicketingRepository repository;
    private final SupervisorReviewService reviews;
    private final AuditEventService audit;
    private final AuthorizationService auth;
    private final AccessRepository access;
    // 第十八批 BP 段 300-R1：域内票最终审批人须属对应域主管公司（取法同票种写入口域闸）。
    private final TicketTypeWriteScope writeScope;
    // 第十八批 DH 段第 395 条 E1-GC-R5（2026-12-02 GC-Q1「这次都拦」）：通票上架、改票价、活动价套回现表前先试算池不变负（字段注入免改构造点；单测未注入＝不查）。
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    PassPoolFloorPort poolFloor;

    public TicketTypeRuleVersionService(JdbcTemplate jdbc, ObjectMapper json, TicketingRepository repository,
            SupervisorReviewService reviews, AuditEventService audit, AuthorizationService auth, AccessRepository access,
            TicketTypeWriteScope writeScope) {
        this.jdbc = jdbc;
        // 版本里的权益组成与各域分摊按接口同名蛇形键存 JSONB。
        this.json = json.copy().setPropertyNamingStrategy(PropertyNamingStrategies.SNAKE_CASE);
        this.repository = repository;
        this.reviews = reviews;
        this.audit = audit;
        this.auth = auth;
        this.access = access;
        this.writeScope = writeScope;
    }

    static ApiException pendingConflict() {
        return ApiException.conflict("TICKET_RULE_VERSION_PENDING", "这张票的规则已提交审批，须先撤回提交再改");
    }

    /** 锁票种行（调用方事务内持有到提交）：同一票种的改动、提交与审批回写串行。 */
    void lockTicketType(String ticketTypeId) {
        jdbc.query("SELECT 1 FROM ticket_types WHERE id = ? FOR UPDATE", rs -> { }, ticketTypeId);
    }

    Optional<TicketTypeRuleVersionView> findOpen(String ticketTypeId) {
        return jdbc.query("SELECT * FROM ticket_type_rule_versions WHERE ticket_type_id = ? AND status IN ('draft', 'pending_review')",
                this::map, ticketTypeId).stream().findFirst();
    }

    /** 该票种全部版本，新版在前。 */
    List<TicketTypeRuleVersionView> list(String ticketTypeId) {
        return jdbc.query("SELECT * FROM ticket_type_rule_versions WHERE ticket_type_id = ? ORDER BY version_no DESC", this::map, ticketTypeId);
    }

    /** 存进该票种唯一一份未结版本（草稿版）：调用方已持票种锁且未结版本不是待审；没有就建第 N+1 版，有就覆盖内容。 */
    TicketTypeRuleVersionView saveOpen(String ticketTypeId, TicketCatalogService.RuleSnapshot snapshot) {
        String id = writeOpen(ticketTypeId, snapshot, "draft", null);
        audit.recordSuccess("ticket_type.rule_version.draft_saved", MANAGE_PERMISSION, OBJECT_TYPE, id, null, null,
                Map.of("ticket_type_id", ticketTypeId));
        return find(id);
    }

    /**
     * 提交审批：调用方已持票种锁、已跑全部发布闸。最终审批人须持票种规则审批权限（复核策略 specific_role 把关），并在提交人的直接上级链上（审批链补全时把关）；
     * 提交人不得自批（复核时把关）。跨域组合通票的最终审批人须能看全部项目；300-R1 起域内票的最终审批人须属对应域主管公司。
     *
     * <p>297-R3：最高权限本人提交不指定最终审批人、不建复核单，本版立即生效并套回现表（同审批通过）。
     */
    TicketTypeRuleVersionView submit(TicketTypeRecord ticketType, TicketCatalogService.RuleSnapshot snapshot, String reason,
            String finalApproverId, String idempotencyKey) {
        boolean master = auth.isMasterAuthority(auth.currentActor());
        String approver = trimToNull(finalApproverId);
        if (!master) {
            if (approver == null) {
                throw ApiException.badRequest("VALIDATION_FAILED",
                        "须指定最终审批人：域内票填对应域主管公司的审批人，跨域组合通票填项目之上的平台审批人");
            }
            requireApprover(approver, snapshot, ticketType.projectId());
        }
        if (findOpen(ticketType.id()).filter(open -> "pending_review".equals(open.status())).isPresent()) {
            throw pendingConflict();
        }
        String id = writeOpen(ticketType.id(), snapshot, "pending_review", reason);
        TicketTypeRuleVersionView version = find(id);
        if (poolFloor != null) {
            // 第十八批 DP 段第 512 条 512-R1（JDP2-21）：最高权限本人提交即生效，按生效档试（超池直接生效并自动记一份已批准申请）；他人提交只试负池，
            //   超池明细由 pendingPoolOverflow 随提交响应带回（2026-12-10 18DP 控制席判定第 1 点：照样送审）。
            Runnable change = () -> apply(ticketType.id(), version, Instant.now());
            if (master) {
                poolFloor.requireWithinPool("ticket_rule_version", id, null, ticketType.id(), change);
            } else {
                poolFloor.requireNonNegative(null, ticketType.id(), change);
            }
        }
        if (master) {
            // 不建复核单：此前被驳回、退回草稿时保留的复核单号一并清空，最高权限本人提交即生效的版本 review_id 为空。
            jdbc.update("UPDATE ticket_type_rule_versions SET review_id = NULL WHERE id = ?", id);
            apply(ticketType.id(), version, Instant.now());
            audit.recordSuccess("ticket_type.rule_version.approved", APPROVE_PERMISSION, OBJECT_TYPE, id, null, idempotencyKey,
                    Map.of("ticket_type_id", ticketType.id(), "version_no", version.versionNo(), "master_self_initiated", true));
            return find(id);
        }
        SupervisorReviewDecisionRecord review = reviews.evaluate(new SupervisorReviewEvaluateRequest(idempotencyKey + ":review", reason,
                List.of(), ACTION_TYPE, OBJECT_TYPE, id, 0L, summary(ticketType, version), approver, List.of()));
        if (!"pending_review".equals(review.reviewStatus())) {
            throw ApiException.conflict("TICKET_RULE_APPROVAL_REQUIRED", "票种规则须进入审批，不得直接生效");
        }
        jdbc.update("UPDATE ticket_type_rule_versions SET review_id = ? WHERE id = ?", review.reviewId(), id);
        audit.recordSuccess("ticket_type.rule_version.submitted", MANAGE_PERMISSION, OBJECT_TYPE, id, null, idempotencyKey,
                Map.of("ticket_type_id", ticketType.id(), "version_no", version.versionNo(), "review_id", review.reviewId()));
        return find(id);
    }

    /**
     * 撤回（236-R7，第十八批裁决 61）：锁序「复核单→票种行」——待审的先作废复核单（不发决定事件），再锁票种行重读；期间已获批或本无未结版本即 409。
     * 版本置已撤回、理由记撤回理由；现表不变、旧版照卖，再改由现表另起新草稿（版本号续增）。
     */
    TicketTypeRuleVersionView withdraw(String ticketTypeId, String reason) {
        String actor = auth.currentActor().id();
        findOpen(ticketTypeId).filter(open -> "pending_review".equals(open.status()))
                .ifPresent(open -> reviews.cancelPendingReview(open.reviewId(), actor, "票种规则提交已撤回", true));
        lockTicketType(ticketTypeId);
        TicketTypeRuleVersionView open = findOpen(ticketTypeId).orElseThrow(() ->
                ApiException.conflict("TICKET_RULE_VERSION_NOT_OPEN", "这张票没有可撤回的草稿或待审批版本"));
        jdbc.update("UPDATE ticket_type_rule_versions SET status = 'withdrawn', reason = ?, updated_by = ?, updated_at = ? WHERE id = ?",
                reason, actor, Timestamp.from(Instant.now()), open.id());
        return find(open.id());
    }

    /**
     * 审批回写（与 approve 同一事务，复核单已锁）：通过即把原生效版置已被取代、本版生效，并把本版套回现表（三档价、折扣、上架、补插现表没有的绑定、
     * 最低赠酒杯数）——首次发布即上架，已上架的即换成新版；驳回则本版回草稿、保留复核单号，现表不动。不重跑发布闸（提交时已跑，待审期间改动一律 409）。
     */
    @EventListener
    @Transactional
    public void decided(SupervisorReviewDecisionRecord decision) {
        if (!OBJECT_TYPE.equals(decision.objectType()) || !ACTION_TYPE.equals(decision.actionType())
                || !Set.of("approved", "rejected").contains(decision.reviewStatus())) {
            return;
        }
        List<String> types = jdbc.queryForList("SELECT ticket_type_id FROM ticket_type_rule_versions WHERE id = ?", String.class,
                decision.objectId());
        if (types.isEmpty()) {
            return;
        }
        String ticketTypeId = types.getFirst();
        lockTicketType(ticketTypeId);
        TicketTypeRuleVersionView version = find(decision.objectId());
        if (!"pending_review".equals(version.status()) || !Objects.equals(version.reviewId(), decision.reviewId())) {
            return;
        }
        Instant now = Instant.now();
        Timestamp at = Timestamp.from(now);
        Map<String, Object> trail = Map.of("ticket_type_id", ticketTypeId, "version_no", version.versionNo(), "review_id", decision.reviewId());
        if ("rejected".equals(decision.reviewStatus())) {
            jdbc.update("UPDATE ticket_type_rule_versions SET status = 'draft', updated_at = ? WHERE id = ?", at, version.id());
            audit.recordSuccess("ticket_type.rule_version.returned", APPROVE_PERMISSION, OBJECT_TYPE, version.id(), null, null, trail);
            return;
        }
        if (poolFloor != null) {
            // 提交到批准之间配置可能已批：批准前再试一次，不过 409、复核单不批、版本仍待审。
            // 第十八批 DP 段第 512 条 512-R1：按生效档试——超池且超过批准额 409 PASS_POOL_OVERFLOW；裁决人是最高权限本人的直接生效并自动记一份已批准申请。
            poolFloor.requireWithinPool("ticket_rule_version", version.id(), null, ticketTypeId, () -> apply(ticketTypeId, version, now));
        }
        apply(ticketTypeId, version, now);
        audit.recordSuccess("ticket_type.rule_version.approved", APPROVE_PERMISSION, OBJECT_TYPE, version.id(), null, null, trail);
    }

    /**
     * 第十八批 DP 段第 512 条 512-R1（2026-12-10 18DP 控制席判定第 1 点「超池的照样存草案、照样送审，响应里带逐票超池明细」）：该票种待审版本若此刻
     * 套回现表，按生效档试出的超池且超过批准额的逐票明细（负池照报 409）；没有待审版本（只存了草稿版、最高权限本人提交即生效）为空表。
     */
    @Transactional
    public List<PassPoolFloorPort.OverflowLine> pendingPoolOverflow(String ticketTypeId) {
        if (poolFloor == null) {
            return List.of();
        }
        return findOpen(ticketTypeId).filter(open -> "pending_review".equals(open.status()))
                .map(open -> poolFloor.overflows(null, ticketTypeId, () -> apply(ticketTypeId, open, Instant.now())))
                .orElse(List.of());
    }

    /**
     * 本版生效并套回现表（同一事务、票种行已锁）：三档价、折扣、上架、补插现表没有的绑定、最低赠酒杯数；297-R1 另把版本里现表没有的派生价写入现表
     * （已删派生价为软删、行仍在，不会被补回）、把版本里仍是草稿的动态价置已发布。
     */
    void apply(String ticketTypeId, TicketTypeRuleVersionView version, Instant now) {
        Timestamp at = Timestamp.from(now);
        // 部分唯一索引不可延迟：先把原生效版降为已被取代，再把本版升为生效。
        jdbc.update("UPDATE ticket_type_rule_versions SET status = 'superseded', updated_at = ? WHERE ticket_type_id = ? AND status = 'effective'",
                at, ticketTypeId);
        jdbc.update("UPDATE ticket_type_rule_versions SET status = 'effective', decided_at = ?, updated_at = ? WHERE id = ?", at, at, version.id());
        jdbc.update("UPDATE ticket_types SET weekday_price_cent = ?, weekend_price_cent = ?, holiday_price_cent = ?, combo_discount_rate = ?,"
                + " status = 'published', updated_at = ? WHERE id = ?", version.weekdayPriceCent(), version.weekendPriceCent(),
                version.holidayPriceCent(), version.comboDiscountRate(), at, ticketTypeId);
        Set<String> bound = repository.listTicketTypeEntitlements(ticketTypeId).stream()
                .map(TicketTypeEntitlementRecord::id).collect(Collectors.toSet());
        for (TicketTypeRuleVersionView.Entitlement e : version.entitlements()) {
            if (!bound.contains(e.bindingId())) {
                // 绑定时间用版本所记原值，出票顺序不变。
                repository.saveTicketTypeEntitlement(new TicketTypeEntitlementRecord(e.bindingId(), ticketTypeId, e.entitlementTemplateId(),
                        e.quantity(), e.totalTimes(), e.valueAmountCent(), e.effectiveRule(), e.numPeople(), e.componentPriceCent(),
                        e.costBearer(), e.createdAt(), now));
            }
        }
        if (version.minGiftCups() != null) {
            repository.saveGiftFloor(new TicketTypeGiftFloor(ticketTypeId, version.minGiftCups(), version.minGiftCupsLower(),
                    version.minGiftCupsUpper(), version.submittedBy(), now));
        }
        for (TicketTypeRuleVersionView.PriceRule r : version.priceRules()) {
            if (repository.findPriceRuleById(r.id()).isEmpty()) {
                // 建立时间用版本所记原值。
                repository.savePriceRule(new TicketPriceRuleRecord(r.id(), ticketTypeId, r.variantType(), r.priceMode(), r.weekdayPriceCent(),
                        r.weekendPriceCent(), r.holidayPriceCent(), r.discountRate(), r.channelId(), "CNY", "active",
                        r.eligibilityRule() == null ? Map.of() : r.eligibilityRule(), r.createdAt(), now,
                        null, null, "none", null, null, null, r.adjustmentAmountCent(), null, r.minValue(), r.maxValue()));
            }
        }
        for (TicketTypeRuleVersionView.DynamicPricingRule r : version.dynamicPricingRules()) {
            jdbc.update("UPDATE ticket_dynamic_pricing_rules SET status = 'published', updated_at = ? WHERE id = ? AND status = 'draft'", at, r.id());
        }
    }

    /** 未结版本写入（插入或覆盖内容）；提交时另记提交人、时间、理由与票种所属项目（恰属一个项目才填）。 */
    private String writeOpen(String ticketTypeId, TicketCatalogService.RuleSnapshot s, String status, String reason) {
        boolean submitting = "pending_review".equals(status);
        List<String> projects = submitting ? repository.listTicketTypeProjectIds(ticketTypeId) : List.of();
        String id = findOpen(ticketTypeId).map(TicketTypeRuleVersionView::id)
                .orElseGet(() -> "ttrv_" + UUID.randomUUID().toString().replace("-", ""));
        String actor = auth.currentActor().id();
        Timestamp now = Timestamp.from(Instant.now());
        jdbc.update("""
                INSERT INTO ticket_type_rule_versions (id, ticket_type_id, project_id, version_no, status, weekday_price_cent, weekend_price_cent,
                    holiday_price_cent, combo_discount_rate, min_gift_cups, min_gift_cups_lower, min_gift_cups_upper, entitlements,
                    component_total_cent, computed_price_cent, rounding_diff_cent, domain_allocations, price_rules, dynamic_pricing_rules,
                    reason, created_by, updated_by, submitted_by, created_at, updated_at, submitted_at)
                VALUES (?, ?, ?, (SELECT COALESCE(MAX(version_no), 0) + 1 FROM ticket_type_rule_versions WHERE ticket_type_id = ?), ?, ?, ?,
                    ?, ?, ?, ?, ?, ?::jsonb, ?, ?, ?, ?::jsonb, ?::jsonb, ?::jsonb, ?, ?, ?, ?, ?, ?, ?)
                ON CONFLICT (id) DO UPDATE SET project_id = EXCLUDED.project_id, status = EXCLUDED.status,
                    weekday_price_cent = EXCLUDED.weekday_price_cent, weekend_price_cent = EXCLUDED.weekend_price_cent,
                    holiday_price_cent = EXCLUDED.holiday_price_cent, combo_discount_rate = EXCLUDED.combo_discount_rate,
                    min_gift_cups = EXCLUDED.min_gift_cups, min_gift_cups_lower = EXCLUDED.min_gift_cups_lower,
                    min_gift_cups_upper = EXCLUDED.min_gift_cups_upper, entitlements = EXCLUDED.entitlements,
                    component_total_cent = EXCLUDED.component_total_cent, computed_price_cent = EXCLUDED.computed_price_cent,
                    rounding_diff_cent = EXCLUDED.rounding_diff_cent, domain_allocations = EXCLUDED.domain_allocations,
                    price_rules = EXCLUDED.price_rules, dynamic_pricing_rules = EXCLUDED.dynamic_pricing_rules,
                    reason = EXCLUDED.reason, updated_by = EXCLUDED.updated_by, updated_at = EXCLUDED.updated_at,
                    submitted_by = EXCLUDED.submitted_by, submitted_at = EXCLUDED.submitted_at
                """,
                id, ticketTypeId, projects.size() == 1 ? projects.getFirst() : null, ticketTypeId, status,
                s.weekdayPriceCent(), s.weekendPriceCent(), s.holidayPriceCent(), s.comboDiscountRate(),
                s.minGiftCups(), s.minGiftCupsLower(), s.minGiftCupsUpper(), encode(s.entitlements()),
                s.componentTotalCent(), s.computedPriceCent(), s.roundingDiffCent(), encode(s.domainAllocations()),
                encode(s.priceRules()), encode(s.dynamicPricingRules()), reason,
                actor, actor, submitting ? actor : null, now, now, submitting ? now : null);
        return id;
    }

    /**
     * 第十八批 BP 段 300-R1：按本版组成分流——有价权益（各业态价格大于 0）的经营域按主管公司归并后有两个及以上（跨域组合通票，同
     * TicketCatalogService#crossDomain 口径）须项目之上的平台权限；其余（域内票）须对应域主管公司的人，没有有价权益时按全部权益的提供方定。
     */
    private void requireApprover(String approverId, TicketCatalogService.RuleSnapshot snapshot, String projectId) {
        List<TicketTypeRuleVersionView.Entitlement> provided = snapshot.entitlements().stream()
                .filter(e -> e.providerMerchantId() != null).toList();
        List<String> paid = provided.stream().filter(e -> e.componentPriceCent() != null && e.componentPriceCent() > 0L)
                .map(TicketTypeRuleVersionView.Entitlement::providerMerchantId).distinct().toList();
        if (writeScope.crossDomain(paid, projectId)) {
            requirePlatformApprover(approverId);
            return;
        }
        writeScope.requireDomainApprover(approverId, paid.isEmpty()
                ? provided.stream().map(TicketTypeRuleVersionView.Entitlement::providerMerchantId).distinct().toList() : paid, projectId);
    }

    /** 能看全部项目（平台管理员，或经勾了「可以查看全部项目」的角色持有审批权限码）；对同一原话的既有落法见决策台账第 75 条 18C。 */
    private void requirePlatformApprover(String approverId) {
        AccessUser user = access.findUserById(approverId).filter(found -> "active".equals(found.status()))
                .orElseThrow(() -> ApiException.badRequest("VALIDATION_FAILED", "最终审批人不存在或已停用"));
        AccessActor actor = new AccessActor(user.id(), user.username(), user.accountType(), user.organizationId(), user.merchantId(),
                user.status());
        boolean allProjects;
        try {
            allProjects = auth.allowsPlatformScope(actor, APPROVE_PERMISSION);
        } catch (ApiException noProjectScope) {
            allProjects = false; // 本人没有项目归属的账号谈不上能看全部项目
        }
        if (!allProjects) {
            throw ApiException.badRequest("VALIDATION_FAILED",
                    "跨域组合通票的定价与域间结算规则须由项目之上的平台权限审批，最终审批人须能看全部项目");
        }
    }

    /** 复核单摘要（复核单只存这段作理由）：首行发布理由，其后写全本版内容，审批人在主管复核页据此办理。 */
    private static String summary(TicketTypeRecord ticketType, TicketTypeRuleVersionView v) {
        StringBuilder text = new StringBuilder("发布理由：").append(v.reason())
                .append("\n票种：").append(ticketType.ticketName()).append("，第 ").append(v.versionNo()).append(" 版")
                .append("\n平日价 ").append(yuan(v.weekdayPriceCent())).append("，周末价 ").append(yuan(v.weekendPriceCent()))
                .append("，节假日价 ").append(yuan(v.holidayPriceCent()))
                .append("\n各业态价格合计 ").append(yuan(v.componentTotalCent())).append(" × ")
                .append(v.comboDiscountRate().stripTrailingZeros().toPlainString()).append("% 折扣 ＝ 算出 ").append(yuan(v.computedPriceCent()))
                .append("，填的平日价 ").append(yuan(v.weekdayPriceCent())).append("，凑整差额 ").append(yuan(v.roundingDiffCent()));
        for (TicketTypeRuleVersionView.DomainAllocation d : v.domainAllocations()) {
            text.append("\n").append(d.domainName()).append("：业态价格合计 ").append(yuan(d.componentTotalCent()))
                    .append("，折扣分摊 ").append(yuan(d.discountShareCent())).append("，凑整分摊 ").append(yuan(d.roundingShareCent()))
                    .append("，所得 ").append(yuan(d.shareCent()));
        }
        for (TicketTypeRuleVersionView.Entitlement e : v.entitlements()) {
            text.append("\n权益：").append(e.templateName()).append(" · ").append(e.providerMerchantName()).append(" · ")
                    .append(e.quantity()).append(" 份 · 业态价格 ").append(yuan(e.componentPriceCent()));
            if (e.costBearer() != null) {
                text.append(" · ").append(TicketTypeEntitlementRecord.COST_BEARER_PLATFORM_FUNDED.equals(e.costBearer()) ? "平台出资" : "商户让利");
            }
        }
        for (TicketTypeRuleVersionView.PriceRule r : v.priceRules()) {
            text.append("\n派生价：").append(priceRuleText(r));
        }
        for (TicketTypeRuleVersionView.DynamicPricingRule r : v.dynamicPricingRules()) {
            text.append("\n动态价：").append(r.ruleName()).append(" · ").append(r.effectiveFrom()).append("～").append(r.effectiveTo())
                    .append(" · ").append(r.salesChannel() == null ? "全部渠道" : CHANNEL_NAMES.getOrDefault(r.salesChannel(), r.salesChannel()));
            // 第十八批 BP 段 359-R1、359-R3（第十八批裁决 63：动态价规则经审批，审批人须看得到规则的时段与到访当天已售张数条件）。
            String condition = TicketDynamicPricingConditions.describe(r.conditionRule());
            if (!condition.isEmpty()) {
                text.append(" · ").append(condition);
            }
            text.append(" · ").append(adjustment(r));
            if (r.minPriceCent() != null) {
                text.append(" · 最低 ").append(yuan(r.minPriceCent()));
            }
            if (r.maxPriceCent() != null) {
                text.append(" · 最高 ").append(yuan(r.maxPriceCent()));
            }
            text.append(" · 优先级 ").append(r.priority());
        }
        return text.append("\n最低赠酒杯数：").append(v.minGiftCups() == null ? "出厂 1 杯"
                : v.minGiftCups() + " 杯（下限 " + v.minGiftCupsLower() + "，上限 " + v.minGiftCupsUpper() + "）").toString();
    }

    /** 派生价一句「会员价 · 固定价 平日 x 元，周末 x 元，节假日 x 元」；复核单摘要与第十八批 DP 段第 512 条 512-R2 超池审批申请的改动内容共用。 */
    static String priceRuleText(TicketTypeRuleVersionView.PriceRule r) {
        return VARIANT_NAMES.getOrDefault(r.variantType(), r.variantType()) + " · "
                + ("fixed_price".equals(r.priceMode())
                ? "固定价 平日 " + yuan(r.weekdayPriceCent()) + "，周末 " + yuan(r.weekendPriceCent()) + "，节假日 " + yuan(r.holidayPriceCent())
                : "amount_delta".equals(r.priceMode()) // 第十八批 AW 段 338-R1
                ? "按基础价" + (r.adjustmentAmountCent() < 0 ? "减 " : "加 ") + yuan(Math.abs(r.adjustmentAmountCent()))
                : "按基础价 " + r.discountRate().stripTrailingZeros().toPlainString() + "%")
                + (r.minValue() == null ? "" : "（下限 " + bound(r, r.minValue()) + "，上限 " + bound(r, r.maxValue()) + "）") + minPeople(r);
    }

    /** 第 1138 条：多人票价写明满几人可用及其下限、上限；没填过的不写。 */
    private static String minPeople(TicketTypeRuleVersionView.PriceRule r) {
        Map<String, Object> rule = r.eligibilityRule();
        return !"group".equals(r.variantType()) || rule == null || rule.get("min_people") == null ? "" : "，满 " + rule.get("min_people")
                + " 人可用（下限 " + rule.get("min_people_lower") + " 人，上限 " + rule.get("min_people_upper") + " 人）";
    }

    /** 1100-R10：上下限单位跟定价方式，打折是百分数，固定价与加减金额是分。 */
    private static String bound(TicketTypeRuleVersionView.PriceRule r, BigDecimal value) {
        return "derive_from_calendar_price".equals(r.priceMode()) ? value.stripTrailingZeros().toPlainString() + "%" : yuan(value.longValue());
    }

    /** 动态价调整：按比例写「加价/减价 x%」，按固定额写「加价/减价 x 元」，按固定价写「固定价 x 元」（第十八批 AW 段 338-R2）。 */
    private static String adjustment(TicketTypeRuleVersionView.DynamicPricingRule r) {
        if ("fixed_price".equals(r.adjustmentType())) {
            return "固定价 " + yuan(r.adjustmentAmountCent());
        }
        if ("fixed_delta".equals(r.adjustmentType())) {
            long amount = r.adjustmentAmountCent() == null ? 0L : r.adjustmentAmountCent();
            return (amount < 0 ? "减价 " : "加价 ") + yuan(Math.abs(amount));
        }
        BigDecimal rate = r.adjustmentRate() == null ? BigDecimal.ZERO : r.adjustmentRate();
        return (rate.signum() < 0 ? "减价 " : "加价 ") + rate.abs().stripTrailingZeros().toPlainString() + "%";
    }

    static String yuan(Long cent) {
        return cent == null ? "未填" : BigDecimal.valueOf(cent).movePointLeft(2).toPlainString() + " 元";
    }

    TicketTypeRuleVersionView find(String id) {
        return jdbc.query("SELECT * FROM ticket_type_rule_versions WHERE id = ?", this::map, id).getFirst();
    }

    private TicketTypeRuleVersionView map(ResultSet rs, int row) throws SQLException {
        try {
            return new TicketTypeRuleVersionView(rs.getString("id"), rs.getString("ticket_type_id"), rs.getString("project_id"),
                    rs.getInt("version_no"), rs.getString("status"), rs.getObject("weekday_price_cent", Long.class),
                    rs.getObject("weekend_price_cent", Long.class), rs.getObject("holiday_price_cent", Long.class),
                    rs.getBigDecimal("combo_discount_rate"), rs.getObject("min_gift_cups", Integer.class),
                    rs.getObject("min_gift_cups_lower", Integer.class), rs.getObject("min_gift_cups_upper", Integer.class),
                    json.readValue(rs.getString("entitlements"), ENTITLEMENTS), rs.getLong("component_total_cent"),
                    rs.getLong("computed_price_cent"), rs.getObject("rounding_diff_cent", Long.class),
                    json.readValue(rs.getString("domain_allocations"), DOMAINS), json.readValue(rs.getString("price_rules"), PRICE_RULES),
                    json.readValue(rs.getString("dynamic_pricing_rules"), DYNAMIC_RULES), rs.getString("reason"), rs.getString("review_id"),
                    rs.getString("created_by"), rs.getString("updated_by"), rs.getString("submitted_by"), instant(rs, "created_at"),
                    instant(rs, "updated_at"), instant(rs, "submitted_at"), instant(rs, "decided_at"), null);
        } catch (java.io.IOException e) {
            throw new IllegalStateException("票种规则版本内容无法读取", e);
        }
    }

    private String encode(Object value) {
        try {
            return json.writeValueAsString(value);
        } catch (java.io.IOException e) {
            throw new IllegalStateException(e);
        }
    }

    private static Instant instant(ResultSet rs, String column) throws SQLException {
        Timestamp value = rs.getTimestamp(column);
        return value == null ? null : value.toInstant();
    }
}
