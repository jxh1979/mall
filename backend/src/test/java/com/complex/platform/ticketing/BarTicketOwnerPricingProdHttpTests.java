package com.complex.platform.ticketing;

// 文件版本：V0.01

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;

import com.complex.platform.support.WebLoginFixture;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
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
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.request.RequestPostProcessor;
import org.springframework.transaction.annotation.Transactional;

/**
 * 第 1215 条 1215-R1（BSM:791、ENUM:32「票价由该酒吧的老板改动：有主理人的为主理人；租赁经营的为承租老板，由其自行定价，平台不干预；完全自营的，由娱乐平台公司指定的
 * 自营门店负责人改动。除租赁经营的以外，娱乐平台公司也可以改动，并可以从新建一直代办到上架。派驻人员和店内其他人员不得改动」；规矩 118，取代规矩 58）：真实网页登录与授权链。
 * 四家酒吧：联营有主理人、租赁、自营、联营没方案。
 */
@AutoConfigureMockMvc
@ActiveProfiles("prod")
@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:postgresql://127.0.0.1:5432/complex_test",
        "spring.datasource.username=complex",
        "spring.datasource.password=${COMPLEX_DATABASE_PASSWORD:complex_dev_pwd}",
        "complex.database.credential-separation.enforced=false",
        "ticket.credential.signing.secret=prod-test-ticket-signing-secret-32-bytes-minimum",
        "bar.invitation.signing.secret=prod-test-bar-invitation-signing-secret-32-bytes-minimum",
        "compliance.wecom.webhook.signing.secret=prod-test-wecom-webhook-signing-secret-32-bytes-minimum",
        "keyvault.keys.pii=prod-test-pii-keyvault-secret-32-bytes-minimum",
        "keyvault.keys.pii-index=prod-test-pii-index-blind-secret-32-bytes-minimum"
})
@Transactional
class BarTicketOwnerPricingProdHttpTests {

    private static final String TYPES = "/api/v1/ticketing/ticket-types";
    private static final String PRICING_DENIED = "TICKET_TYPE_SCOPE_FORBIDDEN|单一酒吧门票的票价由本店老板改：有主理人的是主理人，租赁的是承租老板，"
            + "自营的是指定的门店负责人；租赁店以外，娱乐平台公司也可以改";
    private static final String HANDLING_DENIED = "TICKET_TYPE_SCOPE_FORBIDDEN|单一酒吧门票由本店办理；租赁店以外，娱乐平台公司也可以办理";
    private static final String[] PERMISSIONS = {"ticket.product.manage", "ticket.product.view", "ticket.price_variant.manage",
            "ticket.dynamic_pricing.manage", "ticket.dynamic_pricing.publish", "ticket.entitlement.manage"};

    @Autowired private MockMvc mvc;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private ObjectMapper json;

    private final String s = String.valueOf(System.nanoTime());
    private final String project = "prj_btop_" + s;
    /** 酒吧编号 → 已配好本店有价入场的门票草稿。 */
    private final Map<String, String> tickets = new LinkedHashMap<>();
    private String planned;
    private String leased;
    private String selfOperated;
    private String joint;
    private WebLoginFixture web;
    private RequestPostProcessor admin;
    private RequestPostProcessor ent;
    private RequestPostProcessor principal;
    private RequestPostProcessor tenant;
    private int seq;

    @DynamicPropertySource
    static void masterPublicKey(DynamicPropertyRegistry registry) {
        WebLoginFixture.masterPublicKey(registry);
    }

    @BeforeEach
    void seed() throws Exception {
        jdbc.update("INSERT INTO projects (id, venue_type, name, status, created_at, updated_at) VALUES (?, 'complex', ?, 'active', now(), now())",
                project, "老板定价综合体" + s);
        web = new WebLoginFixture(mvc, jdbc);
        admin = web.staff("usr_btop_admin_" + s, "platform_admin", project, null, PERMISSIONS);
        planned = bar("plan", "joint_operation");
        leased = bar("lease", "lease");
        selfOperated = bar("self", "self_operated");
        joint = bar("joint", "joint_operation");
        ent = web.staff("usr_btop_ent_" + s, "staff", "be_ent_platform", null, PERMISSIONS);
        // 主理人本人不挂商户号；酒吧档案里另留着旧的老板账号。
        principal = web.staff("usr_btop_principal_" + s, "staff", project, null, PERMISSIONS);
        jdbc.update("INSERT INTO dividend_plans (id, merchant_id, principal_user_id, principal_name, status, payout_pay_slot, effective_from)"
                + " VALUES (?, ?, ?, '主理人', 'active', 1, DATE '2000-01-01')", "divp_btop_" + s, planned, "usr_btop_principal_" + s);
        tenant = owner("tenant", leased);
    }

    /** ①～⑤⑦：谁能改哪家店的票价，逐店实点；定价范围接口列出的酒吧与实际点按结果一致。 */
    @Test
    void eachBarsOwnerSetsThePriceAndThePricingScopeSaysTheSame() throws Exception {
        String dispatchedId = "usr_btop_disp_" + s;
        RequestPostProcessor dispatched = web.staff(dispatchedId, "staff", "be_ent_platform", null, PERMISSIONS);
        jdbc.update("INSERT INTO staff_dispatch_records (id, user_id, company_id, merchant_id, project_id, start_date, status, created_at)"
                + " VALUES (?, ?, 'be_ent_platform', ?, ?, DATE '2024-11-01', 'active', now())", "dsp_btop_" + s, dispatchedId, selfOperated, project);
        Map<String, RequestPostProcessor> people = new LinkedHashMap<>();
        people.put("主理人", principal);
        people.put("有主理人的店档案里的老板账号", owner("oldowner", planned));
        people.put("承租老板", tenant);
        people.put("自营店指定的门店负责人", owner("manager", selfOperated));
        people.put("自营店店长", web.staff("usr_btop_keeper_" + s, "staff", project, selfOperated, PERMISSIONS));
        people.put("没方案的联营店老板账号", owner("jointowner", joint));
        people.put("派驻在自营店的人员", dispatched);
        people.put("娱乐平台公司", ent);

        Map<String, List<String>> priced = new LinkedHashMap<>();
        Map<String, List<String>> scoped = new LinkedHashMap<>();
        for (Map.Entry<String, RequestPostProcessor> person : people.entrySet()) {
            List<String> ok = new ArrayList<>();
            for (Map.Entry<String, String> ticket : tickets.entrySet()) {
                String result = reprice(person.getValue(), ticket.getValue());
                assertThat(result).as(person.getKey()).isIn("200", PRICING_DENIED);
                if ("200".equals(result)) {
                    ok.add(ticket.getKey());
                }
            }
            priced.put(person.getKey(), ok);
            scoped.put(person.getKey(), scopedBars(person.getValue()));
        }

        Map<String, List<String>> expected = new LinkedHashMap<>();
        expected.put("主理人", List.of(planned));
        expected.put("有主理人的店档案里的老板账号", List.of());
        expected.put("承租老板", List.of(leased));
        expected.put("自营店指定的门店负责人", List.of(selfOperated));
        expected.put("自营店店长", List.of());
        expected.put("没方案的联营店老板账号", List.of(joint));
        expected.put("派驻在自营店的人员", List.of());
        expected.put("娱乐平台公司", List.of(planned, selfOperated, joint));
        assertThat(priced).isEqualTo(expected);
        assertThat(scoped).as("定价范围接口").isEqualTo(expected);
    }

    /** ②（规矩 118「租赁的商户我们不管，他怎么定价或者相关的东西我们都不管」）：租赁店的票，娱乐平台公司一样都不能办；承租老板从新建办到上架；平台管理员、最高权限照旧。 */
    @Test
    void entertainmentCompanyCannotTouchALeasedBarsTicket() throws Exception {
        String ticket = tickets.get(leased);
        String priceRule = id(send(admin, post("/api/v1/ticketing/price-rules"), priceRule(ticket)));
        String dynamicRule = id(send(admin, post("/api/v1/ticketing/dynamic-pricing-rules"), dynamicRule(ticket)));
        String template = template(leased);

        assertThat(outcome(create(ent, leased))).as("新建").isEqualTo(PRICING_DENIED);
        assertThat(reprice(ent, ticket)).as("改价").isEqualTo(PRICING_DENIED);
        assertThat(outcome(send(ent, post("/api/v1/ticketing/price-rules"), priceRule(ticket)))).as("新建派生价").isEqualTo(PRICING_DENIED);
        for (String action : List.of("archive", "unarchive", "delete-request")) {
            assertThat(outcome(send(ent, post("/api/v1/ticketing/price-rules/" + priceRule + "/" + action), Map.of("reason", "这档价先不卖"))))
                    .as("派生价" + action).isEqualTo(PRICING_DENIED);
        }
        assertThat(outcome(send(ent, post("/api/v1/ticketing/dynamic-pricing-rules"), dynamicRule(ticket)))).as("新建动态价").isEqualTo(PRICING_DENIED);
        assertThat(outcome(send(ent, post("/api/v1/ticketing/dynamic-pricing-rules/" + dynamicRule + "/publish"), Map.of("reason", "旺季调价"))))
                .as("发布动态价").isEqualTo(PRICING_DENIED);
        assertThat(outcome(bind(ent, ticket, template))).as("配权益").isEqualTo(HANDLING_DENIED);
        assertThat(outcome(saleSettings(ent, ticket))).as("售卖设置").isEqualTo(HANDLING_DENIED);
        assertThat(outcome(publish(ent, ticket))).as("上架").isEqualTo(HANDLING_DENIED);
        assertThat(outcome(send(ent, post(TYPES + "/" + ticket + "/archive"), Map.of("reason", "这张票先不卖")))).as("存档").isEqualTo(HANDLING_DENIED);

        serviceFee(leased);
        String own = id(create(tenant, leased));
        assertThat(outcome(bind(tenant, own, template))).isEqualTo("200");
        assertThat(outcome(publish(tenant, own))).as("承租老板上架").isEqualTo("200");
        assertThat(reprice(admin, ticket)).isEqualTo("200");
        assertThat(outcome(saleSettings(admin, ticket))).isEqualTo("200");
        RequestPostProcessor master = web.master();
        assertThat(reprice(master, ticket)).isEqualTo("200");
        assertThat(outcome(saleSettings(master, ticket))).isEqualTo("200");
    }

    /** 酒吧先存档、名下的票后清：娱乐平台公司的人照旧能存档剩下的票，定价范围同样还列着这家；存档的租赁店仍不列。 */
    @Test
    void anArchivedBarsTicketsCanStillBeHandled() throws Exception {
        jdbc.update("UPDATE merchants SET archived_at = now() WHERE id IN (?, ?)", selfOperated, leased);
        assertThat(outcome(send(ent, post(TYPES + "/" + tickets.get(selfOperated) + "/archive"), Map.of("reason", "店已关，票下架")))).isEqualTo("200");
        assertThat(scopedBars(ent)).containsExactly(planned, selfOperated, joint);
    }

    /** 不挂商户号的主理人能把自己店的票从新建一直办到上架（BSM:791「票价由该酒吧的老板改动」），别家的照旧不行。 */
    @Test
    void principalWithoutAMerchantNumberHandlesHisTicketThroughToPublish() throws Exception {
        serviceFee(planned);
        String own = id(create(principal, planned));
        assertThat(outcome(bind(principal, own, template(planned)))).isEqualTo("200");
        assertThat(outcome(publish(principal, own))).isEqualTo("200");
        assertThat(outcome(saleSettings(principal, own))).isEqualTo("200");
        assertThat(outcome(saleSettings(principal, tickets.get(joint)))).isEqualTo(HANDLING_DENIED);
    }

    /** ⑥：老板账号换到别的店以后，档案里虽然还写着他，也不能再改原来那家的票价。 */
    @Test
    void anOwnerAccountMovedToAnotherShopLosesThePrice() throws Exception {
        assertThat(reprice(tenant, tickets.get(leased))).isEqualTo("200");
        jdbc.update("UPDATE access_users SET merchant_id = ? WHERE id = ?", joint, "usr_btop_tenant_" + s);
        tenant = web.staff("usr_btop_tenant_" + s, "staff", project, joint, PERMISSIONS);
        assertThat(reprice(tenant, tickets.get(leased))).isEqualTo(PRICING_DENIED);
    }

    /** 定价范围接口列出的本类酒吧。 */
    private List<String> scopedBars(RequestPostProcessor who) throws Exception {
        List<String> listed = new ArrayList<>();
        json.readTree(mvc.perform(get("/api/v1/ticketing/pricing-scope").with(who)).andReturn().getResponse().getContentAsByteArray())
                .at("/data/bar_ids").forEach(bar -> listed.add(bar.asText()));
        return tickets.keySet().stream().filter(listed::contains).toList();
    }

    private String bar(String tag, String cooperationForm) throws Exception {
        String id = "bar_btop_" + tag + "_" + s;
        jdbc.update("INSERT INTO merchants (id, merchant_name, merchant_type, status, project_id, cooperation_form, created_at, updated_at)"
                + " VALUES (?, ?, 'bar', 'active', ?, ?, now(), now())", id, "老板定价酒吧" + s, project, cooperationForm);
        String ticket = id(create(admin, id));
        assertThat(outcome(bind(admin, ticket, template(id)))).isEqualTo("200");
        tickets.put(id, ticket);
        return id;
    }

    /** 挂在该店、写进商户档案「老板账号」的账号。 */
    private RequestPostProcessor owner(String tag, String bar) throws Exception {
        RequestPostProcessor account = web.staff("usr_btop_" + tag + "_" + s, "staff", project, bar, PERMISSIONS);
        jdbc.update("UPDATE merchants SET owner_user_id = ? WHERE id = ?", "usr_btop_" + tag + "_" + s, bar);
        return account;
    }

    /** 294-R1 发布闸：本综合体本酒吧已转正的综合服务费。 */
    private void serviceFee(String bar) {
        jdbc.update("INSERT INTO comprehensive_service_fee_configs (id, project_id, merchant_id, fee_bps, status, is_draft)"
                + " VALUES (?, ?, ?, 500, 'active', FALSE)", "csfc_btop_" + s, project, bar);
    }

    private MockHttpServletResponse create(RequestPostProcessor who, String bar) throws Exception {
        return send(who, post(TYPES), Map.of("ticket_name", "老板定价票" + (++seq) + s, "base_calendar_price_mode", "weekday_weekend_holiday",
                "weekday_price_cent", 5000, "weekend_price_cent", 5000, "holiday_price_cent", 5000, "stock_required", false, "bar_id", bar));
    }

    private String template(String bar) throws Exception {
        return id(send(admin, post("/api/v1/ticketing/entitlement-templates"), Map.of("name", "老板定价入场" + (++seq) + s, "entitlement_type", "entry",
                "default_total_times", 1, "default_value_cent", 0, "status", "active", "merchant_id", bar)));
    }

    private MockHttpServletResponse bind(RequestPostProcessor who, String ticket, String template) throws Exception {
        return send(who, post(TYPES + "/" + ticket + "/entitlements"), Map.of("entitlement_template_id", template, "quantity", 1, "total_times", 1,
                "num_people", 1, "component_price_cent", 5000));
    }

    private String reprice(RequestPostProcessor who, String ticket) throws Exception {
        return outcome(send(who, put(TYPES + "/" + ticket + "/pricing"), Map.of("reason", "调价", "combo_discount_rate", 100,
                "weekday_price_cent", 5000, "weekend_price_cent", 5000, "holiday_price_cent", 5000)));
    }

    private MockHttpServletResponse saleSettings(RequestPostProcessor who, String ticket) throws Exception {
        return send(who, put(TYPES + "/" + ticket + "/sale-settings"), Map.of("reason", "暂停售卖", "sale_paused", true));
    }

    private MockHttpServletResponse publish(RequestPostProcessor who, String ticket) throws Exception {
        return send(who, post(TYPES + "/" + ticket + "/publish"), Map.of("reason", "上架"));
    }

    private static Map<String, Object> priceRule(String ticket) {
        return Map.of("ticket_type_id", ticket, "variant_type", "member", "price_mode", "derive_from_calendar_price", "discount_rate", 90);
    }

    private static Map<String, Object> dynamicRule(String ticket) {
        return Map.of("ticket_type_id", ticket, "rule_name", "旺季加价", "priority", 10, "effective_from", "2026-01-01", "effective_to", "2099-12-31",
                "sales_channel", "admin", "adjustment_type", "fixed_delta", "adjustment_amount_cent", 1000);
    }

    private MockHttpServletResponse send(RequestPostProcessor who, MockHttpServletRequestBuilder request, Map<String, Object> body) throws Exception {
        Map<String, Object> keyed = new HashMap<>(body);
        keyed.put("idempotency_key", "btop-" + (++seq) + "-" + s);
        return mvc.perform(request.with(who).contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(keyed).getBytes(StandardCharsets.UTF_8))).andReturn().getResponse();
    }

    private String id(MockHttpServletResponse response) throws Exception {
        assertThat(outcome(response)).isEqualTo("200");
        return json.readTree(response.getContentAsByteArray()).at("/data/id").asText();
    }

    /** 成功为 200，拒绝为错误码|提示。 */
    private String outcome(MockHttpServletResponse response) throws Exception {
        if (response.getStatus() == 200) {
            return "200";
        }
        JsonNode body = json.readTree(response.getContentAsByteArray());
        return body.path("detail_code").asText() + "|" + body.path("message").asText();
    }
}
