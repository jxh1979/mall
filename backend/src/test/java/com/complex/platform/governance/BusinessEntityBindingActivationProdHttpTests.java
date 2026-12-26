package com.complex.platform.governance;

// 文件版本：V0.02

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.complex.platform.support.WebLoginFixture;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.util.LinkedHashMap;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.core.env.Environment;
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

/**
 * 第 770 条 770-R1（规矩 1；PGM:498「所有调整一律只对生效时间之后的业务有效」）：合同生效日在以后的，签约时建好的四类主体绑定待生效，到生效日当天由定时作业
 * 自动启用并写入商户档案，不用人去点。prod 档网页登录、真实接口；生效日取固定的远期日期，作业的「今天」由用例传入。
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
class BusinessEntityBindingActivationProdHttpTests {

    private static final LocalDate EFFECTIVE = LocalDate.of(2099, 3, 2);

    @DynamicPropertySource
    static void masterPublicKey(DynamicPropertyRegistry registry) {
        WebLoginFixture.masterPublicKey(registry);
    }

    @Autowired private MockMvc mockMvc;
    @Autowired private ObjectMapper json;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private PlatformTransactionManager transactions;
    @Autowired private BusinessEntityBindingActivationJob job;
    @Autowired private Environment environment;

    private final String s = String.valueOf(System.nanoTime());
    private final String project = "prj_bea_" + s;
    private final String city = "be_bea_c_" + s;
    private WebLoginFixture web;
    private RequestPostProcessor ops;
    private int seq;

    @BeforeEach
    void seed() throws Exception {
        jdbc.update("INSERT INTO projects (id, venue_type, name, status, created_at, updated_at) VALUES (?, 'complex', ?, 'active', now(), now())",
                project, "到日生效综合体" + s);
        jdbc.update("INSERT INTO business_entities (id, entity_name, entity_role, status, created_at, updated_at) VALUES (?, ?, 'project_company', 'active', now(), now())",
                city, "到日生效城市项目公司" + s);
        jdbc.update("INSERT INTO business_entity_projects (business_entity_id, project_id) VALUES (?, ?)", city, project);
        web = new WebLoginFixture(mockMvc, jdbc);
        ops = web.staff("usr_bea_ops_" + s, "staff", project, null, "entity.binding.manage", "entity.binding.view",
                "merchant.profile.manage", "merchant.profile.view", "leasing.convert");
    }

    /** 招商签约带以后的合同生效日：到日前待生效、代交注册 409；到日作业一跑即启用、写入档案，代交注册 200；同一天再跑不重复留痕。 */
    @Test
    void signedContractBindingTakesEffectOnItsDay() throws Exception {
        String company = company("签约");
        String space = "sp_bea_" + s;
        jdbc.update("INSERT INTO spaces (id, project_id, space_name, space_type, floor_no, area_square_meter, status, created_at, updated_at)"
                + " VALUES (?, ?, '到日生效铺位', 'shop', '1F', 88.0, 'active', now(), now())", space, project);
        jdbc.update("INSERT INTO leasing_leads (id, contact_name, source, intended_business_type, intended_space_id, owner_user_id,"
                + " status, project_id, created_at, updated_at) VALUES (?, '到日生效联系人', 'referral', 'retail', ?, 'usr_sales', 'negotiating', ?, now(), now())",
                "lead_bea_" + s, space, project);
        jdbc.update("INSERT INTO leasing_intents (id, lead_id, stage, intended_space_id, project_id, created_at, updated_at)"
                + " VALUES (?, ?, 'pending_signing', ?, ?, now(), now())", "intent_bea_" + s, "lead_bea_" + s, space, project);
        String merchant = data(send(ops, post("/api/v1/leasing/intents/intent_bea_" + s + "/sign"), Map.of("idempotency_key", key("sign"),
                "contract_subject_id", company, "cooperation_form", "lease", "effective_date", EFFECTIVE.toString(),
                "expiry_date", "2100-03-01")).andExpect(status().isOk())).path("merchant_id").asText();
        RequestPostProcessor shop = web.staff("usr_bea_shop_" + s, "staff", project, merchant, "staff.profile.submit");

        job.activateDue(EFFECTIVE.minusDays(1));
        assertThat(bindingStatus(merchant)).as("到日前待生效").isEqualTo("inactive");
        isolated(() -> register(shop, merchant)).andExpect(status().isConflict())
                .andExpect(jsonPath("$.detail_code").value("REGISTRATION_COMPANY_UNRESOLVED"))
                .andExpect(jsonPath("$.message").value("该商户尚未维护有效的经营主体公司归属，请到『组织与商户档案』，在该商户的『操作』里建主体绑定"));

        job.activateDue(EFFECTIVE);
        assertThat(bindingStatus(merchant)).as("到生效日自动启用").isEqualTo("active");
        assertThat(subjects(merchant)).isEqualTo(company + "|" + company + "|" + company);
        register(shop, merchant).andExpect(status().isOk());

        job.activateDue(EFFECTIVE);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM audit_events a JOIN business_entity_bindings b ON a.business_id = b.id::text"
                + " WHERE b.merchant_id = ? AND a.event_name = 'entity_binding.changed' AND a.metadata::text LIKE '%scheduled%'", Integer.class, merchant))
                .as("只留一条到日生效的痕").isEqualTo(1);
    }

    /** 三个主体里有一家不在用的不启用、保持原样，别的商户照常启用；公司恢复正常后下一轮补上。 */
    @Test
    void bindingWithCompanyNotInUseWaitsWithoutBlockingOthers() throws Exception {
        String stopped = company("停用");
        String fine = company("正常");
        String waiting = futureBinding("等待店", fine, fine, stopped);
        String other = futureBinding("照常店", fine, fine, fine);
        jdbc.update("UPDATE business_entities SET status = 'suspended' WHERE id = ?", stopped);

        job.activateDue(EFFECTIVE);
        assertThat(bindingStatus(other)).as("别的商户照常启用").isEqualTo("active");
        assertThat(bindingStatus(waiting)).as("结算主体不在用的不启用").isEqualTo("inactive");
        assertThat(jdbc.queryForObject("SELECT settlement_entity_id FROM merchants WHERE id = ?", String.class, waiting)).isNull();

        jdbc.update("UPDATE business_entities SET status = 'active' WHERE id = ?", stopped);
        job.activateDue(EFFECTIVE.plusDays(1));
        assertThat(bindingStatus(waiting)).isEqualTo("active");
    }

    @Test
    void scheduledActivationIsOnInProd() {
        assertThat(environment.getProperty("governance.entity-binding-activation.scheduled.enabled", Boolean.class)).isTrue();
    }

    private String company(String tag) throws Exception {
        return data(send(ops, post("/api/v1/platform/business-entities"), Map.of("idempotency_key", key("be"), "entity_name", "到日生效" + tag + "公司" + s,
                "entity_role", "management_company", "project_id", project)).andExpect(status().isOk())).path("id").asText();
    }

    private String futureBinding(String name, String operation, String contract, String settlement) throws Exception {
        Map<String, Object> merchant = new LinkedHashMap<>(Map.of("idempotency_key", key("m"), "merchant_name", name + s, "merchant_type", "retail",
                "contact_name", "王", "contact_phone", "13800000000", "cooperation_form", "lease", "project_id", project));
        String id = data(send(ops, post("/api/v1/platform/merchants"), merchant).andExpect(status().isOk())).path("id").asText();
        send(ops, post("/api/v1/platform/business-entity-bindings"), Map.of("idempotency_key", key("bd"), "merchant_id", id,
                "operation_entity_id", operation, "contract_entity_id", contract, "settlement_entity_id", settlement,
                "effective_from", EFFECTIVE.toString())).andExpect(status().isOk()).andExpect(jsonPath("$.data.status").value("inactive"));
        return id;
    }

    private ResultActions register(RequestPostProcessor shop, String merchant) throws Exception {
        return send(shop, post("/api/v1/staff/registrations"),
                Map.of("idempotency_key", key("reg"), "project_id", project, "merchant_id", merchant, "name", "到日生效新员工"));
    }

    private String bindingStatus(String merchant) throws Exception {
        JsonNode items = data(mockMvc.perform(get("/api/v1/platform/business-entity-bindings").with(ops)).andExpect(status().isOk())).path("items");
        for (JsonNode item : items) {
            if (merchant.equals(item.path("merchant_id").asText())) {
                return item.path("status").asText();
            }
        }
        return null;
    }

    private String subjects(String merchant) {
        return jdbc.queryForObject("SELECT business_entity_id || '|' || contract_entity_id || '|' || settlement_entity_id FROM merchants WHERE id = ?",
                String.class, merchant);
    }

    private ResultActions send(RequestPostProcessor who, MockHttpServletRequestBuilder request, Map<String, Object> body) throws Exception {
        return mockMvc.perform(request.with(who).contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsString(body)));
    }

    private JsonNode data(ResultActions result) throws Exception {
        return json.readTree(result.andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8)).path("data");
    }

    private String key(String tag) {
        return "bea-" + tag + "-" + s + "-" + (++seq);
    }

    /** 预期被拒的请求放在保存点里发，被拒即回滚到请求前（同生产整笔回滚）。 */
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
