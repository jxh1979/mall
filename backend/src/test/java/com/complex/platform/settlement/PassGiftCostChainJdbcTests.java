package com.complex.platform.settlement;

// 文件版本：V0.03

import static com.complex.platform.settlement.RouteFeeRetroFixture.at;
import static com.complex.platform.settlement.RouteFeeRetroFixture.parts;
import static com.complex.platform.support.DailyCloseFixture.markRangeFinal;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.complex.platform.common.BusinessDayResolver;
import com.complex.platform.governance.review.SupervisorReviewService;
import com.complex.platform.security.BrowserDeviceRegistry;
import com.complex.platform.support.StaffRequestFixture;
import com.complex.platform.support.WebLoginFixture;
import com.complex.platform.ticketing.SettlementSettledEvent;
import com.complex.platform.ticketing.VerificationReversedEvent;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.jayway.jsonpath.JsonPath;
import jakarta.servlet.http.Cookie;
import java.nio.charset.StandardCharsets;
import java.sql.Timestamp;
import java.security.KeyPairGenerator;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.YearMonth;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.assertj.core.api.SoftAssertions;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.util.AopTestUtils;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.request.RequestPostProcessor;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Transactional;

/**
 * 第十八批 DO 段（赠送权益预估成本链）真实链路用例：规则经真实生产登录链（网页登录拿浏览器设备编号 Cookie，第十八批裁决 6）、真实授权链与
 * 真实复核写入，请求体按前端蛇形键；出票走真实监听、核销走真实结算消费者、撤销核销走真实冲正消费者、月结走真实引擎；夹具随测试事务回滚。
 */
@AutoConfigureMockMvc
@ActiveProfiles("prod")
@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:postgresql://127.0.0.1:5432/complex_test",
        "spring.datasource.username=complex",
        "spring.datasource.password=${COMPLEX_DATABASE_PASSWORD:complex_dev_pwd}",
        "complex.database.credential-separation.enforced=false",
        "refund.tiered_authorization.enabled=true",
        "complex.auth.production.seed-admin.username=p0_gift_chain_admin",
        "complex.auth.production.seed-admin.password=p0_gift_chain_password",
        "ticket.credential.signing.secret=prod-test-ticket-signing-secret-32-bytes-minimum",
        "bar.invitation.signing.secret=prod-test-bar-invitation-signing-secret-32-bytes-minimum",
        "compliance.wecom.webhook.signing.secret=prod-test-wecom-webhook-signing-secret-32-bytes-minimum",
        "keyvault.keys.pii=prod-test-pii-keyvault-secret-32-bytes-minimum",
        "keyvault.keys.pii-index=prod-test-pii-index-blind-secret-32-bytes-minimum"
})
@Transactional
class PassGiftCostChainJdbcTests {

    private static final String CFG = "/api/v1/settlement/config";
    private static final String PASSWORD = "gift-chain-probe-password";
    private static final YearMonth MONTH = YearMonth.of(2016, 7);

    @DynamicPropertySource
    static void masterPublicKey(DynamicPropertyRegistry registry) throws Exception {
        String key = Base64.getEncoder().encodeToString(KeyPairGenerator.getInstance("Ed25519").generateKeyPair().getPublic().getEncoded());
        registry.add("complex.auth.master.public-key", () -> key);
    }

    @Autowired private MockMvc mockMvc;
    @Autowired private ObjectMapper json;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private ApplicationEventPublisher events;
    @Autowired private SettlementSettledConsumer settled;
    @Autowired private RouteFeeShares shares;
    @Autowired private SupervisorReviewService reviews;
    @Autowired private PlatformTransactionManager transactions;
    @Autowired private BusinessDayResolver businessDays;
    @Autowired private SettlementConfigScheduledActivationService activation;
    @Autowired private TicketDistributionSettlementService settlement;
    @Autowired private SettlementReversedConsumer reversed;

    /**
     * 522-R1（ENUM:52「第三步仅对酒吧份额继续扣减——先扣赠送权益预估成本……池金额在售票时随订单固化」；追-132「枚举 52 只『对酒吧份额』扣；
     * 现在误扣的已登记另改」）：本票种配了平台票种特例按票计 500（结算配置员起草、另一人批准、到日转正），票只含游乐入场、不覆盖酒吧，
     * 出票不建池快照。核销：结算事实不计提赠送权益预估成本（改前首笔核销误扣 500）；月结：预扣实付表里这条规则没有预扣（改前预扣 500）。
     */
    @Test
    void barlessTicketAccruesNothing() throws Exception {
        RouteFeeRetroFixture f = new RouteFeeRetroFixture(jdbc, null, events, settled, shares, reviews, transactions, businessDays);
        String park = f.merchant("park", "amusement");
        String approver = "usr_pgcc_ap_" + f.s;
        f.staffs.staff(approver, "staff", f.project, null, "settlement.config.manage", "settlement.config.view");
        // 1135-R2：下面的规则不带综合体、全国通用，批准人的角色也要勾「可以查看全部项目」。
        jdbc.update("UPDATE roles SET view_all_projects = TRUE WHERE id = ?", "role_" + approver);
        Session drafter = webLogin("usr_rf395_cfg_" + f.s); // 夹具建的结算配置员
        LocalDate tomorrow = businessDays.businessDate(null, null, Instant.now()).plusDays(1);
        send(drafter, CFG + "/pass-gift-cost", """
                {"idempotency_key": "pgcc-%s", "ticket_type_id": "%s", "prededuct_mode": "by_ticket_amount",
                 "ticket_gift_amount_cent": 500, "ticket_gift_amount_min_cent": 500, "ticket_gift_amount_max_cent": 500,
                 "effective_from": "%s"}""".formatted(f.s, f.type, tomorrow)).andExpect(status().isOk());
        String draft = jdbc.queryForObject("SELECT id FROM pass_gift_cost_configs WHERE ticket_type_id = ? AND project_id IS NULL AND is_draft",
                String.class, f.type);
        send(webLogin(approver), CFG + "/pass_gift_cost/" + draft + "/activate", null).andExpect(status().isOk());
        activation.activateDue(Instant.now().plus(Duration.ofDays(1)));
        String rule = jdbc.queryForObject("SELECT id FROM pass_gift_cost_configs WHERE ticket_type_id = ? AND project_id IS NULL"
                + " AND NOT is_draft AND status = 'active'", String.class, f.type);

        String order = f.orderOnly(at(MONTH.atDay(10), 14), 8_000L);
        String ticket = f.ticket(order, 1, 1, parts(park, 8_000L));
        f.issue(order);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM pass_pool_snapshots WHERE ticket_instance_id = ?", Integer.class, ticket))
                .as("不含酒吧入场：不建池快照").isZero();
        String fact = f.verify(ticket, park, 1, at(MONTH.atDay(12), 21));

        assertThat(jdbc.queryForObject("SELECT gift_cost_cent FROM settlement_transactions WHERE id = ?", Long.class, fact))
                .as("核销不计提赠送权益预估成本").isZero();
        String bill = settlement.settleMonth(f.project, MONTH);
        assertThat(jdbc.queryForObject("SELECT COALESCE(SUM(accrued_cost_cent), 0) FROM pass_gift_cost_variance_ledger"
                + " WHERE bill_id = ? AND config_id = ?", Long.class, bill, rule))
                .as("预扣实付表里这条规则没有预扣").isZero();
    }

    /**
     * 521-R1（追-143「追溯不套，格子删掉，登记」；第十八批第 11 条「相关选项与说明一起删掉」）：赠送权益预估成本规则不再有「每月封顶」。
     * 结算配置员按旧请求多带 monthly_cap_amount_cent 提交，照常落草案（多带的键按默认忽略）；草案不存这一项、留痕不记，
     * 待复核摘要与平台默认摘要都不显示（改前草案存 100、留痕记 100、待复核摘要带「封顶100分」）。综合服务费的月度封顶不动。
     */
    @Test
    void passGiftCostNoLongerKeepsMonthlyCap() throws Exception {
        RouteFeeRetroFixture f = new RouteFeeRetroFixture(jdbc, null, events, settled, shares, reviews, transactions, businessDays);
        Session drafter = webLogin("usr_rf395_cfg_" + f.s); // 夹具建的结算配置员
        LocalDate tomorrow = businessDays.businessDate(null, null, Instant.now()).plusDays(1);
        send(drafter, CFG + "/pass-gift-cost", """
                {"idempotency_key": "pgcc-cap-%s", "ticket_type_id": "%s", "prededuct_mode": "by_ticket_amount",
                 "ticket_gift_amount_cent": 500, "ticket_gift_amount_min_cent": 500, "ticket_gift_amount_max_cent": 500,
                 "monthly_cap_amount_cent": 100, "effective_from": "%s"}""".formatted(f.s, f.type, tomorrow)).andExpect(status().isOk());
        String draft = jdbc.queryForObject("SELECT id FROM pass_gift_cost_configs WHERE ticket_type_id = ? AND project_id IS NULL AND is_draft",
                String.class, f.type);
        Long cap = jdbc.queryForObject("SELECT monthly_cap_amount_cent FROM pass_gift_cost_configs WHERE id = ?", Long.class, draft);
        List<String> audits = jdbc.queryForList("SELECT metadata::text FROM audit_events"
                + " WHERE event_name = 'settlement.config.pass_gift_cost_configs.updated' AND business_id = ?", String.class, draft);
        String overview = read(drafter, CFG + "/overview");
        List<String> pending = JsonPath.read(overview, "$.data.pending_drafts[?(@.id == '" + draft + "')].summary");
        List<String> defaults = JsonPath.read(overview, "$.data.platform_defaults[?(@.key == 'pass_gift_cost')].value");
        assertThat(audits).hasSize(1);
        assertThat(pending).hasSize(1);
        assertThat(defaults).hasSize(1);

        SoftAssertions.assertSoftly(soft -> {
            soft.assertThat(cap).as("草案不存每月封顶").isNull();
            soft.assertThat(audits.get(0)).as("留痕不记每月封顶").doesNotContain("monthly_cap_amount_cent");
            soft.assertThat(pending.get(0)).as("待复核摘要不显示封顶").contains("整额500分").doesNotContain("封顶");
            soft.assertThat(defaults.get(0)).as("平台默认摘要不显示每月封顶").doesNotContain("每月封顶");
        });
    }

    /**
     * 520-R1（追-142「算 3 杯；平时的预扣登记一起改」；BSM:780「每一次入场都是一份完整全新的票权益……该窗口内票面附带的各项权益按完整一份配足」；
     * ENUM:52「试算不通过的配置无效、不得生效」）：三次通票 90 元（酒吧入场 3 次）配一杯平台出资赠饮、可用 3 次，目录价 30 元。结算配置员经真实登录把
     * 本综合体本票种改按件计：赠送按 3 杯 × 30 元＝90 元、每份 30 元，最不利一份池 30.00 − 通路费 0.18 − 销售渠道费 3.34 − 30.00 ＝ −3.52 元，
     * 409 PASS_POOL_NEGATIVE（改前按 1 杯 30 元摊成每份 10 元，池 16.48 元，照常落草案）。
     */
    @Test
    void byItemThreeVisitFloorCountsEveryCup() throws Exception {
        String s = UUID.randomUUID().toString().replace("-", "").substring(0, 10);
        PoolTrialFixture fx = new PoolTrialFixture(jdbc, s);
        String bar = fx.bar("a");
        String type = "tt_pgcc_" + s;
        jdbc.update("""
                INSERT INTO ticket_types (id, ticket_name, base_calendar_price_mode, stock_required, status, weekday_price_cent,
                    weekend_price_cent, created_at, updated_at)
                VALUES (?, '三次通票', 'fixed_price', FALSE, 'published', 9000, 9000, now(), now())""", type);
        String code = "sku_pgcc_" + s;
        jdbc.update("INSERT INTO internal_price_catalog (id, item_code, merchant_id, category, item_name, price_cent, status, is_draft,"
                + " updated_by, created_at, updated_at) VALUES (?, ?, ?, 'beverage', '赠酒一杯', 3000, 'active', FALSE, 'seed_pgcc', now(), now())",
                code, code, bar);
        threeTimes(type, "entry", bar, null, 9_000L, null);
        threeTimes(type, "gift_drink", bar, code, 0L, "platform_funded");
        jdbc.update("""
                INSERT INTO comprehensive_service_fee_configs (id, project_id, merchant_id, ticket_type_id, fee_bps, monthly_cap_amount_cent,
                    status, is_draft) VALUES (?, ?, NULL, ?, 0, NULL, 'active', FALSE)""", "csfc_pgcc_" + s, fx.project, type);
        String drafter = "usr_pgcc_dr_" + s;
        new StaffRequestFixture(jdbc).staff(drafter, "staff", fx.project, null, "settlement.config.manage", "settlement.config.view");
        LocalDate tomorrow = businessDays.businessDate(fx.project, null, Instant.now()).plusDays(1);

        MvcResult result = send(webLogin(drafter), CFG + "/pass-gift-cost", """
                {"idempotency_key": "pgcc-bi-%s", "project_id": "%s", "ticket_type_id": "%s", "prededuct_mode": "by_item",
                 "effective_from": "%s"}""".formatted(s, fx.project, type, tomorrow)).andReturn();

        assertThat(result.getResponse().getStatus()).as("按 3 杯算池变负，不让改").isEqualTo(409);
        JsonNode body = json.readTree(result.getResponse().getContentAsString(StandardCharsets.UTF_8));
        assertThat(body.path("detail_code").asText()).isEqualTo("PASS_POOL_NEGATIVE");
        assertThat(body.path("message").asText()).contains("三次通票", "最低实付 90.00 元", "池差 3.52 元");
    }

    /**
     * 523-R1（操作员 2026-12-01「所有的审批当然是遵从这个审批版本对应的那个时间的呀」；rules-decided 第 2 条；追-134「以后入场的归到新版」；
     * BSM:521「已发生的业务一律按当时生效的版本计算」）：本综合体本票种先按票计 6000（v1，结算配置员起草、另一人批准、到日转正）卖出三次票 T1，
     * 再换成 9000（v2）卖出 T2；两张票都在本月两个营业日入场，T1 第 2 日、T2 第 1 日各兑付赠饮 3000。预扣实付表按规则：v1 预扣 4000、实付 3000、
     * 差额 +1000；v2 预扣 6000、实付 3000、差额 +3000（改前实付全按月结时的现行版归 v2：v1 4000/0/+4000、v2 6000/6000/0）。
     * 账单头赠付预扣、实付、差额三数合计不变（GET 账单列表只作守卫）。
     */
    @Test
    void paidFollowsSnapshotVersion() throws Exception {
        RouteFeeRetroFixture f = new RouteFeeRetroFixture(jdbc, null, events, settled, shares, reviews, transactions, businessDays);
        String bar = f.merchant("bar", "bar");
        String approver = "usr_pgcc_ap_" + f.s;
        f.staffs.staff(approver, "staff", f.project, null, "settlement.config.manage", "settlement.config.view");
        String viewer = "usr_pgcc_fv_" + f.s;
        f.staffs.staff(viewer, "staff", f.project, null, "finance.settlement.view");
        Session drafter = webLogin("usr_rf395_cfg_" + f.s); // 夹具建的结算配置员
        Session checker = webLogin(approver);

        String v1 = rule(f, drafter, checker, 6_000L);
        String o1 = f.orderOnly(at(MONTH.atDay(3), 14), 30_000L);
        String t1 = f.ticket(o1, 1, 3, parts(bar, 30_000L));
        f.issue(o1);
        String v2 = rule(f, drafter, checker, 9_000L);
        String o2 = f.orderOnly(at(MONTH.atDay(4), 14), 30_000L);
        String t2 = f.ticket(o2, 1, 3, parts(bar, 30_000L));
        f.issue(o2);
        f.verify(t1, bar, 1, at(MONTH.atDay(5), 21));
        payable(f.verify(t1, bar, 2, at(MONTH.atDay(6), 21)), bar, 3_000L);
        payable(f.verify(t2, bar, 1, at(MONTH.atDay(5), 22)), bar, 3_000L);
        f.verify(t2, bar, 2, at(MONTH.atDay(7), 21));
        String bill = settlement.settleMonth(f.project, MONTH);

        assertThat(jdbc.queryForList("SELECT config_id || '|' || SUM(accrued_cost_cent) || '|' || SUM(actual_paid_cent) || '|' || SUM(variance_cent)"
                + " FROM pass_gift_cost_variance_ledger WHERE bill_id = ? GROUP BY config_id", String.class, bill))
                .as("实付按该票快照的规则版本归").containsExactlyInAnyOrder(v1 + "|4000|3000|1000", v2 + "|6000|3000|3000");
        JsonNode head = json.readTree(read(webLogin(viewer), "/api/v1/settlement/bills?projectId=" + f.project + "&month=" + MONTH))
                .path("data").get(0);
        assertThat(List.of(head.path("gift_cost_cent").asLong(), head.path("gift_actual_paid_cent").asLong(), head.path("gift_variance_cent").asLong()))
                .as("账单头赠付三数合计不变").containsExactly(10_000L, 6_000L, 4_000L);
    }

    /**
     * 524-R1、524-R2（决策台账 FS-021 裁决 4「单独列追收、按原月重算」、裁决 6；操作员 2026-12-01 答已-9「自动冲回」；BSM:1760「已封账历史账单不回改，
     * 跨月退款和调整在当期生成冲正」；BSM:804「每一段冲回都生成反向结算记录，不覆盖原归属、原计算与原结算记录」）：本综合体本票种按票计 6000（v1）卖出
     * 三次票 T1，上月两个营业日入场，第 2 日另兑付一杯赠饮 3000；上月单结付后：①本月只撤销第 2 日那次入场——本月预扣实付表出一条追收行（原月＝上月月初、
     * 规则 v1）预扣 −2000、实付 0（撤销入场不会自动收回那杯赠饮）；②那杯赠饮的兑付本身也被冲正、收回 3000——追收行合计预扣 −2000、实付 −3000、
     * 差额 +1000。上月单的台账行不变，重跑本月单不增行；账单列表本月单赠付预扣撤销追收 −2000、赠付实付 −3000（实付之差进赠付实付）、赠付差额 0
     * （不含追收行）。改前本月单没有追收行。
     *
     * <p>原月已结付时冲正落在当前时刻（SettlementReversedConsumer.reversalBusinessAt），撤销所在月只能是当前营业月：本月取冲正落账那一刻按综合体营业日
     * （BusinessDayResolver.businessDate，与 reversalBusinessAt 定原月同一方法）所属的月，上月取夹具建档那一刻营业日所属月的前一个月。每月 1 日 10:00 前
     * 营业日仍属上月末日，本月即上个自然月、上月再往前一个月；23 点后营业日仍属当天；两种时点入场都在上月、冲正都落在本月月窗里，不跳过。
     */
    @Test
    void crossMonthReversalRecoveredInCurrentMonth() throws Exception {
        RouteFeeRetroFixture f = new RouteFeeRetroFixture(jdbc, null, events, settled, shares, reviews, transactions, businessDays);
        String bar = f.merchant("bar", "bar");
        String approver = "usr_pgcc_ap_" + f.s;
        f.staffs.staff(approver, "staff", f.project, null, "settlement.config.manage", "settlement.config.view");
        String viewer = "usr_pgcc_fv_" + f.s;
        f.staffs.staff(viewer, "staff", f.project, null, "finance.settlement.view");
        String v1 = rule(f, webLogin("usr_rf395_cfg_" + f.s), webLogin(approver), 6_000L); // 夹具建的结算配置员起草
        YearMonth m0 = YearMonth.from(f.today).minusMonths(1);
        String order = f.orderOnly(at(m0.atDay(3), 14), 30_000L);
        String t1 = f.ticket(order, 1, 3, parts(bar, 30_000L));
        String drinkEnt = f.entitlement("ent_gd_" + t1, "gift_drink", order, t1, bar, 1, 0L, Timestamp.from(at(m0.atDay(3), 14)));
        f.issue(order);
        f.verify(t1, bar, 1, at(m0.atDay(5), 21));
        String entry = f.verify(t1, bar, 2, at(m0.atDay(6), 21));
        String drink = giftDrink(f, order, t1, drinkEnt, bar, at(m0.atDay(6), 22));
        payable(drink, bar, 3_000L);
        String m0Bill = settlement.settleMonth(f.project, m0);
        jdbc.update("UPDATE settlement_bills SET status = 'settled', settled_at = now() WHERE id = ?", m0Bill);
        List<String> m0Rows = ledgerRows(m0Bill);

        YearMonth m1 = YearMonth.from(businessDays.businessDate(f.project, null, reverse(entry, "ent_" + t1 + "_" + bar, order, bar)));
        markRangeFinal(jdbc, "project", f.project, f.today, m1.atEndOfMonth());
        markRangeFinal(jdbc, "bar", bar, f.today, m1.atEndOfMonth());
        String bill = settlement.settleMonth(f.project, m1);
        assertThat(recovery(bill)).as("只撤销入场：追收行只有预扣之差，不会自动收回那杯赠饮")
                .containsExactly(m0.atDay(1) + "|" + v1 + "|-2000|0|-2000");

        reverse(drink, drinkEnt, order, bar);
        receivable(drink, bar, 3_000L);
        settlement.settleMonth(f.project, m1);
        List<String> rows = ledgerRows(bill);
        settlement.settleMonth(f.project, m1);

        assertThat(recovery(bill)).as("赠饮兑付本身也冲正收回：实付再记负数")
                .containsExactly(m0.atDay(1) + "|" + v1 + "|-2000|-3000|1000");
        assertThat(ledgerRows(bill)).as("重跑本月单不增行").isEqualTo(rows);
        assertThat(ledgerRows(m0Bill)).as("原月行不改").isEqualTo(m0Rows);
        JsonNode head = json.readTree(read(webLogin(viewer), "/api/v1/settlement/bills?projectId=" + f.project + "&month=" + m1))
                .path("data").get(0);
        assertThat(List.of(head.path("gift_recovery_cent").asLong(), head.path("gift_actual_paid_cent").asLong(), head.path("gift_variance_cent").asLong()))
                .as("赠付预扣撤销追收单列；实付之差进赠付实付；赠付差额不含追收行").containsExactly(-2_000L, -3_000L, 0L);
    }

    /**
     * 711-R1（决策台账 FS-021 裁决 4「单独列追收、按原月重算」；BSM:1760「已封账历史账单不回改，跨月退款和调整在当期生成冲正」；追-61「记执行当月，
     * 单列一行写来自哪几个月」；规矩 19；JDQ2-21、JDQ2-23、JDQ2-24）：主体 G 是本综合体赠送权益与通票酒吧份额的收款主体（项目级收入归属直插），本票种
     * 按票计 6000（夹具直插，不走结算配置写入口），票款付款时固化通路费 180；上月两个营业日入场、第 2 日兑付一杯赠饮 3000，上月单结付后本月撤销第 2 日
     * 入场与那杯赠饮的兑付。财务经真实网页登录查本月「主体收入成本利润」：赠送权益兑付并入本月单追收行的实付之差 −3000、说明「含跨月撤销追回（所属上月）」；
     * 渠道费并入的跨月撤销冲减同样写这句；收入项带「跨月撤销核销按原月重算之差在当期冲减（所属上月）」。上月照旧：赠送权益兑付 3000、不带说明。
     * 改前本月赠送权益兑付为 0 不出项，渠道费与收入项不带说明。
     *
     * <p>撤销所在月同 {@link #crossMonthReversalRecoveredInCurrentMonth}：取冲正落账那一刻按综合体营业日所属的月，上月取夹具建档那一刻营业日所属月的
     * 前一个月，每月 1 日营业日切点前与 23 点后都不变红、不跳过。</p>
     */
    @Test
    void crossMonthGiftReversalShowsInEntityProfit() throws Exception {
        RouteFeeRetroFixture f = new RouteFeeRetroFixture(jdbc, null, events, settled, shares, reviews, transactions, businessDays);
        String bar = f.merchant("bar", "bar");
        String entity = "be_pgcc_" + f.s;
        jdbc.update("INSERT INTO business_entities (id, entity_name, entity_role, status, created_at, updated_at)"
                + " VALUES (?, ?, 'management_company', 'active', now(), now())", entity, "赠付追收主体" + f.s);
        for (String stream : List.of("pass_gift_cost", "all_pass_ticket")) {
            jdbc.update("INSERT INTO revenue_stream_attribution (id, project_id, revenue_stream, management_entity_id, beneficiary_kind, status,"
                    + " updated_by, updated_at) VALUES (?, ?, ?, ?, 'entity', 'active', 'tester', now())", "rsa_pgcc_" + stream + "_" + f.s,
                    f.project, stream, entity);
        }
        f.giftCost(6_000L);
        YearMonth m0 = YearMonth.from(f.today).minusMonths(1);
        String order = f.order(at(m0.atDay(3), 14), 30_000L, 180L, f.route(60, 1, "active", m0.atDay(1)));
        String t1 = f.ticket(order, 1, 3, parts(bar, 30_000L));
        String drinkEnt = f.entitlement("ent_gd_" + t1, "gift_drink", order, t1, bar, 1, 0L, Timestamp.from(at(m0.atDay(3), 14)));
        f.issue(order);
        f.verify(t1, bar, 1, at(m0.atDay(5), 21));
        String entry = f.verify(t1, bar, 2, at(m0.atDay(6), 21));
        String drink = giftDrink(f, order, t1, drinkEnt, bar, at(m0.atDay(6), 22));
        payable(drink, bar, 3_000L);
        String m0Bill = settlement.settleMonth(f.project, m0);
        jdbc.update("UPDATE settlement_bills SET status = 'settled', settled_at = now() WHERE id = ?", m0Bill);

        YearMonth m1 = YearMonth.from(businessDays.businessDate(f.project, null, reverse(entry, "ent_" + t1 + "_" + bar, order, bar)));
        reverse(drink, drinkEnt, order, bar);
        receivable(drink, bar, 3_000L);
        markRangeFinal(jdbc, "project", f.project, f.today, m1.atEndOfMonth());
        markRangeFinal(jdbc, "bar", bar, f.today, m1.atEndOfMonth());
        String bill = settlement.settleMonth(f.project, m1);
        assertThat(jdbc.queryForObject("SELECT SUM(actual_paid_cent) FROM pass_gift_cost_variance_ledger WHERE bill_id = ?"
                + " AND recovery_original_month IS NOT NULL", Long.class, bill)).as("前置：本月单追收行实付之差").isEqualTo(-3_000L);
        Map<String, Long> diffs = settlement.uncoveredRecoveryDiffs(f.project, m1).get(m0Bill);
        long channel = diffs.getOrDefault("channel:bar", 0L);
        long ticket = diffs.getOrDefault("bar", 0L) + diffs.getOrDefault("gift", 0L);
        assertThat(channel).as("前置：撤销入场冲回酒吧份额的通路费").isNegative();
        assertThat(ticket).as("前置：撤销入场冲回酒吧份额与赠送权益预估成本").isNegative();

        RequestPostProcessor viewer = new WebLoginFixture(mockMvc, jdbc).staff("usr_pgcc_ep_" + f.s, "staff", f.project, null,
                "finance.entity_tax.view");
        JsonNode thisMonth = profit(viewer, entity, m1);
        JsonNode lastMonth = profit(viewer, entity, m0);
        String original = "（所属 " + RetroText.month(m0) + "）";
        SoftAssertions.assertSoftly(soft -> {
            soft.assertThat(item(thisMonth, "cost_items", "cost_type", "gift_redemption")).as("赠送权益兑付并入追收行实付之差、写所属原月")
                    .isEqualTo("-3000|含跨月撤销追回" + original);
            soft.assertThat(item(thisMonth, "cost_items", "cost_type", "channel_fee")).as("渠道费并入的跨月撤销冲减同样写所属原月")
                    .isEqualTo(channel + "|含跨月撤销追回" + original);
            soft.assertThat(item(thisMonth, "revenue_items", "income_type", "ticket")).as("收入项带跨月撤销冲减说明")
                    .isEqualTo(ticket + "|跨月撤销核销按原月重算之差在当期冲减" + original);
            soft.assertThat(item(lastMonth, "cost_items", "cost_type", "gift_redemption")).as("上月照旧、不带说明").isEqualTo("3000|");
        });
    }

    /** 财务查「主体收入成本利润」（真实请求形状，蛇形键），返回 data。 */
    private JsonNode profit(RequestPostProcessor who, String entity, YearMonth month) throws Exception {
        return json.readTree(mockMvc.perform(get("/api/v1/finance/entity-taxes/profits").param("business_entity_id", entity)
                        .param("start_month", month.toString()).param("end_month", month.toString()).with(who))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8)).path("data");
    }

    /** 收入或成本分项里 key＝type 那一项的「金额|说明」（说明为空写空串；没有这一项返回空串）。 */
    private static String item(JsonNode data, String field, String key, String type) {
        for (JsonNode n : data.path(field)) {
            if (type.equals(n.path(key).asText())) {
                return n.path("amount_cent").asLong() + "|" + (n.hasNonNull("note") ? n.path("note").asText() : "");
            }
        }
        return "";
    }

    /** 结算配置员起草本综合体本票种按票计 cent（明天生效），另一人批准，到日转正；返回现行规则编号。 */
    private String rule(RouteFeeRetroFixture f, Session drafter, Session checker, long cent) throws Exception {
        LocalDate tomorrow = businessDays.businessDate(f.project, null, Instant.now()).plusDays(1);
        send(drafter, CFG + "/pass-gift-cost", """
                {"idempotency_key": "pgcc-v-%s-%d", "project_id": "%s", "ticket_type_id": "%s", "prededuct_mode": "by_ticket_amount",
                 "ticket_gift_amount_cent": %d, "ticket_gift_amount_min_cent": %d, "ticket_gift_amount_max_cent": %d,
                 "effective_from": "%s"}""".formatted(f.s, cent, f.project, f.type, cent, cent, cent, tomorrow)).andExpect(status().isOk());
        String draft = jdbc.queryForObject("SELECT id FROM pass_gift_cost_configs WHERE project_id = ? AND ticket_type_id = ? AND is_draft",
                String.class, f.project, f.type);
        send(checker, CFG + "/pass_gift_cost/" + draft + "/activate", null).andExpect(status().isOk());
        activation.activateDue(Instant.now().plus(Duration.ofDays(1)));
        return jdbc.queryForObject("SELECT id FROM pass_gift_cost_configs WHERE project_id = ? AND ticket_type_id = ? AND NOT is_draft"
                + " AND status = 'active'", String.class, f.project, f.type);
    }

    /** 赠饮兑付：平台按内部结算价向提供方挂应付，挂在该次核销上（同 S7 用例 seedPayable）。 */
    private void payable(String fact, String merchant, long cent) {
        arAp("payable", fact, merchant, cent);
    }

    /** 赠饮兑付冲正：对冲应收，挂在同一次核销上、方向相反（生产由酒吧域冲销该结算应付；同 S7 用例 seedReceivableOffset）。 */
    private void receivable(String fact, String merchant, long cent) {
        arAp("receivable", fact, merchant, cent);
    }

    private void arAp(String direction, String fact, String merchant, long cent) {
        String id = "arap_pgcc_" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
        jdbc.update("""
                INSERT INTO ar_ap_items (id, item_no, direction, counterparty_id, source_type, source_id, amount_cent, paid_amount_cent,
                    unpaid_amount_cent, currency, due_date, accounting_period, status, created_at, updated_at)
                SELECT ?, ?, ?, ?, 'pass_drink_settlement', verification_id, ?, 0, ?, 'CNY', CURRENT_DATE + 30, to_char(business_at, 'YYYY-MM'),
                       'open', now(), now()
                  FROM settlement_transactions WHERE id = ?""", id, "NO-" + id, direction, merchant, cent, cent, fact);
    }

    /** 一杯赠饮的核销（真实结算消费者；同 RouteFeeRetroFixture.verify 直调本体，留在测试事务里看得到夹具）。返回事实编号。 */
    private String giftDrink(RouteFeeRetroFixture f, String order, String ticket, String entitlement, String bar, Instant at) {
        String vid = "v_pgcc_gd_" + f.s;
        SettlementSettledConsumer target = AopTestUtils.getUltimateTargetObject(settled);
        target.onSettlementSettled(new SettlementSettledEvent(vid, at, entitlement, order, f.type, "gift_drink", bar, 1, 1, 1, 0L,
                at.plusSeconds(86_400L * 30), null, null, null, f.project, ticket));
        return "st_vs_" + vid;
    }

    /** 撤销一次核销（真实冲正消费者，直调本体：生产在提交后另开事务跑）。返回冲正落账时刻。 */
    private Instant reverse(String fact, String entitlement, String order, String merchant) {
        String vid = fact.substring("st_vs_".length());
        SettlementReversedConsumer target = AopTestUtils.getUltimateTargetObject(reversed);
        target.onVerificationReversed(new VerificationReversedEvent(vid, "rv_" + vid, entitlement, order, merchant, 1));
        return jdbc.queryForObject("SELECT business_at FROM settlement_transactions WHERE id = ?", Timestamp.class, "st_vr_rv_" + vid)
                .toInstant();
    }

    /** 本单预扣实付表的追收行（按原月 × 规则合计）：原月|规则|预扣|实付|差额。 */
    private List<String> recovery(String bill) {
        return jdbc.queryForList("SELECT recovery_original_month || '|' || config_id || '|' || SUM(accrued_cost_cent) || '|' || SUM(actual_paid_cent)"
                + " || '|' || SUM(variance_cent) FROM pass_gift_cost_variance_ledger WHERE bill_id = ? AND recovery_original_month IS NOT NULL"
                + " GROUP BY recovery_original_month, config_id", String.class, bill);
    }

    /** 本单预扣实付表全部行（按编号）。 */
    private List<String> ledgerRows(String bill) {
        return jdbc.queryForList("SELECT row_to_json(l)::text FROM pass_gift_cost_variance_ledger l WHERE bill_id = ? ORDER BY id", String.class, bill);
    }

    /** 给票种绑一条每份可用 3 次的权益（模板归属该商户；目录码只给赠饮）。 */
    private void threeTimes(String type, String entitlementType, String merchant, String catalogCode, long componentPrice, String costBearer) {
        String template = "et_pgcc_" + entitlementType + "_" + type;
        jdbc.update("""
                INSERT INTO entitlement_templates (id, name, entitlement_type, default_total_times, default_value_cent, status, merchant_id,
                    catalog_item_code, created_at, updated_at) VALUES (?, ?, ?, 3, 0, 'active', ?, ?, now(), now())""",
                template, "三次通票权益模板" + System.nanoTime() % 1_000_000, entitlementType, merchant, catalogCode);
        jdbc.update("""
                INSERT INTO ticket_type_entitlements (id, ticket_type_id, entitlement_template_id, quantity, total_times, num_people,
                    value_amount_cent, component_price_cent, cost_bearer, created_at, updated_at)
                VALUES (?, ?, ?, 1, 3, 1, 0, ?, ?, now(), now())""", "b_" + template, type, template, componentPrice, costBearer);
    }

    // ---- 请求 ----

    private record Session(Cookie access, Cookie csrf, Cookie device) {
    }

    /** 网页登录（账号与角色由夹具建，这里只补登录口令）。 */
    private Session webLogin(String userId) throws Exception {
        jdbc.update("""
                INSERT INTO auth_credentials (user_id, password_hash, password_algo, failed_attempt_count, locked_until,
                                              password_changed_at, status, created_at, updated_at)
                VALUES (?, ?, 'bcrypt', 0, NULL, now(), 'active', now(), now())""", userId, new BCryptPasswordEncoder(10).encode(PASSWORD));
        MvcResult login = mockMvc.perform(post("/api/v1/auth/login").contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsString(Map.of("login_name", userId, "password", PASSWORD))))
                .andExpect(status().isOk())
                .andReturn();
        return new Session(login.getResponse().getCookie("admin_access_token"), login.getResponse().getCookie("XSRF-TOKEN"),
                login.getResponse().getCookie(BrowserDeviceRegistry.COOKIE));
    }

    private ResultActions send(Session who, String path, String body) throws Exception {
        MockHttpServletRequestBuilder request = post(path).cookie(who.access(), who.csrf(), who.device())
                .header("X-XSRF-TOKEN", who.csrf().getValue())
                .header("X-Terminal-Type", "web");
        return mockMvc.perform(body == null ? request : request.contentType(MediaType.APPLICATION_JSON).content(body));
    }

    private String read(Session who, String path) throws Exception {
        return mockMvc.perform(get(path).cookie(who.access(), who.csrf(), who.device()).header("X-Terminal-Type", "web"))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
    }
}
