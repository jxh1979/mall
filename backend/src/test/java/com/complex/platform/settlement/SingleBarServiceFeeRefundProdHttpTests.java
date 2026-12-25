package com.complex.platform.settlement;

// 文件版本：V0.04

import static com.complex.platform.settlement.RouteFeeRetroFixture.at;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import com.complex.platform.merchantbilling.MerchantAmountChangeNotifier;
import com.complex.platform.support.DailyCloseFixture;
import com.complex.platform.support.EntityTaxFixture;
import com.complex.platform.support.InternalPayDayFixtures;
import com.complex.platform.support.PaymentConfirmationFixture;
import com.complex.platform.support.TestSecurityActors;
import com.complex.platform.support.TicketSalesContractTestFixtures;
import com.complex.platform.support.WebLoginFixture;
import com.complex.platform.ticketing.TicketRewardFacts;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.charset.StandardCharsets;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.time.YearMonth;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.assertj.core.api.SoftAssertions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.RequestPostProcessor;
import org.springframework.transaction.annotation.Transactional;

/**
 * 第十八批 DU 段第 517 条 517-R1、517-R2（BSM:755「跨月退款仍重算原计费月，在当前账期生成关联原计费月的调整，不改变当前计费月的封顶额度」；BSM:1761
 * 「已封账历史账单不回改，跨月退款和调整在当期生成冲正」；BSM:1788「一个周期一旦关账，这个已核算月份的费用就不能再改」；附一类比追-124「算退票当月；现在退票
 * 改回原月的旧毛病登记」、追-61「记执行当月，单列一行写来自哪几个月」；18DU 控制席判定第 517 条 1～5 点）：单店门票整张退票，退款成功时刻所属该酒吧营业月
 * 不是计费月的（不论原月过没过账），原锁定费那部分在退票当月单列「门票综合服务费退票调整（所属原月）」，原月的分红、主体收入与利润不动；同月退票照旧从当月
 * 剔除重算；酒吧分红方案没选门票域的不计。
 * 第 518 条 518-R1、518-R2（BSM:1598「凡涉及商户应收应付金额发生变化的事项一律短信通知，包括结算金额出账与调整……通知中写明金额、原因与异议截止日期」；
 * 18DU 控制席判定第 518 条 1～6 点）：退票把已过账的服务费账单冲小或列出应退时，退票当天给酒吧发一条调整短信（不管原账单到没到出账日）；出账短信写冲正、
 * 重述链后的净额，净额 0 不发；退票应退到它的出账日不再逐笔发。
 *
 * <p>prod 档：售票员、退票审批人与财务走真实网页登录（WebLoginFixture），售票走后台下单 → 登记现金收款 → 确认收款 → 出票，退票走发起 → 换人批准 → 确认拨付，
 * 分红走 computeDividendStatements 与单据详情、主体利润走 getEntityTaxProfit，都是真实 HTTP、蛇形键；月结过账直调真实引擎（过账只按 source_type＝
 * single_bar_service_fee 取单店服务费那几行，不断言钱路显示名）。付款确认审批（不属本段）、分红方案、税费登记、最终标记、门票综合服务费配置为夹具直插；
 * 短信出口用 spy 只看调用。售出月固定 2013-09（出票前把付款成功时刻挪到 2013-09-10 12:00），当前月按该酒吧营业日取。夹具随测试事务回滚。</p>
 * <p>N2 的追溯由配置员网页登录提交、最高权限挑战签名登录（web.master()）在统一审批里批准即执行；追溯补退付账日规则为夹具直插。</p>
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
class SingleBarServiceFeeRefundProdHttpTests {

    private static final YearMonth SOLD = YearMonth.of(2013, 9);
    private static final String ORDERS = "/api/v1/ticketing/orders";
    private static final String REFUNDS = "/api/v1/ticketing/refunds";
    /** 分红主行说明（JDU-05）。 */
    private static final String MAIN = "单一酒吧门票综合服务费（计费月＝售出月，同月整张退款剔除后按月封顶，跨月退票在退票当月单列退票调整；计费月 2013-09）";
    /** 分红单退票调整行说明（JDU-05）。 */
    private static final String REFUND_LINE = "门票综合服务费退票调整（所属 2013 年 9 月）";
    /** 第 518 条调整短信开头（JDU-11、JDU-12）。 */
    private static final String SMS = "门票综合服务费调整（退票，所属 2013 年 9 月）：";

    @DynamicPropertySource
    static void masterPublicKey(DynamicPropertyRegistry registry) {
        WebLoginFixture.masterPublicKey(registry);
    }

    @Autowired private MockMvc mockMvc;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private ObjectMapper json;
    @Autowired private TicketDistributionSettlementService settlement;
    @Autowired private SettlementPostingService posting;
    @Autowired private SingleBarServiceFeeService fees;
    @Autowired private com.complex.platform.contract.ContractRepository contracts;
    @Autowired private MerchantSettlementStatementNoticeJob notice;
    @Autowired private ApplicationEventPublisher events;
    @MockitoSpyBean private MerchantAmountChangeNotifier notifier;

    private final String s = String.valueOf(System.nanoTime());
    private final String project = "sbr_prj_" + s;
    private final String bar = "sbr_bar_" + s;
    private final String type = "sbr_tt_" + s;
    private final String platformCo = "sbr_be_p_" + s;
    private final String barCo = "sbr_be_b_" + s;
    private final String plan = "divp_sbr_" + s;
    private RequestPostProcessor seller;
    private RequestPostProcessor approver;
    private RequestPostProcessor finance;
    private WebLoginFixture web;
    private int seq;

    @BeforeEach
    void seed() throws Exception {
        InternalPayDayFixtures.seed(jdbc);
        jdbc.update("INSERT INTO projects (id, venue_type, name, status, created_at, updated_at) VALUES (?, 'complex', '退票调整综合体', 'active', now(), now())",
                project);
        jdbc.update("INSERT INTO merchants (id, merchant_name, merchant_type, status, project_id, created_at, updated_at)"
                + " VALUES (?, ?, 'bar', 'active', ?, now(), now())", bar, "退票调整酒吧" + s, project);
        jdbc.update("INSERT INTO business_entities (id, entity_name, entity_role, status, created_at, updated_at)"
                + " VALUES (?, ?, 'management_company', 'active', now(), now()), (?, ?, 'management_company', 'active', now(), now())",
                platformCo, "娱乐平台公司" + s, barCo, "退票调整酒吧经营公司" + s);
        jdbc.update("INSERT INTO revenue_stream_attribution (id, project_id, revenue_stream, management_entity_id, beneficiary_kind, status, updated_by,"
                + " updated_at) VALUES (?, ?, 'ticket_service_fee', ?, 'entity', 'active', 'tester', DATE '2013-01-01')", "rsa_sbr_" + s, project, platformCo);
        // 单店门票：每张 500.00 元、一次入场、票种允许退款，已发布、有已批准的销售合同。
        jdbc.update("""
                INSERT INTO ticket_types (id, ticket_name, base_calendar_price_mode, weekday_price_cent, weekend_price_cent, holiday_price_cent,
                    stock_required, status, validity_days, bar_id, refundable, created_at, updated_at)
                VALUES (?, ?, 'flat', 50000, 50000, 50000, FALSE, 'published', 1, ?, TRUE, now(), now())""", type, "退票调整单店门票" + s, bar);
        String entry = "sbr_et_" + s;
        jdbc.update("INSERT INTO entitlement_templates (id, name, entitlement_type, default_total_times, default_value_cent, status, merchant_id,"
                + " entitlement_kind, consumption_window, created_at, updated_at) VALUES (?, ?, 'entry', 1, 50000, 'active', ?, 'virtual', 'per_use',"
                + " now(), now())", entry, "退票调整单店入场" + s, bar);
        jdbc.update("INSERT INTO ticket_type_entitlements (id, ticket_type_id, entitlement_template_id, quantity, total_times, num_people,"
                + " value_amount_cent, component_price_cent, created_at, updated_at) VALUES (?, ?, ?, 1, 1, 1, 50000, 50000, now(), now())",
                "sbr_b_" + s, type, entry);
        TicketSalesContractTestFixtures.approvedPublished(jdbc, json, type, project, bar);
        // 售票合同夹具把酒吧经营主体改成了项目公司，这里挂回酒吧自己的经营主体（分红与主体利润按它取）。
        jdbc.update("UPDATE merchants SET business_entity_id = ? WHERE id = ?", barCo, bar);
        // 本酒吧本票种门票综合服务费 5%、不封顶，已生效：一张 500.00 元的票费 25.00 元。
        jdbc.update("INSERT INTO comprehensive_service_fee_configs (id, project_id, merchant_id, ticket_type_id, fee_bps, monthly_cap_amount_cent,"
                + " status, is_draft) VALUES (?, ?, ?, ?, 500, NULL, 'active', FALSE)", "csfc_sbr_" + s, project, bar, type);
        // 月度分红方案（已生效），收入域只有门票；经营主体各月税费登记已生效（第十八批裁决 42）。
        jdbc.update("INSERT INTO dividend_plans (id, merchant_id, principal_user_id, platform_share_bps, period_type, revenue_domains,"
                + " include_inventory_cost, status, payout_pay_slot, effective_from, reason, period_min_months, period_max_months, principal_type,"
                + " arrears_offset_enabled, platform_share_min_bps, platform_share_max_bps) VALUES (?, ?, 'usr_sbr_principal', 6000, 'monthly', 'ticket',"
                + " TRUE, 'active', 1, DATE '2000-01-01', '工商登记持股比例', 1, 12, 'individual', FALSE, 5000, 9000)", plan, bar);
        EntityTaxFixture.taxDeclaredForAllMonths(jdbc, bar);
        web = new WebLoginFixture(mockMvc, jdbc);
        seller = web.staff("usr_sbr_s_" + s, "staff", project, null, "ticket.order.create", "ticket.order.read", "finance.payment_intent.create",
                "finance.payment.register", "ticket.ticket.issue", "ticket.refund.request");
        approver = web.staff("usr_sbr_a_" + s, "staff", project, null, "ticket.refund.approve");
        finance = web.staff("usr_sbr_f_" + s, "staff", project, null, "finance.dividend.manage", "finance.dividend.view", "finance.entity_tax.view");
    }

    /**
     * A1（JDU-01、JDU-02、JDU-05～07）：2013-09 卖出两张（费 25＋25 元），月结过账、月账单 50.00 元付清，9 月分红主行 −50.00 元；本月整张退一张。
     * 调整行记本月、退票调整 −25.00 元、没有追溯；9 月分红主行仍 −50.00 元（说明改为「同月整张退款剔除后按月封顶，跨月退票在退票当月单列退票调整」），
     * 本月分红单列 +25.00 元「门票综合服务费退票调整（所属 2013 年 9 月）」；娱乐平台公司 9 月收入仍 50.00 元、本月 −25.00 元写所属月；酒吧经营主体
     * 9 月成本仍 50.00 元，本月单列「费用·门票综合服务费退票调整（单店门票）」−25.00 元、不进追溯项与本月服务费项；方案改成不含门票域后本月没有这一行。
     * 改前原月一重算就变成 25.00 元、本月没有调整行：断言红。
     */
    @Test
    void crossMonthRefundIsListedInRefundMonthAndLeavesSoldMonth() throws Exception {
        List<String> tickets = sell(at(SOLD.atDay(10), 12));
        markFinal(SOLD);
        postMonth();
        assertThat(receivables()).as("前置：9 月月账单 50.00 元").containsExactly(5_000L);
        jdbc.update("UPDATE ar_ap_items SET paid_amount_cent = amount_cent, unpaid_amount_cent = 0, status = 'settled'"
                + " WHERE direction = 'receivable' AND source_type = 'single_bar_service_fee' AND counterparty_id = ?", bar);
        assertThat(feeLines(statement(SOLD))).as("前置：9 月分红主行").singleElement().asString().startsWith("-5000|");
        YearMonth now = fees.businessMonth(project, bar, Instant.now());
        ready(now);

        String refund = refundOk(tickets.get(0));

        Map<String, Object> adjustment = adjustment(refund);
        List<String> sold = feeLines(statement(SOLD));
        List<String> current = feeLines(statement(now));
        JsonNode platformSold = profit(platformCo, SOLD);
        JsonNode platformNow = profit(platformCo, now);
        JsonNode barSold = profit(barCo, SOLD);
        JsonNode barNow = profit(barCo, now);
        jdbc.update("UPDATE dividend_plans SET revenue_domains = 'bar' WHERE id = ?", plan);
        List<String> noTicketDomain = feeLines(statement(now));
        SoftAssertions.assertSoftly(soft -> {
            soft.assertThat(adjustment.get("accounting_period")).as("调整行记退票当月").isEqualTo(now.toString());
            soft.assertThat(adjustment.get("refund_carried")).as("原锁定费那部分改计到退票当月").isEqualTo(-2_500L);
            soft.assertThat(adjustment.get("carried_cent")).as("没有追溯部分").isEqualTo(0L);
            soft.assertThat(sold).as("9 月分红主行不动").containsExactly("-5000|" + MAIN);
            soft.assertThat(current).as("本月分红单列退票调整").containsExactly("2500|" + REFUND_LINE);
            soft.assertThat(item(platformSold, "revenue_items", "income_type", "ticket")).as("平台主体 9 月收入不动").isEqualTo("5000|");
            soft.assertThat(item(platformNow, "revenue_items", "income_type", "ticket")).as("平台主体本月收入写退票调整所属月")
                    .isEqualTo("-2500|单一酒吧门票综合服务费退票调整（所属 2013 年 9 月）");
            soft.assertThat(item(barSold, "cost_items", "cost_type", "expense_ticket_service_fee")).as("酒吧主体 9 月成本不动").isEqualTo("5000|");
            soft.assertThat(item(barNow, "cost_items", "cost_type", "expense_ticket_service_fee_refund_adjust")).as("酒吧主体本月单列退票调整")
                    .isEqualTo("-2500|");
            soft.assertThat(item(barNow, "cost_items", "cost_type", "expense_ticket_service_fee_retro")).as("不进追溯项").isEmpty();
            soft.assertThat(item(barNow, "cost_items", "cost_type", "expense_ticket_service_fee")).as("不进本月服务费项").isEmpty();
            soft.assertThat(noTicketDomain).as("方案不含门票域的不计退票调整").isEmpty();
        });
    }

    /** A2（守护，JDU-02「同月照现状」）：本月 1 日 12:00 卖出两张、本月整张退一张：不改计（退票调整 0），本月分红只有主行、直接扣成 −25.00 元，没有退票调整行。 */
    @Test
    void sameMonthRefundStaysInBillingMonth() throws Exception {
        YearMonth now = fees.businessMonth(project, bar, Instant.now());
        List<String> tickets = sell(at(now.atDay(1), 12));
        ready(now);

        String refund = refundOk(tickets.get(0));

        assertThat(adjustment(refund).get("refund_carried")).isEqualTo(0L);
        assertThat(feeLines(statement(now))).containsExactly("-2500|" + MAIN.replace("2013-09", now.toString()));
    }

    /**
     * A3（JDU-03 控制席自定「不论原月过没过账」）：2013-09 卖出两张、还没月结就本月整张退一张，再月结过账：9 月账单按退后的数出 25.00 元（BSM:755），
     * 调整行没有冲小、退票调整 −25.00 元；9 月分红主行仍 −50.00 元，本月单列退票调整 +25.00 元；没有调整短信（JDU-14）。改前 9 月分红 −25.00 元、本月没有
     * 调整行：断言红。
     */
    @Test
    void refundBeforePostingIsStillListedInRefundMonth() throws Exception {
        List<String> tickets = sell(at(SOLD.atDay(10), 12));
        markFinal(SOLD);
        YearMonth now = fees.businessMonth(project, bar, Instant.now());
        ready(now);

        String refund = refundOk(tickets.get(0));
        postMonth();

        Map<String, Object> adjustment = adjustment(refund);
        List<Long> bill = receivables();
        List<String> sold = feeLines(statement(SOLD));
        List<String> current = feeLines(statement(now));
        SoftAssertions.assertSoftly(soft -> {
            soft.assertThat(bill).as("9 月账单按退后的数出").containsExactly(2_500L);
            soft.assertThat(adjustment.get("pending_cut_cent")).as("没过账，没有冲小").isEqualTo(0L);
            soft.assertThat(adjustment.get("refund_carried")).as("原月没过账也改计到退票当月").isEqualTo(-2_500L);
            soft.assertThat(sold).as("9 月分红主行不动").containsExactly("-5000|" + MAIN);
            soft.assertThat(current).as("本月分红单列退票调整").containsExactly("2500|" + REFUND_LINE);
        });
        verify(notifier, never()).notifyAfterCommit(any(), eq("adjustment"), anyLong(), any(), any(), any(), any(), any());
    }

    /**
     * N1（第 518 条，18DU 控制席判定第 518 条 1、2、6 点；附一类比追-122「都用原来的」）：9 月月账单 50.00 元已过账未付，本月整张退一张——退票当天给酒吧发一条
     * 调整短信（事件 adjustment，金额 25.00 元，正文「待付由 50.00 元减为 25.00 元，付款日不变」，异议截止沿用原账单的，幂等键 sbf-refund:退款号）；
     * 退款事实重放不再发。改前退票不发任何短信：断言红。
     */
    @Test
    void refundCutNotifiesMerchantSameDay() throws Exception {
        List<String> tickets = sell(at(SOLD.atDay(10), 12));
        markFinal(SOLD);
        postMonth();
        String bill = bill();
        LocalDate deadline = deadline(bill);

        String refund = refundOk(tickets.get(0));
        events.publishEvent(new TicketRewardFacts.Refunded(refund));

        verify(notifier).notifyAfterCommit(eq(bar), eq("adjustment"), eq(2_500L), eq(SMS + "待付由 50.00 元减为 25.00 元，付款日不变"), eq(deadline),
                isNull(), eq(project), eq("sbf-refund:" + refund));
        verify(notifier, times(1)).notifyAfterCommit(any(), eq("adjustment"), anyLong(), any(), any(), any(), any(), any());
    }

    /**
     * N2（第 518 条，18DU 控制席判定第 518 条 1、2 点；BSM:1598；附一类比追-44、追-113）：9 月月账单 50.00 元付清后追溯改 8%、另挂补收 30.00 元也付清，本月整张退一张——
     * 退票当天给酒吧发一条调整短信，退票应退 25.00 元与追溯冲回 15.00 元两段、合计 40.00 元，没有冲小段，异议截止取退票应退那笔自己的，幂等键 sbf-refund:退款号，
     * 只发这一条。改前退票不发：断言红。（收尾复核 R1 由 SettlementConfigRetroServiceFee395Tests 挪入本 prod 档类，造数与断言不变。）
     */
    @Test
    void refundAfterRetroNotifiesOnceWithBothParts() throws Exception {
        List<String> tickets = sell(at(SOLD.atDay(10), 12));
        markFinal(SOLD);
        postMonth();
        String paid = "UPDATE ar_ap_items SET paid_amount_cent = amount_cent, unpaid_amount_cent = 0, status = 'settled'"
                + " WHERE direction = 'receivable' AND source_type = 'single_bar_service_fee' AND counterparty_id = ?";
        jdbc.update(paid, bar);
        retroTo8Percent();
        assertThat(receivables()).as("前置：原账单 50.00 元付清，另挂追溯补收 30.00 元").containsExactlyInAnyOrder(5_000L, 3_000L);
        jdbc.update(paid, bar);
        clearInvocations(notifier);

        String refund = refundOk(tickets.get(0));

        verify(notifier).notifyAfterCommit(eq(bar), eq("adjustment"), eq(4_000L), eq(SMS + "退给您 25.00 元（退票应退）；退给您 15.00 元（追溯冲回）"),
                eq(deadline("arap_sbf_tk_" + refund)), isNull(), eq(project), eq("sbf-refund:" + refund));
        verify(notifier, times(1)).notifyAfterCommit(any(), eq("adjustment"), anyLong(), any(), any(), any(), any(), any());
    }

    /**
     * N3（第 518 条 518-R2，JDU-13；18DU 控制席判定第 518 条 1、4 点）：9 月月账单过账后还没到出账日（付款时点行的可查看时刻挪到明天），本月整张退一张——当天照发调整
     * 短信；到出账日的出账短信写冲小后的净额 25.00 元。再退第二张冲成 0：当天调整短信「待付由 25.00 元减为 0.00 元」，出账短信不再发这张账单。改前出账短信写原数
     * 50.00 元：断言红。
     */
    @Test
    void statementSmsWritesNetAfterCutAndSkipsZero() throws Exception {
        List<String> tickets = sell(at(SOLD.atDay(10), 12));
        markFinal(SOLD);
        postMonth();
        String bill = bill();
        jdbc.update("UPDATE internal_payable_schedules SET visible_at = now() + interval '1 day' WHERE ar_ap_item_id = ?", bill);
        Instant visible = jdbc.queryForObject("SELECT visible_at FROM internal_payable_schedules WHERE ar_ap_item_id = ?", Timestamp.class, bill)
                .toInstant();
        LocalDate deadline = deadline(bill);

        refundOk(tickets.get(0));
        notice.notifyVisibleStatements(visible);

        verify(notifier).notifyAfterCommit(eq(bar), eq("settlement_statement"), eq(2_500L), any(), any(), any(), any(), eq(bill));
        verify(notifier).notifyAfterCommit(eq(bar), eq("adjustment"), eq(2_500L), eq(SMS + "待付由 50.00 元减为 25.00 元，付款日不变"), eq(deadline),
                isNull(), eq(project), any());

        clearInvocations(notifier);
        String second = refundOk(tickets.get(1));
        notice.notifyVisibleStatements(visible);

        verify(notifier).notifyAfterCommit(eq(bar), eq("adjustment"), eq(2_500L), eq(SMS + "待付由 25.00 元减为 0.00 元，付款日不变"), eq(deadline),
                isNull(), eq(project), eq("sbf-refund:" + second));
        verify(notifier, never()).notifyAfterCommit(any(), eq("settlement_statement"), anyLong(), any(), any(), any(), any(), eq(bill));
    }

    /**
     * N4（第 518 条，18DU 控制席判定第 518 条 1～3 点，JDU-12；附一类比追-44「出账日照旧，同一份追溯不重复逐条发」）：9 月月账单 50.00 元付清后本月整张退一张——
     * 退票当天一条调整短信「退给您 25.00 元（退票应退）」，没有冲小段，异议截止取这笔退票应退自己的；到它的出账日不再逐笔发出账短信。改前退票当天不发：断言红。
     */
    @Test
    void paidBillRefundDueNotifiedSameDayNotAtStatement() throws Exception {
        List<String> tickets = sell(at(SOLD.atDay(10), 12));
        markFinal(SOLD);
        postMonth();
        jdbc.update("UPDATE ar_ap_items SET paid_amount_cent = amount_cent, unpaid_amount_cent = 0, status = 'settled'"
                + " WHERE direction = 'receivable' AND source_type = 'single_bar_service_fee' AND counterparty_id = ?", bar);

        String refund = refundOk(tickets.get(0));
        String due = "arap_sbf_tk_" + refund;
        notice.notifyVisibleStatements(jdbc.queryForObject("SELECT visible_at FROM internal_payable_schedules WHERE ar_ap_item_id = ?",
                Timestamp.class, due).toInstant());

        verify(notifier).notifyAfterCommit(eq(bar), eq("adjustment"), eq(2_500L), eq(SMS + "退给您 25.00 元（退票应退）"), eq(deadline(due)),
                isNull(), eq(project), eq("sbf-refund:" + refund));
        verify(notifier, never()).notifyAfterCommit(any(), eq("settlement_statement"), anyLong(), any(), any(), any(), any(), eq(due));
    }

    /**
     * 第 766 条 766-R1（BSM:755「在当前账期生成关联原计费月的调整」；规矩 94）：9 月月账单 50.00 元没付，本月退一张只冲小 9 月、本月综合账单没有这一行；
     * 剩下 25.00 元付清后再退一张，9 月仍是 25.00 元，本月到出账日后单列一行应退 25.00 元写明所属 9 月。改前 9 月变成 0：断言红。
     */
    @Test
    void refundDueIsItsOwnLineInTheRefundMonthBill() throws Exception {
        List<String> tickets = sell(at(SOLD.atDay(10), 12));
        markFinal(SOLD);
        postMonth();
        YearMonth now = fees.businessMonth(project, bar, Instant.now());
        RequestPostProcessor shop = web.staff("usr_sbr_m_" + s, "staff", null, bar, "merchant.billing.view");

        String cut = refundOk(tickets.get(0));
        assertThat(billLines(shop, SOLD)).as("没付清的直接冲小原月").containsExactly("门票综合服务费|2500");
        assertThat(billLines(shop, now)).isEmpty();
        jdbc.update("UPDATE ar_ap_items SET paid_amount_cent = amount_cent, unpaid_amount_cent = 0, status = 'settled' WHERE id = ?",
                "arap_sbf_bl_" + cut);

        String refund = refundOk(tickets.get(1));
        assertThat(billLines(shop, now)).as("应退没到出账日不列").isEmpty();
        jdbc.update("UPDATE internal_payable_schedules SET visible_at = now() - interval '1 hour' WHERE ar_ap_item_id = ?", "arap_sbf_tk_" + refund);
        assertThat(billLines(shop, SOLD)).as("原月账单不变").containsExactly("门票综合服务费|2500");
        assertThat(billLines(shop, now)).containsExactly("门票综合服务费退票应退（所属 2013 年 9 月）|-2500");
    }

    // ───────── 夹具 ─────────

    /** 商户在我的账单看某月综合账单，各行「名目|金额」。 */
    private List<String> billLines(RequestPostProcessor shop, YearMonth month) throws Exception {
        List<String> out = new ArrayList<>();
        data(mockMvc.perform(get("/api/v1/merchant-portal/fee-statement").param("month", month.toString()).with(shop)))
                .path("bill").path("lines").forEach(n -> out.add(n.path("fee_name").asText() + "|" + n.path("amount_cent").asLong()));
        return out;
    }

    /** 售票员按后台网页请求体（蛇形键）下单两张、登记现金收款、确认收款，把付款成功时刻挪到 paidAt 后出票；返回两张票（按序）。 */
    private List<String> sell(Instant paidAt) throws Exception {
        String key = "sbr-sell-" + s + "-" + (++seq);
        JsonNode order = data(postJson(seller, ORDERS, """
                {"idempotency_key": "%s-order", "ticket_type_id": "%s", "quantity": 2, "sales_channel": "admin", "bar_id": "%s"}"""
                .formatted(key, type, bar)));
        String id = order.path("id").asText();
        assertThat(order.path("amount_cent").asLong()).as("前置：两张共 1000.00 元").isEqualTo(100_000L);
        String intent = data(postJson(seller, ORDERS + "/" + id + "/pay-intents", """
                {"idempotency_key": "%s-intent", "business_order_type": "ticket_order", "business_order_id": "%s", "amount_cent": 100000,
                 "currency": "CNY", "channel": "cash"}""".formatted(key, id))).path("id").asText();
        data(postJson(seller, ORDERS + "/" + id + "/confirm-payment", """
                {"idempotency_key": "%s-confirm", "payment_intent_id": "%s"}""".formatted(key, intent)));
        jdbc.update("UPDATE ticket_orders SET paid_at = ? WHERE id = ?", Timestamp.from(paidAt), id);
        data(postJson(seller, ORDERS + "/" + id + "/issue", """
                {"idempotency_key": "%s-issue", "reason": "客人在前台购票"}""".formatted(key)));
        return jdbc.queryForList("SELECT id FROM ticket_instances WHERE order_id = ? ORDER BY seq_in_order", String.class, id);
    }

    /** 售票员按票种规则发起整张退一张，审批人批准，付款确认已通过（夹具），审批人确认已原路退回 → 退款成功；返回退款编号。 */
    private String refundOk(String ticket) throws Exception {
        String order = jdbc.queryForObject("SELECT order_id FROM ticket_instances WHERE id = ?", String.class, ticket);
        // 序号放前面：退款明细编号取退款编号的前 40 位，同一张订单退第二张时长键会撞上第一笔的明细编号。
        String key = "sbr-rf" + (++seq) + "-" + s;
        JsonNode refund = data(postJson(seller, REFUNDS, """
                {"idempotency_key": "%s", "target_id": "%s", "ticket_instance_ids": ["%s"], "reason": "客人使用前申请退票",
                 "reason_code": "ticket_type_rule", "responsible_entity_id": "%s"}""".formatted(key, order, ticket, barCo)));
        String id = refund.path("id").asText();
        data(postJson(approver, REFUNDS + "/" + id + "/approve", """
                {"idempotency_key": "%s-approve", "reason": "票种允许退款，核对后批准"}""".formatted(key)));
        PaymentConfirmationFixture.approved(jdbc, "ticket_refund", id, refund.path("refund_amount_cent").asLong(), "ticket_refund");
        data(postJson(approver, REFUNDS + "/" + id + "/confirm-payout", """
                {"idempotency_key": "%s-payout", "reason": "已原路退回客人"}""".formatted(key)));
        return id;
    }

    /**
     * 追溯改 8%（照 SettlementConfigRetroServiceFee395Tests 的走法）：停掉本酒吧现行版本、换上本票种 8% 自 2013-10-01 生效的一版；配置员网页登录提交自 2013-09-01 起的
     * 追溯（截止空＝生效前一天），最高权限网页登录在统一审批里批准即执行。追溯补退付账日规则（retro_adjustment）为夹具直插。
     */
    private void retroTo8Percent() throws Exception {
        jdbc.update("INSERT INTO internal_pay_day_rules (id, kind, route, statement_day, pay_slot, effective_from, status, reason, submitted_by,"
                + " decided_by, decided_at) VALUES (?, 'route', 'retro_adjustment', 1, 1, DATE '2000-01-01', 'approved', '测试夹具', 'fixture-finance',"
                + " 'fixture-approver', now() - interval '1 day')", "ipdr_sbr_" + s);
        jdbc.update("UPDATE comprehensive_service_fee_configs SET status = 'inactive' WHERE merchant_id = ? AND status = 'active'", bar);
        String config = "csfc_sbr_r_" + s;
        jdbc.update("INSERT INTO comprehensive_service_fee_configs (id, project_id, merchant_id, ticket_type_id, fee_bps, monthly_cap_amount_cent,"
                + " status, is_draft, effective_from) VALUES (?, ?, ?, ?, 800, NULL, 'active', FALSE, DATE '2013-10-01')", config, project, bar, type);
        RequestPostProcessor master = web.master();
        String evidence = data(mockMvc.perform(multipart("/api/v1/evidence/attachments/upload")
                .file(new MockMultipartFile("file", "statement.pdf", "application/pdf", "%PDF-1.4 sbr".getBytes(StandardCharsets.UTF_8)))
                .param("business_type", "settlement_config_retro_application").with(master))).path("id").asText();
        RequestPostProcessor drafter = web.staff("usr_sbr_c_" + s, "staff", project, null, "settlement.config.manage", "settlement.config.view");
        String app = data(postJson(drafter, RouteFeeRetroFixture.BASE + "/retro-applications", """
                {"idempotency_key": "sbr-retro-%s", "config_type": "comprehensive_service_fee", "config_id": "%s", "retro_from": "2013-09-01",
                 "retro_to": null, "reason_category": "entry_error", "reason": "录错", "evidence_attachment_ids": ["%s"]}"""
                .formatted(s, config, evidence))).path("id").asText();
        String review = jdbc.queryForObject("SELECT review_id FROM settlement_config_retro_applications WHERE id = ?", String.class, app);
        data(postJson(master, "/api/v1/platform/supervisor-review/" + review + "/approve", """
                {"decision": "approved", "comment": "已核对", "idempotency_key": "sbr-retro-approve-%s"}""".formatted(s)));
        assertThat(jdbc.queryForObject("SELECT status FROM settlement_config_retro_applications WHERE id = ?", String.class, app))
                .isEqualTo("executed");
    }

    /** 退票调整行：账期、追溯改计、冲小与退票改计（列不存在时按 0，好让改前断言红而不是报错）。 */
    private Map<String, Object> adjustment(String refund) {
        return jdbc.queryForMap("SELECT a.accounting_period, a.carried_cent, a.pending_cut_cent,"
                + " COALESCE((to_jsonb(a) ->> 'refund_carried_cent')::bigint, 0) AS refund_carried"
                + " FROM single_bar_service_fee_adjustments a WHERE a.refund_id = ?", refund);
    }

    /** 月结并过账 2013-09（真实引擎）。 */
    private void postMonth() {
        TestSecurityActors.asPlatformAdmin();
        posting.postBill(settlement.settleMonth(project, SOLD));
    }

    /** 本酒吧单店服务费应收各行金额。 */
    private List<Long> receivables() {
        return jdbc.queryForList("SELECT amount_cent FROM ar_ap_items WHERE direction = 'receivable' AND source_type = 'single_bar_service_fee'"
                + " AND counterparty_id = ? ORDER BY created_at, id", Long.class, bar);
    }

    /** 本酒吧 9 月月账单（单店服务费应收的根行）。 */
    private String bill() {
        return jdbc.queryForObject("SELECT id FROM ar_ap_items WHERE direction = 'receivable' AND source_type = 'single_bar_service_fee'"
                + " AND counterparty_id = ? AND origin_item_id IS NULL", String.class, bar);
    }

    /** 往来付款时点行的异议截止。 */
    private LocalDate deadline(String item) {
        return jdbc.queryForObject("SELECT objection_deadline FROM internal_payable_schedules WHERE ar_ap_item_id = ?", LocalDate.class, item);
    }

    /** 酒吧与项目整月五类标最终。 */
    private void markFinal(YearMonth month) {
        DailyCloseFixture.markRangeFinal(jdbc, "bar", bar, month.atDay(1), month.atEndOfMonth());
        DailyCloseFixture.markRangeFinal(jdbc, "project", project, month.atDay(1), month.atEndOfMonth());
    }

    /** 整月标最终，另补一张该月已确认的空票务分账单（分红正式单、主体收入都要求当月分账已确认）。 */
    private void ready(YearMonth month) {
        markFinal(month);
        jdbc.update("INSERT INTO settlement_bills (id, project_id, period_start, period_end, status) VALUES (?, ?, ?, ?, 'confirmed')",
                "sb_sbr_" + month + "_" + s, project, month.atDay(1), month.atEndOfMonth());
    }

    /** 财务在分红页对本吧出该月正式单（computed 恰本方案一张、没有跳过），再查单据详情；返回详情 data。 */
    private JsonNode statement(YearMonth month) throws Exception {
        JsonNode data = data(postJson(finance, "/api/v1/finance/dividends/statements/compute", """
                {"idempotency_key": "sbr-div-%s-%d", "period_label": "%s", "kind": "official", "merchant_id": "%s"}"""
                .formatted(s, ++seq, month, bar)));
        assertThat(data.path("skipped")).as(data.toString()).isEmpty();
        assertThat(data.path("computed")).as(data.toString()).hasSize(1);
        return data(mockMvc.perform(get("/api/v1/finance/dividends/statements/" + data.path("computed").get(0).path("id").asText()).with(finance)));
    }

    /** 分红单上门票综合服务费各行「金额|说明」。 */
    private static List<String> feeLines(JsonNode statement) {
        List<String> out = new ArrayList<>();
        statement.path("lines").forEach(line -> {
            if ("expense_ticket_service_fee".equals(line.path("line_type").asText())) {
                out.add(line.path("amount_cent").asLong() + "|" + line.path("detail").asText());
            }
        });
        return out;
    }

    /** 财务查该主体该月「主体收入成本利润」。 */
    private JsonNode profit(String entity, YearMonth month) throws Exception {
        return data(mockMvc.perform(get("/api/v1/finance/entity-taxes/profits").param("business_entity_id", entity)
                .param("start_month", month.toString()).param("end_month", month.toString()).with(finance)));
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

    private ResultActions postJson(RequestPostProcessor who, String path, String body) throws Exception {
        return mockMvc.perform(post(path).with(who).contentType(MediaType.APPLICATION_JSON).content(body));
    }

    private JsonNode data(ResultActions call) throws Exception {
        MvcResult result = call.andReturn();
        String body = result.getResponse().getContentAsString(StandardCharsets.UTF_8);
        assertThat(result.getResponse().getStatus()).as(body).isEqualTo(200);
        return json.readTree(body).path("data");
    }

    @Test
    void onlyLastRefundClearsTicketArrears() throws Exception {
        List<String> tickets = sell(at(SOLD.atDay(10), 12));
        markFinal(SOLD);
        postMonth();
        var settlement = TicketArrearsFixture.pending(jdbc, bar, barCo);
        assertThat(contracts.sumUnpaidSettlementArForMerchant(bar, SOLD.minusMonths(1))).isZero();
        assertThat(contracts.sumUnpaidSettlementArForMerchant(bar, SOLD)).isEqualTo(5_000L);
        assertThat(contracts.unpaidSettlementArForMerchant(bar, SOLD).keySet()).containsExactly(bill());

        refundOk(tickets.get(0));
        assertThat(receivables()).containsExactlyInAnyOrder(5_000L, -5_000L, 2_500L);
        assertThat(contracts.sumUnpaidSettlementArForMerchant(bar, SOLD)).isEqualTo(2_500L);
        assertThat(settlement.status()).isEqualTo("arrears_collecting");
        String refund = refundOk(tickets.get(1));
        assertThat(settlement.status()).isEqualTo("settled");
        events.publishEvent(new TicketRewardFacts.Refunded(refund));
        assertThat(settlement.status()).isEqualTo("settled");
    }

    @Test
    void lowerRateClearsOnlyUnpaidTailOfPartiallyPaidFee() throws Exception {
        jdbc.update("UPDATE comprehensive_service_fee_configs SET fee_bps = 1000 WHERE merchant_id = ?", bar);
        sell(at(SOLD.atDay(10), 12));
        markFinal(SOLD);
        postMonth();
        String id = bill();
        jdbc.update("UPDATE ar_ap_items SET paid_amount_cent = 8000, unpaid_amount_cent = 2000, status = 'partial_paid' WHERE id = ?", id);
        var settlement = TicketArrearsFixture.pending(jdbc, bar, barCo);

        retroTo8Percent();

        assertThat(receivables()).containsExactlyInAnyOrder(10_000L, -10_000L, 8_000L);
        assertThat(settlement.status()).isEqualTo("settled");
    }

    @Test
    void voidingAnInvoiceBeforeReissueDoesNotClearArrears() throws Exception {
        sell(at(SOLD.atDay(10), 12));
        markFinal(SOLD);
        postMonth();
        var settlement = TicketArrearsFixture.pending(jdbc, bar, barCo);

        retroTo8Percent();

        assertThat(receivables()).containsExactlyInAnyOrder(5_000L, -5_000L, 8_000L);
        assertThat(settlement.status()).isEqualTo("arrears_collecting");
    }
}
