package com.complex.platform.settlement;

// 文件版本：V0.05

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.complex.platform.support.WebLoginFixture;
import com.complex.platform.common.BusinessDayResolver;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Instant;
import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.web.servlet.request.RequestPostProcessor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.annotation.Transactional;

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
class CommissionRateNoticeProdHttpTests {

    @DynamicPropertySource
    static void masterPublicKey(DynamicPropertyRegistry registry) {
        WebLoginFixture.masterPublicKey(registry);
    }

    @Autowired private MockMvc mockMvc;
    @Autowired private ObjectMapper json;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private BusinessDayResolver days;
    @Autowired private JdbcCommissionPointsConfigRepository rates;
    @Autowired private SettlementConfigScheduledActivationService activation;

    private static final String BASE = "/api/v1/settlement/config/";
    private final String key = Long.toString(System.nanoTime());
    private final String project = "proj_727_" + key;
    private final String bar = "bar_727_" + key;
    private final String writer = "writer_727_" + key;
    private WebLoginFixture web;
    private RequestPostProcessor drafter;
    private RequestPostProcessor reviewer;
    private LocalDate today;
    private int seq;

    @BeforeEach
    void setup() throws Exception {
        jdbc.update("INSERT INTO projects(id,venue_type,name,status,created_at,updated_at) VALUES(?,'complex','提成项目','active',now(),now())", project);
        merchant(bar, "甲店", "bar");
        web = new WebLoginFixture(mockMvc, jdbc);
        drafter = web.staff(writer, "staff", project, null, "settlement.config.manage", "settlement.config.view");
        reviewer = web.staff("reviewer_727_" + key, "staff", project, null, "settlement.config.manage", "settlement.config.view");
        today = days.merchantBusinessDate(project, bar, Instant.now());
    }

    private void merchant(String id, String name, String type) {
        jdbc.update("INSERT INTO merchants(id,merchant_name,merchant_type,project_id,status,created_at,updated_at) "
                + "VALUES(?,?,?,?,'active',now(),now())", id, name, type, project);
    }

    private org.springframework.test.web.servlet.ResultActions periodDraft(String store, int days, int min, int max) throws Exception {
        return mockMvc.perform(post(BASE + "commission-notice-period").contentType("application/json").with(drafter)
                .content(json.writeValueAsBytes(Map.of("idempotency_key", key + "-" + ++seq,
                        "merchant_id", store, "notice_days", days, "min_days", min, "max_days", max, "effective_from", today.toString()))));
    }

    private void period(String store, int days) throws Exception {
        periodDraft(store, days, 1, 20).andExpect(status().isOk());
        String id = jdbc.queryForObject("SELECT id FROM bar_commission_notice_periods WHERE merchant_id=? AND is_draft AND status='active'",
                String.class, store);
        mockMvc.perform(post(BASE + "commission_notice_period/" + id + "/activate").with(reviewer)).andExpect(status().isOk());
    }

    private RequestPostProcessor employee(String code, String store, boolean sales, String employment) throws Exception {
        String user = code + key;
        RequestPostProcessor loggedIn = web.staff(user, "staff", project, store, "staff.notice.view");
        jdbc.update("INSERT INTO staff_profiles(id,user_id,merchant_id,project_id,name,registration_status,status,employment_status,"
                + "is_sales_position,created_at,updated_at) VALUES(?,?,?,?,'在岗员工','approved','active',?,?,now(),now())",
                "p_" + user, user, store, project, employment, sales);
        return loggedIn;
    }

    private String ownNotices(RequestPostProcessor person) throws Exception {
        return mockMvc.perform(get("/api/v1/staff/notices").with(person)).andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString(java.nio.charset.StandardCharsets.UTF_8);
    }

    @Test
    void periodNeedsAnActiveBarBoundsAndIndependentApproval() throws Exception {
        merchant("retail" + key, "零售店", "retail");
        periodDraft("retail" + key, 2, 1, 5).andExpect(status().isBadRequest());
        periodDraft(bar, 0, 0, 5).andExpect(status().isBadRequest());
        periodDraft(bar, 2, 3, 5).andExpect(status().isBadRequest());
        periodDraft(bar, 8, 1, 5).andExpect(status().isBadRequest());
        periodDraft(bar, 4, 1, 5).andExpect(status().isOk());
        String id = jdbc.queryForObject("SELECT id FROM bar_commission_notice_periods WHERE merchant_id=? AND is_draft",
                String.class, bar);
        mockMvc.perform(post(BASE + "commission_notice_period/" + id + "/activate").with(drafter)).andExpect(status().isForbidden());
        String overview = mockMvc.perform(get(BASE + "overview").with(reviewer)).andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString(java.nio.charset.StandardCharsets.UTF_8);
        assertThat(overview).contains("commission_notice_period", "甲店", id, "4 天");
        mockMvc.perform(post(BASE + "commission_notice_period/" + id + "/activate").with(reviewer)).andExpect(status().isOk());
        var current = mockMvc.perform(get(BASE + "overview").with(reviewer)).andExpect(status().isOk()).andReturn();
        assertThat(json.readTree(current.getResponse().getContentAsByteArray()).path("data").path("commission_notice_periods"))
                .anySatisfy(row -> {
                    assertThat(row.path("merchant_id").asText()).isEqualTo(bar);
                    assertThat(row.path("notice_days").asInt()).isEqualTo(4);
                });
    }

    @Test
    void activePrincipalAndCrossStoreSalesReceiveEvenWithoutPreviousBookingsAndOthersCannotRead() throws Exception {
        String other = "other_" + key;
        merchant(other, "乙店", "bar");
        period(bar, 2);
        var principal = employee("owner", other, false, "employed");
        var cross = employee("cross", other, true, "trial");
        var experienced = employee("experienced", other, true, "employed");
        jdbc.update("UPDATE bar_orders SET sales_staff_id=? WHERE id=?", "experienced" + key, order(bar));
        var previous = employee("past", other, false, "employed");
        jdbc.update("INSERT INTO dividend_plans(id,merchant_id,principal_user_id,principal_name,status,payout_pay_slot,effective_from) "
                + "VALUES(?,?,?,'上任主理人','active',1,?)", "past_" + key, bar, "past" + key, today.minusDays(1));
        var former = employee("former", bar, true, "departed");
        var unrelated = employee("other", other, false, "employed");
        var suspended = employee("suspend", other, true, "employed");
        jdbc.update("INSERT INTO bar_staff_booking_suspensions(id,merchant_id,staff_user_id,status,stat_month,no_show_count,booking_count,"
                + "limit_pct,trigger_reservation_id,suspended_at) VALUES(?,?,?,'suspended','2026-01',3,5,20,?,now())",
                "sus_" + key, bar, "suspend" + key, key);
        jdbc.update("INSERT INTO dividend_plans(id,merchant_id,principal_user_id,principal_name,status,payout_pay_slot,effective_from) "
                + "VALUES(?,?,?,'主理人','active',1,?)", "owner_" + key, bar, "owner" + key, today);
        String id = draft(bar, "sales", 1371, today.plusDays(4));
        approve(id);
        assertThat(ownNotices(principal)).contains("甲店", "13.71%");
        assertThat(ownNotices(cross)).contains("甲店", "13.71%");
        assertThat(ownNotices(experienced)).contains("甲店", "13.71%");
        for (var excluded : List.of(unrelated, suspended, previous)) assertThat(ownNotices(excluded)).doesNotContain("13.71%");
        mockMvc.perform(get("/api/v1/staff/notices").with(former)).andExpect(status().isUnauthorized());
        assertThat(jdbc.queryForObject("SELECT count(*) FROM employee_notices WHERE staff_profile_id=? AND body LIKE '%13.71%'",
                Integer.class, "p_former" + key)).isZero();
        activation.activateDue(Instant.now().plus(5, ChronoUnit.DAYS));
        activation.activateDue(Instant.now().plus(6, ChronoUnit.DAYS));
        assertThat(contents(id)).hasSize(1);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM employee_notices WHERE staff_profile_id=? AND body LIKE '%13.71%'",
                Integer.class, "p_cross" + key)).isOne();
    }

    @Test
    void nonSalesIsLimitedToOwnAndCurrentDispatchesWithoutOverlappingDuplicates() throws Exception {
        String other = "other_" + key;
        merchant(other, "乙店", "bar");
        period(bar, 2);
        var local = employee("local", bar, false, "employed");
        var dispatched = employee("dispatch", other, false, "employed");
        var ended = employee("ended", other, false, "employed");
        var sales = employee("sales", bar, true, "employed");
        for (String code : List.of("local", "dispatch", "ended")) {
            jdbc.update("INSERT INTO staff_dispatch_records(id,user_id,company_id,merchant_id,project_id,start_date,end_date) VALUES(?,?,?,?,?,?,?)",
                    "d_" + code + key, code + key, project, bar, project, today.minusDays(5), code.equals("ended") ? today.minusDays(1) : null);
        }
        approve(draft(bar, "non_sales", 731, today.plusDays(3)));
        assertThat(ownNotices(local)).contains("甲店", "非销售岗", "7.31%");
        assertThat(ownNotices(dispatched)).contains("甲店", "非销售岗", "7.31%");
        assertThat(ownNotices(ended)).doesNotContain("7.31%");
        assertThat(ownNotices(sales)).doesNotContain("7.31%");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM employee_notices WHERE staff_profile_id=? AND body LIKE '%7.31%'",
                Integer.class, "p_local" + key)).isOne();
    }

    private String draft(String merchant, String role, int rate, LocalDate date) throws Exception {
        Map<String, Object> form = new java.util.LinkedHashMap<>();
        form.put("idempotency_key", key + "-" + ++seq);
        form.put("project_id", project);
        form.put("merchant_id", merchant);
        form.put("role_type", role);
        form.put("rate_bp", rate);
        form.put("effective_from", date.toString());
        mockMvc.perform(post(BASE + "commission-rate").contentType("application/json").with(drafter)
                .content(json.writeValueAsBytes(form))).andExpect(status().isOk());
        return jdbc.queryForObject("SELECT id FROM bar_commission_rate_configs WHERE updated_by=? AND is_draft AND status='active'",
                String.class, writer);
    }

    private void approve(String id) throws Exception {
        mockMvc.perform(post(BASE + "commission_rate/" + id + "/activate").with(reviewer)).andExpect(status().isOk());
    }

    private List<String> contents(String id) {
        return jdbc.queryForList("SELECT content FROM merchant_zone_notices WHERE source_id=? AND merchant_id=? ORDER BY created_at, id",
                String.class, id, bar);
    }

    private String order(String store) {
        String id = "order_" + key + ++seq;
        jdbc.update("INSERT INTO bar_tables(id,bar_id,table_code,table_name,table_type,status,created_at,updated_at) "
                + "VALUES(?,?,?,'卡座','booth','available',now(),now())", id, store, id);
        jdbc.update("INSERT INTO bar_orders(id,bar_id,merchant_id,table_id,order_source,status,total_amount_cent,currency,created_at,updated_at,order_type) "
                + "VALUES(?,?,?,?,'staff','billed',10000,'CNY',now(),now(),'standard')", id, store, store, id);
        return id;
    }

    @Test
    void missingPeriodBlocksSaveAndNamesTheUnconfiguredStore() throws Exception {
        var response = mockMvc.perform(post(BASE + "commission-rate").contentType("application/json").with(drafter)
                .content(json.writeValueAsBytes(Map.of("idempotency_key", key, "project_id", project, "merchant_id", bar, "rate_bp", 1845,
                        "role_type", "sales", "effective_from", today.toString())))).andExpect(status().isConflict()).andReturn();
        assertThat(response.getResponse().getContentAsString(java.nio.charset.StandardCharsets.UTF_8)).contains("甲店", "通告期");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM bar_commission_rate_configs WHERE project_id=?", Integer.class, project)).isZero();
    }

    @Test
    void differentStoreDeadlinesStartAtApprovalAndOrdersKeepTheirOwnRate() throws Exception {
        String other = "bar_other_" + key;
        merchant(other, "乙店", "bar");
        period(bar, 2);
        period(other, 5);
        String id = draft(null, "sales", 1873, today);
        jdbc.update("UPDATE bar_commission_rate_configs SET updated_at=now()-interval '3 days' WHERE id=?", id);
        String before = order(bar);
        approve(id);
        assertThat(contents(id)).singleElement().asString().contains("18.73%", today.plusDays(2).toString());
        assertThat(jdbc.queryForObject("SELECT effective_date FROM merchant_zone_notices WHERE source_id=? AND merchant_id=?",
                LocalDate.class, id, other)).isEqualTo(today.plusDays(5));
        period(other, 1);
        assertThat(rates.findCommissionRateBp(project, bar, "sales")).isEqualTo(1500);
        activation.activateDue(days.start(project, bar, today.plusDays(2)).minusSeconds(1));
        assertThat(rates.findCommissionRateBp(project, bar, "sales")).isEqualTo(1500);
        activation.activateDue(days.start(project, bar, today.plusDays(2)));
        assertThat(rates.findCommissionRateBp(project, bar, "sales")).isEqualTo(1873);
        assertThat(rates.findCommissionRateBp(project, other, "sales")).isEqualTo(1500);
        String a = order(bar);
        String b = order(other);
        activation.activateDue(days.start(project, other, today.plusDays(5)));
        assertThat(rates.findCommissionRateBp(project, other, "sales")).isEqualTo(1873);
        assertThat(rates.lockedCommissionRateBp(before, bar, "sales")).isEqualTo(1500);
        assertThat(rates.lockedCommissionRateBp(a, bar, "sales")).isEqualTo(1873);
        assertThat(rates.lockedCommissionRateBp(b, other, "sales")).isEqualTo(1500);
        assertThat(rates.lockedCommissionRateBp(order(other), other, "sales")).isEqualTo(1873);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM merchant_zone_notices WHERE source_id=?", Integer.class, id)).isEqualTo(2);
    }

    @Test
    void futureVersionAnnouncedAtApprovalOnlyAndDrafterCannotAnnounce() throws Exception {
        period(bar, 1);
        LocalDate tomorrow = today.plusDays(1);
        String id = draft(bar, "sales", 1732, tomorrow);
        mockMvc.perform(post(BASE + "commission_rate/" + id + "/activate").with(drafter)).andExpect(status().isForbidden());
        assertThat(contents(id)).isEmpty();
        approve(id);
        assertThat(contents(id)).singleElement().asString().contains("甲店", "销售", "17.32%", tomorrow.toString());
        assertThat(jdbc.queryForObject("SELECT effective_date FROM merchant_zone_notices WHERE source_id=?", LocalDate.class, id)).isEqualTo(tomorrow);
        activation.activateDue(Instant.now().plus(2, ChronoUnit.DAYS));
        assertThat(contents(id)).hasSize(1);
    }

    @Test
    void approvedRateAndSubsequentFallbackEachAnnounceTheirOwnRate() throws Exception {
        period(bar, 2);
        String id = draft(bar, "non_sales", 800, today.plusDays(2));
        approve(id);
        assertThat(contents(id)).singleElement().asString().contains("甲店", "非销售", "8%", today.plusDays(2).toString());
        activation.activateDue(Instant.now().plus(2, ChronoUnit.DAYS));
        mockMvc.perform(post(BASE + "commission_rate/" + id + "/archive").with(drafter).contentType("application/json")
                .content(json.writeValueAsBytes(Map.of("archive_reason", "恢复默认提成", "idempotency_key", "off-" + key))))
                .andExpect(status().isOk());
        assertThat(contents(id)).hasSize(2).anySatisfy(body -> assertThat(body).contains("非销售", "10%"));
        assertThat(rates.findCommissionRateBp(project, bar, "non_sales")).isEqualTo(800);
        activation.activateDue(Instant.now().plus(3, ChronoUnit.DAYS));
        assertThat(rates.findCommissionRateBp(project, bar, "non_sales")).isEqualTo(1000);
    }

    @Test
    void projectChangeSkipsStoresUsingTheirOwnRateAndNonBars() throws Exception {
        period(bar, 1);
        String other = "bar_other_" + key;
        merchant(other, "乙店", "bar");
        merchant("shop_" + key, "丙店", "retail");
        jdbc.update("INSERT INTO bar_commission_rate_configs(id,project_id,merchant_id,role_type,rate_bp) VALUES(?,?,?,'sales',1200)",
                "special_" + key, project, other);
        String id = draft(null, "sales", 2000, days.businessDate(project, null, Instant.now()).plusDays(2));
        approve(id);
        assertThat(jdbc.queryForList("SELECT merchant_id FROM merchant_zone_notices WHERE source_id=?", String.class, id)).containsExactly(bar);
        assertThat(contents(id)).singleElement().asString().contains("甲店", "20%").doesNotContain("乙店", "丙店");
        activation.activateDue(Instant.now().plus(3, ChronoUnit.DAYS));
        assertThat(rates.lockedCommissionRateBp(order(other), other, "sales")).isEqualTo(1200);
        assertThat(rates.lockedCommissionRateBp(order(bar), bar, "sales")).isEqualTo(2000);
    }

    @Test
    void samePercentageAndDiscardedDraftDoNotChangeTheRate() throws Exception {
        String same = draft(bar, "sales", 1500, today);
        approve(same);
        assertThat(contents(same)).isEmpty();
        period(bar, 1);
        String discarded = draft(bar, "sales", 1100, today);
        mockMvc.perform(post(BASE + "commission_rate/" + discarded + "/archive").with(reviewer).contentType("application/json")
                .content(json.writeValueAsBytes(Map.of("archive_reason", "不批准", "idempotency_key", "reject-" + key))))
                .andExpect(status().isOk());
        assertThat(contents(discarded)).isEmpty();
    }
}
