package com.complex.platform.governance;

// 文件版本：V0.01

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;

import com.complex.platform.support.WebLoginFixture;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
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

/**
 * 第十八批 EI 段第 740 条 740-R4（BSM:1063「顺延后台配置时长（业务参数，按酒吧可配，出厂默认 1 小时，须同时配置上下限）」）：酒吧（商户）到店顺延时长，
 * 范式同转台次数上限——未配置按出厂 60 分钟；配置时值、下限、上限三者同填且 0≤下限≤值≤上限。prod 档、真实网页登录、蛇形键真实请求。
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
class MerchantArrivedHoldExtensionProdHttpTests {

    @DynamicPropertySource
    static void masterPublicKey(DynamicPropertyRegistry registry) {
        WebLoginFixture.masterPublicKey(registry);
    }

    @Autowired private MockMvc mockMvc;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private ObjectMapper json;

    private final String s = Long.toString(System.nanoTime());
    private final String project = "ahe_prj_" + s;
    private final String bar = "ahe_bar_" + s;
    private final AtomicInteger seq = new AtomicInteger();
    private WebLoginFixture web;
    private RequestPostProcessor manager;

    @BeforeEach
    void seed() throws Exception {
        project(project);
        jdbc.update("INSERT INTO merchants(id,merchant_name,merchant_type,project_id,status,created_at,updated_at)"
                + " VALUES(?,?,'bar',?,'active',now(),now())", bar, "顺延时长酒吧" + s, project);
        web = new WebLoginFixture(mockMvc, jdbc);
        manager = staff("mgr", project, null, "merchant.profile.view", "merchant.profile.manage");
    }

    /** 740-R4①②：未配置按出厂 60 分钟；配置 30（10～120）后再读一致。 */
    @Test
    void factoryDefaultIsOneHourUntilConfigured() throws Exception {
        JsonNode factory = ok(read(manager));
        assertThat(factory.hasNonNull("value_minutes")).isFalse();
        assertThat(factory.path("effective_minutes").asInt()).isEqualTo(60);

        for (JsonNode saved : new JsonNode[] {ok(configure(manager, 30, 10, 120)), ok(read(manager))}) {
            assertThat(saved.path("value_minutes").asInt()).isEqualTo(30);
            assertThat(saved.path("min_minutes").asInt()).isEqualTo(10);
            assertThat(saved.path("max_minutes").asInt()).isEqualTo(120);
            assertThat(saved.path("effective_minutes").asInt()).isEqualTo(30);
        }
    }

    /** 740-R4③：缺上下限、值在上下限之外、下限为负 → 400，仍按出厂。 */
    @Test
    void boundsAreRequiredAndTheValueMustBeWithinThem() throws Exception {
        assertThat(configure(manager, 30, null, 120).getStatus()).isEqualTo(400);
        assertThat(configure(manager, 30, 10, null).getStatus()).isEqualTo(400);
        assertThat(configure(manager, 9, 10, 120).getStatus()).isEqualTo(400);
        assertThat(configure(manager, 121, 10, 120).getStatus()).isEqualTo(400);
        assertThat(configure(manager, 30, -1, 120).getStatus()).isEqualTo(400);
        assertThat(ok(read(manager)).path("effective_minutes").asInt()).isEqualTo(60);
    }

    /** 740-R4④⑤：没有商户资料管理权限的、商户自己的账号、别的综合体的人都不能改。 */
    @Test
    void onlyPlatformStaffWhoManageThisMerchantCanConfigure() throws Exception {
        assertThat(configure(staff("viewer", project, null, "merchant.profile.view"), 30, 10, 120).getStatus()).isEqualTo(403);
        assertThat(configure(staff("tenant", project, bar, "merchant.profile.view", "merchant.profile.manage"), 30, 10, 120).getStatus())
                .isEqualTo(403);
        String elsewhere = "ahe_other_" + s;
        project(elsewhere);
        assertThat(configure(staff("elsewhere", elsewhere, null, "merchant.profile.view", "merchant.profile.manage"), 30, 10, 120).getStatus())
                .isEqualTo(403);
        assertThat(ok(read(manager)).path("effective_minutes").asInt()).isEqualTo(60);
    }

    // ---------- 夹具 ----------

    private void project(String id) {
        jdbc.update("INSERT INTO projects(id,venue_type,name,status,created_at,updated_at) VALUES(?,'complex',?,'active',now(),now())",
                id, "顺延时长综合体" + seq.incrementAndGet() + s);
    }

    private RequestPostProcessor staff(String tag, String organization, String merchant, String... permissions) throws Exception {
        return web.staff("usr_ahe_" + tag + "_" + s, "staff", organization, merchant, permissions);
    }

    private MockHttpServletResponse read(RequestPostProcessor who) throws Exception {
        return mockMvc.perform(get(url()).with(who)).andReturn().getResponse();
    }

    private MockHttpServletResponse configure(RequestPostProcessor who, Integer value, Integer min, Integer max) throws Exception {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("idempotency_key", "ahe-" + seq.incrementAndGet() + "-" + s);
        body.put("value_minutes", value);
        body.put("min_minutes", min);
        body.put("max_minutes", max);
        return mockMvc.perform(put(url()).with(who).contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsString(body)))
                .andReturn().getResponse();
    }

    private String url() {
        return "/api/v1/platform/merchants/" + bar + "/arrived-hold-extension";
    }

    private JsonNode ok(MockHttpServletResponse response) throws Exception {
        String text = response.getContentAsString(StandardCharsets.UTF_8);
        assertThat(response.getStatus()).as(text).isEqualTo(200);
        return json.readTree(text).path("data");
    }
}
