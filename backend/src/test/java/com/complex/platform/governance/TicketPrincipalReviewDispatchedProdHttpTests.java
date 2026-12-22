package com.complex.platform.governance;

// 文件版本：V0.01

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.complex.platform.access.AccessActor;
import com.complex.platform.governance.review.SupervisorReviewService;
import com.complex.platform.support.WebLoginFixture;
import com.fasterxml.jackson.databind.ObjectMapper;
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
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.request.RequestPostProcessor;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * 第十八批 FG 段第 832 条（规矩 57 把派驻人员排除在动票价之外，复核同样算）：主理人发起的动态票价申请由本店所属娱乐平台公司复核，此刻派驻在这家店的人不算；
 * 票种批量存档的复核人范围不变。prod 档真实网页登录，真库、测试事务回滚。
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
class TicketPrincipalReviewDispatchedProdHttpTests {

    private static final String REVIEWS = "/api/v1/platform/supervisor-review";

    @DynamicPropertySource
    static void masterPublicKey(DynamicPropertyRegistry registry) {
        WebLoginFixture.masterPublicKey(registry);
    }

    @Autowired private MockMvc mockMvc;
    @Autowired private ObjectMapper json;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private PlatformTransactionManager transactions;
    @Autowired private SupervisorReviewService reviews;

    private final String s = String.valueOf(System.nanoTime());
    private final String project = "prj_tpd_" + s;
    private final String ent = "be_tpd_" + s;
    private final String bar = "bar_tpd_a_" + s;
    private final String otherBar = "bar_tpd_b_" + s;
    private final String principal = "usr_tpd_own_" + s;
    private final String stationed = "usr_tpd_in_" + s;     // 派驻在本店
    private final String elsewhere = "usr_tpd_out_" + s;    // 派驻在别的店
    private final String office = "usr_tpd_office_" + s;    // 没有派驻
    private final Map<String, RequestPostProcessor> sessions = new HashMap<>();
    private int seq;

    @BeforeEach
    void seed() throws Exception {
        jdbc.update("INSERT INTO projects (id, venue_type, name, status, created_at, updated_at) VALUES (?, 'complex', ?, 'active', now(), now())",
                project, "票务复核派驻综合体" + s);
        jdbc.update("INSERT INTO business_entities (id, entity_name, entity_role, status, created_at, updated_at) VALUES (?, ?, 'management_company', 'active',"
                + " now(), now())", ent, "票务复核派驻娱乐平台公司" + s);
        jdbc.update("INSERT INTO business_entity_projects (business_entity_id, project_id) VALUES (?, ?)", ent, project);
        jdbc.update("INSERT INTO revenue_stream_attribution (id, project_id, revenue_stream, management_entity_id, beneficiary_kind, status, updated_by,"
                + " updated_at) VALUES (?, ?, 'all_pass_ticket', ?, 'entity', 'active', 'fixture-tpd', now())", "rsa_tpd_" + s, project, ent);
        for (String store : List.of(bar, otherBar)) {
            jdbc.update("INSERT INTO merchants (id, merchant_name, merchant_type, project_id, status, created_at, updated_at) VALUES (?, ?, 'bar', ?, 'active',"
                    + " now(), now())", store, "票务复核派驻酒吧" + (++seq) + s, project);
        }
        WebLoginFixture web = new WebLoginFixture(mockMvc, jdbc);
        sessions.put(principal, web.staff(principal, "staff", project, bar, "ticket.dynamic_pricing.publish", "ticket.product.manage"));
        jdbc.update("INSERT INTO dividend_plans (id, merchant_id, principal_user_id, principal_name, status, payout_pay_slot, effective_from)"
                + " VALUES (?, ?, ?, '主理人', 'active', 1, DATE '2000-01-01')", "divp_tpd_" + s, bar, principal);
        for (String user : List.of(stationed, elsewhere, office)) {
            sessions.put(user, web.staff(user, "staff", project, null, "governance.supervisor_review.view", "governance.supervisor_review.approve"));
            jdbc.update("INSERT INTO staff_profiles (id, project_id, merchant_id, user_id, name, company_id, registration_status, status, employment_status,"
                    + " created_at, updated_at) VALUES (?, ?, NULL, ?, ?, ?, 'approved', 'active', 'employed', now(), now())",
                    "stf_" + user, project, user, "票务复核派驻人员" + (++seq) + s, ent);
            jdbc.update("INSERT INTO staff_level_assignments (user_id, staff_level_id, organization_id, assigned_by, assigned_at)"
                    + " VALUES (?, 'lvl_m2_lower', ?, 'fixture-hr-approved', now())", user, project);
        }
        dispatch(stationed, bar);
        dispatch(elsewhere, otherBar);
    }

    @Test
    void staffStationedAtTheStoreCannotReviewItsDynamicPrice() throws Exception {
        String review = dynamicPriceReview();
        assertThat(pending(stationed)).doesNotContain(review);
        isolated(() -> approve(stationed, review)).andExpect(status().isForbidden());
        assertThat(pending(elsewhere)).contains(review);
        isolated(() -> send(office, post(REVIEWS + "/" + review + "/forward"), Map.of("idempotency_key", key("fwd"), "forwarded_to", stationed)))
                .andExpect(status().isForbidden()).andExpect(jsonPath("$.detail_code").value("TICKET_DOMAIN_APPROVER_REQUIRED"));
        // 派驻期过了就照旧能批
        jdbc.update("UPDATE staff_dispatch_records SET end_date = DATE '2024-12-01' WHERE user_id = ?", stationed);
        approve(stationed, review).andExpect(status().isOk()).andExpect(jsonPath("$.data.review_status").value("approved"));
    }

    @Test
    void staffStationedAtAnotherStoreStillReviewsTheDynamicPrice() throws Exception {
        approve(elsewhere, dynamicPriceReview()).andExpect(status().isOk()).andExpect(jsonPath("$.data.review_status").value("approved"));
    }

    @Test
    void staffStationedAtTheStoreStillReviewsTicketArchiving() throws Exception {
        List<String> ids = List.of(ticket("arc1"), ticket("arc2"));
        String body = send(principal, post("/api/v1/ops/batch-archives"), Map.of("idempotency_key", key("arc"), "kind", "ticket_type", "item_ids", ids,
                "reason", "旧票种下架")).andExpect(status().isOk()).andExpect(jsonPath("$.data.status").value("pending_approval"))
                .andReturn().getResponse().getContentAsString(java.nio.charset.StandardCharsets.UTF_8);
        String review = json.readTree(body).at("/data/review_id").asText();
        assertThat(pending(stationed)).contains(review);
        approve(stationed, review).andExpect(status().isOk()).andExpect(jsonPath("$.data.review_status").value("approved"));
    }

    private String dynamicPriceReview() throws Exception {
        String rule = "tdpr_tpd_" + s;
        jdbc.update("INSERT INTO ticket_dynamic_pricing_rules (id, ticket_type_id, rule_name, priority, effective_from, effective_to, adjustment_type,"
                + " adjustment_rate, status, created_at, updated_at) VALUES (?, ?, ?, 0, DATE '2098-01-01', DATE '2098-01-31', 'percent_delta', 10, 'draft',"
                + " now(), now())", rule, ticket("dyn"), "票务复核派驻规则" + s);
        // 准入闸在独立事务里建单，看不到测试事务的造数：这里按准入闸同样的参数在本事务里建单，审批照走接口
        AccessActor actor = new AccessActor(principal, principal, "staff", project, bar, "active");
        SecurityContextHolder.getContext().setAuthentication(new UsernamePasswordAuthenticationToken(actor, null, List.of()));
        try {
            var review = reviews.blockForAdmission("ticketing_dyn_pricing_over_scope", "ticketing.dynamic_pricing_publish", "ticket_dynamic_pricing_rule",
                    rule, "one_level_up", 2);
            assertThat(review.ticketReviewBarId()).isEqualTo(bar);
            return review.reviewId();
        } finally {
            SecurityContextHolder.clearContext();
        }
    }

    private String ticket(String tag) {
        String id = "tt_tpd_" + tag + "_" + s;
        jdbc.update("INSERT INTO ticket_types (id, ticket_name, base_calendar_price_mode, stock_required, status, bar_id, created_at, updated_at)"
                + " VALUES (?, ?, 'weekday_weekend_holiday', FALSE, 'published', ?, now(), now())", id, "票务复核派驻票种" + (++seq) + s, bar);
        jdbc.update("INSERT INTO entitlement_templates (id, name, entitlement_type, default_total_times, default_value_cent, status, merchant_id,"
                + " created_at, updated_at) VALUES (?, ?, 'admission', 1, 0, 'active', ?, now(), now())", "et_" + id, "票务复核派驻入场" + seq + s, bar);
        jdbc.update("INSERT INTO ticket_type_entitlements (id, ticket_type_id, entitlement_template_id, quantity, total_times, num_people,"
                + " created_at, updated_at) VALUES (?, ?, ?, 1, 1, 1, now(), now())", "tte_" + id, id, "et_" + id);
        return id;
    }

    private void dispatch(String user, String store) {
        jdbc.update("INSERT INTO staff_dispatch_records (id, user_id, company_id, merchant_id, project_id, start_date, status, created_at)"
                + " VALUES (?, ?, ?, ?, ?, DATE '2024-11-01', 'active', now())", "dsp_" + user, user, ent, store, project);
    }

    private List<String> pending(String who) throws Exception {
        return json.readTree(send(who, get(REVIEWS + "/pending"), null).andExpect(status().isOk()).andReturn().getResponse().getContentAsByteArray())
                .at("/data").findValuesAsText("review_id");
    }

    private ResultActions approve(String who, String review) throws Exception {
        return send(who, post(REVIEWS + "/" + review + "/approve"), Map.of("idempotency_key", key("apv"), "decision", "approved", "comment", "已核对"));
    }

    private ResultActions send(String who, MockHttpServletRequestBuilder request, Map<String, Object> body) throws Exception {
        return mockMvc.perform((body == null ? request : request.contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsString(body)))
                .with(sessions.get(who)));
    }

    private String key(String tag) {
        return "tpd-" + tag + "-" + s + "-" + (++seq);
    }

    /** 预期被拒的请求放在保存点里发：被拒即回滚到请求前（同生产整笔回滚），测试事务不被标只回滚。 */
    private ResultActions isolated(Request call) {
        TransactionTemplate nested = new TransactionTemplate(transactions);
        nested.setPropagationBehavior(TransactionDefinition.PROPAGATION_NESTED);
        return nested.execute(tx -> {
            try {
                ResultActions result = call.perform();
                tx.setRollbackOnly();
                return result;
            } catch (Exception failure) {
                throw new IllegalStateException(failure);
            }
        });
    }

    private interface Request {
        ResultActions perform() throws Exception;
    }
}
