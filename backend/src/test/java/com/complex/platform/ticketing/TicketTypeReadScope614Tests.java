package com.complex.platform.ticketing;

// 文件版本：V0.02

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.authentication;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.complex.platform.access.AccessActor;
import com.complex.platform.auth.SessionIssuer;
import com.complex.platform.support.StaffRequestFixture;
import com.jayway.jsonpath.DocumentContext;
import com.jayway.jsonpath.JsonPath;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.request.RequestPostProcessor;

/**
 * 第十八批 DL 段第 614 条 614-R1：商户账号的票务读范围。
 *
 * <p>依据：2026-12-01 改-4 操作员答「按建议」——「商户账号只能读本店的票种与价格；别家单店票、草稿一律不显示」；BSM:707 红线④「看不到别的商户和别的项目的数据」；
 * ENUM:52 通票分账规则对参与酒吧主理人可见；DEC-R4-2026-08-04-65「仅其他酒吧分得的具体金额不开放」。
 *
 * <p>口径：商户账号（含派驻期内）只看本店的单一酒吧门票（状态不限）与含本店提供权益（提供方取 COALESCE(merchant_id, exclusive_merchant_id)）的
 * 非草稿通票，连同这些票的派生价、动态价、单票详情；权益模板只看本店提供的与没有提供方的。平台管理员、最高权限与没有商户号的账号不收窄。
 * 票券实例清单不收窄（18DD J456-12，本段不做）。
 *
 * <p>真实接口与授权链（蛇形键、后台 Web 终端）；不开测试事务，@AfterEach 按本例数据清理。
 */
@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:postgresql://127.0.0.1:5432/complex_test",
        "spring.datasource.username=complex",
        "spring.datasource.password=${COMPLEX_DATABASE_PASSWORD:complex_dev_pwd}"
})
@AutoConfigureMockMvc
class TicketTypeReadScope614Tests {

    private static final String ENT = "be_ent_platform";
    private static final String AMUSEMENT = "be_amusement";
    private static final String SCOPE = "TICKET_TYPE_SCOPE_FORBIDDEN";
    private static final String[] VIEW = {"ticket.product.view", "ticket.price_variant.view", "ticket.dynamic_pricing.view",
            "ticket.entitlement.view", "ticket.dynamic_pricing.simulate"};
    private static final String[] VIEW_AND_MANAGE = {"ticket.product.view", "ticket.price_variant.view", "ticket.dynamic_pricing.view",
            "ticket.entitlement.view", "ticket.dynamic_pricing.simulate", "ticket.product.manage", "ticket.price_variant.manage",
            "ticket.dynamic_pricing.manage", "ticket.entitlement.manage"};

    @Autowired private MockMvc mockMvc;
    @Autowired private JdbcTemplate jdbc;

    private final String s = String.valueOf(System.nanoTime());
    private final String project = "prj_c614_" + s;
    private final String barA = "bar_c614a_" + s;
    private final String barB = "bar_c614b_" + s;
    private final List<String> ticketTypes = new ArrayList<>();
    private final List<String> templates = new ArrayList<>();
    /** 甲店商户账号（持查看码与管理码）。 */
    private RequestPostProcessor clerkA;
    /** 甲店商户账号，只持查看码。 */
    private RequestPostProcessor viewerA;
    /** 没有商户号、派驻在甲店期内的人员。 */
    private RequestPostProcessor dispA;
    /** 乙店商户账号。 */
    private RequestPostProcessor clerkB;
    /** 娱乐平台公司人员、游乐公司人员、不挂商户的普通员工、平台管理员（都不挂商户）。 */
    private RequestPostProcessor ent;
    private RequestPostProcessor amu;
    private RequestPostProcessor plain;
    private RequestPostProcessor admin;
    /** A1 甲店单店已上架；A2 甲店单店草稿；B1 乙店单店已上架；P1 含甲入场的已上架通票；P2 只含乙入场的已上架通票；P3 含甲入场的草稿通票。 */
    private String a1;
    private String a2;
    private String b1;
    private String p1;
    private String p2;
    private String p3;
    private int seq;

    @BeforeEach
    void seed() throws Exception {
        jdbc.update("INSERT INTO projects (id, venue_type, name, status, created_at, updated_at)"
                + " VALUES (?, 'complex', ?, 'active', now(), now())", project, "票务读范围综合体" + s);
        merchant(barA, "票务读范围酒吧甲");
        merchant(barB, "票务读范围酒吧乙");
        StaffRequestFixture fixture = new StaffRequestFixture(jdbc);
        clerkA = fixture.staff("usr_c614_clerk_a_" + s, "staff", project, barA, VIEW_AND_MANAGE);
        viewerA = fixture.staff("usr_c614_view_a_" + s, "staff", project, barA, VIEW);
        String dispatchedId = "usr_c614_disp_" + s;
        dispA = fixture.staff(dispatchedId, "staff", project, null, VIEW);
        jdbc.update("INSERT INTO staff_dispatch_records (id, user_id, company_id, merchant_id, project_id, start_date, status, created_at)"
                + " VALUES (?, ?, ?, ?, ?, DATE '2024-11-01', 'active', now())", "dsp_c614_" + s, dispatchedId, ENT, barA, project);
        clerkB = fixture.staff("usr_c614_clerk_b_" + s, "staff", project, barB, VIEW);
        ent = fixture.staff("usr_c614_ent_" + s, "staff", ENT, null, VIEW);
        amu = fixture.staff("usr_c614_amu_" + s, "staff", AMUSEMENT, null, VIEW);
        plain = fixture.staff("usr_c614_plain_" + s, "staff", project, null, VIEW);
        admin = fixture.staff("usr_c614_admin_" + s, "platform_admin", "org_1", null, VIEW_AND_MANAGE);

        a1 = singleBarTicket("a1", barA);
        a2 = singleBarTicket("a2", barA);
        b1 = singleBarTicket("b1", barB);
        p1 = pass("p1", barA);
        p2 = pass("p2", barB);
        p3 = pass("p3", barA);
        jdbc.update("UPDATE ticket_types SET status = 'published' WHERE id IN (?, ?, ?, ?)", a1, b1, p1, p2);
    }

    @AfterEach
    void cleanup() {
        for (String type : ticketTypes) {
            jdbc.update("DELETE FROM ticket_price_rules WHERE ticket_type_id = ?", type);
            jdbc.update("DELETE FROM ticket_dynamic_pricing_rules WHERE ticket_type_id = ?", type);
            jdbc.update("DELETE FROM ticket_type_rule_versions WHERE ticket_type_id = ?", type);
            jdbc.update("DELETE FROM ticket_type_gift_floors WHERE ticket_type_id = ?", type);
            jdbc.update("DELETE FROM ticket_type_entitlements WHERE ticket_type_id = ?", type);
            jdbc.update("DELETE FROM ticket_types WHERE id = ?", type);
        }
        for (String template : templates) {
            jdbc.update("DELETE FROM entitlement_templates WHERE id = ?", template);
        }
        jdbc.update("DELETE FROM entitlement_templates WHERE merchant_id IN (?, ?)", barA, barB);
        jdbc.update("DELETE FROM staff_dispatch_records WHERE merchant_id = ?", barA);
        jdbc.update("DELETE FROM merchants WHERE id IN (?, ?)", barA, barB);
        jdbc.update("UPDATE projects SET status = 'suspended' WHERE id = ?", project);
    }

    /**
     * 614-R1①②：票种清单——甲店账号（含只持查看码的、派驻在甲店期内的）只见本店单店票（含草稿）与含本店权益的已上架通票；乙店账号同理；
     * 不挂商户的各类人员、平台管理员、最高权限照旧看全部；含已存档时同一口径。
     */
    @Test
    void merchantAccountListsOnlyItsOwnTicketsAndPassesWithItsEntitlements() throws Exception {
        for (RequestPostProcessor who : List.of(clerkA, viewerA, dispA)) {
            assertThat(ids(who, "/api/v1/ticketing/ticket-types?includeArchived=false")).contains(a1, a2, p1).doesNotContain(b1, p2, p3);
        }
        assertThat(ids(clerkB, "/api/v1/ticketing/ticket-types?includeArchived=false")).contains(b1, p2).doesNotContain(a1, a2, p1, p3);
        for (RequestPostProcessor who : List.of(ent, amu, plain, admin, master())) {
            assertThat(ids(who, "/api/v1/ticketing/ticket-types?includeArchived=false")).contains(a1, a2, b1, p1, p2, p3);
        }

        jdbc.update("UPDATE ticket_types SET archived_at = now() WHERE id IN (?, ?)", a2, b1);
        assertThat(ids(clerkA, "/api/v1/ticketing/ticket-types?includeArchived=true")).contains(a2).doesNotContain(b1);
        assertThat(ids(admin, "/api/v1/ticketing/ticket-types?includeArchived=true")).contains(a2, b1);
    }

    /** 614-R1③：派生价与动态价清单——甲店账号只见甲店票上的规则；平台管理员两边都看得到。 */
    @Test
    void merchantAccountListsOnlyPriceRulesOfVisibleTickets() throws Exception {
        String ruleA = id(priceRule(admin, a1).andExpect(status().isOk()));
        String ruleB = id(priceRule(admin, b1).andExpect(status().isOk()));
        String dynamicA = id(dynamicRule(admin, a1).andExpect(status().isOk()));
        String dynamicB = id(dynamicRule(admin, b1).andExpect(status().isOk()));

        assertThat(ids(clerkA, "/api/v1/ticketing/price-rules")).contains(ruleA).doesNotContain(ruleB);
        assertThat(ids(clerkA, "/api/v1/ticketing/dynamic-pricing-rules")).contains(dynamicA).doesNotContain(dynamicB);
        assertThat(ids(admin, "/api/v1/ticketing/price-rules")).contains(ruleA, ruleB);
        assertThat(ids(admin, "/api/v1/ticketing/dynamic-pricing-rules")).contains(dynamicA, dynamicB);
    }

    /** 614-R1④：权益模板清单——甲店账号只见甲店提供的与没有提供方的；乙店提供的、专属商户是乙店的都不见；平台管理员四个都见。 */
    @Test
    void merchantAccountListsOnlyItsOwnAndProviderlessTemplates() throws Exception {
        String tA = template(barA);
        String tB = template(barB);
        String t0 = insertTemplate(null);
        String tX = insertTemplate(barB);

        assertThat(ids(clerkA, "/api/v1/ticketing/entitlement-templates")).contains(tA, t0).doesNotContain(tB, tX);
        assertThat(ids(admin, "/api/v1/ticketing/entitlement-templates")).contains(tA, tB, t0, tX);
    }

    /**
     * 614-R1⑤：单票详情（定价核算、赠酒清单、规则版本、最低赠酒杯数）——甲店账号查乙店的票与不存在的编号一律 403；查本店票与含本店权益的通票照常；
     * 平台管理员查不存在的编号仍 404，平台管理员与最高权限查乙店的票照常。
     */
    @Test
    void merchantAccountCannotReadDetailsOfInvisibleTickets() throws Exception {
        for (String detail : List.of("price-check", "gift-coverage", "rule-versions", "min-gift-cups")) {
            denied(mockMvc.perform(get("/api/v1/ticketing/ticket-types/" + b1 + "/" + detail).with(clerkA)));
            mockMvc.perform(get("/api/v1/ticketing/ticket-types/" + a1 + "/" + detail).with(clerkA)).andExpect(status().isOk());
            mockMvc.perform(get("/api/v1/ticketing/ticket-types/" + p1 + "/" + detail).with(clerkA)).andExpect(status().isOk());
            mockMvc.perform(get("/api/v1/ticketing/ticket-types/" + b1 + "/" + detail).with(admin)).andExpect(status().isOk());
            mockMvc.perform(get("/api/v1/ticketing/ticket-types/" + b1 + "/" + detail).with(master())).andExpect(status().isOk());
        }
        String missing = "tt_c614_missing_" + s;
        denied(mockMvc.perform(get("/api/v1/ticketing/ticket-types/" + missing + "/price-check").with(clerkA)));
        mockMvc.perform(get("/api/v1/ticketing/ticket-types/" + missing + "/price-check").with(admin))
                .andExpect(status().isNotFound()).andExpect(jsonPath("$.detail_code").value("TICKET_TYPE_NOT_FOUND"));
    }

    /** 614-R1⑥：价格试算——甲店账号试算乙店的票 403；范围闸在幂等之前，平台管理员用过的提交编号、同一正文再发仍 403，不是重放。 */
    @Test
    void merchantAccountCannotSimulateInvisibleTicketEvenWithAReplayedKey() throws Exception {
        String key = "c614-sim-" + s;
        simulate(admin, b1, key).andExpect(status().isOk());
        denied(simulate(clerkA, b1, key));
        simulate(clerkA, a1, "c614-sim-own-" + s).andExpect(status().isOk());
    }

    /** 689-R1（PGM:659「所有业务数据默认按项目隔离」；BSM:707 红线④）：按商户收窄的十个读口（以上九个，加 614-R2 收窄的让利申请清单），契约写的数据范围须是商户，不是项目、渠道。 */
    @Test
    void contractStatesMerchantScopeForEveryNarrowedRead() throws Exception {
        DocumentContext contract = JsonPath.parse(Files.readString(Path.of("..", "docs", "openapi", "openapi-p0.json")));
        assertThat(List.of("listTicketTypes", "listTicketTypeGiftCoverage", "getTicketTypeMinGiftCups", "listTicketTypeRuleVersions",
                "ticketTypePriceCheck", "listTicketPriceRules", "listTicketDynamicPricingRules", "simulateTicketDynamicPricing",
                "listEntitlementTemplates", "listTicketTypeConcessionApplications")).allSatisfy(operation -> assertThat(contract.<List<String>>read(
                        "$.paths[*][*][?(@.operationId == '" + operation + "')]['x-data-scope']")).as(operation).containsExactly("merchant"));
    }

    // ─────────────────────────── 夹具 ───────────────────────────

    private static void denied(ResultActions result) throws Exception {
        result.andExpect(status().isForbidden()).andExpect(jsonPath("$.detail_code").value(SCOPE));
    }

    private List<String> ids(RequestPostProcessor who, String path) throws Exception {
        String body = mockMvc.perform(get(path).with(who)).andExpect(status().isOk()).andReturn().getResponse()
                .getContentAsString(StandardCharsets.UTF_8);
        return JsonPath.read(body, "$.data.items[*].id");
    }

    /** 平台管理员建票（草稿），记下以便清理。 */
    private String create(String tag, String barId) throws Exception {
        MvcResult done = send(admin, post("/api/v1/ticketing/ticket-types"), """
                {"idempotency_key": "c614-tt-%s-%s", "ticket_name": "票务读范围票%s%s", "base_calendar_price_mode": "weekday_weekend_holiday",
                 "weekday_price_cent": 5000, "weekend_price_cent": 5000, "holiday_price_cent": 5000, "stock_required": false, "bar_id": %s}
                """.formatted(tag, s, tag, s, barId == null ? "null" : "\"" + barId + "\"")).andExpect(status().isOk()).andReturn();
        String id = JsonPath.read(done.getResponse().getContentAsString(StandardCharsets.UTF_8), "$.data.id");
        ticketTypes.add(id);
        return id;
    }

    /** 单一酒吧门票草稿：本店有价入场 50 元。 */
    private String singleBarTicket(String tag, String bar) throws Exception {
        String ticket = create(tag, bar);
        bind(ticket, template(bar)).andExpect(status().isOk());
        return ticket;
    }

    /** 通票草稿：配该商户有价入场 50 元。 */
    private String pass(String tag, String provider) throws Exception {
        String pass = create(tag, null);
        bind(pass, template(provider)).andExpect(status().isOk());
        return pass;
    }

    /** 平台管理员建的入场权益模板。 */
    private String template(String merchant) throws Exception {
        return id(send(admin, post("/api/v1/ticketing/entitlement-templates"), """
                {"idempotency_key": "c614-tpl-%s", "name": "票务读范围权益%d%s", "entitlement_type": "entry",
                 "default_total_times": 1, "default_value_cent": 0, "status": "active", "merchant_id": "%s",
                 "catalog_item_code": null, "exclusive_merchant_id": null, "bar_item_ref": null}
                """.formatted(UUID.randomUUID(), ++seq, s, merchant)).andExpect(status().isOk()));
    }

    /** 直插的模板：merchant_id 为空，专属商户取 exclusiveMerchant（空＝两者都为空的旧模板）。 */
    private String insertTemplate(String exclusiveMerchant) {
        String id = "et_c614_" + (++seq) + "_" + s;
        jdbc.update("INSERT INTO entitlement_templates (id, name, entitlement_type, default_total_times, default_value_cent, status,"
                + " exclusive_merchant_id, created_at, updated_at) VALUES (?, ?, 'entry', 1, 0, 'active', ?, now(), now())",
                id, "票务读范围旧模板" + seq + s, exclusiveMerchant);
        templates.add(id);
        return id;
    }

    private ResultActions bind(String ticket, String template) throws Exception {
        return send(admin, post("/api/v1/ticketing/ticket-types/" + ticket + "/entitlements"), """
                {"idempotency_key": "c614-bind-%s", "entitlement_template_id": "%s", "quantity": 1,
                 "total_times": 1, "num_people": 1, "component_price_cent": 5000, "cost_bearer": null}
                """.formatted(UUID.randomUUID(), template));
    }

    private ResultActions priceRule(RequestPostProcessor who, String ticket) throws Exception {
        return send(who, post("/api/v1/ticketing/price-rules"), """
                {"idempotency_key": "c614-pr-%s", "ticket_type_id": "%s", "variant_type": "member", "price_mode": "derive_from_calendar_price",
                 "discount_rate": 90}
                """.formatted(UUID.randomUUID(), ticket));
    }

    private ResultActions dynamicRule(RequestPostProcessor who, String ticket) throws Exception {
        return send(who, post("/api/v1/ticketing/dynamic-pricing-rules"), """
                {"idempotency_key": "c614-dr-%s", "ticket_type_id": "%s", "rule_name": "旺季加价", "priority": 10,
                 "effective_from": "%s", "effective_to": "%s", "sales_channel": "admin", "adjustment_type": "fixed_delta",
                 "adjustment_amount_cent": 1000}
                """.formatted(UUID.randomUUID(), ticket, LocalDate.now().minusDays(1), LocalDate.now().plusDays(30)));
    }

    private ResultActions simulate(RequestPostProcessor who, String ticket, String key) throws Exception {
        return send(who, post("/api/v1/ticketing/dynamic-pricing/simulations"), """
                {"idempotency_key": "%s", "ticket_type_id": "%s", "visit_date": "%s", "sales_channel": "web"}
                """.formatted(key, ticket, LocalDate.now().plusDays(7)));
    }

    private static String id(ResultActions result) throws Exception {
        return JsonPath.read(result.andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8), "$.data.id");
    }

    private ResultActions send(RequestPostProcessor who, MockHttpServletRequestBuilder request, String body) throws Exception {
        return mockMvc.perform(request.with(who).contentType(MediaType.APPLICATION_JSON).content(body));
    }

    private void merchant(String id, String merchantName) {
        jdbc.update("INSERT INTO merchants (id, merchant_name, merchant_type, status, project_id, created_at, updated_at)"
                + " VALUES (?, ?, 'bar', 'active', ?, now(), now())", id, merchantName + s, project);
    }

    /** 最高权限本人（保留超管账号，组织 platform-company、无商户），经后台 Web 终端。 */
    private static RequestPostProcessor master() {
        AccessActor actor = new AccessActor(SessionIssuer.MASTER_USER_ID, SessionIssuer.MASTER_USERNAME,
                SessionIssuer.MASTER_ACCOUNT_TYPE, "platform-company", null, "active");
        return request -> {
            request.addHeader("X-Terminal-Type", "web");
            return authentication(new UsernamePasswordAuthenticationToken(actor, null,
                    List.of(new SimpleGrantedAuthority("ROLE_P0_STAFF")))).postProcessRequest(request);
        };
    }
}
