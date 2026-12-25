package com.complex.platform.finance;

// 文件版本：V0.12

import com.complex.platform.bar.BarRevenueSourceService;
import com.complex.platform.common.BusinessDayResolver;
import com.complex.platform.common.api.ApiException;
import com.complex.platform.common.money.MoneyRounding;
import com.complex.platform.dividend.DividendRepository;
import com.complex.platform.settlement.ConfigVersionAt;
import com.complex.platform.settlement.InternalPriceRetroAmounts;
import com.complex.platform.settlement.JdbcSettlementBillRepository;
import com.complex.platform.settlement.JdbcSettlementTransactionRepository;
import com.complex.platform.settlement.RevenueStreamAttributionRepository;
import com.complex.platform.settlement.SingleBarServiceFeeService;
import com.complex.platform.settlement.TicketDistributionSettlementService;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.time.YearMonth;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.function.Predicate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;

/**
 * 第十八批 AR 段第 233 条 233-R4：按主体、按月、按收入类型归集含税收入（系统计算金额与利润的收入基数）。只读、不建表、不单出接口，
 * 由 233-R5 登记申报时现算。依据 ENUM:201「每个主体 × 每类收入 × 每种税……」；BSM:1760「五家主体各自的收入、成本与利润，由平台汇总计算……
 * 平台据此与自身的内部结算数据合并计算」；BSM:1713～1723 收入归属表；第十八批裁决 60「收入＝按收入归属配置归到该主体的各类收入（含税实收）……
 * 酒吧经营主体沿用持股分红的税前口径（收入−销货成本−费用）」。
 *
 * <p>数据已定才算：该月没有已确认或已结清的月度分账单一律 409 TICKET_SETTLEMENT_PENDING（谓词同 JdbcDividendRepository
 * .listUnconfirmedTicketSettlementMonths）；酒吧收入来源未定 409 BAR_REVENUE_PENDING（同分红正式单）。</p>
 *
 * <p>口径分流按主体名下有无酒吧商户或名下有游乐项目或有过游乐域内结算行的游乐商户（经营主体同 210-R1：生效绑定的运营主体，否则商户档案上的经营主体），不按主体角色
 * （V410 后酒吧公司也是 management_company）。有的按持股分红口径逐店取：酒吧取商品收入减已退成商品分项（catering）、月结定格的服务费扣留
 * （nonstd_service，BSM:1719）与服务点单管理费（nonstd_service，第 1104 条，BSM:1715）、已确认月度分账单本店专属直付（ticket）与其余分账（spv_service），另取没收的订台定金（catering，第十八批 DQ 段第 620 条）与
 * 通票送酒结算款及其内部结算价追溯（spv_service，第十八批 DQ 段第 530 条）；第十八批 CC 段 401-R1（ENUM:297「引进参股的游乐项目
 * 的参股方为引进该项目的域主管公司」；BSM:753「与实际提供服务的游乐商户结算」；按常理比照第十八批裁决 60 对酒吧经营主体的处理）起，名下有游乐项目或有过游乐域内结算行的
 * 游乐商户（引进参股的游乐项目经营主体）取游乐域内结算收入（game，同持股分红正式单 revenue_amusement）。其余主体按平台口径取归到本主体的部分：组合通票业态份额（扣出归娱乐平台公司的
 * 门票综合服务费与赠送权益预估成本）、门票综合服务费与赠送权益预估成本收款主体快照、到期未核销票款（BSM:1713）、单一酒吧门票综合服务费、
 * 传媒演出结算（BSM:1721、1145）、场地租金（venue_rent 收入归属）、停车费（BSM:1723）、门店要货货款（supply_goods 收入归属）。跨月撤销的核销与跨月调整的
 * 演出结算在当期冲正（BSM:1760「已封账历史账单不回改，跨月退款和调整在当期生成冲正」）。</p>
 *
 * <p>第十八批 DQ 段第 716 条 716-R1（BSM:1463 / PGM:580「在商户档案上标注为自营的商户视同公司自有」；JDQ2-01、JDQ2-02、JDQ2-26）：合作方式为自营的酒吧与
 * 游乐商户不算持股分红口径的「名下商户」，其经营主体走平台口径；自营酒吧的店内收入并入（自己付给自己的不计），各项写「含自营店：店名」。</p>
 */
@Service
public class EntityIncomeService {

    /**
     * 一项收入：incomeType 同 EntityTaxService.INCOME_LABELS；amountCent 含税、可为负（跨月冲正）；source 为来源说明。note：第十八批 DQ 段第 711 条
     * （JDQ2-24；追-61「记执行当月，单列一行写来自哪几个月」；规矩 19）追溯调整与跨月撤销冲减的说明（即 source，写所属原月），收入成本利润页在该类收入旁
     * 显示，其余为空。selfStore：第十八批 DQ 段第 716 条（JDQ2-26）并入的自营店店名，收入成本利润页在该类收入旁写「含自营店：店名」，其余为空。
     */
    public record IncomeItem(String incomeType, long amountCent, String source, String note, String selfStore) {
        public IncomeItem(String incomeType, long amountCent, String source, String note) {
            this(incomeType, amountCent, source, note, null);
        }

        public IncomeItem(String incomeType, long amountCent, String source) {
            this(incomeType, amountCent, source, null, null);
        }

        /** 追溯调整与跨月撤销冲减：说明即来源文字。 */
        static IncomeItem noted(String incomeType, long amountCent, String text) {
            return new IncomeItem(incomeType, amountCent, text, text);
        }
    }

    /** 份额行与到期未核销按业态定收入类型：bar、other→ticket（ENUM:32 娱乐平台公司只把归属酒吧域的份额确认为自身收入），amusement→game，media→show。 */
    private static final String FORMAT_TYPE = "CASE %s WHEN 'amusement' THEN 'game' WHEN 'media' THEN 'show' WHEN 'catering' THEN 'catering'"
            + " WHEN 'retail' THEN 'retail' ELSE 'ticket' END";
    private static final String CONFIRMED = "b.status IN ('confirmed', 'settled')";
    /** 商户（别名 m）的经营主体：生效绑定的运营主体，否则商户档案上的经营主体（同 210-R1）。 */
    static final String OWNER = "COALESCE((SELECT b.operation_entity_id FROM business_entity_bindings b WHERE b.merchant_id = m.id"
            + " AND b.status = 'active' ORDER BY b.created_at DESC, b.id LIMIT 1), m.business_entity_id)";
    /** 第十八批 DQ 段第 716 条：经营主体为参数的自营酒吧与游乐商户 id。 */
    static final String SELF_OPERATED_IDS = selfOperatedIds("'bar', 'amusement'");
    /** 第 720 条：经营主体为参数的自营餐饮、零售、其他类店 id。 */
    static final String SELF_OPERATED_STORE_IDS = selfOperatedIds("'catering', 'retail', 'other'");

    private static String selfOperatedIds(String types) {
        return "SELECT m.id FROM merchants m WHERE m.merchant_type IN (" + types + ") AND NOT (" + notSelfOperated("m") + ") AND " + OWNER + " = ?";
    }

    /**
     * 第十八批 DQ 段第 552、716 条（任务第 3 条④「游乐侧与酒吧侧同一处改，同一口径、同一个判断函数」）：商户（别名 alias）不是自营。BSM:1463 / PGM:580
     * 「在商户档案上标注为自营的商户视同公司自有」——只认档案上的合作方式，未填按非自营（JDQ3-02）。
     */
    public static String notSelfOperated(String alias) {
        return alias + ".cooperation_form IS DISTINCT FROM 'self_operated'";
    }

    /**
     * 第十八批 FY 段 511-R3：公司自己收的第三方支付及其原路退款，费率按原收款那一刻取。停车系统自收的没写通路或认不出的按聚合支付；它回报的平台已收那笔已在
     * 停车缴费里；经销线上支付归订单的销售主体。第 886 条：客人花钱买的停车抵免券归购买单的收款主体，只有全额退；没用于本次停车退回的缴费收款没计，退款也不减。
     * 第 1113 条：各列同 {@link ArApRouteFeeSources#ROWS}，当月手续费、追溯列单与追溯差额共用。
     */
    private static final String RECEIPTS =
            "SELECT COALESCE(a.entity_id, own.management_entity_id) entity_id, a.stream, a.project_id, a.channel, a.paid_at, a.counted_at, a.sign, a.low_cent,"
            + " a.high_cent, a.receipt_id, a.receipt_cent, a.doc, a.doc_no FROM (" + ArApRouteFeeSources.ROWS + ") a LEFT JOIN LATERAL ("
            + RevenueStreamAttributionRepository.attributionAt("a.project_id", "a.stream", "a.owned_at")
            + ") own ON a.entity_id IS NULL AND a.stream IS NOT NULL WHERE a.bar_id IS NULL"
            + " UNION ALL SELECT p.receiver_entity_id, NULL, p.project_id, n.channel, p.paid_at, p.paid_at, 1, 0, p.amount_cent,"
            + " p.id, p.amount_cent, 'parking_fee', p.id"
            + " FROM parking_payments p JOIN finance_payment_intents n ON n.id = p.payment_intent_id WHERE p.status = 'paid'"
            + " UNION ALL SELECT o.receiver_entity_id, NULL, o.project_id, n.channel, o.paid_at, o.paid_at, 1, 0, o.amount_cent,"
            + " o.id, o.amount_cent, 'parking_voucher', o.id"
            + " FROM parking_voucher_orders o JOIN finance_payment_intents n ON n.id = o.payment_intent_id WHERE o.status = 'paid'"
            + " UNION ALL SELECT o.receiver_entity_id, NULL, o.project_id, n.channel, o.paid_at, r.succeeded_at, -1, 0, r.refund_amount_cent,"
            + " o.id, o.amount_cent, 'parking_voucher', o.id"
            + " FROM parking_voucher_orders o JOIN finance_payment_intents n ON n.id = o.payment_intent_id"
            + " JOIN finance_refunds r ON r.source_type = 'parking_refund' AND r.target_id = o.id AND r.status = 'success'"
            + " UNION ALL SELECT NULL, NULL, project_id, CASE WHEN channel IN ('" + String.join("', '", PaymentChannelPolicy.RECEIPT_CHANNELS)
            + "') THEN channel ELSE 'aggregate_pay' END, paid_at, paid_at, 1, 0, amount_cent, id, amount_cent, 'parking_fee', id"
            + " FROM parking_vendor_payments WHERE platform_payment_id IS NULL"
            + " UNION ALL SELECT o.sales_entity_id, NULL, w.project_id, 'aggregate_pay', c.received_at, c.counted_at, c.sign, c.low_cent, c.high_cent,"
            + " c.receipt_id, c.receipt_cent, 'dealer_order', o.order_no"
            + " FROM (SELECT order_id, received_at, received_at counted_at, 1 sign, 0::bigint low_cent, amount_cent high_cent, id receipt_id,"
            + " amount_cent receipt_cent FROM dealer_order_payments WHERE method = 'platform_online' AND status = 'verified'"
            + " UNION ALL SELECT p.order_id, p.received_at, r.succeeded_at, -1, done.cent, done.cent + r.refund_amount_cent, p.id, p.amount_cent"
            + " FROM dealer_order_refunds d"
            + " JOIN finance_refunds r ON r.id = d.finance_refund_id AND r.status = 'success'"
            + " JOIN dealer_order_payments p ON p.id = d.payment_id AND p.method = 'platform_online'"
            + " CROSS JOIN LATERAL (SELECT COALESCE(SUM(e.refund_amount_cent), 0)::bigint cent FROM dealer_order_refunds b"
            + " JOIN finance_refunds e ON e.id = b.finance_refund_id AND e.status = 'success'"
            + " WHERE b.payment_id = d.payment_id AND (e.succeeded_at, e.id) < (r.succeeded_at, r.id)) done) c"
            + " JOIN dealer_orders o ON o.id = c.order_id JOIN warehouses w ON w.id = o.central_warehouse_id";
    private static final String ROUTE_FEES = "SELECT x.entity_id, x.stream, x.project_id, x.sign, x.low_cent, x.high_cent, f.fee_bps FROM (" + RECEIPTS
            + ") x JOIN LATERAL (" + ConfigVersionAt.routeFeeAt("x.project_id", "x.channel", "x.paid_at") + ") f ON TRUE"
            + " WHERE x.counted_at >= ? AND x.counted_at < ?";

    /** 第 1111 条（BSM:1761「跨月退款和调整在当期生成冲正」）：应收应付台账的收付款，退成的在退成那一刻记负数。 */
    private static final String AR_AP_MONEY = "(SELECT ar_ap_item_id, amount_cent, payment_time AS counted_at FROM ar_ap_payments"
            + " UNION ALL SELECT p.ar_ap_item_id, -r.refund_amount_cent, r.succeeded_at FROM finance_refunds r JOIN ar_ap_payments p ON p.id = r.target_id"
            + " WHERE r.source_type = 'ar_ap_payment' AND r.status = 'success')";
    /** 1202-R2：应收应付 i 归属时刻的收款公司 own，参数是收入流。 */
    private static final String OWN = ArApRouteFeeSources.ROOT + " JOIN LATERAL ("
            + RevenueStreamAttributionRepository.attributionAt("i.project_id", "'%s'", "root.owned_at") + ") own ON own.management_entity_id = ?";
    /** 第 1118 条（BSM:863「放弃的储值卡余额归发卡主体（通用卡归长沙项目公司……）」）：客人注销时放弃余额的通用卡及放弃的本金。退卡等也会关卡并留着批次余额，只认放弃流水。 */
    private static final String WAIVED_CARDS = "(SELECT a.id, a.project_id, -t.principal_cent AS principal_cent FROM customer_stored_value_accounts a"
            + " JOIN customer_stored_value_transactions t ON t.idempotency_key = 'svwaive_' || a.id"
            + " WHERE a.merchant_id IS NULL AND t.created_at >= ? AND t.created_at < ?)";

    private final JdbcTemplate jdbc;
    private final BarRevenueSourceService barSources;
    private final BusinessDayResolver businessDays;
    private final RevenueStreamAttributionRepository attribution;
    private final JdbcSettlementTransactionRepository transactions;
    private final SingleBarServiceFeeService singleBarFees;
    private final TicketDistributionSettlementService ticketSettlement;
    private final DividendRepository dividends;
    private final InternalPriceRetroAmounts internalPriceRetro;

    public EntityIncomeService(JdbcTemplate jdbc, BarRevenueSourceService barSources, BusinessDayResolver businessDays,
            RevenueStreamAttributionRepository attribution, JdbcSettlementTransactionRepository transactions,
            SingleBarServiceFeeService singleBarFees, TicketDistributionSettlementService ticketSettlement, DividendRepository dividends,
            InternalPriceRetroAmounts internalPriceRetro) {
        this.jdbc = jdbc;
        this.barSources = barSources;
        this.businessDays = businessDays;
        this.attribution = attribution;
        this.transactions = transactions;
        this.singleBarFees = singleBarFees;
        this.ticketSettlement = ticketSettlement;
        this.dividends = dividends;
        this.internalPriceRetro = internalPriceRetro;
    }

    /** 该主体该月的各项收入（金额为 0 的不列）。 */
    public List<IncomeItem> income(String entityId, YearMonth month) {
        if (!Boolean.TRUE.equals(jdbc.queryForObject("SELECT EXISTS (SELECT 1 FROM settlement_bills b WHERE b.period_start = ? AND " + CONFIRMED + ")",
                Boolean.class, month.atDay(1)))) {
            throw ApiException.conflict("TICKET_SETTLEMENT_PENDING", "票务月度分账（" + month + "）尚未确认，不能计算系统计算金额");
        }
        List<Map<String, Object>> bars = bars(entityId);
        List<IncomeItem> items = new ArrayList<>();
        if (bars.isEmpty()) {
            platform(entityId, month, items);
        } else {
            for (Map<String, Object> bar : bars) {
                String merchantId = (String) bar.get("id");
                String name = (String) bar.get("merchant_name");
                if ("amusement".equals(bar.get("merchant_type"))) {
                    // 401-R1：同持股分红正式单 revenue_amusement（DividendService.computeStatement）取数，营业日落在本月。
                    items.add(new IncomeItem("game", dividends.sumAmusementDomainSettledCent(merchantId, month.atDay(1), month.atEndOfMonth()),
                            name + "：游乐域内结算收入（游乐公司按内部结算价结算，本月核销为正、本月撤销为负）"));
                    internalPriceRetro(items, "game", merchantId, name, "amusement_entry", "游乐入场", month);
                } else {
                    bar(merchantId, name, month, items, false);
                }
            }
        }
        items.add(new IncomeItem("dealer_goods", dealerGoodsCent(entityId, month), "经销货款（含经销订单运费）当月到账减退款"));
        return items.stream().filter(item -> item.amountCent() != 0).toList();
    }

    /**
     * 第 1110 条（BSM:1246「经销货款属于销售主体的批发收入……计入销售主体自身收入和分红净利润基数」）：本主体作销售主体的经销订单，财务核实的到账按到账时刻、
     * 退成的退款按退成时刻归月，月窗同 {@link #routeFeeCent}。多付的钱到账时已整笔计，以后抵别的订单没有新的到账。
     */
    private long dealerGoodsCent(String entityId, YearMonth month) {
        String dayProject = businessDays.soleProject();
        return jdbc.queryForObject("SELECT COALESCE(SUM(c.amount_cent), 0) FROM (SELECT order_id, amount_cent, received_at AS counted_at"
                        + " FROM dealer_order_payments WHERE status = 'verified'"
                        + " UNION ALL SELECT p.order_id, -r.refund_amount_cent, r.succeeded_at FROM dealer_order_refunds d"
                        + " JOIN finance_refunds r ON r.id = d.finance_refund_id AND r.status = 'success'"
                        + " JOIN dealer_order_payments p ON p.id = d.payment_id) c JOIN dealer_orders o ON o.id = c.order_id"
                        + " WHERE o.sales_entity_id = ? AND c.counted_at >= ? AND c.counted_at < ?", Long.class, entityId,
                Timestamp.from(businessDays.start(dayProject, null, month.atDay(1))), Timestamp.from(businessDays.end(dayProject, null, month.atEndOfMonth())));
    }

    /** 分红用：该店经营主体自己收的经销货款，与它自己直接收款的通路费（含经销线上收款与追溯差额 retroCent，retroMonths 是差额所属原月）。 */
    public record DealerForMerchant(long goodsCent, long routeFeeCent, long retroCent, Set<String> retroMonths) {
    }

    /** 第 1110 条（BSM:1246、749）：该店经营主体这几个月的合计，逐月用公司利润页同一组取数，两边同数；通路费含第 1113 条的追溯差额。 */
    public DealerForMerchant dealerForMerchant(String merchantId, List<String> months) {
        long goods = 0L;
        long fee = 0L;
        long retroCent = 0L;
        Set<String> retroMonths = new TreeSet<>();
        for (String entity : jdbc.queryForList("SELECT x.id FROM (SELECT " + OWNER + " AS id FROM merchants m WHERE m.id = ?) x WHERE x.id IS NOT NULL",
                String.class, merchantId)) {
            for (String month : months) {
                goods = Math.addExact(goods, dealerGoodsCent(entity, YearMonth.parse(month)));
                RouteFeeRetro retro = routeFeeRetro(entity, YearMonth.parse(month));
                fee = Math.addExact(fee, Math.addExact(routeFeeCent(entity, YearMonth.parse(month)), retro.cent()));
                retroCent = Math.addExact(retroCent, retro.cent());
                retroMonths.addAll(retro.months());
            }
        }
        return new DealerForMerchant(goods, fee, retroCent, retroMonths);
    }

    /**
     * 主体名下酒吧商户或名下有游乐项目或有过游乐域内结算行的游乐商户（id、merchant_name、merchant_type）：经营主体为生效绑定的运营主体，否则商户档案上的经营主体（同 210-R1）；
     * 233-R6 同口径分流。401-R1：游乐商户只收名下有游乐项目的（项目所属商户为空即游乐公司自营，游乐公司为自营项目权益另建的游乐商户档案不算）；
     * 第十八批 DA 段第 435 条（第十八批裁决 99②「之前的不动」）起，有过游乐域内结算行（本商户为实际提供方）的也收：项目改正所属商户后，
     * 原商户改前的游乐域内结算收入仍留在其经营主体的收入、利润与税费系统计算金额里。第十八批 DQ 段第 716 条 716-R1：自营的不收（视同公司自有，
     * 见 {@link #selfOperatedMerchants}）。
     */
    List<Map<String, Object>> bars(String entityId) {
        return jdbc.queryForList("SELECT m.id, m.merchant_name, m.merchant_type FROM merchants m WHERE (m.merchant_type = 'bar'"
                + " OR (m.merchant_type = 'amusement' AND (EXISTS (SELECT 1 FROM amusement_projects p WHERE p.merchant_id = m.id)"
                + " OR EXISTS (SELECT 1 FROM amusement_domain_settlement_lines l WHERE l.provider_merchant_id = m.id))))"
                + " AND " + notSelfOperated("m") + " AND " + OWNER + " = ? ORDER BY m.id", entityId);
    }

    /** 第十八批 DQ 段第 716 条 716-R1、716-R2：经营主体为本主体的自营酒吧与游乐商户（id、merchant_name、merchant_type）。 */
    List<Map<String, Object>> selfOperatedMerchants(String entityId) {
        return jdbc.queryForList("SELECT m.id, m.merchant_name, m.merchant_type FROM merchants m WHERE m.id IN (" + SELF_OPERATED_IDS + ") ORDER BY m.id",
                entityId);
    }

    /** 自营店在月窗内收到的通票送酒结算款、按内部结算价的专属直付（有域间份额）与无价专属直付，口径同月结 aggregateInternalPriceByProvider。 */
    record SelfPaid(long giftDrink, long paidDirect, long freeDirect) {
    }

    /**
     * 第十八批 DQ 段第 716 条 716-R1、716-R2（JDQ2-02「自己付给自己的两边都不计」）：本店 [first, last] 营业日窗（同该月月结，按唯一启用综合体切）内收到的
     * 送酒结算款与专属直付。联结同 JdbcSettlementBillRepository.aggregateInternalPriceByProvider（送酒应付按原核销、对冲应收按冲正联结算事实）；不剔
     * 跨月撤销；追溯行 source_id 是申请编号联不上，另由 InternalPriceRetroAmounts 取。「其他」类店的有价直付只取核销那一刻由本店经营主体主管的
     * （第 720 条；JDT-08，同月结份额行按主管公司分行）。
     */
    SelfPaid selfPaid(String merchantId, LocalDate first, LocalDate last) {
        String dayProject = businessDays.soleProject();
        Timestamp from = Timestamp.from(businessDays.start(dayProject, null, first));
        Timestamp to = Timestamp.from(businessDays.end(dayProject, null, last));
        String window = " AND COALESCE(st.business_at, st.created_at) >= ? AND COALESCE(st.business_at, st.created_at) < ?";
        return jdbc.queryForObject("SELECT COALESCE(SUM(gift), 0), COALESCE(SUM(paid), 0), COALESCE(SUM(free), 0) FROM ("
                        + "SELECT CASE WHEN a.direction = 'payable' THEN a.amount_cent ELSE -a.amount_cent END AS gift, 0 AS paid, 0 AS free"
                        + " FROM ar_ap_items a JOIN settlement_transactions st ON st.verification_id = a.source_id"
                        + " AND st.transaction_type = CASE a.direction WHEN 'payable' THEN 'verification_settled' ELSE 'verification_reversed' END"
                        + " WHERE a.source_type = 'pass_drink_settlement' AND a.counterparty_id = ?" + window
                        + " UNION ALL SELECT 0, CASE WHEN st.domain_share_cent IS NOT NULL AND (m.merchant_type <> 'other'"
                        + " OR COALESCE(st.beneficiary_entity_id, m.supervising_company_id) = " + OWNER + ") THEN st.verified_amount_cent ELSE 0 END,"
                        + " CASE WHEN st.domain_share_cent IS NULL THEN st.verified_amount_cent ELSE 0 END FROM settlement_transactions st"
                        + " JOIN merchants m ON m.id = st.exclusive_merchant_id"
                        + " WHERE st.transaction_type IN ('verification_settled', 'verification_reversed') AND st.verification_id IS NOT NULL"
                        + " AND st.exclusive_merchant_id = ? AND NOT " + JdbcSettlementBillRepository.SINGLE_BAR_ROW.formatted("st") + window + ") p",
                (rs, i) -> new SelfPaid(rs.getLong(1), rs.getLong(2), rs.getLong(3)), merchantId, from, to, merchantId, from, to);
    }

    /**
     * 第十八批 DQ 段第 716 条 R1 意见 2（JDQ2-02、JDQ2-21；规矩 19）：{@link #selfPaid} 送酒款与无价专属直付里，冲正落在 [first, last] 营业日窗内、原核销
     * 落在 original 营业月、冲正不落原核销时刻（原月已过账，由本期单追收行按原月重算，SettlementReversedConsumer.reversalBusinessAt）的那部分，即本期赠送权益
     * 兑付追收行里付给本店的数（为负）。月窗同 selfPaid。
     */
    long selfRecovery(String merchantId, LocalDate first, LocalDate last, YearMonth original) {
        String dayProject = businessDays.soleProject();
        String cross = " JOIN settlement_transactions o ON o.verification_id = st.verification_id AND o.transaction_type = 'verification_settled'"
                + " WHERE st.transaction_type = 'verification_reversed'"
                + " AND COALESCE(st.business_at, st.created_at) >= ? AND COALESCE(st.business_at, st.created_at) < ?"
                + " AND COALESCE(o.business_at, o.created_at) >= ? AND COALESCE(o.business_at, o.created_at) < ?"
                + " AND COALESCE(st.business_at, st.created_at) <> COALESCE(o.business_at, o.created_at)";
        Timestamp from = Timestamp.from(businessDays.start(dayProject, null, first));
        Timestamp to = Timestamp.from(businessDays.end(dayProject, null, last));
        Timestamp originalFrom = Timestamp.from(businessDays.start(dayProject, null, original.atDay(1)));
        Timestamp originalTo = Timestamp.from(businessDays.end(dayProject, null, original.atEndOfMonth()));
        return jdbc.queryForObject("SELECT COALESCE(SUM(x), 0) FROM (SELECT -a.amount_cent AS x FROM ar_ap_items a"
                        + " JOIN settlement_transactions st ON st.verification_id = a.source_id" + cross
                        + " AND a.source_type = 'pass_drink_settlement' AND a.direction = 'receivable' AND a.counterparty_id = ?"
                        + " UNION ALL SELECT st.verified_amount_cent FROM settlement_transactions st" + cross
                        + " AND st.domain_share_cent IS NULL AND st.exclusive_merchant_id = ?"
                        + " AND NOT " + JdbcSettlementBillRepository.SINGLE_BAR_ROW.formatted("st")
                        + ") p", Long.class, from, to, originalFrom, originalTo, merchantId, from, to, originalFrom, originalTo, merchantId);
    }

    /** 撤销所在月：各已确认月度分账单所属项目的跨月撤销核销按原月重算之差（原月结算单 id → 差，键见 TicketDistributionSettlementService.uncoveredRecoveryDiffs）。 */
    Map<String, Map<String, Long>> recoveryDiffs(YearMonth month) {
        Map<String, Map<String, Long>> out = new LinkedHashMap<>();
        for (String project : jdbc.queryForList("SELECT DISTINCT b.project_id FROM settlement_bills b WHERE " + CONFIRMED + " AND b.period_start = ?",
                String.class, month.atDay(1))) {
            out.putAll(ticketSettlement.uncoveredRecoveryDiffs(project, month));
        }
        return out;
    }

    /**
     * 酒吧经营主体逐店：同持股分红正式单取数（DividendService.computeStatement、JdbcDividendRepository 非预览口径）。selfOperated：第十八批 DQ 段第 716 条
     * 716-R1 并入平台主体的自营店——只取店内收入与单一酒吧门票直付，自己付给自己的不计。
     */
    private void bar(String merchantId, String name, YearMonth month, List<IncomeItem> items, boolean selfOperated) {
        String bar = businessDays.barOfMerchant(merchantId);
        String project = bar == null ? businessDays.projectOfMerchant(merchantId) : null;
        Instant from = businessDays.start(project, bar, month.atDay(1));
        Instant to = businessDays.end(project, bar, month.atEndOfMonth());
        long goods = 0L;
        for (var row : barSources.completedCollections(merchantId, from, to)) {
            if (row.goodsRevenueCent() != null) goods = Math.addExact(goods, row.goodsRevenueCent());
            else if (!"payment_pending".equals(row.status())) throw barPending("酒吧收入来源尚待核实");
        }
        for (var row : barSources.completedGoodsRefunds(merchantId, from, to)) {
            if (row.amountCent() == null) throw barPending("实际退款分项尚待核实");
            goods = Math.subtractExact(goods, row.amountCent());
        }
        long withheld = 0L;
        for (var row : barSources.withheldServiceFees(merchantId, month.atDay(1), month.plusMonths(1).atDay(1))) {
            if (row.amountCent() == null) throw barPending("服务费尚未月结或来源已变化");
            withheld = Math.addExact(withheld, row.amountCent());
        }
        items.add(new IncomeItem("catering", goods, name + "：整单已确认商品收入减已退成商品分项"));
        items.add(new IncomeItem("nonstd_service", withheld, name + "：月结定格的服务费扣留"));
        // 第十八批 DQ 段第 620 条 620-R1（看-13；BSM:1062「按爽约发生当日所属的营业日归属账期」）：没收的订台定金，同持股分红正式单 revenue_bar 那一行。
        items.add(new IncomeItem("catering", dividends.sumForfeitedBarDepositCent(merchantId, from, to), name + "：没收的订台定金"));
        // 第 1104 条（BSM:1715、1139）：服务点单管理费，同持股分红正式单那一行。
        items.add(new IncomeItem("nonstd_service", dividends.sumCompletedServiceMgmtFeeCent(merchantId, from, to), name + "：服务点单管理费"));
        // 单一酒吧门票直付及其跨月撤销的追收明细（FS-021-R2 exclusive_recovery）同归门票收入，其余（含分池追收与续算）为可分配池分账。
        jdbc.query("SELECT CASE WHEN i.distribution_method IN ('exclusive_full', 'exclusive_recovery') THEN 'ticket' ELSE 'spv_service' END"
                        + " AS income_type,"
                        + " SUM(i.final_amount_cent) AS amount_cent FROM settlement_items i JOIN settlement_bills b ON b.id = i.bill_id"
                        + " WHERE i.merchant_id = ? AND " + CONFIRMED + " AND b.period_start >= ? AND b.period_end <= ?"
                        + (selfOperated ? " AND i.distribution_method IN ('exclusive_full', 'exclusive_recovery')" : "") + " GROUP BY 1 ORDER BY 1",
                rs -> {
                    String type = rs.getString("income_type");
                    items.add(new IncomeItem(type, rs.getLong("amount_cent"),
                            name + ("ticket".equals(type) ? "：已确认月度分账单单一酒吧门票直付额" : "：已确认月度分账单通票可分配池分账")));
                }, merchantId, month.atDay(1), month.atEndOfMonth());
        // 第十八批 DH 段第 395 条 E1-R11（追-61）：本月已确认分账单上本店的门票追溯行另列（单店直付计门票收入、池分账计通票分账），写费种与所属原月。
        retroItems(items, name + "：", "CASE rl.kind WHEN 'exclusive' THEN 'ticket' ELSE 'spv_service' END",
                "rl.merchant_id = ? AND rl.kind " + (selfOperated ? "= 'exclusive'" : "IN ('exclusive', 'pooled')"), month.atDay(1), merchantId);
        if (selfOperated) {
            // 716-R1（JDQ2-02）：可分配池分账、送酒结算款、通票指定本店套餐与送酒的内部结算价追溯是本主体付给自己的，不计；专属直付里按内部结算价付给本店的
            //   扣出（成本侧同额扣出，见 EntityProfitService.platformCost）。
            // ponytail: 默认自营店所在主体就是通票收款与付款主体；将来两者不同时改按付款方判。
            SelfPaid paid = selfPaid(merchantId, month.atDay(1), month.atEndOfMonth());
            items.add(new IncomeItem("ticket", -Math.addExact(paid.paidDirect(), paid.freeDirect()),
                    name + "：通票指定本店套餐按内部结算价的直付（自营视同公司自有，自己付给自己，不计）"));
            return;
        }
        internalPriceRetro(items, "ticket", merchantId, name, "exclusive_item", "通票指定本店套餐", month);
        // 第十八批 DQ 段第 530 条 530-R1（追-179「原单该进，登记另改；差额跟原单」）：通票送酒结算款按台账所属月（兑付为正、冲正为负）与送酒的内部结算价追溯，
        //   同持股分红正式单 revenue_ticket 那两行，计通票分账。
        items.add(new IncomeItem("spv_service", dividends.sumPassDrinkSettlementCent(merchantId, List.of(month.toString())),
                name + "：通票送酒结算款"));
        internalPriceRetro(items, "spv_service", merchantId, name, "gift_drink", "通票送酒", month);
    }

    /**
     * 第十八批 DH 段第 395 条 E1P-R7（追-61）：店家那一层的内部结算价追溯差额（含冲回）计执行（冲回）当月，单列一条写所属原月；第十八批 DQ 段第 530 条起
     * 送酒也进（追-179「原单该进，登记另改；差额跟原单」）。
     */
    private void internalPriceRetro(List<IncomeItem> items, String type, String merchantId, String name, String moneyKind, String what,
                                    YearMonth month) {
        var retro = internalPriceRetro.merchant(merchantId, moneyKind, month, month);
        items.add(IncomeItem.noted(type, retro.cent(), name + "：" + what + "内部结算价追溯调整（所属 " + retro.monthText() + "）"));
    }

    private static final Map<String, String> RETRO_KIND_LABELS = Map.of("exclusive", "单店门票结付", "pooled", "通票分账",
            "inter_entity", "组合通票域间份额", "income_rest", "业态份额", "income_service_fee", "门票综合服务费", "income_gift",
            "赠送权益预估成本", "unverified", "到期未核销票款归属", "self_collected", "到期未核销票款（自收）");

    /** 第十八批 DH 段第 395 条 E1-R11：已确认分账单上本月的追溯行按（收入类型、申请、类别）各成一行，文字写费种、类别与所属原月（追-28、追-61）。 */
    private void retroItems(List<IncomeItem> items, String prefix, String typeExpr, String filter, Object... args) {
        jdbc.query("SELECT " + typeExpr + " AS income_type, rl.kind, a.fee_label, SUM(mo.amount_cent) AS amount_cent,"
                        + " string_agg(DISTINCT to_char(mo.original_month, 'YYYY-MM'), ',' ORDER BY to_char(mo.original_month, 'YYYY-MM')) AS months"
                        + " FROM settlement_bill_retro_lines rl JOIN settlement_bill_retro_line_months mo ON mo.line_id = rl.id"
                        + " JOIN settlement_bills b ON b.id = rl.bill_id JOIN settlement_config_retro_applications a ON a.id = rl.application_id"
                        + " WHERE " + CONFIRMED + " AND b.period_start = ? AND " + filter
                        + " GROUP BY 1, 2, 3, rl.application_id ORDER BY 1, 2, 3, rl.application_id",
                rs -> {
                    String months = java.util.Arrays.stream(rs.getString("months").split(","))
                            .map(m -> com.complex.platform.settlement.RetroText.month(YearMonth.parse(m)))
                            .collect(java.util.stream.Collectors.joining("、"));
                    items.add(IncomeItem.noted(rs.getString("income_type"), rs.getLong("amount_cent"), prefix + "门票追溯调整（"
                            + rs.getString("fee_label") + "，" + RETRO_KIND_LABELS.get(rs.getString("kind")) + "，所属 " + months + "）"));
                }, args);
    }

    private void platform(String entityId, YearMonth month, List<IncomeItem> items) {
        LocalDate first = month.atDay(1);
        LocalDate last = month.atEndOfMonth();
        // a）已确认月度分账单：份额归属主体计 毛额−门票综合服务费−赠送权益预估成本（V370、V372 两列归娱乐平台公司），两列另按单头收款主体快照计入；
        //   同行并入原月已过账后撤销、在本月追收的域间份额 recovery_net_cent（与成本侧 recovery_internal_settled_cent 同行同单，决策台账 FS-021）。
        jdbc.query("SELECT income_type, src, SUM(amount) AS amount_cent FROM ("
                        + "SELECT " + FORMAT_TYPE.formatted("s.business_format") + " AS income_type, 'share' AS src,"
                        + " s.gross_revenue_cent - s.comp_service_fee_cent - s.gift_cost_cent + s.recovery_net_cent AS amount"
                        + " FROM settlement_bill_format_shares s JOIN settlement_bills b ON b.id = s.bill_id"
                        + " WHERE " + CONFIRMED + " AND b.period_start = ? AND s.beneficiary_kind = 'entity' AND s.beneficiary_entity_id = ?"
                        + " UNION ALL SELECT 'ticket', 'fee', b.comp_service_fee_exclusive_cent"
                        + " + COALESCE((SELECT SUM(s.comp_service_fee_cent) FROM settlement_bill_format_shares s WHERE s.bill_id = b.id), 0)"
                        + " FROM settlement_bills b WHERE " + CONFIRMED + " AND b.period_start = ? AND b.fee_beneficiary_entity_id = ?"
                        + " UNION ALL SELECT 'ticket', 'gift', COALESCE((SELECT SUM(s.gift_cost_cent) FROM settlement_bill_format_shares s"
                        + " WHERE s.bill_id = b.id), 0) FROM settlement_bills b WHERE " + CONFIRMED + " AND b.period_start = ?"
                        + " AND b.gift_beneficiary_entity_id = ?) x GROUP BY income_type, src ORDER BY src, income_type",
                rs -> {
                    String src = rs.getString("src");
                    items.add(new IncomeItem(rs.getString("income_type"), rs.getLong("amount_cent"), "share".equals(src)
                            ? "已确认月度分账单组合通票业态份额（扣出门票综合服务费与赠送权益预估成本，并入域间份额追收）"
                            : "fee".equals(src) ? "已确认月度分账单门票综合服务费" : "已确认月度分账单赠送权益预估成本"));
                }, first, entityId, first, entityId, first, entityId);
        // a2）跨月撤销核销（决策台账 FS-021「单独列追收、按原月重算」；BSM:1760「已封账历史账单不回改，跨月退款和调整在当期生成冲正」）：与 a) 原月计入同一
        //   口径冲减。份额行追收 recovery_net_cent 只记域间份额（已并入 a），其余（酒吧份额、游乐传媒自收票、已扣的销售渠道费与通路费）连同门票综合服务费、
        //   赠送权益预估成本，按月结引擎同一原月两次重算之差在撤销所在月冲减，计原月结算单该业态份额行的归属主体与单头两个收款主体快照。
        recoveryDiffs(month).forEach((bill, diffs) -> jdbc.query(
                // 第十八批 DT 段 504-R1：「其他」按主管公司分行，键带主管公司，与月结引擎原月重算之差同键。
                "SELECT s.business_format || CASE WHEN s.business_format = 'other' THEN '|' || COALESCE(s.beneficiary_entity_id, '') ELSE '' END AS k,"
                        + " s.beneficiary_entity_id AS owner, " + FORMAT_TYPE.formatted("s.business_format") + " AS income_type,"
                        + " b.period_start FROM settlement_bill_format_shares s JOIN settlement_bills b ON b.id = s.bill_id"
                        + " WHERE s.bill_id = ? AND s.beneficiary_kind = 'entity'"
                        + " UNION ALL SELECT 'fee', b.fee_beneficiary_entity_id, 'ticket', b.period_start FROM settlement_bills b WHERE b.id = ?"
                        + " UNION ALL SELECT 'gift', b.gift_beneficiary_entity_id, 'ticket', b.period_start FROM settlement_bills b WHERE b.id = ?",
                rs -> {
                    Long amount = diffs.get(rs.getString("k"));
                    if (amount != null && entityId.equals(rs.getString("owner"))) {
                        // 第十八批 DQ 段第 711 条（JDQ2-24）：说明写所属原月（原月结算单所属月）。
                        items.add(IncomeItem.noted(rs.getString("income_type"), amount, "跨月撤销核销按原月重算之差在当期冲减（所属 "
                                + com.complex.platform.settlement.RetroText.month(YearMonth.from(rs.getDate("period_start").toLocalDate())) + "）"));
                    }
                }, bill, bill, bill));
        // a3）第十八批 DH 段第 395 条 E1-R11（追-61）：本月已确认分账单上的追溯行，域间份额、业态份额余数、门票综合服务费、赠送权益预估成本、到期未核销
        //   （含自收）按行的受益主体归到本主体，按业态类型各成一行；不进 a）原行。
        retroItems(items, "", FORMAT_TYPE.formatted("rl.business_format"), "rl.entity_id = ? AND rl.kind IN ('inter_entity', 'income_rest',"
                + " 'income_service_fee', 'income_gift', 'unverified', 'self_collected')", first, entityId);
        // 同该月月结的月窗：按唯一启用综合体切营业日（TicketDistributionSettlementService.monthWindow 平台单口径）。
        String dayProject = businessDays.soleProject();
        Timestamp from = Timestamp.from(businessDays.start(dayProject, null, first));
        Timestamp to = Timestamp.from(businessDays.end(dayProject, null, last));
        // b）到期未核销票款：到期作业落行时受益主体已定（BSM:1713），扣到期作业已扣的通路费与销售渠道费（同 aggregateUnverifiedNetByFormat）。
        jdbc.query("SELECT " + FORMAT_TYPE.formatted("COALESCE(m.merchant_type, 'bar')") + " AS income_type,"
                        + " SUM(st.unverified_amount_cent - st.route_fee_cent - st.channel_fee_cent - CASE WHEN st.channel_fee_residual_entity_id"
                        + " = st.beneficiary_entity_id THEN st.channel_fee_residual_cent ELSE 0 END) AS amount_cent"
                        + " FROM settlement_transactions st LEFT JOIN merchants m ON m.id = st.merchant_id"
                        + " WHERE st.transaction_type = 'unverified_expired' AND st.beneficiary_entity_id = ?"
                        + " AND COALESCE(st.business_at, st.created_at) >= ? AND COALESCE(st.business_at, st.created_at) < ? GROUP BY 1 ORDER BY 1",
                rs -> {
                    items.add(new IncomeItem(rs.getString("income_type"), rs.getLong("amount_cent"), "到期未核销票款（扣通路费与销售渠道费）"));
                }, entityId, from, to);
        // c）单一酒吧门票综合服务费：按售出月单独计收（FS-013），按该项目 ticket_service_fee 在计费月月末的收入归属定主体。
        long singleBar = 0L;
        for (var total : singleBarFees.monthTotals(first)) {
            if (entityId.equals(attribution.resolveManagementEntity(total.projectId(), "ticket_service_fee", RevenueStreamAttributionRepository.monthEnd(first)))) {
                singleBar = Math.addExact(singleBar, total.amountCent());
            }
        }
        items.add(new IncomeItem("ticket", singleBar, "单一酒吧门票综合服务费"));
        // 第十八批 DH 段第 395 条 SVC-R7 四（追-61）：追溯差额计执行当月、退票里的追溯部分计退票当月，逐条单列写所属月；第十八批 DU 段第 517 条（JDU-05）：
        //   跨月退票的原锁定费部分计退票当月，写「单一酒吧门票综合服务费退票调整（所属…）」；第 513 条（JDU-19）：渠道晚到的单落进已过账月份的部分计收到那个月，
        //   写「单一酒吧门票综合服务费渠道晚到补收（所属…）」。
        for (var retro : singleBarFees.monthRetros(first)) {
            if (entityId.equals(attribution.resolveManagementEntity(retro.projectId(), "ticket_service_fee",
                    RevenueStreamAttributionRepository.monthEnd(retro.billingMonth())))) {
                items.add(IncomeItem.noted("ticket", retro.amountCent(), "单一酒吧门票综合服务费"
                        + ("refund".equals(retro.kind()) ? "退票调整" : "late".equals(retro.kind()) ? "渠道晚到补收"
                        : "reversal".equals(retro.kind()) ? "追溯冲回" : "追溯调整") + "（所属 "
                        + com.complex.platform.settlement.RetroText.month(java.time.YearMonth.from(retro.billingMonth())) + "）"));
            }
        }
        // d）传媒演出结算：收方一律传媒公司，按应收应付台账出账营业日（应付到期日）取月；原应付留在原月，跨月调整的冲正行与新应付都落调整当日，当期计新额−原额
        //   （BSM:1760「跨月退款和调整在当期生成冲正」；BSM:1145「关联原记录并按既有历史调整规则办理，不覆盖原结果」）。
        items.add(new IncomeItem("show", jdbc.queryForObject("SELECT COALESCE(SUM(amount_cent), 0) FROM ar_ap_items WHERE direction = 'payable'"
                + " AND source_type = 'media_performance_settlement' AND counterparty_id = ? AND due_date BETWEEN ? AND ?",
                Long.class, entityId, first, last), "传媒演出结算"));
        // e）场地租金：合同租金与营业额抽成租金的当月收款减当月退成的退款、营业额抽成冲正的当月付款，按该项目 venue_rent 在归属时刻的收入归属定主体（未配置的不计）。
        items.add(new IncomeItem("rent", jdbc.queryForObject("SELECT COALESCE(SUM(CASE WHEN i.direction = 'receivable' THEN p.amount_cent ELSE -p.amount_cent END), 0)"
                + " FROM " + AR_AP_MONEY + " p JOIN ar_ap_items i ON i.id = p.ar_ap_item_id" + OWN.formatted("venue_rent")
                + " WHERE ((i.direction = 'receivable' AND i.source_type IN ('contract_rent', 'turnover_rent'))"
                + " OR (i.direction = 'payable' AND i.source_type = 'turnover_rent_reversal'))"
                + " AND p.counted_at >= ? AND p.counted_at < ?", Long.class, entityId, from, to), "场地租金当月收款减退款"));
        // f）停车费：缴费时已定格收款主体；停车系统自收、车位月租的当月收款减退款与酒吧承担的停车赠券成本按该项目唯一城市项目公司计（BSM:1723）。
        Predicate<String> projectCompany = project -> transactions.findProjectCompanies(project).equals(List.of(entityId));
        long parking = jdbc.queryForObject("SELECT COALESCE(SUM(amount_cent), 0) FROM parking_payments WHERE status = 'paid'"
                + " AND receiver_entity_id = ? AND paid_at >= ? AND paid_at < ?", Long.class, entityId, from, to);
        //   第 1109 条（BSM:1446「停车费收入归城市项目公司」）：停车系统自己收的，条件同 ROUTE_FEES 那一支；它回报的平台已收那笔已在停车缴费里。
        parking = Math.addExact(parking, owned(projectCompany, "SELECT project_id, SUM(amount_cent) AS amount_cent FROM parking_vendor_payments"
                + " WHERE platform_payment_id IS NULL AND paid_at >= ? AND paid_at < ? GROUP BY project_id", from, to));
        parking = Math.addExact(parking, owned(projectCompany, "SELECT i.project_id, SUM(p.amount_cent) AS amount_cent FROM " + AR_AP_MONEY + " p"
                + " JOIN ar_ap_items i ON i.id = p.ar_ap_item_id WHERE i.direction = 'receivable' AND i.source_type = 'contract_parking_monthly'"
                + " AND p.counted_at >= ? AND p.counted_at < ? GROUP BY i.project_id", from, to));
        parking = Math.addExact(parking, owned(projectCompany, "SELECT project_id, SUM(amount_cent) AS amount_cent FROM ar_ap_items"
                + " WHERE direction = 'receivable' AND source_type = 'parking_credit_cost' AND accounting_period = ? GROUP BY project_id", month.toString()));
        //   1201-R3（BSM:1761「跨月退款和调整在当期生成冲正」）：停车抵免成本收来后又退成的，在退成那个月冲减。
        parking = Math.addExact(parking, owned(projectCompany, "SELECT i.project_id, -SUM(r.refund_amount_cent) AS amount_cent FROM finance_refunds r"
                + " JOIN ar_ap_payments p ON p.id = r.target_id JOIN ar_ap_items i ON i.id = p.ar_ap_item_id WHERE r.source_type = 'ar_ap_payment'"
                + " AND r.status = 'success' AND i.source_type = 'parking_credit_cost' AND r.succeeded_at >= ? AND r.succeeded_at < ? GROUP BY i.project_id",
                from, to));
        //   第 886 条（规矩 100「城市项目公司的停车收入按退款冲减」；BSM:1063、1761）：加买停车抵免券的实收，减当月退成的——同一退款来源还装着没用于本次停车的缴费，
        //   那笔本来就没计收入，只减对得上购买单的；加结算中心付来的停车兑换券。
        parking = Math.addExact(parking, jdbc.queryForObject("""
                SELECT (SELECT COALESCE(SUM(amount_cent), 0) FROM parking_voucher_orders
                         WHERE status = 'paid' AND receiver_entity_id = ? AND paid_at >= ? AND paid_at < ?)
                     - (SELECT COALESCE(SUM(r.refund_amount_cent), 0) FROM finance_refunds r JOIN parking_voucher_orders o ON o.id = r.target_id
                         WHERE r.source_type = 'parking_refund' AND r.status = 'success' AND o.receiver_entity_id = ?
                           AND r.succeeded_at >= ? AND r.succeeded_at < ?)
                     + (SELECT COALESCE(SUM(a.amount_cent), 0) FROM ar_ap_items a JOIN parking_vouchers v ON v.voucher_instance_id = a.source_id
                         WHERE a.source_type = 'partner_voucher' AND a.direction = 'payable' AND a.counterparty_id = ? AND a.accounting_period = ?)""",
                Long.class, entityId, from, to, entityId, from, to, entityId, month.toString()));
        items.add(new IncomeItem("parking", parking, "停车费（停车缴费、停车系统自收、停车抵免券购买减退款、车位月租收款减退款、停车抵免券内部结算）"));
        // 1199-R1（ENUM:199）：按单价出的与合同写死的物业费；能源费是代收代缴，不算收入。
        items.add(new IncomeItem("property_fee", owned(projectCompany, "SELECT i.project_id, SUM(p.amount_cent) AS amount_cent FROM " + AR_AP_MONEY + " p"
                + " JOIN ar_ap_items i ON i.id = p.ar_ap_item_id WHERE i.direction = 'receivable' AND i.source_type IN ('property_fee', 'contract_property_fee')"
                + " AND p.counted_at >= ? AND p.counted_at < ? GROUP BY i.project_id", from, to), "物业费当月收款减退款"));
        // 第 1118 条：放弃的通用卡本金（赠送金不是收来的钱，不计），计放弃那个月。
        items.add(new IncomeItem("card_waiver", owned(projectCompany, "SELECT w.project_id, SUM(w.principal_cent) AS amount_cent FROM " + WAIVED_CARDS
                + " w GROUP BY w.project_id", from, to), "放弃的储值卡余额（通用卡本金）"));
        // g）供货货款：只取门店要货（transfer_type='supply'）应付的当月付款；借调买断同来源、出让方是商户，不计。货款调整的重述行不写来源记录，沿 origin_item_id
        //   红冲链回到签收时那笔根行判来源（BSM:1212「货款调整……不重复收款」）。按该项目 supply_goods 在归属时刻（签收）的收入归属定主体。
        items.add(new IncomeItem("goods", jdbc.queryForObject("SELECT COALESCE(SUM(p.amount_cent), 0) FROM ar_ap_payments p JOIN ar_ap_items i"
                + " ON i.id = p.ar_ap_item_id" + OWN.formatted("supply_goods")
                + " WHERE i.direction = 'payable' AND i.source_type = 'inventory_transfer' AND p.payment_time >= ? AND p.payment_time < ?"
                + " AND EXISTS (SELECT 1 FROM ar_ap_item_sources src JOIN inventory_transfer_orders o ON o.id = src.source_id"
                + " WHERE src.ar_ap_item_id = root.id AND src.source_type = 'inventory_transfer' AND o.transfer_type = 'supply')",
                Long.class, entityId, from, to), "门店要货货款当月付款"));
        // h）第十八批 DQ 段第 716 条 716-R1（BSM:1463 / PGM:580「在商户档案上标注为自营的商户视同公司自有」；JDQ2-01、JDQ2-26）：本主体名下自营酒吧的店内
        //   收入并入（同持股分红逐店取数，自己付给自己的不计），各项写「含自营店：店名」。自营游乐商户不另取：游乐收入已全额在 a），不做游乐域内结算（552-R1）。
        for (Map<String, Object> store : selfOperatedMerchants(entityId)) {
            if (!"bar".equals(store.get("merchant_type"))) {
                continue;
            }
            String name = (String) store.get("merchant_name");
            List<IncomeItem> own = new ArrayList<>();
            bar((String) store.get("id"), name, month, own, true);
            own.forEach(item -> items.add(new IncomeItem(item.incomeType(), item.amountCent(), item.source(), item.note(), name)));
        }
    }

    /**
     * 第十八批 FY 段 511-R3（BSM:749「通路费由收款的一方承担，计入其成本」）：某主体某月自己收的全部第三方支付的通路费，月窗同 platform。逐笔按收款时生效的费率
     * 算到分，原路退款在退成那月冲回；名下酒吧收的在它的费用台账里，不在这里。
     */
    long routeFeeCent(String entityId, YearMonth month) {
        String dayProject = businessDays.soleProject();
        Timestamp from = Timestamp.from(businessDays.start(dayProject, null, month.atDay(1)));
        Timestamp to = Timestamp.from(businessDays.end(dayProject, null, month.atEndOfMonth()));
        Map<String, Optional<String>> receivers = new HashMap<>();
        // 第 1118 条（ENUM:86「均按其固化的费率计扣」）：放弃的本金没有消费过，它充值时的手续费在放弃那个月由收下余额的公司担，按各批剩余本金与固化费率算。
        long fee = owned(project -> transactions.findProjectCompanies(project).equals(List.of(entityId)),
                "SELECT w.project_id, SUM(ROUND(b.remaining_principal_cent::numeric * b.fee_bps / 10000)) AS amount_cent FROM " + WAIVED_CARDS
                        + " w JOIN stored_value_topup_batches b ON b.account_id = w.id GROUP BY w.project_id", from, to);
        for (Map<String, Object> row : jdbc.queryForList(ROUTE_FEES, from, to)) {
            if (entityId.equals(receiver((String) row.get("entity_id"), (String) row.get("project_id"), (String) row.get("stream"), receivers))) {
                long bps = ((Number) row.get("fee_bps")).longValue();
                long cent = MoneyRounding.bpsOf(((Number) row.get("high_cent")).longValue(), bps)
                        - MoneyRounding.bpsOf(((Number) row.get("low_cent")).longValue(), bps);
                fee = Math.addExact(fee, ((Number) row.get("sign")).intValue() * cent);
            }
        }
        return fee;
    }

    /**
     * 1200-R1（ENUM:86「充值赠送金额与赠送权益的成本一律由长沙项目公司承担」）：某月通用卡消费扣掉的赠送金，退回原卡的在退回那个月冲减，月窗同
     * {@link #routeFeeCent}。撤销充值、关卡作废的赠送金没花出去，不算。
     */
    long cardBonusCent(String entityId, YearMonth month) {
        String dayProject = businessDays.soleProject();
        return owned(project -> transactions.findProjectCompanies(project).equals(List.of(entityId)),
                "SELECT a.project_id, -SUM(t.bonus_cent) AS amount_cent FROM customer_stored_value_transactions t"
                        + " JOIN customer_stored_value_accounts a ON a.id = t.account_id WHERE a.merchant_id IS NULL"
                        + " AND t.txn_type IN ('consume', 'consume_reversal') AND t.created_at >= ? AND t.created_at < ? GROUP BY a.project_id",
                Timestamp.from(businessDays.start(dayProject, null, month.atDay(1))), Timestamp.from(businessDays.end(dayProject, null, month.atEndOfMonth())));
    }

    /** 这笔收款归哪家公司：有收款公司即那家（按收入流的已在取数时按归属时刻取到）；有收入流却没公司的没配归属，为空；两个都没有归该项目唯一的城市项目公司。 */
    private String receiver(String entityId, String project, String stream, Map<String, Optional<String>> cache) {
        return entityId != null || stream != null ? entityId : cache.computeIfAbsent(project, k -> {
            List<String> companies = transactions.findProjectCompanies(project);
            return companies.size() == 1 ? Optional.of(companies.getFirst()) : Optional.empty();
        }).orElse(null);
    }

    /** 1113-R1：公司自己收的、该通路 [lo, hi) 的收款；不在这些综合体的、收款公司解析不到的不列。 */
    public List<ArApRouteFeeSources.FeeReceipt> receipts(String channel, Set<String> projects, Instant lo, Instant hi) {
        Map<String, Optional<String>> receivers = new HashMap<>();
        List<ArApRouteFeeSources.FeeReceipt> out = new ArrayList<>();
        new NamedParameterJdbcTemplate(jdbc).query(ArApRouteFeeSources.receipts(RECEIPTS, "r.project_id"), new MapSqlParameterSource("channel", channel)
                .addValue("lo", Timestamp.from(lo)).addValue("hi", Timestamp.from(hi)), rs -> {
            String project = rs.getString("project_id");
            String receiver = project == null || !projects.contains(project) ? null
                    : receiver(rs.getString("entity_id"), project, rs.getString("stream"), receivers);
            if (receiver != null) {
                out.add(ArApRouteFeeSources.receipt(rs, null, receiver, project, rs.getLong("refunded_cent")));
            }
        });
        return out;
    }

    /** 门票以外收款的手续费追溯差额合计与所属原月（年-月，升序）。 */
    record RouteFeeRetro(long cent, Set<String> months) {
    }

    /**
     * 1113-R4、1113-R5（BSM:749、1761；规矩 5）：该主体自己收的款在本月执行的手续费追溯差额，加上本月退成的退款按比例冲回的差额。月窗与收款公司的判法同
     * {@link #routeFeeCent}：换收入归属后，旧账期的手续费与差额都留在原公司（1202-R2）。
     */
    RouteFeeRetro routeFeeRetro(String entityId, YearMonth month) {
        String dayProject = businessDays.soleProject();
        Map<String, Optional<String>> receivers = new HashMap<>();
        Set<String> months = new TreeSet<>();
        long[] total = {0L};
        new NamedParameterJdbcTemplate(jdbc).query(ArApRouteFeeSources.retro(RECEIPTS), new MapSqlParameterSource()
                .addValue("from", Timestamp.from(businessDays.start(dayProject, null, month.atDay(1))))
                .addValue("to", Timestamp.from(businessDays.end(dayProject, null, month.atEndOfMonth()))), rs -> {
            long cent = ArApRouteFeeSources.retroCent(rs);
            if (cent != 0L && entityId.equals(receiver(rs.getString("entity_id"), rs.getString("project_id"), rs.getString("stream"), receivers))) {
                total[0] = Math.addExact(total[0], cent);
                months.add(YearMonth.from(businessDays.businessDate(dayProject, null, rs.getTimestamp("paid_at").toInstant())).toString());
            }
        });
        return new RouteFeeRetro(total[0], months);
    }

    /** 按项目汇总的金额里，项目归本主体的部分（sql 返回 project_id、amount_cent 两列）。 */
    private long owned(Predicate<String> ownsProject, String sql, Object... args) {
        long total = 0L;
        for (Map<String, Object> row : jdbc.queryForList(sql, args)) {
            if (ownsProject.test((String) row.get("project_id"))) {
                total = Math.addExact(total, ((Number) row.get("amount_cent")).longValue());
            }
        }
        return total;
    }

    private static ApiException barPending(String message) {
        return ApiException.conflict("BAR_REVENUE_PENDING", message + "，不能计算系统计算金额");
    }
}
