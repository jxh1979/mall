package com.complex.platform.merchantservice;

// 文件版本：V0.01

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.complex.platform.support.InternalPayDayFixtures;
import com.complex.platform.support.WebLoginFixture;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.HashMap;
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
import org.springframework.test.web.servlet.request.RequestPostProcessor;
import org.springframework.transaction.annotation.Transactional;

/**
 * 第十八批 EP 段第 664 条（操作员看-45「允许外包账户看、处理派给自己的商户工单」；PGM:681「外包/服务商人员……只能处理被指派的工单……
 * 也不能跨出本综合体；……能做什么由管理员分配。」；BSM:1386「工单由客户关怀部负责处理」「保洁等无争议类由处理人完成即结束」）：
 * 从平台管理员给维保账号套外包模板起，到派单、外包查看与处理，全走 prod 档网页登录与真实接口。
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
class MerchantWorkOrderVendorProdHttpTests {

    private static final String BASE = "/api/v1/merchant-service/work-orders";

    @DynamicPropertySource
    static void masterPublicKey(DynamicPropertyRegistry registry) {
        WebLoginFixture.masterPublicKey(registry);
    }

    @Autowired private MockMvc mockMvc;
    @Autowired private ObjectMapper json;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private MerchantServiceService service;

    private final String s = String.valueOf(System.nanoTime());
    private final String projectA = "prj_vna_" + s;
    private final String projectB = "prj_vnb_" + s;
    private final String merchant = "m_vnd_" + s;
    private final String care = "usr_care_" + s;
    private final String vendor = "usr_vnd_" + s;
    private final String vendorB = "usr_vndb_" + s;
    private final String vendorBare = "usr_vndc_" + s;
    private WebLoginFixture web;
    private RequestPostProcessor careLogin;
    private RequestPostProcessor shopLogin;
    private int seq;

    @BeforeEach
    void setup() throws Exception {
        for (String project : List.of(projectA, projectB)) {
            jdbc.update("INSERT INTO projects(id,venue_type,name,status,created_at,updated_at) VALUES(?,'complex',?,'active',now(),now())",
                    project, "外包处理商户工单测试项目" + s + (project.equals(projectA) ? "1" : "2"));
        }
        jdbc.update("INSERT INTO merchants(id,merchant_name,merchant_type,project_id,status,created_at,updated_at)"
                + " VALUES(?,?,'retail',?,'active',now(),now())", merchant, "外包处理商户工单测试商户" + s, projectA);
        web = new WebLoginFixture(mockMvc, jdbc);
        careLogin = web.staff(care, "staff", projectA, null, "merchant.service_work_order.view", "merchant.service_work_order.assign",
                "merchant.service_work_order.process", "merchant.service_work_order.close");
        jdbc.update("INSERT INTO staff_profiles (id, project_id, user_id, name, registration_status, status, created_at, updated_at)"
                + " VALUES (?, ?, ?, '关怀部员工', 'approved', 'active', now(), now())", "stf_" + care, projectA, care);
        shopLogin = web.staff("usr_shop_" + s, "staff", projectA, merchant, "merchant.service_work_order.create");
        web.staff(vendor, "outsourced_vendor", projectA, null);
        web.staff(vendorB, "outsourced_vendor", projectB, null);
        web.staff(vendorBare, "outsourced_vendor", projectA, null);
    }

    /** 664-R1：平台管理员套外包模板 200；本综合体、有码的维保账号出现在候选里并标外包、能被派单；别的综合体的、没有码的都不行。 */
    @Test
    void templateMakesTheVendorAssignableWithinItsComplex() throws Exception {
        applyTemplate();
        String order = createOrder("repair");
        JsonNode candidates = data(mockMvc.perform(get(BASE + "/" + order + "/owner-candidates").with(careLogin)).andExpect(status().isOk()));
        Map<String, JsonNode> byUser = new HashMap<>();
        candidates.forEach(candidate -> byUser.put(candidate.path("user_id").asText(), candidate));
        assertThat(byUser).containsOnlyKeys(care, vendor);
        assertThat(byUser.get(vendor).path("outsourced").asBoolean()).isTrue();
        assertThat(byUser.get(vendor).path("staff_name").asText("")).isEmpty();
        assertThat(byUser.get(care).path("outsourced").isBoolean()).isTrue();
        assertThat(byUser.get(care).path("outsourced").asBoolean()).isFalse();

        for (String refused : List.of(vendorB, vendorBare)) {
            assign(order, refused).andExpect(status().isBadRequest()).andExpect(jsonPath("$.detail_code").value("WORK_ORDER_OWNER_INVALID"));
        }
        assign(order, vendor).andExpect(status().isOk()).andExpect(jsonPath("$.data.owner_user_id").value(vendor));
    }

    /** 664-R1：超时通知照旧只发持派单码的平台员工，套了外包模板、另分到派单码的外包也不在内。 */
    @Test
    void overdueNoticeNeverGoesToTheVendor() throws Exception {
        applyTemplate();
        grant(vendor, "merchant.service_work_order.assign");
        String order = createOrder("repair");
        jdbc.update("UPDATE merchant_service_work_orders SET due_at = TIMESTAMPTZ '2026-06-01 00:00:00+00' WHERE id = ?", order);
        service.escalateOverdueWorkOrders(Instant.parse("2026-06-02T00:00:00Z"));
        assertThat(jdbc.queryForList("SELECT staff_profile_id FROM employee_notices WHERE title LIKE ?", String.class, "商户工单超时：%" + s))
                .containsExactly("stf_" + care);
    }

    /** 664-R2：只列派给自己的；对自己的单转处理中、已处理，状态与动作人正确；别人名下的 403。 */
    @Test
    void vendorSeesAndHandlesOnlyItsOwnOrders() throws Exception {
        RequestPostProcessor who = dispatchedVendor();
        String first = assignedTo("repair", vendor);
        String second = assignedTo("complaint", vendor);
        String other = assignedTo("repair", care);

        JsonNode mine = data(mockMvc.perform(get(BASE + "/assigned-to-me").with(who)).andExpect(status().isOk()));
        assertThat(mine.path("items").findValuesAsText("id")).containsExactlyInAnyOrder(first, second);

        act(who, first, "processing").andExpect(status().isOk()).andExpect(jsonPath("$.data.status").value("processing"));
        act(who, first, "resolved").andExpect(status().isOk()).andExpect(jsonPath("$.data.status").value("resolved"));
        assertThat(jdbc.queryForList("SELECT to_status FROM merchant_service_work_order_actions WHERE work_order_id = ? AND operator_user_id = ?",
                String.class, first, vendor)).containsExactlyInAnyOrder("processing", "resolved");
        act(who, other, "processing").andExpect(status().isForbidden()).andExpect(jsonPath("$.detail_code").value("FORBIDDEN"));
        assertThat(orderStatus(other)).isEqualTo("assigned");
    }

    /** 664-R2：全量列表、关单、取消、用料仍只归平台员工——外包账号即便另分到这些码也 403。 */
    @Test
    void otherEntrancesStayClosedToTheVendor() throws Exception {
        grant(vendor, "merchant.service_work_order.view", "merchant.service_work_order.process", "merchant.service_work_order.close");
        RequestPostProcessor who = dispatchedVendor();
        String order = assignedTo("repair", vendor);
        mockMvc.perform(get(BASE).with(who)).andExpect(status().isForbidden());
        mockMvc.perform(get(BASE + "/" + order + "/materials").with(who)).andExpect(status().isForbidden());
        send(who, order, "staff-cancel", Map.of("reason", "误提")).andExpect(status().isForbidden());
        act(who, order, "resolved").andExpect(status().isOk());
        send(who, order, "close", Map.of("resolution", "已修好")).andExpect(status().isForbidden());
        assertThat(orderStatus(order)).isEqualTo("resolved");
    }

    /** 664-R2：保洁由外包办完即关闭；员工先登记用料并标商户承担的，办完照常生成一笔应收，落在该商户与综合体。 */
    @Test
    void cleaningClosesWhenTheVendorFinishesAndPostsTheMaterialReceivable() throws Exception {
        String item = "item_vnd_" + s;
        String location = "loc_vnd_" + s;
        InternalPayDayFixtures.seed(jdbc);
        jdbc.update("INSERT INTO warehouses(id,project_id,warehouse_type,name,status) VALUES(?,?,'main','工程配件库','active')", "wh_vnd_" + s, projectA);
        jdbc.update("INSERT INTO inventory_items(id,item_name,item_type,unit,status,created_at,updated_at)"
                + " VALUES(?,'清洁剂','material','瓶','active',now(),now())", item);
        jdbc.update("""
                INSERT INTO inventory_stock_balances(id,item_id,location_id,quantity,reserved_quantity,available_quantity,project_id,warehouse_id,updated_at)
                VALUES(?,?,?,4,0,4,?,?,now())""", "bal_vnd_" + s, item, location, projectA, "wh_vnd_" + s);
        jdbc.update("""
                INSERT INTO inventory_item_cost_state(item_id,merchant_id,on_hand_quantity,total_cost_cent,avg_unit_cost_cent,has_cost_basis)
                VALUES(?,NULL,4,600,150,TRUE)""", item);
        RequestPostProcessor who = dispatchedVendor();
        String plain = assignedTo("cleaning", vendor);
        String charged = assignedTo("cleaning", vendor);
        send(careLogin, charged, "materials", Map.of("location_id", location, "item_id", item, "quantity", 1)).andExpect(status().isOk());
        send(careLogin, charged, "cost-bearer", Map.of("cost_bearer", "merchant")).andExpect(status().isOk());

        act(who, plain, "resolved").andExpect(status().isOk()).andExpect(jsonPath("$.data.status").value("closed"));
        act(who, charged, "resolved").andExpect(status().isOk()).andExpect(jsonPath("$.data.status").value("closed"));
        assertThat(jdbc.queryForList("SELECT counterparty_id, project_id, amount_cent FROM ar_ap_items"
                + " WHERE source_type = 'work_order_material' AND source_id IN (?, ?)", plain, charged))
                .singleElement().satisfies(row -> assertThat(row).containsEntry("counterparty_id", merchant)
                        .containsEntry("project_id", projectA).containsEntry("amount_cent", 150L));
    }

    /** 664-R2（PGM:681「也不能跨出本综合体」）：账号改到别的综合体后，原来名下的单不再列出、不能处理。 */
    @Test
    void vendorMovedToAnotherComplexLosesItsOldOrders() throws Exception {
        dispatchedVendor();
        String order = assignedTo("repair", vendor);
        jdbc.update("UPDATE access_users SET organization_id = ? WHERE id = ?", projectB, vendor);
        RequestPostProcessor who = web.staff(vendor, "outsourced_vendor", projectB, null);
        mockMvc.perform(get(BASE + "/assigned-to-me").with(who)).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.items").isEmpty()).andExpect(jsonPath("$.data.total").value(0));
        act(who, order, "processing").andExpect(status().isForbidden()).andExpect(jsonPath("$.detail_code").value("FORBIDDEN"));
        assertThat(orderStatus(order)).isEqualTo("assigned");
    }

    /** 664-R2（PGM:681「查看下属工作完成情况」）：机构管理员看的下属工单数含派给下属的商户工单，办完（待关闭、已关闭）算完成；别的综合体的不算。 */
    @Test
    void partnerAdminSeesMerchantOrdersInSubordinateCompletion() throws Exception {
        String org = "epo_vnd_" + s;
        String orgAdmin = "usr_vadm_" + s;
        jdbc.update("INSERT INTO external_partner_orgs (id, project_id, org_name, org_category, created_at, updated_at)"
                + " VALUES (?, ?, '维保机构', 'facility_maintenance', now(), now())", org, projectA);
        RequestPostProcessor who = dispatchedVendor();
        act(who, assignedTo("repair", vendor), "resolved").andExpect(status().isOk());
        act(who, assignedTo("cleaning", vendor), "resolved").andExpect(jsonPath("$.data.status").value("closed"));
        assignedTo("repair", vendor);
        RequestPostProcessor admin = web.staff(orgAdmin, "outsourced_vendor", projectA, null, "partner.subordinate.view");
        jdbc.update("UPDATE access_users SET partner_org_id = ? WHERE id IN (?, ?)", org, vendor, orgAdmin);
        String row = "$.data.items[?(@.subordinate_id == '" + vendor + "')]";
        mockMvc.perform(get("/api/v1/partner/subordinates/completion").with(admin)).andExpect(status().isOk())
                .andExpect(jsonPath(row + ".work_order_total").value(3)).andExpect(jsonPath(row + ".work_order_completed").value(2));

        jdbc.update("UPDATE external_partner_orgs SET project_id = ? WHERE id = ?", projectB, org);
        mockMvc.perform(get("/api/v1/partner/subordinates/completion").with(admin)).andExpect(jsonPath(row + ".work_order_total").value(0));
    }

    /** 平台管理员给本综合体与别的综合体的维保账号各套一份外包维保模板。 */
    private void applyTemplate() throws Exception {
        RequestPostProcessor admin = web.staff("usr_adm_" + s, "platform_admin", projectA, null, "access.permission_template.apply");
        mockMvc.perform(post("/api/v1/access/permission-templates/tpl_outsourced_facility/apply").with(admin)
                .contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsString(Map.of("idempotency_key", key("tpl"),
                        "target_user_ids", List.of(vendor, vendorB))))).andExpect(status().isOk());
    }

    private RequestPostProcessor dispatchedVendor() throws Exception {
        applyTemplate();
        return web.staff(vendor, "outsourced_vendor", projectA, null);
    }

    private void grant(String userId, String... codes) {
        for (String code : codes) {
            jdbc.update("INSERT INTO role_permissions (role_id, permission_code) VALUES (?, ?)", "role_" + userId, code);
        }
    }

    /** 商户提单，返回工单编号。 */
    private String createOrder(String type) throws Exception {
        return data(mockMvc.perform(post(BASE).with(shopLogin).contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsString(Map.of(
                "idempotency_key", key("new"), "work_order_type", type, "priority", "high", "title", "店内报事" + s,
                "description", "店内洗手池需要处理", "reported_channel", "merchant_portal")))).andExpect(status().isOk())).path("id").asText();
    }

    private String assignedTo(String type, String owner) throws Exception {
        String order = createOrder(type);
        assign(order, owner).andExpect(status().isOk());
        return order;
    }

    private ResultActions assign(String order, String owner) throws Exception {
        return send(careLogin, order, "assign", Map.of("operator_note", "派单", "owner_department", "工程部", "owner_user_id", owner));
    }

    private ResultActions act(RequestPostProcessor who, String order, String target) throws Exception {
        return send(who, order, "actions", Map.of("operator_note", "已到场处理", "target_status", target));
    }

    private ResultActions send(RequestPostProcessor who, String order, String action, Map<String, Object> body) throws Exception {
        Map<String, Object> request = new HashMap<>(body);
        request.put("idempotency_key", key(action));
        return mockMvc.perform(post(BASE + "/" + order + "/" + action).with(who).contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(request)));
    }

    private JsonNode data(ResultActions result) throws Exception {
        return json.readTree(result.andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8)).path("data");
    }

    private String orderStatus(String order) {
        return jdbc.queryForObject("SELECT status FROM merchant_service_work_orders WHERE id = ?", String.class, order);
    }

    private String key(String tag) {
        return "vnd-" + tag + "-" + s + "-" + (++seq);
    }
}
