package com.complex.platform.governance;

// 文件版本：V0.01

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.complex.platform.support.WebLoginFixture;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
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

/**
 * 第十八批 DV 段第 722 条 722-R1（PGM:494「建立商户档案、运营主体……」；PGM:497 四类主体「可分属不同公司」；规矩 63 非自营商户的运营主体不能选平台自己的公司；
 * 规矩 65 商户代交注册的员工所属公司（发薪主体）是商户运营主体；ENUM:195「选“其他”的商户，必须在商户档案里指定一家主管公司」与 FS-024 主管公司只能是在用的城市项目公司
 * 或域主管公司；BSM:1464 公司员工本人自助注册、商户员工由商户代交；V410 注释 M010-002/003 答「删除」，主体角色只有三类，对方公司登记为 management_company；
 * JDQ3-01 顶层平台公司不算平台自己的公司；JDQ3-06 合同主体、结算主体不拦；JDV-37、JDV-38、JDV-39）：平台人员在后台新建的对方公司照 management_company 登记，
 * 不进「其他」业态主管公司候选、不进员工自助注册公司列表；仍可作非自营商户的运营、合同、结算主体，商户代交注册的员工所属公司落在对方公司。
 *
 * <p>prod 档：平台人员（本人项目＝本综合体）与商户账号走真实网页登录（WebLoginFixture），请求按前端蛇形键经真实接口与真实授权链。综合体、城市项目公司、
 * 娱乐平台公司与本综合体的关联为夹具直插，对方公司、商户、绑定经接口新建；预期被拒的请求放进保存点（被拒即回滚到请求前，同生产整笔回滚），夹具随测试事务回滚。</p>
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
class CounterpartyCompanyProdHttpTests {

    private static final String PLATFORM = "be_ent_platform";

    @DynamicPropertySource
    static void masterPublicKey(DynamicPropertyRegistry registry) {
        WebLoginFixture.masterPublicKey(registry);
    }

    @Autowired private MockMvc mockMvc;
    @Autowired private ObjectMapper json;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private PlatformTransactionManager transactions;

    private final String s = String.valueOf(System.nanoTime());
    private final String project = "prj_cpc_" + s;
    private final String city = "be_cpc_c_" + s;  // 本综合体的城市项目公司
    private WebLoginFixture web;
    private RequestPostProcessor ops;
    private int seq;

    @BeforeEach
    void seed() throws Exception {
        jdbc.update("INSERT INTO projects (id, venue_type, name, status, created_at, updated_at) VALUES (?, 'complex', ?, 'active', now(), now())",
                project, "对方公司综合体" + s);
        jdbc.update("INSERT INTO business_entities (id, entity_name, entity_role, status, created_at, updated_at) VALUES (?, ?, 'project_company', 'active', now(), now())",
                city, "对方公司口径城市项目公司" + s);
        for (String entity : List.of(city, PLATFORM)) {
            jdbc.update("INSERT INTO business_entity_projects (business_entity_id, project_id) VALUES (?, ?)", entity, project);
        }
        web = new WebLoginFixture(mockMvc, jdbc);
        ops = web.staff("usr_cpc_ops_" + s, "staff", project, null, "entity.binding.manage", "entity.binding.view",
                "merchant.profile.manage", "merchant.profile.view");
    }

    /**
     * 722-R1 ①②：平台人员新建对方公司（management_company、建好即正常）；租赁酒吧建四类主体绑定，三个主体都选对方公司——200、当天生效并同步档案；
     * 另一家租赁酒吧运营主体选娱乐平台公司 400；运营主体改选对方公司、合同主体与结算主体选娱乐平台公司——200（JDQ3-06）。现码已对，守护。
     */
    @Test
    void counterpartyCreatedInBackOfficeBindsAsOperationOfLeasedMerchant() throws Exception {
        String counterparty = counterparty("a");
        assertThat(jdbc.queryForObject("SELECT entity_role || '|' || status FROM business_entities WHERE id = ?", String.class, counterparty))
                .isEqualTo("management_company|active");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM business_entity_projects WHERE business_entity_id = ? AND project_id = ?", Integer.class,
                counterparty, project)).isEqualTo(1);

        String merchant = id(merchant("a1", "bar", "lease", null, null).andExpect(status().isOk()));
        bind(merchant, counterparty, counterparty, counterparty).andExpect(status().isOk()).andExpect(jsonPath("$.data.status").value("active"));
        assertThat(subjects(merchant)).isEqualTo(counterparty + "|" + counterparty + "|" + counterparty);

        String other = id(merchant("a2", "bar", "lease", null, null).andExpect(status().isOk()));
        error(isolated(() -> bind(other, PLATFORM, counterparty, counterparty)), 400, "MERCHANT_OPERATION_ENTITY_NOT_ALLOWED");
        bind(other, counterparty, PLATFORM, PLATFORM).andExpect(status().isOk()).andExpect(jsonPath("$.data.status").value("active"));
        assertThat(subjects(other)).isEqualTo(counterparty + "|" + PLATFORM + "|" + PLATFORM);
    }

    /** 722-R1 ③（JDV-38、BSM:1464）：员工自助注册的公司列表不列对方公司，照列顶层平台、城市项目公司、娱乐平台公司。改前列出对方公司：第一处断言红。 */
    @Test
    void registrationCompaniesListOnlyPlatformOwnCompanies() throws Exception {
        String counterparty = counterparty("r");
        List<String> companies = registrationCompanies();
        assertThat(companies).as("对方公司不列").doesNotContain(counterparty);
        assertThat(companies).contains("be_platform", city, PLATFORM);
    }

    /**
     * 722-R1 ④（JDV-37、ENUM:195、FS-024）：业态为「其他」的商户，主管公司填对方公司 400 MERCHANT_SUPERVISING_COMPANY_INVALID、不建档；改填娱乐平台公司 200。
     * 改前对方公司当作域主管公司 200：状态断言红。
     */
    @Test
    void otherFormatMerchantCannotPickCounterpartyAsSupervisingCompany() throws Exception {
        String counterparty = counterparty("s");
        error(isolated(() -> merchant("s1", "other", "lease", counterparty, "无对应经营域")), 400, "MERCHANT_SUPERVISING_COMPANY_INVALID");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM merchants WHERE project_id = ?", Integer.class, project)).isZero();
        merchant("s2", "other", "lease", PLATFORM, "无对应经营域，由娱乐平台公司主管").andExpect(status().isOk())
                .andExpect(jsonPath("$.data.supervising_company_id").value(PLATFORM));
    }

    /** 722-R1 ⑤（规矩 65、JDV-39、BSM:1501）：运营主体是对方公司的租赁酒吧替员工提交注册——200，员工所属公司（发薪主体）是对方公司。现码已对，守护。 */
    @Test
    void merchantSubmittedRegistrationBelongsToCounterpartyOperation() throws Exception {
        String counterparty = counterparty("g");
        String merchant = id(merchant("g1", "bar", "lease", null, null).andExpect(status().isOk()));
        bind(merchant, counterparty, counterparty, counterparty).andExpect(status().isOk());
        RequestPostProcessor shop = web.staff("usr_cpc_shop_" + s, "staff", project, merchant, "staff.profile.submit");
        String registration = id(send(shop, post("/api/v1/staff/registrations"),
                Map.of("idempotency_key", key("reg"), "project_id", project, "merchant_id", merchant, "name", "对方公司口径新员工")).andExpect(status().isOk()));
        assertThat(jdbc.queryForObject("SELECT company_id FROM staff_profiles WHERE id = ?", String.class, registration)).isEqualTo(counterparty);
    }

    // ---------- 请求 ----------

    /** 后台「＋ 新建对方公司」的请求：名称必填、角色固定 management_company、状态不填、所属项目＝本综合体。返回主体编号。 */
    private String counterparty(String tag) throws Exception {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("idempotency_key", key("be" + tag));
        body.put("entity_name", "对方公司" + tag + s);
        body.put("entity_role", "management_company");
        body.put("project_id", project);
        return id(send(ops, post("/api/v1/platform/business-entities"), body).andExpect(status().isOk()));
    }

    private ResultActions merchant(String tag, String type, String cooperation, String supervising, String reason) throws Exception {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("idempotency_key", key("m" + tag));
        body.put("merchant_name", "对方公司口径商户" + tag + s);
        body.put("merchant_type", type);
        body.put("contact_name", "王");
        body.put("contact_phone", "13800000000");
        body.put("cooperation_form", cooperation);
        body.put("project_id", project);
        if (supervising != null) {
            body.put("supervising_company_id", supervising);
            body.put("supervising_company_reason", reason);
        }
        return send(ops, post("/api/v1/platform/merchants"), body);
    }

    /** 商户行「建主体绑定」的请求：不带生效日与原因（后端缺省当天生效）。 */
    private ResultActions bind(String merchant, String operation, String contract, String settlement) throws Exception {
        return send(ops, post("/api/v1/platform/business-entity-bindings"), Map.of("idempotency_key", key("bd"), "merchant_id", merchant,
                "operation_entity_id", operation, "contract_entity_id", contract, "settlement_entity_id", settlement));
    }

    /** 私人手机上的公开公司列表（未登录）。 */
    private List<String> registrationCompanies() throws Exception {
        JsonNode data = json.readTree(mockMvc.perform(get("/api/v1/staff/registration-companies").header("X-Terminal-Type", "staff_private_phone"))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8)).path("data");
        List<String> ids = new ArrayList<>();
        data.forEach(item -> ids.add(item.path("id").asText()));
        return ids;
    }

    private String subjects(String merchant) {
        return jdbc.queryForObject("SELECT business_entity_id || '|' || contract_entity_id || '|' || settlement_entity_id FROM merchants WHERE id = ?",
                String.class, merchant);
    }

    private ResultActions send(RequestPostProcessor who, MockHttpServletRequestBuilder request, Map<String, Object> body) throws Exception {
        return mockMvc.perform(request.with(who).contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsString(body)));
    }

    private String id(ResultActions result) throws Exception {
        return json.readTree(result.andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8)).at("/data/id").asText();
    }

    private String key(String tag) {
        return "cpc-" + tag + "-" + s + "-" + (++seq);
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
