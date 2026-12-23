package com.complex.platform.customer;

// 文件版本：V0.01

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import com.complex.platform.support.AppendOnlyTestBypass;
import com.complex.platform.support.WebLoginFixture;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.charset.StandardCharsets;
import java.sql.Timestamp;
import java.time.Instant;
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
 * 第 1059 条 1059-R3（ENUM:75「待追回额度不超过后台配置的豁免线的（业务参数，全平台统一可配，出厂默认 100 积分及以下，须同时配置上下限）」）：没人配过豁免线时按 100 分办，配了按配的。prod 档真实网页登录，随测试事务回滚。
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
class PointsRecoveryWaiverFactoryProdHttpTests {

    private static final String BASE = "/api/v1/finance/points-recoveries/";

    @DynamicPropertySource
    static void masterPublicKey(DynamicPropertyRegistry registry) {
        WebLoginFixture.masterPublicKey(registry);
    }

    @Autowired private MockMvc mvc;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private ObjectMapper json;
    @Autowired private CustomerRepository customers;

    private final String s = Long.toString(System.nanoTime());
    private final String project = "prw_prj_" + s;
    private final String bar = "prw_bar_" + s;
    private int seq;
    private RequestPostProcessor finance;

    @BeforeEach
    void seed() throws Exception {
        // 别的用例留库的豁免线在本事务里停掉，只剩出厂那条（或一条都没有）
        AppendOnlyTestBypass.updateOnTable(jdbc, "ticket_reward_config_versions", "ticket_reward_config_immutable",
                "UPDATE ticket_reward_config_versions SET status = 'rejected' WHERE kind = 'recovery_waiver' AND created_by <> 'system'");
        jdbc.update("INSERT INTO projects(id,venue_type,name,status,created_at,updated_at) VALUES(?,'complex',?,'active',now(),now())", project, "豁免线综合体" + s);
        jdbc.update("INSERT INTO merchants(id,merchant_name,merchant_type,project_id,status,created_at,updated_at) VALUES(?,?,'bar',?,'active',now(),now())",
                bar, "豁免线酒吧" + s, project);
        config("merchant_growth", "bar", "{\"fixedValue\":100}", Instant.parse("2001-01-01T00:00:00Z").plusNanos(Long.parseLong(s)));
        finance = new WebLoginFixture(mvc, jdbc).staff("usr_prw_" + s, "staff", project, null,
                PointsRecoveryWaiverService.VIEW, PointsRecoveryWaiverService.WAIVE);
    }

    @Test
    void factoryLineIsAHundredUntilFinanceSetsOne() throws Exception {
        String small = memberOwing(100);
        JsonNode detail = detail(small);
        assertThat(detail.path("threshold").asLong()).isEqualTo(100);
        assertThat(detail.path("pending_points").asLong()).isEqualTo(100);
        JsonNode waived = ok(waive(small, detail));
        assertThat(waived.path("waived_points").asLong()).isEqualTo(100);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM audit_events WHERE event_name='points.recovery.waived' AND business_id=?",
                Integer.class, waived.path("id").asText())).isEqualTo(1);

        String large = memberOwing(101);
        rejected(waive(large, detail(large)));

        config("recovery_waiver", null, "{\"fixedValue\":50,\"minimumValue\":0,\"maximumValue\":200}", Instant.now().minusSeconds(60));
        String middle = memberOwing(80);
        JsonNode configured = detail(middle);
        assertThat(configured.path("threshold").asLong()).as("财务配的先用").isEqualTo(50);
        rejected(waive(middle, configured));
    }

    private String memberOwing(long points) {
        String member = "c_prw" + (++seq) + "_" + s;
        Instant at = Instant.parse("2025-01-01T00:00:00Z");
        customers.saveCustomer(new CustomerRecord(member, "豁免线会员" + seq + s, "***", "active", null, at, at, at));
        jdbc.update("INSERT INTO customer_points_accounts(id,customer_id,created_at,updated_at) VALUES(?,?,now(),now())", "acc_" + member, member);
        String reward = "mcr_prw" + seq + "_" + s;
        jdbc.update("""
                INSERT INTO merchant_consumption_rewards(id,source_type,source_id,customer_id,merchant_id,project_id,business_format,effective_amount_cent,
                    growth_rule_id,level_multiplier_bp,birthday_multiplier_bp,paid_at,base_points,points,growth,completed_at,status,created_at)
                VALUES(?,'service_order',?,?,?,?,'bar',10000,?,10000,10000,now(),0,0,100,now(),'confirmed',now())
                """, reward, reward, member, bar, project, "trc_merchant_growth_1_" + s);
        jdbc.update("INSERT INTO customer_points_recoveries(merchant_reward_id,customer_id,original_points,remaining_points,status,created_at,updated_at)"
                + " VALUES(?,?,?,?,'pending',now(),now())", reward, member, points, points);
        return member;
    }

    private void config(String kind, String format, String payload, Instant effective) {
        jdbc.update("INSERT INTO ticket_reward_config_versions(id,kind,business_format,version,payload,effective_at,published_at,status,created_by,created_at,approved_at)"
                        + " VALUES(?,?,?,?,?::jsonb,?,?,'approved','test-reviewer',?,?)", "trc_" + kind + "_1_" + s, kind, format, "V" + s.substring(4) + ".01", payload,
                Timestamp.from(effective), Timestamp.from(effective.minusSeconds(60)), Timestamp.from(effective.minusSeconds(120)), Timestamp.from(effective.minusSeconds(60)));
    }

    private JsonNode detail(String member) throws Exception {
        return ok(mvc.perform(get(BASE + member).with(finance)).andReturn().getResponse());
    }

    private MockHttpServletResponse waive(String member, JsonNode detail) throws Exception {
        return mvc.perform(post(BASE + member + "/waive").with(finance).contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsBytes(Map.of(
                "idempotency_key", "prw-" + (++seq) + "-" + s, "config_version_id", detail.path("config_version_id").asText(),
                "expected_pending_points", detail.path("pending_points").asLong(), "reason", "小额核实豁免")))).andReturn().getResponse();
    }

    private JsonNode ok(MockHttpServletResponse response) throws Exception {
        String text = response.getContentAsString(StandardCharsets.UTF_8);
        assertThat(response.getStatus()).as(text).isEqualTo(200);
        return json.readTree(text).path("data");
    }

    private void rejected(MockHttpServletResponse response) throws Exception {
        String text = response.getContentAsString(StandardCharsets.UTF_8);
        assertThat(response.getStatus()).as(text).isEqualTo(409);
        assertThat(json.readTree(text).path("detail_code").asText()).isEqualTo("POINTS_RECOVERY_ABOVE_WAIVER_LIMIT");
    }
}
