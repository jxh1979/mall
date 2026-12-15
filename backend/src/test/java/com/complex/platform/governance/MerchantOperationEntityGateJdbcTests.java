package com.complex.platform.governance;

// 文件版本：V0.01

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.complex.platform.leasing.LeasingIntentRecord;
import com.complex.platform.leasing.LeasingLeadRecord;
import com.complex.platform.leasing.LeasingRepository;
import com.complex.platform.support.WebLoginFixture;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.LocalDate;
import java.util.LinkedHashMap;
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

/**
 * 第十八批 DQ 段第 716 条 716-R3a、716-R3c（规矩 63〔JDQ2-06〕：租赁、联营、代运营、服务商接入、其他这五类合作方式的商户，运营主体不能选平台自己的公司——
 * 城市项目公司按角色认，娱乐平台、游乐、传媒、中央餐饮四家按出厂编号认；合作方式未定按非自营〔JDQ3-02〕；最高权限也拦〔JDQ3-04〕；合同主体、结算主体不拦
 * 〔JDQ3-06〕；细化 PGM:495「区分自营、租赁、联营、代运营、服务商接入、其他等合作方式」、PGM:497「四类主体可分属不同公司」、PGM:500「签约后自动转为正式商户
 * 档案」、BSM:1017「酒吧的合作方式可以是自营」）：新建绑定、激活绑定、商户建档与改合作方式、招商签约自动建档，非自营商户的运营主体是平台自己的公司一律
 * 400 MERCHANT_OPERATION_ENTITY_NOT_ALLOWED；招商签约选「自营」时新商户登记为自营、该公司就是运营主体。
 *
 * <p>prod 档：平台管理员走真实网页登录（WebLoginFixture），请求按前端蛇形键经真实接口与真实授权链。商户、主体、绑定、线索与意向为夹具直插；预期被拒的请求
 * 放进保存点（被拒即回滚到请求前，同生产整笔回滚），夹具随测试事务回滚。日期写死。</p>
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
class MerchantOperationEntityGateJdbcTests {

    private static final String PLATFORM = "be_ent_platform";
    private static final String CODE = "MERCHANT_OPERATION_ENTITY_NOT_ALLOWED";
    private static final String REASON = "公司自己经营的请把合作方式登记为自营";

    @DynamicPropertySource
    static void masterPublicKey(DynamicPropertyRegistry registry) {
        WebLoginFixture.masterPublicKey(registry);
    }

    @Autowired private MockMvc mockMvc;
    @Autowired private ObjectMapper json;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private PlatformTransactionManager transactions;
    @Autowired private LeasingRepository leasing;

    private final String s = String.valueOf(System.nanoTime());
    private final String project = "prj_mog_" + s;
    private final String counterparty = "be_mog_" + s;
    private WebLoginFixture web;
    private RequestPostProcessor admin;

    @BeforeEach
    void seed() throws Exception {
        jdbc.update("INSERT INTO projects (id, venue_type, name, status, created_at, updated_at) VALUES (?, 'complex', '运营主体闸综合体', 'active', now(), now())",
                project);
        jdbc.update("INSERT INTO business_entities (id, entity_name, entity_role, status, created_at, updated_at)"
                + " VALUES (?, ?, 'management_company', 'active', now(), now())", counterparty, "运营主体闸对方公司" + s);
        for (String entity : new String[]{counterparty, PLATFORM}) {
            jdbc.update("INSERT INTO business_entity_projects (business_entity_id, project_id) VALUES (?, ?)", entity, project);
        }
        web = new WebLoginFixture(mockMvc, jdbc);
        admin = web.staff("usr_mog_" + s, "platform_admin", null, null, "entity.binding.manage", "merchant.profile.manage");
    }

    /** ① 代运营酒吧（档案上没有主体）：新建绑定的运营主体选娱乐平台公司 400、不落绑定；改选对方公司 200 并生效。改前 200：状态断言红。 */
    @Test
    void managedOperationMerchantCannotBindPlatformCompanyAsOperation() throws Exception {
        String merchant = merchant("mg", "managed_operation", null);
        rejected(isolated(() -> send(post("/api/v1/platform/business-entity-bindings"), binding("b1", merchant, PLATFORM))));
        assertThat(jdbc.queryForObject("SELECT count(*) FROM business_entity_bindings WHERE merchant_id = ?", Integer.class, merchant)).isZero();
        send(post("/api/v1/platform/business-entity-bindings"), binding("b2", merchant, counterparty))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.status").value("active"));
    }

    /** ② 自营酒吧（档案上的经营主体是娱乐平台公司）改成联营：400，合作方式仍是自营。改前 200：状态断言红。 */
    @Test
    void selfOperatedMerchantCannotSwitchToJointOperationWhilePlatformCompanyOperates() throws Exception {
        String merchant = merchant("so", "self_operated", PLATFORM);
        Map<String, Object> body = profile("p1", "运营主体闸自营酒吧" + s);
        body.put("cooperation_form", "joint_operation");
        rejected(isolated(() -> send(put("/api/v1/platform/merchants/" + merchant), body)));
        assertThat(jdbc.queryForObject("SELECT cooperation_form FROM merchants WHERE id = ?", String.class, merchant)).isEqualTo("self_operated");
    }

    /** ③ 联营酒吧（档案上没有主体）有一条已到生效日、未启用的绑定，运营主体是娱乐平台公司：启用 400，仍未启用。改前 200 并启用：状态断言红。 */
    @Test
    void jointOperationBindingWithPlatformCompanyCannotBeActivated() throws Exception {
        String merchant = merchant("jo", "joint_operation", null);
        String binding = jdbc.queryForObject("INSERT INTO business_entity_bindings (id, source_entity_type, source_entity_id, target_entity_type,"
                + " target_entity_id, binding_type, status, created_at, merchant_id, operation_entity_id, contract_entity_id, settlement_entity_id,"
                + " effective_from, updated_at) VALUES (gen_random_uuid(), 'merchant', ?, 'business_entity', ?, 'four_party', 'inactive', now(), ?, ?, ?, ?,"
                + " ?, now()) RETURNING id::text", String.class, merchant, counterparty, merchant, PLATFORM, counterparty, counterparty,
                LocalDate.of(2026, 1, 1));
        rejected(isolated(() -> send(post("/api/v1/platform/business-entity-bindings/" + binding + "/change"),
                Map.of("idempotency_key", "mog-act-" + s, "action", "active", "reason", "到期启用"))));
        assertThat(jdbc.queryForObject("SELECT status FROM business_entity_bindings WHERE id::text = ?", String.class, binding)).isEqualTo("inactive");
    }

    /**
     * ④ 新建酒吧商户、经营主体填娱乐平台公司、不填合作方式（原开发播种脚本的请求）：400、不建档；同名换幂等键并选「自营」再建：200。改前首个请求 200：
     * 状态断言红。
     */
    @Test
    void newMerchantWithoutCooperationFormCannotUsePlatformCompany() throws Exception {
        String name = "运营主体闸新建酒吧" + s;
        Map<String, Object> body = profile("c1", name);
        body.put("project_id", project);
        body.put("business_entity_id", PLATFORM);
        rejected(isolated(() -> send(post("/api/v1/platform/merchants"), body)));
        assertThat(jdbc.queryForObject("SELECT count(*) FROM merchants WHERE merchant_name = ?", Integer.class, name)).isZero();
        body.put("idempotency_key", "mog-c2-" + s);
        body.put("cooperation_form", "self_operated");
        send(post("/api/v1/platform/merchants"), body).andExpect(status().isOk());
        assertThat(jdbc.queryForObject("SELECT cooperation_form FROM merchants WHERE merchant_name = ?", String.class, name)).isEqualTo("self_operated");
    }

    /**
     * 716-R3c：招商签约不选签约商户、合作方式选「自营」、合同主体选娱乐平台公司：200；新商户登记为自营，四类主体绑定生效、运营主体是娱乐平台公司。
     * 改前合作方式不落档（为空）：断言红。
     */
    @Test
    void leasingSignWithSelfOperatedCooperationMakesPlatformCompanyTheOperation() throws Exception {
        String intent = intent("so");
        Map<String, Object> body = sign("so");
        body.put("cooperation_form", "self_operated");
        JsonNode contract = json.readTree(send(signer(), post("/api/v1/leasing/intents/" + intent + "/sign"), body)
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8)).path("data");
        String merchant = contract.path("merchant_id").asText();
        assertThat(jdbc.queryForObject("SELECT cooperation_form FROM merchants WHERE id = ?", String.class, merchant)).isEqualTo("self_operated");
        assertThat(jdbc.queryForObject("SELECT status || '|' || operation_entity_id FROM business_entity_bindings WHERE merchant_id = ?",
                String.class, merchant)).isEqualTo("active|" + PLATFORM);
    }

    /** 716-R3c：同样的签约不选合作方式：400，商户、绑定、合同都不落（整笔回滚），意向仍待签约。改前 200：状态断言红。 */
    @Test
    void leasingSignWithoutCooperationFormCannotUsePlatformCompany() throws Exception {
        String intent = intent("nc");
        RequestPostProcessor signer = signer();
        rejected(isolated(() -> send(signer, post("/api/v1/leasing/intents/" + intent + "/sign"), sign("nc"))));
        assertThat(jdbc.queryForObject("SELECT count(*) FROM merchants WHERE project_id = ?", Integer.class, project)).isZero();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM contracts WHERE project_id = ?", Integer.class, project)).isZero();
        assertThat(leasing.findIntentContractId(intent)).isEmpty();
    }

    // ---------- 夹具 ----------

    private String merchant(String tag, String cooperationForm, String entity) {
        String id = "mch_mog_" + tag + "_" + s;
        jdbc.update("INSERT INTO merchants (id, merchant_name, merchant_type, cooperation_form, business_entity_id, status, project_id, created_at, updated_at)"
                + " VALUES (?, ?, 'bar', ?, ?, 'active', ?, now(), now())", id, "运营主体闸酒吧" + tag + s, cooperationForm, entity, project);
        return id;
    }

    private Map<String, Object> binding(String key, String merchant, String operation) {
        return Map.of("idempotency_key", "mog-" + key + "-" + s, "merchant_id", merchant, "operation_entity_id", operation,
                "contract_entity_id", counterparty, "settlement_entity_id", counterparty, "change_reason", "四类主体绑定");
    }

    private Map<String, Object> profile(String key, String name) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("idempotency_key", "mog-" + key + "-" + s);
        body.put("merchant_name", name);
        body.put("merchant_type", "bar");
        body.put("contact_name", "王");
        body.put("contact_phone", "13800000000");
        return body;
    }

    /** 待签约意向（线索与意向直插，意向空间是本综合体一个铺位）。返回意向编号。 */
    private String intent(String tag) {
        String space = "sp_mog_" + tag + "_" + s;
        jdbc.update("INSERT INTO spaces (id, project_id, merchant_id, parent_space_id, space_name, space_type, floor_no, area_square_meter, status,"
                + " created_at, updated_at) VALUES (?, ?, NULL, NULL, '运营主体闸铺位', 'shop', '1F', 88.0, 'active', now(), now())", space, project);
        Instant now = Instant.now();
        String lead = "lead_mog_" + tag + "_" + s;
        String intent = "intent_mog_" + tag + "_" + s;
        leasing.saveLead(new LeasingLeadRecord(lead, "运营主体闸联系人", "13800002222", "referral", "bar", space, null, null, "usr_sales",
                "negotiating", null, null, project, now, now));
        leasing.saveIntent(new LeasingIntentRecord(intent, lead, "pending_signing", space, null, Map.of(), now, "usr_supervisor", project, now, now));
        return intent;
    }

    private Map<String, Object> sign(String tag) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("idempotency_key", "mog-sign-" + tag + "-" + s);
        body.put("contract_subject_id", PLATFORM);
        body.put("operation_subject_id", PLATFORM);
        body.put("settlement_subject_id", PLATFORM);
        body.put("effective_date", "2026-08-01");
        body.put("expiry_date", "2027-07-31");
        return body;
    }

    /** 本综合体的招商签约账号。 */
    private RequestPostProcessor signer() throws Exception {
        return web.staff("usr_mog_sign_" + s, "platform_admin", project, null, "leasing.convert");
    }

    // ---------- 请求 ----------

    private static void rejected(ResultActions result) throws Exception {
        result.andExpect(status().isBadRequest()).andExpect(jsonPath("$.detail_code").value(CODE))
                .andExpect(jsonPath("$.message", containsString(REASON)));
    }

    private ResultActions send(MockHttpServletRequestBuilder request, Map<String, Object> body) throws Exception {
        return send(admin, request, body);
    }

    private ResultActions send(RequestPostProcessor who, MockHttpServletRequestBuilder request, Map<String, Object> body) throws Exception {
        return mockMvc.perform(request.with(who).contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsString(body)));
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
            } catch (Exception error) {
                throw new IllegalStateException(error);
            }
        });
    }

    private interface Request {
        ResultActions perform() throws Exception;
    }
}
