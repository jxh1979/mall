package com.complex.platform.integration;

// 文件版本：V0.01

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import com.complex.platform.support.WebLoginFixture;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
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
 * 第 1256 条（BSM:801「停售生效期间新收到、尚未被平台成功受理的渠道回流订单……拒绝承接。核实已收款的，按原支付路径办理退款」；BSM:859「确因出票失败的
 * 款项自动原路退回」）：甲综合体全园故障停售期间，抖音晚到已付 388.00 元的订单，办同步的人不挂商户也登记原路待退。
 * 真实网页登录、真实接口、真库；综合体、票种与生效中的故障状态各一行直插。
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
class ChannelRejectedRefundProdHttpTests {

    private static final String[] SYNC = {"integration.channel_store_map.manage", "integration.order_sync.manage"};

    @DynamicPropertySource
    static void masterPublicKey(DynamicPropertyRegistry registry) {
        WebLoginFixture.masterPublicKey(registry);
    }

    @Autowired private MockMvc mvc;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private ObjectMapper json;

    private final String s = String.valueOf(System.nanoTime());
    private final String project = "crr_p_a_" + s;
    private final String other = "crr_p_b_" + s;
    private WebLoginFixture web;
    private RequestPostProcessor syncer;
    private int seq;

    @BeforeEach
    void seed() throws Exception {
        for (String id : new String[] {project, other}) {
            jdbc.update("INSERT INTO projects (id, venue_type, name, status, created_at, updated_at) VALUES (?, 'complex', ?, 'active', now(), now())",
                    id, id.equals(project) ? "渠道拒收甲综合体" : "渠道拒收乙综合体");
        }
        String type = "crr_tt_" + s;
        jdbc.update("INSERT INTO ticket_types (id, ticket_name, base_calendar_price_mode, weekday_price_cent, weekend_price_cent, holiday_price_cent, status,"
                + " project_id, created_at, updated_at) VALUES (?, '渠道拒收游乐票', 'flat', 38800, 38800, 38800, 'published', ?, now(), now())", type, project);
        jdbc.update("INSERT INTO entitlement_templates (id, name, entitlement_type, default_total_times, default_value_cent, status, created_at, updated_at)"
                + " VALUES (?, '渠道拒收游乐权益', 'amusement', 1, 38800, 'active', now(), now())", "crr_et_" + s);
        jdbc.update("INSERT INTO ticket_type_entitlements (id, ticket_type_id, entitlement_template_id, quantity, total_times, num_people,"
                + " component_price_cent, created_at, updated_at) VALUES (?, ?, ?, 1, 1, 1, 38800, now(), now())", "crr_b_" + s, type, "crr_et_" + s);
        jdbc.update("INSERT INTO amusement_park_wide_faults (id, project_id, status, reason, initiated_by, initiated_role, initiated_at, activated_at)"
                + " VALUES (?, ?, 'active', '供电故障，全园停运', 'crr_head', 'amusement_head', now(), now())", "crr_f_" + s, project);
        jdbc.update("UPDATE terminal_capability_switches SET enabled = TRUE WHERE capability_code = 'integration.ticket_channel.sync'");
        web = new WebLoginFixture(mvc, jdbc);
        syncer = web.staff("crr_a_" + s, "staff", project, null, SYNC);
        assertThat(send(syncer, "/channel-ticket-type-maps", Map.of("channel", "douyin", "external_product_id", "crr-prd-" + s, "ticket_type_id", type))
                .getStatus()).isEqualTo(200);
    }

    /** 甲的同步员与最高权限各推一张 388.00 元的：同步行失败、待退 388.00 元原路；同一单重发不多建；只管乙的 403、不留待退单。改前甲的同步员 403。 */
    @Test
    void rejectedChannelOrderRegistersTheOriginalRouteRefund() throws Exception {
        assertThat(push(syncer, "first")).as("不挂商户的同步员").isEqualTo("200|failed|1");
        assertThat(push(syncer, "first")).as("同一单重发").isEqualTo("200|failed|1");
        assertThat(push(web.master(), "second")).as("最高权限").isEqualTo("200|failed|1");
        assertThat(push(web.staff("crr_b_" + s, "staff", other, null, SYNC), "third")).as("只管别的综合体").isEqualTo("403||0");

        assertThat(jdbc.queryForObject("SELECT source_type || '|' || status || '|' || refund_direction || '|' || refund_channel || '|' || refund_amount_cent"
                + " || '|' || project_id || '|' || requested_by FROM finance_refunds WHERE original_payment_ref = ?", String.class, "first-" + s))
                .isEqualTo("channel_ticket_rejection|requested|original|douyin|38800|" + project + "|crr_a_" + s);
    }

    /** 推一张已付 388.00 元的抖音订单；返回 HTTP 状态|同步行状态|这一单的待退条数。 */
    private String push(RequestPostProcessor who, String order) throws Exception {
        MockHttpServletResponse response = send(who, "/order-syncs", Map.of("business_type", "ticket", "sync_type", "order", "external_business_id", order,
                "status", "received", "amount_cent", 38800, "currency", "CNY", "channel", "douyin", "external_channel_order_id", order + "-" + s,
                "provider_payload", Map.of("external_product_id", "crr-prd-" + s, "quantity", 1)));
        return response.getStatus() + "|" + json.readTree(response.getContentAsString(StandardCharsets.UTF_8)).path("data").path("status").asText()
                + "|" + jdbc.queryForObject("SELECT count(*) FROM finance_refunds WHERE original_payment_ref = ?", Integer.class, order + "-" + s);
    }

    private MockHttpServletResponse send(RequestPostProcessor who, String path, Map<String, Object> body) throws Exception {
        Map<String, Object> actual = new HashMap<>(body);
        actual.put("idempotency_key", "crr-" + (++seq) + "-" + s);
        actual.put("provider_code", "crr_" + s);
        return mvc.perform(post("/api/v1/integration" + path).with(who).contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsString(actual)))
                .andReturn().getResponse();
    }
}
