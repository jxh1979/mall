package com.complex.platform.governance;

// 文件版本：V0.01

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.complex.platform.support.WebLoginFixture;
import com.complex.platform.dividend.DividendRecords;
import com.complex.platform.dividend.DividendRepository;
import com.complex.platform.governance.review.SupervisorReviewRepository;
import java.time.Instant;
import java.time.LocalDate;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.charset.StandardCharsets;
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
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.request.RequestPostProcessor;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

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
class MerchantOwnerProdHttpTests {

    @DynamicPropertySource
    static void masterPublicKey(DynamicPropertyRegistry registry) {
        WebLoginFixture.masterPublicKey(registry);
    }

    @Autowired private MockMvc mockMvc;
    @Autowired private ObjectMapper json;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private PlatformTransactionManager transactions;

    @Autowired private SupervisorReviewRepository reviews;
    @Autowired private DividendRepository dividends;
    private final String s = String.valueOf(System.nanoTime());
    private final String project = "prj_owner_" + s;
    private final String store = "m_owner_" + s;
    private final String other = "m_else_" + s;
    private final String clerk = "usr_clerk_" + s;
    private final String head = "usr_head_" + s;
    private final String outsider = "usr_else_" + s;
    private final String vendor = "usr_vendor_" + s;
    private WebLoginFixture web;
    private RequestPostProcessor ops;
    private int seq;

    @BeforeEach
    void setup() throws Exception {
        jdbc.update("INSERT INTO projects(id,venue_type,name,status,created_at,updated_at) VALUES(?,'complex',?,'active',now(),now())",
                project, "层级测试项目" + s);
        for (String merchant : List.of(store, other)) {
            jdbc.update("INSERT INTO merchants(id,merchant_name,merchant_type,owner_person,project_id,status,created_at,updated_at)"
                    + " VALUES(?,?,'catering','同名负责人',?,'active',now(),now())", merchant, "层级测试商户" + s + (merchant.equals(store) ? "1" : "2"), project);
        }
        web = new WebLoginFixture(mockMvc, jdbc);
        ops = web.staff("usr_org_" + s, "staff", project, null, "merchant.profile.manage", "access.role.assign", "access.user.view");
        web.staff(clerk, "staff", project, store, "access.user.view");
        web.staff(head, "staff", project, store, "access.user.view");
        web.staff(outsider, "staff", project, other, "access.user.view");
        web.staff(vendor, "outsourced_vendor", project, null, "access.user.view");
    }

    @Test
    void ownerIsAnAccountInThisStoreAndFormerOwnerReturnsToEmployeeRules() throws Exception {
        superior(clerk, head).andExpect(status().isOk());
        error(isolated(() -> superior(clerk, " ")), 400, "DIRECT_SUPERIOR_REQUIRED");
        assertThat(reviews.findDirectSuperior(clerk)).contains(head);
        error(isolated(() -> owner(ops, outsider)), 400, "MERCHANT_OWNER_INVALID");
        owner(ops, clerk).andExpect(status().isOk()).andExpect(jsonPath("$.data.owner_user_id").value(clerk));
        assertThat(reviews.findDirectSuperior(clerk)).isEmpty();
        error(isolated(() -> superior(clerk, head)), 400, "DIRECT_SUPERIOR_NOT_ALLOWED");
        error(isolated(() -> superior(head, "")), 400, "DIRECT_SUPERIOR_REQUIRED");
        mockMvc.perform(get("/api/v1/access/users").with(ops)).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.items[?(@.id == '" + clerk + "')].merchant_owner_source").value(org.hamcrest.Matchers.contains("profile")));
        owner(ops, head).andExpect(status().isOk());
        error(isolated(() -> superior(clerk, "")), 400, "DIRECT_SUPERIOR_REQUIRED");
        superior(clerk, head).andExpect(status().isOk());
        assertThat(reviews.findDirectSuperior(clerk)).contains(head);
        assertThat(jdbc.queryForObject("SELECT owner_person FROM merchants WHERE id=?", String.class, store)).isEqualTo("同名负责人");
    }

    @Test
    void storedReportingLineCannotTurnIntoACycleWhenTheOwnerChanges() throws Exception {
        superior(clerk, head).andExpect(status().isOk());
        owner(ops, clerk).andExpect(status().isOk());
        error(isolated(() -> superior(head, clerk)), 409, "ORG_HIERARCHY_CYCLE");
        owner(ops, head).andExpect(status().isOk());
        assertThat(reviews.findDirectSuperior(clerk)).contains(head);
    }

    @Test
    void cannotAssignUnavailableUserOrBypassRoleAssignment() throws Exception {
        var limited = web.staff("usr_norole_" + s, "staff", project, null, "merchant.profile.manage");
        isolated(() -> owner(limited, clerk)).andExpect(status().isForbidden());
        jdbc.update("UPDATE access_users SET status='disabled' WHERE id=?", clerk);
        error(isolated(() -> owner(ops, clerk)), 400, "MERCHANT_OWNER_INVALID");
        assertThat(jdbc.queryForObject("SELECT owner_user_id FROM merchants WHERE id=?", String.class, store)).isNull();
    }

    @Test
    void dealerPortalKeepsItsRecordedLineButDoesNotUseAnEmployeeSuperior() throws Exception {
        String dealer = "usr_dlr_" + s;
        jdbc.update("INSERT INTO access_users(id,username,account_type,organization_id,status,created_at) "
                + "VALUES(?,?,'dealer',?,'active',now())", dealer, dealer, project);
        jdbc.update("INSERT INTO org_hierarchy(user_id,superior_id) VALUES(?,?)", dealer, head);

        assertThat(reviews.findDirectSuperior(dealer)).isEmpty();
        mockMvc.perform(get("/api/v1/access/org-hierarchy").with(ops)).andExpect(status().isOk())
                .andExpect(jsonPath("$.data[?(@.user_id == '" + dealer + "')]").isNotEmpty())
                .andExpect(jsonPath("$.data[?(@.user_id == '" + dealer + "' && @.superior_id == '" + head + "')]").isEmpty());
        error(isolated(() -> superior(dealer, clerk)), 400, "DIRECT_SUPERIOR_NOT_ALLOWED");
        assertThat(reviews.findAssignedSuperior(dealer)).contains(head);
        superior(dealer, "").andExpect(status().isOk());
        assertThat(reviews.findDirectSuperior(dealer)).isEmpty();
        error(isolated(() -> superior(clerk, "")), 400, "DIRECT_SUPERIOR_REQUIRED");
    }

    @Test
    void vendorAndMasterDoNotTakeASuperior() throws Exception {
        error(isolated(() -> superior(vendor, head)), 400, "DIRECT_SUPERIOR_NOT_ALLOWED");
        var master = web.master();
        error(isolated(() -> send(master, put("/api/v1/access/org-hierarchy/usr_master_authority"),
                Map.of("idempotency_key", key("master"), "superior_id", head))), 400, "DIRECT_SUPERIOR_NOT_ALLOWED");
    }

    @Test
    void activeBarPlanOverridesProfileButFuturePlanDoesNot() throws Exception {
        jdbc.update("UPDATE merchants SET merchant_type='bar' WHERE id=?", store);
        owner(ops, clerk).andExpect(status().isOk());
        Instant now = Instant.now();
        String plan = "plan_" + s;
        dividends.insertPlan(new DividendRecords.DividendPlanRecord(plan, store, head, "本店主理人",
                8000, "monthly", List.of("bar", "ticket"), true, List.of("labor"), LocalDate.of(2099, 1, 1),
                "active", null, head, now, now, false, false, false, 0, 0L));
        error(isolated(() -> superior(clerk, head)), 400, "DIRECT_SUPERIOR_NOT_ALLOWED");
        jdbc.update("UPDATE dividend_plans SET effective_from='2000-01-01' WHERE id=?", plan);
        error(isolated(() -> owner(ops, clerk)), 409, "MERCHANT_OWNER_FROM_PLAN");
        error(isolated(() -> superior(head, clerk)), 400, "DIRECT_SUPERIOR_NOT_ALLOWED");
        superior(clerk, head).andExpect(status().isOk());
        assertThat(jdbc.queryForObject("SELECT owner_user_id FROM merchants WHERE id=?", String.class, store)).isEqualTo(clerk);
    }

    @Test
    void principalWithNoMerchantAccountStillUsesTheBarBusinessDay() throws Exception {
        jdbc.update("UPDATE merchants SET merchant_type='bar' WHERE id=?", store);
        String principal = "usr_external_principal_" + s;
        web.staff(principal, "staff", project, null, "access.user.view");
        superior(principal, head).andExpect(status().isOk());
        Instant now = Instant.now();
        dividends.insertPlan(new DividendRecords.DividendPlanRecord("plan_" + s, store, principal, "平台主理人",
                8000, "monthly", List.of("bar", "ticket"), true, List.of("labor"), LocalDate.of(2000, 1, 1),
                "active", null, head, now, now, false, false, false, 0, 0L));
        assertThat(reviews.findDirectSuperior(principal)).isEmpty();
        error(isolated(() -> superior(principal, clerk)), 400, "DIRECT_SUPERIOR_NOT_ALLOWED");
        error(isolated(() -> owner(ops, clerk)), 409, "MERCHANT_OWNER_FROM_PLAN");
    }

    private ResultActions owner(RequestPostProcessor who, String user) throws Exception {
        return send(who, put("/api/v1/platform/merchants/" + store + "/owner"),
                Map.of("idempotency_key", key("owner"), "owner_user_id", user));
    }

    private ResultActions superior(String user, String boss) throws Exception {
        return send(ops, put("/api/v1/access/org-hierarchy/" + user),
                Map.of("idempotency_key", key("superior"), "superior_id", boss));
    }

    private ResultActions send(RequestPostProcessor who, MockHttpServletRequestBuilder request, Map<String, Object> body) throws Exception {
        return mockMvc.perform(request.with(who).contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsString(body)));
    }

    private String key(String tag) {
        return "own-" + tag + "-" + s + "-" + (++seq);
    }

    private static void error(ResultActions result, int status, String code) throws Exception {
        result.andExpect(status().is(status)).andExpect(jsonPath("$.detail_code").value(code));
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
