package com.complex.platform.settlement;

// 文件版本：V0.18

import static com.complex.platform.common.Strings.requireText;
import static com.complex.platform.common.Strings.trimToNull;

import com.complex.platform.access.AuthorizationService;
import com.complex.platform.access.AuthorizationService.ProjectReach;
import com.complex.platform.common.Hashing;
import com.complex.platform.common.LocalZone;
import com.complex.platform.common.ParameterBounds;
import com.complex.platform.common.api.ApiException;
import com.complex.platform.common.idempotency.IdempotencyService;
import com.complex.platform.evidence.AuditEventService;
import com.complex.platform.finance.ArApItemRecord;
import com.complex.platform.finance.WorkingDayCalendar;
import com.fasterxml.jackson.annotation.JsonUnwrapped;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.time.YearMonth;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * FS-021-R3/R4 普通内部结算付账日。
 * <ul>
 *   <li>三个付账日（BSM L1673「三个付账日为业务参数（全平台统一可配，初始为每月 5 日、15 日、25 日）」）与各钱路指派规则
 *       （第十八批裁决 87，财务可随时调整指派规则，新规则仅管之后挂账的单据；
 *       各钱路账单出账日同由后台配置），提交与审批分人、按生效起始日版本化（BSM L1673 首句「配置、审批和版本化」）；
 *       保存时校验「三个付账日中至少须有一个能满足该顺序，一个都不能满足的配置一律拒绝保存」。</li>
 *   <li>非积分商户账单异议期按项目可配（BSM L1597，出厂 10 个工作日，须同时配置上下限）。</li>
 *   <li>每笔往来的付款时点（BSM L1673/L1683；DEC-R8-56/57/58）：次月出账日起商户专区可查看（过账晚于出账日则以过账时刻为准），
 *       次日起计异议期（整日不可用的自然日不计）；财务指定的付账日早于异议届满的，顺延至本账期下一个满足顺序的付账日，
 *       本账期均不满足的取下一账期第一个满足的；再遇非银行工作日顺延。届满当日即可付；不自动选最早付账日；缺规则或日历即拒绝。</li>
 * </ul>
 */
@Service
public class InternalPayDayService {

    public static final String VIEW = "settlement.config.view";
    public static final String MANAGE = "settlement.config.manage";
    /** FS-012 补偿新增履约的补偿应付（BSM L1673「游乐域内结算……付款落在三个付账日上」）。 */
    public static final String COMPENSATION_FULFILLMENT = "compensation_fulfillment";
    /** 操作员裁决 2026-10-19 第二轮第 5 条「已付部分另挂追收」：补偿应付已付部分在该次核销撤销后对提供方的追收应收（钱路同上、方向相反）。 */
    public static final String COMPENSATION_FULFILLMENT_RECOVERY = "compensation_fulfillment_recovery";
    /** 第 886 条（BSM:1437「获赠券的成本由该卡座所属酒吧承担，按内部结算价与城市项目公司按月结算」）：获赠停车抵免券的月度成本。 */
    public static final String PARKING_CREDIT_COST = "parking_credit_cost";
    /**
     * 本批纳入财务指定付账日的普通内部结算钱路（应收应付来源）；第十八批 AI 段 214-R1、214-R2 加组合通票各域份额三个钱路；第十八批 AZ 段 350-R1
     * 加通用卡消费结算（BSM:1704「按三个付账日结清」，上线前须先定规则，否则月度入账跳过、下一轮重试）；第十八批 BR 段 357-R3 加游乐域内结算
     * （BSM:1673「游乐域内结算……付款落在三个付账日上」）。
     */
    public static final Set<String> ROUTES = Set.of("ticket_distribution", "ticket_distribution_recovery",
            "pass_drink_settlement", "partner_voucher", "dispatch_commission_transfer", "bar_payroll_transfer",
            "platform_incentive_subsidy", SingleBarServiceFeeService.SOURCE_TYPE, COMPENSATION_FULFILLMENT,
            COMPENSATION_FULFILLMENT_RECOVERY, PARKING_CREDIT_COST, SettlementPostingService.SOURCE_PASS_DOMAIN_SHARE,
            SettlementPostingService.SOURCE_PASS_DOMAIN_DIRECT_SETTLEMENT, SettlementPostingService.SOURCE_PASS_UNVERIFIED_ATTRIBUTION,
            GeneralCardConsumptionSettlement.ROUTE, AmusementDomainSettlement.ROUTE, InternalPayDayService.ROUTE_RETRO_ADJUSTMENT,
            com.complex.platform.access.staff.FormerPayer.SOURCE);
    /** 第十八批 DH 段第 395 条 E1-R7（追-26、追-54）：追溯补退的付账日规则（追溯调整台账一律走它，卡座提成除外）。 */
    public static final String ROUTE_RETRO_ADJUSTMENT = "retro_adjustment";
    /** 第 1102 条（BSM:1071）：发薪日，按综合体一条；借用出账日及其上下限三列。 */
    private static final String SALARY = "salary";
    private static final String GLOBAL = "__global__";
    /** 第 1135 条 1135-R3：三个付账日与不按综合体设的钱路全国通用。 */
    private static final String NATIONWIDE_DENIED = "付账日与钱路指派全国通用，要有全部项目范围的授权";
    private static final Set<String> PROJECT_ROUTES = Set.of("merchant_fee", "turnover_rent");
    private static final String PASS_DISTRIBUTION = "ticket_distribution";

    private static boolean followsDistribution(String route) {
        return "pass_drink_settlement".equals(route) || "ticket_distribution_recovery".equals(route);
    }

    /** 零天异议期也须在实际出账日之后到期，异议届满当天仍可付。 */
    public static LocalDate earliestPaymentDate(LocalDate visibleDate, LocalDate objectionDeadline) {
        return objectionDeadline.isAfter(visibleDate) ? objectionDeadline : visibleDate.plusDays(1);
    }

    public record Rule(String id, String kind, String route, Integer firstPayDay, Integer secondPayDay, Integer thirdPayDay,
                       Integer statementDay, Integer paySlot, LocalDate effectiveFrom, String status, String reason,
                       String submittedBy, Instant submittedAt, String decidedBy, Instant decidedAt,
                       String projectId, Integer minStatementDay, Integer maxStatementDay) {
        int[] payDays() {
            return new int[]{firstPayDay, secondPayDay, thirdPayDay};
        }
    }

    /** 第 1135 条 1135-R8：配置列表的一行，canHandle 本人能不能审批它（与 {@link #decide} 的范围闸同一判断）。 */
    public record RuleView(@JsonUnwrapped Rule rule, boolean canHandle) {
    }

    public record RuleRequest(String idempotencyKey, String kind, String route, Integer firstPayDay, Integer secondPayDay,
                              Integer thirdPayDay, Integer statementDay, Integer paySlot, LocalDate effectiveFrom, String reason,
                              String projectId, Integer minStatementDay, Integer maxStatementDay) {
    }

    public record DecisionRequest(String idempotencyKey, String decision) {
    }

    public record ObjectionPolicy(String projectId, int workingDays, Integer minDays, Integer maxDays) {
    }

    /** 第十八批 CB 段第 398 条 398-R1（BSM:521「必须填写生效起始日期」）：effectiveFrom 生效起始日期（年-月-日）必填、不得早于本项目今天
     * （按营业日；第十八批 DR 段第 622 条 622-R1：等于当天的批准即生效）。 */
    public record ObjectionPolicyRequest(String idempotencyKey, String projectId, Integer workingDays, Integer minDays,
                                         Integer maxDays, String reason, String effectiveFrom) {
    }

    /** 一笔往来固化的付款时点。 */
    public record Schedule(String route, LocalDate billingPeriodStart, Instant visibleAt, LocalDate objectionDeadline,
                           LocalDate designatedPayDay, LocalDate dueDate, String payDaysRuleId, String routeRuleId,
                           int objectionWorkingDays) {
    }

    private final JdbcTemplate jdbc;
    private final WorkingDayCalendar calendar;
    private final AuthorizationService auth;
    private final IdempotencyService idem;
    private final AuditEventService audit;
    private final SettlementConfigScheduledActivationService scheduledActivation;

    public InternalPayDayService(JdbcTemplate jdbc, WorkingDayCalendar calendar, AuthorizationService auth,
                                 IdempotencyService idem, AuditEventService audit,
                                 SettlementConfigScheduledActivationService scheduledActivation) {
        this.jdbc = jdbc;
        this.calendar = calendar;
        this.auth = auth;
        this.idem = idem;
        this.audit = audit;
        this.scheduledActivation = scheduledActivation;
    }

    // ─── 付款时点推算 ───────────────────────────────────────────

    /**
     * 规则按过账（形成往来）时刻所在地日期取当时已生效的版本并固化：规则生效日不得早于今天（不可回溯），过账又总在账期结束之后，
     * 若按账期首日取，上线当月与积压的已确认单永远取不到规则。
     */
    public Schedule schedule(String route, String projectId, LocalDate periodStart, Instant postedAt) {
        return schedule(route, projectId, periodStart, postedAt, null);
    }

    /** 只查配置日，远期合同计划无须为尚未公布的年份预造工作日日历。 */
    public LocalDate merchantStatementDate(boolean turnover, String projectId, LocalDate periodStart, Instant at) {
        return statementAt(turnover ? "turnover_rent" : "merchant_fee", projectId, periodStart, at, null)
                .atZone(LocalZone.ID).toLocalDate();
    }

    /** 出账时刻，只查规则不查日历。同店同账期先入账的赠饮或分账已经定了出账日，期间改规则不拆这份账，也不回写旧行。 */
    public Instant statementAt(String route, String projectId, LocalDate periodStart, Instant at, String counterparty) {
        boolean shared = PASS_DISTRIBUTION.equals(route) || followsDistribution(route);
        int day = routeRule(shared ? PASS_DISTRIBUTION : route, projectId, at).statementDay();
        Instant statementAt = periodStart.plusMonths(1).withDayOfMonth(day).atStartOfDay(LocalZone.ID).toInstant();
        if (!shared || counterparty == null) {
            return statementAt;
        }
        return jdbc.query("""
                SELECT visible_at FROM internal_payable_schedules
                 WHERE counterparty_id=? AND project_id IS NOT DISTINCT FROM ? AND billing_period_start=?
                   AND route IN ('ticket_distribution','ticket_distribution_recovery','pass_drink_settlement')
                 ORDER BY created_at, ar_ap_item_id LIMIT 1
                """, (rs, n) -> rs.getTimestamp(1).toInstant(), counterparty, projectId, periodStart)
                .stream().findFirst().orElse(statementAt);
    }

    private Rule routeRule(String route, String projectId, Instant at) {
        String scope = PROJECT_ROUTES.contains(route) ? projectId : null;
        return effective("route", route, scheduledActivation.scopeBusinessDate(scope, null, at), scope);
    }

    public Schedule merchantFeeSchedule(boolean turnover, String projectId, LocalDate periodStart, Instant postedAt) {
        return schedule(turnover ? "turnover_rent" : "merchant_fee", projectId, periodStart, postedAt);
    }

    public Schedule schedule(String route, String projectId, LocalDate periodStart, Instant postedAt, String counterparty) {
        Rule days = effective("pay_days", null, scheduledActivation.scopeBusinessDate(null, null, postedAt));
        Rule rule = routeRule(route, projectId, postedAt);
        int objection = objectionPolicy(projectId).workingDays();
        Instant statementAt = statementAt(route, projectId, periodStart, postedAt, counterparty);
        Instant visibleAt = postedAt.isAfter(statementAt) ? postedAt : statementAt;
        LocalDate visible = visibleAt.atZone(LocalZone.ID).toLocalDate();
        LocalDate deadline = calendar.objectionDeadline(visible, objection, projectId);
        LocalDate earliest = earliestPaymentDate(visible, deadline);
        LocalDate designated = periodStart.plusMonths(1).withDayOfMonth(days.payDays()[rule.paySlot() - 1]);
        LocalDate due = designated.isBefore(earliest) ? firstPayDayOnOrAfter(days.payDays(), earliest) : designated;
        return new Schedule(route, periodStart, visibleAt, deadline, designated, calendar.bankDayOnOrAfter(due),
                days.id(), rule.id(), objection);
    }

    /**
     * 第十八批 DH 段第 395 条 E1-R4 ③（追-26、追-54）：批准与执行前，涉及的每个综合体按执行月试推一次追溯补退的付账日；缺规则、缺日历的汇成一句
     * 409 PAY_DAY_NOT_CONFIGURED「财务还没配好，先配再批：……」，不落任何行。
     */
    public void requireRetroRoute(Set<String> projectIds, YearMonth executionMonth, Instant now) {
        java.util.LinkedHashSet<String> missing = new java.util.LinkedHashSet<>();
        for (String project : new java.util.TreeSet<>(projectIds)) {
            try {
                schedule(ROUTE_RETRO_ADJUSTMENT, project, executionMonth.atDay(1), now);
            } catch (ApiException error) {
                missing.add(error.getMessage().replace("钱路「" + ROUTE_RETRO_ADJUSTMENT + "」该账期没有已审批的付账日指派规则，请财务先制定并审批",
                        "追溯补退的付账日规则（该账期还没有已审批的付账日指派规则）"));
            }
        }
        if (!missing.isEmpty()) {
            throw ApiException.conflict("PAY_DAY_NOT_CONFIGURED", "财务还没配好，先配再批：" + String.join("；", missing));
        }
    }

    /** 固化一笔往来的付款时点（重放命中已有行不改）；项目取业务所属项目（平台域往来如激励补贴台账无项目归属，收款方仍按本项目可见）。 */
    public void record(ArApItemRecord item, Schedule s, String projectId) {
        jdbc.update("""
                INSERT INTO internal_payable_schedules(ar_ap_item_id,route,project_id,counterparty_id,billing_period_start,visible_at,
                    objection_deadline,designated_pay_day,scheduled_due_date,pay_days_rule_id,route_rule_id,objection_working_days)
                VALUES(?,?,?,?,?,?,?,?,?,?,?,?) ON CONFLICT (ar_ap_item_id) DO NOTHING
                """, item.id(), s.route(), projectId, item.counterpartyId(), s.billingPeriodStart(),
                Timestamp.from(s.visibleAt()), s.objectionDeadline(), s.designatedPayDay(), s.dueDate(), s.payDaysRuleId(),
                s.routeRuleId(), s.objectionWorkingDays());
    }

    /**
     * 211-R2（BSM:1787「发放走应付款项，落在三个付账日之一，具体哪一个由该公司在分红周期配置中指定」；BSM:1683「遇法定节假日或非银行工作日
     * 顺延至下一个银行工作日」）：from 当天或之后第一个「第 slot 个付账日」（取 from 当日已生效的三个付账日配置），再顺延到银行工作日。
     */
    public LocalDate payDayOnOrAfter(int slot, LocalDate from) {
        int day = effective("pay_days", null, from).payDays()[slot - 1];
        return calendar.bankDayOnOrAfter(firstPayDayOnOrAfter(new int[]{day}, from));
    }

    /**
     * 第 1102 条（BSM:1071）：该综合体的约定发薪日。平常取工资月份次月那天，登记晚了也不顺延；补发取当天或之后第一个（BSM:1490「列入下一次应发工资」）。
     * 遇休息日提前由工资日历另算。
     */
    public LocalDate salaryPayDay(String projectId, YearMonth month, boolean supplement, Instant at) {
        LocalDate today = scheduledActivation.scopeBusinessDate(projectId, null, at);
        int day = effective(SALARY, null, today, projectId).statementDay();
        return supplement ? firstPayDayOnOrAfter(new int[]{day}, today) : month.plusMonths(1).atDay(day);
    }

    /** 第 827 条：当前营业日生效的三个付账日。 */
    public int[] currentPayDays() {
        return effective("pay_days", null, scheduledActivation.scopeBusinessDate(null, null, Instant.now())).payDays();
    }

    /** 当天或之后的第一个配置付账日（不含银行工作日顺延）。 */
    public static LocalDate firstPayDayOnOrAfter(int[] days, LocalDate from) {
        for (YearMonth m = YearMonth.from(from); ; m = m.plusMonths(1)) {
            for (int day : days) {
                if (!m.atDay(day).isBefore(from)) {
                    return m.atDay(day);
                }
            }
        }
    }

    // ─── 配置：三个付账日与钱路指派规则 ───────────────────────────────

    /** 1135-R8：全国通用的有查看权都看得到、有全部项目范围的才能审批；按综合体的只给够得着的人。 */
    public List<RuleView> rules() {
        auth.requirePermission(VIEW);
        auth.requirePlatformScope();
        ProjectReach viewing = auth.projectReach(auth.currentActor(), VIEW);
        ProjectReach handling = auth.projectReach(auth.currentActor(), MANAGE);
        return jdbc.query("SELECT * FROM internal_pay_day_rules ORDER BY kind, route NULLS FIRST, effective_from DESC, submitted_at DESC", this::rule)
                .stream().filter(rule -> rule.projectId() == null || viewing.covers(rule.projectId()))
                .map(rule -> new RuleView(rule, rule.projectId() == null ? handling.allProjects() : handling.covers(rule.projectId()))).toList();
    }

    @Transactional
    public Rule submit(RuleRequest request) {
        String key = request == null ? null : request.idempotencyKey();
        try {
            auth.requirePermission(MANAGE);
            auth.requirePlatformScope();
            RuleRequest r = requireRequest(request);
            requireText(r.reason(), "reason");
            boolean route = "route".equals(r.kind());
            boolean salary = SALARY.equals(r.kind());
            boolean scoped = salary || route && r.route() != null && PROJECT_ROUTES.contains(r.route());
            String project = scoped ? requireProject(salary ? requireText(r.projectId(), "project_id") : r.projectId(), MANAGE) : null;
            if (!scoped) {
                auth.requireConfigScope(MANAGE, NATIONWIDE_DENIED);
            }
            if (salary) {
                if (r.route() != null || r.paySlot() != null || r.firstPayDay() != null || r.secondPayDay() != null || r.thirdPayDay() != null) {
                    throw invalid("发薪日只填综合体、发薪日、上下限和生效起始日，不填钱路和付账日");
                }
                if (r.maxStatementDay() != null && r.maxStatementDay() > 15) {
                    throw invalid("VALIDATION_FAILED", "发薪日不得迟于次月 15 日");
                }
                ParameterBounds.require("发薪日（次月几日）", 1, r.minStatementDay(), r.statementDay(), r.maxStatementDay(), 15);
            } else if (scoped) {
                if (r.minStatementDay() == null || r.maxStatementDay() == null || r.statementDay() == null
                        || r.minStatementDay() < 1 || r.maxStatementDay() > 28
                        || r.statementDay() < r.minStatementDay() || r.statementDay() > r.maxStatementDay()) {
                    throw invalid("按项目配置出账日时须同时填写上下限，且 1 ≤ 下限 ≤ 出账日 ≤ 上限 ≤ 28");
                }
            } else if (r.projectId() != null || r.minStatementDay() != null || r.maxStatementDay() != null) {
                throw invalid("只有按项目设置的商户费用和营业额抽成规则能指定项目及出账日上下限");
            }
            LocalDate today = scheduledActivation.scopeBusinessDate(project, null, Instant.now());
            if (route) {
                if (!scoped && (r.route() == null || !ROUTES.contains(r.route()))) {
                    throw invalid("钱路不在普通内部结算付账日范围内：" + r.route());
                }
                if ((!followsDistribution(r.route()) && (r.statementDay() == null || r.statementDay() < 1 || r.statementDay() > 28))
                        || r.paySlot() == null || r.paySlot() < 1 || r.paySlot() > 3) {
                    throw invalid("出账日须为每月 1–28 日，指定付账日须为第 1、2、3 个付账日之一");
                }
            } else if ("pay_days".equals(r.kind())) {
                if (r.firstPayDay() == null || r.secondPayDay() == null || r.thirdPayDay() == null || r.firstPayDay() < 1
                        || r.firstPayDay() >= r.secondPayDay() || r.secondPayDay() >= r.thirdPayDay() || r.thirdPayDay() > 28) {
                    throw invalid("三个付账日须为每月 1–28 日且由小到大");
                }
            } else if (!salary) {
                throw invalid("配置类别须为三个付账日、钱路指派规则或发薪日");
            }
            boolean dated = route || salary;
            if (dated) {
                scheduledActivation.requireEffectiveDate(r.effectiveFrom() == null ? null : r.effectiveFrom().toString(), project, null);
            }
            return idem.execute("submitInternalPayDayRule", key, r, () -> {
                lock();
                LocalDate from = dated ? r.effectiveFrom() : today;
                Integer statementDay = dated ? r.statementDay() : null;
                if (route) {
                    if (followsDistribution(r.route())) {
                        int shared = effective("route", PASS_DISTRIBUTION, from).statementDay();
                        if (statementDay != null && statementDay != shared) {
                            throw invalid("通票送酒、分账追收与通票分账共用出账日，请在通票分账规则中调整");
                        }
                        statementDay = shared;
                    }
                    requireRouteOrder(project, statementDay, from);
                } else if (!salary) {
                    requirePayDaysOrder(new int[]{r.firstPayDay(), r.secondPayDay(), r.thirdPayDay()}, from);
                }
                String id = "ipdr_" + UUID.randomUUID().toString().replace("-", "");
                jdbc.update("""
                        INSERT INTO internal_pay_day_rules(id,kind,route,day_1,day_2,day_3,statement_day,pay_slot,effective_from,status,
                            reason,submitted_by,project_id,min_statement_day,max_statement_day)
                        VALUES(?,?,?,?,?,?,?,?,?,'pending',?,?,?,?,?)
                        """, id, r.kind(), route ? r.route() : null, r.firstPayDay(), r.secondPayDay(), r.thirdPayDay(),
                        statementDay, route ? r.paySlot() : null, from, r.reason(), auth.currentActor().id(),
                        project, r.minStatementDay(), r.maxStatementDay());
                audit.recordSuccess("settlement.internal_pay_day_rule.submitted", MANAGE, "internal_pay_day_rule", id, null, key,
                        Map.of("kind", r.kind(), "route", route ? r.route() : "", "effective_from", from.toString()));
                // 第十八批 FS 段第 600 条（BSM:576；第十八批裁决 74）：最高权限本人提交的同一事务即批准。
                return auth.isMasterAuthority(auth.currentActor()) ? decide(id, new DecisionRequest(key, "approve")) : find(id);
            }, Rule.class);
        } catch (RuntimeException exception) {
            audit.recordFailure("settlement.internal_pay_day_rule.submit_failed", MANAGE, "internal_pay_day_rule", null, null, key,
                    code(exception));
            throw exception;
        }
    }

    /** 审批：提交人不得审批自己的配置；通过时复核生效日期与付款顺序；三个付账日自审批之日生效并同步全平台统一值。 */
    @Transactional
    public Rule decide(String id, DecisionRequest request) {
        String key = request == null ? null : request.idempotencyKey();
        try {
            auth.requirePermission(MANAGE);
            auth.requirePlatformScope();
            DecisionRequest r = requireRequest(request);
            if (!Set.of("approve", "reject").contains(r.decision())) {
                throw invalid("审批结论须为通过或驳回");
            }
            boolean approve = "approve".equals(r.decision());
            // 1135-R3：通过、驳回都按规则所属综合体核，放在幂等之前，够不着的人拿别人成功过的请求编号重放也不返回结果。
            for (String project : jdbc.queryForList("SELECT project_id FROM internal_pay_day_rules WHERE id=?", String.class, id)) {
                auth.requireConfigScope(MANAGE, NATIONWIDE_DENIED, project);
            }
            return idem.execute("decideInternalPayDayRule:" + id, key, r, () -> {
                lock();
                Rule rule = jdbc.query("SELECT * FROM internal_pay_day_rules WHERE id=? FOR UPDATE", this::rule, id).stream()
                        .findFirst().orElseThrow(() -> ApiException.notFound("PAY_DAY_RULE_NOT_FOUND", "付账日配置不存在"));
                if (!"pending".equals(rule.status())) {
                    throw ApiException.conflict("PAY_DAY_RULE_ALREADY_DECIDED", "该配置已审批：" + rule.status());
                }
                String actor = auth.currentActor().id();
                // 第十八批 CB 段第 394 条 394-R1（BSM:576「持授权 U 盘密钥的最高权限本人发起的操作，不需要经过任何审批。」）：最高权限本人提交的可本人审批。
                if (actor.equals(rule.submittedBy()) && !auth.isMasterAuthority(auth.currentActor())) {
                    throw ApiException.forbidden("SELF_APPROVAL_FORBIDDEN", "付账日配置的提交人不能审批自己提交的配置");
                }
                LocalDate today = scheduledActivation.scopeBusinessDate(rule.projectId(), null, Instant.now());
                LocalDate from = rule.effectiveFrom();
                if (approve && !"pay_days".equals(rule.kind()) && from.isBefore(today)) {
                    throw invalid("审批已跨过该规则的生效起始日，请重新提交");
                }
                if (approve && "route".equals(rule.kind())) {
                    if (followsDistribution(rule.route())
                            && !rule.statementDay().equals(effective("route", PASS_DISTRIBUTION, from).statementDay())) {
                        throw invalid("通票分账出账日与该草案不一致，请驳回后按共用出账日重新提交");
                    }
                    requireRouteOrder(rule.projectId(), rule.statementDay(), from);
                } else if (approve && "pay_days".equals(rule.kind())) {
                    from = today;
                    requirePayDaysOrder(rule.payDays(), from);
                    // 全平台统一值：卡座提成追溯与积分月结同读此表。
                    jdbc.update("UPDATE internal_settlement_pay_days SET day_1=?,day_2=?,day_3=?,updated_by=?,updated_at=now() WHERE scope_id='global'",
                            rule.firstPayDay(), rule.secondPayDay(), rule.thirdPayDay(), actor);
                }
                jdbc.update("UPDATE internal_pay_day_rules SET status=?,decided_by=?,decided_at=now(),effective_from=? WHERE id=?",
                        approve ? "approved" : "rejected", actor, from, id);
                audit.recordSuccess(approve ? "settlement.internal_pay_day_rule.approved" : "settlement.internal_pay_day_rule.rejected",
                        MANAGE, "internal_pay_day_rule", id, null, key, Map.of("kind", rule.kind(), "effective_from", from.toString()));
                return find(id);
            }, Rule.class);
        } catch (RuntimeException exception) {
            audit.recordFailure("settlement.internal_pay_day_rule.decision_failed", MANAGE, "internal_pay_day_rule", id, null, key,
                    code(exception));
            throw exception;
        }
    }

    // ─── 配置：非积分商户账单异议期（按项目） ───────────────────────────

    public ObjectionPolicy getObjectionPolicy(String projectId) {
        auth.requirePermission(VIEW);
        return objectionPolicy(requireProject(projectId, VIEW));
    }

    /** 项目无自有行即用出厂 10 个工作日。398-R1：只认现行生效行（草案与待生效版本不读）。 */
    public ObjectionPolicy objectionPolicy(String projectId) {
        return jdbc.query("""
                SELECT * FROM settlement_objection_period_policy WHERE (project_id=?::text OR project_id='__global__')
                   AND is_draft = FALSE AND status = 'active'
                 ORDER BY (project_id='__global__') LIMIT 1
                """, (rs, n) -> new ObjectionPolicy(rs.getString("project_id"), rs.getInt("working_days"),
                rs.getObject("min_days", Integer.class), rs.getObject("max_days", Integer.class)), projectId).stream().findFirst()
                .orElseThrow(() -> ApiException.conflict("PAY_DAY_NOT_CONFIGURED", "异议期未配置出厂行"));
    }

    /**
     * BSM L1597「按项目可配，出厂默认 10 个工作日，须同时配置上下限」：工作日数与上下限同时填写，0 ≤ 下限 ≤ 日数 ≤ 上限；保存时按上限复核顺序。
     * 第十八批 CB 段第 398 条 398-R1（BSM:521「所有涉及钱的配置一律版本化：每次改动生成新版本，必须填写生效起始日期，并先存为草案、经高敏权限“转正”审批
     * 通过后按指定日期生效，不即改即生效。」「无法判断是否涉及钱的，一律按涉及钱处理。」）：改动只落本项目一个草案槽（再存覆盖），生效起始日期必填、
     * 不得早于本项目当前营业日，顺序复核自生效起始日期起算；在结算配置中心他人复核转正（config_type＝objection_period）时等于当天的即生效
     * （第十八批 DR 段第 622 条 622-R1），晚于当天的待生效、到日由
     * {@link SettlementConfigScheduledActivationService#activateDue} 转正（本项目原生效行下线留库）。返回现行异议期。
     * 第 600 条：最高权限本人提交的同一事务即批准，不用再点转正。
     */
    @Transactional
    public ObjectionPolicy saveObjectionPolicy(ObjectionPolicyRequest request) {
        String key = request == null ? null : request.idempotencyKey();
        try {
            auth.requirePermission(MANAGE);
            ObjectionPolicyRequest r = requireRequest(request);
            String project = requireProject(r.projectId(), MANAGE);
            Integer days = r.workingDays();
            Integer min = r.minDays();
            Integer max = r.maxDays();
            if (days == null || min == null || max == null || min < 0 || days < min || days > max) {
                throw ApiException.badRequest("VALIDATION_FAILED", "异议期须同时填写工作日数及上下限，下限不小于 0，工作日数须在上下限内");
            }
            LocalDate effectiveFrom = scheduledActivation.requireEffectiveDate(r.effectiveFrom(), project, null);
            return idem.execute("saveSettlementObjectionPeriod", key, r, () -> {
                List<Integer> statementDays = statementDays(effectiveFrom);
                statementDays.addAll(statementDays(project, effectiveFrom));
                requireOrder(effective("pay_days", null, effectiveFrom).payDays(), statementDays, effectiveFrom, max, project);
                String actor = auth.currentActor().id();
                String draftId = jdbc.queryForObject("""
                        INSERT INTO settlement_objection_period_policy(id,project_id,working_days,min_days,max_days,effective_from,status,
                            is_draft,updated_by)
                        VALUES(?,?,?,?,?,?,'active',TRUE,?) ON CONFLICT (project_id, is_draft) WHERE status = 'active' DO UPDATE SET
                            working_days=EXCLUDED.working_days, min_days=EXCLUDED.min_days, max_days=EXCLUDED.max_days,
                            effective_from=EXCLUDED.effective_from, updated_by=EXCLUDED.updated_by, updated_at=now()
                        RETURNING id
                        """, String.class, "sopp_d_" + Hashing.idempotencyCode(project + "|" + key), project, days, min, max, effectiveFrom, actor);
                audit.recordSuccess("settlement.objection_period.configured", MANAGE, "settlement_objection_period_policy", project,
                        null, key, Map.of("working_days", days, "min_days", min, "max_days", max,
                                "reason", r.reason() == null ? "" : r.reason(), "effective_from", effectiveFrom.toString()));
                if (SettlementConfigWriteService.masterSelf(auth, actor)) {
                    scheduledActivation.approveOwn(JdbcSettlementConfigWriteRepository.SingleRowConfig.OBJECTION_PERIOD, draftId, actor);
                }
                return objectionPolicy(project);
            }, ObjectionPolicy.class);
        } catch (RuntimeException exception) {
            audit.recordFailure("settlement.objection_period.config_failed", MANAGE, "settlement_objection_period_policy",
                    request == null ? null : request.projectId(), null, key, code(exception));
            throw exception;
        }
    }

    // ─── 内部 ───────────────────────────────────────────

    private void requireRouteOrder(String project, int day, LocalDate from) {
        requireOrder(effective("pay_days", null, from).payDays(), List.of(day), from, maxObjectionDays(project), project);
    }

    /** 全公司出账日配全公司最长的异议期上限，项目自己的出账日只配本项目的上限。 */
    private void requirePayDaysOrder(int[] days, LocalDate from) {
        requireOrder(days, statementDays(from), from, maxObjectionDays(null), null);
        for (String project : jdbc.queryForList(
                "SELECT DISTINCT project_id FROM internal_pay_day_rules WHERE project_id IS NOT NULL AND status='approved'", String.class)) {
            requireOrder(days, statementDays(project, from), from, maxObjectionDays(project), project);
        }
    }

    private Rule effective(String kind, String route, LocalDate on) {
        return effective(kind, route, on, null);
    }

    private Rule effective(String kind, String route, LocalDate on, String project) {
        return jdbc.query("""
                SELECT * FROM internal_pay_day_rules WHERE kind=? AND route IS NOT DISTINCT FROM ?::text AND status='approved'
                   AND project_id IS NOT DISTINCT FROM ?::text AND effective_from<=?
                 ORDER BY effective_from DESC, decided_at DESC LIMIT 1
                """, this::rule, kind, route, project, on).stream().findFirst()
                .orElseThrow(() -> ApiException.conflict("PAY_DAY_NOT_CONFIGURED", switch (kind) {
                    case "pay_days" -> "该账期没有已审批的三个付账日配置";
                    case SALARY -> "本综合体还没有已批准的发薪日，请财务先填";
                    default -> "钱路「" + route + "」该账期没有已审批的付账日指派规则，请财务先制定并审批";
                }));
    }

    /** 以生效后第一个完整账期（次月）推算：出账日起按异议期上限届满，三个付账日至少一个不早于届满日。 */
    private void requireOrder(int[] days, List<Integer> statementDays, LocalDate from, int objectionDays, String project) {
        YearMonth month = YearMonth.from(from).plusMonths(1);
        for (int statementDay : statementDays) {
            LocalDate visible = month.atDay(statementDay);
            LocalDate deadline = calendar.objectionDeadline(visible, objectionDays, project);
            LocalDate earliest = earliestPaymentDate(visible, deadline);
            if (Arrays.stream(days).allMatch(d -> month.atDay(d).isBefore(earliest))) {
                throw invalid("PAY_DAY_ORDER_UNSATISFIABLE", month + " 按 " + statementDay + " 日出账、异议期 " + objectionDays
                        + " 个工作日推算于 " + deadline + " 届满，三个付账日（" + days[0] + "/" + days[1] + "/" + days[2]
                        + " 日）均早于最早可付款日 " + earliest + "，不满足「月结定格 → 账单出账 → 异议期届满 → 付账日」顺序，拒绝保存");
            }
        }
    }

    private List<Integer> statementDays(LocalDate on) {
        List<Integer> out = new ArrayList<>();
        for (String route : ROUTES) {
            if (followsDistribution(route)) {
                continue;
            }
            jdbc.query("""
                    SELECT statement_day FROM internal_pay_day_rules WHERE kind='route' AND route=? AND status='approved'
                       AND effective_from<=? ORDER BY effective_from DESC, decided_at DESC LIMIT 1
                    """, (rs, n) -> rs.getInt(1), route, on).stream().findFirst().ifPresent(out::add);
        }
        return out;
    }

    private List<Integer> statementDays(String project, LocalDate on) {
        return jdbc.queryForList("""
                SELECT DISTINCT ON (route) statement_day FROM internal_pay_day_rules
                 WHERE kind='route' AND project_id=? AND status='approved' AND effective_from<=?
                 ORDER BY route, effective_from DESC, decided_at DESC
                """, Integer.class, project, on);
    }

    /** 项目为空取全公司最长的上限。项目自己没有生效行时用出厂行，同 {@link #objectionPolicy}。 */
    private int maxObjectionDays(String project) {
        return jdbc.queryForObject("""
                SELECT max(GREATEST(working_days, COALESCE(max_days, working_days))) FROM settlement_objection_period_policy
                 WHERE is_draft = FALSE AND status IN ('active', 'scheduled')
                   AND (?::text IS NULL OR project_id=? OR (project_id='__global__' AND NOT EXISTS (
                        SELECT 1 FROM settlement_objection_period_policy WHERE project_id=? AND is_draft = FALSE AND status='active')))
                """, Integer.class, project, project, project);
    }

    /**
     * 异议期按项目：不带取本人项目（无项目范围的账号须指定）；项目须在入口权限码可触及的范围内（含可跨项目角色勾选的项目），
     * 否则 403 CROSS_PROJECT_FORBIDDEN（第十八批 G 段 82b-R4）；出厂行不能当项目指定。
     */
    private String requireProject(String projectId, String permission) {
        String project = auth.requireReachableProject(projectId, permission, AuthorizationService.PROJECT_OUT_OF_REACH);
        if (GLOBAL.equals(project)) {
            throw ApiException.badRequest("VALIDATION_FAILED", "必须指定综合体项目");
        }
        return project;
    }

    private void lock() {
        jdbc.query("SELECT pg_advisory_xact_lock(hashtextextended('internal-pay-day-rules',0))", rs -> {
        });
    }

    private Rule find(String id) {
        return jdbc.query("SELECT * FROM internal_pay_day_rules WHERE id=?", this::rule, id).getFirst();
    }

    private Rule rule(ResultSet rs, int n) throws SQLException {
        Timestamp decided = rs.getTimestamp("decided_at");
        return new Rule(rs.getString("id"), rs.getString("kind"), rs.getString("route"), rs.getObject("day_1", Integer.class),
                rs.getObject("day_2", Integer.class), rs.getObject("day_3", Integer.class),
                rs.getObject("statement_day", Integer.class), rs.getObject("pay_slot", Integer.class),
                rs.getObject("effective_from", LocalDate.class), rs.getString("status"), rs.getString("reason"),
                rs.getString("submitted_by"), rs.getTimestamp("submitted_at").toInstant(), rs.getString("decided_by"),
                decided == null ? null : decided.toInstant(), rs.getString("project_id"),
                rs.getObject("min_statement_day", Integer.class), rs.getObject("max_statement_day", Integer.class));
    }

    private static <T> T requireRequest(T request) {
        if (request == null) {
            throw ApiException.badRequest("VALIDATION_FAILED", "request body is required");
        }
        return request;
    }

    private static ApiException invalid(String message) {
        return invalid("PAY_DAY_CONFIG_INVALID", message);
    }

    private static ApiException invalid(String code, String message) {
        return ApiException.badRequest(code, message);
    }

    private static String code(RuntimeException exception) {
        return exception instanceof ApiException api ? api.code() : "INTERNAL_ERROR";
    }
}
