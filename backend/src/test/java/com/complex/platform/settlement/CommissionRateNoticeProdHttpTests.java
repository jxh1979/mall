package com.complex.platform.settlement;

// 文件版本：V0.07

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
        form.put("min_rate_bp", 0);
        form.put("max_rate_bp", 10000);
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

    /** 1091-R8（BSM:1071、ENUM:108「须同时配置上下限」）：提成率和上下限同填、不越界才存得下；费率不变、只补上下限的不要求先有通告期。 */
    @Test
    void rateNeedsBoundsAndBoundsAloneNeedNoNoticePeriod() throws Exception {
        for (Map<String, Object> bounds : List.<Map<String, Object>>of(Map.of(), Map.of("min_rate_bp", 1000), Map.of("max_rate_bp", 3000),
                Map.of("min_rate_bp", 3000, "max_rate_bp", 1000), Map.of("min_rate_bp", 1501, "max_rate_bp", 3000),
                Map.of("min_rate_bp", 1000, "max_rate_bp", 1499), Map.of("min_rate_bp", -1, "max_rate_bp", 3000),
                Map.of("min_rate_bp", 1000, "max_rate_bp", 10001))) {
            assertThat(saveSalesRate(bounds)).as(bounds.toString()).isEqualTo(400);
        }
        assertThat(jdbc.queryForObject("SELECT count(*) FROM bar_commission_rate_configs WHERE project_id=?", Integer.class, project)).isZero();

        // 出厂销售 15%，这家店没设通告期；费率照填 15%，只补上下限。
        assertThat(saveSalesRate(Map.of("min_rate_bp", 1000, "max_rate_bp", 3000))).isEqualTo(200);
        String id = jdbc.queryForObject("SELECT id FROM bar_commission_rate_configs WHERE project_id=? AND is_draft", String.class, project);
        String overview = mockMvc.perform(get(BASE + "overview").with(reviewer)).andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString(java.nio.charset.StandardCharsets.UTF_8);
        assertThat(overview).contains("提成 1500bps（下限 1000，上限 3000）").contains("1500（上下限未配置）");
        approve(id);
        assertThat(jdbc.queryForObject("SELECT status||'|'||is_draft||'|'||rate_bp||'|'||min_rate_bp||'|'||max_rate_bp"
                + " FROM bar_commission_rate_configs WHERE id=?", String.class, id)).isEqualTo("active|false|1500|1000|3000");
    }

    private int saveSalesRate(Map<String, Object> bounds) throws Exception {
        Map<String, Object> form = new java.util.LinkedHashMap<>(bounds);
        form.putAll(Map.of("idempotency_key", key + "-" + ++seq, "project_id", project, "merchant_id", bar, "role_type", "sales",
                "rate_bp", 1500, "effective_from", today.toString()));
        return mockMvc.perform(post(BASE + "commission-rate").contentType("application/json").with(drafter)
                .content(json.writeValueAsBytes(form))).andReturn().getResponse().getStatus();
    }

    @Test
    void missingPeriodBlocksSaveAndNamesTheUnconfiguredStore() throws Exception {
        var response = mockMvc.perform(post(BASE + "commission-rate").contentType("application/json").with(drafter)
                .content(json.writeValueAsBytes(Map.of("idempotency_key", key, "project_id", project, "merchant_id", bar, "rate_bp", 1845,
                        "min_rate_bp", 0, "max_rate_bp", 10000, "role_type", "sales", "effective_from", today.toString())))).andExpect(status().isConflict()).andReturn();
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

    /** 第 818 条。 */
    private String statusOf(String id) {
        return jdbc.queryForObject("SELECT status FROM bar_commission_rate_configs WHERE id=?", String.class, id);
    }

    private String told(String store) {
        return String.join("\n", jdbc.queryForList("SELECT content FROM merchant_zone_notices WHERE merchant_id=?", String.class, store));
    }

    /** 当作 days 天前批准的，通告期照样往前移。 */
    private void approvedDaysAgo(String id, int days) {
        jdbc.update("UPDATE bar_commission_rate_configs SET effective_from=effective_from-?, updated_at=updated_at-make_interval(days=>?) WHERE id=?",
                days, days, id);
        jdbc.update("UPDATE bar_commission_rate_notices SET notified_on=notified_on-?, effective_from=effective_from-?, "
                + "notified_at=CASE WHEN notified_at='epoch' THEN notified_at ELSE notified_at-make_interval(days=>?) END WHERE config_id=?", days, days, days, id);
    }

    private void own(String store, int rate) {
        jdbc.update("INSERT INTO bar_commission_rate_configs(id,project_id,merchant_id,role_type,rate_bp) VALUES(?,?,?,'sales',?)",
                "own_" + store, project, store, rate);
    }

    private void takeDown(String id) throws Exception {
        mockMvc.perform(post(BASE + "commission_rate/" + id + "/archive").with(drafter).contentType("application/json")
                .content(json.writeValueAsBytes(Map.of("archive_reason", "恢复通用费率", "idempotency_key", key + "-" + ++seq))))
                .andExpect(status().isOk());
    }

    private void at(int days) {
        activation.activateDue(this.days.start(project, bar, today.plusDays(days)));
    }

    private int rate(String store) {
        return rates.findCommissionRateBp(project, store, "sales");
    }

    @Test
    void laterApprovalCancelsTheEarlierOneStillInItsNoticePeriod() throws Exception {
        period(bar, 5);
        var seller = employee("sale", bar, true, "employed");
        String first = draft(bar, "sales", 1200, today);
        approve(first);
        String second = draft(bar, "sales", 1500, today);
        approve(second);
        assertThat(statusOf(second)).isEqualTo("active");
        at(5);
        assertThat(rate(bar)).isEqualTo(1500);
        assertThat(statusOf(second)).isEqualTo("active");
        assertThat(statusOf(first)).isEqualTo("inactive");
        assertThat(told(bar)).contains("原定自 " + today.plusDays(5) + " 营业日起", "调整为 12% 的安排已取消");
        assertThat(ownNotices(seller)).contains("调整为 12% 的安排已取消");
    }

    @Test
    void laterProjectApprovalKeepsStoresAlreadySwitchedUntilTheirOwnNoticeEnds() throws Exception {
        String other = "bar_other_" + key;
        merchant(other, "乙店", "bar");
        period(bar, 2);
        period(other, 5);
        String first = draft(null, "sales", 1200, today);
        approve(first);
        approvedDaysAgo(first, 3);
        activation.activateDue(Instant.now());
        assertThat(rate(bar)).isEqualTo(1200);
        String second = draft(null, "sales", 1500, today);
        approve(second);
        assertThat(rate(bar)).as("甲店已按 12% 执行，改回也要先通告").isEqualTo(1200);
        assertThat(rate(other)).isEqualTo(1500);
        assertThat(contents(second)).singleElement().asString().contains("由 12% 调整为 15%", today.plusDays(2).toString());
        at(2);
        assertThat(rate(bar)).isEqualTo(1500);
        assertThat(rate(other)).isEqualTo(1500);
        assertThat(told(other)).contains("原定自 " + today.plusDays(2) + " 营业日起", "调整为 12% 的安排已取消");
        assertThat(told(bar)).doesNotContain("已取消");
        assertThat(statusOf(first)).isEqualTo("inactive");
        assertThat(statusOf(second)).isEqualTo("active");
        at(6);
        assertThat(rate(other)).isEqualTo(1500);
    }

    @Test
    void takingDownAStoreRateDuringTheProjectNoticePeriodGivesThatStoreItsOwnNotice() throws Exception {
        String other = "bar_other_" + key;
        merchant(other, "乙店", "bar");
        period(bar, 3);
        period(other, 5);
        own(bar, 1500);
        String pending = draft(null, "sales", 1200, today);
        approve(pending);
        assertThat(contents(pending)).as("甲店当时有专属费率").isEmpty();
        takeDown("own_" + bar);
        assertThat(contents(pending)).singleElement().asString().contains("由 15% 调整为 12%", today.plusDays(3).toString());
        assertThat(rate(bar)).isEqualTo(1500);
        at(2);
        assertThat(rate(bar)).isEqualTo(1500);
        at(3);
        assertThat(rate(bar)).isEqualTo(1200);
        assertThat(rate(other)).isEqualTo(1500);
        at(5);
        assertThat(rate(other)).isEqualTo(1200);
        assertThat(statusOf(pending)).isEqualTo("active");
    }

    @Test
    void projectChangeApprovedWhileAStoreRateIsBeingTakenDownAlsoNotifiesThatStore() throws Exception {
        period(bar, 2);
        own(bar, 1800);
        takeDown("own_" + bar);
        String projectRate = draft(null, "sales", 1200, today);
        approve(projectRate);
        assertThat(contents(projectRate)).singleElement().asString().contains("由 15% 调整为 12%", today.plusDays(2).toString());
        at(2);
        assertThat(rate(bar)).isEqualTo(1200);
    }

    @Test
    void storeRateApprovedBeforeTheProjectRateArrivesWithdrawsThatNotice() throws Exception {
        period(bar, 5);
        String projectRate = draft(null, "sales", 1200, today);
        approve(projectRate);
        String own = draft(bar, "sales", 1500, today);
        approve(own);
        assertThat(statusOf(own)).isEqualTo("active");
        assertThat(told(bar)).contains("调整为 12% 的安排已取消");
        at(5);
        assertThat(rate(bar)).isEqualTo(1500);
        assertThat(statusOf(projectRate)).isEqualTo("active");
    }

    @Test
    void versionsStartingOnOtherDatesStayAndAreNotifiedOnceTheyBecomeAChange() throws Exception {
        period(bar, 2);
        String back = draft(bar, "sales", 1500, today.plusDays(9));
        approve(back);
        assertThat(contents(back)).as("当时费率没有变化").isEmpty();
        String cut = draft(bar, "sales", 1200, today);
        approve(cut);
        assertThat(contents(back)).singleElement().asString().contains("由 12% 调整为 15%", today.plusDays(9).toString());
        String next = draft(bar, "sales", 1000, today.plusDays(5));
        approve(next);
        assertThat(told(bar)).doesNotContain("已取消");
        at(2);
        assertThat(rate(bar)).isEqualTo(1200);
        at(5);
        assertThat(rate(bar)).isEqualTo(1000);
        at(9);
        assertThat(rate(bar)).isEqualTo(1500);
        assertThat(List.of(statusOf(cut), statusOf(next), statusOf(back))).containsExactly("inactive", "inactive", "active");
    }

    @Test
    void noticeStatesTheRateInForceOnTheDayTheStoreActuallySwitches() throws Exception {
        period(bar, 7);
        String first = draft(bar, "sales", 1200, today.plusDays(10));
        approve(first);
        approvedDaysAgo(first, 6);
        String second = draft(bar, "sales", 1300, today);
        approve(second);
        assertThat(contents(second)).singleElement().asString().contains("自 " + today.plusDays(7) + " 营业日起", "由 12% 调整为 13%");
        at(4);
        assertThat(rate(bar)).isEqualTo(1200);
        at(7);
        assertThat(rate(bar)).isEqualTo(1300);
    }

    @Test
    void storeWhoseOwnRateStartsNoLaterGetsNoNoticeOfTheProjectChange() throws Exception {
        String own = "bar_own_" + key;
        String kept = "bar_kept_" + key;
        merchant(own, "乙店", "bar");
        merchant(kept, "丙店", "bar");
        for (String store : List.of(bar, own, kept)) period(store, 5);
        approve(draft(own, "sales", 1800, today));
        approve(draft(kept, "sales", 1500, today.plusDays(1)));
        String projectRate = draft(null, "sales", 1200, today);
        approve(projectRate);
        assertThat(told(bar)).contains("由 15% 调整为 12%");
        assertThat(told(own)).contains("由 15% 调整为 18%").doesNotContain("12%");
        assertThat(told(kept)).as("丙店次日起固定 15%，费率没变").isEmpty();
        at(5);
        assertThat(List.of(rate(bar), rate(own), rate(kept))).containsExactly(1200, 1800, 1500);
        assertThat(statusOf(projectRate)).isEqualTo("active");
    }

    @Test
    void storeRateStartingTheSameDayCancelsTheProjectNotice() throws Exception {
        period(bar, 5);
        approve(draft(null, "sales", 1200, today));
        approve(draft(bar, "sales", 1800, today));
        assertThat(told(bar)).contains("调整为 12% 的安排已取消", "由 15% 调整为 18%");
        at(5);
        assertThat(rate(bar)).isEqualTo(1800);
    }

    @Test
    void laterReservedVersionStartingTheSameDayLeavesNothingToAnnounce() throws Exception {
        String other = "bar_other_" + key;
        merchant(other, "乙店", "bar");
        period(bar, 7);
        period(other, 10);
        String reserved = draft(null, "sales", 1200, today.plusDays(4));
        approve(reserved);
        String second = draft(null, "sales", 1300, today);
        approve(second);
        assertThat(contents(second)).as("两版都排到第 7 天，按申请日更晚的 12% 执行").isEmpty();
        at(7);
        assertThat(List.of(rate(bar), rate(other))).containsExactly(1200, 1500);
        at(10);
        assertThat(List.of(rate(bar), rate(other))).containsExactly(1200, 1200);
        assertThat(List.of(statusOf(reserved), statusOf(second))).containsExactly("active", "inactive");
    }

    @Test
    void cancelledProjectNoticeDoesNotTakeEffectAfterTheStoreRateIsReplaced() throws Exception {
        String other = "bar_other_" + key;
        merchant(other, "乙店", "bar");
        period(bar, 5);
        period(other, 5);
        String projectRate = draft(null, "sales", 1200, today);
        approve(projectRate);
        String first = draft(other, "sales", 1800, today);
        approve(first);
        approvedDaysAgo(projectRate, 1);
        approvedDaysAgo(first, 1);
        approve(draft(other, "sales", 1700, today));
        String notices = told(other);
        assertThat(notices).contains("调整为 18% 的安排已取消", "由 15% 调整为 17%");
        at(4);
        assertThat(List.of(rate(bar), rate(other))).as("乙店的 12% 已通知取消").containsExactly(1200, 1500);
        at(5);
        assertThat(rate(other)).isEqualTo(1700);
        at(9);
        assertThat(rate(other)).isEqualTo(1700);
        assertThat(told(other)).isEqualTo(notices);
        assertThat(statusOf(projectRate)).isEqualTo("active");
    }

    @Test
    void unannouncedStoreRateIsAnnouncedBeforeItTakesEffectOnceItBecomesAChange() throws Exception {
        String other = "bar_other_" + key;
        merchant(other, "乙店", "bar");
        period(bar, 5);
        period(other, 5);
        String projectRate = draft(null, "sales", 1200, today);
        approve(projectRate);
        approvedDaysAgo(projectRate, 1);
        String notices = told(other);
        approve(draft(other, "sales", 1200, today));
        assertThat(told(other)).as("乙店第 4 天起已是 12%").isEqualTo(notices);
        approve(draft(null, "sales", 1500, today));
        at(5);
        assertThat(rate(other)).isEqualTo(1500);
        assertThat(told(other)).contains("自 " + today.plusDays(10) + " 营业日起，销售岗卡座提成由 15% 调整为 12%");
        at(10);
        assertThat(List.of(rate(bar), rate(other))).containsExactly(1500, 1200);
    }
}
