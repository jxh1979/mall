package com.complex.platform.settlement;

// 文件版本：V0.03

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;

import com.complex.platform.common.LocalZone;
import com.complex.platform.common.crypto.PiiCipher;
import com.complex.platform.support.WebLoginFixture;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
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
 * 第十八批 DS 段第 729 条（规矩 48「送审的申请没批的能撤回：申请人自己撤回，审批人那边的单子一并撤掉；已批未执行的不点执行即可、不设期限；执行完不能撤」；
 * 2026-12-15 18DS 控制席判定第 3、4 点：撤回＝起草人本人或最高权限作废自己没批的草案，挂着的复核单、超池申请、首次激励申请一并记「已撤回」，已批准待生效的不能撤；
 * JDS-28 只限起草人本人或最高权限、JDS-29 撤回不填理由不另发通知、JDS-32 激励申请写明「方案草案已撤回」）：结算配置草案、高价值判定阈值草案、通票分账方案草案、
 * 分红方案待审版本的撤回。
 *
 * <p>prod 档真实网页登录（WebLoginFixture），最高权限走 USB 签名破窗登录；真实 HTTP、蛇形键。造数同 {@link PoolTrialFixture}，随测试事务回滚；
 * 预期失败的请求放进保存点发。生效起始日期取固定的 2099-03-01（晚于任何营业日，转正后为待生效）；超池场景的生效日由真实转正定。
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
class ConfigDraftWithdrawWebTests {

    private static final String BASE = "/api/v1/settlement/config";
    private static final String PLANS = "/api/v1/finance/dividends/plans";
    private static final LocalDate FROM = LocalDate.of(2099, 3, 1);

    @DynamicPropertySource
    static void masterPublicKey(DynamicPropertyRegistry registry) {
        WebLoginFixture.masterPublicKey(registry);
    }

    @Autowired private MockMvc mockMvc;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private PiiCipher piiCipher;
    @Autowired private PlatformTransactionManager transactions;

    private final ObjectMapper json = new ObjectMapper();
    private final String s = String.valueOf(System.nanoTime());
    private WebLoginFixture web;
    private PoolTrialFixture fx;
    private String drafterId;
    private RequestPostProcessor drafter;
    private RequestPostProcessor other;
    private int seq;

    @BeforeEach
    void seed() throws Exception {
        web = new WebLoginFixture(mockMvc, jdbc);
        fx = new PoolTrialFixture(jdbc, s);
        drafterId = "usr_cdw_d_" + s;
        drafter = web.staff(drafterId, "platform_admin", "org", null, "settlement.config.view", "settlement.config.manage");
        other = web.staff("usr_cdw_o_" + s, "platform_admin", "org", null, "settlement.config.view", "settlement.config.manage");
    }

    /**
     * 729-R3 ①：甲存美团销售渠道费草案，待复核队列该行带起草人 updated_by＝甲；乙撤 403 DRAFT_DRAFTER_ONLY；甲撤 200，队列不再有该行、草案行下线；
     * 甲同范围再存草案 200，是另一行。修前没有撤回口：403 断言即红。
     */
    @Test
    void drafterWithdrawsChannelFeeDraftAndSavesAgain() throws Exception {
        data(saveMeituan(1100L, FROM));
        String draft = channelDraft();
        assertThat(draftOf(drafter, draft).path("updated_by").asText()).isEqualTo(drafterId);

        assertRefused(isolated(() -> withdraw(other, "channel_fee", draft)), 403, "DRAFT_DRAFTER_ONLY");
        data(withdraw(drafter, "channel_fee", draft));

        assertThat(queueIds(drafter)).doesNotContain(draft);
        assertThat(jdbc.queryForObject("SELECT status FROM channel_fee_configs WHERE id = ?", String.class, draft)).isEqualTo("inactive");
        data(saveMeituan(1200L, FROM));
        assertThat(channelDraft()).isNotEqualTo(draft);
    }

    /**
     * 729-R3 ②（JDS-32「申请一并记已撤回」）：方案生效后甲把美团调到 13.00 元，保存报超池，甲当场交超池审批申请（待审）；甲撤草案 200 后，
     * 按改动过滤的超池申请列表里该申请已撤回、处理人是甲。修前没有撤回口：200 断言即红。
     */
    @Test
    void pendingPoolOverflowApplicationIsWithdrawnWithTheDraft() throws Exception {
        LocalDate e = activeScheme(3000L);
        assertThat(data(saveMeituan(1300L, e.plusDays(1))).path("pool_overflow").size()).isEqualTo(1);
        String draft = channelDraft();
        String application = data(postJson(drafter, BASE + "/pool-overflow-applications", """
                {"idempotency_key": "%s", "change_type": "channel_fee", "change_id": "%s", "reason": "开业季美团加佣"}"""
                .formatted(key(), draft))).path("id").asText();

        data(withdraw(drafter, "channel_fee", draft));

        JsonNode row = only(data(mockMvc.perform(get(BASE + "/pool-overflow-applications?change_type=channel_fee&change_id=" + draft)
                .with(drafter))));
        assertThat(row.path("id").asText()).isEqualTo(application);
        assertThat(row.path("status").asText()).isEqualTo("withdrawn");
        assertThat(row.path("decided_by").asText()).isEqualTo(drafterId);
    }

    /** 729-R3 ③（not_doing：已批准待生效的不能撤）：甲的草案经乙复核转正为待生效后，甲再撤 400 DRAFT_NOT_WITHDRAWABLE。修前没有撤回口：400 断言即红。 */
    @Test
    void scheduledConfigCannotBeWithdrawn() throws Exception {
        data(saveMeituan(1100L, FROM));
        String draft = channelDraft();
        data(mockMvc.perform(post(BASE + "/channel_fee/" + draft + "/activate").with(other)));
        assertThat(jdbc.queryForObject("SELECT status FROM channel_fee_configs WHERE id = ?", String.class, draft)).isEqualTo("scheduled");

        assertRefused(isolated(() -> withdraw(drafter, "channel_fee", draft)), 400, "DRAFT_NOT_WITHDRAWABLE");
    }

    /** 729-R3 ④（JDS-28「起草人本人或最高权限」）：最高权限撤甲的草案 200，队列不再有该行。修前没有撤回口：200 断言即红。 */
    @Test
    void masterWithdrawsAnotherDraftersDraft() throws Exception {
        data(saveMeituan(1100L, FROM));
        String draft = channelDraft();

        data(withdraw(web.master(), "channel_fee", draft));

        assertThat(queueIds(drafter)).doesNotContain(draft);
    }

    /**
     * 729-R3 ⑤（JDS-32）：甲存通票分账方案草案并交首次短期经营激励申请；乙撤 403 DRAFT_DRAFTER_ONLY；甲经通用撤回口（distribution_scheme）撤 200：方案总览该版
     * 已撤回，激励申请已撤回、写明「方案草案已撤回」；乙再转正 400 DRAFT_NOT_ACTIVATABLE；审批人在旧页面上再批该激励申请 409 INCENTIVE_APPLICATION_NOT_PENDING、
     * 原因写「该申请已撤回，不能再审」（R1 修复意见 3；JDS-29、规矩 19；修前写「该申请已审批，不能再审」，断言红）。修前没有撤回口：403 断言即红。
     */
    @Test
    void schemeDraftWithdrawnTogetherWithInitialIncentiveApplication() throws Exception {
        String version = schemeDraft(3200L);
        String incentive = data(postJson(drafter, BASE + "/distribution-scheme/" + version + "/incentive-applications", """
                {"idempotency_key": "%s", "reason": "开业季酒吧引流", "term_value": 1, "term_unit": "month"}""".formatted(key())))
                .path("id").asText();

        assertRefused(isolated(() -> withdraw(other, "distribution_scheme", version)), 403, "DRAFT_DRAFTER_ONLY");
        data(withdraw(drafter, "distribution_scheme", version));

        JsonNode row = null;
        for (JsonNode v : data(mockMvc.perform(get(BASE + "/distribution-scheme").with(drafter))).path("versions")) {
            if (version.equals(v.path("id").asText())) {
                row = v;
            }
        }
        assertThat(row).as("方案总览里没有 " + version).isNotNull();
        assertThat(row.path("status").asText()).isEqualTo("withdrawn");
        assertThat(row.path("state").asText()).isEqualTo("withdrawn");
        assertThat(jdbc.queryForObject("SELECT status || '|' || decided_by || '|' || decision_note FROM pass_incentive_applications WHERE id = ?",
                String.class, incentive)).isEqualTo("withdrawn|" + drafterId + "|方案草案已撤回");
        assertRefused(isolated(() -> mockMvc.perform(post(BASE + "/distribution-scheme/" + version + "/activate").with(other))), 400,
                "DRAFT_NOT_ACTIVATABLE");
        RequestPostProcessor head = web.staff("usr_cdw_h_" + s, "platform_admin", "org", null, "settlement.config.view",
                "settlement.bill.special_approve");
        MvcResult late = isolated(() -> postJson(head, BASE + "/incentive-applications/" + incentive + "/approve",
                "{\"idempotency_key\": \"%s\", \"note\": \"已核对\"}".formatted(key())));
        assertRefused(late, 409, "INCENTIVE_APPLICATION_NOT_PENDING");
        assertThat(body(late).path("message").asText()).isEqualTo("该申请已撤回，不能再审");
    }

    /**
     * 729-R1：甲提交高价值判定阈值调整（进最高权限审批），持复核查看权限的平台审批人待办里有这张复核单（同 SameDayEffectiveConfigWebTests 最高权限节点的看法）、
     * 队列该行带起草人；乙撤 403 DRAFT_DRAFTER_ONLY；甲撤 200：复核单记已撤回、
     * 链上没审的节点作废、待办与队列里都不再有；甲马上再提交 200（修前全平台只一个草案槽，409 HIGH_VALUE_THRESHOLD_REVIEW_PENDING）。修前没有撤回口：403 断言即红。
     */
    @Test
    void highValueThresholdDraftWithdrawnCancelsTopAuthorityReview() throws Exception {
        RequestPostProcessor master = web.master();
        RequestPostProcessor viewer = web.staff("usr_cdw_v_" + s, "platform_admin", "org", null, "governance.supervisor_review.view");
        data(postJson(drafter, BASE + "/high-value-threshold", threshold(400_000L)));
        String draft = jdbc.queryForObject("SELECT id FROM high_value_thresholds WHERE updated_by = ? AND is_draft AND status = 'active'",
                String.class, drafterId);
        String review = jdbc.queryForObject("SELECT review_id FROM high_value_thresholds WHERE id = ?", String.class, draft);
        assertThat(pendingReviews(viewer)).contains(review);
        assertThat(draftOf(drafter, draft).path("updated_by").asText()).isEqualTo(drafterId);

        assertRefused(isolated(() -> withdraw(other, "high_value_threshold", draft)), 403, "DRAFT_DRAFTER_ONLY");
        data(withdraw(drafter, "high_value_threshold", draft));

        assertThat(data(mockMvc.perform(get("/api/v1/platform/supervisor-review/" + review).with(master))).path("review_status").asText())
                .isEqualTo("withdrawn");
        assertThat(chainStatuses(master, review)).isNotEmpty().doesNotContain("pending").contains("cancelled");
        assertThat(pendingReviews(viewer)).doesNotContain(review);
        assertThat(queueIds(drafter)).doesNotContain(draft);
        data(postJson(drafter, BASE + "/high-value-threshold", threshold(450_000L)));
    }

    /**
     * 729-R2：财务（有直接上级）在已批准版本上提交新版本落待审，上级待办里有这张复核单；另一位财务撤 403 DIVIDEND_PLAN_SUBMITTER_ONLY；提交人撤 200：
     * 版本已撤回、版本列表版本状态 withdrawn，复核单记已撤回、链上没审的节点作废、上级待办里不再有；再撤 409 DIVIDEND_PLAN_NOT_WITHDRAWABLE；同商户马上再提交 200
     * （修前同商户已有待审版本 409）。修前没有撤回口：403 断言即红。
     */
    @Test
    void dividendPlanPendingVersionWithdrawnBySubmitter() throws Exception {
        String bar = fx.bar("cdw");
        String v1 = dividendPlan(bar);
        String financeId = "usr_cdw_fin_" + s;
        String superiorId = "usr_cdw_sup_" + s;
        RequestPostProcessor finance = web.staff(financeId, "platform_admin", fx.project, null, "finance.dividend.manage", "finance.dividend.view");
        RequestPostProcessor superior = web.staff(superiorId, "staff", fx.project, null, "governance.supervisor_review.view",
                "governance.supervisor_review.approve");
        jdbc.update("INSERT INTO org_hierarchy (user_id, superior_id) VALUES (?, ?)", financeId, superiorId);
        RequestPostProcessor otherFinance = web.staff("usr_cdw_fin2_" + s, "platform_admin", fx.project, null, "finance.dividend.manage",
                "finance.dividend.view");

        String id = data(submitDividend(finance, v1)).path("id").asText();
        String review = jdbc.queryForObject("SELECT review_id FROM dividend_plans WHERE id = ?", String.class, id);
        assertThat(pendingReviews(superior)).contains(review);

        assertRefused(isolated(() -> withdrawPlan(otherFinance, id)), 403, "DIVIDEND_PLAN_SUBMITTER_ONLY");
        assertThat(data(withdrawPlan(finance, id)).path("status").asText()).isEqualTo("withdrawn");

        assertThat(dividendVersion(finance, bar, id).path("version_state").asText()).isEqualTo("withdrawn");
        assertThat(data(mockMvc.perform(get("/api/v1/platform/supervisor-review/" + review).with(superior))).path("review_status").asText())
                .isEqualTo("withdrawn");
        assertThat(chainStatuses(superior, review)).isNotEmpty().doesNotContain("pending").contains("cancelled");
        assertThat(pendingReviews(superior)).doesNotContain(review);
        assertRefused(isolated(() -> withdrawPlan(finance, id)), 409, "DIVIDEND_PLAN_NOT_WITHDRAWABLE");
        assertThat(data(submitDividend(finance, v1)).path("status").asText()).isEqualTo("pending_review");
    }

    /**
     * 729-R3（R1 修复意见 2、6、7；规矩 48「申请人自己撤回」；JDS-28、JDS-31 把内部结算价条目列在起草人能撤的范围；ENUM:54「实际提供商品或服务的主体提交」）：
     * 酒吧商户人员（只持内部结算价提交码与酒吧内部价查看码，无平台域）在内部结算价目录提交本店草案，草案上挂一条待审超池申请；同店另一名持提交码的人员撤
     * 403 DRAFT_DRAFTER_ONLY；本人撤 200：目录列表不再有该草案、超池申请已撤回且处理人是本人。后端按提交码放行的通道随实现已在，本用例补覆盖（无 RED）。
     */
    @Test
    void merchantDrafterWithdrawsOwnInternalPriceDraft() throws Exception {
        String bar = fx.bar("ipw");
        String pricerId = "usr_cdw_ip_" + s;
        RequestPostProcessor pricer = web.staff(pricerId, "staff", fx.project, bar, "settlement.internal_price.submit",
                "bar.internal_settlement_price.view");
        RequestPostProcessor colleague = web.staff("usr_cdw_ip2_" + s, "staff", fx.project, bar, "settlement.internal_price.submit",
                "bar.internal_settlement_price.view");
        String code = "sku_cdw_" + s;
        data(postJson(pricer, BASE + "/internal-price-item", """
                {"idempotency_key": "%s", "item_code": "%s", "merchant_id": "%s", "provider_entity_id": null, "category": "spirit",
                 "item_name": "本店威士忌", "price_cent": 5000, "effective_from": "%s"}""".formatted(key(), code, bar, FROM)));
        String draft = jdbc.queryForObject("SELECT id FROM internal_price_catalog WHERE item_code = ? AND is_draft AND status = 'active'",
                String.class, code);
        assertThat(catalogDraftIds(pricer)).contains(draft);
        String application = "ppo_cdw_" + s;
        jdbc.update("INSERT INTO pass_pool_overflow_applications (id, change_type, change_id, change_summary, initiated_by, reason, status,"
                + " max_excess_cent, submitted_by) VALUES (?, 'internal_price_item', ?, '本店威士忌内部结算价 50.00 元', ?, '通票让利', 'pending', 100, ?)",
                application, draft, pricerId, "usr_cdw_plat_" + s);

        assertRefused(isolated(() -> withdraw(colleague, "internal_price_item", draft)), 403, "DRAFT_DRAFTER_ONLY");
        data(withdraw(pricer, "internal_price_item", draft));

        assertThat(catalogDraftIds(pricer)).doesNotContain(draft);
        assertThat(jdbc.queryForObject("SELECT status || '|' || decided_by FROM pass_pool_overflow_applications WHERE id = ?", String.class,
                application)).isEqualTo("withdrawn|" + pricerId);
    }

    /**
     * 第十八批第 733 条（规矩 40「姓名（账号）」；已-15「改成人名」）：内部结算价目录的待复核草案带起草人档案姓名（库里是密文，解密后给）；没有档案的为空，
     * 页面只写账号。修前没有该字段：姓名断言即红。
     */
    @Test
    void internalPriceDraftCarriesDrafterName() throws Exception {
        String bar = fx.bar("ipn");
        String named = "usr_cdw_nm_" + s;
        String unnamed = "usr_cdw_un_" + s;
        for (String drafterOfPrice : List.of(named, unnamed)) {
            data(postJson(web.staff(drafterOfPrice, "staff", fx.project, bar, "settlement.internal_price.submit", "bar.internal_settlement_price.view"),
                    BASE + "/internal-price-item", """
                    {"idempotency_key": "%s", "item_code": "%s", "merchant_id": "%s", "provider_entity_id": null, "category": "spirit",
                     "item_name": "本店威士忌", "price_cent": 5000, "effective_from": "%s"}""".formatted(key(), "sku_" + drafterOfPrice, bar, FROM)));
        }
        jdbc.update("INSERT INTO staff_profiles (id, project_id, user_id, name, registration_status, status, created_at, updated_at)"
                + " VALUES (?, ?, ?, ?, 'approved', 'active', now(), now())", "stf_cdw_" + s, fx.project, named, piiCipher.encrypt("张三"));

        List<String> drafters = new ArrayList<>();
        data(mockMvc.perform(get(BASE + "/internal-price-items?include_drafts=true&merchant_id=" + bar).with(drafter)))
                .forEach(row -> drafters.add(row.path("updated_by").asText() + "|" + row.path("updated_by_name").asText("")));
        assertThat(drafters).containsExactlyInAnyOrder(named + "|张三", unnamed + "|");
    }

    /**
     * 729-R2（规矩 48 只撤「没批的」；JDS-33、18DS 控制席判定第 3 点「已批准待生效的……方案版本不能撤」）：财务（有直接上级）在已批准版本上提交的新版本经上级与
     * 最高权限批准后为已批准待生效（生效起始日期 2099-03-01），提交人撤 409 DIVIDEND_PLAN_NOT_WITHDRAWABLE，版本列表该版仍已批准待生效、复核单仍已批准。
     * 现码已对，本用例补回归保护（R1 修复意见 4；变异：闸改成只拦已撤回，本用例即红）。
     */
    @Test
    void approvedDividendPlanVersionCannotBeWithdrawn() throws Exception {
        String bar = fx.bar("cdwa");
        String v1 = dividendPlan(bar);
        String financeId = "usr_cdw_fin_" + s;
        String superiorId = "usr_cdw_sup_" + s;
        RequestPostProcessor finance = web.staff(financeId, "platform_admin", fx.project, null, "finance.dividend.manage", "finance.dividend.view");
        RequestPostProcessor superior = web.staff(superiorId, "staff", fx.project, null, "governance.supervisor_review.view",
                "governance.supervisor_review.approve");
        jdbc.update("INSERT INTO org_hierarchy (user_id, superior_id) VALUES (?, ?)", financeId, superiorId);
        String id = data(submitDividend(finance, v1)).path("id").asText();
        String review = jdbc.queryForObject("SELECT review_id FROM dividend_plans WHERE id = ?", String.class, id);
        data(approveReview(superior, review));
        data(approveReview(web.master(), review));
        assertThat(dividendVersion(finance, bar, id).path("version_state").asText()).isEqualTo("scheduled");

        assertRefused(isolated(() -> withdrawPlan(finance, id)), 409, "DIVIDEND_PLAN_NOT_WITHDRAWABLE");

        JsonNode version = dividendVersion(finance, bar, id);
        assertThat(version.path("status").asText()).isEqualTo("active");
        assertThat(version.path("version_state").asText()).isEqualTo("scheduled");
        assertThat(data(mockMvc.perform(get("/api/v1/platform/supervisor-review/" + review).with(superior))).path("review_status").asText())
                .isEqualTo("approved");
    }

    // ───────── helpers ─────────

    /** 待复核队列行「撤回」的真实请求形状（蛇形键，不填理由）。 */
    private ResultActions withdraw(RequestPostProcessor who, String configType, String id) throws Exception {
        return postJson(who, BASE + "/" + configType + "/" + id + "/withdraw", "{\"idempotency_key\": \"%s\"}".formatted(key()));
    }

    /** 审批人在待复核清单里批准（真实审批接口，蛇形键）。 */
    private ResultActions approveReview(RequestPostProcessor who, String review) throws Exception {
        return postJson(who, "/api/v1/platform/supervisor-review/" + review + "/approve",
                "{\"decision\": \"approved\", \"comment\": \"已核对\", \"idempotency_key\": \"%s\"}".formatted(key()));
    }

    /** 内部结算价目录列表（含草案）里待复核草案的编号。 */
    private List<String> catalogDraftIds(RequestPostProcessor who) throws Exception {
        List<String> ids = new ArrayList<>();
        data(mockMvc.perform(get(BASE + "/internal-price-items?include_drafts=true").with(who))).forEach(row -> {
            if (row.path("is_draft").asBoolean() && "active".equals(row.path("status").asText())) {
                ids.add(row.path("id").asText());
            }
        });
        return ids;
    }

    /** 分红版本表待审批行「撤回」。 */
    private ResultActions withdrawPlan(RequestPostProcessor who, String id) throws Exception {
        return postJson(who, PLANS + "/" + id + "/withdraw", "{\"idempotency_key\": \"%s\"}".formatted(key()));
    }

    /** 本项目美团销售渠道费每张票固定 fixedCent 分，落草案（起草人甲）。 */
    private ResultActions saveMeituan(long fixedCent, LocalDate from) throws Exception {
        return postJson(drafter, BASE + "/channel-fee", """
                {"idempotency_key": "%s", "project_id": "%s", "fee_layer": "sales", "channel": "meituan", "fee_bps": 0, "fixed_amount_cent": %d,
                 "min_fee_value": 1, "max_fee_value": 10000, "effective_from": "%s"}""".formatted(key(), fx.project, fixedCent, from));
    }

    private String channelDraft() {
        return jdbc.queryForObject("SELECT id FROM channel_fee_configs WHERE project_id = ? AND channel = 'meituan' AND is_draft AND status = 'active'",
                String.class, fx.project);
    }

    /** 本项目方案草案（甲起草，第一段本项目一家酒吧固定金额），返回版本号。 */
    private String schemeDraft(long firstSegmentCent) throws Exception {
        return data(postJson(drafter, BASE + "/distribution-scheme", """
                {"idempotency_key": "%s", "project_id": "%s",
                 "tiers": [{"participant_count": 1, "rank_no": 1, "share_bps": 10000, "min_bps": 9000, "max_bps": 10000}],
                 "first_segment": [{"merchant_id": "%s", "fixed_amount_cent": %d}]}"""
                .formatted(key(), fx.project, singlePassBar(), firstSegmentCent))).asText();
    }

    private String passBar;

    /** 单人单次通票（最低份池 3123）的酒吧。 */
    private String singlePassBar() {
        if (passBar == null) {
            passBar = fx.bar("p729");
            fx.singlePass(passBar);
        }
        return passBar;
    }

    /** 方案草案经乙转正，返回生效营业日 E。 */
    private LocalDate activeScheme(long firstSegmentCent) throws Exception {
        String version = schemeDraft(firstSegmentCent);
        data(mockMvc.perform(post(BASE + "/distribution-scheme/" + version + "/activate").with(other)));
        return jdbc.queryForObject("SELECT (effective_at AT TIME ZONE ?)::date FROM ticket_distribution_scheme_versions WHERE id = ?",
                LocalDate.class, LocalZone.ID.getId(), version);
    }

    private String threshold(long cent) {
        return """
                {"idempotency_key": "%s", "high_value_threshold_cent": %d, "high_value_threshold_min_cent": 100000,
                 "high_value_threshold_max_cent": 1000000, "reason": "按近一年到货价复核", "effective_from": "%s"}"""
                .formatted(key(), cent, FROM);
    }

    /** 本酒吧已批准的分红方案 V1（自 2000-01-01、月度、平台八成，同 SameDayEffectiveConfigWebTests.dividendPlan）。 */
    private String dividendPlan(String bar) {
        String id = "divp_cdw_v1_" + s;
        jdbc.update("INSERT INTO dividend_plans (id, merchant_id, principal_user_id, platform_share_bps, period_type, revenue_domains,"
                + " include_inventory_cost, status, payout_pay_slot, effective_from, reason, period_min_months, period_max_months,"
                + " platform_share_min_bps, platform_share_max_bps)"
                + " VALUES (?, ?, 'usr_cdw_principal', 8000, 'monthly', 'bar', TRUE, 'active', 1, DATE '2000-01-01', '工商登记持股比例', 1, 12, 5000, 9000)",
                id, bar);
        return id;
    }

    /** 分红页版本行「修改」→ 在已批准版本上提交新版本（蛇形键）。 */
    private ResultActions submitDividend(RequestPostProcessor who, String planId) throws Exception {
        return mockMvc.perform(put(PLANS + "/" + planId).with(who).contentType(MediaType.APPLICATION_JSON).content("""
                {"idempotency_key": "%s", "platform_share_bps": 7000, "payout_pay_slot": 1, "status": "active", "effective_from": "%s",
                 "reason": "主理人增资，平台比例调为七成"}""".formatted(key(), FROM)));
    }

    private JsonNode dividendVersion(RequestPostProcessor who, String bar, String id) throws Exception {
        for (JsonNode row : data(mockMvc.perform(get(PLANS + "?merchant_id=" + bar).with(who)))) {
            if (id.equals(row.path("id").asText())) {
                return row;
            }
        }
        throw new AssertionError("分红版本列表里没有 " + id);
    }

    /** 结算配置总览待复核草案里按编号取一条。 */
    private JsonNode draftOf(RequestPostProcessor who, String id) throws Exception {
        for (JsonNode draft : data(mockMvc.perform(get(BASE + "/overview").with(who))).path("pending_drafts")) {
            if (id.equals(draft.path("id").asText())) {
                return draft;
            }
        }
        throw new AssertionError("待复核草案里没有 " + id);
    }

    private List<String> queueIds(RequestPostProcessor who) throws Exception {
        List<String> ids = new ArrayList<>();
        data(mockMvc.perform(get(BASE + "/overview").with(who))).path("pending_drafts").forEach(d -> ids.add(d.path("id").asText()));
        return ids;
    }

    /** 审批人待复核清单（真实接口）里的复核单号。 */
    private List<String> pendingReviews(RequestPostProcessor who) throws Exception {
        List<String> ids = new ArrayList<>();
        data(mockMvc.perform(get("/api/v1/platform/supervisor-review/pending").with(who))).path("items")
                .forEach(item -> ids.add(item.at("/decision/review_id").asText()));
        return ids;
    }

    /** 审批链（真实接口）各节点状态。 */
    private List<String> chainStatuses(RequestPostProcessor who, String review) throws Exception {
        List<String> statuses = new ArrayList<>();
        data(mockMvc.perform(get("/api/v1/platform/supervisor-review/" + review + "/chain").with(who)))
                .forEach(node -> statuses.add(node.path("status").asText()));
        return statuses;
    }

    private JsonNode only(JsonNode array) {
        List<JsonNode> rows = new ArrayList<>();
        array.forEach(rows::add);
        assertThat(rows).hasSize(1);
        return rows.getFirst();
    }

    private String key() {
        return "cdw-" + (++seq) + "-" + s;
    }

    private ResultActions postJson(RequestPostProcessor who, String path, String body) throws Exception {
        return mockMvc.perform(post(path).with(who).contentType(MediaType.APPLICATION_JSON).content(body));
    }

    private void assertRefused(MvcResult result, int status, String code) throws Exception {
        assertThat(result.getResponse().getStatus()).as(result.getResponse().getContentAsString(StandardCharsets.UTF_8)).isEqualTo(status);
        assertThat(body(result).path("detail_code").asText()).isEqualTo(code);
    }

    /** 预期失败的请求放在保存点里发（同 PassPoolOverflowProdTests.isolated）。 */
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
