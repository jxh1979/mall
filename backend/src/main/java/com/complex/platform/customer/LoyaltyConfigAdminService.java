package com.complex.platform.customer;

// 文件版本：V0.06

import com.complex.platform.access.AuthorizationService;
import com.complex.platform.common.ConfigDraftSaved;
import com.complex.platform.common.ParameterBounds;
import com.complex.platform.common.api.ApiException;
import com.complex.platform.common.api.PageResponse;
import com.complex.platform.customer.dto.BirthdayRuleConfigRequest;
import com.complex.platform.customer.dto.CheckInTierConfigRequest;
import com.complex.platform.customer.dto.MemberLevelConfigRequest;
import com.complex.platform.evidence.AuditDisplayNames;
import com.complex.platform.evidence.AuditEventService;
import com.complex.platform.evidence.ConfigVersionRow;
import com.complex.platform.settlement.SettlementConfigScheduledActivationService;
import java.time.LocalDate;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.Collectors;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import static com.complex.platform.common.Strings.requireText;

/**
 * 会员忠诚度运营配置后台管理（会员忠诚度 PRD §3/§6）：会员等级档位/门槛/倍率、连续签到阶梯、生日加倍规则。
 * 查看需 customer.loyalty.view，维护需 customer.loyalty.manage（high, V089）。
 * 底层库/仓储已就绪（{@link CustomerRepository#saveMemberLevel} 等 + V089 表与 CHECK 约束）；本服务只补齐配置写路径。
 *
 * <p>第十八批第 12 条：会员等级档位（BSM L820「客人在全国任一项目的消费均计入」、L821「全国平台统一规定」，ENUM L70/L72，
 * DEC-R3-2026-08-04-35）与生日加倍规则（BSM L831 / ENUM L87「全国平台统一规定，不按项目分别配置」，DEC-R8-97-13）全平台一套：
 * 不带 project_id，写入须有全国范围授权（平台管理员或勾了「可以查看全部项目」的角色，{@link AuthorizationService#allowsPlatformScope}）。</p>
 *
 * <p>连续签到阶梯：有全国范围授权的不带 project_id 就写全平台档位（签到发奖只取全平台档位）。带了的仍按综合体，与
 * {@link CustomerPointsRuleAdminService} 同口径，项目级管理员一律绑定其 token scope（覆盖请求体 project_id，写路径不信任请求体）。</p>
 *
 * <p>第 1136 条 1136-R4（BSM:521「每次改动生成新版本，必须填写生效起始日期，并先存为草案、经高敏权限“转正”审批通过后按指定日期生效，不即改即生效」）：保存只落草案，
 * 另一人在结算配置中心转正后按生效起始日期起用，旧版本留库；最高权限本人提交即转正。范围按自然键认：等级按编码、签到按综合体与天数、生日规则全国只一份，
 * 同范围再提交就是新版本。没有停用：会员固定六个等级（BSM:820），某一档签到不想单独送就填成和前一档一样、第一档填 0。</p>
 */
@Service
public class LoyaltyConfigAdminService {

    private static final String VIEW = "customer.loyalty.view";
    private static final String MANAGE = "customer.loyalty.manage";
    private static final String BT_LEVEL = "customer_member_level";
    private static final String BT_TIER = "customer_check_in_tier";
    private static final String BT_BIRTHDAY = "customer_birthday_rule";

    /** BSM:820「会员共六个等级」；BSM:521「增加或删减一类必须先经批准写入三份 HTML，不得在后台自行增删」。 */
    private static final int MEMBER_LEVELS = 6;

    // 允许值对齐 V089 DB CHECK，服务层前置挡下非法枚举返回 400，避免裸 DB 约束违例 500。
    private static final Set<String> BIRTHDAY_WINDOWS = Set.of("birthday_day", "birthday_month");

    private final CustomerRepository repository;
    private final AuthorizationService authorizationService;
    private final AuditEventService auditEventService;
    private final SettlementConfigScheduledActivationService scheduledActivation;
    private final MemberLevelMultipliers multipliers;
    private final ApplicationEventPublisher events;
    private final AuditDisplayNames displayNames;

    public LoyaltyConfigAdminService(
            CustomerRepository repository,
            AuthorizationService authorizationService,
            AuditEventService auditEventService,
            SettlementConfigScheduledActivationService scheduledActivation,
            MemberLevelMultipliers multipliers,
            ApplicationEventPublisher events,
            AuditDisplayNames displayNames) {
        this.repository = repository;
        this.authorizationService = authorizationService;
        this.auditEventService = auditEventService;
        this.scheduledActivation = scheduledActivation;
        this.multipliers = multipliers;
        this.events = events;
        this.displayNames = displayNames;
    }

    // ---- 会员等级 ----

    public PageResponse<ConfigVersionRow<CustomerMemberLevelRecord>> listMemberLevels() {
        authorizationService.requirePermission(VIEW);
        List<CustomerMemberLevelRecord> items = repository.listAllMemberLevels();
        auditEventService.recordSuccess("customer.member_level.listed", VIEW, BT_LEVEL, "list",
                null, null, Map.of("count", items.size()));
        return page(items, row -> row.isDraft() ? row.updatedBy() : null);
    }

    @Transactional
    public CustomerMemberLevelRecord saveMemberLevel(MemberLevelConfigRequest request) {
        authorizationService.requirePermission(MANAGE);
        try {
            requireNationwide("会员等级全平台统一，须有全国范围授权");
            MemberLevelConfigRequest r = require(request);
            String levelCode = requireText(r.levelCode(), "level_code");
            Set<String> codes = repository.listAllMemberLevels().stream().map(CustomerMemberLevelRecord::levelCode).collect(Collectors.toSet());
            if (codes.size() >= MEMBER_LEVELS && !codes.contains(levelCode)) {
                throw ApiException.badRequest("VALIDATION_FAILED", "会员固定六个等级，不能再加");
            }
            CustomerMemberLevelRecord level = new CustomerMemberLevelRecord(
                    "member_level_" + UUID.randomUUID(),
                    levelCode,
                    requireText(r.levelName(), "level_name"),
                    (int) requireMin(r.levelRank(), 0, "level_rank"),
                    requireMinLong(r.upgradeThreshold(), 0, "upgrade_threshold"),
                    r.minUpgradeThreshold(),
                    r.maxUpgradeThreshold(),
                    (int) requireMin(r.pointMultiplierBasisPoints(), 1, "point_multiplier_basis_points"),
                    r.minPointMultiplierBasisPoints(),
                    r.maxPointMultiplierBasisPoints(),
                    scheduledActivation.requireNotBeforeToday(r.effectiveFrom(), null, null),
                    "active",
                    true,
                    authorizationService.currentActor().id(),
                    null,
                    null);
            ParameterBounds.require("升级门槛（成长值）", 0, level.minUpgradeThreshold(), level.upgradeThreshold(), level.maxUpgradeThreshold(), null);
            ParameterBounds.require("积分倍率（万分比）", 1, level.minPointMultiplierBasisPoints(), level.pointMultiplierBasisPoints(),
                    level.maxPointMultiplierBasisPoints(), null);
            multipliers.requireAscendingOnSubmit(levelCode, level.levelName(), level.levelRank(), level.pointMultiplierBasisPoints(), level.effectiveFrom());
            CustomerMemberLevelRecord saved = repository.saveMemberLevel(level);
            auditEventService.recordSuccess("customer.member_level.saved", MANAGE, BT_LEVEL, saved.id(),
                    null, null, trail("level_code", saved.levelCode(), "upgrade_threshold", saved.upgradeThreshold(),
                            "min_upgrade_threshold", saved.minUpgradeThreshold(), "max_upgrade_threshold", saved.maxUpgradeThreshold(),
                            "point_multiplier_basis_points", saved.pointMultiplierBasisPoints(),
                            "min_point_multiplier_basis_points", saved.minPointMultiplierBasisPoints(),
                            "max_point_multiplier_basis_points", saved.maxPointMultiplierBasisPoints(),
                            "effective_from", saved.effectiveFrom().toString()));
            events.publishEvent(new ConfigDraftSaved("member_level", saved.id()));
            return repository.listAllMemberLevels().stream().filter(row -> row.id().equals(saved.id())).findFirst().orElseThrow();
        } catch (ApiException e) {
            auditEventService.recordFailure("customer.member_level.save_failed", MANAGE, BT_LEVEL,
                    request == null ? "unknown" : String.valueOf(request.levelCode()), null, null, e.code());
            throw e;
        }
    }

    // ---- 连续签到阶梯 ----

    public PageResponse<ConfigVersionRow<CustomerCheckInTierRecord>> listCheckInTiers(String requestedProjectId) {
        authorizationService.requirePermission(VIEW);
        List<CustomerCheckInTierRecord> items = repository.listCheckInTiersByProject(resolveReadProjectId(requestedProjectId));
        auditEventService.recordSuccess("customer.check_in_tier.listed", VIEW, BT_TIER, "list",
                null, null, Map.of("count", items.size()));
        return page(items, row -> row.isDraft() ? row.updatedBy() : null);
    }

    @Transactional
    public CustomerCheckInTierRecord saveCheckInTier(CheckInTierConfigRequest request) {
        authorizationService.requirePermission(MANAGE);
        try {
            CheckInTierConfigRequest r = require(request);
            String projectId = resolveWriteProjectId(r.projectId());
            CustomerCheckInTierRecord tier = new CustomerCheckInTierRecord(
                    "check_in_tier_" + UUID.randomUUID(),
                    projectId,
                    (int) requireMin(r.streakDays(), 1, "streak_days"),
                    requireMinLong(r.awardPoints(), 0, "award_points"),
                    r.minAwardPoints(),
                    r.maxAwardPoints(),
                    scheduledActivation.requireNotBeforeToday(r.effectiveFrom(), projectId, null),
                    "active",
                    true,
                    authorizationService.currentActor().id(),
                    null,
                    null);
            ParameterBounds.require("签到奖励（积分）", 0, tier.minAwardPoints(), tier.awardPoints(), tier.maxAwardPoints(), null);
            CustomerCheckInTierRecord saved = repository.saveCheckInTier(tier);
            auditEventService.recordSuccess("customer.check_in_tier.saved", MANAGE, BT_TIER, saved.id(),
                    null, null, trail("project_id", projectId, "streak_days", saved.streakDays(), "award_points", saved.awardPoints(),
                            "min_award_points", saved.minAwardPoints(), "max_award_points", saved.maxAwardPoints(),
                            "effective_from", saved.effectiveFrom().toString()));
            events.publishEvent(new ConfigDraftSaved("check_in_tier", saved.id()));
            return repository.listCheckInTiersByProject(projectId).stream().filter(row -> row.id().equals(saved.id())).findFirst().orElseThrow();
        } catch (ApiException e) {
            auditEventService.recordFailure("customer.check_in_tier.save_failed", MANAGE, BT_TIER,
                    request == null ? "unknown" : String.valueOf(request.streakDays()), null, null, e.code());
            throw e;
        }
    }

    // ---- 生日加倍规则 ----

    public PageResponse<ConfigVersionRow<CustomerBirthdayRuleRecord>> listBirthdayRules() {
        authorizationService.requirePermission(VIEW);
        List<CustomerBirthdayRuleRecord> items = repository.listAllBirthdayRules();
        auditEventService.recordSuccess("customer.birthday_rule.listed", VIEW, BT_BIRTHDAY, "list",
                null, null, Map.of("count", items.size()));
        return page(items, row -> row.isDraft() ? row.updatedBy() : null);
    }

    @Transactional
    public CustomerBirthdayRuleRecord saveBirthdayRule(BirthdayRuleConfigRequest request) {
        authorizationService.requirePermission(MANAGE);
        try {
            requireNationwide("生日加倍规则全平台统一，须有全国范围授权");
            BirthdayRuleConfigRequest r = require(request);
            CustomerBirthdayRuleRecord rule = new CustomerBirthdayRuleRecord(
                    "birthday_rule_" + UUID.randomUUID(),
                    requireText(r.ruleName(), "rule_name"),
                    requireEnum(r.windowType(), BIRTHDAY_WINDOWS, "window_type"),
                    (int) requireMin(r.multiplierBasisPoints(), 10001, "multiplier_basis_points"),
                    r.minMultiplierBasisPoints(),
                    r.maxMultiplierBasisPoints(),
                    scheduledActivation.requireNotBeforeToday(r.effectiveFrom(), null, null),
                    "active",
                    true,
                    authorizationService.currentActor().id(),
                    null,
                    null);
            ParameterBounds.require("生日倍率（万分比）", 10001, rule.minMultiplierBasisPoints(), rule.multiplierBasisPoints(), rule.maxMultiplierBasisPoints(), null);
            CustomerBirthdayRuleRecord saved = repository.saveBirthdayRule(rule);
            auditEventService.recordSuccess("customer.birthday_rule.saved", MANAGE, BT_BIRTHDAY, saved.id(),
                    null, null, trail("window_type", saved.windowType(), "multiplier_basis_points", saved.multiplierBasisPoints(),
                            "min_multiplier_basis_points", saved.minMultiplierBasisPoints(), "max_multiplier_basis_points", saved.maxMultiplierBasisPoints(),
                            "effective_from", saved.effectiveFrom().toString()));
            events.publishEvent(new ConfigDraftSaved("birthday_rule", saved.id()));
            return repository.listAllBirthdayRules().stream().filter(row -> row.id().equals(saved.id())).findFirst().orElseThrow();
        } catch (ApiException e) {
            auditEventService.recordFailure("customer.birthday_rule.save_failed", MANAGE, BT_BIRTHDAY,
                    request == null ? "unknown" : String.valueOf(request.ruleName()), null, null, e.code());
            throw e;
        }
    }

    // ---- 共用私有工具 ----

    /**
     * 读路径 project_id：平台管理员用请求参数（可空=看平台缺省行）；其余带了且在 customer.loyalty.view 可触及范围内的用它
     * （18E（第 19 条 19-R2），治理地图第 659 行），否则本人项目；本人项目也不在该码可触及范围内的 403（见 reachableOrOwn）。
     */
    private String resolveReadProjectId(String requestedProjectId) {
        return authorizationService.currentProjectScopeQuietly()
                .map(own -> reachableOrOwn(requestedProjectId, VIEW, own))
                .orElse(requestedProjectId);
    }

    private String reachableOrOwn(String requestedProjectId, String code, String own) {
        String requested = requestedProjectId == null || requestedProjectId.isBlank() ? null : requestedProjectId.trim();
        var reach = authorizationService.projectReach(authorizationService.currentActor(), code);
        if (requested != null && !requested.equals(own) && reach.covers(requested)) {
            return requested;
        }
        // 18E 复核：该码只经勾选别的项目的角色持有时本人项目也碰不到（治理地图第 659 行「逐个勾选的只能查看被选中的项目」），不回退本人项目。
        if (!reach.covers(own)) {
            throw ApiException.forbidden("PROJECT_SCOPE_MISMATCH", "无权访问该项目的数据");
        }
        return own;
    }

    /** 全平台一套的配置（会员等级、生日加倍规则）：须有全国范围授权；只到本人项目或逐个勾选项目的账号不能写。 */
    private void requireNationwide(String message) {
        if (!authorizationService.allowsPlatformScope(authorizationService.currentActor(), MANAGE)) {
            throw ApiException.forbidden("FORBIDDEN", message);
        }
    }

    /** 写路径 project_id：没带且有全国范围授权的为空＝全平台档位；平台管理员带了用它；其余带了且在 customer.loyalty.manage 可触及范围内的用它（18E（第 19 条 19-R2）），否则本人项目；本人项目也不可触及的 403。 */
    private String resolveWriteProjectId(String requestedProjectId) {
        if ((requestedProjectId == null || requestedProjectId.isBlank())
                && authorizationService.allowsPlatformScope(authorizationService.currentActor(), MANAGE)) {
            return null;
        }
        Optional<String> scope = authorizationService.currentProjectScopeQuietly();
        return scope.map(own -> reachableOrOwn(requestedProjectId, MANAGE, own))
                .orElseGet(() -> requireText(requestedProjectId, "project_id"));
    }

    private <T> PageResponse<ConfigVersionRow<T>> page(List<T> items, Function<T, String> drafter) {
        return new PageResponse<>(ConfigVersionRow.of(items, drafter, displayNames), 1, Math.max(items.size(), 1), items.size());
    }

    private <T> T require(T request) {
        if (request == null) {
            throw ApiException.badRequest("VALIDATION_FAILED", "请求内容不能为空");
        }
        return request;
    }

    /** 操作记录的键值，空的不记（全平台档位没有综合体）。 */
    private static Map<String, Object> trail(Object... pairs) {
        Map<String, Object> trail = new LinkedHashMap<>();
        for (int i = 0; i < pairs.length; i += 2) {
            if (pairs[i + 1] != null) {
                trail.put((String) pairs[i], pairs[i + 1]);
            }
        }
        return trail;
    }

    private long requireMin(Integer value, int min, String field) {
        if (value == null || value < min) {
            throw ApiException.badRequest("VALIDATION_FAILED", field + " 必须大于等于 " + min);
        }
        return value;
    }

    private long requireMinLong(Long value, long min, String field) {
        if (value == null || value < min) {
            throw ApiException.badRequest("VALIDATION_FAILED", field + " 必须大于等于 " + min);
        }
        return value;
    }

    private String requireEnum(String value, Set<String> allowed, String field) {
        String v = requireText(value, field);
        if (!allowed.contains(v)) {
            throw ApiException.badRequest("VALIDATION_FAILED", field + " 必须为以下之一：" + allowed);
        }
        return v;
    }
}
