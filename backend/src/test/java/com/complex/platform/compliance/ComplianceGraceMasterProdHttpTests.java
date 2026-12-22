package com.complex.platform.compliance;

// 文件版本：V0.01

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.complex.platform.common.LocalZone;
import com.complex.platform.evidence.AuditLabels;
import com.complex.platform.gate.JdbcAdmissionFactRepository;
import com.complex.platform.support.WebLoginFixture;
import java.time.LocalDate;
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
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.RequestPostProcessor;
import org.springframework.transaction.annotation.Transactional;

/**
 * 第十八批 EM 段 676-R1（操作员 2026-12-01「它是可以做所有操作的……他不需要任何人批准，可以直接操作。」；BSM:576）：最高权限本人给任一商户已到期的证照宽限期，
 * 提交即生效、不进审批；PGM:531 的宽限规则（到期后、时长按类型配、不得再次延长、超期阻断）照旧。其他不挂商户的账号维持 403。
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
class ComplianceGraceMasterProdHttpTests {

    @DynamicPropertySource
    static void masterPublicKey(DynamicPropertyRegistry registry) {
        WebLoginFixture.masterPublicKey(registry);
    }

    private static final String BASE = "/api/v1/compliance";

    @Autowired private MockMvc mvc;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private JdbcAdmissionFactRepository facts;

    private final String s = String.valueOf(System.nanoTime());
    private final String project = "b163_prj_" + s;
    private final String merchant = "b163_mer_" + s;
    private final LocalDate today = LocalDate.now(LocalZone.ID);
    private WebLoginFixture login;
    private RequestPostProcessor master;
    private int seq;

    @BeforeEach
    void seed() throws Exception {
        jdbc.update("INSERT INTO projects(id,venue_type,name,status,created_at,updated_at) VALUES(?,'complex',?,'active',now(),now())",
                project, "宽限回归项目" + s);
        jdbc.update("INSERT INTO merchants(id,merchant_name,merchant_type,project_id,status,created_at,updated_at)"
                + " VALUES(?,?,'bar',?,'active',now(),now())", merchant, "宽限回归门店" + s, project);
        login = new WebLoginFixture(mvc, jdbc);
        master = login.master();
        mvc.perform(put(BASE + "/item-type-configs/business_license").with(master).contentType(MediaType.APPLICATION_JSON)
                .content("{\"idempotency_key\":\"" + key() + "\",\"grace_days\":15,\"grace_min_days\":1,\"grace_max_days\":60}"))
                .andExpect(status().isOk());
    }

    /** 直接给：当场批准、不生成审批单、不再阻断；同一提交编号重放只生效一次，再给一次 409。被驳回过的也能直接给。 */
    @Test
    void masterGrantsGraceWithoutReview() throws Exception {
        String id = item("business_license", today.minusDays(1), null);
        assertThat(facts.isQualificationAbnormalForMerchant(merchant)).isTrue();
        String key = key();
        for (int i = 0; i < 2; i++) {
            grant(master, id, key).andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.grace_status").value("approved"))
                    .andExpect(jsonPath("$.data.grace_until").value(today.plusDays(14).toString()));
        }
        assertThat(reviews(id)).as("不进审批").isZero();
        assertThat(facts.isQualificationAbnormalForMerchant(merchant)).as("宽限内放行").isFalse();
        assertThat(jdbc.queryForList("SELECT metadata->>'master_self_initiated' || '/' || (metadata->>'grace_status') || '/' || (metadata->>'reason')"
                + " FROM audit_events WHERE event_name = 'compliance.grace.submitted' AND business_id = ?", String.class, id))
                .containsExactly("true/approved/新证在办，等待发证");
        // 操作日志只显示事件中文名、不显示留痕明细：最高权限直接给的不能写成「商户申请」
        assertThat(new AuditLabels().list("event_names").stream().filter(label -> label.code().startsWith("compliance.grace.submit"))
                .map(AuditLabels.AuditLabel::name)).containsExactly("提交证照宽限期失败", "提交证照宽限期（商户申请或最高权限直接给）");
        conflict(grant(master, id, key()), "GRACE_ALREADY_USED");

        String rejected = item("business_license", today.minusDays(1), "rejected");
        grant(master, rejected, key()).andExpect(status().isOk()).andExpect(jsonPath("$.data.grace_status").value("approved"));
        assertThat(jdbc.queryForObject("SELECT grace_review_id FROM compliance_expiry_items WHERE id = ?", String.class, rejected)).isNull();
    }

    /** 宽限规则本身对最高权限照旧：未到期、未配置、过窗口、商户已申请待审都 409；平台管理员、不挂商户的员工仍 403。 */
    @Test
    void graceRulesStillBindMasterAndOthersStayOut() throws Exception {
        conflict(grant(master, item("business_license", today, null), key()), "GRACE_NOT_EXPIRED");
        conflict(grant(master, item("custom", today.minusDays(1), null), key()), "GRACE_PERIOD_NOT_CONFIGURED");
        conflict(grant(master, item("business_license", today.minusDays(16), null), key()), "GRACE_WINDOW_PASSED");

        String pending = item("business_license", today.minusDays(1), null);
        grant(login.staff("b163_m_" + s, "staff", project, merchant, "compliance.grace_period.request"), pending, key())
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.grace_status").value("pending_review"));
        assertThat(reviews(pending)).isEqualTo(1);
        conflict(grant(master, pending, key()), "GRACE_REQUEST_PENDING");

        for (String type : new String[] {"platform_admin", "staff"}) {
            grant(login.staff("b163_" + type + "_" + s, type, project, null, "compliance.grace_period.request"),
                    item("business_license", today.minusDays(1), null), key())
                    .andExpect(status().isForbidden()).andExpect(jsonPath("$.detail_code").value("MERCHANT_SCOPE_REQUIRED"));
        }
    }

    private ResultActions grant(RequestPostProcessor who, String id, String key) throws Exception {
        return mvc.perform(post(BASE + "/expiry-items/" + id + "/grace-requests").with(who).contentType(MediaType.APPLICATION_JSON)
                .content("{\"idempotency_key\":\"" + key + "\",\"reason\":\"新证在办，等待发证\"}"));
    }

    private static void conflict(ResultActions result, String code) throws Exception {
        result.andExpect(status().isConflict()).andExpect(jsonPath("$.detail_code").value(code));
    }

    private int reviews(String id) {
        return jdbc.queryForObject("SELECT count(*) FROM supervisor_review_decisions WHERE object_type = 'compliance_expiry_item'"
                + " AND object_id = ?", Integer.class, id);
    }

    private String key() {
        return "b163-grace-" + s + "-" + ++seq;
    }

    private String item(String type, LocalDate validTo, String graceStatus) {
        String id = "cei_b163_" + s + "_" + ++seq;
        jdbc.update("""
                INSERT INTO compliance_expiry_items (id, subject_type, subject_id, merchant_id, item_type, item_name, document_no, valid_to,
                    reminder_days, expiry_action, status, owner_user_id, source_type, human_confirmed, evidence_attachment_ids, created_at, updated_at,
                    grace_status, grace_review_id)
                VALUES (?, 'merchant', ?, ?, ?, '回归证照', 'LIC-1', ?, '[]'::jsonb, 'block_operation', 'active', 'owner', 'manual', TRUE, '[]'::jsonb,
                    now(), now(), ?, CASE WHEN ?::varchar IS NULL THEN NULL ELSE 'srd_old' END)
                """, id, merchant, merchant, type, validTo, graceStatus, graceStatus);
        return id;
    }
}
