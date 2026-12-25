package com.complex.platform.settlement;

// 文件版本：V0.02

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import com.complex.platform.support.WebLoginFixture;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.charset.StandardCharsets;
import java.sql.Timestamp;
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

    private static final String BASE = "/api/v1/settlement/config/revenue-stream-attribution";
    private static final String ROWS = "/api/v1/settlement/config/revenue_stream_attribution/";

    @DynamicPropertySource
    static void masterPublicKey(DynamicPropertyRegistry registry) {
        WebLoginFixture.masterPublicKey(registry);
    }

    @Autowired private MockMvc mockMvc;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private PlatformTransactionManager transactions;

    private final ObjectMapper json = new ObjectMapper();
    private final String s = String.valueOf(System.nanoTime());
    private final String project = "raa_p_" + s;
    private final String city = "raa_c1_" + s;
    private final String otherCity = "raa_c2_" + s;
    private RequestPostProcessor first;
    private RequestPostProcessor second;
    private int seq;

    @BeforeEach
    void seed() throws Exception {
        jdbc.update("INSERT INTO projects (id, venue_type, name, status, created_at, updated_at) VALUES (?, 'complex', ?, 'active', now(), now())",
                project, "收入归属综合体" + s);
        company(city, "城市项目公司");
        company(otherCity, "另一家城市项目公司");
        // 利润按月算，票务月度分账要先确认（另一个项目的空单）。
        jdbc.update("INSERT INTO settlement_bills (id, project_id, period_start, period_end, status) VALUES (?, ?, DATE '2026-11-01', DATE '2026-11-30',"
                + " 'confirmed')", "raa_sb_" + s, "raa_px_" + s);
        WebLoginFixture web = new WebLoginFixture(mockMvc, jdbc);
        List<RequestPostProcessor> staff = new ArrayList<>();
        for (String user : List.of("raa_u1_" + s, "raa_u2_" + s)) {
            staff.add(web.staff(user, "staff", project, null, "settlement.config.view", "settlement.config.manage", "finance.entity_tax.view"));
            jdbc.update("UPDATE roles SET view_all_projects = TRUE WHERE id = ?", "role_" + user);
        }
        first = staff.get(0);
        second = staff.get(1);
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
        String replaced = attribute(null, "amusement_ticket", otherCity);
        assertThat(replaced).isNotEqualTo(shipped);
        assertRefused(isolated(() -> archive(first, replaced)), 409, "REVENUE_ATTRIBUTION_REQUIRED", null);
    }

    /**
     * 1114-R2：只有订台低消、非散台服务费能归「各商户自己」，其余七类保存 400；库里已有的这种草案复核也 400、旧生效行不动。
     * 改前场地租金能这样存、能转正，转正后当月 50,000.00 租金不归任何公司。
     */
    @Test
    void onlyBarStreamsMayBelongToEachMerchant() throws Exception {
        String row = attribute(project, "venue_rent", city);
        for (String stream : List.of("venue_rent", "supply_goods", "all_pass_ticket", "ticket_service_fee", "pass_gift_cost", "amusement_ticket",
                "performance_ticket")) {
            assertRefused(isolated(() -> save(first, project, stream, null)), 400, "VALIDATION_FAILED", "这类收入只能归某一家公司");
        }
        String draft = "raa_d_" + s;
        jdbc.update("INSERT INTO revenue_stream_attribution (id, project_id, revenue_stream, beneficiary_kind, status, is_draft, updated_by, updated_at)"
                + " VALUES (?, ?, 'venue_rent', 'per_merchant', 'active', TRUE, ?, now())", draft, project, "raa_u1_" + s);
        assertRefused(isolated(() -> activate(second, draft)), 400, "VALIDATION_FAILED", "这类收入只能归某一家公司");
        assertThat(status(row)).isEqualTo("active");

        for (String stream : List.of("table_dining", "bar_service_fee")) {
            assertThat(status(attribute(project, stream, null))).isEqualTo("active");
        }
    }

    /**
     * 1114-R3：没指定供货归属时 11 月供货付款 8,000.00 不进中央餐饮公司（收入 0），利润查询写明本综合体供货货款还没指定归哪家公司；配好以后收入
     * 8,000.00、不再列。改前收入同样是 0，但没有任何提示。酒吧公司看的是自己店的口径，不列。
     */
    @Test
    void profitListsRevenueThatBelongsToNoCompany() throws Exception {
        String catering = "raa_cc_" + s;
        company(catering, "中央餐饮公司");
        supplyPaid(catering, 800_000);
        JsonNode before = profit(catering);
        assertThat(before.path("revenue_cent").asLong(-1)).isZero();
        assertThat(before.path("basis").asText()).isEqualTo("platform");
        assertThat(unattributed(before)).contains("supply_goods", "venue_rent").doesNotContain("table_dining", "bar_service_fee");

        attribute(project, "supply_goods", catering);
        attribute(null, "venue_rent", city);
        JsonNode after = profit(catering);
        assertThat(after.path("revenue_cent").asLong()).isEqualTo(800_000);
        assertThat(unattributed(after)).doesNotContain("supply_goods", "venue_rent");

        jdbc.update("UPDATE revenue_stream_attribution SET status = 'inactive' WHERE project_id = ?", project);
        assertThat(unattributed(profit(catering))).contains("supply_goods");
        String barCompany = "raa_bc_" + s;
        company(barCompany, "酒吧公司");
        jdbc.update("INSERT INTO merchants (id, merchant_name, merchant_type, business_entity_id, project_id, status, created_at, updated_at)"
                + " VALUES (?, ?, 'bar', ?, ?, 'active', now(), now())", "raa_bar_" + s, "收入归属酒吧" + s, barCompany, project);
        JsonNode bar = profit(barCompany);
        assertThat(bar.path("basis").asText()).isEqualTo("dividend");
        assertThat(bar.path("unattributed_revenues").isArray()).isTrue();
        assertThat(bar.path("unattributed_revenues")).isEmpty();
    }

    // ───────── 夹具 ─────────

    private void company(String id, String name) {
        jdbc.update("INSERT INTO business_entities (id, entity_name, entity_role, status, created_at, updated_at)"
                + " VALUES (?, ?, 'management_company', 'active', now(), now())", id, name + s);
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
        return jdbc.queryForObject("SELECT id FROM revenue_stream_attribution WHERE project_id IS NOT DISTINCT FROM ?::varchar AND revenue_stream = ?"
                + " AND status = 'active' AND is_draft", String.class, projectId, stream);
    }

    private ResultActions save(RequestPostProcessor who, String projectId, String stream, String companyId) throws Exception {
        return send(who, BASE, "{\"idempotency_key\": \"%s\", %s\"revenue_stream\": \"%s\", %s}".formatted(key(),
                projectId == null ? "" : "\"project_id\": \"" + projectId + "\", ", stream, companyId == null ? "\"beneficiary_kind\": \"per_merchant\""
                        : "\"beneficiary_kind\": \"entity\", \"management_entity_id\": \"" + companyId + "\""));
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
