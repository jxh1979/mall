package com.complex.platform.ticketing;

// 文件版本：V0.01

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import com.complex.platform.amusement.AmusementBusinessDayTestFixture;
import com.complex.platform.analytics.AmusementBusinessDayAnalytics;
import com.complex.platform.common.LocalZone;
import com.complex.platform.support.WebLoginFixture;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.temporal.ChronoUnit;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.RequestPostProcessor;
import org.springframework.transaction.annotation.Transactional;

/**
 * 第 1059 条 1059-R2（BSM:1683「出厂默认起点为上午 10:00、闭店为次日 07:00」）：
 * 后台新建的综合体不配营业日就能排场次、检票，统计也不报缺配置；配了新版本，生效之后的按新的，之前的场次不变。
 * prod 档真实网页登录（最高权限破窗登录会建保留账号），随测试事务回滚。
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
class AmusementFactoryBusinessDayProdHttpTests {

    private static final String DAYS = "/api/v1/amusement/business-day-configs";

    @DynamicPropertySource
    static void masterPublicKey(DynamicPropertyRegistry registry) {
        WebLoginFixture.masterPublicKey(registry);
    }

    @Autowired private MockMvc mvc;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private ObjectMapper json;
    @Autowired private AmusementBusinessDayAnalytics analytics;

    private final String s = Long.toString(System.nanoTime());
    private final String ride = "afd_ride_" + s;
    private final String device = "afd_dev_" + s;
    private final String point = "afd_point_" + s;
    private int seq;

    @Test
    void aNewComplexRunsOnTheFactoryDayUntilItIsConfigured() throws Exception {
        RequestPostProcessor master = new WebLoginFixture(mvc, jdbc).master();
        String complex = ok(send(master, "/api/v1/platform/projects",
                Map.of("venue_type", "complex", "name", "出厂营业日综合体" + s, "status", "active"))).path("id").asText();
        ride(complex);
        RequestPostProcessor staff = new WebLoginFixture(mvc, jdbc).staff("usr_afd_" + s, "platform_admin", complex, null,
                "amusement.session.manage", "amusement.verification.execute", "verification.execute");

        // 固定日期（北京时间）：10:00 起算当日，09:59 归前一天
        String before = session(staff, "2099-03-10T09:59", "2099-03-10T11:00");
        String morning = session(staff, "2099-03-10T10:00", "2099-03-10T11:00");
        assertThat(day(before)).isEqualTo(LocalDate.of(2099, 3, 9));
        assertThat(day(morning)).isEqualTo(LocalDate.of(2099, 3, 10));

        // 此刻有一场在开，检票进场成功；游乐统计取得到营业日
        Instant now = Instant.now();
        ok(send(staff, "/api/v1/amusement/sessions", Map.of("project_id", ride, "start_time", now.minus(30, ChronoUnit.MINUTES).toString(),
                "end_time", now.plus(30, ChronoUnit.MINUTES).toString(), "status", "open")));
        AmusementTicketJdbcFixture.Data ticket = AmusementTicketJdbcFixture.anotherTicket(jdbc,
                new AmusementTicketJdbcFixture.Data(s, complex, ride, null, null, null, null, null, null, null, null, device, point), 1, "per_use");
        assertThat(ok(send(staff, "/api/v1/ticketing/verifications", Map.of("credential_type", "qr",
                "credential_payload", TicketCodeFixture.dynamic(jdbc, ticket.code(), TicketCodeFixture.PROD_SECRET), "device_id", device, "point_id", point,
                "business_context", Map.of("scenario", "ticket_checkin", "staff_id", "gate")))).path("status").asText()).isEqualTo("success");
        assertThat(analytics.detail("traffic.amusement", null, null, Instant.now(), false, 20, 0, List.of(complex)).rows()).hasSize(1);

        // 出厂版本：起点 10 点、次日 7 点闭店，上下限还没定
        JsonNode factory = versions(master, complex);
        assertThat(factory).hasSize(1);
        assertThat(factory.get(0).path("version").asText()).isEqualTo("V0.01");
        assertThat(factory.get(0).path("cutoff_hour").asInt()).isEqualTo(10);
        assertThat(factory.get(0).path("close_hour").asInt()).isEqualTo(7);
        assertThat(factory.get(0).path("min_cutoff_hour").isNull()).isTrue();
        assertThat(factory.get(0).path("max_close_hour").isNull()).isTrue();

        // 2099-04-01 09:00 起按 9 点算：之后的按新版本，之前排好的场次不变
        Map<String, Object> next = new LinkedHashMap<>(Map.of("project_id", complex, "zone_id", "Asia/Shanghai", "cutoff_hour", 9, "min_cutoff_hour", 8,
                "max_cutoff_hour", 12, "close_hour", 7, "min_close_hour", 6, "max_close_hour", 8));
        next.put("effective_at", at("2099-04-01T09:00").toString());
        next.put("reason", "提前一小时开门");
        assertThat(ok(send(master, DAYS, next)).path("version").asText()).isEqualTo("V0.02");
        assertThat(day(session(staff, "2099-04-02T09:30", "2099-04-02T10:30"))).isEqualTo(LocalDate.of(2099, 4, 2));
        assertThat(day(before)).isEqualTo(LocalDate.of(2099, 3, 9));
        assertThat(day(session(staff, "2099-03-12T09:30", "2099-03-12T10:30"))).as("新版本生效前照旧按 10 点").isEqualTo(LocalDate.of(2099, 3, 11));
    }

    private void ride(String complex) {
        String safety = "afd_safe_" + s;
        jdbc.update("INSERT INTO amusement_safety_templates(id,template_name,items_json,status,created_at,updated_at)"
                + " VALUES(?,'出厂营业日巡检','[{\"name\":\"restraint\",\"required\":true}]'::jsonb,'active',now(),now())", safety);
        jdbc.update("INSERT INTO amusement_projects(id,project_name,capacity,open_status,safety_template_id,eligibility_rule_json,location_point_id,created_at,updated_at)"
                + " VALUES(?,'出厂营业日过山车',10,'open',?,'{}'::jsonb,?,now(),now())", ride, safety, point);
        jdbc.update("INSERT INTO amusement_project_entitlements(id,project_id,entitlement_type,created_at) VALUES(?,?,'amusement_pass',now())", "afd_bind_" + s, ride);
        jdbc.update("INSERT INTO amusement_safety_inspections(id,project_id,template_id,items_json,overall_result,inspection_status,rectification_status,"
                + "reopen_status,inspected_at,submitted_at,created_at,updated_at) VALUES(?,?,?,'[{\"name\":\"restraint\",\"result\":\"pass\"}]'::jsonb,'pass','submitted',"
                + "'not_required','not_required',now(),now(),now(),now())", "afd_insp_" + s, ride, safety);
        jdbc.update("INSERT INTO terminal_devices(id,device_id,device_code,terminal_type,binding_scope,status,created_at,updated_at)"
                + " VALUES(?,?,?,'kiosk','venue','bound',now(),now())", device, "physical_" + s, "terminal_" + s);
        AmusementBusinessDayTestFixture.bind(jdbc, ride, complex);
    }

    private String session(RequestPostProcessor who, String start, String end) throws Exception {
        return ok(send(who, "/api/v1/amusement/sessions", Map.of("project_id", ride, "start_time", at(start).toString(), "end_time", at(end).toString(),
                "status", "scheduled"))).path("id").asText();
    }

    private LocalDate day(String session) {
        return jdbc.queryForObject("SELECT business_date FROM amusement_sessions WHERE id=?", LocalDate.class, session);
    }

    private JsonNode versions(RequestPostProcessor who, String complex) throws Exception {
        return ok(mvc.perform(get(DAYS).param("project_id", complex).with(who)).andReturn().getResponse()).path("versions");
    }

    private static Instant at(String beijing) {
        return LocalDateTime.parse(beijing).atZone(LocalZone.ID).toInstant();
    }

    private MockHttpServletResponse send(RequestPostProcessor who, String url, Map<String, ?> body) throws Exception {
        Map<String, Object> keyed = new LinkedHashMap<>(body);
        keyed.put("idempotency_key", "afd-" + (++seq) + "-" + s);
        return mvc.perform(post(url).with(who).contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsBytes(keyed))).andReturn().getResponse();
    }

    private JsonNode ok(MockHttpServletResponse response) throws Exception {
        String text = response.getContentAsString(StandardCharsets.UTF_8);
        assertThat(response.getStatus()).as(text).isEqualTo(200);
        return json.readTree(text).path("data");
    }
}
