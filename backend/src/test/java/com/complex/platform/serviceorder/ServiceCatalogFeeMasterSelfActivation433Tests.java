package com.complex.platform.serviceorder;

// 文件版本：V0.01

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.authentication;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.complex.platform.access.AccessActor;
import com.complex.platform.auth.SessionIssuer;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.RequestPostProcessor;
import org.springframework.transaction.annotation.Transactional;

/**
 * 第十八批 CZ 段第 433 条 433-R1（汇合 J433-02 改口径；BSM:521「先存为草案、经高敏权限“转正”审批通过后按指定日期生效」；BSM:576「持授权 U 盘密钥的
 * 最高权限本人发起的操作，不需要经过任何审批。」；第十八批裁决 74「最高权限本人提交即生效」）：最高权限本人提交服务目录管理费草案即转正（记本人为复核人、
 * 留痕转正并通告受影响方），到所填生效日才翻版本；再调转正按已复核草案原样返回、不重复留痕与通告。普通岗位提交仍只是草案、起草人自审
 * 仍 403 SELF_APPROVAL_FORBIDDEN（既有回归 ServiceOrderSafetyTests.feeChangeOnActiveItemRequiresDraftAndDifferentApprover）。真实接口、蛇形键、
 * 真实授权链，夹具随测试事务回滚。
 */
@SpringBootTest(properties = {
        "spring.datasource.url=${SETTLE_TEST_DB_URL:jdbc:postgresql://127.0.0.1:5432/complex_test}",
        "spring.datasource.username=complex",
        "spring.datasource.password=${COMPLEX_DATABASE_PASSWORD:complex_dev_pwd}"
})
@AutoConfigureMockMvc
@Transactional
class ServiceCatalogFeeMasterSelfActivation433Tests {

    @Autowired private MockMvc mockMvc;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private JdbcServiceOrderRepository repository;

    private final String s = UUID.randomUUID().toString().replace("-", "").substring(0, 10);

    /** 433-R1（汇合 J433-02）：最高权限本人提交草案即转正——提交响应里起草人与复核人都是本人、现行费率不即改，留痕转正与通告各一条；再调转正 200
     *  原样返回、不重复留痕与通告、无转正失败；到所填生效日才翻版本。改前提交后复核人为空，断言红。 */
    @Test
    void masterSubmitActivatesFeeDraft() throws Exception {
        String item = "svc_c433_" + s;
        postJson("/api/v1/services/catalog", """
                {"idempotency_key": "%s", "id": "%s", "name": "最高权限本人转正服务%s", "price_cent": 10000,
                 "mgmt_fee_mode": "percent", "mgmt_fee_value": 1000}""".formatted(key(), item, s)).andExpect(status().isOk());
        LocalDate from = LocalDate.now(ZoneId.of("Asia/Shanghai")).plusDays(1);
        postJson("/api/v1/services/catalog/" + item + "/fee-draft", """
                {"idempotency_key": "%s", "mgmt_fee_mode": "percent", "mgmt_fee_value": 1500, "effective_from": "%s"}"""
                .formatted(key(), from))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.next_requested_by").value(SessionIssuer.MASTER_USER_ID))
                .andExpect(jsonPath("$.data.next_approved_by").value(SessionIssuer.MASTER_USER_ID))
                .andExpect(jsonPath("$.data.mgmt_fee_value").value(1000))
                .andExpect(jsonPath("$.data.fee_version").value(1));
        assertThat(events("service.catalog.fee_activated", item)).isEqualTo(1);
        assertThat(events("service.catalog.fee_change_notified", item)).isEqualTo(1);

        postJson("/api/v1/services/catalog/" + item + "/fee-activate", """
                {"idempotency_key": "%s"}""".formatted(key()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.next_approved_by").value(SessionIssuer.MASTER_USER_ID));
        assertThat(events("service.catalog.fee_activated", item)).isEqualTo(1);
        assertThat(events("service.catalog.fee_change_notified", item)).isEqualTo(1);
        assertThat(events("service.catalog.fee_activate_failed", item)).isZero();

        assertThat(repository.promoteApprovedFeeDraft(item, from.minusDays(1))).isZero();
        assertThat(repository.promoteApprovedFeeDraft(item, from)).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT fee_version FROM service_catalog_items WHERE id = ?", Integer.class, item)).isEqualTo(2);
        assertThat(jdbc.queryForObject("SELECT mgmt_fee_value FROM service_catalog_items WHERE id = ?", Long.class, item)).isEqualTo(1500L);
    }

    private int events(String name, String item) {
        return jdbc.queryForObject("SELECT count(*) FROM audit_events WHERE event_name = ? AND business_id = ?", Integer.class, name, item);
    }

    private ResultActions postJson(String path, String body) throws Exception {
        return mockMvc.perform(post(path).with(master()).contentType(MediaType.APPLICATION_JSON).content(body));
    }

    private static String key() {
        return "c433-" + UUID.randomUUID();
    }

    private static RequestPostProcessor master() {
        AccessActor actor = new AccessActor(SessionIssuer.MASTER_USER_ID, SessionIssuer.MASTER_USERNAME, SessionIssuer.MASTER_ACCOUNT_TYPE,
                "platform-company", null, "active");
        return request -> {
            request.addHeader("X-Terminal-Type", "web");
            return authentication(new UsernamePasswordAuthenticationToken(actor, null,
                    List.of(new SimpleGrantedAuthority("ROLE_P0_STAFF")))).postProcessRequest(request);
        };
    }
}
