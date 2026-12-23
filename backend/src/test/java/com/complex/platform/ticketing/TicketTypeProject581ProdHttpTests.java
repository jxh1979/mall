package com.complex.platform.ticketing;

// 文件版本：V0.01

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;

import com.complex.platform.support.TicketSalesContractTestFixtures;
import com.complex.platform.support.WebLoginFixture;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.LocalDate;
import java.util.stream.StreamSupport;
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
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Transactional;

/**
 * 第十八批 EN 段第 581 条 581-R1（PGM:413「所有基础对象都要带“综合体项目归属”。」；PGM:659「所有业务数据默认按项目隔离」；第十八批裁决 18「按业务发生地」，只有一个时自动带；
 * 规矩 12 在配置环节拦住）：票种记所属综合体——建票时选定或首次发布时自动记下，提供方须在该综合体经营，定不下来的当场拒绝，不再上架后一张也卖不出去。
 * prod 档真实网页登录、真实接口；综合体甲、乙，本店酒吧主综合体为甲、另在乙经营。通票试算与方案通告两条见 SettlementPoolTrialJdbcIntegrationTests。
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
class TicketTypeProject581ProdHttpTests {

    private static final String REQUIRED = "TICKET_TYPE_PROJECT_REQUIRED";
    private static final String NOT_IN_PROJECT = "TICKET_TYPE_PROVIDER_NOT_IN_PROJECT";

    @DynamicPropertySource
    static void masterPublicKey(DynamicPropertyRegistry registry) {
        WebLoginFixture.masterPublicKey(registry);
    }

    @Autowired private MockMvc mockMvc;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private PlatformTransactionManager transactions;

    private TicketPassWebFixture fx;
    private String jia;
    private String yi;
    private String bar;

    @BeforeEach
    void seed() throws Exception {
        fx = new TicketPassWebFixture(mockMvc, jdbc, transactions);
        jia = fx.project("所属综合体甲");
        yi = fx.project("所属综合体乙");
        bar = fx.merchant("所属综合体酒吧", "bar", jia);
        alsoIn(bar, yi);
    }

    /**
     * ① 酒吧与餐饮商户都在甲、乙经营，建通票不选综合体：发布即 409 TICKET_TYPE_PROJECT_REQUIRED，文案列出两个综合体名。修前提交审批 200、获批上架，
     * 下单才 409 TICKET_PROJECT_REQUIRED，一张也卖不出去：状态断言即红。
     */
    @Test
    void passWhoseProvidersShareTwoProjectsMustBeGivenOneBeforePublishing() throws Exception {
        String pass = fx.type("未选综合体通票", 10000L, "");
        fx.bindBar(pass, bar, 10000L);
        String restaurant = fx.merchant("所属综合体餐厅", "catering", yi);
        alsoIn(restaurant, jia);
        fx.data(fx.bind(pass, fx.template(restaurant, "餐饮小食", "dining"), 0L));

        fx.assertConflict(() -> fx.publish(pass), REQUIRED, "所属综合体甲" + fx.s, "所属综合体乙" + fx.s, "请另建票种并选定所属综合体");
    }

    /** ② 建通票时选综合体甲：建票响应、发布响应与票种清单都带 project_id＝甲，真实下单 200、订单记甲。修前响应没有 project_id：断言即红。 */
    @Test
    void passGivenAProjectAtCreationSellsInThatProject() throws Exception {
        JsonNode created = fx.data(fx.create(fx.submitter, "选定综合体通票", 10000L, ", \"project_id\": \"" + jia + "\""));
        assertThat(created.path("project_id").asText()).isEqualTo(jia);
        String pass = created.path("id").asText();
        fx.bindBar(pass, bar, 10000L);

        assertThat(fx.data(fx.publish(pass)).path("project_id").asText()).isEqualTo(jia);
        fx.approve(pass);

        JsonNode listed = fx.data(mockMvc.perform(get("/api/v1/ticketing/ticket-types").with(fx.submitter)).andReturn()).path("items");
        assertThat(StreamSupport.stream(listed.spliterator(), false).filter(row -> pass.equals(row.path("id").asText()))
                .map(row -> row.path("project_id").asText())).containsExactly(jia);
        assertThat(order(pass, jia, "")).isEqualTo(jia);
    }

    /** ③ 提供方只有一个共同综合体：不选也能发布，票种自动记下甲；之后酒吧加经营乙，再下单 200、仍归甲。修前加经营乙后下单 409：断言即红。 */
    @Test
    void singleCommonProjectIsRecordedOnPublishAndStaysAfterTheBarAddsAnother() throws Exception {
        String only = fx.merchant("只在甲的酒吧", "bar", jia);
        String pass = fx.type("自动记综合体通票", 10000L, "");
        fx.bindBar(pass, only, 10000L);
        fx.publishAndApprove(pass);
        alsoIn(only, yi);

        assertThat(order(pass, jia, "")).isEqualTo(jia);
        assertThat(jdbc.queryForObject("SELECT project_id FROM ticket_types WHERE id = ?", String.class, pass)).isEqualTo(jia);
    }

    /** ④ 选了甲的票，配只在乙经营的商户的权益 409，写明商户名与综合体名，绑定不落库。修前 200：状态断言即红。 */
    @Test
    void providerNotOperatingInTheTicketProjectCannotBeBound() throws Exception {
        String pass = fx.type("甲综合体通票", 10000L, ", \"project_id\": \"" + jia + "\"");
        String elsewhere = fx.merchant("只在乙的酒吧", "bar", yi);
        String entry = fx.template(elsewhere, "酒吧入场", "entry");

        fx.assertConflict(() -> fx.bind(pass, entry, 10000L), NOT_IN_PROJECT, "只在乙的酒吧" + fx.s, "所属综合体甲" + fx.s);

        assertThat(jdbc.queryForObject("SELECT count(*) FROM ticket_type_entitlements WHERE ticket_type_id = ?", Integer.class, pass)).isZero();
    }

    /**
     * 游乐商户在甲、乙都经营，过山车的空间在乙：选甲的票绑不上它，没选综合体的票发布时自动定为甲（另有只在甲经营的酒吧）同样 409；选乙的票绑定、发布、下单 200。
     * 还没指定空间、定不出在哪个综合体的旋转木马也绑不上。修前绑定、发布 200，客人付款后到场必被拒：状态断言即红。
     */
    @Test
    void amusementProjectMustBeInTheTicketProject() throws Exception {
        String park = fx.merchant("两边经营的乐园", "amusement", jia);
        alsoIn(park, yi);
        jdbc.update("INSERT INTO spaces (id, project_id, space_name, space_type, status, created_at, updated_at)"
                + " VALUES (?, ?, '过山车场地', 'amusement', 'active', now(), now())", "spc_t581_" + fx.s, yi);
        String coaster = ride("过山车", park, "spc_t581_" + fx.s);
        String carousel = ride("旋转木马", park, null);

        String inJia = fx.type("选甲的通票", 10000L, ", \"project_id\": \"" + jia + "\"");
        fx.assertConflict(() -> fx.bind(inJia, coaster, 0L), NOT_IN_PROJECT, "游乐项目「过山车" + fx.s + "」在综合体「所属综合体乙" + fx.s + "」",
                "不在这张票所属的综合体「所属综合体甲" + fx.s + "」");
        fx.assertConflict(() -> fx.bind(inJia, carousel, 0L), NOT_IN_PROJECT, "游乐项目「旋转木马" + fx.s + "」", "须先给它指定空间");

        String unset = fx.type("没选综合体的通票", 10000L, "");
        fx.bindBar(unset, fx.merchant("只在甲的配套酒吧", "bar", jia), 10000L);
        fx.data(fx.bind(unset, coaster, 0L));
        fx.assertConflict(() -> fx.publish(unset), NOT_IN_PROJECT, "游乐项目「过山车" + fx.s + "」");

        String inYi = fx.type("选乙的通票", 10000L, ", \"project_id\": \"" + yi + "\"");
        fx.bindBar(inYi, bar, 10000L);
        fx.data(fx.bind(inYi, coaster, 0L));
        fx.publishAndApprove(inYi);
        assertThat(order(inYi, yi, "")).isEqualTo(yi);
    }

    /**
     * ⑤ 主理人账号，本店在甲、乙经营：建单一酒吧门票不选综合体 409 TICKET_TYPE_PROJECT_REQUIRED；选本店不经营的丙 409；选乙建票、配权益、发布、下单全部 200，
     * 订单记乙。修前不选也建得出：状态断言即红。
     */
    @Test
    void principalPicksOneOfTheBarsProjectsForASingleBarTicket() throws Exception {
        RequestPostProcessor principal = principal();
        String bing = fx.project("所属综合体丙");
        fx.assertConflict(() -> fx.create(principal, "单店票", 5000L, ", \"bar_id\": \"" + bar + "\""), REQUIRED,
                "「所属综合体甲" + fx.s + "」", "「所属综合体乙" + fx.s + "」", "经营，请选定这张票所属的综合体");
        fx.assertConflict(() -> fx.create(principal, "单店票", 5000L, ", \"bar_id\": \"" + bar + "\", \"project_id\": \"" + bing + "\""),
                NOT_IN_PROJECT, "所属综合体丙" + fx.s);

        String ticket = fx.data(fx.create(principal, "单店票", 5000L, ", \"bar_id\": \"" + bar + "\", \"project_id\": \"" + yi + "\""))
                .path("id").asText();
        fx.data(fx.write(principal, "ticket-types/" + ticket + "/entitlements", "\"entitlement_template_id\": \""
                + fx.template(bar, "单店入场", "entry") + "\", \"quantity\": 1, \"total_times\": 1, \"num_people\": 1, \"component_price_cent\": 5000"));
        // 294-R1 发布闸：只给乙综合体的本酒吧配综合服务费，服务费核对按定下的综合体查。
        jdbc.update("INSERT INTO comprehensive_service_fee_configs (id, project_id, merchant_id, fee_bps, status, is_draft)"
                + " VALUES (?, ?, ?, 500, 'active', FALSE)", "csfc_p581_" + fx.s, yi, bar);
        JsonNode published = fx.data(fx.write(principal, "ticket-types/" + ticket + "/publish", "\"reason\": \"配好上架\""));
        assertThat(published.path("status").asText()).isEqualTo("published");
        assertThat(order(ticket, yi, ", \"bar_id\": \"" + bar + "\"")).isEqualTo(yi);
    }

    /** 本店只在一个综合体经营的酒吧建单一酒吧门票，不选也当场记下。修前响应没有 project_id：断言即红。 */
    @Test
    void singleProjectBarTicketRecordsItsProjectAtCreation() throws Exception {
        String only = fx.merchant("只在乙的单店酒吧", "bar", yi);

        assertThat(fx.data(fx.create(fx.submitter, "单综合体单店票", 5000L, ", \"bar_id\": \"" + only + "\"")).path("project_id").asText()).isEqualTo(yi);
    }

    /**
     * ⑥ 定价范围带综合体候选：娱乐平台公司员工（没有 governance.project.view）看得到甲、乙，bar_ids 含本店；主理人账号只有本店经营的甲、乙，bar_ids 只有本店、
     * merchant_id＝本店；派驻在本店期内的人员 merchant_id＝派驻酒吧。修前响应没有 projects：断言即红。
     */
    @Test
    void pricingScopeCarriesTheProjectsEachAccountMayChoose() throws Exception {
        String other = fx.merchant("同在甲的别家酒吧", "bar", jia);
        JsonNode ent = scope(fx.submitter);
        assertThat(ent.path("merchant_id").isNull()).isTrue();
        assertThat(option(ent, jia).path("project_name").asText()).isEqualTo("所属综合体甲" + fx.s);
        assertThat(texts(option(ent, jia).path("bar_ids"))).containsExactlyInAnyOrder(bar, other);
        assertThat(texts(option(ent, yi).path("bar_ids"))).containsExactly(bar);

        JsonNode own = scope(principal());
        assertThat(own.path("merchant_id").asText()).isEqualTo(bar);
        assertThat(own.path("projects").size()).isEqualTo(2);
        assertThat(texts(option(own, jia).path("bar_ids"))).containsExactly(bar);
        assertThat(texts(option(own, yi).path("bar_ids"))).containsExactly(bar);

        String dispatchedId = "usr_t581_" + fx.s;
        RequestPostProcessor dispatched = fx.web.staff(dispatchedId, "staff", TicketPassWebFixture.ENT, null, "ticket.product.manage",
                "ticket.product.view");
        jdbc.update("INSERT INTO staff_dispatch_records (id, user_id, company_id, merchant_id, project_id, start_date, status, created_at)"
                + " VALUES (?, ?, ?, ?, ?, DATE '2024-11-01', 'active', now())", "dsp_t581_" + fx.s, dispatchedId, TicketPassWebFixture.ENT, bar, jia);
        assertThat(scope(dispatched).path("merchant_id").asText()).isEqualTo(bar);
    }

    /** 本店主理人（当日生效分红方案）的网页登录账号，本店有含票务的生效合同。 */
    private RequestPostProcessor principal() throws Exception {
        String id = "usr_z581_" + fx.s;
        RequestPostProcessor principal = fx.web.staff(id, "staff", jia, bar, "ticket.product.manage", "ticket.product.view",
                "ticket.entitlement.manage");
        jdbc.update("INSERT INTO dividend_plans (id, merchant_id, principal_user_id, principal_name, status, payout_pay_slot, effective_from)"
                + " VALUES (?, ?, ?, '主理人', 'active', 1, DATE '2000-01-01')", "divp_z581_" + fx.s, bar, id);
        LocalDate today = LocalDate.now();
        jdbc.update("INSERT INTO contracts (id, merchant_id, contract_subject_id, settlement_subject_id, effective_date, expiry_date,"
                + " lifecycle_status, allowed_business_scope, created_at, updated_at)"
                + " VALUES (?, ?, 'ctr_z581_subject', 'ctr_z581_settlement', ?, ?, 'effective', '[\"ticketing\"]'::jsonb, now(), now())",
                "ctr_z581_" + fx.s, bar, today.minusDays(1), today.plusDays(1));
        return principal;
    }

    /** 商户 park 经营、放在 space（可空）的游乐项目，返回指定它的游乐权益模板。 */
    private String ride(String name, String park, String space) throws Exception {
        String id = "amu_" + (space == null ? "n" : "s") + "_t581_" + fx.s;
        jdbc.update("INSERT INTO amusement_projects (id, project_name, merchant_id, space_id, capacity, open_status, eligibility_rule_json, created_at, updated_at)"
                + " VALUES (?, ?, ?, ?, 10, 'open', '{}'::jsonb, now(), now())", id, name + fx.s, park, space);
        return fx.data(fx.write(fx.submitter, "entitlement-templates", "\"name\": \"" + name + "一次" + fx.s + "\", \"entitlement_type\": \"amusement\","
                + " \"default_total_times\": 1, \"default_value_cent\": 0, \"status\": \"active\", \"merchant_id\": \"" + park
                + "\", \"amusement_project_id\": \"" + id + "\"")).path("id").asText();
    }

    /** 平台管理员后台下单一张（先配好该票种在综合体 project 的生效销售合同；单店票另带酒吧编号），返回订单所记综合体。 */
    private String order(String type, String project, String extra) throws Exception {
        TicketSalesContractTestFixtures.approvedPublished(jdbc, new ObjectMapper(), type, project, bar);
        RequestPostProcessor seller = fx.web.staff("usr_x581_" + fx.s, "platform_admin", "org_1", null, "ticket.order.create");
        String order = fx.data(fx.write(seller, "orders", "\"ticket_type_id\": \"" + type + "\", \"quantity\": 1, \"sales_channel\": \"admin\"" + extra))
                .path("id").asText();
        return jdbc.queryForObject("SELECT project_id FROM ticket_orders WHERE id = ?", String.class, order);
    }

    private JsonNode scope(RequestPostProcessor who) throws Exception {
        return fx.data(mockMvc.perform(get("/api/v1/ticketing/pricing-scope").with(who)).andReturn());
    }

    private static JsonNode option(JsonNode scope, String project) {
        for (JsonNode option : scope.path("projects")) {
            if (project.equals(option.path("project_id").asText())) {
                return option;
            }
        }
        throw new AssertionError("定价范围里没有综合体 " + project);
    }

    private static java.util.List<String> texts(JsonNode array) {
        return StreamSupport.stream(array.spliterator(), false).map(JsonNode::asText).toList();
    }

    private void alsoIn(String merchant, String project) {
        jdbc.update("INSERT INTO merchant_projects (merchant_id, project_id) VALUES (?, ?)", merchant, project);
    }
}
