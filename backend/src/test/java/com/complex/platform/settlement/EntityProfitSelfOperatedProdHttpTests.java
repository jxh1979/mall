package com.complex.platform.settlement;

// 文件版本：V0.06

import static com.complex.platform.settlement.RouteFeeRetroFixture.at;
import static com.complex.platform.settlement.RouteFeeRetroFixture.parts;
import static com.complex.platform.support.DailyCloseFixture.markRangeFinal;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.complex.platform.common.BusinessDayResolver;
import com.complex.platform.governance.review.SupervisorReviewService;
import com.complex.platform.support.WebLoginFixture;
import com.complex.platform.ticketing.SettlementSettledEvent;
import com.complex.platform.ticketing.VerificationReversedEvent;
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
import java.util.UUID;
import org.assertj.core.api.SoftAssertions;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.util.AopTestUtils;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.RequestPostProcessor;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Transactional;

/**
 * 第十八批 DQ 段第 716 条 716-R1、716-R2 与第 552 条 552-R2、552-R3（BSM:1463 / PGM:580「在商户档案上标注为自营的商户视同公司自有」；BSM:753「游乐票与
 * 游乐核销收入统一归游乐公司确认全额」；BSM:1713「娱乐平台公司不取得已核销门票的收入」；第十八批裁决 60；规矩 38、58；JDQ-13；JDQ2-01、JDQ2-02、
 * JDQ2-08、JDQ2-26）：自营酒吧与自营游乐商户不按商户单列，经营主体走平台口径；自营酒吧的店内收入并入、自己付给自己的两边都不计，自营店的销货成本与
 * 费用并入（人工只计别的主体派驻人员的提成拨付与手工录入的）；并入的项写「含自营店：店名」；自营游乐项目不能引用内部结算价。
 *
 * <p>prod 档：财务与游乐公司账号走真实网页登录（WebLoginFixture），查「主体收入成本利润」与设置内部结算价引用都经真实接口与真实授权链（蛇形键）。结算事实
 * 直调真实结算消费者与冲正消费者（生产在提交后另开事务跑，直调本体留在测试事务里看得到夹具），月结走真实引擎；店内定金、出库、费用台账、工资单、
 * 送酒应付与对冲应收、游乐域内结算行与应付为夹具直插。上月取夹具建档那一刻营业日所属月的前一个月，各营业日写死该月的
 * 几号几点，不随运行时刻变红。夹具随测试事务回滚。</p>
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
class EntityProfitSelfOperatedProdHttpTests {

    private static final String BILLS = " JOIN settlement_bills b ON b.id = s.bill_id WHERE b.status IN ('confirmed', 'settled') AND b.period_start = ?";
    private static final YearMonth JUNE = YearMonth.of(2026, 6);
    private static final YearMonth JULY = YearMonth.of(2026, 7);

    @DynamicPropertySource
    static void masterPublicKey(DynamicPropertyRegistry registry) {
        WebLoginFixture.masterPublicKey(registry);
    }

    @Autowired private MockMvc mockMvc;
    @Autowired private ObjectMapper json;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private ApplicationEventPublisher events;
    @Autowired private SettlementSettledConsumer settled;
    @Autowired private SettlementReversedConsumer reversed;
    @Autowired private RouteFeeShares shares;
    @Autowired private SupervisorReviewService reviews;
    @Autowired private PlatformTransactionManager transactions;
    @Autowired private BusinessDayResolver businessDays;
    @Autowired private TicketDistributionSettlementService settlement;
    private int seq;

    /**
     * 716-R1、716-R2：自营酒吧 S 的经营主体是本综合体通票、赠送权益与门票综合服务费的收款主体 E（项目级收入归属直插），对照酒吧 L 租赁、挂另一主体。上月：
     * 一张含 S、L 入场的通票各核一次（S 分得池分账）、S 兑付一杯赠饮（送酒应付 30 元）、S 的单一酒吧门票直付 80 元（售出即出门票综合服务费）、组合通票
     * 指定 S 的有价套餐按内部结算价 40 元直付；S 店内现金结清一单商品 500 元、没收订台定金 100 元、出库成本 300 元、其他费用 12 元、人工三行（本主体工资单月结 50 元、别的主体派驻人员提成拨付 7 元、手工 3 元）；E 发的工资单税前应发 50 元。财务查 E 上月：平台口径；店内对客收入（商品与没收定金）600 元、门票收入＝E 名下份额行三列＋80 元（不含 40 元
     * 套餐、不含单一酒吧门票综合服务费），两项都写「含自营店：S」；没有通票可分配池分账；赠送权益兑付扣掉 30 元、专属直付扣掉 40 元、池内分配扣掉 S 的池分账；
     * 销货成本 300 元、其他费用 12 元、人工 10 元（不含工资单月结那 50 元）都写「含自营店：S」；工资 50 元；没有门票综合服务费成本。L 的主体照旧持股分红口径。
     * 改前 E 名下有酒吧即按持股分红口径：basis 断言红。
     */
    @Test
    void selfOperatedBarFoldsIntoPlatformEntity() throws Exception {
        RouteFeeRetroFixture f = fixture();
        String platformCo = entity(f, "p", "娱乐平台公司");
        String barCo = entity(f, "b", "租赁酒吧经营公司");
        attribute(f, platformCo, "all_pass_ticket", "pass_gift_cost", "ticket_service_fee");
        f.giftCost(1_000L);
        String self = f.merchant("self", "bar");
        selfOperated(self, platformCo);
        String lease = f.merchant("lease", "bar");
        jdbc.update("UPDATE merchants SET business_entity_id = ?, cooperation_form = 'lease' WHERE id = ?", barCo, lease);
        YearMonth m0 = YearMonth.from(f.today).minusMonths(1);

        String pass = f.orderOnly(at(m0.atDay(3), 14), 30_000L);
        String t1 = f.ticket(pass, 1, 1, parts(self, 15_000L, lease, 15_000L));
        String drinkEnt = f.entitlement("ent_gd_" + t1, "gift_drink", pass, t1, self, 1, 0L, Timestamp.from(at(m0.atDay(3), 14)));
        f.issue(pass);
        f.verify(t1, self, 1, at(m0.atDay(5), 21));
        f.verify(t1, lease, 1, at(m0.atDay(5), 22));
        arAp("payable", giftDrink(f, pass, t1, drinkEnt, self, at(m0.atDay(5), 23)), self, 3_000L, null);

        String single = f.orderOnly(at(m0.atDay(4), 14), 8_000L);
        jdbc.update("UPDATE ticket_orders SET bar_id = ? WHERE id = ?", self, single);
        String t2 = f.ticket(single, 1, 1, parts(self, 8_000L));
        f.issue(single);
        // 夹具的门票综合服务费配置费率为 0：售出即登记的本票改成按 10% 计 7 元（只动该票的计费行，不动月结口径）。
        jdbc.update("UPDATE single_bar_service_fee_tickets SET fee_bps = 1000, fee_cent = 700 WHERE parent_ticket_id = ?", t2);
        f.verify(t2, self, 1, at(m0.atDay(6), 21));

        String combo = f.orderOnly(at(m0.atDay(4), 15), 20_000L);
        String t3 = f.ticket(combo, 1, 1, parts(self, 6_000L));
        exclusiveByPrice(f, combo, t3, self, 6_000L, 4_000L, at(m0.atDay(7), 21));

        goodsSale(f, self, 50_000L, at(m0.atDay(8), 20));
        forfeitedDeposit(self, 10_000L, at(m0.atDay(8), 21));
        outbound(self, 30_000L, at(m0.atDay(8), 22));
        String payroll = "sps_eps_" + f.s;
        jdbc.update("INSERT INTO staff_payroll_statements (id, user_id, month, total_cent, payer_company_id) VALUES (?, ?, ?, 5000, ?)",
                payroll, "usr_eps_pay_" + f.s, m0.toString(), platformCo);
        expense("mex_eps_o_" + f.s, self, m0, "other", 1_200L, "manual", null);
        expense("mex_apy_" + payroll, self, m0, "labor", 5_000L, "auto_payroll", payroll);
        String dispatch = ledger("dispatch_commission_transfer", "scl_eps_" + f.s, "payable", "be_eps_z_" + f.s, 700L, m0);
        expense("mex_adc_" + dispatch, self, m0, "labor", 700L, "auto_payroll", dispatch);
        expense("mex_eps_l_" + f.s, self, m0, "labor", 300L, "manual", null);

        String bill = settlement.settleMonth(f.project, m0);
        long poolSelf = sum("SELECT COALESCE(SUM(final_amount_cent), 0) FROM settlement_items WHERE bill_id = ? AND merchant_id = ?"
                + " AND distribution_method NOT IN ('exclusive_full', 'exclusive_recovery')", bill, self);
        long poolAll = sum("SELECT COALESCE(SUM(i.final_amount_cent), 0) FROM settlement_items i JOIN settlement_bill_format_shares s"
                + " ON s.bill_id = i.bill_id AND s.business_format = 'bar'" + BILLS + " AND i.distribution_method NOT IN ('exclusive_full',"
                + " 'exclusive_recovery') AND s.beneficiary_kind = 'entity' AND s.beneficiary_entity_id = ?", m0.atDay(1), platformCo);
        long internalAll = sum("SELECT COALESCE(SUM(s.internal_settled_cent + s.recovery_internal_settled_cent), 0) FROM settlement_bill_format_shares s"
                + BILLS + " AND s.beneficiary_kind = 'entity' AND s.beneficiary_entity_id = ?", m0.atDay(1), platformCo);
        long giftAll = sum("SELECT COALESCE(SUM(s.gift_actual_paid_cent), 0) FROM settlement_bill_format_shares s" + BILLS
                + " AND b.gift_beneficiary_entity_id = ?", m0.atDay(1), platformCo);
        assertThat(sum("SELECT COALESCE(SUM(final_amount_cent), 0) FROM settlement_items WHERE bill_id = ? AND merchant_id = ?"
                + " AND distribution_method IN ('exclusive_full', 'exclusive_recovery')", bill, self))
                .as("前置：S 的专属直付＝单一酒吧门票 80 元＋套餐内部结算价 40 元").isEqualTo(12_000L);
        assertThat(poolSelf).as("前置：S 分得池分账").isPositive();
        assertThat(sum("SELECT COALESCE(SUM(fee_cent), 0) FROM single_bar_service_fee_tickets WHERE parent_ticket_id = ?", t2))
                .as("前置：S 的单一酒吧门票出了门票综合服务费").isPositive();
        assertThat(internalAll).as("前置：E 名下份额行的专属直付含套餐 40 元").isGreaterThanOrEqualTo(4_000L);
        assertThat(giftAll).as("前置：E 的赠送权益兑付实付含送酒 30 元").isGreaterThanOrEqualTo(3_000L);
        long ticketShares = ticketShares(platformCo, m0);
        String name = jdbc.queryForObject("SELECT merchant_name FROM merchants WHERE id = ?", String.class, self);
        String store = "含自营店：" + name;

        RequestPostProcessor viewer = new WebLoginFixture(mockMvc, jdbc).staff("usr_eps_fin_" + f.s, "staff", f.project, null,
                "finance.entity_tax.view");
        JsonNode profit = profit(viewer, platformCo, m0);
        JsonNode barProfit = profit(viewer, barCo, m0);
        SoftAssertions.assertSoftly(soft -> {
            soft.assertThat(profit.path("basis").asText()).as("自营酒吧视同公司自有：E 走平台口径").isEqualTo("platform");
            soft.assertThat(item(profit, "revenue_items", "income_type", "catering")).as("店内商品收入与没收的订台定金并入").isEqualTo("60000|" + store);
            soft.assertThat(item(profit, "revenue_items", "income_type", "ticket")).as("门票收入＝份额行三列＋单一酒吧门票直付；套餐与服务费自付自收不计")
                    .isEqualTo((ticketShares + 8_000L) + "|" + store);
            soft.assertThat(item(profit, "revenue_items", "income_type", "spv_service")).as("池分账与送酒结算款自付自收不计").isEmpty();
            soft.assertThat(amount(profit, "gift_redemption")).as("赠送权益兑付扣掉付给自营店的送酒").isEqualTo(giftAll - 3_000L);
            soft.assertThat(amount(profit, "exclusive_direct_settlement")).as("专属直付扣掉付给自营店的套餐").isEqualTo(internalAll - 4_000L);
            soft.assertThat(amount(profit, "pool_distribution")).as("池内分配扣掉自营店的池分账").isEqualTo(poolAll - poolSelf);
            soft.assertThat(item(profit, "cost_items", "cost_type", "cost_inventory")).as("销货成本并入").isEqualTo("30000|" + store);
            soft.assertThat(item(profit, "cost_items", "cost_type", "expense_other")).as("其他费用并入").isEqualTo("1200|" + store);
            soft.assertThat(item(profit, "cost_items", "cost_type", "expense_labor")).as("人工只计派驻拨付与手工录入")
                    .isEqualTo("1000|" + store);
            soft.assertThat(amount(profit, "payroll")).as("自家员工工资照工资单").isEqualTo(5_000L);
            soft.assertThat(item(profit, "cost_items", "cost_type", "expense_ticket_service_fee")).as("门票综合服务费自付自收不计").isEmpty();
            soft.assertThat(barProfit.path("basis").asText()).as("租赁酒吧的主体照旧持股分红口径").isEqualTo("dividend");
        });
    }

    /**
     * 716-R1、716-R2 取月（同份额行按落账时点、跨月撤销另由追收冲）：自营酒吧 S 上月兑付一杯赠饮（送酒应付 30 元），上月单只到确认（未过账），本月撤销——
     * 冲正落回原核销时刻、原月重跑净掉；对冲应收台账记撤销当月。财务查 E 上月与本月：都走平台口径，两个月都没有因这杯赠饮出赠送权益兑付，也没有通票可分配池分账。
     * 按台账所属月扣会成上月 −30 元、本月 +30 元。改前 E 名下有酒吧即按持股分红口径：basis 断言红。
     */
    @Test
    void selfOperatedGiftReversedBeforePostingNetsInOriginalMonth() throws Exception {
        RouteFeeRetroFixture f = fixture();
        String platformCo = entity(f, "p", "娱乐平台公司");
        attribute(f, platformCo, "all_pass_ticket", "pass_gift_cost", "ticket_service_fee");
        f.giftCost(1_000L);
        String self = f.merchant("self", "bar");
        selfOperated(self, platformCo);
        YearMonth m0 = YearMonth.from(f.today).minusMonths(1);
        YearMonth m1 = YearMonth.from(f.today);
        String pass = f.orderOnly(at(m0.atDay(3), 14), 30_000L);
        String t1 = f.ticket(pass, 1, 1, parts(self, 30_000L));
        String drinkEnt = f.entitlement("ent_gd_" + t1, "gift_drink", pass, t1, self, 1, 0L, Timestamp.from(at(m0.atDay(3), 14)));
        f.issue(pass);
        f.verify(t1, self, 1, at(m0.atDay(5), 21));
        String drink = giftDrink(f, pass, t1, drinkEnt, self, at(m0.atDay(5), 22));
        arAp("payable", drink, self, 3_000L, null);
        settlement.settleMonth(f.project, m0);

        Instant reversedAt = reverse(drink, drinkEnt, pass, self);
        assertThat(YearMonth.from(businessDays.businessDate(f.project, null, reversedAt))).as("前置：原月单未过账，冲正落回原核销时刻").isEqualTo(m0);
        arAp("receivable", drink, self, 3_000L, m1.toString());
        markRangeFinal(jdbc, "project", f.project, f.today, m1.atEndOfMonth());
        markRangeFinal(jdbc, "bar", self, f.today, m1.atEndOfMonth());
        settlement.settleMonth(f.project, m0);
        settlement.settleMonth(f.project, m1);

        RequestPostProcessor viewer = new WebLoginFixture(mockMvc, jdbc).staff("usr_eps_fin_" + f.s, "staff", f.project, null,
                "finance.entity_tax.view");
        JsonNode before = profit(viewer, platformCo, m0);
        JsonNode after = profit(viewer, platformCo, m1);
        SoftAssertions.assertSoftly(soft -> {
            soft.assertThat(before.path("basis").asText()).as("上月平台口径").isEqualTo("platform");
            soft.assertThat(after.path("basis").asText()).as("本月平台口径").isEqualTo("platform");
            soft.assertThat(item(before, "cost_items", "cost_type", "gift_redemption")).as("上月不出赠送权益兑付").isEmpty();
            soft.assertThat(item(after, "cost_items", "cost_type", "gift_redemption")).as("本月不出赠送权益兑付").isEmpty();
            soft.assertThat(item(before, "revenue_items", "income_type", "spv_service")).as("上月没有通票可分配池分账").isEmpty();
            soft.assertThat(item(after, "revenue_items", "income_type", "spv_service")).as("本月没有通票可分配池分账").isEmpty();
        });
    }

    /**
     * 552-R2（任务第 3 条④「游乐侧与酒吧侧同一处改，同一口径、同一个判断函数」）：游乐公司 A 是本综合体游乐票收入的归属主体，A 名下自营游乐商户 S 有一个
     * 游乐项目，另一家租赁游乐商户 L 挂别的主体。上月一张游乐入场票在 S 的项目核一次；L 有一笔付款方为 A 的游乐域内结算应付 25 元；S 录了其他费用 8 元。
     * 财务查 A 上月：平台口径，游乐收入＝A 名下游乐份额行，游乐域内结算成本 25 元，其他费用 8 元并入、写「含自营店：S」。改前 A 名下有游乐项目的游乐商户
     * 即按持股分红口径：basis 断言红。
     */
    @Test
    void selfOperatedAmusementMerchantFoldsIntoPlatform() throws Exception {
        RouteFeeRetroFixture f = fixture();
        String amusementCo = entity(f, "a", "游乐公司");
        String otherCo = entity(f, "o", "游乐项目经营公司");
        attribute(f, amusementCo, "amusement_ticket");
        f.giftCost(1_000L);
        String self = f.merchant("selfpark", "amusement");
        selfOperated(self, amusementCo);
        String lease = f.merchant("leasepark", "amusement");
        jdbc.update("UPDATE merchants SET business_entity_id = ?, cooperation_form = 'lease' WHERE id = ?", otherCo, lease);
        ride(self, "ride_eps_s_" + f.s);
        String leaseRide = ride(lease, "ride_eps_l_" + f.s);
        YearMonth m0 = YearMonth.from(f.today).minusMonths(1);
        String order = f.orderOnly(at(m0.atDay(3), 14), 10_000L);
        String t = f.ticket(order, 1, 1, parts(self, 10_000L));
        f.issue(order);
        f.verify(t, self, 1, at(m0.atDay(5), 15));
        String payable = ledger("amusement_domain_settlement", "ver_eps_" + f.s, "payable", lease, 2_500L, m0);
        jdbc.update("INSERT INTO amusement_domain_settlement_lines (id, verification_id, kind, amusement_project_id, project_id, provider_merchant_id,"
                + " payer_entity_id, amount_cent, price_catalog_entry_id, business_at, business_date, ar_ap_item_id, posted_at)"
                + " VALUES (?, ?, 'settled', ?, ?, ?, ?, 2500, 'ipc_eps', ?, ?, ?, now())", "adsl_eps_" + f.s, "ver_eps_" + f.s, leaseRide,
                f.project, lease, amusementCo, Timestamp.from(at(m0.atDay(6), 15)), m0.atDay(6), payable);
        expense("mex_eps_ao_" + f.s, self, m0, "other", 800L, "manual", null);
        settlement.settleMonth(f.project, m0);
        long game = sum("SELECT COALESCE(SUM(s.gross_revenue_cent - s.comp_service_fee_cent - s.gift_cost_cent + s.recovery_net_cent), 0)"
                + " FROM settlement_bill_format_shares s" + BILLS + " AND s.beneficiary_kind = 'entity' AND s.beneficiary_entity_id = ?"
                + " AND s.business_format = 'amusement'", m0.atDay(1), amusementCo);
        assertThat(game).as("前置：A 名下有游乐份额").isPositive();
        String name = jdbc.queryForObject("SELECT merchant_name FROM merchants WHERE id = ?", String.class, self);

        RequestPostProcessor viewer = new WebLoginFixture(mockMvc, jdbc).staff("usr_eps_fin_" + f.s, "staff", f.project, null,
                "finance.entity_tax.view");
        JsonNode profit = profit(viewer, amusementCo, m0);
        SoftAssertions.assertSoftly(soft -> {
            soft.assertThat(profit.path("basis").asText()).as("自营游乐商户视同公司自有：A 走平台口径").isEqualTo("platform");
            soft.assertThat(amount(profit.path("revenue_items"), "income_type", "game")).as("游乐收入＝A 名下游乐份额行").isEqualTo(game);
            soft.assertThat(amount(profit, "amusement_domain_settlement")).as("付给租赁游乐商户的域内结算").isEqualTo(2_500L);
            soft.assertThat(item(profit, "cost_items", "cost_type", "expense_other")).as("自营游乐商户的费用并入")
                    .isEqualTo("800|含自营店：" + name);
        });
    }

    /**
     * 552-R3（规矩 12「在配置环节拦住」、36、37；357-R1 原设计「游乐公司自营的项目不能引用内部结算价」）：游乐公司账号经真实网页登录，给自营游乐商户名下的
     * 项目引用该商户已获批的内部结算价目录条目：400 AMUSEMENT_PRICE_ITEM_SELF_OPERATED，项目仍未引用。改前 200 并写入引用：状态断言红。
     */
    @Test
    void selfOperatedAmusementProjectCannotReferenceInternalPrice() throws Exception {
        RouteFeeRetroFixture f = fixture();
        String self = f.merchant("selfpark", "amusement");
        jdbc.update("UPDATE merchants SET cooperation_form = 'self_operated' WHERE id = ?", self);
        String ride = ride(self, "ride_eps_r_" + f.s);
        String code = "sku_eps_" + f.s;
        jdbc.update("INSERT INTO internal_price_catalog (id, item_code, merchant_id, category, item_name, price_cent, status, is_draft, updated_by,"
                + " created_at, updated_at) VALUES (?, ?, ?, 'service', '自营游乐测试条目', 3000, 'active', FALSE, 'seed_552', now(), now())",
                code + "_v1", code, self);
        RequestPostProcessor manager = new WebLoginFixture(mockMvc, jdbc).staff("usr_eps_am_" + f.s, "platform_admin", f.project, null,
                "amusement.session.manage");
        mockMvc.perform(put("/api/v1/amusement/projects/" + ride + "/internal-price-item").with(manager).contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsString(java.util.Map.of("idempotency_key", "eps-ref-" + f.s, "catalog_item_code", code))))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.detail_code").value("AMUSEMENT_PRICE_ITEM_SELF_OPERATED"));
        assertThat(jdbc.queryForObject("SELECT catalog_item_code FROM amusement_projects WHERE id = ?", String.class, ride)).isNull();
    }

    /**
     * R1 意见 1（JDQ2-26「来自自营店的收入项……在该项旁写「含自营店：店名」」；规矩 19「写清楚」）：「含自营店」按本店在该类收入的净额判，同成本侧。自营酒吧 S
     * 上月没卖单一酒吧门票，只有组合通票指定 S 的有价套餐按内部结算价 40 元直付（门票类 +40 元、−40 元两条抵平），另有店内现金结清一单商品 500 元。财务查 E
     * 上月：门票收入＝E 名下份额行三列、不写「含自营店」；店内商品收入照写「含自营店：S」。按单条打标时门票行也写：断言红。
     */
    @Test
    void selfStoreNoteOnlyWhereTheStoreNetsNonZero() throws Exception {
        RouteFeeRetroFixture f = fixture();
        String platformCo = entity(f, "p", "娱乐平台公司");
        attribute(f, platformCo, "all_pass_ticket", "pass_gift_cost", "ticket_service_fee");
        f.giftCost(1_000L);
        String self = f.merchant("self", "bar");
        selfOperated(self, platformCo);
        YearMonth m0 = YearMonth.from(f.today).minusMonths(1);
        String pass = f.orderOnly(at(m0.atDay(3), 14), 30_000L);
        String t1 = f.ticket(pass, 1, 1, parts(self, 30_000L));
        f.issue(pass);
        f.verify(t1, self, 1, at(m0.atDay(5), 21));
        String combo = f.orderOnly(at(m0.atDay(4), 15), 20_000L);
        String t3 = f.ticket(combo, 1, 1, parts(self, 6_000L));
        exclusiveByPrice(f, combo, t3, self, 6_000L, 4_000L, at(m0.atDay(7), 21));
        goodsSale(f, self, 50_000L, at(m0.atDay(8), 20));
        String bill = settlement.settleMonth(f.project, m0);
        assertThat(sum("SELECT COALESCE(SUM(final_amount_cent), 0) FROM settlement_items WHERE bill_id = ? AND merchant_id = ?"
                + " AND distribution_method IN ('exclusive_full', 'exclusive_recovery')", bill, self))
                .as("前置：S 的专属直付只有套餐内部结算价 40 元").isEqualTo(4_000L);
        long ticketShares = ticketShares(platformCo, m0);
        assertThat(ticketShares).as("前置：E 名下有门票份额").isPositive();
        String name = jdbc.queryForObject("SELECT merchant_name FROM merchants WHERE id = ?", String.class, self);

        RequestPostProcessor viewer = new WebLoginFixture(mockMvc, jdbc).staff("usr_eps_fin_" + f.s, "staff", f.project, null,
                "finance.entity_tax.view");
        JsonNode profit = profit(viewer, platformCo, m0);
        SoftAssertions.assertSoftly(soft -> {
            soft.assertThat(item(profit, "revenue_items", "income_type", "ticket")).as("本店门票类净额为 0：门票行不写「含自营店」")
                    .isEqualTo(ticketShares + "|");
            soft.assertThat(item(profit, "revenue_items", "income_type", "catering")).as("本店有净额的类照写「含自营店：S」")
                    .isEqualTo("50000|含自营店：" + name);
        });
    }

    /**
     * R1 意见 2、意见 4（JDQ2-21、JDQ2-24、JDQ2-26；追-61「记执行当月，单列一行写来自哪几个月」；JDQ2-02「自己付给自己的两边都不计」；规矩 19；任务书「18DQ
     * 控制席判定」第 2 点「按收入类型合并时把各条说明一并保留」）：自营酒吧 S 与租赁酒吧 L（挂另一主体）都在 E 的通票里。上月 S 核一次入场、兑付一杯送酒
     * （送酒应付 30 元），L 的另一张三次票核两次入场，上月单已结付。本月撤销 L 第 2 次入场与 S 的送酒（冲正落当月，对冲应收记本月），L 本月兑付一杯送酒
     * （50 元），S 本月核销一张上月售出的单一
     * 酒吧门票（80 元）；本月单上另有 E 名下一条业态份额追溯行。财务查 E 本月：赠送权益兑付＝L 的 50 元，S 那杯的追收已随自营店扣出抵平，不写「含跨月撤销追回」
     * （改前写所属上月：断言红）；门票收入的说明按序连接跨月撤销冲减、追溯调整与「含自营店：S」（全等断言：同类只留最后一条、或有店名时只写店名，都红）。
     */
    @Test
    void crossMonthNotesJoinAndDropWhatTheSelfStoreNetsOut() throws Exception {
        RouteFeeRetroFixture f = fixture();
        String platformCo = entity(f, "p", "娱乐平台公司");
        String barCo = entity(f, "b", "租赁酒吧经营公司");
        attribute(f, platformCo, "all_pass_ticket", "pass_gift_cost", "ticket_service_fee");
        f.giftCost(1_000L);
        String self = f.merchant("self", "bar");
        selfOperated(self, platformCo);
        String lease = f.merchant("lease", "bar");
        jdbc.update("UPDATE merchants SET business_entity_id = ?, cooperation_form = 'lease' WHERE id = ?", barCo, lease);
        YearMonth m0 = YearMonth.from(f.today).minusMonths(1);

        String pass = f.orderOnly(at(m0.atDay(3), 14), 30_000L);
        String t1 = f.ticket(pass, 1, 1, parts(self, 15_000L, lease, 15_000L));
        Timestamp sold = Timestamp.from(at(m0.atDay(3), 14));
        String selfDrinkEnt = f.entitlement("ent_gd_" + t1, "gift_drink", pass, t1, self, 1, 0L, sold);
        String leaseDrinkEnt = f.entitlement("ent_gdl_" + t1, "gift_drink", pass, t1, lease, 1, 0L, sold);
        f.issue(pass);
        f.verify(t1, self, 1, at(m0.atDay(5), 21));
        String pass2 = f.orderOnly(at(m0.atDay(3), 15), 30_000L);
        String t4 = f.ticket(pass2, 1, 3, parts(lease, 30_000L));
        f.issue(pass2);
        f.verify(t4, lease, 1, at(m0.atDay(5), 22));
        String leaseEntry = f.verify(t4, lease, 2, at(m0.atDay(6), 22));
        String selfDrink = giftDrink(f, pass, t1, selfDrinkEnt, self, at(m0.atDay(5), 23));
        arAp("payable", selfDrink, self, 3_000L, null);
        String single = f.orderOnly(at(m0.atDay(4), 14), 8_000L);
        jdbc.update("UPDATE ticket_orders SET bar_id = ? WHERE id = ?", self, single);
        String t2 = f.ticket(single, 1, 1, parts(self, 8_000L));
        f.issue(single);
        String m0Bill = settlement.settleMonth(f.project, m0);
        jdbc.update("UPDATE settlement_bills SET status = 'settled', settled_at = now() WHERE id = ?", m0Bill);

        Instant now = reverse(leaseEntry, "ent_" + t4 + "_" + lease, pass2, lease);
        YearMonth m1 = YearMonth.from(businessDays.businessDate(f.project, null, now));
        reverse(selfDrink, selfDrinkEnt, pass, self);
        arAp("receivable", selfDrink, self, 3_000L, m1.toString());
        arAp("payable", giftDrink(f, pass, t1, leaseDrinkEnt, lease, now), lease, 5_000L, null);
        f.verify(t2, self, 1, now);
        markRangeFinal(jdbc, "project", f.project, f.today, m1.atEndOfMonth());
        markRangeFinal(jdbc, "bar", self, f.today, m1.atEndOfMonth());
        markRangeFinal(jdbc, "bar", lease, f.today, m1.atEndOfMonth());
        String bill = settlement.settleMonth(f.project, m1);
        retroLine(bill, retroApplication(f.s, m0), "income_rest", null, platformCo, 500L, m0, m0Bill);
        assertThat(sum("SELECT COALESCE(SUM(actual_paid_cent), 0) FROM pass_gift_cost_variance_ledger WHERE bill_id = ?"
                + " AND recovery_original_month IS NOT NULL", bill)).as("前置：本月单追收行＝S 那杯送酒的实付之差").isEqualTo(-3_000L);
        Map<String, Long> diffs = settlement.uncoveredRecoveryDiffs(f.project, m1).get(m0Bill);
        assertThat(diffs.getOrDefault("bar", 0L) + diffs.getOrDefault("gift", 0L)).as("前置：撤销 L 的入场冲减 E 的门票收入").isNegative();
        assertThat(sum("SELECT COALESCE(SUM(final_amount_cent), 0) FROM settlement_items WHERE bill_id = ? AND merchant_id = ?"
                + " AND distribution_method = 'exclusive_full'", bill, self)).as("前置：S 本月单一酒吧门票直付 80 元").isEqualTo(8_000L);
        String name = jdbc.queryForObject("SELECT merchant_name FROM merchants WHERE id = ?", String.class, self);
        String original = "所属 " + RetroText.month(m0);

        RequestPostProcessor viewer = new WebLoginFixture(mockMvc, jdbc).staff("usr_eps_fin_" + f.s, "staff", f.project, null,
                "finance.entity_tax.view");
        JsonNode profit = profit(viewer, platformCo, m1);
        SoftAssertions.assertSoftly(soft -> {
            soft.assertThat(item(profit, "cost_items", "cost_type", "gift_redemption"))
                    .as("赠送权益兑付＝L 的送酒；S 那杯的追收已随自营店扣出抵平，不写含跨月撤销追回").isEqualTo("5000|");
            soft.assertThat(note(profit, "revenue_items", "income_type", "ticket")).as("门票收入的各段说明按序连接")
                    .isEqualTo("跨月撤销核销按原月重算之差在当期冲减（" + original + "）；门票追溯调整（赠送权益预估成本，业态份额，" + original
                            + "）；含自营店：" + name);
        });
    }

    /**
     * R1 意见 5、意见 2 后半（JDQ2-02「自己付给自己的两边都不计」——自营店的内部结算价追溯与池分账追溯两边都不计；716-R2 第 5 条；追-61；规矩 19）：E 是本综合体
     * 通票收入归属主体，自营酒吧 S 的经营主体是 E，租赁酒吧 L 挂另一主体。S 2026 年 6 月兑付两杯通票送酒（30 元）、核销一份指定本店的有价套餐（50 元），L 7 月兑付
     * 一杯送酒（30 元）；今天起送酒涨到 35 元、套餐涨到 56 元，最高权限经网页登录提交并执行追溯（执行月取追溯台账所在月）；执行月单上另有 S 一条池分账门票追溯行。
     * 财务查 E 执行月：内部结算价追溯成本只剩 L 那 5 元、说明只写 7 月（改前写 6 月、7 月：断言红）；付给 S 的池分账追溯不进成本；收入里没有通票可分配池分账
     * （S 的送酒款、送酒追溯与池分账追溯都不计），也没有任何追溯说明（S 的套餐追溯不计）。
     */
    @Test
    void selfStoreRetroCountsOnNeitherSide() throws Exception {
        WebLoginFixture web = new WebLoginFixture(mockMvc, jdbc);
        InternalPriceRetroFixture f = new InternalPriceRetroFixture(jdbc, mockMvc, businessDays, web.master(), JUNE.atDay(1));
        String self = f.bar;
        selfOperated(self, f.platform);
        String leaseCo = "be_eps_l_" + f.s;
        jdbc.update("INSERT INTO business_entities (id, entity_name, entity_role, status, created_at, updated_at)"
                + " VALUES (?, ?, 'management_company', 'active', now(), now())", leaseCo, "租赁酒吧经营公司" + f.s);
        String lease = f.merchantNamed("租赁酒吧", "bar");
        jdbc.update("UPDATE merchants SET business_entity_id = ?, cooperation_form = 'lease' WHERE id = ?", leaseCo, lease);
        f.allFinal();
        markRangeFinal(jdbc, "bar", lease, f.from.minusDays(1), f.today);
        LocalDate listed = JUNE.minusMonths(1).atDay(1);
        String wine = f.version(self, "k1_" + f.s, "莫吉托", 3000, listed, "active");
        f.drink(self, wine, 3000, at(JUNE.atDay(10), 21));
        f.drink(self, wine, 3000, at(JUNE.atDay(10), 22));
        String set = f.version(self, "k2_" + f.s, "指定本店套餐", 5000, listed, "active");
        f.exclusive(self, set, 5000, 5000L, at(JUNE.atDay(11), 21));
        String gin = f.version(lease, "k3_" + f.s, "金汤力", 3000, listed, "active");
        f.drink(lease, gin, 3000, at(JULY.atDay(10), 21));
        f.run(f.reprice("k1_" + f.s, 3500));
        f.run(f.reprice("k2_" + f.s, 5600));
        f.run(f.reprice("k3_" + f.s, 3500));
        assertThat(sum("SELECT COALESCE(SUM(cost_cent), 0) FROM internal_price_retro_costs WHERE bearer_entity_id = ?", f.platform))
                .as("前置：E 承担的追溯共 21 元（S 送酒 10 元、套餐 6 元，L 送酒 5 元）").isEqualTo(2_100L);
        YearMonth exec = YearMonth.parse(jdbc.queryForObject("SELECT DISTINCT a.accounting_period FROM internal_price_retro_costs c"
                + " JOIN ar_ap_items a ON a.id = c.ar_ap_item_id WHERE c.bearer_entity_id = ?", String.class, f.platform));
        String bill = "sb_eps_" + exec + "_" + f.s;
        jdbc.update("INSERT INTO settlement_bills (id, project_id, period_start, period_end, status) VALUES (?, ?, ?, ?, 'confirmed')",
                bill, f.project, exec.atDay(1), exec.atEndOfMonth());
        retroLine(bill, retroApplication(f.s, JUNE), "pooled", self, f.platform, 700L, JUNE, null);

        RequestPostProcessor viewer = web.staff("usr_eps_fin_" + f.s, "staff", f.project, null, "finance.entity_tax.view");
        JsonNode profit = profit(viewer, f.platform, exec);
        SoftAssertions.assertSoftly(soft -> {
            soft.assertThat(profit.path("basis").asText()).as("E 走平台口径").isEqualTo("platform");
            soft.assertThat(item(profit, "cost_items", "cost_type", "internal_price_retro")).as("内部结算价追溯只剩 L 的，说明只写 L 的所属月")
                    .isEqualTo("500|所属 " + RetroText.month(JULY));
            soft.assertThat(item(profit, "cost_items", "cost_type", "pool_distribution_retro")).as("付给自营店的池分账追溯不计成本").isEmpty();
            soft.assertThat(item(profit, "revenue_items", "income_type", "spv_service")).as("S 的送酒款、送酒追溯与池分账追溯都不计收入").isEmpty();
            soft.assertThat(notes(profit, "revenue_items")).as("收入里没有 S 的套餐、送酒与池分账追溯说明").noneMatch(n -> n.contains("追溯"));
        });
    }

    /**
     * 第 720 条（BSM:1464 / PGM:580「在商户档案上标注为自营的商户视同公司自有」；JDQ2-01、JDQ2-02「自己付给自己的两边都不计」）：上月通票指定店套餐
     * （有价）——城市项目公司 C 名下自营餐厅 40 元、中央餐饮公司名下自营餐厅 20 元、租赁餐厅 30 元、娱乐平台公司 E 名下自营但由 C 主管的「其他」店 11 元，四笔都由 C 付；
     * E 名下自营且由 E 主管的「其他」店 35 元、由 E 主管的租赁「其他」店 25 元，由 E 付。零元权益都由赠送权益收款主体 E 付：E 自营店 15 元、C 自营餐厅 12 元。
     * 财务查 C：专属直付只扣自家餐厅的 40 元，剩 61 元，不因自家餐厅收了 E 的零元权益款而出现赠送权益兑付；查 E：专属直付剩 25 元，赠送权益兑付剩 12 元。
     * 改前 C 101 元、E 60 元与 27 元：断言红。
     */
    @Test
    void selfOperatedStoresDropOnlyWhatTheirOwnCompanyPays() throws Exception {
        RouteFeeRetroFixture f = fixture();
        String platformCo = entity(f, "p", "娱乐平台公司");
        String cityCo = cityCompany(f);
        String cateringCo = entity(f, "k", "中央餐饮公司");
        attribute(f, platformCo, "all_pass_ticket", "pass_gift_cost", "ticket_service_fee");
        f.giftCost(1_000L);
        String cityStore = store(f, "citydine", "catering", cityCo, true, null);
        String kitchenStore = store(f, "kitchen", "catering", cateringCo, true, null);
        String leaseStore = store(f, "leasedine", "catering", cateringCo, false, null);
        String ownShop = store(f, "ownshop", "other", platformCo, true, platformCo);
        String leaseShop = store(f, "leaseshop", "other", cateringCo, false, platformCo);
        String cityRunShop = store(f, "cityrunshop", "other", platformCo, true, cityCo);
        YearMonth m0 = YearMonth.from(f.today).minusMonths(1);
        storePackage(f, cityStore, 5_000L, 4_000L, at(m0.atDay(5), 12));
        storePackage(f, kitchenStore, 3_000L, 2_000L, at(m0.atDay(5), 13));
        storePackage(f, leaseStore, 4_000L, 3_000L, at(m0.atDay(5), 14));
        storePackage(f, cityRunShop, 2_000L, 1_100L, at(m0.atDay(5), 15));
        storePackage(f, ownShop, 5_000L, 3_500L, at(m0.atDay(6), 12));
        storePackage(f, leaseShop, 4_000L, 2_500L, at(m0.atDay(6), 13));
        storePackage(f, ownShop, 0L, 1_500L, at(m0.atDay(7), 12));
        storePackage(f, cityStore, 0L, 1_200L, at(m0.atDay(7), 13));
        settlement.settleMonth(f.project, m0);
        assertThat(internalSettled(cityCo, m0)).as("前置：C 名下份额行的专属直付").isEqualTo(10_100L);
        assertThat(internalSettled(platformCo, m0)).as("前置：E 名下份额行的专属直付").isEqualTo(6_000L);

        RequestPostProcessor viewer = new WebLoginFixture(mockMvc, jdbc).staff("usr_eps_fin_" + f.s, "staff", f.project, null,
                "finance.entity_tax.view");
        JsonNode city = profit(viewer, cityCo, m0);
        JsonNode platform = profit(viewer, platformCo, m0);
        SoftAssertions.assertSoftly(soft -> {
            soft.assertThat(item(city, "cost_items", "cost_type", "exclusive_direct_settlement")).as("C 只扣付给自家餐厅的 40 元").isEqualTo("6100|");
            soft.assertThat(item(city, "cost_items", "cost_type", "gift_redemption")).as("零元权益不是 C 付的").isEmpty();
            soft.assertThat(item(platform, "cost_items", "cost_type", "exclusive_direct_settlement")).as("E 只扣付给自家且自己主管的店").isEqualTo("2500|");
            soft.assertThat(item(platform, "cost_items", "cost_type", "gift_redemption")).as("E 付给 C 的餐厅的零元权益仍计").isEqualTo("1200|");
            soft.assertThat(item(city, "cost_items", "cost_type", "cost_inventory")).as("店内销货成本不并入").isEmpty();
        });
    }

    /**
     * 第 720 条「其他」类店月中换主管公司（JDT-08「归核销那一刻的主管公司」）：城市项目公司 C 主管的店上月 10 日改由它自己的经营公司 E 主管，中央餐饮公司 K
     * 主管自己的店同日改由 C 主管，两家店改前、改后各核销一份有价套餐 20 元。财务查上月：C 付给两家店的 40 元照计；E、K 各只付过自家店 20 元，都没有专属直付。
     * 改前 E −20 元、K 20 元：断言红。
     */
    @Test
    void selfOperatedOtherStoreFollowsSupervisorAtVerification() throws Exception {
        RouteFeeRetroFixture f = fixture();
        String platformCo = entity(f, "p", "娱乐平台公司");
        String cityCo = cityCompany(f);
        String cateringCo = entity(f, "k", "中央餐饮公司");
        attribute(f, platformCo, "all_pass_ticket", "pass_gift_cost", "ticket_service_fee");
        String joined = store(f, "joinedshop", "other", platformCo, true, cityCo);
        String left = store(f, "leftshop", "other", cateringCo, true, cateringCo);
        YearMonth m0 = YearMonth.from(f.today).minusMonths(1);
        storePackage(f, joined, 5_000L, 2_000L, at(m0.atDay(5), 12));
        storePackage(f, left, 5_000L, 2_000L, at(m0.atDay(5), 13));
        jdbc.update("UPDATE merchants SET supervising_company_id = ? WHERE id = ?", platformCo, joined);
        jdbc.update("UPDATE merchants SET supervising_company_id = ? WHERE id = ?", cityCo, left);
        storePackage(f, joined, 5_000L, 2_000L, at(m0.atDay(15), 12));
        storePackage(f, left, 5_000L, 2_000L, at(m0.atDay(15), 13));
        settlement.settleMonth(f.project, m0);
        assertThat(List.of(internalSettled(platformCo, m0), internalSettled(cateringCo, m0), internalSettled(cityCo, m0)))
                .as("前置：份额行按核销那一刻的主管公司各归各家").containsExactly(2_000L, 2_000L, 4_000L);

        RequestPostProcessor viewer = new WebLoginFixture(mockMvc, jdbc).staff("usr_eps_fin_" + f.s, "staff", f.project, null,
                "finance.entity_tax.view");
        JsonNode platform = profit(viewer, platformCo, m0);
        JsonNode catering = profit(viewer, cateringCo, m0);
        JsonNode city = profit(viewer, cityCo, m0);
        SoftAssertions.assertSoftly(soft -> {
            soft.assertThat(item(platform, "cost_items", "cost_type", "exclusive_direct_settlement")).as("E 只扣自己主管时付的那份").isEmpty();
            soft.assertThat(item(catering, "cost_items", "cost_type", "exclusive_direct_settlement")).as("K 改出去之前付的那份照扣").isEmpty();
            soft.assertThat(item(city, "cost_items", "cost_type", "exclusive_direct_settlement")).as("C 付给别家店的照计").isEqualTo("4000|");
        });
    }

    /**
     * 第 720 条跨月撤销（BSM:1761「跨月退款和调整在当期生成冲正」；JDQ2-02）：上月 C 的自营餐厅套餐 40 元、E 的自营「其他」店零元权益 15 元，上月单已结付；
     * 本月两笔都撤销，另有租赁餐厅套餐 30 元与零元权益 12 元。财务查本月：C 的专属直付 30 元，E 的赠送权益兑付 12 元、不写「含跨月撤销追回」。
     * 改前 C −10 元、E −3 元并写所属上月：断言红。
     */
    @Test
    void selfOperatedStoreReversedAcrossMonthsNetsToZero() throws Exception {
        RouteFeeRetroFixture f = fixture();
        String platformCo = entity(f, "p", "娱乐平台公司");
        String cityCo = cityCompany(f);
        attribute(f, platformCo, "all_pass_ticket", "pass_gift_cost", "ticket_service_fee");
        f.giftCost(1_000L);
        String cityStore = store(f, "citydine", "catering", cityCo, true, null);
        String ownShop = store(f, "ownshop", "other", platformCo, true, platformCo);
        String leaseStore = store(f, "leasedine", "catering", platformCo, false, null);
        YearMonth m0 = YearMonth.from(f.today).minusMonths(1);
        String paid = storePackage(f, cityStore, 5_000L, 4_000L, at(m0.atDay(5), 12));
        String free = storePackage(f, ownShop, 0L, 1_500L, at(m0.atDay(7), 12));
        String m0Bill = settlement.settleMonth(f.project, m0);
        jdbc.update("UPDATE settlement_bills SET status = 'settled', settled_at = now() WHERE id = ?", m0Bill);

        Instant now = reversePackage(paid, cityStore);
        reversePackage(free, ownShop);
        YearMonth m1 = YearMonth.from(businessDays.businessDate(f.project, null, now));
        storePackage(f, leaseStore, 4_000L, 3_000L, now);
        storePackage(f, leaseStore, 0L, 1_200L, now);
        markRangeFinal(jdbc, "project", f.project, f.today, m1.atEndOfMonth());
        settlement.settleMonth(f.project, m1);
        assertThat(internalSettled(cityCo, m1)).as("前置：C 本月专属直付＝租赁餐厅 30 元－撤销追回 40 元").isEqualTo(-1_000L);

        RequestPostProcessor viewer = new WebLoginFixture(mockMvc, jdbc).staff("usr_eps_fin_" + f.s, "staff", f.project, null,
                "finance.entity_tax.view");
        JsonNode city = profit(viewer, cityCo, m1);
        JsonNode platform = profit(viewer, platformCo, m1);
        SoftAssertions.assertSoftly(soft -> {
            soft.assertThat(item(city, "cost_items", "cost_type", "exclusive_direct_settlement")).as("自家餐厅的撤销不减成本").isEqualTo("3000|");
            soft.assertThat(item(platform, "cost_items", "cost_type", "gift_redemption")).as("自家店的撤销不减成本、不写追回").isEqualTo("1200|");
        });
    }

    /**
     * 第 720 条追溯（JDQ2-02；追-61；规矩 19）：C 的自营面馆 6 月套餐 50 元涨到 56 元、租赁餐厅 7 月套餐 30 元涨到 35 元，差额都由 C 承担；E 的自营「其他」店 6 月
     * 零元权益 15 元涨到 17 元，差额由 E 承担。最高权限网页登录提交并执行后，财务查执行月：C 的内部结算价追溯只剩 5 元、说明只写 7 月；E 没有这一项。
     * 改前 C 11 元写 6 月、7 月，E 2 元：断言红。
     */
    @Test
    void selfOperatedStoreRetroIsNotACost() throws Exception {
        WebLoginFixture web = new WebLoginFixture(mockMvc, jdbc);
        InternalPriceRetroFixture f = new InternalPriceRetroFixture(jdbc, mockMvc, businessDays, web.master(), JUNE.atDay(1));
        selfOperated(f.noodle, f.city);
        selfOperated(f.shop, f.platform);
        jdbc.update("UPDATE merchants SET supervising_company_id = ? WHERE id = ?", f.platform, f.shop);
        String lease = f.merchantNamed("租赁餐厅", "catering");
        jdbc.update("UPDATE merchants SET business_entity_id = ?, cooperation_form = 'lease' WHERE id = ?", f.center, lease);
        f.allFinal();
        LocalDate listed = JUNE.minusMonths(1).atDay(1);
        f.exclusive(f.noodle, f.version(f.noodle, "k1_" + f.s, "指定本店面条", 5000, listed, "active"), 5000, 5000L, at(JUNE.atDay(11), 12));
        f.exclusive(f.shop, f.version(f.shop, "k2_" + f.s, "指定本店纪念品", 1500, listed, "active"), 1500, null, at(JUNE.atDay(12), 12));
        f.exclusive(lease, f.version(lease, "k3_" + f.s, "指定本店套餐", 3000, listed, "active"), 3000, 3000L, at(JULY.atDay(10), 12));
        f.run(f.reprice("k1_" + f.s, 5600));
        f.run(f.reprice("k2_" + f.s, 1700));
        f.run(f.reprice("k3_" + f.s, 3500));
        assertThat(sum("SELECT COALESCE(SUM(cost_cent), 0) FROM internal_price_retro_costs WHERE bearer_entity_id = ?", f.city))
                .as("前置：C 承担 6 元＋5 元").isEqualTo(1_100L);
        assertThat(sum("SELECT COALESCE(SUM(cost_cent), 0) FROM internal_price_retro_costs WHERE bearer_entity_id = ?", f.platform))
                .as("前置：E 承担 2 元").isEqualTo(200L);
        YearMonth exec = YearMonth.parse(jdbc.queryForObject("SELECT DISTINCT a.accounting_period FROM internal_price_retro_costs c"
                + " JOIN ar_ap_items a ON a.id = c.ar_ap_item_id WHERE c.bearer_entity_id = ?", String.class, f.city));
        jdbc.update("INSERT INTO settlement_bills (id, project_id, period_start, period_end, status) VALUES (?, ?, ?, ?, 'confirmed')",
                "sb_eps_" + exec + "_" + f.s, f.project, exec.atDay(1), exec.atEndOfMonth());

        RequestPostProcessor viewer = web.staff("usr_eps_fin_" + f.s, "staff", f.project, null, "finance.entity_tax.view");
        JsonNode city = profit(viewer, f.city, exec);
        JsonNode platform = profit(viewer, f.platform, exec);
        SoftAssertions.assertSoftly(soft -> {
            soft.assertThat(item(city, "cost_items", "cost_type", "internal_price_retro")).as("只剩租赁餐厅的差额与所属月")
                    .isEqualTo("500|所属 " + RetroText.month(JULY));
            soft.assertThat(item(platform, "cost_items", "cost_type", "internal_price_retro")).as("付给自家店的差额不计").isEmpty();
        });
    }

    /**
     * 第十八批 FY 段 511-R3（BSM:749「通路费由收款的一方承担，计入其成本」）：上月财务收酒吧 L 的合同租金刷卡 10000 元、银行转账 5000 元，刷卡费率 0.50%、
     * 转账没配。收租公司上月渠道费 50 元，同综合体别的公司没有；收款后刷卡改成 1.00%，数字不变；次月原收款退 2000 元，那月冲回 10 元。
     */
    @Test
    void rentCollectionBearsRouteFeeAtTheReceivingCompany() throws Exception {
        RouteFeeRetroFixture f = fixture();
        String rentCo = entity(f, "r", "场地收租公司");
        String goodsCo = entity(f, "g", "供货公司");
        attribute(f, rentCo, "venue_rent");
        attribute(f, goodsCo, "supply_goods");
        String lease = f.merchant("lease", "bar");
        YearMonth m0 = YearMonth.from(f.today).minusMonths(1);
        String pos = routeFeeSince(f, "pos", 50, at(m0.minusMonths(1).atDay(1), 12));
        String paid = collectedRent(f, lease, m0, 1_000_000L, "pos", at(m0.atDay(10), 15));
        collectedRent(f, lease, m0, 500_000L, "bank_transfer", at(m0.atDay(11), 15));
        settlement.settleMonth(f.project, m0);
        RequestPostProcessor viewer = new WebLoginFixture(mockMvc, jdbc).staff("usr_eps_fin_" + f.s, "staff", f.project, null,
                "finance.entity_tax.view");
        JsonNode rent = profit(viewer, rentCo, m0);
        assertThat(amount(rent.path("revenue_items"), "income_type", "rent")).as("前置：场地租金当月收款").isEqualTo(1_500_000L);
        assertThat(amount(rent, "channel_fee")).as("刷卡 10000 元按 0.50%").isEqualTo(5_000L);
        assertThat(amount(profit(viewer, goodsCo, m0), "channel_fee")).as("同综合体别的公司不担").isZero();
        jdbc.update("UPDATE channel_fee_configs SET status = 'inactive', updated_at = now() WHERE id = ?", pos);
        routeFeeSince(f, "pos", 100, Instant.now());
        assertThat(amount(profit(viewer, rentCo, m0), "channel_fee")).as("收款后改费率不变").isEqualTo(5_000L);
        refunded(f, "ar_ap_payment", paid, 200_000L, at(m0.plusMonths(1).atDay(5), 15));
        confirmed(f, m0.plusMonths(1));
        assertThat(amount(profit(viewer, rentCo, m0.plusMonths(1)), "channel_fee")).as("次月原收款退 2000 元，按原费率冲回").isEqualTo(-1_000L);
    }

    /**
     * 第 1111 条（BSM:1761「跨月退款和调整在当期生成冲正」）：上月收租金 15000 元、车位月租 600 元，本月收租金 10000 元，本月退成上月租金 1000 元、
     * 车位月租 100 元。本月租金收入 9000 元、停车 −100 元，上月不变；只申请没退成的 500 元不减；渠道费照旧只按原费率冲回。
     */
    @Test
    void refundedRentAndMonthlyParkingCutTheMonthTheyAreRefunded() throws Exception {
        RouteFeeRetroFixture f = fixture();
        String city = cityCompany(f);
        attribute(f, city, "venue_rent");
        String lease = f.merchant("lease", "bar");
        YearMonth m0 = YearMonth.from(f.today).minusMonths(1);
        YearMonth m1 = m0.plusMonths(1);
        routeFeeSince(f, "pos", 50, at(m0.minusMonths(1).atDay(1), 12));
        String rent = collectedRent(f, lease, m0, 1_500_000L, "pos", at(m0.atDay(10), 15));
        String parking = collected(f, "contract_parking_monthly", lease, m0, 60_000L, "pos", at(m0.atDay(10), 15));
        collectedRent(f, lease, m1, 1_000_000L, "bank_transfer", at(m1.atDay(3), 15));
        refunded(f, "ar_ap_payment", rent, 100_000L, at(m1.atDay(5), 15));
        refunded(f, "ar_ap_payment", parking, 10_000L, at(m1.atDay(5), 15));
        jdbc.update("UPDATE finance_refunds SET status = 'processing', succeeded_at = NULL WHERE id = ?",
                refunded(f, "ar_ap_payment", rent, 50_000L, at(m1.atDay(5), 15)));
        settlement.settleMonth(f.project, m0);
        confirmed(f, m1);
        RequestPostProcessor viewer = new WebLoginFixture(mockMvc, jdbc).staff("usr_eps_fin_" + f.s, "staff", f.project, null,
                "finance.entity_tax.view");
        JsonNode before = profit(viewer, city, m0);
        JsonNode after = profit(viewer, city, m1);
        SoftAssertions.assertSoftly(soft -> {
            soft.assertThat(amount(before.path("revenue_items"), "income_type", "rent")).as("上月租金不变").isEqualTo(1_500_000L);
            soft.assertThat(amount(before.path("revenue_items"), "income_type", "parking")).as("上月车位月租不变").isEqualTo(60_000L);
            soft.assertThat(amount(after.path("revenue_items"), "income_type", "rent")).as("本月收 10000 退 1000").isEqualTo(900_000L);
            soft.assertThat(amount(after.path("revenue_items"), "income_type", "parking")).as("本月退车位月租 100").isEqualTo(-10_000L);
            soft.assertThat(amount(after, "channel_fee")).as("退款的手续费早已按原费率冲回").isEqualTo(-550L);
        });
    }

    /**
     * 511-R1：租赁酒吧上月聚合支付收 500 元（费率 0.60%）、付合同租金刷卡 10000 元。财务自动挂接后，酒吧经营主体其他费用 3 元、利润同额减少；
     * 付出去的租金不给酒吧记手续费。
     */
    @Test
    void barRouteFeeCutsTheOperatingEntityProfit() throws Exception {
        RouteFeeRetroFixture f = fixture();
        String barCo = entity(f, "b", "租赁酒吧经营公司");
        String lease = f.merchant("lease", "bar");
        jdbc.update("UPDATE merchants SET business_entity_id = ?, cooperation_form = 'lease' WHERE id = ?", barCo, lease);
        YearMonth m0 = YearMonth.from(f.today).minusMonths(1);
        routeFeeSince(f, "aggregate_pay", 60, at(m0.minusMonths(1).atDay(1), 12));
        routeFeeSince(f, "pos", 50, at(m0.minusMonths(1).atDay(1), 12));
        goodsSale(f, lease, 50_000L, at(m0.atDay(8), 20));
        jdbc.update("UPDATE bar_bill_settlements SET settle_channel = 'aggregate_pay', cashier_staff_id = 'usr_eps_cash' WHERE merchant_id = ?", lease);
        collectedRent(f, lease, m0, 1_000_000L, "pos", at(m0.atDay(10), 15));
        settlement.settleMonth(f.project, m0);
        RequestPostProcessor viewer = new WebLoginFixture(mockMvc, jdbc).staff("usr_eps_fin_" + f.s, "staff", f.project, null,
                "finance.entity_tax.view", "finance.merchant_expense.manage");
        long before = profit(viewer, barCo, m0).path("profit_cent").asLong();
        mockMvc.perform(post("/api/v1/finance/merchant-expenses/sync-auto").with(viewer).contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsString(Map.of("idempotency_key", "eps-sync-" + f.s, "period", m0.toString()))))
                .andExpect(status().isOk());
        JsonNode after = profit(viewer, barCo, m0);
        assertThat(jdbc.queryForList("SELECT amount_cent FROM merchant_expense_entries WHERE merchant_id = ? AND source = 'auto_route_fee'",
                Long.class, lease)).as("只有自己收款的手续费").containsExactly(300L);
        assertThat(amount(after, "expense_other")).isEqualTo(300L);
        assertThat(after.path("profit_cent").asLong()).isEqualTo(before - 300L);
    }

    /**
     * 第十八批 FY 段 511-R3：城市项目公司上月自己收的每一笔第三方支付都有手续费：物业费微信 3000 元 1140、能耗费聚合支付 1000 元 600、车位月租刷卡 600 元 300、
     * 押金刷卡 3000 元 1500、App 停车微信 20 元 8、停车系统自收 30 元没写通路按聚合支付 18，合计 3566 分；停车系统回报的平台已收那笔与现金不记。
     * 单一酒吧门票综合服务费应收聚合支付 800 元 480 分归服务费归属主体。
     * 第 1109 条（BSM:1446「停车费收入归城市项目公司」）：停车收入＝车位月租 600＋App 20＋停车系统自收 30、50，合计 700 元；它回报的平台已收 20 元不重复计。
     */
    @Test
    void companyBearsTheFeeOfEveryCollectionItReceives() throws Exception {
        RouteFeeRetroFixture f = fixture();
        String city = cityCompany(f);
        String feeCo = entity(f, "f", "门票服务费公司");
        attribute(f, feeCo, "ticket_service_fee");
        String shop = f.merchant("shop", "bar");
        YearMonth m0 = YearMonth.from(f.today).minusMonths(1);
        routeFeeSince(f, "wechat", 38, at(m0.minusMonths(1).atDay(1), 12));
        routeFeeSince(f, "aggregate_pay", 60, at(m0.minusMonths(1).atDay(1), 12));
        routeFeeSince(f, "pos", 50, at(m0.minusMonths(1).atDay(1), 12));
        Instant paid = at(m0.atDay(10), 15);
        collected(f, "contract_property_fee", shop, m0, 300_000L, "wechat", paid);
        collected(f, "energy_fee", shop, m0, 100_000L, "aggregate_pay", paid);
        collected(f, "contract_parking_monthly", shop, m0, 60_000L, "pos", paid);
        collected(f, "deposit", shop, m0, 300_000L, "pos", paid);
        collected(f, "single_bar_service_fee", shop, m0, 80_000L, "aggregate_pay", paid);
        String app = parkingPaid(f, city, 2_000L, paid);
        parkingReported(f, 3_000L, null, null, paid);
        parkingReported(f, 5_000L, "cash", null, paid);
        parkingReported(f, 2_000L, "wechat", app, paid);
        settlement.settleMonth(f.project, m0);
        RequestPostProcessor viewer = new WebLoginFixture(mockMvc, jdbc).staff("usr_eps_fin_" + f.s, "staff", f.project, null,
                "finance.entity_tax.view");
        JsonNode month = profit(viewer, city, m0);
        assertThat(amount(month, "channel_fee")).isEqualTo(3_566L);
        assertThat(amount(month.path("revenue_items"), "income_type", "parking")).as("停车系统自收的 30、50 元也是停车收入").isEqualTo(70_000L);
        assertThat(amount(profit(viewer, feeCo, m0), "channel_fee")).as("服务费归服务费归属主体").isEqualTo(480L);
    }

    /**
     * 886-R15（规矩 111「凡第三方支付收的钱都计手续费、不减免，由收款方承担」；规矩 107「退款时手续费与渠道费一起冲回」）：上月微信 0.38% 收停车费 20 元记 8 分、
     * 卖停车抵免券 50 元记 19 分和 30 元记 11 分；本月 50 元那张退成，按原付款时的费率冲回 19 分。只申请没退成的不冲；没用于本次停车退回的缴费、用券抵到
     * 0 元的停车都没有手续费。
     */
    @Test
    void parkingVoucherPurchaseBearsTheFeeAndRefundReturnsIt() throws Exception {
        RouteFeeRetroFixture f = fixture();
        String city = cityCompany(f);
        YearMonth m0 = YearMonth.from(f.today).minusMonths(1);
        String old = routeFeeSince(f, "wechat", 38, at(m0.minusMonths(1).atDay(1), 12));
        Instant paid = at(m0.atDay(10), 15);
        Instant next = at(m0.plusMonths(1).atDay(5), 15);
        parkingPaid(f, city, 2_000L, paid);
        String returned = parkingVoucherPaid(f, city, 5_000L, paid);
        String applied = parkingVoucherPaid(f, city, 3_000L, paid);
        String unused = parkingPaid(f, city, 4_000L, paid);
        jdbc.update("UPDATE parking_payments SET status = 'refunding', paid_at = NULL, grace_until = NULL WHERE id = ?", unused);
        String free = parkingPaid(f, city, 1_000L, paid);
        jdbc.update("UPDATE parking_payments SET amount_cent = 0, payment_intent_id = NULL, voucher_count = 1, credit_minutes = 120, credit_offset_hours = 2"
                + " WHERE id = ?", free);
        jdbc.update("UPDATE channel_fee_configs SET status = 'inactive', updated_at = now() WHERE id = ?", old);
        routeFeeSince(f, "wechat", 100, Instant.now());
        refunded(f, "parking_refund", returned, 5_000L, next);
        refunded(f, "parking_refund", unused, 4_000L, next);
        jdbc.update("UPDATE finance_refunds SET status = 'processing', succeeded_at = NULL WHERE id = ?", refunded(f, "parking_refund", applied, 3_000L, next));
        settlement.settleMonth(f.project, m0);
        confirmed(f, m0.plusMonths(1));
        RequestPostProcessor viewer = new WebLoginFixture(mockMvc, jdbc).staff("usr_eps_fin_" + f.s, "staff", f.project, null,
                "finance.entity_tax.view");
        assertThat(amount(profit(viewer, city, m0), "channel_fee")).as("停车费 8＋两张券 19、11").isEqualTo(38L);
        assertThat(amount(profit(viewer, city, m0.plusMonths(1)), "channel_fee")).as("退成的那张按原费率冲回").isEqualTo(-19L);
    }

    /** 511-R3：补偿应付付清后核销被撤销，向提供方追收 1000 元刷卡收回：由当初决定补偿的游乐公司收，它上月渠道费 5 元，城市项目公司不担。 */
    @Test
    void compensationRecoveryFeeFollowsTheBearingCompany() throws Exception {
        InternalPriceRetroFixture f = new InternalPriceRetroFixture(jdbc, null, businessDays);
        YearMonth m0 = YearMonth.from(f.today).minusMonths(1);
        Timestamp paid = Timestamp.from(at(m0.atDay(10), 15));
        jdbc.update("INSERT INTO channel_fee_configs (id, project_id, fee_layer, channel, fee_bps, status, is_draft, updated_at)"
                + " VALUES (?, ?, 'route', 'pos', 50, 'active', FALSE, ?)", "cfc_eps_" + f.s, f.project, Timestamp.from(at(m0.atDay(1), 12)));
        String fulfilled = f.compensation(f.noodle, f.item(f.noodle, "k1_" + f.s, "补偿套餐", 100_000L), 100_000L, f.amusementCo, at(m0.atDay(5), 15));
        String reversal = ledger("compensation_fulfillment", "rev_" + fulfilled, "payable", f.noodle, 100_000L, m0);
        jdbc.update("UPDATE amusement_compensation_fulfillments SET reversal_item_id = ? WHERE id = ?", reversal, fulfilled);
        String recovery = ledger("compensation_fulfillment_recovery", reversal, "receivable", f.noodle, 100_000L, m0);
        jdbc.update("UPDATE ar_ap_items SET project_id = ?, paid_amount_cent = amount_cent, unpaid_amount_cent = 0, status = 'paid' WHERE id = ?",
                f.project, recovery);
        jdbc.update("INSERT INTO ar_ap_payments (id, ar_ap_item_id, amount_cent, payment_method, payment_time, created_at) VALUES (?, ?, 100000, 'pos', ?, now())",
                "pay_" + recovery, recovery, paid);
        jdbc.update("INSERT INTO settlement_bills (id, project_id, period_start, period_end, status) VALUES (?, ?, ?, ?, 'confirmed')",
                "sb_eps_" + m0 + "_" + f.s, f.project, m0.atDay(1), m0.atEndOfMonth());
        RequestPostProcessor viewer = new WebLoginFixture(mockMvc, jdbc).staff("usr_eps_fin_" + f.s, "staff", f.project, null,
                "finance.entity_tax.view");
        assertThat(amount(profit(viewer, f.amusementCo, m0), "channel_fee")).isEqualTo(500L);
        assertThat(amount(profit(viewer, f.city, m0), "channel_fee")).isZero();
    }

    /**
     * 511-R3 经销线上支付由订单销售主体收：上月 5000 元按聚合支付 0.60% 记 3000 分，对公转账不记，应收台账里同一笔不重复；本月退 1000 元按原到账时刻费率冲回 600 分。
     * 第 1110 条（BSM:1246「经销货款……计入销售主体自身收入」）：两笔到账都是经销货款，上月 10000 元、利润 9970 元，本月 −1000 元、利润 −994 元。待核验的 800 元不算；
     * 取消后迟到的 300 元同月退成，净额 0；其中多付的 200 元转去抵另一张订单，不再算一次。销售公司名下有酒吧时照样计。
     */
    @Test
    void dealerOnlinePaymentFeeFollowsTheSellingCompany() throws Exception {
        RouteFeeRetroFixture f = fixture();
        String seller = entity(f, "d", "经销销售公司");
        YearMonth m0 = YearMonth.from(f.today).minusMonths(1);
        String old = routeFeeSince(f, "aggregate_pay", 60, at(m0.minusMonths(1).atDay(1), 12));
        String dealer = "dl_eps_" + f.s;
        String warehouse = "wh_eps_" + f.s;
        String contract = "dc_eps_" + f.s;
        String order = "do_eps_" + f.s;
        jdbc.update("INSERT INTO dealers(id, project_id, dealer_name, status) VALUES (?, ?, '经销商', 'approved')", dealer, f.project);
        jdbc.update("INSERT INTO warehouses(id, project_id, warehouse_type, name, status) VALUES (?, ?, 'main', '中心仓', 'active')", warehouse, f.project);
        jdbc.update("INSERT INTO dealer_contracts(id, dealer_id, contract_no, sales_entity_id, central_warehouse_id, valid_from, valid_to)"
                + " VALUES (?, ?, ?, ?, ?, current_date, current_date + 365)", contract, dealer, contract, seller, warehouse);
        jdbc.update("INSERT INTO dealer_orders(id, order_no, dealer_id, dealer_contract_id, sales_entity_id, central_warehouse_id, status, total_amount_cent)"
                + " VALUES (?, ?, ?, ?, ?, ?, 'pending_shipment', 700000)", order, order, dealer, contract, seller, warehouse);
        String online = "dop_eps_" + f.s;
        for (Map.Entry<String, String> pay : Map.of(online, "platform_online", online + "_b", "bank_transfer").entrySet()) {
            jdbc.update("INSERT INTO dealer_order_payments(id, order_id, method, amount_cent, received_at, status) VALUES (?, ?, ?, 500000, ?, 'verified')",
                    pay.getKey(), order, pay.getValue(), Timestamp.from(at(m0.atDay(10), 15)));
        }
        collected(f, "dealer_order", dealer, m0, 500_000L, "aggregate_pay", at(m0.atDay(10), 15));
        jdbc.update("UPDATE channel_fee_configs SET status = 'inactive', updated_at = now() WHERE id = ?", old);
        routeFeeSince(f, "aggregate_pay", 100, Instant.now());
        String refund = refunded(f, "dealer_order_refund", "dor_eps_" + f.s, 100_000L, at(m0.plusMonths(1).atDay(5), 15));
        jdbc.update("INSERT INTO dealer_order_refunds(id, order_id, payment_id, amount_cent, status, finance_refund_id) VALUES (?, ?, ?, 100000, 'refunded', ?)",
                "dor_eps_" + f.s, order, online, refund);
        String dealerPayment = "INSERT INTO dealer_order_payments(id, order_id, method, amount_cent, received_at, status) VALUES (?, ?, 'platform_online', ?, ?, ?)";
        jdbc.update(dealerPayment, online + "_c", order, 80_000L, Timestamp.from(at(m0.atDay(11), 15)), "pending_verification");
        jdbc.update(dealerPayment, online + "_d", order, 30_000L, Timestamp.from(at(m0.atDay(12), 15)), "verified");
        jdbc.update("INSERT INTO dealer_order_refunds(id, order_id, payment_id, amount_cent, status, finance_refund_id) VALUES (?, ?, ?, 30000, 'refunded', ?)",
                "dor_eps_d_" + f.s, order, online + "_d", refunded(f, "dealer_order_refund", "dor_eps_d_" + f.s, 30_000L, at(m0.atDay(13), 15)));
        jdbc.update("INSERT INTO dealer_orders(id, order_no, dealer_id, dealer_contract_id, sales_entity_id, central_warehouse_id, status, total_amount_cent,"
                + " paid_amount_cent) VALUES (?, ?, ?, ?, ?, ?, 'completed', 20000, 20000)", order + "_2", order + "_2", dealer, contract, seller, warehouse);
        jdbc.update("INSERT INTO dealer_order_overpayments(id, order_id, dealer_id, sales_entity_id, payment_id, amount_cent, status)"
                + " VALUES (?, ?, ?, ?, ?, 20000, 'offset_applied')", "dov_eps_" + f.s, order, dealer, seller, online + "_b");
        jdbc.update("INSERT INTO dealer_order_overpayment_allocations(id, overpayment_id, usage, amount_cent, target_order_id, confirmation_attachment_ids,"
                + " confirmed_by, confirmed_at, note) VALUES (?, ?, 'offset_order', 20000, ?, '[\"att_eps\"]', 'usr_eps', ?, '抵另一张订单')", "dova_eps_" + f.s,
                "dov_eps_" + f.s, order + "_2", Timestamp.from(at(m0.atDay(14), 15)));
        settlement.settleMonth(f.project, m0);
        confirmed(f, m0.plusMonths(1));
        RequestPostProcessor viewer = new WebLoginFixture(mockMvc, jdbc).staff("usr_eps_fin_" + f.s, "staff", f.project, null,
                "finance.entity_tax.view");
        JsonNode paid = profit(viewer, seller, m0);
        JsonNode returned = profit(viewer, seller, m0.plusMonths(1));
        assertThat(amount(paid, "channel_fee")).isEqualTo(3_000L);
        assertThat(amount(returned, "channel_fee")).as("退款月按原费率冲回").isEqualTo(-600L);
        SoftAssertions.assertSoftly(soft -> {
            soft.assertThat(amount(paid.path("revenue_items"), "income_type", "dealer_goods")).as("线上、对公各 5000 元").isEqualTo(1_000_000L);
            soft.assertThat(paid.path("profit_cent").asLong()).isEqualTo(997_000L);
            soft.assertThat(amount(returned.path("revenue_items"), "income_type", "dealer_goods")).as("减在退成那个月").isEqualTo(-100_000L);
            soft.assertThat(returned.path("profit_cent").asLong()).isEqualTo(-99_400L);
        });
        jdbc.update("UPDATE merchants SET business_entity_id = ?, cooperation_form = 'lease' WHERE id = ?", seller, f.merchant("lease", "bar"));
        JsonNode barOwner = profit(viewer, seller, m0);
        assertThat(barOwner.path("basis").asText()).isEqualTo("dividend");
        assertThat(amount(barOwner.path("revenue_items"), "income_type", "dealer_goods")).as("名下有酒吧的公司照样计").isEqualTo(1_000_000L);
    }

    /**
     * 1202-R2（PGM:498「所有调整一律只对生效时间之后的业务有效，不追溯改变历史」；BSM:749、1761）：场地租金 2025-12-05 12:00 由甲换乙，刷卡 0.60%。10 月租金 10000 元
     * 11-03 挂、11 月租金 3000 元换公司后 12-07 才挂，都归甲；12-20 退 1000 元冲甲 12 月，甲 11 月不动；12 月租金 5000 元归乙。改前全部跟着现行归属到乙。
     * 供货货款同刻由丙换丁，按签收时刻：12-02 签收 800 元归丙、12-08 签收 500 元归丁。
     */
    @Test
    void rentAndGoodsOfOldPeriodsStayWithTheFormerCompany() throws Exception {
        RouteFeeRetroFixture f = fixture();
        String former = entity(f, "a", "原收租公司");
        String current = entity(f, "b", "新收租公司");
        String formerGoods = entity(f, "c", "原供货公司");
        String currentGoods = entity(f, "d", "新供货公司");
        Instant switched = at(LocalDate.of(2025, 12, 5), 12);
        reassigned(f, "venue_rent", former, current, switched);
        reassigned(f, "supply_goods", formerGoods, currentGoods, switched);
        routeFeeSince(f, "pos", 60, at(LocalDate.of(2025, 1, 1), 12));
        String shop = f.merchant("shop", "retail");
        YearMonth october = YearMonth.of(2025, 10);
        String first = rentPosted(f, shop, october, 1_000_000L, LocalDate.of(2025, 11, 3), LocalDate.of(2025, 11, 10));
        rentPosted(f, shop, october.plusMonths(1), 300_000L, LocalDate.of(2025, 12, 7), LocalDate.of(2025, 12, 10));
        refunded(f, "ar_ap_payment", first, 100_000L, at(LocalDate.of(2025, 12, 20), 15));
        rentPosted(f, shop, october.plusMonths(2), 500_000L, LocalDate.of(2026, 1, 3), LocalDate.of(2026, 1, 10));
        supplied(f, shop, 80_000L, LocalDate.of(2025, 12, 2), LocalDate.of(2025, 12, 15));
        supplied(f, shop, 50_000L, LocalDate.of(2025, 12, 8), LocalDate.of(2025, 12, 15));
        for (int i = 1; i <= 3; i++) {
            confirmed(f, october.plusMonths(i));
        }
        RequestPostProcessor viewer = new WebLoginFixture(mockMvc, jdbc).staff("usr_eps_fin_" + f.s, "staff", f.project, null,
                "finance.entity_tax.view");
        SoftAssertions soft = new SoftAssertions();
        long[][] expected = {{1_000_000L, 6_000L, 0L, 0L}, {200_000L, 1_200L, 0L, 0L}, {0L, 0L, 500_000L, 3_000L}};
        for (int i = 0; i < expected.length; i++) {
            YearMonth month = october.plusMonths(i + 1);
            JsonNode a = profit(viewer, former, month);
            JsonNode b = profit(viewer, current, month);
            soft.assertThat(new long[] {amount(a.path("revenue_items"), "income_type", "rent"), amount(a, "channel_fee"),
                    amount(b.path("revenue_items"), "income_type", "rent"), amount(b, "channel_fee")}).as(month + " 甲租金、甲手续费、乙租金、乙手续费")
                    .containsExactly(expected[i]);
        }
        YearMonth december = october.plusMonths(2);
        soft.assertThat(amount(profit(viewer, formerGoods, december).path("revenue_items"), "income_type", "goods")).as("换公司前签收的").isEqualTo(80_000L);
        soft.assertThat(amount(profit(viewer, currentGoods, december).path("revenue_items"), "income_type", "goods")).as("换公司后签收的").isEqualTo(50_000L);
        soft.assertAll();
    }

    /**
     * 1202-R2 单店门票服务费按计费月认公司：11 月 800 元 12-08 过账（应收的账期写付账日所在的 12 月）、12-15 刷卡收，收入与手续费 4.80 元都归换公司前的甲；12 月 600 元归乙；
     * 2026-01 退一张 11 月的票冲回 50 元，记甲 1 月。
     */
    @Test
    void ticketServiceFeeStaysWithTheCompanyOfItsBillingMonth() throws Exception {
        RouteFeeRetroFixture f = fixture();
        String former = entity(f, "a", "原服务费公司");
        String current = entity(f, "b", "新服务费公司");
        reassigned(f, "ticket_service_fee", former, current, at(LocalDate.of(2025, 12, 5), 12));
        routeFeeSince(f, "pos", 60, at(LocalDate.of(2025, 1, 1), 12));
        String bar = f.merchant("lease", "bar");
        YearMonth november = YearMonth.of(2025, 11);
        YearMonth december = november.plusMonths(1);
        YearMonth january = november.plusMonths(2);
        String month = serviceFeeMonth(f, bar, november, 75_000L);
        serviceFeeMonth(f, bar, december, 60_000L);
        String refund = "rf_eps_sbf_" + f.s;
        serviceFeeTicket(f, month, 5_000L, refund);
        jdbc.update("INSERT INTO single_bar_service_fee_adjustments (refund_id, month_id, accounting_period, before_cent, after_cent, refund_due_cent,"
                + " refund_carried_cent) VALUES (?, ?, ?, 80000, 75000, 5000, -5000)", refund, month, january.toString());
        String pay = collected(f, "single_bar_service_fee", bar, december, 80_000L, "pos", at(december.atDay(15), 15));
        String item = pay.substring("pay_".length());
        jdbc.update("UPDATE ar_ap_items SET created_at = ? WHERE id = ?", Timestamp.from(at(december.atDay(8), 15)), item);
        jdbc.update("INSERT INTO internal_payable_schedules (ar_ap_item_id, route, project_id, counterparty_id, billing_period_start, visible_at,"
                + " objection_deadline, designated_pay_day, scheduled_due_date, pay_days_rule_id, route_rule_id, objection_working_days)"
                + " SELECT ?, 'single_bar_service_fee', ?, ?, ?, ?, ?, ?, ?, r.id, r.id, 5 FROM internal_pay_day_rules r ORDER BY r.id LIMIT 1", item, f.project,
                bar, november.atDay(1), Timestamp.from(at(december.atDay(8), 15)), december.atDay(15), december.atDay(15), december.atDay(15));
        for (YearMonth m : List.of(november, december, january)) {
            confirmed(f, m);
        }
        RequestPostProcessor viewer = new WebLoginFixture(mockMvc, jdbc).staff("usr_eps_fin_" + f.s, "staff", f.project, null,
                "finance.entity_tax.view");
        SoftAssertions soft = new SoftAssertions();
        long[][] expected = {{80_000L, 0L, 0L, 0L}, {0L, 480L, 60_000L, 0L}, {-5_000L, 0L, 0L, 0L}};
        for (int i = 0; i < expected.length; i++) {
            JsonNode a = profit(viewer, former, november.plusMonths(i));
            JsonNode b = profit(viewer, current, november.plusMonths(i));
            soft.assertThat(new long[] {amount(a.path("revenue_items"), "income_type", "ticket"), amount(a, "channel_fee"),
                    amount(b.path("revenue_items"), "income_type", "ticket"), amount(b, "channel_fee")})
                    .as(november.plusMonths(i) + " 甲服务费、甲手续费、乙服务费、乙手续费").containsExactly(expected[i]);
        }
        soft.assertAll();
    }

    /**
     * 1199-R1（ENUM:199；BSM:1761）：上月刷卡（0.60%）收按单价出的物业费 2000 元、合同写死的 1000 元，算城市项目公司的收入；能源费 800 元是代收代缴，不算收入、手续费照记。
     * 本月退成 500 元冲本月。改前上月收入 0、利润 −22.80 元。
     */
    @Test
    void propertyFeeIsIncomeOfTheProjectCompanyAndEnergyFeeIsNot() throws Exception {
        RouteFeeRetroFixture f = fixture();
        String city = cityCompany(f);
        String shop = f.merchant("shop", "retail");
        YearMonth m0 = JUNE;
        YearMonth m1 = JULY;
        routeFeeSince(f, "pos", 60, at(m0.minusMonths(1).atDay(1), 12));
        Instant paid = at(m0.atDay(10), 15);
        String priced = collected(f, "property_fee", shop, m0, 200_000L, "pos", paid);
        collected(f, "contract_property_fee", shop, m0, 100_000L, "pos", paid);
        collected(f, "energy_fee", shop, m0, 80_000L, "pos", paid);
        refunded(f, "ar_ap_payment", priced, 50_000L, at(m1.atDay(1), 15));
        confirmed(f, m0);
        confirmed(f, m1);
        RequestPostProcessor viewer = new WebLoginFixture(mockMvc, jdbc).staff("usr_eps_fin_" + f.s, "staff", f.project, null,
                "finance.entity_tax.view");
        JsonNode before = profit(viewer, city, m0);
        JsonNode after = profit(viewer, city, m1);
        SoftAssertions.assertSoftly(soft -> {
            soft.assertThat(amount(before.path("revenue_items"), "income_type", "property_fee")).as("上月物业费 2000＋1000 元").isEqualTo(300_000L);
            soft.assertThat(before.path("revenue_cent").asLong()).as("能源费不算收入").isEqualTo(300_000L);
            soft.assertThat(amount(before, "channel_fee")).as("18.00＋能源费 4.80").isEqualTo(2_280L);
            soft.assertThat(before.path("profit_cent").asLong()).isEqualTo(297_720L);
            soft.assertThat(amount(after.path("revenue_items"), "income_type", "property_fee")).as("本月退成 500 元").isEqualTo(-50_000L);
            soft.assertThat(amount(after, "channel_fee")).as("手续费冲回").isEqualTo(-300L);
        });
    }

    /** 1199-R1、规矩 38：自营酒吧付给本公司的物业费 1000 元，公司记收入、店记费用，合起来为 0。 */
    @Test
    void propertyFeeOfTheSelfOperatedBarNetsToZero() throws Exception {
        RouteFeeRetroFixture f = fixture();
        String city = cityCompany(f);
        String self = f.merchant("self", "bar");
        selfOperated(self, city);
        YearMonth m0 = JUNE;
        String pay = collected(f, "property_fee", self, m0, 100_000L, "cash", at(m0.atDay(10), 15));
        expense("mex_eps_pf_" + f.s, self, m0, "property_fee", 100_000L, "auto_property", pay.substring("pay_".length()));
        confirmed(f, m0);
        RequestPostProcessor viewer = new WebLoginFixture(mockMvc, jdbc).staff("usr_eps_fin_" + f.s, "staff", f.project, null,
                "finance.entity_tax.view");
        JsonNode profit = profit(viewer, city, m0);
        assertThat(amount(profit.path("revenue_items"), "income_type", "property_fee")).isEqualTo(100_000L);
        assertThat(amount(profit, "expense_property_fee")).isEqualTo(100_000L);
        assertThat(profit.path("profit_cent").asLong()).isZero();
    }

    /** 511-R3 名下有酒吧的公司自己收别家租金：渠道费照记 50 元，不含那家酒吧账单的手续费（那笔在它的费用台账）。 */
    @Test
    void companyWithBarsStillBearsTheFeeOfItsOwnRent() throws Exception {
        RouteFeeRetroFixture f = fixture();
        String owner = entity(f, "o", "有酒吧的收租公司");
        attribute(f, owner, "venue_rent");
        String lease = f.merchant("lease", "bar");
        jdbc.update("UPDATE merchants SET business_entity_id = ?, cooperation_form = 'lease' WHERE id = ?", owner, lease);
        String tenant = f.merchant("tenant", "retail");
        YearMonth m0 = YearMonth.from(f.today).minusMonths(1);
        routeFeeSince(f, "aggregate_pay", 60, at(m0.minusMonths(1).atDay(1), 12));
        routeFeeSince(f, "pos", 50, at(m0.minusMonths(1).atDay(1), 12));
        goodsSale(f, lease, 50_000L, at(m0.atDay(8), 20));
        jdbc.update("UPDATE bar_bill_settlements SET settle_channel = 'aggregate_pay', cashier_staff_id = 'usr_eps_cash' WHERE merchant_id = ?", lease);
        collectedRent(f, tenant, m0, 1_000_000L, "pos", at(m0.atDay(10), 15));
        settlement.settleMonth(f.project, m0);
        RequestPostProcessor viewer = new WebLoginFixture(mockMvc, jdbc).staff("usr_eps_fin_" + f.s, "staff", f.project, null,
                "finance.entity_tax.view");
        JsonNode data = profit(viewer, owner, m0);
        assertThat(data.path("basis").asText()).isEqualTo("dividend");
        assertThat(amount(data, "channel_fee")).isEqualTo(5_000L);
    }

    // ---------- 夹具 ----------

    /** 本综合体一版通路费，指定转正时刻（触发器取 updated_at）。返回编号。 */
    private String routeFeeSince(RouteFeeRetroFixture f, String channel, int bps, Instant since) {
        String id = "cfc_eps_" + (++seq) + "_" + f.s;
        jdbc.update("INSERT INTO channel_fee_configs (id, project_id, fee_layer, channel, fee_bps, status, is_draft, updated_at)"
                + " VALUES (?, ?, 'route', ?, ?, 'active', FALSE, ?)", id, f.project, channel, bps, Timestamp.from(since));
        return id;
    }

    /** 本店一笔已收的合同租金（应收与财务登记的收款直插，台账所属月写上月）。 */
    private String collectedRent(RouteFeeRetroFixture f, String merchant, YearMonth month, long cent, String method, Instant at) {
        return collected(f, "contract_rent", merchant, month, cent, method, at);
    }

    /** 往来方一笔已收的应收，返回收款编号。 */
    private String collected(RouteFeeRetroFixture f, String sourceType, String counterparty, YearMonth month, long cent, String method, Instant at) {
        String id = ledger(sourceType, "src_eps_" + (++seq) + "_" + f.s, "receivable", counterparty, cent, month);
        jdbc.update("UPDATE ar_ap_items SET project_id = ?, paid_amount_cent = amount_cent, unpaid_amount_cent = 0, status = 'paid' WHERE id = ?",
                f.project, id);
        jdbc.update("INSERT INTO ar_ap_payments (id, ar_ap_item_id, amount_cent, payment_method, payment_time, created_at) VALUES (?, ?, ?, ?, ?, now())",
                "pay_" + id, id, cent, method, Timestamp.from(at));
        return "pay_" + id;
    }

    /** 某月的合同租金 postedOn 挂账、paidOn 刷卡收清，返回收款编号。 */
    private String rentPosted(RouteFeeRetroFixture f, String merchant, YearMonth month, long cent, LocalDate postedOn, LocalDate paidOn) {
        String pay = collectedRent(f, merchant, month, cent, "pos", at(paidOn, 15));
        jdbc.update("UPDATE ar_ap_items SET created_at = ? WHERE id = ?", Timestamp.from(at(postedOn, 15)), pay.substring("pay_".length()));
        return pay;
    }

    /** 门店 signedOn 签收、paidOn 付清的一笔要货货款（应付没有账期）。 */
    private void supplied(RouteFeeRetroFixture f, String store, long cent, LocalDate signedOn, LocalDate paidOn) {
        String order = "itf_eps_" + (++seq) + "_" + f.s;
        jdbc.update("INSERT INTO inventory_transfer_orders (id, transfer_type, from_owner_type, from_owner_id, to_owner_type, to_owner_id, status)"
                + " VALUES (?, 'supply', 'supply_entity', ?, 'merchant', ?, 'completed')", order, "se_eps_" + f.s, store);
        String id = ledger("inventory_transfer", order, "payable", "se_eps_" + f.s, cent, YearMonth.from(signedOn));
        jdbc.update("UPDATE ar_ap_items SET project_id = ?, accounting_period = NULL, created_at = ?, paid_amount_cent = amount_cent, unpaid_amount_cent = 0,"
                + " status = 'paid' WHERE id = ?", f.project, Timestamp.from(at(signedOn, 15)), id);
        jdbc.update("INSERT INTO ar_ap_item_sources (id, ar_ap_item_id, source_type, source_id, amount_cent, created_at)"
                + " VALUES (?, ?, 'inventory_transfer', ?, ?, now())", "src_" + id, id, order, cent);
        jdbc.update("INSERT INTO ar_ap_payments (id, ar_ap_item_id, amount_cent, payment_method, payment_time, created_at)"
                + " VALUES (?, ?, ?, 'bank_transfer', ?, now())", "pay_" + id, id, cent, Timestamp.from(at(paidOn, 15)));
    }

    /** 本店某计费月的门票服务费：一张未退的票，应计 cent。返回月编号。 */
    private String serviceFeeMonth(RouteFeeRetroFixture f, String bar, YearMonth month, long cent) {
        String id = "sbfm_eps_" + month + "_" + f.s;
        jdbc.update("INSERT INTO single_bar_service_fee_months (id, project_id, bar_merchant_id, billing_month) VALUES (?, ?, ?, ?)", id, f.project, bar,
                month.atDay(1));
        serviceFeeTicket(f, id, cent, null);
        return id;
    }

    private void serviceFeeTicket(RouteFeeRetroFixture f, String month, long cent, String refund) {
        jdbc.update("INSERT INTO single_bar_service_fee_tickets (parent_ticket_id, order_id, month_id, base_cent, config_id, fee_bps, fee_cent, refund_id)"
                + " VALUES (?, ?, ?, ?, 'csfc_eps', 1000, ?, ?)", "tkt_eps_sbf" + (++seq) + "_" + f.s, "ord_eps_" + f.s, month, cent * 10, cent, refund);
    }

    private String refunded(RouteFeeRetroFixture f, String sourceType, String target, long cent, Instant at) {
        String id = "rf_eps_" + (++seq) + "_" + f.s;
        jdbc.update("INSERT INTO finance_refunds (id, target_id, refund_amount_cent, refund_channel, refund_direction, reason, status, project_id, source_type,"
                + " requested_by, created_at, updated_at, succeeded_at) VALUES (?, ?, ?, 'pos', 'original', '原路退回', 'success', ?, ?, 'usr_eps_req', now(), now(), ?)",
                id, target, cent, f.project, sourceType, Timestamp.from(at));
        return id;
    }

    private void confirmed(RouteFeeRetroFixture f, YearMonth month) {
        jdbc.update("INSERT INTO settlement_bills (id, project_id, period_start, period_end, status) VALUES (?, ?, ?, ?, 'confirmed')",
                "sb_eps_" + month + "_" + f.s, f.project, month.atDay(1), month.atEndOfMonth());
    }

    /** 客人在 App 付的一笔停车费（微信），返回缴费编号。 */
    private String parkingPaid(RouteFeeRetroFixture f, String receiver, long cent, Instant at) {
        String id = "pp_eps_" + (++seq) + "_" + f.s;
        jdbc.update("INSERT INTO customers (id, phone, masked_phone, status, created_at, updated_at) VALUES (?, ?, '***', 'active', now(), now())",
                "cus_" + id, "enc:v1:" + id);
        jdbc.update("INSERT INTO parking_sessions (id, project_id, vendor_session_ref, plate_no, entered_at) VALUES (?, ?, ?, '粤A00001', ?)",
                "ps_" + id, f.project, id, Timestamp.from(at.minusSeconds(3_600)));
        jdbc.update("INSERT INTO finance_payment_intents (id, business_order_type, business_order_id, amount_cent, currency, channel, status, created_at,"
                + " updated_at) VALUES (?, 'parking_fee', ?, ?, 'CNY', 'wechat', 'paid', now(), now())", "pi_" + id, id, cent);
        jdbc.update("INSERT INTO parking_payments (id, project_id, session_id, customer_id, amount_cent, payment_intent_id, status, paid_at, grace_until,"
                + " receiver_entity_id, idempotency_key) VALUES (?, ?, ?, ?, ?, ?, 'paid', ?, ?, ?, ?)", id, f.project, "ps_" + id, "cus_" + id, cent, "pi_" + id,
                Timestamp.from(at), Timestamp.from(at.plusSeconds(900)), receiver, id);
        return id;
    }

    /** 客人在 App 买的一张停车抵免券（微信），返回购买单编号。 */
    private String parkingVoucherPaid(RouteFeeRetroFixture f, String receiver, long cent, Instant at) {
        String id = "pvo_eps_" + (++seq) + "_" + f.s;
        jdbc.update("INSERT INTO customers (id, phone, masked_phone, status, created_at, updated_at) VALUES (?, ?, '***', 'active', now(), now())",
                "cus_" + id, "enc:v1:" + id);
        jdbc.update("INSERT INTO voucher_definitions (id, name, voucher_kind, redeem_method, settlement_mode, status, transferable, created_at, updated_at)"
                + " VALUES (?, '停车抵免券', 'parking', 'parking_payment', 'none', 'active', FALSE, now(), now())", "vd_" + id);
        jdbc.update("INSERT INTO voucher_instances (id, definition_id, customer_id, code, source_type, source_ref, status, issued_at, created_at, updated_at)"
                + " VALUES (?, ?, ?, ?, 'purchase', ?, 'issued', now(), now(), now())", "vi_" + id, "vd_" + id, "cus_" + id, "vi_" + id, id);
        jdbc.update("INSERT INTO finance_payment_intents (id, business_order_type, business_order_id, amount_cent, currency, channel, status, created_at,"
                + " updated_at) VALUES (?, 'parking_voucher', ?, ?, 'CNY', 'wechat', 'paid', now(), now())", "pi_" + id, id, cent);
        jdbc.update("INSERT INTO parking_voucher_orders (id, project_id, customer_id, amount_cent, credit_minutes, payment_intent_id, receiver_entity_id, status,"
                + " paid_at, voucher_instance_id, idempotency_key) VALUES (?, ?, ?, ?, 120, ?, ?, 'paid', ?, ?, ?)", id, f.project, "cus_" + id, cent, "pi_" + id,
                receiver, Timestamp.from(at), "vi_" + id, id);
        return id;
    }

    /** 停车系统回报的一笔收款；platformPayment 不为空＝平台已收的那笔。 */
    private void parkingReported(RouteFeeRetroFixture f, long cent, String channel, String platformPayment, Instant at) {
        String id = "pv_eps_" + (++seq) + "_" + f.s;
        jdbc.update("INSERT INTO parking_vendor_payments (id, project_id, vendor_payment_ref, amount_cent, channel, paid_at, platform_payment_id)"
                + " VALUES (?, ?, ?, ?, ?, ?, ?)", id, f.project, id, cent, channel, Timestamp.from(at), platformPayment);
    }

    /** 本综合体唯一一家城市项目公司。 */
    private String cityCompany(RouteFeeRetroFixture f) {
        String id = entity(f, "c", "城市项目公司");
        jdbc.update("UPDATE business_entities SET entity_role = 'project_company' WHERE id = ?", id);
        jdbc.update("INSERT INTO business_entity_projects (business_entity_id, project_id) VALUES (?, ?)", id, f.project);
        return id;
    }

    private String store(RouteFeeRetroFixture f, String tag, String format, String owner, boolean self, String supervising) {
        String id = f.merchant(tag, format);
        jdbc.update("UPDATE merchants SET business_entity_id = ?, cooperation_form = ?, supervising_company_id = ? WHERE id = ?", owner,
                self ? "self_operated" : "lease", supervising, id);
        return id;
    }

    /** 通票指定某店的一份权益核销一次（真实结算消费者直调本体）：share 为 0 即零元权益。返回核销编号。 */
    private String storePackage(RouteFeeRetroFixture f, String merchant, long share, long price, Instant at) {
        String order = f.orderOnly(at.minusSeconds(3_600L), 20_000L);
        String ticket = f.ticket(order, 1, 1, parts());
        String entitlement = f.entitlement("ent_" + ticket, "meal", order, ticket, merchant, 1, share, Timestamp.from(at.minusSeconds(3_600L)));
        jdbc.update("UPDATE issued_entitlements SET used_times = 1 WHERE id = ?", entitlement);
        String vid = "v_eps_s" + (++seq) + "_" + f.s;
        SettlementSettledConsumer target = AopTestUtils.getUltimateTargetObject(settled);
        target.onSettlementSettled(new SettlementSettledEvent(vid, at, entitlement, order, f.type, "meal", merchant, 1, 1, 1, share,
                at.plusSeconds(86_400L * 30), merchant, price, null, f.project, ticket));
        return vid;
    }

    private Instant reversePackage(String vid, String merchant) {
        var fact = jdbc.queryForMap("SELECT entitlement_id, order_id FROM settlement_transactions WHERE id = ?", "st_vs_" + vid);
        return reverse("st_vs_" + vid, (String) fact.get("entitlement_id"), (String) fact.get("order_id"), merchant);
    }

    private long internalSettled(String entity, YearMonth month) {
        return sum("SELECT COALESCE(SUM(s.internal_settled_cent + s.recovery_internal_settled_cent), 0) FROM settlement_bill_format_shares s"
                + BILLS + " AND s.beneficiary_kind = 'entity' AND s.beneficiary_entity_id = ?", month.atDay(1), entity);
    }

    private RouteFeeRetroFixture fixture() throws Exception {
        return new RouteFeeRetroFixture(jdbc, null, events, settled, shares, reviews, transactions, businessDays);
    }

    private String entity(RouteFeeRetroFixture f, String tag, String name) {
        String id = "be_eps_" + tag + "_" + f.s;
        jdbc.update("INSERT INTO business_entities (id, entity_name, entity_role, status, created_at, updated_at)"
                + " VALUES (?, ?, 'management_company', 'active', now(), now())", id, name + f.s);
        return id;
    }

    /** 本综合体这类收入先归 former，at 那一刻换成 current（旧行停用、新行启用，同复核转正的写法）。 */
    private void reassigned(RouteFeeRetroFixture f, String stream, String former, String current, Instant at) {
        attribute(f, former, stream);
        jdbc.update("UPDATE revenue_stream_attribution SET id = id || '_old', status = 'inactive', updated_at = ? WHERE id = ?", Timestamp.from(at),
                "rsa_eps_" + stream + "_" + f.s);
        attribute(f, current, stream);
        jdbc.update("UPDATE revenue_stream_attribution SET activated_at = ?, updated_at = ? WHERE id = ?", Timestamp.from(at), Timestamp.from(at),
                "rsa_eps_" + stream + "_" + f.s);
    }

    /** 项目级收入归属直插（不走收入归属写入口），2020 年起在用：出厂默认行没有启用时刻、一直在用，插成此刻启用的话过去月份会取到出厂那家。 */
    private void attribute(RouteFeeRetroFixture f, String entity, String... streams) {
        for (String stream : streams) {
            jdbc.update("INSERT INTO revenue_stream_attribution (id, project_id, revenue_stream, management_entity_id, beneficiary_kind, status,"
                    + " updated_by, updated_at) VALUES (?, ?, ?, ?, 'entity', 'active', 'tester', DATE '2020-01-01')", "rsa_eps_" + stream + "_" + f.s,
                    f.project, stream, entity);
        }
    }

    private void selfOperated(String merchant, String entity) {
        jdbc.update("UPDATE merchants SET business_entity_id = ?, cooperation_form = 'self_operated' WHERE id = ?", entity, merchant);
    }

    private String ride(String merchant, String id) {
        jdbc.update("INSERT INTO amusement_projects (id, project_name, capacity, open_status, merchant_id, created_at, updated_at)"
                + " VALUES (?, '自营口径游乐项目', 10, 'open', ?, now(), now())", id, merchant);
        return id;
    }

    /** 组合通票指定本店的有价套餐：专属本店、按内部结算价直付（真实结算消费者直调本体）。 */
    private void exclusiveByPrice(RouteFeeRetroFixture f, String order, String ticket, String bar, long share, long price, Instant at) {
        String entitlement = "ent_" + ticket + "_" + bar;
        jdbc.update("UPDATE issued_entitlements SET used_times = 1 WHERE id = ?", entitlement);
        String vid = "v_eps_x_" + f.s;
        SettlementSettledConsumer target = AopTestUtils.getUltimateTargetObject(settled);
        target.onSettlementSettled(new SettlementSettledEvent(vid, at, entitlement, order, f.type, "entry", bar, 1, 1, 1, share,
                at.plusSeconds(86_400L * 30), bar, price, null, f.project, ticket));
    }

    /** 一杯赠饮的核销（真实结算消费者直调本体）。返回事实编号。 */
    private String giftDrink(RouteFeeRetroFixture f, String order, String ticket, String entitlement, String bar, Instant at) {
        String vid = "v_eps_gd" + (++seq) + "_" + f.s;
        SettlementSettledConsumer target = AopTestUtils.getUltimateTargetObject(settled);
        target.onSettlementSettled(new SettlementSettledEvent(vid, at, entitlement, order, f.type, "gift_drink", bar, 1, 1, 1, 0L,
                at.plusSeconds(86_400L * 30), null, null, null, f.project, ticket));
        return "st_vs_" + vid;
    }

    /** 撤销一次核销（真实冲正消费者直调本体）。返回冲正落账时刻。 */
    private Instant reverse(String fact, String entitlement, String order, String merchant) {
        String vid = fact.substring("st_vs_".length());
        SettlementReversedConsumer target = AopTestUtils.getUltimateTargetObject(reversed);
        target.onVerificationReversed(new VerificationReversedEvent(vid, "rv_" + vid, entitlement, order, merchant, 1));
        return jdbc.queryForObject("SELECT business_at FROM settlement_transactions WHERE id = ?", Timestamp.class, "st_vr_rv_" + vid)
                .toInstant();
    }

    /** 应收应付一行（来源类型、来源编号、往来方、台账所属月由调用方给）。返回编号。 */
    private String ledger(String sourceType, String sourceId, String direction, String counterparty, long cent, YearMonth period) {
        String id = "arap_eps_" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
        jdbc.update("INSERT INTO ar_ap_items (id, item_no, direction, counterparty_id, source_type, source_id, amount_cent, paid_amount_cent,"
                + " unpaid_amount_cent, currency, due_date, accounting_period, status, created_at, updated_at)"
                + " VALUES (?, ?, ?, ?, ?, ?, ?, 0, ?, 'CNY', CURRENT_DATE + 30, ?, 'open', now(), now())",
                id, "NO-" + id, direction, counterparty, sourceType, sourceId, cent, cent, period.toString());
        return id;
    }

    /**
     * 该次核销的送酒应付或对冲应收（同 PassGiftCostChainJdbcTests：source_id＝核销编号，挂在同一事实上；台账所属月缺省取该事实落账月，period 非空则用
     * period——生产对冲应收按撤销当天记）。返回编号。
     */
    private String arAp(String direction, String fact, String counterparty, long cent, String period) {
        String id = "arap_eps_" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
        jdbc.update("""
                INSERT INTO ar_ap_items (id, item_no, direction, counterparty_id, source_type, source_id, amount_cent, paid_amount_cent,
                    unpaid_amount_cent, currency, due_date, accounting_period, status, created_at, updated_at)
                SELECT ?, ?, ?, ?, 'pass_drink_settlement', verification_id, ?, 0, ?, 'CNY', CURRENT_DATE + 30,
                       COALESCE(?, to_char(business_at, 'YYYY-MM')), 'open', now(), now()
                  FROM settlement_transactions WHERE id = ?""", id, "NO-" + id, direction, counterparty, cent, cent, period, fact);
        return id;
    }

    /** 本店一张已结清的商品账单（前置态直插：卡座在本综合体的空间里，现金一次结清，不带服务费小费）。 */
    private void goodsSale(RouteFeeRetroFixture f, String bar, long cent, Instant at) {
        String space = "sp_eps_" + bar;
        String table = "tbl_eps_g_" + bar;
        Timestamp ts = Timestamp.from(at);
        jdbc.update("INSERT INTO spaces (id, project_id, space_name, space_type, area_square_meter, status, created_at, updated_at)"
                + " VALUES (?, ?, '自营口径卡座区', 'shop', 30, 'active', now(), now())", space, f.project);
        jdbc.update("INSERT INTO bar_tables (id, bar_id, merchant_id, table_code, table_name, table_type, capacity, allowed_pass_free_guest_count,"
                + " min_consumption_cent, currency, status, created_at, updated_at, space_id)"
                + " VALUES (?, ?, ?, ?, '散台', 'card_seat', 4, 0, 0, 'CNY', 'active', now(), now(), ?)", table, bar, bar, "EPSG-" + bar, space);
        jdbc.update("INSERT INTO bar_orders (id, bar_id, merchant_id, table_id, order_source, status, total_amount_cent, currency, created_at, updated_at)"
                + " VALUES (?, ?, ?, ?, 'staff', 'created', ?, 'CNY', ?, ?)", "bo_eps_" + bar, bar, bar, table, cent, ts, ts);
        jdbc.update("INSERT INTO bar_bills (id, bill_no, order_id, bar_id, merchant_id, table_id, subtotal_amount_cent, discount_amount_cent,"
                + " deposit_deduct_amount_cent, payable_amount_cent, paid_amount_cent, currency, payment_status, settlement_status, tip_amount_cent,"
                + " created_at, updated_at) VALUES (?, ?, ?, ?, ?, ?, ?, 0, 0, ?, ?, 'CNY', 'paid', 'settled', 0, ?, ?)",
                "bb_eps_" + bar, "EPS" + bar, "bo_eps_" + bar, bar, bar, table, cent, cent, cent, ts, ts);
        jdbc.update("INSERT INTO bar_bill_settlements (id, bill_id, settle_channel, settlement_amount_cent, merchant_id, settled_at)"
                + " VALUES (?, ?, 'cash', ?, ?, ?)", "bs_eps_" + bar, "bb_eps_" + bar, cent, bar, ts);
    }

    /** 本店没收的订台定金（前置态直插：已付定金、爽约没收）。 */
    private void forfeitedDeposit(String bar, long cent, Instant settledAt) {
        String table = "tbl_eps_" + bar;
        jdbc.update("INSERT INTO bar_tables (id, bar_id, merchant_id, table_code, table_name, table_type, capacity, allowed_pass_free_guest_count,"
                + " min_consumption_cent, currency, status, created_at, updated_at)"
                + " VALUES (?, ?, ?, ?, '卡座', 'card_seat', 6, 2, 50000, 'CNY', 'active', now(), now())", table, bar, bar, "EPS-" + bar);
        jdbc.update("INSERT INTO bar_reservations (id, bar_id, merchant_id, table_id, reserved_at, guest_count, deposit_amount_cent, deposit_status,"
                + " deposit_channel, deposit_paid_at, order_source, status, deposit_settlement, deposit_settled_at, created_at, updated_at)"
                + " VALUES (?, ?, ?, ?, ?, 2, ?, 'paid', 'cash', ?, 'customer', 'cancelled', 'forfeited', ?, now(), now())", "res_eps_" + bar, bar, bar,
                table, Timestamp.from(settledAt), cent, Timestamp.from(settledAt.minusSeconds(86_400L)), Timestamp.from(settledAt));
    }

    /** 本店一笔出库（销货成本）。 */
    private void outbound(String bar, long cent, Instant at) {
        jdbc.update("INSERT INTO inventory_items (id, item_name, item_type, unit, status, created_at, updated_at)"
                + " VALUES (?, '自营口径酒水', 'drink', '瓶', 'active', now(), now())", "item_eps_" + bar);
        jdbc.update("INSERT INTO inventory_stock_movements (id, movement_type, item_id, source_location_id, target_location_id, quantity, merchant_id,"
                + " unit_cost_cent, total_cost_cent, status, created_at) VALUES (?, 'outbound', ?, ?, NULL, 1, ?, ?, ?, 'completed', ?)",
                "mv_eps_" + bar, "item_eps_" + bar, "loc_eps_" + bar, bar, cent, cent, Timestamp.from(at));
    }

    private void expense(String id, String merchant, YearMonth period, String type, long cent, String source, String sourceRef) {
        jdbc.update("INSERT INTO merchant_expense_entries (id, merchant_id, period, expense_type, amount_cent, source, source_ref, note, operator_user_id,"
                + " created_at) VALUES (?, ?, ?, ?, ?, ?, ?, '自营口径费用', 'usr_eps', now())", id, merchant, period.toString(), type, cent, source,
                sourceRef);
    }

    /** 收入 a) 同一取数里映射为门票收入的部分：业态份额行（酒吧、其他）、门票综合服务费列、赠送权益预估成本列（同 EntityIncomeService.platform）。 */
    private long ticketShares(String entity, YearMonth month) {
        return sum("SELECT COALESCE(SUM(s.gross_revenue_cent - s.comp_service_fee_cent - s.gift_cost_cent + s.recovery_net_cent), 0)"
                + " FROM settlement_bill_format_shares s" + BILLS + " AND s.beneficiary_kind = 'entity' AND s.beneficiary_entity_id = ?"
                + " AND s.business_format NOT IN ('amusement', 'media', 'catering', 'retail')", month.atDay(1), entity)
                + sum("SELECT COALESCE(SUM(b.comp_service_fee_exclusive_cent + COALESCE((SELECT SUM(s.comp_service_fee_cent)"
                + " FROM settlement_bill_format_shares s WHERE s.bill_id = b.id), 0)), 0) FROM settlement_bills b"
                + " WHERE b.status IN ('confirmed', 'settled') AND b.period_start = ? AND b.fee_beneficiary_entity_id = ?", month.atDay(1), entity)
                + sum("SELECT COALESCE(SUM(COALESCE((SELECT SUM(s.gift_cost_cent) FROM settlement_bill_format_shares s WHERE s.bill_id = b.id), 0)), 0)"
                + " FROM settlement_bills b WHERE b.status IN ('confirmed', 'settled') AND b.period_start = ? AND b.gift_beneficiary_entity_id = ?",
                month.atDay(1), entity);
    }

    /** 一份已执行的赠送权益预估成本追溯申请（夹具直插，同 RouteFeeRetroFixture.executedDelta）。返回申请编号。 */
    private String retroApplication(String s, YearMonth month) {
        String app = "scra_eps_" + (++seq) + "_" + s;
        jdbc.update("INSERT INTO settlement_config_retro_applications (id, config_type, config_id, retro_from, retro_to, reason, status,"
                + " submitted_by, reason_category, fee_label) VALUES (?, 'pass_gift_cost', 'pgc_default', ?, ?, '赠送权益预估成本谈定晚于起始日',"
                + " 'executed', 'usr_eps', 'late_contract', '赠送权益预估成本')", app, month.atDay(1), month.atEndOfMonth());
        return app;
    }

    /** 结算单上一条已过账的追溯行（酒吧业态）与它的所属原月（夹具直插，同 RetroInvoiceItemsJdbcTests）。 */
    private void retroLine(String bill, String app, String kind, String merchant, String entity, long cent, YearMonth original,
                           String originalBill) {
        String id = "sbrl_eps_" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
        jdbc.update("INSERT INTO settlement_bill_retro_lines (id, bill_id, application_id, line_type, kind, merchant_id, business_format, entity_id,"
                + " amount_cent, status) VALUES (?, ?, ?, 'adjust', ?, ?, 'bar', ?, ?, 'posted')", id, bill, app, kind, merchant, entity, cent);
        jdbc.update("INSERT INTO settlement_bill_retro_line_months (line_id, original_month, original_bill_id, amount_cent) VALUES (?, ?, ?, ?)",
                id, original.atDay(1), originalBill, cent);
    }

    private long sum(String sql, Object... args) {
        return jdbc.queryForObject(sql, Long.class, args);
    }

    // ---------- 请求 ----------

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

    /** 收入或成本分项里 key＝type 那一项的说明（没有这一项或说明为空都返回空串）。 */
    private static String note(JsonNode data, String field, String key, String type) {
        String item = item(data, field, key, type);
        return item.substring(item.indexOf('|') + 1);
    }

    /** 收入或成本各分项的说明（空的不列）。 */
    private static List<String> notes(JsonNode data, String field) {
        List<String> out = new ArrayList<>();
        data.path(field).forEach(n -> {
            if (n.hasNonNull("note")) {
                out.add(n.path("note").asText());
            }
        });
        return out;
    }

    /** 成本分项某类的金额（没有这一项为 0）。 */
    private static long amount(JsonNode data, String costType) {
        return amount(data.path("cost_items"), "cost_type", costType);
    }

    private static long amount(JsonNode items, String key, String type) {
        for (JsonNode n : items) {
            if (type.equals(n.path(key).asText())) {
                return n.path("amount_cent").asLong();
            }
        }
        return 0L;
    }
}
