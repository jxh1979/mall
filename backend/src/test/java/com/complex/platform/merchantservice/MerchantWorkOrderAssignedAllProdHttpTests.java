package com.complex.platform.merchantservice;

// 文件版本：V0.01

import static org.hamcrest.Matchers.hasItem;
import static org.hamcrest.Matchers.not;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.complex.platform.support.WebLoginFixture;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.RequestPostProcessor;
import org.springframework.transaction.annotation.Transactional;

/**
 * 第十八批 EP 段第 480 条 480-R1（BSM:1467「我的工单：只看派给自己的工单和处理进度。」；裁决 98「不设条数上限、不静默截断」）：
 * 员工手机「我的工单」同时取的两个接口（商户服务工单、物业工单）都给本人的全部工单，总数为实际条数。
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
class MerchantWorkOrderAssignedAllProdHttpTests {

    @DynamicPropertySource
    static void masterPublicKey(DynamicPropertyRegistry registry) {
        WebLoginFixture.masterPublicKey(registry);
    }

    @Autowired private MockMvc mockMvc;
    @Autowired private JdbcTemplate jdbc;

    private final String s = String.valueOf(System.nanoTime());
    private final String project = "prj_mine_" + s;
    private final String merchant = "m_mine_" + s;
    private final String handler = "usr_mine_" + s;
    private RequestPostProcessor session;

    @BeforeEach
    void setup() throws Exception {
        jdbc.update("INSERT INTO projects(id,venue_type,name,status,created_at,updated_at) VALUES(?,'complex',?,'active',now(),now())",
                project, "我的工单测试项目" + s);
        jdbc.update("INSERT INTO merchants(id,merchant_name,merchant_type,project_id,status,created_at,updated_at)"
                + " VALUES(?,?,'retail',?,'active',now(),now())", merchant, "我的工单测试商户" + s, project);
        session = new WebLoginFixture(mockMvc, jdbc).staff(handler, "staff", project, null,
                "merchant.service_work_order.process", "facility.work_order.view_assigned");
    }

    /** 201 张派给本人（编号 1 最早，处理中与已关闭相间），另有 1 张派给别人。 */
    @Test
    void merchantWorkOrdersAssignedToMeAreAllListed() throws Exception {
        merchantOrders("mine", handler, 201);
        merchantOrders("else", "usr_else_" + s, 1);
        expectAll("/api/v1/merchant-service/work-orders/assigned-to-me");
    }

    @Test
    void facilityWorkOrdersAssignedToMeAreAllListed() throws Exception {
        facilityOrders("mine", handler, 201);
        facilityOrders("else", "usr_else_" + s, 1);
        expectAll("/api/v1/facility/work-orders/assigned-to-me");
    }

    private void expectAll(String path) throws Exception {
        mockMvc.perform(get(path).with(session)).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.items.length()").value(201))
                .andExpect(jsonPath("$.data.total").value(201))
                .andExpect(jsonPath("$.data.page").value(1))
                .andExpect(jsonPath("$.data.page_size").value(201))
                .andExpect(jsonPath("$.data.items[*].id").value(hasItem("mine_1_" + s)))
                .andExpect(jsonPath("$.data.items[*].id").value(not(hasItem("else_1_" + s))));
    }

    private void merchantOrders(String tag, String owner, int count) {
        jdbc.update("""
                INSERT INTO merchant_service_work_orders (id, merchant_id, work_order_type, priority, status, title, description,
                        reported_by_user_id, reported_channel, owner_department, owner_user_id, created_at, updated_at)
                SELECT ? || '_' || n || '_' || ?, ?, 'repair', 'medium', CASE WHEN n % 2 = 0 THEN 'closed' ELSE 'processing' END,
                       '水龙头漏水' || n, '店内洗手池水龙头漏水', 'usr_shop', 'merchant_portal', '工程部', ?,
                       TIMESTAMPTZ '2026-06-01 00:00:00+00' + n * interval '1 hour', TIMESTAMPTZ '2026-06-01 00:00:00+00' + n * interval '1 hour'
                  FROM generate_series(1, ?) n""", tag, s, merchant, owner, count);
    }

    private void facilityOrders(String tag, String assignee, int count) {
        jdbc.update("""
                INSERT INTO facility_work_orders (id, code, work_order_type, priority, status, title, source, assignee_id, project_id,
                        created_at, updated_at)
                SELECT ? || '_' || n || '_' || ?, ? || '-' || n || '-' || ?, 'cleaning', 'normal',
                       CASE WHEN n % 2 = 0 THEN 'closed' ELSE 'processing' END, '走廊保洁' || n, 'platform', ?, ?,
                       TIMESTAMPTZ '2026-06-01 00:00:00+00' + n * interval '1 hour', TIMESTAMPTZ '2026-06-01 00:00:00+00' + n * interval '1 hour'
                  FROM generate_series(1, ?) n""", tag, s, tag, s, assignee, project, count);
    }
}
