package com.complex.platform.ticketing;

// 文件版本：V0.01

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.authentication;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.complex.platform.access.AccessActor;
import com.complex.platform.auth.SessionIssuer;
import com.complex.platform.support.StaffRequestFixture;
import com.jayway.jsonpath.JsonPath;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.RequestPostProcessor;
import org.springframework.transaction.annotation.Transactional;

/**
 * 第十八批 DD 段第 456 条 456-R1（PGM:659「所有业务数据默认按项目隔离，普通岗位没有跨项目查看权」；PGM:682「外部审计/监管只能查看划定的范围与时间段」；
 * 第十八批裁决 71「既然是最高权限，不应该什么都能看到吗？」）：票务订单、已发放权益、核销记录三个后台清单，不挂商户的账号只列按入口权限码可触及综合体的记录
 * （订单按所属综合体，权益与核销按所属订单的综合体；订单没有综合体的不列）；商户账号照旧只列本商户的；平台管理员与最高权限不限。
 * 真库＋真实接口＋真实角色授权链，夹具随测试事务回滚。
 */
@SpringBootTest(properties = {
        "spring.datasource.url=${SETTLE_TEST_DB_URL:jdbc:postgresql://127.0.0.1:5432/complex_test}",
        "spring.datasource.username=complex",
        "spring.datasource.password=${COMPLEX_DATABASE_PASSWORD:complex_dev_pwd}"
})
@AutoConfigureMockMvc
@Transactional
class TicketListProjectScopeJdbcIntegrationTests {

    static {
        System.setProperty("java.awt.headless", "true");
    }

    private static final String ORDERS = "/api/v1/ticketing/orders";
    private static final String ENTITLEMENTS = "/api/v1/ticketing/issued-entitlements";
    private static final String VERIFICATIONS = "/api/v1/ticketing/verifications";
    private static final String[] CODES = {"ticket.order.read", "ticket.verify.view", "verification.view"};

    @Autowired private MockMvc mockMvc;
    @Autowired private JdbcTemplate jdbc;

    private final String s = String.valueOf(System.nanoTime());
    private final String p1 = "tlps_p1_" + s;
    private final String p2 = "tlps_p2_" + s;
    private final String m2 = "tlps_m2_" + s;
    private StaffRequestFixture staffs;
    private String order1;
    private String order2;
    private String orderNone;
    private String ent1;
    private String ent2;
    private String ver1;
    private String ver2;

    @BeforeEach
    void setUp() {
        for (String project : List.of(p1, p2)) {
            jdbc.update("INSERT INTO projects(id,venue_type,name,status,created_at,updated_at) VALUES(?,'complex','票务清单隔离综合体','active',now(),now())",
                    project);
        }
        jdbc.update("INSERT INTO merchants (id, merchant_name, merchant_type, project_id, status, created_at, updated_at) "
                + "VALUES (?, '票务清单隔离商户', 'amusement', ?, 'active', now(), now())", m2, p2);
        String type = "tt_tlps_" + s;
        jdbc.update("INSERT INTO ticket_types (id, ticket_name, base_calendar_price_mode, status, created_at, updated_at)"
                + " VALUES (?, '票务清单隔离门票', 'fixed', 'active', now(), now())", type);
        String template = "tpl_tlps_" + s;
        jdbc.update("INSERT INTO entitlement_templates (id, name, entitlement_type, default_total_times, default_value_cent, status, created_at, updated_at)"
                + " VALUES (?, '票务清单隔离入场', 'entry', 1, 0, 'active', now(), now())", template);
        jdbc.update("INSERT INTO terminal_devices (id, device_id, device_code, terminal_type, binding_scope, status, created_at, updated_at)"
                + " VALUES (?, ?, ?, 'kiosk', 'venue', 'bound', now(), now())", "dev_tlps_" + s, "dev_tlps_" + s, "dev_tlps_" + s);
        order1 = order("p1", type, p1, null);
        order2 = order("p2", type, p2, m2);
        orderNone = order("none", type, null, null);
        ent1 = entitlement("p1", type, order1, template, null);
        ent2 = entitlement("p2", type, order2, template, m2);
        ver1 = verification("p1", ent1, null);
        ver2 = verification("p2", ent2, m2);
        staffs = new StaffRequestFixture(jdbc);
    }

    @Test
    void projectStaffWithoutMerchantSeesOnlyRecordsOfReachableComplex() throws Exception {
        RequestPostProcessor staff = staffs.staff("usr_tlps_staff_" + s, "staff", p1, null, CODES);
        assertOnlyP1(staff);
        assertThat(ids(staff, ORDERS, "$.data.items[*].project_id")).containsOnly(p1);
    }

    @Test
    void externalAuditorSeesOnlyRecordsOfOwnComplex() throws Exception {
        assertOnlyP1(staffs.staff("usr_tlps_vendor_" + s, "outsourced_vendor", p1, null, CODES));
    }

    @Test
    void platformAdminAndMasterAuthoritySeeEveryComplexAndOrdersWithoutComplex() throws Exception {
        RequestPostProcessor admin = staffs.staff("usr_tlps_padm_" + s, "platform_admin", "platform-company", null, CODES);
        for (RequestPostProcessor who : List.of(admin, master())) {
            assertThat(ids(who, ORDERS, "$.data.items[*].id")).contains(order1, order2, orderNone);
            assertThat(ids(who, ENTITLEMENTS, "$.data.items[*].id")).contains(ent1, ent2);
            assertThat(ids(who, VERIFICATIONS, "$.data.items[*].id")).contains(ver1, ver2);
        }
    }

    @Test
    void merchantAccountStillSeesOnlyOwnMerchantRows() throws Exception {
        RequestPostProcessor merchant = staffs.staff("usr_tlps_m2_" + s, "staff", p2, m2, CODES);
        assertThat(ids(merchant, ORDERS, "$.data.items[*].id")).contains(order2).doesNotContain(order1, orderNone);
        assertThat(ids(merchant, ENTITLEMENTS, "$.data.items[*].id")).contains(ent2).doesNotContain(ent1);
        assertThat(ids(merchant, VERIFICATIONS, "$.data.items[*].id")).contains(ver2).doesNotContain(ver1);
    }

    /**
     * PGM:659「被分配了可跨项目角色的员工（含经岗位得到），在所分配的权限内可以查看、处理该角色可查看项目的数据。」
     * 「勾选全部项目的可以查看全部项目（含以后新建的项目），逐个勾选的只能查看被选中的项目」：平台公司名下、不挂商户的账号。
     */
    @Test
    void crossProjectRoleSeesEveryTickedComplexAndOnlyThose() throws Exception {
        RequestPostProcessor all = crossProjectStaff("usr_tlps_all_" + s, null);
        assertThat(ids(all, ORDERS, "$.data.items[*].id")).contains(order1, order2);
        assertThat(ids(all, ENTITLEMENTS, "$.data.items[*].id")).contains(ent1, ent2);
        assertThat(ids(all, VERIFICATIONS, "$.data.items[*].id")).contains(ver1, ver2);
        assertOnlyP1(crossProjectStaff("usr_tlps_onep1_" + s, p1));
    }

    // ---------- helpers ----------

    private void assertOnlyP1(RequestPostProcessor who) throws Exception {
        assertThat(ids(who, ORDERS, "$.data.items[*].id")).contains(order1).doesNotContain(order2, orderNone);
        assertThat(ids(who, ENTITLEMENTS, "$.data.items[*].id")).contains(ent1).doesNotContain(ent2);
        assertThat(ids(who, VERIFICATIONS, "$.data.items[*].id")).contains(ver1).doesNotContain(ver2);
    }

    /** 平台公司名下、不挂商户的账号，持可跨项目角色（三个查看码）：ticked 为空＝勾了「可以查看全部项目」，否则只勾该综合体。 */
    private RequestPostProcessor crossProjectStaff(String userId, String ticked) {
        RequestPostProcessor who = staffs.staff(userId, "staff", "platform-company", null, CODES);
        if (ticked == null) {
            jdbc.update("UPDATE roles SET view_all_projects = TRUE WHERE id = ?", "role_" + userId);
        } else {
            jdbc.update("INSERT INTO role_viewable_projects (role_id, viewable_id) VALUES (?, ?)", "role_" + userId, ticked);
        }
        return who;
    }

    private List<String> ids(RequestPostProcessor who, String url, String path) throws Exception {
        return JsonPath.read(mockMvc.perform(get(url).with(who)).andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString(), path);
    }

    private String order(String tag, String type, String project, String merchant) {
        String id = "to_tlps_" + tag + "_" + s;
        jdbc.update("INSERT INTO ticket_orders (id, order_no, ticket_type_id, quantity, sales_channel, amount_cent, pay_status, issue_status, status,"
                + " created_at, updated_at, merchant_id, bar_id, project_id) VALUES (?, ?, ?, 1, 'web', 8800, 'paid', 'issued', 'created',"
                + " now(), now(), ?, NULL, ?)", id, "TLPS-" + id, type, merchant, project);
        return id;
    }

    private String entitlement(String tag, String type, String order, String template, String merchant) {
        String id = "ie_tlps_" + tag + "_" + s;
        jdbc.update("INSERT INTO issued_entitlements (id, ticket_type_id, order_id, entitlement_template_id, entitlement_code, entitlement_type,"
                + " merchant_id, total_times, used_times, status, valid_from, valid_to, created_at, updated_at)"
                + " VALUES (?, ?, ?, ?, ?, 'entry', ?, 1, 0, 'active', now(), CAST('2099-12-31 00:00:00+08' AS timestamptz), now(), now())",
                id, type, order, template, "CE-" + id, merchant);
        return id;
    }

    private String verification(String tag, String entitlement, String merchant) {
        String id = "v_tlps_" + tag + "_" + s;
        jdbc.update("INSERT INTO ticket_verifications (id, verification_no, entitlement_id, entitlement_code, credential_type,"
                + " credential_payload, device_id, point_id, status, source_type, created_at, verified_people, merchant_id)"
                + " VALUES (?, ?, ?, ?, 'qr', 'x', ?, 'gate', 'success', 'admin', now(), 1, ?)",
                id, "VN-" + id, entitlement, "CE-" + entitlement, "dev_tlps_" + s, merchant);
        return id;
    }

    /** 最高权限本人（保留超管账号，组织 platform-company、无商户），经后台 Web 终端。 */
    private RequestPostProcessor master() {
        AccessActor actor = new AccessActor(SessionIssuer.MASTER_USER_ID, SessionIssuer.MASTER_USERNAME,
                SessionIssuer.MASTER_ACCOUNT_TYPE, "platform-company", null, "active");
        return request -> {
            request.addHeader("X-Terminal-Type", "web");
            return authentication(new UsernamePasswordAuthenticationToken(actor, null,
                    List.of(new SimpleGrantedAuthority("ROLE_P0_STAFF")))).postProcessRequest(request);
        };
    }
}
