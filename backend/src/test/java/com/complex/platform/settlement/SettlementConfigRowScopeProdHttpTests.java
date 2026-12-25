package com.complex.platform.settlement;

// 文件版本：V0.02

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import com.complex.platform.support.InternalPayDayFixtures;
import com.complex.platform.support.WebLoginFixture;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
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
 * 第 1135 条（PGM:659「普通岗位没有跨项目查看权；只有项目之上的获授权岗位才可以跨项目汇总」）：
 * 结算配置中心各写口、转正、撤回、下线按配置所属综合体核范围（1135-R2），付账日、钱路与发薪日的提交和审批同一口径（1135-R3）。
 *
 * <p>prod 档真实网页登录、真实角色、蛇形键：甲、乙两个综合体各两名只管本家的财务，两名勾了「可以查看全部项目」的，一名只逐个勾了乙的。
 * 夹具随测试事务回滚；预期失败的请求放进保存点发。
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
class SettlementConfigRowScopeProdHttpTests {

    private static final String BASE = "/api/v1/settlement/config";
    private static final String PAY_DAYS = "/api/v1/settlement/internal-pay-days/rules";
    private static final String MANAGE = "settlement.config.manage";
    private static final String BILL = "finance.turnover_rent.bill";
    private static final String NATIONWIDE = "这份配置全国通用，要有全部项目范围的授权";
    private static final String NATIONWIDE_PAY_DAY = "付账日与钱路指派全国通用，要有全部项目范围的授权";

    @DynamicPropertySource
    static void masterPublicKey(DynamicPropertyRegistry registry) {
        WebLoginFixture.masterPublicKey(registry);
    }

    @Autowired private MockMvc mockMvc;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private PlatformTransactionManager transactions;

    private final ObjectMapper json = new ObjectMapper();
    private final String s = String.valueOf(System.nanoTime());
    private final String a = "crs_a_" + s;
    private final String b = "crs_b_" + s;
    private final String barA = "crs_ba_" + s;
    private final String barB = "crs_bb_" + s;
    private WebLoginFixture web;
    private RequestPostProcessor financeA;
    private RequestPostProcessor secondA;
    private RequestPostProcessor financeB;
    private RequestPostProcessor secondB;
    private RequestPostProcessor wide;
    private RequestPostProcessor secondWide;
    private LocalDate later;
    private int seq;

    @BeforeEach
    void seed() throws Exception {
        web = new WebLoginFixture(mockMvc, jdbc);
        for (String id : List.of(a, b)) {
            String name = id.equals(a) ? "配置范围甲" : "配置范围乙";
            jdbc.update("INSERT INTO projects (id, venue_type, name, status, created_at, updated_at) VALUES (?, 'complex', ?, 'active', now(), now())",
                    id, name + "综合体" + s);
            jdbc.update("INSERT INTO merchants (id, merchant_name, merchant_type, status, project_id, created_at, updated_at)"
                    + " VALUES (?, ?, 'bar', 'active', ?, now(), now())", id.equals(a) ? barA : barB, name + "酒吧" + s, id);
        }
        financeA = finance("a1", a);
        secondA = finance("a2", a);
        financeB = finance("b1", b);
        secondB = finance("b2", b);
        wide = finance("w1", a);
        secondWide = finance("w2", b);
        jdbc.update("UPDATE roles SET view_all_projects = TRUE WHERE id IN (?, ?)", "role_" + user("w1"), "role_" + user("w2"));
        later = LocalDate.parse(data(mockMvc.perform(get(BASE + "/business-date").with(wide))).path("business_date").asText()).plusDays(3);
    }

    /**
     * ① 只管甲的人：各写口替乙存 403、存全国通用的 403 并说明要有全部项目范围，留失败痕；只逐个勾了乙的人能存乙、不能存全国的；
     * 勾了「可以查看全部项目」的两类都能存。修前各写口只核权限码加平台域：第一个断言即红。
     */
    @Test
    void everySaveNeedsTheProjectAndNationwideOnesNeedAllProjects() throws Exception {
        // 改提成率须先有该酒吧的提成通告期。
        for (String bar : List.of(barA, barB)) {
            jdbc.update("INSERT INTO bar_commission_notice_periods (id, merchant_id, project_id, notice_days, min_days, max_days, effective_from, updated_by)"
                    + " VALUES (?, ?, ?, 3, 1, 5, DATE '2020-01-01', '配置范围夹具')", "crs_np_" + bar, bar, bar.equals(barA) ? a : b);
        }
        String from = ", \"effective_from\": \"" + later + "\"";
        String[][] saves = {
                {"/distribution-method", "\"method_type\": \"by_rank_tier\", \"special_approval_term_value\": 3, \"special_approval_term_unit\": \"month\","
                        + " \"special_approval_term_min_value\": 1, \"special_approval_term_max_value\": 6" + from},
                {"/comprehensive-service-fee", "\"fee_bps\": 500, \"min_fee_value\": 1, \"max_fee_value\": 10000" + from},
                {"/channel-fee", wechatFee(60)},
                {"/commission-rate", "\"role_type\": \"sales\", \"rate_bp\": 1800, \"min_rate_bp\": 0, \"max_rate_bp\": 10000" + from},
                {"/pass-gift-cost", "\"prededuct_mode\": \"by_ticket_amount\", \"ticket_gift_amount_cent\": 300,"
                        + " \"ticket_gift_amount_min_cent\": 0, \"ticket_gift_amount_max_cent\": 5000" + from},
                {"/rank-tiers", "\"tiers\": [{\"rank_from\": 1, \"rank_to\": 1, \"share_bps\": 10000}]"},
                {"/revenue-stream-attribution", "\"revenue_stream\": \"table_dining\", \"beneficiary_kind\": \"per_merchant\"" + from},
                {"/distribution-scheme", "\"tiers\": [{\"participant_count\": 1, \"rank_no\": 1, \"share_bps\": 10000, \"min_bps\": 9000,"
                        + " \"max_bps\": 10000}], \"first_segment\": []"}};
        for (String[] save : saves) {
            refusedByProject(save[0], () -> save(financeA, save[0], b, save[1]));
            refusedNationwide(save[0], () -> save(financeA, save[0], null, save[1]));
            data(save(financeA, save[0], a, save[1]));
        }
        String[][] nationwideOnly = {
                {"/combo-discount", "\"rounding_tolerance_cent\": 500, \"rounding_tolerance_min_cent\": 0, \"rounding_tolerance_max_cent\": 1000" + from},
                {"/high-value-threshold", "\"high_value_threshold_cent\": 400000, \"high_value_threshold_min_cent\": 100000,"
                        + " \"high_value_threshold_max_cent\": 1000000, \"reason\": \"按近一年到货价复核\"" + from},
                {"/distribution-scheme/notice-period", "\"period_value\": 2, \"period_unit\": \"month\", \"min_value\": 1, \"max_value\": 3" + from}};
        for (String[] save : nationwideOnly) {
            refusedNationwide(save[0], () -> save(financeA, save[0], null, save[1]));
            data(save(wide, save[0], null, save[1]));
        }
        refusedNationwide("/rank-tiers/activate", () -> save(secondA, "/rank-tiers/activate", null, "\"tiers\": null"));
        refusedByProject("/rank-tiers/activate", () -> save(financeB, "/rank-tiers/activate", a, "\"tiers\": null"));
        data(save(secondA, "/rank-tiers/activate", a, "\"tiers\": null"));
        assertThat(jdbc.queryForObject("SELECT count(*) FROM audit_events WHERE event_name = 'settlement.config.channel_fee_configs.update_failed'"
                + " AND actor_id = ?", Integer.class, user("a1"))).as("失败留痕").isEqualTo(2);

        RequestPostProcessor ticked = finance("t1", a);
        jdbc.update("INSERT INTO role_viewable_projects (role_id, viewable_id) VALUES (?, ?)", "role_" + user("t1"), b);
        data(save(ticked, "/channel-fee", b, wechatFee(60)));
        refusedNationwide("只逐个勾了乙", () -> save(ticked, "/channel-fee", null, wechatFee(60)));
        data(save(wide, "/channel-fee", null, wechatFee(60)));
        data(save(wide, "/channel-fee", b, wechatFee(70)));
    }

    /** ② 乙的渠道费草案：只管甲的转正、下线、撤回都 403，乙的另一名财务转正成功。 */
    @Test
    void draftOfAnotherProjectCannotBeApprovedArchivedOrWithdrawn() throws Exception {
        data(save(financeB, "/channel-fee", b, wechatFee(60)));
        String draft = channelDraft(b);
        refusedByProject("转正", () -> activate(financeA, "channel_fee", draft));
        refusedByProject("下线", () -> archive(financeA, "channel_fee", draft));
        refusedByProject("撤回", () -> withdraw(financeA, "channel_fee", draft));
        data(activate(secondB, "channel_fee", draft));
        assertThat(jdbc.queryForObject("SELECT status FROM channel_fee_configs WHERE id = ?", String.class, draft)).isEqualTo("scheduled");
    }

    /** ③ 全国通用的草案：只管甲的转正、撤回 403，另一名有全部项目范围的转正成功；分账方案的转正同口径。 */
    @Test
    void nationwideDraftIsApprovedByAnotherPersonWithAllProjects() throws Exception {
        data(save(wide, "/channel-fee", null, wechatFee(60)));
        String draft = channelDraft(null);
        refusedNationwide("转正", () -> activate(financeA, "channel_fee", draft));
        refusedNationwide("撤回", () -> withdraw(financeA, "channel_fee", draft));
        data(activate(secondWide, "channel_fee", draft));

        String scheme = data(save(financeB, "/distribution-scheme", b, "\"tiers\": [{\"participant_count\": 1, \"rank_no\": 1,"
                + " \"share_bps\": 10000, \"min_bps\": 9000, \"max_bps\": 10000}], \"first_segment\": []")).asText();
        refusedByProject("方案转正", () -> mockMvc.perform(post(BASE + "/distribution-scheme/" + scheme + "/activate").with(financeA)));
        refusedByProject("方案撤回", () -> withdraw(financeA, "distribution_scheme", scheme));
        data(mockMvc.perform(post(BASE + "/distribution-scheme/" + scheme + "/activate").with(secondB)));
    }

    /**
     * ④ 只带酒吧的按酒吧所属综合体核（提成通告期、每客分账额）；抽成规则草案按合同综合体核；收入归属规则按规则里的商户核、默认规则按全国核。
     */
    @Test
    void merchantAndContractRowsAreCheckedByTheirProject() throws Exception {
        String notice = "\"notice_days\": 3, \"min_days\": 1, \"max_days\": 5, \"effective_from\": \"" + later + "\"";
        refusedByProject("提成通告期", () -> save(financeA, "/commission-notice-period", null, "\"merchant_id\": \"" + barB + "\", " + notice));
        data(save(financeA, "/commission-notice-period", null, "\"merchant_id\": \"" + barA + "\", " + notice));
        refusedByProject("每客分账额", () -> save(financeA, "/merchant-rate", null, "\"merchant_id\": \"" + barB + "\", \"per_guest_cent\": 1000"));

        String contract = contractOfB();
        String rule = "crs_trr_" + s;
        jdbc.update("INSERT INTO turnover_rent_rules (id, contract_id, merchant_id, rule_name, rate_bps, effective_from, status, is_draft, updated_by)"
                + " VALUES (?, ?, ?, '配置范围抽成', 1000, DATE '2041-01-01', 'active', TRUE, 'crs_drafter')", rule, contract, barB);
        refusedByProject("抽成规则转正", () -> activate(financeA, "turnover_rent_rule", rule));
        data(activate(financeB, "turnover_rent_rule", rule));

        for (String merchant : new String[] {barB, null}) {
            String id = "crs_mrar_" + (merchant == null ? "d" : "b") + s;
            jdbc.update("INSERT INTO merchant_revenue_attribution_rules (id, rule_scope, merchant_id, revenue_source, attribution_mode, updated_by)"
                    + " VALUES (?, ?, ?, 'thirdparty', 'exclude', 'crs_drafter')",
                    id, merchant == null ? "default" : "merchant", merchant);
            if (merchant == null) {
                refusedNationwide("归属规则", () -> activate(financeA, "attribution_rule", id));
                refusedNationwide("归属规则旧口", () -> mockMvc.perform(post(BASE + "/attribution-rules/" + id + "/activate").with(financeA)));
            } else {
                refusedByProject("归属规则", () -> activate(financeA, "attribution_rule", id));
            }
        }
    }

    /**
     * 综合体和酒吧都写了的只核那个综合体（PGM:659「商户在多个项目经营的，各经营项目的员工和主项目的员工一样，可以修改、存档、删除这份商户主档案」）：
     * 酒吧主项目在甲、也在乙经营，乙的财务取得到营业日、能存能看能办「乙＋这家酒吧」的综合服务费；只管甲的存不了也看不到。
     * 修前三处都另核酒吧的主项目：营业日、保存、总览依次红。
     */
    @Test
    void barOperatingInTwoProjectsIsCheckedByTheProjectOnTheRow() throws Exception {
        jdbc.update("INSERT INTO merchant_projects (merchant_id, project_id) VALUES (?, ?)", barA, b);
        String fee = "\"merchant_id\": \"" + barA + "\", \"fee_bps\": 500, \"min_fee_value\": 1, \"max_fee_value\": 10000, \"effective_from\": \""
                + later + "\"";
        data(mockMvc.perform(get(BASE + "/business-date?project_id=" + b + "&merchant_id=" + barA).with(financeB)));
        data(save(financeB, "/comprehensive-service-fee", b, fee));
        refusedByProject("只管甲的替乙存", () -> save(financeA, "/comprehensive-service-fee", b, fee));
        String draft = jdbc.queryForObject("SELECT id FROM comprehensive_service_fee_configs WHERE project_id = ? AND merchant_id = ? AND is_draft",
                String.class, b, barA);
        assertThat(handling(overview(financeB))).containsEntry(draft, true);
        assertThat(handling(overview(financeA))).doesNotContainKey(draft);
        data(activate(secondB, "comprehensive_service_fee", draft));
    }

    /** ⑤ 乙的财务存成功后，只管甲的人拿同一请求编号重放仍 403。 */
    @Test
    void replayingAnotherProjectsRequestIsStillRefused() throws Exception {
        String body = "{\"idempotency_key\": \"%s\", \"project_id\": \"%s\", %s}".formatted(key(), b, wechatFee(60));
        data(postJson(financeB, BASE + "/channel-fee", body));
        refusedByProject("重放", () -> postJson(financeA, BASE + "/channel-fee", body));
    }

    /** ⑥ 内部结算价下线与转正是同一批人：本综合体财务（不是域主管公司的人）403，娱乐平台公司的人成功。 */
    @Test
    void internalPriceIsArchivedByTheSupervisingCompanyOnly() throws Exception {
        String id = "crs_ipc_" + s;
        jdbc.update("INSERT INTO internal_price_catalog (id, item_code, merchant_id, category, item_name, price_cent, status, is_draft, updated_by,"
                + " created_at, updated_at) VALUES (?, ?, ?, 'spirit', ?, 5000, 'active', FALSE, '配置范围夹具', now(), now())",
                id, id, barA, "本店威士忌" + s);
        assertRefused("下线", isolated(() -> archive(financeA, "internal_price_item", id)), "INTERNAL_PRICE_APPROVER_SCOPE", null);
        data(archive(web.staff(user("ent"), "staff", "be_ent_platform", null, "settlement.config.view", MANAGE), "internal_price_item", id));
        assertThat(jdbc.queryForObject("SELECT status FROM internal_price_catalog WHERE id = ?", String.class, id)).isEqualTo("inactive");
    }

    /** ⑦ 乙的渠道费草案，只管甲的人替它提超池审批申请 403；乙的人过得了范围这一关（没有超池，报的是没有超池）。 */
    @Test
    void poolOverflowApplicationFollowsTheRowScope() throws Exception {
        data(save(financeB, "/channel-fee", b, wechatFee(60)));
        String body = "\"change_type\": \"channel_fee\", \"change_id\": \"" + channelDraft(b) + "\", \"reason\": \"开业季加佣\"";
        refusedByProject("超池申请", () -> save(financeA, "/pool-overflow-applications", null, body));
        assertThat(isolated(() -> save(secondB, "/pool-overflow-applications", null, body)).getResponse().getStatus()).isNotEqualTo(403);
    }

    /**
     * ⑨ 在业务页维护的钱数同样按行核（第 1136 条）：乙的物业费单价草案只管甲的转正 403、乙的另一名财务能批，全国通用的退款额度草案只管甲的转正 403、
     * 另一名有全部项目范围的能批。⑩ 起草人只有这一类的保存权限也能撤自己的草案，别人撤不了；撤掉的不再出现在版本列表里。
     */
    @Test
    void draftsFromBusinessPagesFollowTheRowScope() throws Exception {
        RequestPostProcessor clerkB = web.staff(user("pf1"), "staff", b, null, "finance.property_fee.manage");
        RequestPostProcessor otherClerkB = web.staff(user("pf2"), "staff", b, null, "finance.property_fee.manage");
        String draft = propertyFeeDraft(clerkB);
        refusedByProject("物业费单价转正", () -> activate(financeA, "property_fee_rate", draft));
        data(activate(secondB, "property_fee_rate", draft));

        String own = propertyFeeDraft(clerkB);
        assertRefused("撤别人的草案", isolated(() -> withdraw(otherClerkB, "property_fee_rate", own)), "DRAFT_DRAFTER_ONLY", null);
        data(withdraw(clerkB, "property_fee_rate", own));
        assertThat(data(mockMvc.perform(get("/api/v1/finance/property-fee/rates?project_id=" + b).with(clerkB))).findValuesAsText("id"))
                .containsExactly(draft);

        String limit = data(postJson(web.staff(user("rf"), "platform_admin", null, null, "refund.authority.manage"),
                "/api/v1/finance/refund-authority/limits", """
                        {"idempotency_key": "%s", "subject_type": "staff", "subject_id": "%s", "refund_domain": "all", "limit_amount_cent": 1000,
                         "min_limit_amount_cent": 0, "max_limit_amount_cent": 2000, "effective_from": "%s"}""".formatted(key(), user("a1"), later)))
                .path("id").asText();
        refusedNationwide("全国退款额度转正", () -> activate(financeA, "refund_authority_limit", limit));
        data(activate(secondWide, "refund_authority_limit", limit));
    }

    /**
     * 1152-R1（规矩 48「送审的申请没批的能撤回：申请人自己撤回」）：只有出账权限的人撤得掉自己提交的抽成草案，同权限的同事、够不着乙的撤不了，撤掉的不能再批准；
     * 收入归因规则的草案由有经营参数权限的人提交，同一判断。修前这两类按 settlement.config.manage 核，起草人自己 403。
     */
    @Test
    void turnoverAndAttributionDraftsAreWithdrawnByTheirDrafter() throws Exception {
        RequestPostProcessor drafter = web.staff(user("tr1"), "staff", b, null, BILL);
        String rule = turnoverDraft(drafter);
        assertRefused("同事撤抽成草案", isolated(() -> withdraw(web.staff(user("tr2"), "staff", b, null, BILL), "turnover_rent_rule", rule)),
                "DRAFT_DRAFTER_ONLY", null);
        refusedByProject("够不着乙的撤抽成草案", () -> withdraw(web.staff(user("tr3"), "staff", a, null, BILL), "turnover_rent_rule", rule));
        data(withdraw(drafter, "turnover_rent_rule", rule));
        MvcResult late = isolated(() -> activate(secondB, "turnover_rent_rule", rule));
        assertThat(late.getResponse().getStatus()).isEqualTo(400);
        assertThat(body(late).path("detail_code").asText()).isEqualTo("DRAFT_NOT_ACTIVATABLE");

        String params = "analytics.operating_params.manage";
        RequestPostProcessor analyst = web.staff(user("op1"), "staff", b, null, params);
        String attribution = data(postJson(analyst, "/api/v1/analytics/revenue-attribution-rules", """
                {"idempotency_key": "%s", "id": "new", "rule_scope": "merchant", "merchant_id": "%s", "revenue_source": "thirdparty",
                 "attribution_mode": "exclude", "refund_attribution": "net_deduct"}""".formatted(key(), barB))).path("id").asText();
        assertRefused("同事撤归因草案", isolated(() -> withdraw(web.staff(user("op2"), "staff", b, null, params), "attribution_rule", attribution)),
                "DRAFT_DRAFTER_ONLY", null);
        data(withdraw(analyst, "attribution_rule", attribution));
        assertThat(jdbc.queryForObject("SELECT status FROM merchant_revenue_attribution_rules WHERE id = ?", String.class, attribution))
                .isEqualTo("inactive");
    }

    /** 1152-R2（规矩 48）：起草人在提交的页面查得到自己没批的草案，同权限的同事查不到，没有这类提交权限的 403，撤回后不再列出。修前没有这个接口。 */
    @Test
    void drafterFindsOwnPendingDraftsUntilTheyAreWithdrawn() throws Exception {
        RequestPostProcessor drafter = web.staff(user("tr1"), "staff", b, null, BILL);
        String rule = turnoverDraft(drafter);
        JsonNode mine = myDrafts(drafter, "turnover_rent_rule");
        assertThat(mine.findValuesAsText("id")).containsExactly(rule);
        assertThat(mine.path(0).path("config_group").asText()).isEqualTo("turnover_rent_rule");
        assertThat(mine.path(0).path("updated_by").asText()).isEqualTo(user("tr1"));
        assertThat(mine.path(0).path("summary").asText()).contains("规则=配置范围抽成", "第 1 档 10.00%");
        assertThat(myDrafts(web.staff(user("tr2"), "staff", b, null, BILL), "turnover_rent_rule")).isEmpty();
        assertRefused("没有出账权限", isolated(() -> requestMyDrafts(financeB, "turnover_rent_rule")), "PERMISSION_DENIED", null);
        data(withdraw(drafter, "turnover_rent_rule", rule));
        assertThat(myDrafts(drafter, "turnover_rent_rule")).isEmpty();
    }

    /** ⑧ 最高权限本人提交全国通用的，当场批准。 */
    @Test
    void masterSavesNationwideConfigWithoutAnotherPerson() throws Exception {
        data(save(web.master(), "/channel-fee", null, wechatFee(60)));
        assertThat(jdbc.queryForObject("SELECT count(*) FROM channel_fee_configs WHERE project_id IS NULL AND channel = 'wechat'"
                + " AND fee_layer = 'route' AND status = 'scheduled' AND NOT is_draft AND effective_from = ?", Integer.class, later)).isEqualTo(1);
    }

    /**
     * 1135-R3：三个付账日、通票分账钱路全国通用，只管甲的人提交 403，提交甲的发薪日成功；有全部项目范围的人提交后，只管甲的人批准、驳回都 403
     * 且仍待审，另一名有全部项目范围的批准成功；只管甲的人拿那次成功的请求编号重放仍 403。修前只核权限码加平台域：第一个断言即红。
     */
    @Test
    void nationwidePayDayRulesNeedAllProjects() throws Exception {
        InternalPayDayFixtures.seed(jdbc);
        String payDays = "\"kind\": \"pay_days\", \"first_pay_day\": 6, \"second_pay_day\": 16, \"third_pay_day\": 26, \"reason\": \"调整三个付账日\"";
        String route = "\"kind\": \"route\", \"route\": \"ticket_distribution\", \"statement_day\": 1, \"pay_slot\": 3, \"effective_from\": \""
                + later + "\", \"reason\": \"通票分账选第三个付账日\"";
        String salary = "\"kind\": \"salary\", \"project_id\": \"" + a + "\", \"statement_day\": 10, \"min_statement_day\": 5,"
                + " \"max_statement_day\": 15, \"effective_from\": \"" + later + "\", \"reason\": \"按综合体定发薪日\"";
        assertRefused("三个付账日", isolated(() -> submitPayDay(financeA, payDays)), "PLATFORM_SCOPE_REQUIRED", NATIONWIDE_PAY_DAY);
        assertRefused("通票分账钱路", isolated(() -> submitPayDay(financeA, route)), "PLATFORM_SCOPE_REQUIRED", NATIONWIDE_PAY_DAY);
        String salaryRule = data(submitPayDay(financeA, salary)).path("id").asText();
        refusedByProject("乙的人批甲的发薪日", () -> decidePayDay(financeB, salaryRule, key(), "approve"));
        data(decidePayDay(secondA, salaryRule, key(), "approve"));

        String rule = data(submitPayDay(wide, payDays)).path("id").asText();
        for (String decision : List.of("approve", "reject")) {
            assertRefused(decision, isolated(() -> decidePayDay(financeA, rule, key(), decision)), "PLATFORM_SCOPE_REQUIRED", NATIONWIDE_PAY_DAY);
        }
        assertThat(jdbc.queryForObject("SELECT status FROM internal_pay_day_rules WHERE id = ?", String.class, rule)).isEqualTo("pending");
        String approvedKey = key();
        assertThat(data(decidePayDay(secondWide, rule, approvedKey, "approve")).path("status").asText()).isEqualTo("approved");
        assertRefused("重放", isolated(() -> decidePayDay(financeA, rule, approvedKey, "approve")), "PLATFORM_SCOPE_REQUIRED", NATIONWIDE_PAY_DAY);

        assertThat(data(submitPayDay(web.master(), payDays)).path("status").asText()).as("最高权限当场生效").isEqualTo("approved");
    }

    /**
     * 1135-R8 总览：全国通用的草案有查看权的都看得到、有全部项目范围的才能办；带综合体或酒吧的只给够得着的人。只管甲的看得到全国草案（不能办）与甲的草案
     * （能办），看不到乙的草案和乙的酒吧通告期，条数也不算；乙只给看、没给办的看得到不能办；有全部项目范围的和最高权限全看得到、全能办。
     * 修前总览把别的综合体的草案也给了：断言红。
     */
    @Test
    void overviewShowsReachableDraftsAndWhoCanHandleThem() throws Exception {
        data(save(wide, "/channel-fee", null, wechatFee(60)));
        data(save(financeA, "/channel-fee", a, wechatFee(60)));
        data(save(financeB, "/channel-fee", b, wechatFee(60)));
        String notice = "\"notice_days\": 3, \"min_days\": 1, \"max_days\": 5, \"effective_from\": \"" + later + "\"";
        data(save(financeB, "/commission-notice-period", null, "\"merchant_id\": \"" + barB + "\", " + notice));
        String nationwide = channelDraft(null);
        String ofA = channelDraft(a);
        String ofB = channelDraft(b);
        String noticeOfB = jdbc.queryForObject("SELECT id FROM bar_commission_notice_periods WHERE merchant_id = ? AND is_draft", String.class, barB);

        JsonNode mine = overview(financeA);
        assertThat(handling(mine)).containsEntry(ofA, true).containsEntry(nationwide, false).doesNotContainKeys(ofB, noticeOfB);
        assertThat(mine.path("pending_draft_count").asInt()).isEqualTo(mine.path("pending_drafts").size());
        assertThat(mine.path("commission_notice_periods").findValuesAsText("merchant_id")).contains(barA).doesNotContain(barB);
        assertThat(projectOf(mine, ofA)).isEqualTo(a);
        assertThat(projectOf(mine, nationwide)).as("空＝全国通用").isEmpty();

        RequestPostProcessor reader = finance("r1", a);
        String readAll = "role_all_" + user("r1");
        jdbc.update("INSERT INTO roles (id, role_name, description, data_scope, view_all_projects, status, created_at)"
                + " VALUES (?, ?, '只看全部项目', 'project', TRUE, 'active', now())", readAll, "只看全部项目" + s);
        jdbc.update("INSERT INTO role_permissions (role_id, permission_code) VALUES (?, 'settlement.config.view')", readAll);
        jdbc.update("INSERT INTO user_roles (user_id, role_id) VALUES (?, ?)", user("r1"), readAll);
        JsonNode readable = overview(reader);
        assertThat(handling(readable)).containsEntry(ofA, true).containsEntry(ofB, false).containsEntry(noticeOfB, false).containsEntry(nationwide, false);
        assertThat(projectOf(readable, noticeOfB)).as("酒吧的按所属综合体").isEqualTo(b);

        for (RequestPostProcessor who : List.of(secondWide, web.master())) {
            JsonNode all = overview(who);
            assertThat(handling(all)).containsEntry(nationwide, true).containsEntry(ofA, true).containsEntry(ofB, true).containsEntry(noticeOfB, true);
            assertThat(all.path("commission_notice_periods").findValuesAsText("merchant_id")).contains(barA, barB);
        }
    }

    /**
     * 1205-R1（BSM:521「都必须能由有权限的运营/财务人员在后台自行配置和调整」；BSM:1710；PGM:659）：总览列出现在每类收入归谁——全平台的都看得到，只有全部项目范围的能办；
     * 带综合体的只给够得着的。改前总览没有这一项。
     */
    @Test
    void overviewShowsWhoOwnsEachRevenueNow() throws Exception {
        for (String project : List.of(a, b)) {
            jdbc.update("INSERT INTO revenue_stream_attribution (id, project_id, revenue_stream, management_entity_id, beneficiary_kind, status, is_draft,"
                    + " effective_from, updated_by, updated_at) VALUES (?, ?, 'venue_rent', 'be_proj_changsha', 'entity', 'active', FALSE, DATE '2026-01-01',"
                    + " ?, now())", "crs_rsa_" + project, project, user("a2"));
        }
        String nationwide = jdbc.queryForObject("SELECT id FROM revenue_stream_attribution WHERE project_id IS NULL AND revenue_stream = 'amusement_ticket'"
                + " AND status = 'active' AND NOT is_draft", String.class);
        JsonNode mine = overview(financeA).path("revenue_attributions");
        assertThat(handling(mine)).containsEntry(nationwide, false).containsEntry("crs_rsa_" + a, true).doesNotContainKey("crs_rsa_" + b);
        assertThat(handling(overview(secondWide).path("revenue_attributions"))).containsEntry(nationwide, true).containsEntry("crs_rsa_" + a, true)
                .containsEntry("crs_rsa_" + b, true);
        for (JsonNode row : mine) {
            if (nationwide.equals(row.path("id").asText())) {
                assertThat(row.path("project_id").asText("")).as("空＝全平台").isEmpty();
                assertThat(row.path("management_entity_id").asText()).isEqualTo("be_amusement");
            } else if (a.equals(row.path("project_id").asText())) {
                assertThat(row.path("project_name").asText()).isEqualTo("配置范围甲综合体" + s);
                assertThat(row.path("revenue_stream").asText()).isEqualTo("venue_rent");
                assertThat(row.path("beneficiary_kind").asText()).isEqualTo("entity");
                assertThat(row.path("management_entity_name").asText()).isEqualTo(jdbc.queryForObject(
                        "SELECT entity_name FROM business_entities WHERE id = 'be_proj_changsha'", String.class));
                assertThat(row.path("status").asText()).isEqualTo("active");
                assertThat(row.path("effective_from").asText()).isEqualTo("2026-01-01");
                assertThat(row.path("updated_by").asText()).isEqualTo(user("a2"));
            }
        }
    }

    /** 1135-R8：内部结算价草案由域主管公司的人办（ENUM:54），公司人员不挂综合体也看得到、能办；本综合体财务看得到不能办，别的综合体的看不到。 */
    @Test
    void internalPriceDraftIsHandledByTheSupervisingCompany() throws Exception {
        String id = "crs_ipd_" + s;
        jdbc.update("INSERT INTO internal_price_catalog (id, item_code, merchant_id, category, item_name, price_cent, status, is_draft, effective_from,"
                + " updated_by, created_at, updated_at) VALUES (?, ?, ?, 'spirit', ?, 5000, 'active', TRUE, ?, '配置范围夹具', now(), now())",
                id, id, barA, "本店威士忌" + s, later);
        assertThat(handling(overview(web.staff(user("ent"), "staff", "be_ent_platform", null, "settlement.config.view", MANAGE)))).containsEntry(id, true);
        assertThat(handling(overview(financeA))).containsEntry(id, false);
        assertThat(handling(overview(financeB))).doesNotContainKey(id);
        assertThat(handling(overview(web.master()))).containsEntry(id, true);
    }

    /** 1135-R8 付账日与钱路列表同一口径：只管甲的看得到全国的（不能批）和甲的发薪日（能批），看不到乙的。修前全给、没有 can_handle：断言红。 */
    @Test
    void payDayRulesShowReachableProjectsAndWhoCanHandleThem() throws Exception {
        InternalPayDayFixtures.seed(jdbc);
        String nationwide = data(submitPayDay(wide, "\"kind\": \"pay_days\", \"first_pay_day\": 6, \"second_pay_day\": 16, \"third_pay_day\": 26,"
                + " \"reason\": \"调整三个付账日\"")).path("id").asText();
        String ofA = data(submitPayDay(financeA, salary(a))).path("id").asText();
        String ofB = data(submitPayDay(financeB, salary(b))).path("id").asText();
        assertThat(handling(payDays(financeA))).containsEntry(ofA, true).containsEntry(nationwide, false).doesNotContainKey(ofB);
        assertThat(handling(payDays(secondWide))).containsEntry(ofA, true).containsEntry(ofB, true).containsEntry(nationwide, true);
        assertThat(handling(payDays(web.master()))).containsEntry(ofB, true).containsEntry(nationwide, true);
    }

    // ───────── 夹具 ─────────

    private String salary(String project) {
        return "\"kind\": \"salary\", \"project_id\": \"" + project + "\", \"statement_day\": 10, \"min_statement_day\": 5,"
                + " \"max_statement_day\": 15, \"effective_from\": \"" + later + "\", \"reason\": \"按综合体定发薪日\"";
    }

    private JsonNode overview(RequestPostProcessor who) throws Exception {
        return data(mockMvc.perform(get(BASE + "/overview").with(who)));
    }

    private JsonNode payDays(RequestPostProcessor who) throws Exception {
        return data(mockMvc.perform(get(PAY_DAYS).with(who)));
    }

    /** 总览草案（或付账日规则列表）里每一行的编号 → 能不能办；没有 can_handle 的记成空。 */
    private static Map<String, Boolean> handling(JsonNode data) {
        Map<String, Boolean> rows = new HashMap<>();
        (data.isArray() ? data : data.path("pending_drafts")).forEach(row -> rows.put(row.path("id").asText(),
                row.path("can_handle").isBoolean() ? row.path("can_handle").asBoolean() : null));
        return rows;
    }

    private static String projectOf(JsonNode overview, String draft) {
        for (JsonNode row : overview.path("pending_drafts")) {
            if (draft.equals(row.path("id").asText())) {
                assertThat(row.has("project_id")).as("草案带所属综合体").isTrue();
                return row.path("project_id").asText("");
            }
        }
        throw new AssertionError("待复核队列里没有 " + draft);
    }

    private String user(String tag) {
        return "usr_crs_" + tag + "_" + s;
    }

    private RequestPostProcessor finance(String tag, String project) throws Exception {
        return web.staff(user(tag), "staff", project, null, "settlement.config.view", MANAGE);
    }

    private String wechatFee(int bps) {
        return "\"fee_layer\": \"route\", \"channel\": \"wechat\", \"fee_bps\": " + bps
                + ", \"min_fee_value\": 1, \"max_fee_value\": 10000, \"effective_from\": \"" + later + "\"";
    }

    /** 乙综合体的一份物业费单价草案，返回编号。 */
    private String propertyFeeDraft(RequestPostProcessor who) throws Exception {
        JsonNode saved = data(postJson(who, "/api/v1/finance/property-fee/rates", """
                {"idempotency_key": "%s", "project_id": "%s", "rate_per_square_meter_cent": 1000, "min_rate_per_square_meter_cent": 0,
                 "max_rate_per_square_meter_cent": 2000, "effective_from": "%s"}""".formatted(key(), b, later)));
        assertThat(saved.path("is_draft").asBoolean()).as("提交后是草案").isTrue();
        return saved.path("id").asText();
    }

    /** 乙酒吧的一份在用合同，返回编号。 */
    private String contractOfB() {
        String contract = "crs_ct_" + s;
        jdbc.update("INSERT INTO contracts (id, merchant_id, contract_subject_id, settlement_subject_id, effective_date, expiry_date,"
                + " lifecycle_status, project_id, rent_terms, created_at, updated_at)"
                + " VALUES (?, ?, ?, ?, DATE '2020-01-01', DATE '2099-12-31', 'effective', ?, '{}'::jsonb, now(), now())",
                contract, barB, "crs_subj_" + s, "crs_subj_" + s, b);
        return contract;
    }

    /** 从合同页的接口给乙酒吧提交一份抽成规则草案，返回编号。 */
    private String turnoverDraft(RequestPostProcessor who) throws Exception {
        return data(postJson(who, "/api/v1/finance/turnover-rent/rules", """
                {"idempotency_key": "%s", "contract_id": "%s", "merchant_id": "%s", "rule_name": "配置范围抽成", "effective_from": "%s",
                 "rate_bps_min": 0, "rate_bps_max": 2000, "tiers": [{"upper_bound_cent": null, "rate_bps": 1000}]}"""
                .formatted(key(), contractOfB(), barB, later))).path("id").asText();
    }

    private ResultActions requestMyDrafts(RequestPostProcessor who, String type) throws Exception {
        return mockMvc.perform(get(BASE + "/my-drafts?config_type=" + type).with(who));
    }

    private JsonNode myDrafts(RequestPostProcessor who, String type) throws Exception {
        return data(requestMyDrafts(who, type));
    }

    /** 某综合体（空＝全国通用）微信通路费的草案编号。 */
    private String channelDraft(String project) {
        return jdbc.queryForObject("SELECT id FROM channel_fee_configs WHERE project_id IS NOT DISTINCT FROM ?::varchar AND channel = 'wechat'"
                + " AND is_draft AND status = 'active'", String.class, project);
    }

    private ResultActions save(RequestPostProcessor who, String path, String project, String body) throws Exception {
        return postJson(who, BASE + path, "{\"idempotency_key\": \"%s\", %s%s}".formatted(key(),
                project == null ? "" : "\"project_id\": \"" + project + "\", ", body));
    }

    private ResultActions activate(RequestPostProcessor who, String type, String id) throws Exception {
        return mockMvc.perform(post(BASE + "/" + type + "/" + id + "/activate").with(who));
    }

    private ResultActions archive(RequestPostProcessor who, String type, String id) throws Exception {
        return postJson(who, BASE + "/" + type + "/" + id + "/archive",
                "{\"idempotency_key\": \"%s\", \"archive_reason\": \"不再使用\"}".formatted(key()));
    }

    private ResultActions withdraw(RequestPostProcessor who, String type, String id) throws Exception {
        return postJson(who, BASE + "/" + type + "/" + id + "/withdraw", "{\"idempotency_key\": \"%s\"}".formatted(key()));
    }

    private ResultActions submitPayDay(RequestPostProcessor who, String body) throws Exception {
        return postJson(who, PAY_DAYS, "{\"idempotency_key\": \"%s\", %s}".formatted(key(), body));
    }

    private ResultActions decidePayDay(RequestPostProcessor who, String id, String key, String decision) throws Exception {
        return postJson(who, PAY_DAYS + "/" + id + "/decision", "{\"idempotency_key\": \"%s\", \"decision\": \"%s\"}".formatted(key, decision));
    }

    private String key() {
        return "crs-" + (++seq) + "-" + s;
    }

    private ResultActions postJson(RequestPostProcessor who, String path, String body) throws Exception {
        return mockMvc.perform(post(path).with(who).contentType(MediaType.APPLICATION_JSON).content(body));
    }

    private void refusedByProject(String what, Request call) throws Exception {
        assertRefused(what, isolated(call), "CROSS_PROJECT_FORBIDDEN", "所选项目不在本权限可触及的项目范围内");
    }

    private void refusedNationwide(String what, Request call) throws Exception {
        assertRefused(what, isolated(call), "PLATFORM_SCOPE_REQUIRED", NATIONWIDE);
    }

    private void assertRefused(String what, MvcResult result, String code, String message) throws Exception {
        String text = what + "：" + result.getResponse().getContentAsString(StandardCharsets.UTF_8);
        assertThat(result.getResponse().getStatus()).as(text).isEqualTo(403);
        assertThat(body(result).path("detail_code").asText()).as(text).isEqualTo(code);
        if (message != null) {
            assertThat(body(result).path("message").asText()).isEqualTo(message);
        }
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
