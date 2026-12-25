package com.complex.platform.ticketing;

// 文件版本：V0.01

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import com.complex.platform.support.AdmissionReviewFixture;
import com.complex.platform.support.WebLoginFixture;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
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
import org.springframework.test.context.transaction.AfterTransaction;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.RequestPostProcessor;
import org.springframework.transaction.annotation.Transactional;

/**
 * 第 1339 条 1339-R1：检票屏幕只显示核销号，冲正填核销号要能办——先按内部编号找、再按核销号找，且在送主管复核之前就找；
 * 查无此号立即 404、别的综合体的 403（PGM:528 红线④「看不到别的商户和别的项目的数据」；PGM:659「所有业务数据默认按项目隔离」），都不留复核单。
 *
 * <p>prod 档：真实网页登录、真实 HTTP、蛇形键。夹具随测试事务回滚；经独立事务提交的申请人与主管账号在事务后清掉。</p>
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
class VerificationReverseByNumberProdHttpTests {

    private static final String REVERSE = "ticket.verify.reverse";

    @DynamicPropertySource
    static void masterPublicKey(DynamicPropertyRegistry registry) {
        WebLoginFixture.masterPublicKey(registry);
    }

    @Autowired private MockMvc mockMvc;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private ObjectMapper json;

    private final String s = String.valueOf(System.nanoTime());
    private final String gate = id("gate");
    private final String chief = id("chief");
    private AdmissionReviewFixture admission;
    private WebLoginFixture web;
    private int seq;

    @AfterTransaction
    void cleanAccounts() {
        admission.clean();
    }

    /** 甲、乙两个综合体各一家店；票都是甲店卖的、在甲综合体核销。 */
    @BeforeEach
    void seed() {
        admission = new AdmissionReviewFixture(jdbc);
        web = new WebLoginFixture(mockMvc, jdbc);
        for (String tag : new String[] {"a", "b"}) {
            jdbc.update("INSERT INTO projects (id, venue_type, name, status, created_at, updated_at) VALUES (?, 'complex', ?, 'active', now(), now())",
                    id("prj_" + tag), "核销冲正综合体" + tag + s);
            jdbc.update("INSERT INTO merchants (id, merchant_name, merchant_type, project_id, status, created_at, updated_at)"
                    + " VALUES (?, ?, 'bar', ?, 'active', now(), now())", id("mer_" + tag), "核销冲正酒吧" + tag + s, id("prj_" + tag));
        }
        jdbc.update("INSERT INTO terminal_devices (id, device_id, device_code, terminal_type, binding_scope, status, created_at, updated_at)"
                + " VALUES (?, ?, ?, 'staff_work_phone', 'venue', 'bound', now(), now())", id("dev"), id("dev"), id("dev"));
        jdbc.update("INSERT INTO ticket_types (id, ticket_name, base_calendar_price_mode, status, created_at, updated_at)"
                + " VALUES (?, ?, 'flat', 'published', now(), now())", id("tt"), "核销冲正测试票" + s);
        jdbc.update("INSERT INTO entitlement_templates (id, name, entitlement_type, default_total_times, default_value_cent, status, created_at, updated_at)"
                + " VALUES (?, ?, 'bar_entry', 1, 0, 'active', now(), now())", id("et"), "核销冲正入场" + s);
        jdbc.update("INSERT INTO ticket_orders (id, order_no, ticket_type_id, quantity, sales_channel, amount_cent, pay_status, issue_status, status,"
                + " created_at, updated_at, merchant_id, project_id) VALUES (?, ?, ?, 1, 'web', 5000, 'paid', 'issued', 'created', now(), now(), ?, ?)",
                id("ord"), "N" + s, id("tt"), id("mer_a"), id("prj_a"));
    }

    /** 填屏幕上的核销号、填内部编号都能冲正；同一笔再冲（换另一种编号）被拒，只退一次次数、只有一条冲正记录。 */
    @Test
    void theNumberOnTheScreenAndTheInternalIdBothReverseOnce() throws Exception {
        contract("a", "ticketing");
        RequestPostProcessor staff = admission.webApplicant(web, gate, chief, id("prj_a"), id("mer_a"), REVERSE);
        String byNumber = verified();
        String byId = verified();

        assertThat(ok(reverse(staff, number(byNumber))).path("status").asText()).isEqualTo("reversed");
        assertThat(ok(reverse(staff, byId)).path("status").asText()).isEqualTo("reversed");

        // 业务拒绝会把测试的共用事务标成只能回滚，后面的准入判断随之按求值失败拦下，所以只再冲一次
        rejected(reverse(staff, number(byId)), 409, "VERIFICATION_NOT_REVERSIBLE");
        for (String verification : new String[] {byNumber, byId}) {
            assertThat(status(verification)).isEqualTo("reversed");
            assertThat(jdbc.queryForObject("SELECT count(*) FROM ticket_verifications WHERE reverses_verification_id = ?", Integer.class, verification))
                    .as("冲正记录").isOne();
            assertThat(jdbc.queryForObject("SELECT used_times FROM issued_entitlements WHERE id = (SELECT entitlement_id FROM ticket_verifications"
                    + " WHERE id = ?)", Integer.class, verification)).as("已用次数").isZero();
        }
    }

    /** 店里合同不含票务、冲正要主管复核的人，填错号当场就知道查无此号：不送审，留一条失败痕迹。 */
    @Test
    void anUnknownNumberIsToldAtOnceInsteadOfGoingToReview() throws Exception {
        contract("a", "bar");
        RequestPostProcessor staff = admission.webApplicant(web, gate, chief, id("prj_a"), id("mer_a"), REVERSE);
        verified();

        rejected(reverse(staff, "V404" + s), 404, "VERIFICATION_NOT_FOUND");

        assertThat(reviews(gate)).isZero();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM audit_events WHERE event_name = 'ticket.verification_reverse_failed' AND event_result = 'failure'"
                + " AND business_id = ?", Integer.class, "V404" + s)).as("失败留痕").isOne();
    }

    /** 同一个人填对了核销号：复核单记的是那笔核销，主管批准后再填同一个核销号就冲正成功。 */
    @Test
    void aReviewedNumberGoesThroughOnceTheSupervisorApproves() throws Exception {
        contract("a", "bar");
        RequestPostProcessor staff = admission.webApplicant(web, gate, chief, id("prj_a"), id("mer_a"), REVERSE);
        String verification = verified();

        rejected(reverse(staff, number(verification)), 409, "ADMISSION_BLOCKED");
        Map<String, Object> review = jdbc.queryForMap("SELECT review_id, object_id FROM supervisor_review_decisions WHERE initiated_by = ?", gate);
        assertThat(review).as("复核单记的核销").containsEntry("object_id", verification);
        ok(send(web.staff(chief, "staff", id("prj_a"), id("mer_a")), "/api/v1/platform/supervisor-review/" + review.get("review_id") + "/approve",
                Map.of("idempotency_key", key(), "decision", "approved", "comment", "已核对现场")));

        assertThat(ok(reverse(staff, number(verification))).path("status").asText()).isEqualTo("reversed");
        assertThat(status(verification)).isEqualTo("reversed");
        assertThat(reviews(gate)).isOne();
    }

    /** 乙综合体的人（店里的、不挂商户的）填甲综合体的核销号：403，不送审，原核销不动。 */
    @Test
    void aNumberFromAnotherComplexIsRefusedWithoutReview() throws Exception {
        contract("b", "bar");
        String verification = verified();
        RequestPostProcessor shop = admission.webApplicant(web, gate, chief, id("prj_b"), id("mer_b"), REVERSE);
        RequestPostProcessor project = web.staff(id("duty"), "staff", id("prj_b"), null, REVERSE);

        rejected(reverse(shop, number(verification)), 403, "CROSS_MERCHANT_FORBIDDEN");
        rejected(reverse(project, number(verification)), 403, "FORBIDDEN");

        assertThat(reviews(gate)).isZero();
        assertThat(status(verification)).isEqualTo("success");
    }

    // ── 夹具 ───────────────────────────────────────────────────────────────────

    private void contract(String tag, String scope) {
        jdbc.update("INSERT INTO contracts (id, merchant_id, contract_subject_id, settlement_subject_id, effective_date, expiry_date, lifecycle_status,"
                + " allowed_business_scope, created_at, updated_at) VALUES (?, ?, ?, ?, current_date - 1, current_date + 365, 'effective',"
                + " jsonb_build_array(?::text), now(), now())", id("ctr_" + tag), id("mer_" + tag), id("mer_" + tag), id("mer_" + tag), scope);
    }

    /** 一张用掉唯一一次的入场权益与它的成功核销记录；返回内部编号。 */
    private String verified() {
        String entitlement = id("ent" + (++seq));
        jdbc.update("INSERT INTO issued_entitlements (id, ticket_type_id, order_id, entitlement_template_id, entitlement_code, entitlement_type,"
                + " total_times, used_times, status, valid_from, valid_to, created_at, updated_at, merchant_id)"
                + " VALUES (?, ?, ?, ?, ?, 'bar_entry', 1, 1, 'active', now() - interval '1 day', now() + interval '1 day', now(), now(), ?)",
                entitlement, id("tt"), id("ord"), id("et"), "VRN" + seq + s, id("mer_a"));
        String verification = id("ver" + seq);
        jdbc.update("INSERT INTO ticket_verifications (id, verification_no, entitlement_id, entitlement_code, credential_type, credential_payload,"
                + " device_id, point_id, status, source_type, created_at, merchant_id, verified_people)"
                + " VALUES (?, ?, ?, ?, 'qr', 'payload', ?, 'gate_1', 'success', 'android_terminal_online', now(), ?, 1)",
                verification, "V" + seq + s, entitlement, "VRN" + seq + s, id("dev"), id("mer_a"));
        return verification;
    }

    private String number(String verification) {
        return jdbc.queryForObject("SELECT verification_no FROM ticket_verifications WHERE id = ?", String.class, verification);
    }

    private String status(String verification) {
        return jdbc.queryForObject("SELECT status FROM ticket_verifications WHERE id = ?", String.class, verification);
    }

    private int reviews(String initiator) {
        return jdbc.queryForObject("SELECT count(*) FROM supervisor_review_decisions WHERE initiated_by = ?", Integer.class, initiator);
    }

    private MockHttpServletResponse reverse(RequestPostProcessor who, String idOrNumber) throws Exception {
        return send(who, "/api/v1/ticketing/verifications/" + idOrNumber + "/reverse", Map.of("idempotency_key", key(), "reason", "扫错客人"));
    }

    private MockHttpServletResponse send(RequestPostProcessor who, String path, Map<String, Object> body) throws Exception {
        return mockMvc.perform(post(path).with(who).contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsBytes(body))).andReturn().getResponse();
    }

    private JsonNode ok(MockHttpServletResponse response) throws Exception {
        JsonNode body = json.readTree(response.getContentAsByteArray());
        assertThat(response.getStatus()).as(body.toString()).isEqualTo(200);
        return body.path("data");
    }

    private void rejected(MockHttpServletResponse response, int status, String code) throws Exception {
        JsonNode body = json.readTree(response.getContentAsByteArray());
        assertThat(body.path("detail_code").asText()).as(body.toString()).isEqualTo(code);
        assertThat(response.getStatus()).isEqualTo(status);
    }

    private String key() {
        return "vrn-" + (++seq) + "-" + s;
    }

    private String id(String kind) {
        return "vrn_" + kind + "_" + s;
    }
}
