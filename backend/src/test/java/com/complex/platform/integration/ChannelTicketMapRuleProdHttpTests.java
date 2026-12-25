package com.complex.platform.integration;

// 文件版本：V0.01

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import com.complex.platform.support.WebLoginFixture;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Map;
import org.assertj.core.api.SoftAssertions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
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
 * 第 1196 条（BSM:859「客人付款成功后必须出票，不得出现付款成功而出票失败的情形，系统须从设计上避免此种情况发生」）：登记渠道票种映射时当场核对票种与价格规则，
 * 不等客人付完钱、订单回流才报错。真实网页登录、真实接口、真库。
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
class ChannelTicketMapRuleProdHttpTests {

    @DynamicPropertySource
    static void masterPublicKey(DynamicPropertyRegistry registry) {
        WebLoginFixture.masterPublicKey(registry);
    }

    @Autowired private MockMvc mvc;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private ObjectMapper json;

    private final String s = String.valueOf(System.nanoTime());
    private final String type = "ctm_tt_a_" + s;
    private final String otherType = "ctm_tt_b_" + s;
    private RequestPostProcessor integrator;

    @BeforeEach
    void seed() throws Exception {
        for (String id : new String[] {type, otherType}) {
            jdbc.update("INSERT INTO ticket_types (id, ticket_name, base_calendar_price_mode, weekday_price_cent, weekend_price_cent, holiday_price_cent,"
                    + " status, created_at, updated_at) VALUES (?, '渠道映射门票', 'flat', 8800, 8800, 8800, 'published', now(), now())", id);
        }
        integrator = new WebLoginFixture(mvc, jdbc).staff("ctm_i_" + s, "platform_admin", null, null, "integration.channel_store_map.manage");
    }

    /** 规则是别的票种的、已停售的，当场拒绝、不落库；本票种在售的规则与不指定规则（按门市价）照常保存。改前四种都保存成功。 */
    @Test
    void aRuleThatCannotBeSoldIsNotMapped() throws Exception {
        SoftAssertions soft = new SoftAssertions();
        soft.assertThat(map("others", type, rule("others", otherType, false))).as("别的票种的规则").isEqualTo("400|VALIDATION_FAILED");
        soft.assertThat(map("stopped", type, rule("stopped", type, true))).as("已停售的规则").isEqualTo("409|TICKET_PRICE_RULE_NOT_SELLABLE");
        soft.assertThat(map("own", type, rule("own", type, false))).as("本票种在售的规则").isEqualTo("200|");
        soft.assertThat(map("counter", type, null)).as("不指定规则").isEqualTo("200|");
        soft.assertThat(jdbc.queryForList("SELECT external_product_id FROM integration_channel_ticket_type_map WHERE provider_code = ?", String.class,
                "ctm_" + s)).as("落库的映射").containsExactlyInAnyOrder("own", "counter");
        soft.assertAll();
    }

    /** 票种或规则不存在：说清是哪一样，不再是库里报错。 */
    @ParameterizedTest(name = "{0}")
    @CsvSource({"规则不存在, false, true, 404|PRICE_RULE_NOT_FOUND", "票种不存在, true, false, 404|TICKET_TYPE_NOT_FOUND"})
    void aMissingTicketTypeOrRuleIsNamed(String name, boolean typeMissing, boolean ruleMissing, String expected) throws Exception {
        String missing = "ctm_missing_" + s;
        assertThat(map("missing", typeMissing ? missing : type, ruleMissing ? missing : null)).isEqualTo(expected);
    }

    private String rule(String key, String ticketType, boolean archived) {
        String id = "ctm_r_" + key + "_" + s;
        jdbc.update("INSERT INTO ticket_price_rules (id, ticket_type_id, variant_type, price_mode, weekday_price_cent, weekend_price_cent, holiday_price_cent,"
                + " currency, status, created_at, updated_at, archived_at) VALUES (?, ?, 'channel', 'fixed_price', 6600, 6600, 6600, 'CNY', 'active', now(), now(),"
                + " CASE WHEN ? THEN now() END)", id, ticketType, archived);
        return id;
    }

    /** 登记一条映射；返回 HTTP 状态|错误码。 */
    private String map(String product, String ticketType, String priceRule) throws Exception {
        Map<String, Object> body = new HashMap<>(Map.of("idempotency_key", "ctm-" + product + "-" + s, "provider_code", "ctm_" + s, "channel", "douyin",
                "external_product_id", product, "ticket_type_id", ticketType));
        body.put("price_rule_id", priceRule);
        MockHttpServletResponse response = mvc.perform(post("/api/v1/integration/channel-ticket-type-maps").with(integrator)
                .contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsString(body))).andReturn().getResponse();
        return response.getStatus() + "|" + json.readTree(response.getContentAsString(StandardCharsets.UTF_8)).path("detail_code").asText("");
    }
}
