package com.complex.platform.finance;

// 文件版本：V0.03

import static com.complex.platform.support.DailyCloseFixture.closeWithMarks;
import static com.complex.platform.support.DailyCloseFixture.markRangeFinal;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import com.complex.platform.common.LocalZone;
import com.complex.platform.support.WebLoginFixture;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.util.ArrayList;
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
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.RequestPostProcessor;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * 第十八批 ET 段第 753 条 753-R2（BSM:1804「封账时对本期实际发生的每一类业务逐项核对」；ENUM:190「非最终快照的数据一律不得进入……对账关账」）：封账四流核对单的
 * 查看、逐类填结果、改配置后重核、封账后定格与范围闸。prod 档真实网页登录与授权链，月份固定 2026-02；预期失败的请求放在保存点里发。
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
class FinanceFourFlowCheckProdHttpTests {

    private static final String BASE = "/api/v1/finance/period-closes/four-flow-checks";
    private static final String EXECUTE = "finance.period_close.execute";
    private static final String FEBRUARY = "2026-02";
    private static final LocalDate D15 = LocalDate.of(2026, 2, 15);
    /** 财务打开核对单时看到的各类核对项前缀，见 {@link #type}。 */
    private static final Map<String, String> SEEN = Map.of("supply_cost", "成本", "bar_payroll_transfer", "拨付", "amusement", "游乐");

    @DynamicPropertySource
    static void masterPublicKey(DynamicPropertyRegistry registry) {
        WebLoginFixture.masterPublicKey(registry);
    }

    @Autowired private MockMvc mockMvc;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private PlatformTransactionManager transactions;
    @Autowired private FinanceService financeService;

    private final ObjectMapper json = new ObjectMapper();
    private final String s = String.valueOf(System.nanoTime());
    private final String project = "prj_fffc_" + s;
    private final String otherProject = "prj_fffq_" + s;
    private final String bar = "mer_fffc_" + s;
    private final String financeId = "u_fffc_fin_" + s;
    private WebLoginFixture web;
    private RequestPostProcessor finance;
    private int seq;

    /** 二月五类数据都已最终；发生两类业务：供应链成本（酒吧 02-15 一笔出库，经真实确认日结进汇总）、酒吧报酬月结拨付（一行二月落账的台账）。 */
    @BeforeEach
    void seed() throws Exception {
        for (String id : List.of(project, otherProject)) {
            jdbc.update("INSERT INTO projects(id,venue_type,name,status,created_at,updated_at)"
                    + " VALUES(?,'complex',?,'active',TIMESTAMPTZ '2026-01-01 00:00:00+08',now())", id, "四流核对综合体" + id.substring(8));
        }
        jdbc.update("INSERT INTO merchants(id,merchant_name,merchant_type,project_id,status,created_at,updated_at)"
                + " VALUES(?,'四流核对酒吧','bar',?,'active',TIMESTAMPTZ '2026-01-01 00:00:00+08',now())", bar, project);
        web = new WebLoginFixture(mockMvc, jdbc);
        finance = web.staff(financeId, "staff", project, null, EXECUTE, "finance.daily_close.lock");
        jdbc.update("INSERT INTO staff_profiles(id,user_id,project_id,name,registration_status,status,employment_status,created_at,updated_at)"
                + " VALUES(?,?,?,'核对财务','approved','active','employed',now(),now())", "sp_" + financeId, financeId, project);
        LocalDate first = LocalDate.of(2026, 2, 1);
        for (String id : List.of(project, otherProject)) {
            markRangeFinal(jdbc, "project", id, first, LocalDate.of(2026, 2, 28));
        }
        markRangeFinal(jdbc, "bar", bar, first, LocalDate.of(2026, 2, 28));
        String item = "item_fffc_" + s;
        jdbc.update("INSERT INTO inventory_items(id,item_name,item_type,unit,status,created_at,updated_at)"
                + " VALUES(?,'四流核对酒水','drink','瓶','active',now(),now())", item);
        jdbc.update("INSERT INTO inventory_stock_movements(id,movement_type,item_id,quantity,merchant_id,status,created_at)"
                + " VALUES(?,'outbound',?,1,?,'completed',TIMESTAMPTZ '2026-02-15 20:00:00+08')", "mv_fffc_" + s, item, bar);
        data(send(finance, "/api/v1/finance/daily-closes/" + closeWithMarks(jdbc, "bar", bar, D15, List.of()) + "/confirm",
                Map.of("idempotency_key", key())));
        ledger(project);
    }

    /** ①②：核对单按已发生的类型列四项、缺配置的列中文名；一类结果一次保存，差异未清须写说明。修前没有接口：第一处 200 断言即红。 */
    @Test
    void sheetListsOccurredTypesAndResultsAreSavedPerType() throws Exception {
        JsonNode empty = sheet(finance, project);
        assertThat(texts(empty.path("missing_config"))).containsExactly("供应链成本", "酒吧报酬月结拨付");
        assertThat(empty.path("types")).isEmpty();
        assertThat(empty.path("closed").asBoolean()).isFalse();

        configure(type("supply_cost", "成本"));
        JsonNode sheet = sheet(finance, project);
        assertThat(texts(sheet.path("missing_config"))).containsExactly("酒吧报酬月结拨付");
        assertThat(sheet.path("types").size()).isEqualTo(1);
        assertThat(sheet.at("/types/0/type").asText()).isEqualTo("supply_cost");
        assertThat(sheet.at("/types/0/type_label").asText()).isEqualTo("供应链成本");
        assertThat(sheet.at("/types/0/items").findValuesAsText("name")).containsExactly("成本1", "成本2", "成本3", "成本4");
        assertThat(sheet.at("/types/0/items/3/method").asText()).isEqualTo("成本方法4");
        assertThat(sheet.at("/types/0/items/3/result").isNull()).isTrue();

        JsonNode saved = data(save(finance, project, FEBRUARY, "supply_cost", result(1, "passed", null), result(2, "passed", " "),
                result(3, "difference", "少一张出库单"), result(4, "passed", "低价值带入下期")));
        JsonNode third = saved.at("/types/0/items/2");
        assertThat(third.path("item_no").asInt()).isEqualTo(3);
        assertThat(third.path("result").asText()).isEqualTo("difference");
        assertThat(third.path("note").asText()).isEqualTo("少一张出库单");
        assertThat(third.path("checked_by").asText()).isEqualTo(financeId);
        assertThat(third.path("checked_by_name").asText()).isEqualTo("核对财务");
        assertThat(third.path("checked_at").isNull()).isFalse();
        assertThat(saved.at("/types/0/items/1/note").isNull()).isTrue();

        // 差异清了改填核对通过；前一次的结果留在审计里。
        data(save(finance, project, FEBRUARY, "supply_cost", result(3, "passed", null)));
        assertThat(sheet(finance, project).at("/types/0/items").findValuesAsText("result")).containsOnly("passed");
        assertThat(jdbc.queryForList("SELECT metadata->'results'->2->>'result' FROM audit_events WHERE business_id=?"
                        + " AND event_name='finance.four_flow_check.saved' AND jsonb_array_length(metadata->'results')=4", String.class,
                project + ":" + FEBRUARY)).containsExactly("difference");
    }

    /** ②：结果只有两种、说明与项次校验；没发生的、没配置的类型不能填。 */
    @Test
    void invalidResultsAreRejected() throws Exception {
        configure(type("supply_cost", "成本"), type("amusement", "游乐"));
        assertThat(message("supply_cost", result(1, "difference", null))).contains("成本1", "说明");
        assertThat(message("supply_cost", result(1, "cleared", "差异已清"))).contains("成本1", "核对通过", "差异未清");
        assertThat(message("supply_cost", result(1, "passed", "长".repeat(501)))).contains("成本1", "500");
        assertThat(message("supply_cost", result(5, "passed", null))).contains("项次");
        assertThat(message("supply_cost", result(1, "passed", null), result(1, "passed", null))).contains("项次");
        assertThat(message("supply_cost")).contains("至少");
        assertThat(message("amusement", result(1, "passed", null))).contains("没有发生");
        assertThat(message("bar_payroll_transfer", result(1, "passed", null))).contains("配置");
        assertRefused(isolated(() -> save(finance, project, "2026-2", "supply_cost", result(1, "passed", null))), 400, "VALIDATION_FAILED");
    }

    /** ③（J13）：配置改了哪一项只重核哪一项，没改的结果照旧有效；换版前打开的旧单，改过的项拒收，没改的照收。修复前旧单按新方法存成核对通过，实得 200。 */
    @Test
    void changedItemMustBeCheckedAgain() throws Exception {
        configure(type("supply_cost", "成本"), type("bar_payroll_transfer", "拨付"));
        for (String type : List.of("supply_cost", "bar_payroll_transfer")) {
            data(save(finance, project, FEBRUARY, type, passed()));
        }
        Map<String, Object> changed = type("supply_cost", "成本");
        items(changed).set(0, Map.of("name", "成本1", "method", "改按盘点表核对"));
        configure(changed, type("bar_payroll_transfer", "拨付"));

        assertRefused(isolated(() -> save(finance, project, FEBRUARY, "supply_cost", result(1, "passed", null))), 409,
                "PERIOD_CLOSE_FOUR_FLOW_ITEM_CHANGED");
        data(save(finance, project, FEBRUARY, "supply_cost", result(2, "passed", "按旧单补说明")));
        JsonNode sheet = sheet(finance, project);
        assertThat(sheet.at("/types/0/items/0/method").asText()).isEqualTo("改按盘点表核对");
        assertThat(sheet.at("/types/0/items/0/result").isNull()).isTrue();
        assertThat(sheet.at("/types/0/items/1/result").asText()).isEqualTo("passed");
        assertThat(sheet.at("/types/0/items/1/note").asText()).isEqualTo("按旧单补说明");
        assertThat(sheet.at("/types/1/items").findValuesAsText("result")).hasSize(4).containsOnly("passed");
    }

    /** ④：已封账月份只读，永远按当时的核对项名称与方法显示。 */
    @Test
    void closedMonthKeepsWhatWasCheckedAndRejectsNewResults() throws Exception {
        configure(type("supply_cost", "成本"));
        data(save(finance, project, FEBRUARY, "supply_cost", passed()));
        jdbc.update("INSERT INTO finance_period_closes(id,project_id,period_month,closed_by,closed_at) VALUES(?,?,DATE '2026-02-01',?,now())",
                "pc_fffc_" + s, project, financeId);
        configure(type("supply_cost", "新成本"));

        JsonNode sheet = sheet(finance, project);
        assertThat(sheet.path("closed").asBoolean()).isTrue();
        assertThat(sheet.path("missing_config")).isEmpty();
        assertThat(sheet.path("types").size()).isEqualTo(1);
        assertThat(sheet.at("/types/0/type_label").asText()).isEqualTo("供应链成本");
        assertThat(sheet.at("/types/0/items").findValuesAsText("name")).containsExactly("成本1", "成本2", "成本3", "成本4");
        assertThat(sheet.at("/types/0/items/0/method").asText()).isEqualTo("成本方法1");
        assertRefused(isolated(() -> save(finance, project, FEBRUARY, "supply_cost", passed())), 409, "PERIOD_ALREADY_CLOSED");
    }

    /** ⑤（J12）：数据没标最终可以先看核对单，不能填结果。 */
    @Test
    void resultsWaitForFinalData() throws Exception {
        assertThat(data(view(finance, project, "2026-03")).path("types")).isEmpty();
        MvcResult refused = isolated(() -> save(finance, project, "2026-03", "supply_cost", passed()));
        assertRefused(refused, 409, "PERIOD_CLOSE_DATA_NOT_FINAL");
        assertThat(json.readTree(text(refused)).path("message").asText()).startsWith("以下营业日数据尚未标记为最终，不能核对：2026-03-01 ");
    }

    /** ⑥⑦：全平台一套配置、结果按综合体各填各的；别的综合体、商户账号、没有码的都拒。 */
    @Test
    void resultsBelongToOneComplex() throws Exception {
        ledger(otherProject);
        configure(type("supply_cost", "成本"), type("bar_payroll_transfer", "拨付"));
        data(save(finance, project, FEBRUARY, "bar_payroll_transfer", passed()));
        RequestPostProcessor other = web.staff("u_fffc_oth_" + s, "staff", otherProject, null, EXECUTE);
        JsonNode sheet = sheet(other, otherProject);
        assertThat(sheet.path("types").findValuesAsText("type")).containsExactly("bar_payroll_transfer");
        assertThat(sheet.at("/types/0/items/0/name").asText()).isEqualTo("拨付1");
        assertThat(sheet.at("/types/0/items/0/result").isNull()).isTrue();

        RequestPostProcessor merchant = web.staff("u_fffc_mch_" + s, "staff", project, bar, EXECUTE);
        RequestPostProcessor noCode = web.staff("u_fffc_no_" + s, "staff", project, null, "finance.daily_close.lock");
        assertRefused(isolated(() -> view(other, project, FEBRUARY)), 403, "CROSS_PROJECT_FORBIDDEN");
        assertRefused(isolated(() -> save(other, project, FEBRUARY, "supply_cost", passed())), 403, "CROSS_PROJECT_FORBIDDEN");
        assertRefused(isolated(() -> save(merchant, project, FEBRUARY, "supply_cost", passed())), 403, "CROSS_MERCHANT_FORBIDDEN");
        assertThat(isolated(() -> view(noCode, project, FEBRUARY)).getResponse().getStatus()).isEqualTo(403);
        assertThat(isolated(() -> save(noCode, project, FEBRUARY, "supply_cost", passed())).getResponse().getStatus()).isEqualTo(403);
    }

    /**
     * 886-R17（BSM:1804「对本期实际发生的每一类业务逐项核对」；ENUM:187）：停车费与停车抵免券购买只算收款那个综合体发生，别的综合体不列；发生了又没配核对项的不能封账。
     * 台账行由付款确认写出。修前按业务单号联不上付款单号，认不出综合体，两个综合体都列。
     */
    @Test
    void parkingMoneyOccursOnlyInTheComplexThatCollectedIt() throws Exception {
        RequestPostProcessor other = web.staff("u_fffc_oth_" + s, "staff", otherProject, null, EXECUTE);
        parkingVoucherPaid();
        assertThat(texts(sheet(finance, project).path("missing_config"))).containsExactlyInAnyOrder("供应链成本", "酒吧报酬月结拨付", "停车抵免券购买");
        assertThat(texts(sheet(other, otherProject).path("missing_config"))).isEmpty();
        parkingFeePaid();
        assertThat(texts(sheet(finance, project).path("missing_config")))
                .containsExactlyInAnyOrder("供应链成本", "酒吧报酬月结拨付", "停车抵免券购买", "停车费");
        assertThat(texts(sheet(other, otherProject).path("missing_config"))).isEmpty();

        configure(type("supply_cost", "成本"), type("bar_payroll_transfer", "拨付"), type("parking_fee", "停车"));
        jdbc.update("UPDATE finance_daily_closes SET status='locked', locked_at=now() WHERE scope_id IN (?,?)", project, bar);
        MvcResult refused = isolated(() -> send(finance, "/api/v1/finance/period-closes",
                Map.of("idempotency_key", key(), "project_id", project, "period_month", FEBRUARY)));
        assertRefused(refused, 409, "PERIOD_CLOSE_FOUR_FLOW_CONFIG_MISSING");
        assertThat(json.readTree(text(refused)).path("message").asText()).endsWith("不能封账：停车抵免券购买");
    }

    /**
     * 1123-R1（BSM:1804「对本期实际发生的每一类业务逐项核对」；第 1123 条）：本综合体小程序卖出一张 100.00 元的票，只有它列官方售票；没卖过票的综合体两类都不列，
     * 配好自己发生的业务就能封账。台账行由付款确认写出，来源编号是付款单号、订单号在来源明细。修前联不上订单：两个综合体都列「渠道售票」、都没有「官方售票」。
     */
    @Test
    void ticketMoneyOccursOnlyInTheComplexThatSoldIt() throws Exception {
        RequestPostProcessor other = web.staff("u_fffc_oth_" + s, "staff", otherProject, null, EXECUTE);
        ledger(otherProject);
        ticketPaid("miniapp", 10_000);
        assertThat(texts(sheet(finance, project).path("missing_config"))).containsExactlyInAnyOrder("供应链成本", "酒吧报酬月结拨付", "官方售票");
        assertThat(texts(sheet(other, otherProject).path("missing_config"))).containsExactly("酒吧报酬月结拨付");

        configure(type("bar_payroll_transfer", "拨付"));
        data(save(other, otherProject, FEBRUARY, "bar_payroll_transfer", passed()));
        jdbc.update("UPDATE finance_daily_closes SET status='locked', locked_at=now() WHERE scope_id=?", otherProject);
        data(send(other, "/api/v1/finance/period-closes", Map.of("idempotency_key", key(), "project_id", otherProject, "period_month", FEBRUARY)));
    }

    /** 1123-R1：再卖一张美团 80.00 元的票，本综合体官方售票、渠道售票都要核对，另一个综合体仍都不列。修前本综合体没有「官方售票」。 */
    @Test
    void officialAndChannelTicketsAreBothListedWhereTheyWereSold() throws Exception {
        RequestPostProcessor other = web.staff("u_fffc_oth_" + s, "staff", otherProject, null, EXECUTE);
        ticketPaid("miniapp", 10_000);
        ticketPaid("meituan", 8_000);
        assertThat(texts(sheet(finance, project).path("missing_config")))
                .containsExactlyInAnyOrder("供应链成本", "酒吧报酬月结拨付", "官方售票", "渠道售票");
        assertThat(texts(sheet(other, otherProject).path("missing_config"))).isEmpty();
    }

    // ───────── 造数与请求 ─────────

    /** 二月在本综合体按某个销售渠道卖出并付清的一张票。 */
    private void ticketPaid(String channel, long cent) {
        String order = "to_" + channel + "_" + s;
        jdbc.update("INSERT INTO ticket_types(id,ticket_name,base_calendar_price_mode,status,created_at,updated_at)"
                + " VALUES(?,'四流核对门票','fixed','active',now(),now())", "tt_" + order);
        jdbc.update("INSERT INTO ticket_orders(id,order_no,ticket_type_id,quantity,sales_channel,amount_cent,pay_status,issue_status,status,created_at,updated_at,"
                + "project_id) VALUES(?,?,?,1,?,?,'paid','issued','created',now(),now(),?)", order, order, "tt_" + order, channel, cent, project);
        paidIntent("ticket_order", order, cent);
    }

    /** 二月在本综合体买成的一张停车抵免券。 */
    private void parkingVoucherPaid() {
        String order = "pvo_fffc_" + s;
        String customer = "cus_fffc_" + s;
        jdbc.update("INSERT INTO customers(id,phone,masked_phone,status,created_at,updated_at) VALUES(?,?,'***','active',now(),now())", customer, "enc:v1:" + customer);
        jdbc.update("INSERT INTO voucher_definitions(id,name,voucher_kind,redeem_method,settlement_mode,status,transferable,created_at,updated_at)"
                + " VALUES(?,'停车抵免券','parking','parking_payment','none','active',FALSE,now(),now())", "vd_" + order);
        jdbc.update("INSERT INTO voucher_instances(id,definition_id,customer_id,code,source_type,source_ref,status,issued_at,created_at,updated_at)"
                + " VALUES(?,?,?,?,'purchase',?,'issued',now(),now(),now())", "vi_" + order, "vd_" + order, customer, "vi_" + order, order);
        String intent = paidIntent("parking_voucher", order, 500);
        jdbc.update("INSERT INTO parking_voucher_orders(id,project_id,customer_id,amount_cent,credit_minutes,payment_intent_id,receiver_entity_id,status,paid_at,"
                + "voucher_instance_id,idempotency_key) VALUES(?,?,?,500,120,?,'be_fffc','paid',TIMESTAMPTZ '2026-02-20 12:00:00+08',?,?)",
                order, project, customer, intent, "vi_" + order, order);
    }

    /** 同一位客人二月在本综合体付成的一笔停车费。 */
    private void parkingFeePaid() {
        String payment = "pp_fffc_" + s;
        jdbc.update("INSERT INTO parking_sessions(id,project_id,vendor_session_ref,plate_no,entered_at,status)"
                + " VALUES(?,?,?,'粤A00001',TIMESTAMPTZ '2026-02-20 10:00:00+08','in_lot')", "ps_" + payment, project, payment);
        String intent = paidIntent("parking_fee", payment, 2_000);
        jdbc.update("INSERT INTO parking_payments(id,project_id,session_id,customer_id,amount_cent,payment_intent_id,status,paid_at,grace_until,receiver_entity_id,"
                + "idempotency_key) VALUES(?,?,?,?,2000,?,'paid',TIMESTAMPTZ '2026-02-20 12:00:00+08',TIMESTAMPTZ '2026-02-20 12:15:00+08','be_fffc',?)",
                payment, project, "ps_" + payment, "cus_fffc_" + s, intent, payment);
    }

    /** 真实付款确认写出内部核算台账行，落账时刻改到二月。 */
    private String paidIntent(String businessType, String businessId, long cent) {
        String intent = "pi_" + businessId;
        jdbc.update("INSERT INTO finance_payment_intents(id,business_order_type,business_order_id,amount_cent,currency,channel,status,created_at,updated_at)"
                + " VALUES(?,?,?,?,'CNY','wechat','created',now(),now())", intent, businessType, businessId, cent);
        financeService.markPaymentIntentSucceeded(intent);
        assertThat(jdbc.update("UPDATE ar_ap_items SET created_at=TIMESTAMPTZ '2026-02-20 12:00:00+08' WHERE source_type=? AND source_id=?",
                businessType, intent)).isEqualTo(1);
        return intent;
    }

    /** 一行二月落账的酒吧报酬月结拨付。 */
    private void ledger(String projectId) {
        String id = "arap_fffc_" + projectId;
        jdbc.update("""
                INSERT INTO ar_ap_items(id,item_no,direction,counterparty_id,source_type,source_id,amount_cent,paid_amount_cent,
                    unpaid_amount_cent,currency,due_date,status,created_at,updated_at,project_id)
                VALUES(?,?,'payable','be_fffc','bar_payroll_transfer',?,100,0,100,'CNY',DATE '2026-02-28','pending_payment',
                    TIMESTAMPTZ '2026-02-20 12:00:00+08',now(),?)""", id, id, id, projectId);
    }

    /** 最高权限提交、今天起生效的配置（直接批准）。 */
    @SafeVarargs
    private void configure(Map<String, Object>... types) throws Exception {
        Map<String, Object> body = Map.of("idempotency_key", key(), "types", List.of(types), "effective_from",
                LocalDate.now(LocalZone.ID).toString(), "reason", "按制度配置");
        assertThat(data(send(web.master(), "/api/v1/finance/four-flow-configs", body)).path("status").asText()).isEqualTo("approved");
    }

    /** 一类业务：四项名称为「前缀1～4」，方法为「前缀方法1～4」。 */
    private static Map<String, Object> type(String key, String prefix) {
        List<Object> items = new ArrayList<>();
        for (int i = 1; i <= 4; i++) {
            items.add(Map.of("name", prefix + i, "method", prefix + "方法" + i));
        }
        return Map.of("type", key, "items", items);
    }

    @SuppressWarnings("unchecked")
    private static List<Object> items(Map<String, Object> type) {
        return (List<Object>) type.get("items");
    }

    private static Map<String, Object> result(int itemNo, String result, String note) {
        Map<String, Object> item = new HashMap<>();
        item.put("item_no", itemNo);
        item.put("result", result);
        item.put("note", note);
        return item;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object>[] passed() {
        return new Map[] {result(1, "passed", null), result(2, "passed", null), result(3, "passed", null), result(4, "passed", null)};
    }

    /** 每项都带页面上看到的名称与方法。 */
    @SafeVarargs
    private MvcResult save(RequestPostProcessor who, String projectId, String month, String type, Map<String, Object>... results) throws Exception {
        for (Map<String, Object> item : results) {
            item.put("name", SEEN.get(type) + item.get("item_no"));
            item.put("method", SEEN.get(type) + "方法" + item.get("item_no"));
        }
        return send(who, BASE, Map.of("idempotency_key", key(), "project_id", projectId, "period_month", month, "type", type,
                "results", List.of(results)));
    }

    private MvcResult send(RequestPostProcessor who, String path, Map<String, Object> body) throws Exception {
        return mockMvc.perform(post(path).with(who).contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsString(body))).andReturn();
    }

    private MvcResult view(RequestPostProcessor who, String projectId, String month) throws Exception {
        return mockMvc.perform(get(BASE).param("project_id", projectId).param("period_month", month).with(who)).andReturn();
    }

    private JsonNode sheet(RequestPostProcessor who, String projectId) throws Exception {
        return data(view(who, projectId, FEBRUARY));
    }

    private static List<String> texts(JsonNode array) {
        List<String> texts = new ArrayList<>();
        array.forEach(node -> texts.add(node.asText()));
        return texts;
    }

    private String key() {
        return "fffc-" + s + "-" + (++seq);
    }

    private JsonNode data(MvcResult result) throws Exception {
        assertThat(result.getResponse().getStatus()).as(text(result)).isEqualTo(200);
        return json.readTree(text(result)).path("data");
    }

    private void assertRefused(MvcResult result, int status, String code) throws Exception {
        assertThat(result.getResponse().getStatus()).as(text(result)).isEqualTo(status);
        assertThat(json.readTree(text(result)).path("detail_code").asText()).isEqualTo(code);
    }

    /** 本综合体二月填这一类被 400 拒绝时的中文说明。 */
    @SafeVarargs
    private String message(String type, Map<String, Object>... results) throws Exception {
        MvcResult refused = isolated(() -> save(finance, project, FEBRUARY, type, results));
        assertRefused(refused, 400, "VALIDATION_FAILED");
        return json.readTree(text(refused)).path("message").asText();
    }

    private static String text(MvcResult result) throws Exception {
        return result.getResponse().getContentAsString(StandardCharsets.UTF_8);
    }

    private interface Request {
        MvcResult perform() throws Exception;
    }

    /** 预期失败的请求放在保存点里发（同 FinanceFourFlowConfigProdHttpTests.isolated）。 */
    private MvcResult isolated(Request call) {
        TransactionTemplate savepoint = new TransactionTemplate(transactions);
        savepoint.setPropagationBehavior(TransactionDefinition.PROPAGATION_NESTED);
        return savepoint.execute(tx -> {
            try {
                MvcResult result = call.perform();
                tx.setRollbackOnly();
                return result;
            } catch (Exception error) {
                throw new IllegalStateException(error);
            }
        });
    }
}
