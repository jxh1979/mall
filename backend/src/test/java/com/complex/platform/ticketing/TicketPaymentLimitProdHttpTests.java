package com.complex.platform.ticketing;

// 文件版本：V0.02

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;

import com.complex.platform.support.WebLoginFixture;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.charset.StandardCharsets;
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
import org.springframework.test.web.servlet.request.RequestPostProcessor;
import org.springframework.transaction.annotation.Transactional;

/**
 * 第 1101 条（ENUM:40「支付时限为业务参数，全平台统一可配，出厂默认 5 分钟，上下限出厂为 1 至 30 分钟」；BSM:521 上下限与留痕）：下单支付时限的读、改、
 * 权限闸与留痕。真实网页登录，夹具随事务回滚。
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
class TicketPaymentLimitProdHttpTests {

    private static final String PATH = "/api/v1/ticketing/payment-limit";
    private static final String VIEW = "ticket.product.view";
    private static final String MANAGE = "ticket.product.manage";
    private static final String UPDATED = "ticket.payment_limit_updated";
    private static final String UPDATE_FAILED = "ticket.payment_limit_update_failed";

    @DynamicPropertySource
    static void masterPublicKey(DynamicPropertyRegistry registry) {
        WebLoginFixture.masterPublicKey(registry);
    }

    @Autowired private MockMvc mockMvc;
    @Autowired private JdbcTemplate jdbc;

    private final ObjectMapper json = new ObjectMapper();
    private final String s = String.valueOf(System.nanoTime());
    private final String project = "prj_tpl_" + s;
    private WebLoginFixture web;
    private RequestPostProcessor nationwide;
    private int seq;

    @BeforeEach
    void seed() throws Exception {
        jdbc.update("INSERT INTO projects(id,venue_type,name,status,created_at,updated_at) VALUES(?,'complex',?,'active',now(),now())",
                project, "支付时限综合体" + s);
        web = new WebLoginFixture(mockMvc, jdbc);
        String user = "u_tpl_all_" + s;
        nationwide = web.staff(user, "staff", project, null, VIEW, MANAGE);
        jdbc.update("UPDATE roles SET view_all_projects=TRUE WHERE id=?", "role_" + user);
    }

    @Test
    void factoryLimitIsFiveMinutesWithinOneToThirty() throws Exception {
        assertLimit(read(nationwide), 5, 1, 30);
    }

    /** 三个数一起改、读回一致，留痕写改前改后与缘由；同一请求编号重放只留一次。 */
    @Test
    void savedLimitIsReadBackAndAuditedOnce() throws Exception {
        String key = key();
        assertLimit(data(save(nationwide, key, 10, 3, 20, "周末排队长")), 10, 3, 20);
        assertLimit(data(save(nationwide, key, 10, 3, 20, "周末排队长")), 10, 3, 20);
        assertLimit(read(nationwide), 10, 3, 20);

        List<String> trail = jdbc.queryForList("SELECT metadata::text FROM audit_events WHERE event_name=? AND idempotency_key=?",
                String.class, UPDATED, key);
        assertThat(trail).hasSize(1);
        JsonNode detail = json.readTree(trail.get(0));
        assertLimit(detail.path("before"), 5, 1, 30);
        assertLimit(detail.path("after"), 10, 3, 20);
        assertThat(detail.path("reason").asText()).isEqualTo("周末排队长");
    }

    @Test
    void outOfBoundsOrIncompleteLimitIsRejectedWithTheItemNamed() throws Exception {
        assertThat(message(save(nationwide, key(), 31, 1, 30, "放宽"))).contains("支付时限").contains("上下限");
        assertThat(message(save(nationwide, key(), 2, 3, 30, "收紧"))).contains("支付时限").contains("上下限");
        assertThat(message(save(nationwide, key(), 5, 0, 30, "收紧"))).contains("下限").contains("不能小于 1");
        assertThat(message(save(nationwide, key(), null, 1, 30, "漏填"))).contains("支付时限");
        assertThat(message(save(nationwide, key(), 5, null, 30, "漏填"))).contains("下限");
        assertThat(message(save(nationwide, key(), 5, 1, null, "漏填"))).contains("上限");
        assertThat(message(save(nationwide, key(), 6, 1, 30, " "))).contains("缘由");
        assertLimit(read(nationwide), 5, 1, 30);
    }

    /** 全平台一份：只到本综合体的人持码也不能改，留失败痕迹；没有码的不能改；最高权限能改。 */
    @Test
    void onlyNationwideHoldersMayChangeIt() throws Exception {
        RequestPostProcessor local = web.staff("u_tpl_loc_" + s, "staff", project, null, VIEW, MANAGE);
        RequestPostProcessor reader = web.staff("u_tpl_view_" + s, "staff", project, null, VIEW);
        String key = key();
        assertRefused(save(local, key, 10, 1, 30, "试改"), 403, "PLATFORM_SCOPE_REQUIRED");
        assertThat(jdbc.queryForList("SELECT metadata->>'error_code' FROM audit_events WHERE event_name=? AND idempotency_key=?",
                String.class, UPDATE_FAILED, key)).containsExactly("PLATFORM_SCOPE_REQUIRED");
        assertThat(save(reader, key(), 10, 1, 30, "试改").getResponse().getStatus()).isEqualTo(403);
        assertLimit(read(local), 5, 1, 30);

        assertLimit(data(save(nationwide, key(), 10, 1, 30, "放宽")), 10, 1, 30);
        assertLimit(data(save(web.master(), key(), 8, 1, 30, "收紧")), 8, 1, 30);
    }

    /** 第 1135 条 1135-R4（BSM:585「这个刷新间隔全场用同一套统一设置、不写死」）：同一行的二维码刷新间隔同样要有全部项目范围，只管本综合体的 403 且数值不变。 */
    @Test
    void onlyNationwideHoldersMayChangeTheQrRefreshInterval() throws Exception {
        RequestPostProcessor local = web.staff("u_tpl_qr_" + s, "staff", project, null, VIEW, MANAGE);
        MvcResult refused = saveQr(local, 25);
        assertRefused(refused, 403, "PLATFORM_SCOPE_REQUIRED");
        assertThat(json.readTree(text(refused)).path("message").asText()).isEqualTo("二维码刷新间隔全国通用，要有全部项目范围的授权");
        assertThat(qrInterval()).isEqualTo(15);

        data(saveQr(nationwide, 25));
        assertThat(qrInterval()).isEqualTo(25);
        data(saveQr(web.master(), 30));
        assertThat(qrInterval()).isEqualTo(30);
    }

    /** 与二维码刷新间隔同一行，互不影响。 */
    @Test
    void qrRefreshIntervalAndLimitDoNotTouchEachOther() throws Exception {
        assertLimit(data(save(nationwide, key(), 10, 3, 20, "放宽")), 10, 3, 20);
        assertThat(qrInterval()).isEqualTo(15);
        data(saveQr(nationwide, 25));
        assertLimit(read(nationwide), 10, 3, 20);
        assertLimit(data(save(nationwide, key(), 6, 1, 30, "收紧")), 6, 1, 30);
        assertThat(qrInterval()).isEqualTo(25);
    }

    private MvcResult save(RequestPostProcessor who, String key, Integer limit, Integer min, Integer max, String reason) throws Exception {
        Map<String, Object> body = new HashMap<>();
        body.put("idempotency_key", key);
        body.put("limit_minutes", limit);
        body.put("min_minutes", min);
        body.put("max_minutes", max);
        body.put("reason", reason);
        return send(who, PATH, body);
    }

    private MvcResult saveQr(RequestPostProcessor who, int seconds) throws Exception {
        return send(who, "/api/v1/ticketing/qr-refresh-config", Map.of("idempotency_key", key(), "refresh_interval_seconds", seconds));
    }

    private MvcResult send(RequestPostProcessor who, String path, Map<String, Object> body) throws Exception {
        return mockMvc.perform(put(path).with(who).contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsString(body))).andReturn();
    }

    private JsonNode read(RequestPostProcessor who) throws Exception {
        return data(mockMvc.perform(get(PATH).with(who)).andReturn());
    }

    private int qrInterval() {
        return jdbc.queryForObject("SELECT refresh_interval_seconds FROM ticket_qr_refresh_config WHERE id='default'", Integer.class);
    }

    private String key() {
        return "tpl-" + s + "-" + (++seq);
    }

    private static void assertLimit(JsonNode limit, int minutes, int min, int max) {
        assertThat(List.of(limit.path("limit_minutes").asInt(), limit.path("min_minutes").asInt(), limit.path("max_minutes").asInt()))
                .containsExactly(minutes, min, max);
    }

    private JsonNode data(MvcResult result) throws Exception {
        assertThat(result.getResponse().getStatus()).as(text(result)).isEqualTo(200);
        return json.readTree(text(result)).path("data");
    }

    private void assertRefused(MvcResult result, int status, String code) throws Exception {
        assertThat(result.getResponse().getStatus()).as(text(result)).isEqualTo(status);
        assertThat(json.readTree(text(result)).path("detail_code").asText()).isEqualTo(code);
    }

    private String message(MvcResult result) throws Exception {
        assertRefused(result, 400, "VALIDATION_FAILED");
        return json.readTree(text(result)).path("message").asText();
    }

    private static String text(MvcResult result) throws Exception {
        return result.getResponse().getContentAsString(StandardCharsets.UTF_8);
    }
}
