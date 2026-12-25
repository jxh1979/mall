package com.complex.platform.settlement;

// 文件版本：V0.03

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import com.complex.platform.auth.SessionIssuer;
import com.complex.platform.common.LocalZone;
import com.complex.platform.common.crypto.PiiCipher;
import com.complex.platform.customer.CustomerRecord;
import com.complex.platform.customer.CustomerRepository;
import com.complex.platform.customer.LoyaltyService;
import com.complex.platform.support.WebLoginFixture;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.LocalDate;
import java.time.YearMonth;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.RequestPostProcessor;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * 第 1136 条（BSM:521「所有涉及钱的配置一律版本化：每次改动生成新版本，必须填写生效起始日期，并先存为草案、经高敏权限“转正”审批通过后按指定日期生效，不即改即生效。
 * 新版本只对生效日之后发生的业务适用，已发生的业务一律按当时生效的版本计算」）：在业务页维护的钱数也走结算配置中心的草案与转正（1136-R1），
 * 物业费按账期取当时那一版单价（1136-R2），会员等级、签到、生日也按版本（1136-R4），等级倍率逐级递增（第 1140 条 1140-R1，BSM:821）。
 *
 * <p>prod 档真实网页登录、真实角色、蛇形键。账期一律用今天以后的月份，到日用传入的未来时刻转正。夹具随测试事务回滚；预期失败的请求放进保存点发。
 */
@AutoConfigureMockMvc
@ActiveProfiles("prod")
@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:postgresql://127.0.0.1:5432/complex_test",
        "spring.datasource.username=complex",
        "spring.datasource.password=${COMPLEX_DATABASE_PASSWORD:complex_dev_pwd}",
        "complex.database.credential-separation.enforced=false",
        "refund.tiered_authorization.enabled=true",
        "ticket.credential.signing.secret=prod-test-ticket-signing-secret-32-bytes-minimum",
        "bar.invitation.signing.secret=prod-test-bar-invitation-signing-secret-32-bytes-minimum",
        "compliance.wecom.webhook.signing.secret=prod-test-wecom-webhook-signing-secret-32-bytes-minimum",
        "keyvault.keys.pii=prod-test-pii-keyvault-secret-32-bytes-minimum",
        "keyvault.keys.pii-index=prod-test-pii-index-blind-secret-32-bytes-minimum"
})
@Transactional
class BusinessConfigVersionProdHttpTests {

    private static final String BASE = "/api/v1/settlement/config";
    private static final String RATES = "/api/v1/finance/property-fee/rates";
    private static final String BILLS = "/api/v1/finance/property-fee/bills";
    private static final String LIMITS = "/api/v1/finance/refund-authority/limits";
    private static final String LOYALTY = "/api/v1/loyalty/config/";
    private static final String NOT_ASCENDING = "MEMBER_LEVEL_MULTIPLIER_NOT_ASCENDING";
    /** 六个等级（ENUM:70），下标即排序。 */
    private static final List<String> LEVELS = List.of("新乐会员", "银卡", "金卡", "白金", "钻石", "黑钻");
    private static final int SILVER = 1;
    private static final int GOLD = 2;

    @DynamicPropertySource
    static void masterPublicKey(DynamicPropertyRegistry registry) {
        WebLoginFixture.masterPublicKey(registry);
    }

    @Autowired private MockMvc mockMvc;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private PlatformTransactionManager transactions;
    @Autowired private SettlementConfigScheduledActivationService activation;
    @Autowired private LoyaltyService loyalty;
    @Autowired private CustomerRepository customers;
    @Autowired private PiiCipher pii;

    private final ObjectMapper json = new ObjectMapper();
    private final String s = String.valueOf(System.nanoTime());
    private final String project = "bcv_p_" + s;
    private final String shop = "bcv_m_" + s;
    private WebLoginFixture web;
    private RequestPostProcessor drafter;
    private RequestPostProcessor reviewer;
    private LocalDate today;
    private YearMonth m1;
    private YearMonth m2;
    private int seq;

    /** 一类在业务页维护的钱数：配置类型、所在表、保存口、请求体（不含编号与生效起始日期）、待批准队列摘要里该有的字。 */
    private record Kind(String type, String table, String path, String body, List<String> summary) {
    }

    @BeforeEach
    void seed() throws Exception {
        jdbc.update("INSERT INTO projects (id, venue_type, name, status, created_at, updated_at) VALUES (?, 'complex', ?, 'active', now(), now())",
                project, "钱数版本综合体" + s);
        jdbc.update("INSERT INTO merchants (id, merchant_name, merchant_type, project_id, status, created_at, updated_at)"
                + " VALUES (?, ?, 'retail', ?, 'active', now(), now())", shop, "钱数版本商户" + s, project);
        jdbc.update("INSERT INTO contracts (id, merchant_id, contract_subject_id, settlement_subject_id, effective_date, expiry_date, rent_terms,"
                + " lifecycle_status, project_id, created_at, updated_at) VALUES (?, ?, 'cs', 'ss', '2020-01-01', '2050-12-31',"
                + " '{\"resolvedAreaSqm\": 10}'::jsonb, 'effective', ?, now(), now())", "bcv_c_" + s, shop, project);
        for (String table : List.of("customer_member_levels", "customer_check_in_tiers", "customer_birthday_rules")) {
            jdbc.update("DELETE FROM " + table);
        }
        web = new WebLoginFixture(mockMvc, jdbc);
        drafter = finance("a");
        reviewer = finance("b");
        today = LocalDate.parse(data(mockMvc.perform(get(BASE + "/business-date?project_id=" + project).with(drafter))).path("business_date").asText());
        m1 = YearMonth.from(today).plusMonths(1);
        m2 = m1.plusMonths(1);
    }

    // ───────── 1136-R1 草案、转正、按日生效 ─────────

    /**
     * 每一类都一样：甲提交先成草案、在用的不变，待批准队列有中文摘要；甲自己转正 403，乙转正后填今天的当场生效；再交一版填明天的，乙转正后待生效，
     * 到日换上、旧版下线留库并记着启用时刻。修前提交即生效、没有草案：断言红。
     */
    @Test
    void everyKindIsDraftedThenApprovedByAnotherPersonAndVersioned() throws Exception {
        for (Kind kind : kinds()) {
            if (kind.path().startsWith(LOYALTY)) {
                nationwide();
            }
            JsonNode saved = data(save(drafter, kind, today));
            assertThat(saved.path("is_draft").asBoolean()).as(kind.type() + " 提交后是草案").isTrue();
            String first = saved.path("id").asText();
            assertThat(state(kind, first)).isEqualTo("active|true|" + user("a"));
            JsonNode queued = queued(kind, first);
            assertThat(queued.path("summary").asText()).contains(kind.summary()).contains("生效起=" + today);
            assertThat(queued.path("effective_timing").asText()).isEqualTo("today");
            assertThat(queued.path("updated_by").asText()).isEqualTo(user("a"));
            assertRefused(isolated(() -> activate(drafter, kind, first)), 403, "SELF_ACTIVATION_FORBIDDEN");

            data(activate(reviewer, kind, first));
            assertThat(state(kind, first)).isEqualTo("active|false|" + user("b"));

            String second = data(save(drafter, kind, today.plusDays(1))).path("id").asText();
            data(activate(reviewer, kind, second));
            assertThat(state(kind, second)).startsWith("scheduled|false");
            assertThat(state(kind, first)).startsWith("active|false");
            activation.activateDue(noon(today.plusDays(2)));
            assertThat(state(kind, second)).startsWith("active|false");
            assertThat(state(kind, first)).startsWith("inactive|false");
            assertThat(jdbc.queryForObject("SELECT count(*) FROM " + kind.table() + " WHERE id IN (?, ?) AND activated_at IS NOT NULL",
                    Integer.class, first, second)).as(kind.type() + " 两版都有启用时刻").isEqualTo(2);
        }
    }

    /**
     * 1136-R8 三（规矩 40「姓名（账号）」）：五类列表的待复核草案带提交人的档案姓名（库里是密文）；转正以后那一栏记的是批准人，不当成提交人给。
     * 修前没有该字段：断言红。
     */
    @Test
    void listsCarryTheNameOfTheDrafter() throws Exception {
        nationwide();
        jdbc.update("INSERT INTO staff_profiles (id, project_id, user_id, name, registration_status, status, created_at, updated_at)"
                + " VALUES (?, ?, ?, ?, 'approved', 'active', now(), now())", "stf_bcv_" + s, project, user("a"), pii.encrypt("张三"));
        for (Kind kind : kinds()) {
            String id = data(save(drafter, kind, today)).path("id").asText();
            JsonNode draft = listed(kind, id);
            assertThat(draft.path("updated_by_name").asText()).as(kind.type()).isEqualTo("张三");
            assertThat(draft.path("effective_from").asText()).as(kind.type() + " 原来的字段照旧平铺").isEqualTo(today.toString());
            data(activate(reviewer, kind, id));
            assertThat(listed(kind, id).path("updated_by_name").asText("")).as(kind.type() + " 已批准").isEmpty();
        }
    }

    /** 1136-R8 一：三个业务页取日期框最早可选日，按各自的保存权限码核综合体——码经可跨项目的角色勾了别的综合体的，查得到。修前只认结算、分红那几个码：403，断言红。 */
    @Test
    void businessDateOpensToTheSavePermissionsOfTheBusinessPages() throws Exception {
        String other = "bcv_o_" + s;
        jdbc.update("INSERT INTO projects (id, venue_type, name, status, created_at, updated_at) VALUES (?, 'complex', ?, 'active', now(), now())",
                other, "钱数版本另一综合体" + s);
        for (String code : List.of("finance.property_fee.manage", "refund.authority.manage", "customer.loyalty.manage")) {
            String tag = code.replace('.', '_');
            RequestPostProcessor clerk = web.staff(user(tag), "staff", project, null, code);
            jdbc.update("INSERT INTO role_viewable_projects (role_id, viewable_id) VALUES (?, ?)", "role_" + user(tag), other);
            MvcResult day = isolated(() -> mockMvc.perform(get(BASE + "/business-date?project_id=" + other).with(clerk)));
            assertThat(day.getResponse().getStatus()).as(code).isEqualTo(200);
        }
        RequestPostProcessor viewer = web.staff(user("v"), "staff", project, null, "refund.authority.view");
        jdbc.update("INSERT INTO role_viewable_projects (role_id, viewable_id) VALUES (?, ?)", "role_" + user("v"), other);
        assertRefused(isolated(() -> mockMvc.perform(get(BASE + "/business-date?project_id=" + other).with(viewer))), 403, "CROSS_PROJECT_FORBIDDEN");
    }

    /** 最高权限本人提交就在用，留痕是草案保存、转正各一条。 */
    @Test
    void masterSubmissionIsInUseAtOnce() throws Exception {
        RequestPostProcessor master = web.master();
        for (Kind kind : kinds()) {
            JsonNode saved = data(save(master, kind, today));
            assertThat(saved.path("updated_by").asText()).as(kind.type() + " 的提交人").isEqualTo(SessionIssuer.MASTER_USER_ID);
            String id = saved.path("id").asText();
            assertThat(state(kind, id)).as(kind.type()).isEqualTo("active|false|" + SessionIssuer.MASTER_USER_ID);
            assertThat(jdbc.queryForList("SELECT event_name FROM audit_events WHERE business_id = ? AND actor_id = ? AND event_name <> 'settlement.config.version.effective'",
                    String.class, id, SessionIssuer.MASTER_USER_ID)).as(kind.type()).hasSize(2).contains("settlement.config.draft.activated");
        }
    }

    /** 同一员工全国退款额度连交两次：队列里只一份、是后交的数，起草人改成后交的人；队列写员工姓名，不只写账号。 */
    @Test
    void laterSubmissionReplacesTheEarlierDraft() throws Exception {
        nationwide();
        jdbc.update("INSERT INTO staff_profiles (id, project_id, user_id, name, company_id, registration_status, status, created_at, updated_at)"
                + " VALUES (?, ?, ?, '张小满', ?, 'approved', 'active', now(), now())", "sp_bcv_" + s, project, user("a"), project);
        String first = data(limit(drafter, null, 100000)).path("id").asText();
        String second = data(limit(reviewer, null, 200000)).path("id").asText();
        assertThat(second).isEqualTo(first);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM refund_authority_limits WHERE subject_id = ?", Integer.class, user("a"))).isEqualTo(1);
        JsonNode queued = queued(kinds().get(1), first);
        assertThat(queued.path("summary").asText()).contains("张小满（" + user("a") + "）", "全国", "2000.00 元").doesNotContain("1000.00 元");
        assertThat(queued.path("updated_by").asText()).isEqualTo(user("b"));
    }

    /** 全国同一档连续签到先后交两次：队列里只一份、是后交的数。 */
    @Test
    void laterCheckInTierReplacesTheEarlierDraft() throws Exception {
        nationwide();
        String first = data(tier(drafter, 7, 60)).path("id").asText();
        String second = data(tier(reviewer, 7, 80)).path("id").asText();
        assertThat(second).isEqualTo(first);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM customer_check_in_tiers", Integer.class)).isEqualTo(1);
        assertThat(queued(kind("check_in_tier"), first).path("summary").asText()).contains("全国", "连续签到 7 天", "80 积分").doesNotContain("60 积分");
    }

    /** 起草人只要有这一类的保存权限就能提交；转正仍要结算配置管理权限。 */
    @Test
    void drafterOnlyNeedsTheSavePermission() throws Exception {
        RequestPostProcessor clerk = web.staff(user("c"), "staff", project, null, "finance.property_fee.manage");
        Kind rate = kinds().getFirst();
        JsonNode saved = data(save(clerk, rate, today));
        assertThat(saved.path("is_draft").asBoolean()).isTrue();
        String draft = saved.path("id").asText();
        assertThat(state(rate, draft)).isEqualTo("active|true|" + user("c"));
        assertRefused(isolated(() -> activate(clerk, rate, draft)), 403, "PERMISSION_DENIED");
    }

    // ───────── 1136-R2 物业费按账期取当时那一版 ─────────

    /** ① 一月起 10 元、二月起 12 元，都到日换过了，再补一月的账单仍按 10 元，账单记着一月那一版。修前只有一份单价、覆盖即改：断言红。 */
    @Test
    void lateBillUsesTheRateOfItsOwnMonth() throws Exception {
        String ten = approved(1000, m1.atDay(1));
        activation.activateDue(noon(m1.atDay(2)));
        String twelve = approved(1200, m2.atDay(1));
        activation.activateDue(noon(m2.atDay(2)));
        assertBilled(m1, 1000, ten);
        assertBilled(m2, 1200, twelve);
    }

    /** ② 月中换价，当月整月仍按月初那一版，下个月才按新价。 */
    @Test
    void midMonthChangeCountsFromNextMonth() throws Exception {
        String ten = approved(1000, m1.atDay(1));
        activation.activateDue(noon(m1.atDay(2)));
        String twelve = approved(1200, m2.atDay(15));
        activation.activateDue(noon(m2.atDay(16)));
        assertBilled(m2, 1000, ten);
        assertBilled(m2.plusMonths(1), 1200, twelve);
    }

    /** ③ 第一版就从月中起用，当月也能出账；再往前的月份没有单价，出不了。④ 只有草案时等同没配单价。 */
    @Test
    void firstVersionFromMidMonthCoversThatMonthAndDraftCoversNone() throws Exception {
        String draft = data(rate(drafter, 1200, m1.atDay(15))).path("id").asText();
        assertRefused(isolated(() -> bill(m1)), 400, "PROPERTY_FEE_RATE_NOT_FOUND");
        data(activate(reviewer, kinds().getFirst(), draft));
        assertRefused(isolated(() -> bill(m1.minusMonths(1))), 400, "PROPERTY_FEE_RATE_NOT_FOUND");
        assertBilled(m1, 1200, draft);
    }

    /** ⑤ 下个月 1 号起用的新价已批准也不能提前出下个月的账（第 1115 条：当月过完才出）；等那个月过完再出，用的就是它。 */
    @Test
    void nextMonthIsNotBilledAheadAndThenUsesTheApprovedComingVersion() throws Exception {
        approved(1000, today);
        String twelve = approved(1200, m1.atDay(1));
        assertRefused(isolated(() -> sendBill(m1)), 409, "PROPERTY_FEE_PERIOD_NOT_ENDED");
        assertBilled(m1, 1200, twelve);
    }

    /** ⑥ 同一个生效日先批错 100 元、后批对 10 元：到日前后都按后批的 10 元。 */
    @Test
    void laterApprovalOnTheSameDayWins() throws Exception {
        // 先批那版的编号定成倒序必排在前，取数少了排除或排序都必红，不看随机编号的运气。
        jdbc.update("UPDATE property_fee_rates SET id = ? WHERE id = ?", "pfr_zz_" + s, approved(10000, m1.atDay(1)));
        String right = approved(1000, m1.atDay(1));
        assertBilled(m1, 1000, right);
        activation.activateDue(noon(m1.atDay(2)));
        assertBilled(m1.plusMonths(1), 1000, right);
    }

    /** ⑦ 当天批错、当天再批对，之后又换过下一版：补出当天所在月份仍按对的那一版。 */
    @Test
    void sameDayCorrectionStillAppliesAfterTheNextVersion() throws Exception {
        // 先批那版的编号定成倒序必排在前，取数少了排除或排序都必红，不看随机编号的运气。
        jdbc.update("UPDATE property_fee_rates SET id = ? WHERE id = ?", "pfr_zz_" + s, approved(10000, today));
        String right = approved(1000, today);
        approved(1200, m1.atDay(1));
        activation.activateDue(noon(m1.atDay(2)));
        assertBilled(YearMonth.from(today), 1000, right);
    }

    // ───────── 1136-R4 会员等级、签到、生日 ─────────

    /** ①④ 转正前等级接口仍是旧倍率，转正后才换；配置列表看得到上一版的旧值和起用日，撤回的草案不出现。修前保存就改了在用的值：断言红。 */
    @Test
    void levelMultiplierChangesOnlyAfterApprovalAndHistoryStays() throws Exception {
        nationwide();
        String old = approved(SILVER, 11000, today);
        String next = data(level(drafter, SILVER, 12000, today)).path("id").asText();
        assertThat(multiplierInUse(SILVER)).isEqualTo(11000);
        data(activate(reviewer, kind("member_level"), next));
        assertThat(multiplierInUse(SILVER)).isEqualTo(12000);

        String withdrawn = data(level(drafter, SILVER, 13000, today)).path("id").asText();
        withdraw("member_level", withdrawn);
        List<String> rows = new ArrayList<>();
        data(mockMvc.perform(get(LOYALTY + "member-levels").with(drafter))).path("items").forEach(row -> rows.add(String.join("|", row.path("id").asText(),
                row.path("status").asText(), row.path("is_draft").asText(), row.path("point_multiplier_basis_points").asText(),
                row.path("effective_from").asText(), row.path("updated_by").asText())));
        assertThat(rows).containsExactly(next + "|active|false|12000|" + today + "|" + user("b"), old + "|inactive|false|11000|" + today + "|" + user("b"));
    }

    /** ② 六个等级已满，再提一个新编码的拒绝；已有编码照常提新版本。 */
    @Test
    void seventhLevelIsRefused() throws Exception {
        nationwide();
        for (int rank = 0; rank < LEVELS.size(); rank++) {
            inUse(rank, 10000 + rank * 1000);
        }
        MvcResult refused = isolated(() -> save(drafter, levelKind("lv6_" + s, "至尊", 6, 20000), today));
        assertRefused(refused, 400, "VALIDATION_FAILED");
        assertThat(body(refused).path("message").asText()).contains("会员固定六个等级");
        data(level(drafter, 5, 16000, today));
    }

    /** ③ 生日规则全国只一份：改名、改倍率都是它的新版本，在用的只有一行。 */
    @Test
    void renamedBirthdayRuleIsANewVersionOfTheSameRule() throws Exception {
        nationwide();
        Kind twice = kind("birthday_rule");
        String first = data(save(drafter, twice, today)).path("id").asText();
        data(activate(reviewer, twice, first));
        Kind renamed = new Kind(twice.type(), twice.table(), twice.path(), twice.body().replace("生日双倍", "生日三倍")
                .replace("\"multiplier_basis_points\": 20000", "\"multiplier_basis_points\": 30000"), twice.summary());
        String second = data(save(drafter, renamed, today)).path("id").asText();
        data(activate(reviewer, twice, second));
        assertThat(jdbc.queryForList("SELECT id FROM customer_birthday_rules WHERE status = 'active' AND NOT is_draft", String.class)).containsExactly(second);
    }

    /** ⑤ 签到档位的草案不影响当天签到发分；签到记录写明用的是哪一版。 */
    @Test
    void checkInAwardFollowsTheVersionInUse() throws Exception {
        nationwide();
        String five = data(tier(drafter, 1, 5)).path("id").asText();
        data(activate(reviewer, kind("check_in_tier"), five));
        String fifty = data(tier(drafter, 1, 50)).path("id").asText();
        assertCheckedIn("a", 5, five);
        data(activate(reviewer, kind("check_in_tier"), fifty));
        assertCheckedIn("b", 50, fifty);
    }

    /** 1127-R1（BSM:830「按连续天数阶梯奖励积分」，没有按综合体设档；BSM:820 会员全国一个身份）：只管本综合体的人提交签到奖励 403、不落库。修前返回 200、存成本综合体那一档：断言红。 */
    @Test
    void checkInTierNeedsANationwideGrant() throws Exception {
        assertRefused(isolated(() -> {
            ResultActions refused = tier(drafter, 1, 100);
            assertThat(jdbc.queryForObject("SELECT count(*) FROM customer_check_in_tiers", Integer.class)).as("没有全国授权的人存不下").isZero();
            return refused;
        }), 403, "FORBIDDEN");
    }

    /** 1127-R1：请求里多带了综合体编号，存下来的也是全平台那一档，转正后客人签到就按它发。修前存成本综合体档，发奖取不到、客人得 0 分：断言红。 */
    @Test
    void checkInTiersAreNationwideOnly() throws Exception {
        nationwide();
        String id = data(postJson(drafter, LOYALTY + "check-in-tiers", """
                {"idempotency_key": "%s", "project_id": "%s", "streak_days": 1, "award_points": 100, "min_award_points": 0, "max_award_points": 1000,
                 "effective_from": "%s"}""".formatted(key(), project, today))).path("id").asText();
        data(activate(reviewer, kind("check_in_tier"), id));
        assertCheckedIn("n", 100, id);
        assertThat(jdbc.queryForObject("SELECT project_id IS NULL FROM customer_check_in_tiers WHERE id = ?", Boolean.class, id)).isTrue();
    }

    // ───────── 1140-R1 等级倍率逐级递增 ─────────

    /** ① 银卡提到和金卡一样高、金卡降到和银卡一样低、排序和别的等级重复，都拒绝并写明和哪一级冲突。修前都能存：断言红。 */
    @Test
    void multiplierMustStayBetweenTheNeighbouringLevels() throws Exception {
        nationwide();
        inUse(SILVER, 11000);
        inUse(GOLD, 13000);
        assertNotAscending(isolated(() -> level(drafter, SILVER, 13000, today)), "「金卡」", "1.3 倍", "请先提交「金卡」");
        assertNotAscending(isolated(() -> level(drafter, GOLD, 11000, today)), "「银卡」", "1.1 倍", "请先提交「银卡」");
        assertNotAscending(isolated(() -> save(drafter, levelKind("lv9_" + s, "白金", GOLD, 14000), today)), "「金卡」", "排序");
    }

    /** ② 六级整体上调，从黑钻往下逐级提交、逐级批准，每一步在用的倍率都递增。 */
    @Test
    void raisingEveryLevelFromTheTopDownPasses() throws Exception {
        nationwide();
        for (int rank = 0; rank < LEVELS.size(); rank++) {
            inUse(rank, 10000 + rank * 1000);
        }
        for (int rank = LEVELS.size() - 1; rank >= 0; rank--) {
            approved(rank, 11000 + rank * 1000, today);
            assertAscendingInUse();
        }
        assertThat(multiplierInUse(5)).isEqualTo(16000);
    }

    /** ③ 先交银卡被拒，照提示先交金卡后能提交；批准也得先批金卡。 */
    @Test
    void lowerLevelCanBeRaisedAfterTheHigherOne() throws Exception {
        nationwide();
        inUse(SILVER, 11000);
        inUse(GOLD, 12000);
        assertNotAscending(isolated(() -> level(drafter, SILVER, 12000, today)), "请先提交「金卡」");
        String gold = data(level(drafter, GOLD, 13000, today)).path("id").asText();
        String silver = data(level(drafter, SILVER, 12000, today)).path("id").asText();
        assertNotAscending(isolated(() -> activate(reviewer, kind("member_level"), silver)), "请先批准「金卡」");
        data(activate(reviewer, kind("member_level"), gold));
        data(activate(reviewer, kind("member_level"), silver));
        assertThat(multiplierInUse(SILVER)).isEqualTo(12000);
    }

    /** ④ 银卡照着金卡的草案提交，金卡草案撤回后，银卡批不了。 */
    @Test
    void approvalIgnoresAWithdrawnNeighbourDraft() throws Exception {
        nationwide();
        inUse(GOLD, 12000);
        String gold = data(level(drafter, GOLD, 13000, today)).path("id").asText();
        String silver = data(level(drafter, SILVER, 12000, today)).path("id").asText();
        withdraw("member_level", gold);
        assertNotAscending(isolated(() -> activate(reviewer, kind("member_level"), silver)), "「金卡」", "1.2 倍");
    }

    /** ⑤ 最高权限本人整体下调，从新乐会员往上逐级提交，当场生效。 */
    @Test
    void masterLowersEveryLevelFromTheBottomUp() throws Exception {
        RequestPostProcessor master = web.master();
        for (int rank = 0; rank < LEVELS.size(); rank++) {
            inUse(rank, 11000 + rank * 1000);
        }
        for (int rank = 0; rank < LEVELS.size(); rank++) {
            data(level(master, rank, 10000 + rank * 1000, today));
            assertThat(multiplierInUse(rank)).isEqualTo(10000 + rank * 1000);
            assertAscendingInUse();
        }
    }

    /** ⑥ 金卡 20 天后起 1.5 倍已批准、眼下仍是 1.3 倍，银卡 10 天后起 1.4 倍，中间这 10 天会超过金卡，拒绝。 */
    @Test
    void comingRaiseOfTheHigherLevelDoesNotCoverTheDaysBeforeIt() throws Exception {
        nationwide();
        inUse(SILVER, 11000);
        inUse(GOLD, 13000);
        approved(GOLD, 15000, today.plusDays(20));
        assertNotAscending(isolated(() -> level(drafter, SILVER, 14000, today.plusDays(10))), "「金卡」", "1.3 倍");
        data(level(drafter, SILVER, 14000, today.plusDays(20)));
    }

    /** ⑦ 银卡、金卡都已批准 20 天后下调，15 天后起的银卡中间版只用到那一天，和金卡 20 天后的倍率不冲突，应当放行。 */
    @Test
    void versionReplacedBeforeTheNeighbourChangesIsAllowed() throws Exception {
        nationwide();
        inUse(SILVER, 11000);
        inUse(GOLD, 12000);
        approved(SILVER, 10500, today.plusDays(20));
        approved(GOLD, 11000, today.plusDays(20));
        String between = approved(SILVER, 11500, today.plusDays(15));
        activation.activateDue(noon(today.plusDays(16)));
        assertThat(state(kind("member_level"), between)).startsWith("active|false");
        activation.activateDue(noon(today.plusDays(21)));
        assertThat(multiplierInUse(SILVER)).isEqualTo(10500);
        assertAscendingInUse();
    }

    // ───────── 夹具 ─────────

    private List<Kind> kinds() {
        return List.of(
                new Kind("property_fee_rate", "property_fee_rates", RATES, "\"project_id\": \"" + project + "\", \"rate_per_square_meter_cent\": 1050,"
                        + " \"min_rate_per_square_meter_cent\": 100, \"max_rate_per_square_meter_cent\": 100000",
                        List.of("钱数版本综合体" + s, "10.50 元", "1.00", "1000.00")),
                new Kind("refund_authority_limit", "refund_authority_limits", LIMITS, "\"project_id\": \"" + project + "\", \"subject_type\": \"staff\","
                        + " \"subject_id\": \"" + user("a") + "\", \"refund_domain\": \"finance\", \"limit_amount_cent\": 50000,"
                        + " \"min_limit_amount_cent\": 0, \"max_limit_amount_cent\": 1000000",
                        List.of("钱数版本综合体" + s, user("a"), "财务退款", "500.00 元", "0.00", "10000.00")),
                new Kind("check_in_tier", "customer_check_in_tiers", LOYALTY + "check-in-tiers", "\"streak_days\": 7,"
                        + " \"award_points\": 60, \"min_award_points\": 0, \"max_award_points\": 1000",
                        List.of("全国", "连续签到 7 天", "60 积分", "下限 0", "上限 1000")),
                levelKind(code(GOLD), "金卡", GOLD, 12000),
                new Kind("birthday_rule", "customer_birthday_rules", LOYALTY + "birthday-rules", "\"rule_name\": \"生日双倍\","
                        + " \"window_type\": \"birthday_day\", \"multiplier_basis_points\": 20000, \"min_multiplier_basis_points\": 15000,"
                        + " \"max_multiplier_basis_points\": 30000", List.of("全国", "生日双倍", "生日当天", "2 倍", "1.5 倍", "3 倍")));
    }

    private Kind kind(String type) {
        return kinds().stream().filter(kind -> kind.type().equals(type)).findFirst().orElseThrow();
    }

    private static Kind levelKind(String code, String name, int rank, int multiplier) {
        return new Kind("member_level", "customer_member_levels", LOYALTY + "member-levels", "\"level_code\": \"" + code + "\", \"level_name\": \"" + name
                + "\", \"level_rank\": " + rank + ", \"upgrade_threshold\": " + rank * 1000 + ", \"min_upgrade_threshold\": 0, \"max_upgrade_threshold\": 90000,"
                + " \"point_multiplier_basis_points\": " + multiplier + ", \"min_point_multiplier_basis_points\": 10000,"
                + " \"max_point_multiplier_basis_points\": 30000", List.of("全国", "「" + name + "」", rank * 1000 + " 成长值", "90000", "1.2 倍", "3 倍"));
    }

    private String code(int rank) {
        return "lv" + rank + "_" + s;
    }

    /** 全国通用的配置要全部项目范围的授权才能提交和转正。 */
    private void nationwide() {
        for (String tag : List.of("a", "b")) {
            jdbc.update("UPDATE roles SET view_all_projects = TRUE WHERE id = ?", "role_" + user(tag));
        }
    }

    /** 一档已经在用的等级。 */
    private void inUse(int rank, int multiplier) {
        jdbc.update("INSERT INTO customer_member_levels (id, level_code, level_name, level_rank, upgrade_threshold, point_multiplier_basis_points, status)"
                + " VALUES (?, ?, ?, ?, ?, ?, 'active')", "bcv_l" + rank + "_" + s, code(rank), LEVELS.get(rank), rank, rank * 1000, multiplier);
    }

    private ResultActions level(RequestPostProcessor who, int rank, int multiplier, LocalDate from) throws Exception {
        return save(who, levelKind(code(rank), LEVELS.get(rank), rank, multiplier), from);
    }

    /** 甲提交、乙转正一版等级，返回那一版的编号。 */
    private String approved(int rank, int multiplier, LocalDate from) throws Exception {
        JsonNode saved = data(level(drafter, rank, multiplier, from));
        assertThat(saved.path("is_draft").asBoolean()).as("提交后是草案").isTrue();
        data(activate(reviewer, kind("member_level"), saved.path("id").asText()));
        return saved.path("id").asText();
    }

    /** 等级接口回的在用倍率，按排序。 */
    private List<JsonNode> levelsInUse() throws Exception {
        List<JsonNode> rows = new ArrayList<>();
        data(mockMvc.perform(get("/api/v1/loyalty/member-levels").with(drafter))).path("items").forEach(rows::add);
        return rows;
    }

    private int multiplierInUse(int rank) throws Exception {
        return levelsInUse().stream().filter(row -> code(rank).equals(row.path("level_code").asText())).findFirst().orElseThrow()
                .path("point_multiplier_basis_points").asInt();
    }

    private void assertAscendingInUse() throws Exception {
        assertThat(levelsInUse().stream().map(row -> row.path("point_multiplier_basis_points").asInt()).toList()).isSorted().doesNotHaveDuplicates();
    }

    private void assertNotAscending(MvcResult result, String... words) throws Exception {
        assertRefused(result, 409, NOT_ASCENDING);
        assertThat(body(result).path("message").asText()).contains(words);
    }

    private void withdraw(String type, String id) throws Exception {
        data(postJson(drafter, BASE + "/" + type + "/" + id + "/withdraw", "{\"idempotency_key\": \"%s\"}".formatted(key())));
    }

    /** 一档全国的连续签到奖励，今天起。 */
    private ResultActions tier(RequestPostProcessor who, int days, int points) throws Exception {
        return postJson(who, LOYALTY + "check-in-tiers", """
                {"idempotency_key": "%s", "streak_days": %d, "award_points": %d, "min_award_points": 0, "max_award_points": 1000,
                 "effective_from": "%s"}""".formatted(key(), days, points, today));
    }

    /** 一位新客人今天签到，发了多少分、记的是哪一版档位。 */
    private void assertCheckedIn(String tag, long points, String tierId) {
        String customer = "bcv_c_" + tag + "_" + s;
        Instant now = Instant.now();
        customers.saveCustomer(new CustomerRecord(customer, "139" + s.substring(s.length() - 7) + tag.charAt(0) % 10, "***", "active", null, now, now, now));
        assertThat(loyalty.checkIn(customer, "miniapp").awardedPoints()).isEqualTo(points);
        assertThat(jdbc.queryForObject("SELECT tier_id FROM customer_check_ins WHERE customer_id = ?", String.class, customer)).isEqualTo(tierId);
    }

    private String user(String tag) {
        return "usr_bcv_" + tag + "_" + s;
    }

    private RequestPostProcessor finance(String tag) throws Exception {
        return web.staff(user(tag), "staff", project, null, "settlement.config.view", "settlement.config.manage", "finance.property_fee.manage",
                "refund.authority.view", "refund.authority.manage", "customer.loyalty.view", "customer.loyalty.manage");
    }

    private ResultActions save(RequestPostProcessor who, Kind kind, LocalDate from) throws Exception {
        return postJson(who, kind.path(), "{\"idempotency_key\": \"%s\", %s, \"effective_from\": \"%s\"}".formatted(key(), kind.body(), from));
    }

    private ResultActions rate(RequestPostProcessor who, long cent, LocalDate from) throws Exception {
        return postJson(who, RATES, """
                {"idempotency_key": "%s", "project_id": "%s", "rate_per_square_meter_cent": %d, "min_rate_per_square_meter_cent": 100,
                 "max_rate_per_square_meter_cent": 100000, "effective_from": "%s"}""".formatted(key(), project, cent, from));
    }

    private ResultActions limit(RequestPostProcessor who, String projectId, long cent) throws Exception {
        return postJson(who, LIMITS, """
                {"idempotency_key": "%s", "subject_type": "staff", "subject_id": "%s", "refund_domain": "all", "limit_amount_cent": %d,
                 "min_limit_amount_cent": 0, "max_limit_amount_cent": 1000000, "project_id": %s, "effective_from": "%s"}"""
                .formatted(key(), user("a"), cent, projectId == null ? "null" : "\"" + projectId + "\"", today));
    }

    /** 甲提交、乙转正一版单价，返回那一版的编号。 */
    private String approved(long cent, LocalDate from) throws Exception {
        JsonNode saved = data(rate(drafter, cent, from));
        assertThat(saved.path("is_draft").asBoolean()).as("提交后是草案").isTrue();
        data(activate(reviewer, kinds().getFirst(), saved.path("id").asText()));
        return saved.path("id").asText();
    }

    /** 单价只能填今天起生效的，账单只能出已经过完的月份：出账时把单价和账期一起往前挪两年，出完挪回来，两者先后关系不变。 */
    private ResultActions bill(YearMonth month) throws Exception {
        jdbc.update("UPDATE property_fee_rates SET effective_from = effective_from - interval '2 years' WHERE project_id = ?", project);
        ResultActions sent = sendBill(month.minusYears(2));
        jdbc.update("UPDATE property_fee_rates SET effective_from = effective_from + interval '2 years' WHERE project_id = ?", project);
        return sent;
    }

    private ResultActions sendBill(YearMonth month) throws Exception {
        return postJson(drafter, BILLS, "{\"idempotency_key\": \"%s\", \"project_id\": \"%s\", \"period\": \"%s\", \"merchant_ids\": [\"%s\"]}"
                .formatted(key(), project, month, shop));
    }

    /** 该月出账一笔：单价与所用那一版的编号（返回与落库一致），金额＝单价 × 10 平方米。 */
    private void assertBilled(YearMonth month, long cent, String rateId) throws Exception {
        JsonNode bills = data(bill(month));
        assertThat(bills).hasSize(1);
        assertThat(bills.get(0).path("rate_per_square_meter_cent").asLong()).as(month + " 的单价").isEqualTo(cent);
        assertThat(bills.get(0).path("amount_cent").asLong()).isEqualTo(cent * 10);
        assertThat(bills.get(0).path("rate_id").asText()).as(month + " 用的那一版").isEqualTo(rateId);
        assertThat(jdbc.queryForObject("SELECT rate_id FROM property_fee_bills WHERE project_id = ? AND period = ?", String.class, project,
                month.minusYears(2).toString())).isEqualTo(rateId);
    }

    private ResultActions activate(RequestPostProcessor who, Kind kind, String id) throws Exception {
        return mockMvc.perform(post(BASE + "/" + kind.type() + "/" + id + "/activate").with(who));
    }

    private String state(Kind kind, String id) {
        return jdbc.queryForObject("SELECT concat_ws('|', status, is_draft::text, updated_by) FROM " + kind.table() + " WHERE id = ?", String.class, id);
    }

    private JsonNode queued(Kind kind, String id) throws Exception {
        List<JsonNode> rows = new ArrayList<>();
        data(mockMvc.perform(get(BASE + "/overview").with(reviewer))).path("pending_drafts").forEach(row -> {
            if (kind.type().equals(row.path("config_group").asText()) && id.equals(row.path("id").asText())) {
                rows.add(row);
            }
        });
        assertThat(rows).as(kind.type() + " 在待批准队列里").hasSize(1);
        return rows.getFirst();
    }

    /** 该类列表里的那一版。 */
    private JsonNode listed(Kind kind, String id) throws Exception {
        JsonNode rows = data(mockMvc.perform(get(kind.path() + "?project_id=" + project).with(drafter)));
        for (JsonNode row : rows.isArray() ? rows : rows.path("items")) {
            if (id.equals(row.path("id").asText())) {
                return row;
            }
        }
        throw new AssertionError(kind.type() + " 列表里没有 " + id);
    }

    private static Instant noon(LocalDate day) {
        return day.atTime(12, 0).atZone(LocalZone.ID).toInstant();
    }

    private String key() {
        return "bcv-" + (++seq) + "-" + s;
    }

    private ResultActions postJson(RequestPostProcessor who, String path, String body) throws Exception {
        return mockMvc.perform(post(path).with(who).contentType(MediaType.APPLICATION_JSON).content(body));
    }

    private void assertRefused(MvcResult result, int status, String code) throws Exception {
        assertThat(result.getResponse().getStatus()).as(result.getResponse().getContentAsString(StandardCharsets.UTF_8)).isEqualTo(status);
        assertThat(body(result).path("detail_code").asText()).isEqualTo(code);
    }

    /** 预期失败的请求放在保存点里发，不把测试事务标成只能回滚；失败留痕走独立连接，不受保存点回滚影响。 */
    private MvcResult isolated(Request call) {
        TransactionTemplate savepoint = new TransactionTemplate(transactions);
        savepoint.setPropagationBehavior(TransactionDefinition.PROPAGATION_NESTED);
        return savepoint.execute(tx -> {
            try {
                MvcResult result = call.perform().andReturn();
                tx.setRollbackOnly();
                return result;
            } catch (Exception error) {
                throw new IllegalStateException(error);
            }
        });
    }

    interface Request {
        ResultActions perform() throws Exception;
    }

    private JsonNode body(MvcResult result) throws Exception {
        return json.readTree(result.getResponse().getContentAsString(StandardCharsets.UTF_8));
    }

    private JsonNode data(ResultActions call) throws Exception {
        MvcResult result = call.andReturn();
        assertThat(result.getResponse().getStatus()).as(result.getResponse().getContentAsString(StandardCharsets.UTF_8)).isEqualTo(200);
        return body(result).path("data");
    }
}
