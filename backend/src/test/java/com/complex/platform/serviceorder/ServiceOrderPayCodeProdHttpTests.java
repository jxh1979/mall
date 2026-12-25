package com.complex.platform.serviceorder;

// 文件版本：V0.02

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import com.complex.platform.access.staff.JdbcStaffRepository;
import com.complex.platform.finance.FinanceRepository;
import com.complex.platform.support.WebLoginFixture;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.LocalDate;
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
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.request.RequestPostProcessor;
import org.springframework.transaction.annotation.Transactional;

/**
 * 第 1085 条 1085-R1、1085-R2（BSM:1130「客人扫公司统一收款码付款，钱直接进公司账户（即该服务发生地所属酒吧商户的账户），财务可对账」）：公司收款码每家酒吧一个，
 * 服务单先定下是哪家酒吧，出示、应收和抽成都按那家。第 1193 条（BSM:1144、PGM:582）：别家公司的人先由平台登记派驻，才能指派到这家店的单上。
 *
 * <p>prod 档真实网页登录、蛇形键真实请求；点单员在现场用工作手机下单（商户账号经网页即商户专区，下单只开放公司终端）。随测试事务回滚。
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
class ServiceOrderPayCodeProdHttpTests {

    private static final String PAY_CONFIG = "/api/v1/services/pay-config";
    private static final String ORDERS = "/api/v1/services/orders";

    @DynamicPropertySource
    static void masterPublicKey(DynamicPropertyRegistry registry) {
        WebLoginFixture.masterPublicKey(registry);
    }

    @Autowired private MockMvc mvc;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private ObjectMapper json;
    @Autowired private FinanceRepository finance;
    @Autowired private JdbcStaffRepository staff;

    private final String s = Long.toString(System.nanoTime());
    private final String project = "pay_prj_a_" + s;
    private final String otherProject = "pay_prj_b_" + s;
    private final String company = "pay_be_" + s;
    private final String performer = "usr_pay_p_" + s;
    private final String item = "svc_pay_" + s;
    private final String device = "pay_phone_" + s;
    private int seq;
    private String jia;
    private String yi;
    private String food;
    private String outside;
    private String yiTable;
    private WebLoginFixture web;
    private RequestPostProcessor operator;

    @BeforeEach
    void seed() throws Exception {
        for (String id : new String[] {project, otherProject}) {
            jdbc.update("INSERT INTO projects(id,venue_type,name,status,created_at,updated_at) VALUES(?,'complex',?,'active',now(),now())",
                    id, "收款码综合体" + (++seq) + s);
        }
        jdbc.update("INSERT INTO business_entities(id,entity_name,entity_role,status,created_at,updated_at) VALUES(?,?,'management_company','active',now(),now())",
                company, "收款码主体" + s);
        jdbc.update("INSERT INTO business_entity_projects(business_entity_id,project_id) VALUES(?,?)", company, project);
        jia = merchant("甲店", "bar", project);
        yi = merchant("乙店", "bar", project);
        food = merchant("面馆", "catering", project);
        outside = merchant("外店", "bar", otherProject);
        yiTable = table(yi);
        jdbc.update("INSERT INTO service_catalog_items(id,name,price_cent,duration_minutes,active,mgmt_fee_mode,mgmt_fee_value) VALUES(?,'点舞',30000,15,TRUE,'none',0)", item);
        performer(performer, null, company);
        jdbc.update("INSERT INTO terminal_devices(id,device_id,device_code,terminal_type,binding_scope,status,bound_at,created_at,updated_at)"
                + " VALUES(?,?,?,'staff_work_phone','venue','bound',now(),now(),now())", "td_pay_" + s, device, device);
        web = new WebLoginFixture(mvc, jdbc);
        operator = web.staff("usr_pay_op_" + s, "staff", project, null, "service.catalog.manage", "service.order.create");
    }

    // ---------- 1085-R1：每家酒吧各填一个 ----------

    @Test
    void eachBarKeepsItsOwnCode() throws Exception {
        assertThat(fill(operator, jia, "甲店码").getStatus()).isEqualTo(200);
        assertThat(fill(operator, yi, "乙店码").getStatus()).isEqualTo(200);

        JsonNode rows = ok(send(operator, get(PAY_CONFIG))).path("items");
        assertThat(rows.findValuesAsText("bar_id")).as("只列在用酒吧，不列餐饮").containsExactlyInAnyOrder(jia, yi);
        for (JsonNode row : rows) {
            assertThat(row.path("qr_content").asText()).isEqualTo(jia.equals(row.path("bar_id").asText()) ? "甲店码" : "乙店码");
            assertThat(row.path("bar_name").asText()).contains(jia.equals(row.path("bar_id").asText()) ? "甲店" : "乙店");
        }
        // 商户账号只看、只改本店
        RequestPostProcessor manager = web.staff("usr_pay_mgr_" + s, "staff", project, jia, "service.catalog.manage");
        assertThat(ok(send(manager, get(PAY_CONFIG))).path("items").findValuesAsText("bar_id")).containsExactly(jia);
        rejected(fill(manager, yi, "改别家"), 403, "CROSS_MERCHANT_FORBIDDEN");
        assertThat(fill(manager, jia, "甲店新码").getStatus()).isEqualTo(200);
        assertThat(ok(send(operator, get(PAY_CONFIG))).path("items").findValuesAsText("qr_content")).containsExactlyInAnyOrder("甲店新码", "乙店码");
        assertThat(jdbc.queryForList("SELECT business_id FROM audit_events WHERE event_name='service.pay_config.saved' AND business_id IN (?,?)",
                String.class, jia, yi)).containsExactlyInAnyOrder(jia, jia, yi);
        // 停用的酒吧不列
        jdbc.update("UPDATE merchants SET status='inactive' WHERE id=?", yi);
        assertThat(ok(send(operator, get(PAY_CONFIG))).path("items").findValuesAsText("bar_id")).containsExactly(jia);
    }

    @Test
    void aCodeBelongsToOneBar() throws Exception {
        rejected(fill(operator, null, "没说哪家"), 400, "VALIDATION_FAILED");
        rejected(fill(operator, food, "餐饮不收服务单"), 400, "VALIDATION_FAILED");
        rejected(fill(operator, outside, "别的综合体"), 403, "CROSS_PROJECT_FORBIDDEN");
        assertThat(fill(operator, jia, "甲店码").getStatus()).isEqualTo(200);
        RequestPostProcessor stranger = web.staff("usr_pay_other_" + s, "staff", otherProject, null, "service.catalog.manage");
        assertThat(ok(send(stranger, get(PAY_CONFIG))).path("items").findValuesAsText("bar_id")).containsExactly(outside);
    }

    // ---------- 1085-R2：下单先定酒吧 ----------

    /** 点单员不带酒吧：单上是本店、出示本店码；收款后的应收带本店和综合体，完成后本店的抽成基数含这一单。 */
    @Test
    void clerkOrdersAreCollectedByTheirOwnBar() throws Exception {
        fill(operator, jia, "甲店码");
        fill(operator, yi, "乙店码");
        RequestPostProcessor clerk = clerk("jia", jia);
        String order = ok(order(clerk, null, null)).path("id").asText();
        assertThat(barOf(order)).isEqualTo(jia);
        assertThat(code(clerk, order).path("qr_content").asText()).isEqualTo("甲店码");
        RequestPostProcessor yiClerk = clerk("yi", yi);
        String yiOrder = ok(order(yiClerk, null, null)).path("id").asText();
        assertThat(barOf(yiOrder)).isEqualTo(yi);
        assertThat(code(yiClerk, yiOrder).path("qr_content").asText()).isEqualTo("乙店码");

        ok(act(clerk, order, "mark-paid"));
        assertThat(jdbc.queryForMap("SELECT merchant_id, project_id, counterparty_id FROM ar_ap_items WHERE source_type='service_order' AND source_id=?", order))
                .containsEntry("merchant_id", jia).containsEntry("project_id", project).containsEntry("counterparty_id", "company");
        ok(act(clerk, order, "complete"));
        Instant now = Instant.now();
        assertThat(finance.listCompletedServiceOrderRows(jia, now.minusSeconds(3600), now.plusSeconds(60)))
                .extracting(FinanceRepository.TurnoverSourceRow::id).containsExactly(order);
    }

    /** 不挂店的账号按所填桌台定酒吧；桌台和酒吧都没填、填的不是酒吧、两样对不上都拒绝。 */
    @Test
    void operatorOrdersFollowTheTable() throws Exception {
        fill(operator, yi, "乙店码");
        String order = ok(order(operator, null, yiTable)).path("id").asText();
        assertThat(barOf(order)).isEqualTo(yi);
        assertThat(code(operator, order).path("qr_content").asText()).isEqualTo("乙店码");

        rejected(order(operator, null, null), 400, "VALIDATION_FAILED");
        rejected(order(operator, food, null), 400, "VALIDATION_FAILED");
        rejected(order(operator, jia, yiTable), 400, "VALIDATION_FAILED");
        rejected(order(clerk("jia", jia), null, yiTable), 400, "VALIDATION_FAILED");
    }

    /** 本店没填码：出示时拒绝，提示里写明是哪家店。 */
    @Test
    void missingCodeNamesTheBar() throws Exception {
        fill(operator, yi, "乙店码");
        RequestPostProcessor clerk = clerk("jia", jia);
        String order = ok(order(clerk, null, null)).path("id").asText();
        MockHttpServletResponse response = send(clerk, get(ORDERS + "/" + order + "/payment-code"));
        rejected(response, 400, "COMPANY_PAY_QR_NOT_CONFIGURED");
        assertThat(response.getContentAsString(StandardCharsets.UTF_8)).contains("甲店" + s);
    }

    /** 只管一个综合体的账号不能给别的综合体的酒吧下单；同一编号重试还是拒绝。 */
    @Test
    void barsOutsideTheReachAreRefusedOnEveryRetry() throws Exception {
        Map<String, Object> body = orderBody(outside, null);
        for (int i = 0; i < 2; i++) {
            rejected(send(operator, body(post(ORDERS), body)), 403, "CROSS_PROJECT_FORBIDDEN");
        }
        assertThat(jdbc.queryForObject("SELECT count(*) FROM service_orders WHERE performer_user_id=?", Integer.class, performer)).isZero();
    }

    /** 甲店点单员派驻到乙店期间，下的单记乙店、出示乙店码；派驻结束后回到甲店。 */
    @Test
    void dispatchedClerkOrdersForTheBarTheyWorkIn() throws Exception {
        fill(operator, yi, "乙店码");
        RequestPostProcessor clerk = clerk("jia", jia);
        String dispatch = "dsp_pay_" + s;
        jdbc.update("INSERT INTO staff_dispatch_records(id,user_id,company_id,merchant_id,project_id,start_date,status,note,created_by,created_at)"
                + " VALUES(?,?,?,?,?,?,'active','派驻乙店','fixture',now())", dispatch, "usr_pay_jia_" + s, company, yi, project,
                java.sql.Date.valueOf(LocalDate.now().minusDays(5)));
        String order = ok(order(clerk, null, null)).path("id").asText();
        assertThat(barOf(order)).isEqualTo(yi);
        assertThat(code(clerk, order).path("qr_content").asText()).isEqualTo("乙店码");

        jdbc.update("UPDATE staff_dispatch_records SET status='ended', end_date=? WHERE id=?", java.sql.Date.valueOf(LocalDate.now().minusDays(3)), dispatch);
        assertThat(barOf(ok(order(clerk, null, null)).path("id").asText())).isEqualTo(jia);
    }

    // ---------- 1193-R1：别家公司的人先登记派驻 ----------

    /**
     * 同一综合体里别家公司的人：没登记派驻时派不了，不建单、留下失败痕迹；登记后马上能派，300 元份额由本店拨付给他的公司；派驻结束后又派不了，
     * 派驻期内下的单照常收款、完成。
     */
    @Test
    void outsideStaffCanOnlyBeAssignedWhileDispatched() throws Exception {
        String other = "pay_be_o_" + s, outsider = "usr_pay_o_" + s, dispatch = "dsp_pay_" + s;
        jdbc.update("INSERT INTO business_entities(id,entity_name,entity_role,status,created_at,updated_at) VALUES(?,?,'management_company','active',now(),now())",
                other, "别家公司" + s);
        performer(outsider, null, other);
        RequestPostProcessor clerk = clerk("jia", jia);

        notDispatched(orderFor(clerk, null, outsider));
        assertThat(jdbc.queryForObject("SELECT count(*) FROM service_orders WHERE performer_user_id=?", Integer.class, outsider)).isZero();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM audit_events WHERE event_name='service.order.create_failed' AND actor_id=?"
                + " AND metadata->>'error_code'='SERVICE_PERFORMER_NOT_DISPATCHED'", Integer.class, "usr_pay_jia_" + s)).isEqualTo(1);

        LocalDate today = LocalDate.now();
        jdbc.update("INSERT INTO staff_dispatch_records(id,user_id,company_id,merchant_id,project_id,start_date,status,note,created_by,created_at)"
                + " VALUES(?,?,?,?,?,?,'active','派驻甲店','fixture',now())", dispatch, outsider, other, jia, project, java.sql.Date.valueOf(today.minusDays(5)));
        String placed = ok(orderFor(clerk, null, outsider)).path("id").asText();
        jdbc.update("UPDATE service_orders SET created_at=now()-interval '4 days' WHERE id=?", placed);
        jdbc.update("UPDATE staff_dispatch_records SET status='ended', end_date=? WHERE id=?", java.sql.Date.valueOf(today.minusDays(2)), dispatch);

        notDispatched(orderFor(clerk, null, outsider));
        ok(act(clerk, placed, "mark-paid"));
        ok(act(clerk, placed, "complete"));
        assertThat(shares()).containsExactly(other + "|30000");
    }

    /** 本店员工、同一家公司别的店的员工不用登记派驻，两家之间没有账；没有员工档案的账号，最高权限本人下单也派不了。 */
    @Test
    void ownAndSameCompanyStaffNeedNoDispatchButAProfileIsRequired() throws Exception {
        String own = "usr_pay_own_" + s, peer = "usr_pay_peer_" + s;
        performer(own, jia, null);
        performer(peer, yi, company);
        RequestPostProcessor clerk = clerk("jia", jia);
        for (String user : List.of(own, peer)) {
            String order = ok(orderFor(clerk, null, user)).path("id").asText();
            ok(act(clerk, order, "mark-paid"));
            ok(act(clerk, order, "complete"));
        }
        assertThat(shares()).isEmpty();

        notDispatched(orderFor(web.master(), jia, "usr_pay_none_" + s));
    }

    // ---------- 夹具与请求 ----------

    private void performer(String user, String merchant, String companyId) {
        jdbc.update("INSERT INTO access_users(id,username,account_type,organization_id,status,created_at) VALUES(?,?,'staff',?,'active',now())",
                user, user, project);
        jdbc.update("INSERT INTO staff_profiles(id,project_id,merchant_id,user_id,name,company_id,registration_status,status,employment_status,created_at,"
                + "updated_at) VALUES(?,?,?,?,'服务提供人',?,'approved','active','employed',now(),now())", "pro_" + user, project, merchant, user, companyId);
    }

    private MockHttpServletResponse orderFor(RequestPostProcessor who, String bar, String user) throws Exception {
        Map<String, Object> body = orderBody(bar, null);
        body.put("performer_user_id", user);
        return send(who, body(post(ORDERS), body));
    }

    private void notDispatched(MockHttpServletResponse response) throws Exception {
        rejected(response, 409, "SERVICE_PERFORMER_NOT_DISPATCHED");
        assertThat(response.getContentAsString(StandardCharsets.UTF_8)).contains("这位员工不是本店员工，也没有派驻到本店，请先由平台登记派驻");
    }

    /** 本月甲店要按派驻拨付的服务点单份额：对方公司｜金额。 */
    private List<String> shares() {
        String month = jdbc.queryForObject("SELECT max(l.month) FROM staff_commission_ledger l JOIN service_orders o ON o.id = l.source_id WHERE o.bar_id=?",
                String.class, jia);
        return staff.aggregateDispatchedCommissions(month).stream().filter(row -> jia.equals(row.get("merchant_id")))
                .map(row -> row.get("company_id") + "|" + row.get("amount_cent")).toList();
    }

    private String merchant(String name, String type, String projectId) {
        String id = "pay_m" + (++seq) + "_" + s;
        jdbc.update("INSERT INTO merchants(id,merchant_name,merchant_type,project_id,settlement_entity_id,status,created_at,updated_at)"
                + " VALUES(?,?,?,?,?,'active',now(),now())", id, name + s, type, projectId, company);
        return id;
    }

    private String table(String bar) {
        String space = "pay_spc_" + s;
        jdbc.update("INSERT INTO spaces(id,project_id,merchant_id,space_name,space_type,status,created_at,updated_at) VALUES(?,?,?,'卡座区','unit','active',now(),now())",
                space, project, bar);
        String id = "pay_tbl_" + s;
        jdbc.update("INSERT INTO bar_tables(id,bar_id,merchant_id,table_code,table_name,table_type,capacity,allowed_pass_free_guest_count,min_consumption_cent,"
                + "currency,status,created_at,updated_at,space_id) VALUES(?,?,?,?,'卡座','card_seat',6,0,0,'CNY','active',now(),now(),?)", id, bar, bar, "K" + s, space);
        return id;
    }

    private RequestPostProcessor clerk(String tag, String merchant) throws Exception {
        RequestPostProcessor login = web.staff("usr_pay_" + tag + "_" + s, "staff", project, merchant, "service.order.create");
        return request -> {
            MockHttpServletRequest phone = login.postProcessRequest(request);
            phone.removeHeader("X-Terminal-Type");
            phone.addHeader("X-Terminal-Type", "staff_work_phone");
            phone.addHeader("X-Device-Id", device);
            return phone;
        };
    }

    private MockHttpServletResponse fill(RequestPostProcessor who, String bar, String qr) throws Exception {
        Map<String, Object> body = new LinkedHashMap<>(Map.of("idempotency_key", key(), "qr_content", qr));
        if (bar != null) {
            body.put("bar_id", bar);
        }
        return send(who, body(post(PAY_CONFIG), body));
    }

    private Map<String, Object> orderBody(String bar, String table) {
        Map<String, Object> body = new LinkedHashMap<>(Map.of("idempotency_key", key(), "catalog_item_id", item, "performer_user_id", performer));
        if (bar != null) {
            body.put("bar_id", bar);
        }
        if (table != null) {
            body.put("table_id", table);
        }
        return body;
    }

    private MockHttpServletResponse order(RequestPostProcessor who, String bar, String table) throws Exception {
        return send(who, body(post(ORDERS), orderBody(bar, table)));
    }

    private MockHttpServletResponse act(RequestPostProcessor who, String order, String action) throws Exception {
        return send(who, body(post(ORDERS + "/" + order + "/" + action), Map.of("idempotency_key", key())));
    }

    private JsonNode code(RequestPostProcessor who, String order) throws Exception {
        return ok(send(who, get(ORDERS + "/" + order + "/payment-code")));
    }

    private String barOf(String order) {
        return jdbc.queryForObject("SELECT bar_id FROM service_orders WHERE id=?", String.class, order);
    }

    private String key() {
        return "pay-" + (++seq) + "-" + s;
    }

    private MockHttpServletRequestBuilder body(MockHttpServletRequestBuilder request, Map<String, Object> body) throws Exception {
        return request.contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsBytes(body));
    }

    private MockHttpServletResponse send(RequestPostProcessor who, MockHttpServletRequestBuilder request) throws Exception {
        return mvc.perform(request.with(who)).andReturn().getResponse();
    }

    private JsonNode ok(MockHttpServletResponse response) throws Exception {
        String text = response.getContentAsString(StandardCharsets.UTF_8);
        assertThat(response.getStatus()).as(text).isEqualTo(200);
        return json.readTree(text).path("data");
    }

    private void rejected(MockHttpServletResponse response, int status, String detailCode) throws Exception {
        String text = response.getContentAsString(StandardCharsets.UTF_8);
        assertThat(response.getStatus()).as(text).isEqualTo(status);
        assertThat(json.readTree(text).path("detail_code").asText()).as(text).isEqualTo(detailCode);
    }
}
