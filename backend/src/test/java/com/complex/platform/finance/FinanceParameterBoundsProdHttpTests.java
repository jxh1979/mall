package com.complex.platform.finance;

// 文件版本：V0.01

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.complex.platform.support.WebLoginFixture;
import java.util.List;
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
 * 第 1100 条 1100-R2、1100-R6（BSM:521「还必须写明取值的上限与下限，超出该区间的配置一律拒绝生效」；规矩 112）：物业费单价、退款额度在用时须连同上下限一起填、
 * 数值须在界内，停用的不要求。prod 档真实网页登录的财务账号、真实接口（蛇形键）。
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
class FinanceParameterBoundsProdHttpTests {

    private static final String RATES = "/api/v1/finance/property-fee/rates";
    private static final String LIMITS = "/api/v1/finance/refund-authority/limits";

    @DynamicPropertySource
    static void masterPublicKey(DynamicPropertyRegistry registry) {
        WebLoginFixture.masterPublicKey(registry);
    }

    @Autowired private MockMvc mockMvc;
    @Autowired private JdbcTemplate jdbc;

    private final String s = Long.toString(System.nanoTime());
    private final String project = "fpb_prj_" + s;
    private RequestPostProcessor finance;

    @BeforeEach
    void seed() throws Exception {
        jdbc.update("INSERT INTO projects(id,venue_type,name,status,created_at,updated_at) VALUES(?,'complex','参数上下限综合体','active',now(),now())", project);
        finance = new WebLoginFixture(mockMvc, jdbc).staff("fpb_fin_" + s, "staff", project, null,
                "finance.property_fee.manage", "refund.authority.view", "refund.authority.manage");
    }

    /** 1100-R2：在用的单价漏送上限、低于下限、高于上限都 400 且不落行；齐全 200，列表与成功审计带上下限；停用不带上下限 200，只送一边 400。 */
    @Test
    void activePropertyFeeRateNeedsBounds() throws Exception {
        rate("a", 2850, ",\"min_rate_per_square_meter_cent\":2000").andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.detail_code").value("VALIDATION_FAILED"))
                .andExpect(jsonPath("$.message").value(containsString("物业费单价")));
        rate("b", 1999, propertyBounds(2000, 4000)).andExpect(status().isBadRequest());
        rate("c", 4001, propertyBounds(2000, 4000)).andExpect(status().isBadRequest());
        assertThat(jdbc.queryForObject("SELECT count(*) FROM property_fee_rates WHERE project_id = ?", Integer.class, project)).isZero();

        rate("d", 2850, propertyBounds(2000, 4000)).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.min_rate_per_square_meter_cent").value(2000));
        mockMvc.perform(get(RATES).param("project_id", project).with(finance)).andExpect(status().isOk())
                .andExpect(jsonPath("$.data[0].rate_per_square_meter_cent").value(2850))
                .andExpect(jsonPath("$.data[0].min_rate_per_square_meter_cent").value(2000))
                .andExpect(jsonPath("$.data[0].max_rate_per_square_meter_cent").value(4000));
        assertThat(audited("finance_property_fee.rate_set", "rate_per_square_meter_cent", "min_rate_per_square_meter_cent", "max_rate_per_square_meter_cent"))
                .containsExactly("2850|2000|4000");

        rate("e", 2850, ",\"status\":\"inactive\"").andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value("inactive"));
        rate("f", 2850, ",\"status\":\"inactive\",\"min_rate_per_square_meter_cent\":2000").andExpect(status().isBadRequest());
    }

    /** 1100-R2（JCF-04）：单价 0 也要填上下限，可以都填 0。 */
    @Test
    void zeroPropertyFeeRateStillNeedsBounds() throws Exception {
        rate("z1", 0, "").andExpect(status().isBadRequest());
        rate("z2", 0, propertyBounds(0, 0)).andExpect(status().isOk());
    }

    /** 1100-R6：在用的退款额度漏送上限、高于上限都 400 且不落行；齐全 200，列表与成功审计带上下限；停用不带上下限 200，只送一边 400。 */
    @Test
    void activeRefundLimitNeedsBounds() throws Exception {
        limit("a", 50000, ",\"min_limit_amount_cent\":0").andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.detail_code").value("VALIDATION_FAILED"))
                .andExpect(jsonPath("$.message").value(containsString("退款额度")));
        limit("b", 50001, refundBounds(0, 50000)).andExpect(status().isBadRequest());
        assertThat(jdbc.queryForObject("SELECT count(*) FROM refund_authority_limits WHERE project_id = ?", Integer.class, project)).isZero();

        limit("c", 50000, refundBounds(10000, 50000)).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.max_limit_amount_cent").value(50000));
        mockMvc.perform(get(LIMITS).param("project_id", project).with(finance)).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.items[?(@.project_id == '" + project + "')].min_limit_amount_cent").value(10000))
                .andExpect(jsonPath("$.data.items[?(@.project_id == '" + project + "')].max_limit_amount_cent").value(50000));
        assertThat(audited("refund_authority.changed", "limit_amount_cent", "min_limit_amount_cent", "max_limit_amount_cent"))
                .containsExactly("50000|10000|50000");

        limit("d", 50000, ",\"status\":\"inactive\"").andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value("inactive"));
        limit("e", 50000, ",\"status\":\"inactive\",\"max_limit_amount_cent\":50000").andExpect(status().isBadRequest());
    }

    private static String propertyBounds(long min, long max) {
        return ",\"min_rate_per_square_meter_cent\":" + min + ",\"max_rate_per_square_meter_cent\":" + max;
    }

    private static String refundBounds(long min, long max) {
        return ",\"min_limit_amount_cent\":" + min + ",\"max_limit_amount_cent\":" + max;
    }

    /** 本用例写入的成功审计里三个数，竖线相隔。 */
    private List<String> audited(String event, String value, String min, String max) {
        return jdbc.queryForList("SELECT concat_ws('|', metadata->>'" + value + "', metadata->>'" + min + "', metadata->>'" + max + "')"
                + " FROM audit_events WHERE event_name = ? AND idempotency_key LIKE ?", String.class, event, "fpb-%-" + s);
    }

    /** 物业费管理页设单价的请求形状；extra 以逗号开头。 */
    private ResultActions rate(String tag, long cent, String extra) throws Exception {
        return send(RATES, "\"idempotency_key\":\"fpb-r" + tag + "-" + s + "\",\"project_id\":\"" + project + "\",\"rate_per_square_meter_cent\":" + cent + extra);
    }

    /** 退款分级授权页保存额度的请求形状；extra 以逗号开头。 */
    private ResultActions limit(String tag, long cent, String extra) throws Exception {
        return send(LIMITS, "\"idempotency_key\":\"fpb-l" + tag + "-" + s + "\",\"subject_type\":\"staff\",\"subject_id\":\"fpb_fin_" + s
                + "\",\"refund_domain\":\"finance\",\"project_id\":\"" + project + "\",\"limit_amount_cent\":" + cent + extra);
    }

    private ResultActions send(String path, String fields) throws Exception {
        return mockMvc.perform(post(path).with(finance).contentType(MediaType.APPLICATION_JSON).content("{" + fields + "}"));
    }
}
