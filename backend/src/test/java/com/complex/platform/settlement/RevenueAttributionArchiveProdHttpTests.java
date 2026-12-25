package com.complex.platform.settlement;

// 文件版本：V0.03

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import com.complex.platform.common.LocalZone;
import com.complex.platform.support.WebLoginFixture;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.charset.StandardCharsets;
import java.sql.Timestamp;
import java.time.Instant;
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
 * 第 1114 条（ENUM:230 主要收入归属；BSM:1719～1724 收入归属表；看-6「这种情况不允许出现，你应该设想是如何不出现。」；规矩 112）与第 648 条游乐票归属行：
 * 每类收入总要有一家公司。下线不能下到没有归属（R1），只有订台低消与非散台服务费能归各商户自己（R2），利润页写明哪些收入还没指定归哪家公司（R3）。
 * 第 1244 条（BSM:1717～1724、ENUM:230）：每类收入只能归写明的那家公司；第 1263 条（BSM:521「必须填写生效起始日期」「按指定日期生效」；PGM:498
 * 「不追溯改变历史」）：改归属必填生效起始日期，到日才换公司；第 1205 条：总览列出现在归谁。
 *
 * <p>prod 档真实网页登录：两位能看全部项目的结算配置人员互相复核，月份固定 2026-11；夹具随测试事务回滚，预期失败的请求放进保存点发。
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
class RevenueAttributionArchiveProdHttpTests {

    private static final String CONFIG = "/api/v1/settlement/config";
    private static final String BASE = CONFIG + "/revenue-stream-attribution";
    private static final String ROWS = CONFIG + "/revenue_stream_attribution/";

    @DynamicPropertySource
    static void masterPublicKey(DynamicPropertyRegistry registry) {
        WebLoginFixture.masterPublicKey(registry);
    }

    @Autowired private MockMvc mockMvc;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private PlatformTransactionManager transactions;
    @Autowired private RevenueStreamAttributionRepository attributions;
    @Autowired private SettlementConfigScheduledActivationService activation;

    private final ObjectMapper json = new ObjectMapper();
    private final String s = String.valueOf(System.nanoTime());
    private final String project = "raa_p_" + s;
    private final String city = "raa_c1_" + s;
    private final String otherCity = "raa_c2_" + s;
    private WebLoginFixture web;
    private RequestPostProcessor first;
    private RequestPostProcessor second;
    private LocalDate today;
    private int seq;

    @BeforeEach
    void seed() throws Exception {
        jdbc.update("INSERT INTO projects (id, venue_type, name, status, created_at, updated_at) VALUES (?, 'complex', ?, 'active', now(), now())",
                project, "收入归属综合体" + s);
        company(city, "城市项目公司", "project_company");
        company(otherCity, "另一家城市项目公司", "project_company");
        // 利润按月算，票务月度分账要先确认（另一个项目的空单）。
        jdbc.update("INSERT INTO settlement_bills (id, project_id, period_start, period_end, status) VALUES (?, ?, DATE '2026-11-01', DATE '2026-11-30',"
                + " 'confirmed')", "raa_sb_" + s, "raa_px_" + s);
        web = new WebLoginFixture(mockMvc, jdbc);
        List<RequestPostProcessor> staff = new ArrayList<>();
        for (String user : List.of("raa_u1_" + s, "raa_u2_" + s)) {
            staff.add(web.staff(user, "staff", project, null, "settlement.config.view", "settlement.config.manage", "finance.entity_tax.view"));
            jdbc.update("UPDATE roles SET view_all_projects = TRUE WHERE id = ?", "role_" + user);
        }
        first = staff.get(0);
        second = staff.get(1);
        today = LocalDate.parse(data(mockMvc.perform(get(CONFIG + "/business-date").with(first))).path("business_date").asText());
    }

    /**
     * 1114-R1：场地租金归城市项目公司、11 月收租 50,000.00。改前这行能下线，下线后该公司租金收入由 50,000.00 变 0、没有哪家公司多出这笔；
     * 改后 409、收入仍 50,000.00。草案照旧能下线；换公司走改归属加复核，50,000.00 整笔到新公司、旧行失效。
     */
    @Test
    void theOnlyAttributionCannotBeArchivedButCanBeReassigned() throws Exception {
        String row = attribute(project, "venue_rent", city);
        rentPaid(5_000_000);
        assertThat(revenue(city)).isEqualTo(5_000_000);

        assertRefused(isolated(() -> archive(first, row)), 409, "REVENUE_ATTRIBUTION_REQUIRED", "下线后这类收入没有归属公司，要换公司请直接改归属");
        assertThat(revenue(city)).isEqualTo(5_000_000);

        String draft = draft(project, "venue_rent", otherCity);
        data(archive(second, draft));
        assertThat(status(draft)).isEqualTo("inactive");
        assertThat(status(row)).isEqualTo("active");

        String current = attribute(project, "venue_rent", otherCity);
        assertThat(revenue(otherCity)).isEqualTo(5_000_000);
        assertThat(revenue(city)).isZero();
        assertThat(status(row)).isEqualTo("inactive");
        assertThat(jdbc.queryForObject("SELECT activated_at FROM revenue_stream_attribution WHERE id = ?", Timestamp.class, current)).as("1202-R1：新旧两版首尾相接")
                .isNotNull().isEqualTo(jdbc.queryForObject("SELECT updated_at FROM revenue_stream_attribution WHERE id = ?", Timestamp.class, row));
    }

    /** 1114-R1：有全平台默认兜着时，综合体自己的行能下线，50,000.00 落到默认公司；默认行只能改、不能下线（改前都是 200）。 */
    @Test
    void projectRowFallsBackToTheDefaultRowWhichCannotBeArchived() throws Exception {
        String fallback = attribute(null, "venue_rent", city);
        String own = attribute(project, "venue_rent", otherCity);
        rentPaid(5_000_000);
        assertThat(revenue(otherCity)).isEqualTo(5_000_000);

        data(archive(first, own));
        assertThat(revenue(otherCity)).isZero();
        assertThat(revenue(city)).isEqualTo(5_000_000);
        assertRefused(isolated(() -> archive(first, fallback)), 409, "REVENUE_ATTRIBUTION_REQUIRED", null);
    }

    /** 第 648 条：游乐票的全平台默认行不能下线，改过归属换了行号的那一行同样不能（改前都是 200）。 */
    @Test
    void amusementTicketDefaultRowCannotBeArchivedEvenAfterItWasReplaced() throws Exception {
        String shipped = jdbc.queryForObject("SELECT id FROM revenue_stream_attribution WHERE project_id IS NULL AND revenue_stream = 'amusement_ticket'"
                + " AND status = 'active' AND NOT is_draft", String.class);
        assertRefused(isolated(() -> archive(first, shipped)), 409, "REVENUE_ATTRIBUTION_REQUIRED", null);
        String replaced = attribute(null, "amusement_ticket", "be_amusement");
        assertThat(replaced).isNotEqualTo(shipped);
        assertRefused(isolated(() -> archive(first, replaced)), 409, "REVENUE_ATTRIBUTION_REQUIRED", null);
    }

    /** NEW4-R1：生效起始日期必填、不得早于当天（改前不填也 200）。 */
    @Test
    void effectiveDateIsRequiredAndNotInThePast() throws Exception {
        assertRefused(isolated(() -> save(first, project, "venue_rent", city, null)), 400, "VALIDATION_FAILED", null);
        assertRefused(isolated(() -> save(first, project, "venue_rent", city, today.minusDays(1))), 400, "VALIDATION_FAILED",
                "生效起始日期不得早于今天（按营业日）");
    }

    /**
     * NEW4-R1：场地租金原归甲、11 月收租 50,000.00。改归乙、生效起始日期填三天后，另一人批准：改前批准当下就换，50,000.00 归乙、甲 0.00；改后待生效、
     * 仍归甲，三天后起归乙。1205-R1：总览同时列出在用行与待生效行，草案与已停用的不列。
     */
    @Test
    void newCompanyTakesOverOnTheEffectiveDate() throws Exception {
        String row = attribute(project, "venue_rent", city);
        rentPaid(5_000_000);
        data(save(first, project, "venue_rent", otherCity, today.plusDays(3)));
        String next = draftId(project, "venue_rent");
        data(activate(second, next));
        assertThat(revenue(city)).isEqualTo(5_000_000);
        assertThat(revenue(otherCity)).isZero();
        assertThat(status(next)).isEqualTo("scheduled");
        assertThat(status(row)).isEqualTo("active");
        assertThat(attributions.resolveManagementEntity(project, "venue_rent", Instant.now())).isEqualTo(city);
        assertThat(current()).containsExactly(row + ":active", next + ":scheduled");

        Instant due = today.plusDays(3).atTime(12, 0).atZone(LocalZone.ID).toInstant();
        activation.activateDue(due);
        assertThat(status(next)).isEqualTo("active");
        assertThat(status(row)).isEqualTo("inactive");
        assertThat(jdbc.queryForObject("SELECT activated_at FROM revenue_stream_attribution WHERE id = ?", Timestamp.class, next))
                .isEqualTo(jdbc.queryForObject("SELECT updated_at FROM revenue_stream_attribution WHERE id = ?", Timestamp.class, row));
        assertThat(attributions.resolveManagementEntity(project, "venue_rent", due.minusSeconds(1))).as("换公司前一秒").isEqualTo(city);
        assertThat(attributions.resolveManagementEntity(project, "venue_rent", due)).as("换的那一刻起").isEqualTo(otherCity);
        String draft = draft(project, "venue_rent", city);
        assertThat(current()).as("已停用的和草案不列").containsExactly(next + ":active");
        data(send(first, ROWS + draft + "/withdraw", "{\"idempotency_key\": \"%s\"}".formatted(key())));
        assertThat(status(draft)).isEqualTo("inactive");
        assertThat(status(next)).isEqualTo("active");
    }

    /**
     * NEW4-R1（PGM:498「不追溯改变历史」）：场地租金全平台归甲、11 月收租 50,000.00；本综合体批过一版换乙的，到日还没转正就又批了一版归甲的，乙那版从没用过：
     * 停用、没有启用时刻。50,000.00 仍归甲；把没用过的也算进来，就会整笔归到乙。
     */
    @Test
    void approvedButNeverUsedVersionTakesNoRevenue() throws Exception {
        attribute(null, "venue_rent", city);
        rentPaid(5_000_000);
        data(save(first, project, "venue_rent", otherCity, today.plusDays(3)));
        String never = draftId(project, "venue_rent");
        data(activate(second, never));
        Instant before = Instant.now();
        // 到了那天，系统还没来得及转正，当天的新版先批准了（第 818 条）；作业先跑的话两版逐条转正，乙那版会有启用时刻。
        jdbc.update("UPDATE revenue_stream_attribution SET effective_from = ? WHERE id = ?", today, never);
        attribute(project, "venue_rent", city);
        assertThat(status(never)).isEqualTo("inactive");
        assertThat(jdbc.queryForObject("SELECT activated_at FROM revenue_stream_attribution WHERE id = ?", Timestamp.class, never)).isNull();
        assertThat(attributions.resolveManagementEntity(project, "venue_rent", before)).isEqualTo(city);
        assertThat(revenue(city)).isEqualTo(5_000_000);
        assertThat(revenue(otherCity)).isZero();
    }

    /** NEW4-R1（BSM:576）：最高权限本人提交三天后的，当场待生效，不进待复核队列。 */
    @Test
    void masterOwnChangeWaitsForItsDateWithoutReview() throws Exception {
        data(save(web.master(), project, "venue_rent", city, today.plusDays(3)));
        String id = jdbc.queryForObject("SELECT id FROM revenue_stream_attribution WHERE project_id = ?", String.class, project);
        assertThat(status(id)).isEqualTo("scheduled");
        assertThat(overview().path("pending_drafts").findValuesAsText("id")).doesNotContain(id);
        assertThat(current()).containsExactly(id + ":scheduled");
    }

    /**
     * 1244-R1（BSM:1723「对应城市项目公司」；ENUM:230）：场地租金只收城市项目公司。11 月场地租金 50,000.00，改前能配给娱乐平台公司，整笔进它的收入、城市项目公司 0.00；
     * 改后娱乐平台公司、对方公司、不存在的编号、归各商户自己都存不进。
     */
    @Test
    void venueRentGoesOnlyToACityProjectCompany() throws Exception {
        String counterparty = "raa_cp_" + s;
        company(counterparty, "对方公司", "management_company");
        for (String wrong : new String[] {"be_ent_platform", counterparty, "raa_none_" + s, null}) {
            assertRefused(isolated(() -> save(first, project, "venue_rent", wrong)), 400, "VALIDATION_FAILED", "这类收入只能归城市项目公司");
        }
        rentPaid(5_000_000);
        attribute(project, "venue_rent", city);
        assertThat(revenue(city)).isEqualTo(5_000_000);
    }

    /**
     * 1114-R2、1244-R1（BSM:1717～1724、752；ENUM:230）：每类收入只能归写明的那家公司，订台低消、非散台服务费只能归「各商户自己」，保存与复核都拦、旧生效行不动。
     * 改前只要不是归各商户自己，哪家公司都存得进、转得正。
     */
    @Test
    void everyRevenueGoesOnlyToItsOwnCompany() throws Exception {
        String[][] owners = {{"all_pass_ticket", "be_ent_platform", "娱乐平台公司"}, {"ticket_service_fee", "be_ent_platform", "娱乐平台公司"},
                {"pass_gift_cost", "be_ent_platform", "娱乐平台公司"}, {"amusement_ticket", "be_amusement", "游乐公司"},
                {"performance_ticket", "be_media", "传媒公司"}, {"supply_goods", "be_central_catering", "中央餐饮公司"}};
        for (String[] owner : owners) {
            for (String wrong : new String[] {city, "be_media".equals(owner[1]) ? "be_amusement" : "be_media", null}) {
                assertRefused(isolated(() -> save(first, project, owner[0], wrong)), 400, "VALIDATION_FAILED", "这类收入只能归" + owner[2]);
            }
            assertThat(status(attribute(project, owner[0], owner[1]))).isEqualTo("active");
        }
        for (String stream : List.of("table_dining", "bar_service_fee")) {
            assertRefused(isolated(() -> save(first, project, stream, "be_ent_platform")), 400, "VALIDATION_FAILED", "这类收入只能归各商户自己");
            assertThat(status(attribute(project, stream, null))).isEqualTo("active");
        }

        String row = attribute(project, "venue_rent", city);
        for (String wrong : new String[] {"be_ent_platform", null}) {
            String draft = "raa_d" + (++seq) + "_" + s;
            jdbc.update("INSERT INTO revenue_stream_attribution (id, project_id, revenue_stream, management_entity_id, beneficiary_kind, status, is_draft,"
                    + " updated_by, updated_at, effective_from) VALUES (?, ?, 'venue_rent', ?, ?, 'active', TRUE, ?, now(), ?)", draft, project, wrong,
                    wrong == null ? "per_merchant" : "entity", "raa_u1_" + s, today);
            assertRefused(isolated(() -> activate(second, draft)), 400, "VALIDATION_FAILED", "这类收入只能归城市项目公司");
            assertThat(status(row)).isEqualTo("active");
            jdbc.update("DELETE FROM revenue_stream_attribution WHERE id = ?", draft);
        }
    }

    /**
     * 1114-R3：没指定供货归属时 11 月供货付款 8,000.00 不进中央餐饮公司，利润查询写明本综合体供货货款还没指定归哪家公司；配好以后收入
     * 多 8,000.00、不再列。改前同样不进，但没有任何提示。酒吧公司看的是自己店的口径，不列。
     */
    @Test
    void profitListsRevenueThatBelongsToNoCompany() throws Exception {
        String catering = "be_central_catering";
        supplyPaid(catering, 800_000);
        JsonNode before = profit(catering);
        // 出厂那家公司在同一个库里可能有别的收入，比的是配好前后的差额。
        long others = before.path("revenue_cent").asLong(-1);
        assertThat(others).isNotNegative();
        assertThat(before.path("basis").asText()).isEqualTo("platform");
        assertThat(unattributed(before)).contains("supply_goods", "venue_rent").doesNotContain("table_dining", "bar_service_fee");

        attribute(project, "supply_goods", catering);
        attribute(null, "venue_rent", city);
        JsonNode after = profit(catering);
        assertThat(after.path("revenue_cent").asLong()).isEqualTo(others + 800_000);
        assertThat(unattributed(after)).doesNotContain("supply_goods", "venue_rent");

        jdbc.update("UPDATE revenue_stream_attribution SET status = 'inactive' WHERE project_id = ?", project);
        assertThat(unattributed(profit(catering))).contains("supply_goods");
        String barCompany = "raa_bc_" + s;
        company(barCompany, "酒吧公司", "management_company");
        jdbc.update("INSERT INTO merchants (id, merchant_name, merchant_type, business_entity_id, project_id, status, created_at, updated_at)"
                + " VALUES (?, ?, 'bar', ?, ?, 'active', now(), now())", "raa_bar_" + s, "收入归属酒吧" + s, barCompany, project);
        JsonNode bar = profit(barCompany);
        assertThat(bar.path("basis").asText()).isEqualTo("dividend");
        assertThat(bar.path("unattributed_revenues").isArray()).isTrue();
        assertThat(bar.path("unattributed_revenues")).isEmpty();
    }

    // ───────── 夹具 ─────────

    private void company(String id, String name, String role) {
        jdbc.update("INSERT INTO business_entities (id, entity_name, entity_role, status, created_at, updated_at)"
                + " VALUES (?, ?, ?, 'active', now(), now())", id, name + s, role);
    }

    /** 本综合体 2026-11 收到的一笔合同租金。 */
    private void rentPaid(long cent) {
        paid("receivable", "raa_tenant_" + s, "contract_rent", cent);
    }

    /** 本综合体门店 2026-11 付清的一笔要货货款（应付行来源回指流转单）。 */
    private void supplyPaid(String catering, long cent) {
        String order = "raa_itf_" + s;
        jdbc.update("INSERT INTO inventory_transfer_orders (id, transfer_type, from_owner_type, from_owner_id, to_owner_type, to_owner_id, status)"
                + " VALUES (?, 'supply', 'supply_entity', ?, 'merchant', ?, 'completed')", order, catering, "raa_shop_" + s);
        String item = paid("payable", catering, "inventory_transfer", cent);
        jdbc.update("INSERT INTO ar_ap_item_sources (id, ar_ap_item_id, source_type, source_id, amount_cent, created_at)"
                + " VALUES (?, ?, 'inventory_transfer', ?, ?, now())", "src_" + item, item, order, cent);
    }

    private String paid(String direction, String counterparty, String sourceType, long cent) {
        String item = "raa_ar" + (++seq) + "_" + s;
        jdbc.update("INSERT INTO ar_ap_items (id, item_no, direction, counterparty_id, source_type, source_id, amount_cent, paid_amount_cent,"
                + " unpaid_amount_cent, due_date, status, created_at, updated_at, project_id)"
                + " VALUES (?, ?, ?, ?, ?, ?, ?, ?, 0, DATE '2026-11-10', 'settled', now(), now(), ?)", item, item, direction, counterparty, sourceType, item,
                cent, cent, project);
        jdbc.update("INSERT INTO ar_ap_payments (id, ar_ap_item_id, amount_cent, payment_method, payment_time, created_at)"
                + " VALUES (?, ?, ?, 'bank_transfer', TIMESTAMPTZ '2026-11-10 14:00:00+08', now())", "pay_" + item, item, cent);
        return item;
    }

    /** 一人存草案、另一人复核转正，返回生效行编号；公司为空＝归各商户自己，综合体为空＝全平台默认。 */
    private String attribute(String projectId, String stream, String companyId) throws Exception {
        String id = draft(projectId, stream, companyId);
        data(activate(second, id));
        return id;
    }

    private String draft(String projectId, String stream, String companyId) throws Exception {
        data(save(first, projectId, stream, companyId));
        return draftId(projectId, stream);
    }

    private String draftId(String projectId, String stream) {
        return jdbc.queryForObject("SELECT id FROM revenue_stream_attribution WHERE project_id IS NOT DISTINCT FROM ?::varchar AND revenue_stream = ?"
                + " AND status = 'active' AND is_draft", String.class, projectId, stream);
    }

    /** 生效起始日期填当天，批准即生效。 */
    private ResultActions save(RequestPostProcessor who, String projectId, String stream, String companyId) throws Exception {
        return save(who, projectId, stream, companyId, today);
    }

    private ResultActions save(RequestPostProcessor who, String projectId, String stream, String companyId, LocalDate from) throws Exception {
        return send(who, BASE, "{\"idempotency_key\": \"%s\", %s\"revenue_stream\": \"%s\", %s%s}".formatted(key(),
                projectId == null ? "" : "\"project_id\": \"" + projectId + "\", ", stream, companyId == null ? "\"beneficiary_kind\": \"per_merchant\""
                        : "\"beneficiary_kind\": \"entity\", \"management_entity_id\": \"" + companyId + "\"",
                from == null ? "" : ", \"effective_from\": \"" + from + "\""));
    }

    private JsonNode overview() throws Exception {
        return data(mockMvc.perform(get(CONFIG + "/overview").with(first)));
    }

    /** 总览里本综合体现在归谁的各行：编号加状态。 */
    private List<String> current() throws Exception {
        List<String> rows = new ArrayList<>();
        overview().path("revenue_attributions").forEach(row -> {
            if (project.equals(row.path("project_id").asText())) {
                rows.add(row.path("id").asText() + ":" + row.path("status").asText());
            }
        });
        return rows;
    }

    private ResultActions activate(RequestPostProcessor who, String id) throws Exception {
        return mockMvc.perform(post(ROWS + id + "/activate").with(who));
    }

    private ResultActions archive(RequestPostProcessor who, String id) throws Exception {
        return send(who, ROWS + id + "/archive", "{\"idempotency_key\": \"%s\", \"archive_reason\": \"不再使用\"}".formatted(key()));
    }

    private ResultActions send(RequestPostProcessor who, String path, String body) throws Exception {
        return mockMvc.perform(post(path).with(who).contentType(MediaType.APPLICATION_JSON).content(body));
    }

    private String status(String id) {
        return jdbc.queryForObject("SELECT status FROM revenue_stream_attribution WHERE id = ?", String.class, id);
    }

    private JsonNode profit(String companyId) throws Exception {
        return data(mockMvc.perform(get("/api/v1/finance/entity-taxes/profits").param("business_entity_id", companyId).param("start_month", "2026-11")
                .param("end_month", "2026-11").with(first)));
    }

    private long revenue(String companyId) throws Exception {
        return profit(companyId).path("revenue_cent").asLong(-1);
    }

    /** 利润查询列出的、本综合体还没指定归哪家公司的收入；每行都带综合体名。 */
    private List<String> unattributed(JsonNode profit) {
        List<String> streams = new ArrayList<>();
        profit.path("unattributed_revenues").forEach(row -> {
            if (project.equals(row.path("project_id").asText())) {
                assertThat(row.path("project_name").asText()).isEqualTo("收入归属综合体" + s);
                streams.add(row.path("revenue_stream").asText());
            }
        });
        return streams;
    }

    private String key() {
        return "raa-" + (++seq) + "-" + s;
    }

    private JsonNode data(ResultActions call) throws Exception {
        MvcResult result = call.andReturn();
        assertThat(result.getResponse().getStatus()).as(text(result)).isEqualTo(200);
        return json.readTree(text(result)).path("data");
    }

    private void assertRefused(MvcResult result, int status, String code, String message) throws Exception {
        assertThat(result.getResponse().getStatus()).as(text(result)).isEqualTo(status);
        assertThat(json.readTree(text(result)).path("detail_code").asText()).isEqualTo(code);
        if (message != null) {
            assertThat(json.readTree(text(result)).path("message").asText()).isEqualTo(message);
        }
    }

    private static String text(MvcResult result) throws Exception {
        return result.getResponse().getContentAsString(StandardCharsets.UTF_8);
    }

    private interface Request {
        ResultActions perform() throws Exception;
    }

    /** 预期失败的请求放在保存点里发，不把测试事务标成只能回滚。 */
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
}
