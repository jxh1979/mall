package com.complex.platform.amusement;

// 文件版本：V0.01

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.hasItem;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.complex.platform.support.StaffRequestFixture;
import com.jayway.jsonpath.JsonPath;
import java.nio.charset.StandardCharsets;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.RequestPostProcessor;
import org.springframework.transaction.annotation.Transactional;

/**
 * 第十八批 DA 段第 435 条 435-R1（BSM:1932「因为票务、酒吧、游乐、商户、员工、设备都必须知道自己属于哪个综合体、哪个项目、哪个空间、哪个商户、由谁负责」；
 * ENUM:195「每个商户必须归入一种业态，业态用于确定经营域、主管公司和域内结算规则：酒吧归娱乐平台公司，游乐归游乐公司」；PGM:744「前端隐藏只是辅助，
 * 后端接口必须独立校验。」）：新建游乐项目登记所属游乐商户——平台管理员必填已登记的游乐业态商户（第十八批裁决 99①：游乐项目必须挂一家游乐商户，新建不选就报错），不填 400 VALIDATION_FAILED；商户账号只能挂本商户。
 *
 * <p>夹具随测试事务回滚：游乐商户甲、乙与酒吧商户丙，甲的商户账号与平台管理员，按前端蛇形键走真实接口。修复前红：平台管理员填了甲库内仍为空、甲的账号看不到；
 * 填酒吧商户或不存在的编号照样建成；甲的账号填乙照样建成；平台管理员不填照样建成（所属商户为空）。</p>
 */
@SpringBootTest(properties = {
        "spring.datasource.url=${SETTLE_TEST_DB_URL:jdbc:postgresql://127.0.0.1:5432/complex_test}",
        "spring.datasource.username=complex",
        "spring.datasource.password=${COMPLEX_DATABASE_PASSWORD:complex_dev_pwd}"
})
@AutoConfigureMockMvc
@Transactional
class AmusementProjectMerchantJdbcIntegrationTests {

    @Autowired private MockMvc mockMvc;
    @Autowired private JdbcTemplate jdbc;

    private final String s = UUID.randomUUID().toString().replace("-", "").substring(0, 10);
    private final String complex = "c435r1_" + s;
    private final String shopA = "ma435r1_" + s;
    private final String shopB = "mb435r1_" + s;
    private final String bar = "mc435r1_" + s;
    private RequestPostProcessor company;
    private RequestPostProcessor merchantA;

    @BeforeEach
    void seed() {
        jdbc.update("INSERT INTO projects (id, venue_type, name, status, created_at, updated_at) VALUES (?, 'complex', ?, 'active', now(), now())",
                complex, "游乐项目登记综合体" + s);
        jdbc.update("INSERT INTO merchants (id, merchant_name, merchant_type, project_id, status, created_at, updated_at)"
                + " VALUES (?, '游乐商户甲', 'amusement', ?, 'active', now(), now())", shopA, complex);
        jdbc.update("INSERT INTO merchants (id, merchant_name, merchant_type, project_id, status, created_at, updated_at)"
                + " VALUES (?, '游乐商户乙', 'amusement', ?, 'active', now(), now())", shopB, complex);
        jdbc.update("INSERT INTO merchants (id, merchant_name, merchant_type, project_id, status, created_at, updated_at)"
                + " VALUES (?, '酒吧商户丙', 'bar', ?, 'active', now(), now())", bar, complex);
        StaffRequestFixture staffs = new StaffRequestFixture(jdbc);
        company = staffs.staff("usr_435r1_co_" + s, "platform_admin", complex, null, "amusement.session.manage", "amusement.session.view");
        merchantA = staffs.staff("usr_435r1_ma_" + s, "staff", complex, shopA, "amusement.session.manage", "amusement.session.view");
    }

    /** ①：平台管理员登记所属游乐商户甲，响应与库内都记甲，甲的商户账号的项目列表里有它。 */
    @Test
    void platformRegistersTheOwningAmusementMerchant() throws Exception {
        String id = created(create(company, "k1", shopA).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.merchant_id").value(shopA)));
        assertThat(owner(id)).isEqualTo(shopA);
        mockMvc.perform(get("/api/v1/amusement/projects").with(merchantA)).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.items[*].id", hasItem(id)));
    }

    /** ②：平台管理员不填所属游乐商户 400 VALIDATION_FAILED「商户未填写」（第十八批裁决 99①：新建不选就报错），不落行。 */
    @Test
    void platformMustChooseTheOwningAmusementMerchant() throws Exception {
        create(company, "k2", null).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.detail_code").value("VALIDATION_FAILED"))
                .andExpect(jsonPath("$.message").value("商户未填写"));
        assertThat(rows("k2")).isZero();
    }

    /** ③：填酒吧业态商户或不存在的编号 400，不落行。 */
    @Test
    void nonAmusementOrUnknownMerchantIsRejected() throws Exception {
        create(company, "k3", bar).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.detail_code").value("AMUSEMENT_PROJECT_MERCHANT_INVALID"));
        create(company, "k4", "missing_" + s).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.detail_code").value("AMUSEMENT_PROJECT_MERCHANT_INVALID"));
        assertThat(rows("k3") + rows("k4")).isZero();
    }

    /** ④：商户账号不填归本商户；填别的商户 403，不落行。 */
    @Test
    void merchantAccountCanOnlyRegisterItsOwnMerchant() throws Exception {
        String id = created(create(merchantA, "k5", null).andExpect(status().isOk()));
        assertThat(owner(id)).isEqualTo(shopA);
        create(merchantA, "k6", shopB).andExpect(status().isForbidden())
                .andExpect(jsonPath("$.detail_code").value("CROSS_MERCHANT_FORBIDDEN"));
        assertThat(rows("k6")).isZero();
    }

    /** 后台新建项目引导弹窗的真实请求形状（蛇形键）；merchantId 为空时不带该键。 */
    private ResultActions create(RequestPostProcessor who, String key, String merchantId) throws Exception {
        String merchant = merchantId == null ? "" : ",\"merchant_id\":\"" + merchantId + "\"";
        return mockMvc.perform(post("/api/v1/amusement/projects").with(who).contentType(MediaType.APPLICATION_JSON)
                .content("{\"idempotency_key\":\"435r1-" + key + "-" + s + "\",\"project_name\":\"" + name(key) + "\",\"capacity\":20,\"open_status\":\"open\""
                        + merchant + "}"));
    }

    private String name(String key) {
        return "游乐项目登记" + key + s;
    }

    private String owner(String projectId) {
        return jdbc.queryForObject("SELECT merchant_id FROM amusement_projects WHERE id = ?", String.class, projectId);
    }

    private int rows(String key) {
        return jdbc.queryForObject("SELECT count(*) FROM amusement_projects WHERE project_name = ?", Integer.class, name(key));
    }

    private static String created(ResultActions result) throws Exception {
        return JsonPath.read(result.andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8), "$.data.id");
    }
}
