package com.complex.platform.merchantportal;

// 文件版本：V0.12

import com.complex.platform.access.AuthorizationService;
import com.complex.platform.common.LocalZone;
import com.complex.platform.common.api.ApiException;
import com.complex.platform.evidence.AuditEventService;
import com.complex.platform.finance.FinanceService;
import com.complex.platform.finance.MerchantFeePostings;
import com.complex.platform.settlement.RetroText;
import java.time.Instant;
import java.time.LocalDate;
import java.time.YearMonth;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

/**
 * 18E 第 21 条 商户专区费用总表与当期综合账单（BSM:1323「商户专区须设一张费用总表，列明平台向本商户收取的全部费用名目、计费基数、承担方与本期金额……
 * 系统须向商户出具一张综合账单，把当期各名目的费用汇总列示，使其一次看清全部应付」；决策台账 DEC-R4-2026-08-04-58）。只读，不新建收费：
 * 金额只取应收应付台账里已出账的应收；有付款时点固化的普通内部结算往来到出账日（visible_at，与门票分账、异议截止日同一时刻；BSM:1597、BSM:1673、DEC-R8-55）才列入。
 * 本期＝计费自然月（BSM:1673「自然月计费」、BSM:1688）：内部应付计划的计费月 → 物业费计费单的期 →
 * 台账账期 → 到期日所在月，一律取冲正链最早那张原行的（冲正行、重述行沿 origin_item_id 一直追到原行），冲正与重述跟原行同月、计入净额；
 * 门票综合服务费付清后跨月退票只挂的应退（payable）列在退票当月，单独一行写所属原月，原月账单不变（BSM:755「在当前账期生成关联原计费月的调整」，第 766 条）；营业额抽成冲正应付（turnover_rent_reversal，第十八批 U 段第 155 条 155-R2）按其账期即退款当期从营业额抽成租金净额扣除（ENUM:257「在退款发生的当期生成冲正」）。本商户＝往来对方是本商户（积分发行费往来对方是销售主体，按 merchant_id）；
 * merchant_id 只是账本归属，派驻提成拨付等别人欠的款不算本商户应付。商户范围 fail-closed：无商户归属 403 MERCHANT_SCOPE_REQUIRED。
 * 第十八批 DH 段第 395 条 E1-R14（追-116、追-69、追-64）：冲正链根行在追溯台账（settlement_config_retro_ledger）登记的不进名目目录，按款项中文名单成一行
 * 「通票分账（支付通路费追溯追收）（所属 2026 年 11 月）」，费用总表追加同一行；按根行认，服务费作废重开后的冲正行、重述行随根行、不回原名目。
 * 付给商户的追溯补付本来就不在这里（只收应收），照旧只在门票分账列。
 */
@Service
public class MerchantFeeStatementService {

    private static final String VIEW = "merchant.billing.view";

    public record FeeItem(String feeName, String billingBasis, String bearer, Long amountCent) {
    }

    public record BillLine(String feeName, long amountCent, long paidAmountCent, long unpaidAmountCent) {
    }

    public record Bill(List<BillLine> lines, long totalAmountCent, long paidAmountCent, long unpaidAmountCent) {
    }

    public record MerchantFeeEntry(String id, String feeName, long amountCent, boolean issued, LocalDate statementDate,
                        LocalDate objectionDeadline, LocalDate dueDate) {
    }

    public record MerchantFeePlan(String contractId, String period, String feeName, long amountCent, boolean billed) {
    }

    public record FeeStatement(String month, String merchantId, String merchantName, List<FeeItem> feeItems, Bill bill,
                               List<MerchantFeeEntry> entries, List<MerchantFeePlan> contractPlans) {
    }

    /** 第 92 条（BSM:1597 首页未读账单提醒）：某计费自然月综合账单里商户还没看过的台账行笔数。 */
    public record UnreadMonth(String month, long unreadCount) {
    }

    /** 名目、计费基数（只抄 HTML 原句，HTML 没写的留空）、有没有出账路径（没有的本期金额为空，页面显示「本期未出账」）。 */
    private record FeeName(String name, String basis, boolean billed) {
    }

    private static final String FIXED_RENT = "固定租金";
    private static final String PER_SQM_RENT = "每平米租金";
    private static final String TURNOVER_RENT = "营业额抽成租金";

    /** ENUM:256 十二项，加门票综合服务费（BSM:1713、BSM:755）、停车抵免成本（BSM:1437）。 */
    private static final List<FeeName> FEE_NAMES = List.of(
            // BSM:1347「约定租金/账单类型（固定租金、每平米租金、营业额抽成租金、物业费、能源费、押金、违约金）」
            new FeeName(FIXED_RENT, "按合同约定", true),
            new FeeName(PER_SQM_RENT, "按合同约定", true),
            // ENUM:257
            new FeeName(TURNOVER_RENT, "营业额＝该商户当期在本综合体内含税实收成交总额，减去当期已成功的退款金额，减去由该商户以外的出资方承担的赠送与补贴；"
                    + "保底与抽成取高、固定比例、阶梯比例、保底加抽成叠加", true),
            new FeeName("物业费", "物业费按“每平米固定单价 × 商户计租面积”按自然月计费", true), // BSM:1688
            new FeeName("能源费", "商户能源费按各商户独立表计的实际用量与实际费用代收，一律不得加价", true), // ENUM:199
            new FeeName("会员系统服务费", "每份商户合同在“按有效会员消费金额比例”或“固定月费”中二选一", false), // ENUM:85
            new FeeName("积分发行费", "积分发行费 ＝ 转为可用的积分数 × 全国统一积分发行单价", true), // ENUM:75
            new FeeName("押金", "押金金额 ＝ 收取月数 × 该商户签约时的月租金", true), // BSM:1347
            new FeeName("违约金", "按合同约定", true), // BSM:1347「并按合同计违约金」
            new FeeName("工单用料费（商户承担）", "用料必须从指定库房出库并按当前平均进货价计成本", true), // BSM:1380；第十八批 M 段第 117 条
            new FeeName("违规罚款", null, false), // HTML 没写计费基数，不自拟
            new FeeName("车位月租", "商户月租车位按合同约定、按月出账", true), // BSM:1437
            new FeeName("门票综合服务费", "按比例与按固定金额两种逐票计费方式互斥；单一酒吧门票按同一物理项目、同一酒吧的计费月汇总各票应计服务费，"
                    + "再按该月原锁定合同约定的月度封顶确定当月应收总额", true), // BSM:755
            new FeeName("停车抵免成本", "获赠的停车抵免券由该卡座所属酒吧承担成本，按内部结算价与城市项目公司按月结算", true)); // BSM:1437

    /** 台账来源 → 名目；contract_rent 按所属合同收租方式归名（见 rentFeeName）。合同域已不出 contract_energy_fee（ContractService），不映射。 */
    private static final Map<String, String> SOURCE_FEE_NAMES = Map.ofEntries(
            Map.entry("turnover_rent", TURNOVER_RENT),
            // 第十八批 U 段第 155 条 155-R2（BSM:1323「把当期各名目的费用汇总列示」）：营业额抽成冲正应付归退款当期，从该名目净额扣除。
            Map.entry("turnover_rent_reversal", TURNOVER_RENT),
            Map.entry("contract_property_fee", "物业费"), Map.entry("property_fee", "物业费"),
            Map.entry("energy_fee", "能源费"),
            Map.entry("ticket_points_issuance", "积分发行费"),
            Map.entry("deposit", "押金"), Map.entry("deposit_adjustment", "押金"),
            // 第十八批 AZ 段 285-R1：合同生效挂的押金应收归「押金」名目。
            Map.entry("contract_deposit", "押金"),
            Map.entry("termination_penalty", "违约金"),
            Map.entry("contract_parking_monthly", "车位月租"),
            Map.entry("single_bar_service_fee", "门票综合服务费"),
            Map.entry("parking_credit_cost", "停车抵免成本"),
            Map.entry("work_order_material", "工单用料费（商户承担）"));

    /** 按月出账的费用（1119-R2；BSM:1348「含房租、物业费、水电能源费等全部费用」）；押金、违约金、赔付、工单用料、罚款不是按月收的。 */
    public static final String MONTHLY_FEES_SQL = "('contract_rent', 'turnover_rent', 'contract_property_fee', 'property_fee', 'energy_fee',"
            + " 'contract_parking_monthly', 'single_bar_service_fee', 'ticket_points_issuance', 'parking_credit_cost')";

    /**
     * 当期综合账单所列本商户台账行（一行一笔，带计费自然月 bill_month）；参数：本商户、本商户。
     * 第 92 条：综合账单汇总与账单已读、未读都按这同一组行取（BSM:1597 首页未读账单提醒）。
     * 第 101 条：有付款时点固化的普通内部结算往来到出账日（visible_at，与门票分账、异议截止日同一时刻）才列入；冲正、重述行随原行。
     * 赠饮与内部价券核销时只挂账，由每日出账作业排期，排期之前不列。
     */
    // 同一事务内刚完成的挂账也应可见，按读取时刻判断。
    private static final String ENTRY_ROWS = """
            WITH RECURSIVE chain(item_id, root_id, next_id) AS (
                SELECT a.id, a.id, a.origin_item_id FROM ar_ap_items a
                 WHERE a.counterparty_id = ? OR (a.source_type = 'ticket_points_issuance' AND a.merchant_id = ?)
                UNION ALL
                SELECT chain.item_id, p.id, p.origin_item_id FROM chain JOIN ar_ap_items p ON p.id = chain.next_id
            )
            SELECT a.id, o.id AS root_id, o.source_id AS root_source_id, a.project_id, a.source_type,
                   c.rent_terms ->> 'rentBillingMode' AS billing_mode, c.rent_terms ->> 'rentMode' AS rent_mode,
                   s.sign * a.amount_cent AS amount, s.sign * a.paid_amount_cent AS paid, s.sign * a.unpaid_amount_cent AS unpaid,
                   COALESCE(to_char(ips.billing_period_start, 'YYYY-MM'), pfb.period,
                            o.accounting_period, to_char(o.due_date, 'YYYY-MM')) AS bill_month,
                   CASE WHEN rl.ar_ap_item_id IS NOT NULL THEN COALESCE(o.display_label, '')
                        WHEN sbm.id IS NOT NULL THEN '门票综合服务费退票应退' END AS retro_label,
                   COALESCE(array_to_string(rl.original_months, ','), to_char(sbm.billing_month, 'YYYY-MM')) AS retro_months,
                   a.created_at, a.due_date, ips.visible_at, ips.objection_deadline,
                   crb.reflow_missing_reason, crb.reference_months, crb.reference_period, crb.turnover_share_cent,
                   CASE WHEN ips.ar_ap_item_id IS NOT NULL THEN ips.visible_at <= statement_timestamp()
                        ELSE o.due_date IS NOT NULL OR o.source_type NOT IN %s END AS issued
              FROM ar_ap_items a
              JOIN chain ON chain.item_id = a.id AND chain.next_id IS NULL
              JOIN ar_ap_items o ON o.id = chain.root_id
              LEFT JOIN settlement_config_retro_ledger rl ON rl.ar_ap_item_id = o.id
              CROSS JOIN LATERAL (SELECT CASE WHEN a.direction = 'payable' THEN -1 ELSE 1 END AS sign) s
              LEFT JOIN single_bar_service_fee_adjustments sba ON sba.refund_due_item_id = a.id AND sba.retro_application_id IS NULL
              LEFT JOIN single_bar_service_fee_months sbm ON sbm.id = sba.month_id
              LEFT JOIN internal_payable_schedules ips ON ips.ar_ap_item_id = o.id
              LEFT JOIN property_fee_bills pfb ON pfb.ar_ap_item_id = o.id
              LEFT JOIN contract_rent_bills crb ON a.source_type = 'contract_rent' AND crb.ar_ap_item_id = o.id
              LEFT JOIN contracts c ON c.id = crb.contract_id
             WHERE (a.direction = 'receivable' OR sba.refund_due_item_id IS NOT NULL OR a.source_type = 'turnover_rent_reversal')
               AND (ips.ar_ap_item_id IS NULL OR ips.visible_at <= statement_timestamp() OR ips.route IN ('merchant_fee', 'turnover_rent'))
               AND (ips.ar_ap_item_id IS NOT NULL OR o.due_date IS NOT NULL OR o.source_type NOT IN ('pass_drink_settlement', 'partner_voucher'))
            """.formatted(MerchantFeePostings.ACCRUALS_SQL);

    // 查阅尚未汇总的明细不提前销掉结算单的未读提醒。
    private static final String BILL_ROWS = "SELECT * FROM (" + ENTRY_ROWS + ") entries WHERE issued";

    private final JdbcTemplate jdbc;
    private final com.complex.platform.common.BusinessDayResolver businessDays;
    private final AuthorizationService auth;
    private final AuditEventService audit;
    private final com.complex.platform.settlement.SingleBarServiceFeeRetro serviceFeeRetro;

    public MerchantFeeStatementService(JdbcTemplate jdbc, AuthorizationService auth, AuditEventService audit,
                                       com.complex.platform.settlement.SingleBarServiceFeeRetro serviceFeeRetro,
                                       com.complex.platform.common.BusinessDayResolver businessDays) {
        this.jdbc = jdbc;
        this.businessDays = businessDays;
        this.auth = auth;
        this.audit = audit;
        this.serviceFeeRetro = serviceFeeRetro;
    }

    public FeeStatement statement(String month) {
        try {
            auth.requirePermission(VIEW);
            String merchantId = auth.currentMerchantScope()
                    .orElseThrow(() -> ApiException.forbidden("MERCHANT_SCOPE_REQUIRED", "此操作必须在商户范围内进行"));
            String period = parseMonth(month);
            FeeStatement result = build(merchantId, period);
            // 第 92 条（BSM:1597）：商户看过该月综合账单即记所列台账行已读（按商户记，首次已读时间不改）。
            jdbc.update("INSERT INTO merchant_bill_reads (merchant_id, bill_kind, bill_id) SELECT DISTINCT ?, 'ar_ap_item', id FROM ("
                    + BILL_ROWS + ") r WHERE bill_month = ? ON CONFLICT DO NOTHING", merchantId, merchantId, merchantId, period);
            audit.recordSuccess("merchant_portal.fee_statement.viewed", VIEW, "merchant_portal_fee_statement", merchantId,
                    null, null, Map.of("month", period));
            return result;
        } catch (RuntimeException exception) {
            audit.recordFailure("merchant_portal.fee_statement.view_failed", VIEW, "merchant_portal_fee_statement", null, null, null,
                    exception instanceof ApiException api ? api.code() : exception.getClass().getSimpleName());
            throw exception;
        }
    }

    private static String parseMonth(String month) {
        if (month == null || month.isBlank()) {
            return YearMonth.now(LocalZone.ID).toString();
        }
        try {
            return YearMonth.parse(month.trim()).toString();
        } catch (DateTimeParseException e) {
            throw ApiException.badRequest("VALIDATION_FAILED", "月份格式不正确，应为 YYYY-MM");
        }
    }

    private FeeStatement build(String merchantId, String period) {
        String merchantName = jdbc.query("SELECT merchant_name FROM merchants WHERE id = ?",
                rs -> rs.next() ? rs.getString(1) : null, merchantId);
        // 名目 → [金额, 已付, 未付]，由已出账的明细累加；目录内名目在前（按目录顺序），目录外来源按中文名排在后。
        Map<String, long[]> known = new LinkedHashMap<>();
        Map<String, long[]> extra = new TreeMap<>();
        Map<String, long[]> retro = new TreeMap<>();
        List<MerchantFeeEntry> entries = jdbc.query("SELECT * FROM (" + ENTRY_ROWS + ") r WHERE bill_month = ? ORDER BY created_at, id",
                (rs, i) -> {
                    String source = rs.getString("source_type");
                    String label = rs.getString("retro_label");
                    String fee = "contract_rent".equals(source) ? rentFeeName(rs.getString("billing_mode"), rs.getString("rent_mode"))
                            : SOURCE_FEE_NAMES.get(source);
                    String name = label != null ? retroName(label, source, rs.getString("retro_months"))
                            : fee != null ? fee : FinanceService.sourceTypeLabel(source);
                    boolean issued = rs.getBoolean("issued");
                    if (issued) {
                        long[] sum = (label != null ? retro : fee != null ? known : extra).computeIfAbsent(name, k -> new long[3]);
                        sum[0] += rs.getLong("amount");
                        sum[1] += rs.getLong("paid");
                        sum[2] += rs.getLong("unpaid");
                    }
                    var visible = rs.getTimestamp("visible_at");
                    // 1120-R4（BSM:1324）：没按约定回传的月份在明细里写明怎么收的，汇总仍并在营业额抽成租金一行。
                    String missing = rs.getString("reflow_missing_reason") == null ? "" : "（本月收银没按约定回传，按"
                            + (rs.getString("reference_period") == null ? "保底额的两倍" : "保底额加近 " + rs.getInt("reference_months") + " 个月里 "
                                    + rs.getString("reference_period") + " 的抽成额 " + RetroText.money(rs.getLong("turnover_share_cent"))) + "计收）";
                    return new MerchantFeeEntry(rs.getString("id"), name + missing, rs.getLong("amount"), issued,
                            visible == null ? null : visible.toInstant().atZone(LocalZone.ID).toLocalDate(),
                            issued ? rs.getObject("objection_deadline", LocalDate.class) : null,
                            issued ? rs.getObject("due_date", LocalDate.class) : null);
                }, merchantId, merchantId, period);

        List<FeeItem> feeItems = new ArrayList<>();
        List<BillLine> lines = new ArrayList<>();
        for (FeeName fee : FEE_NAMES) {
            long[] sum = known.get(fee.name());
            feeItems.add(new FeeItem(fee.name(), fee.basis(), merchantName,
                    fee.billed() ? Long.valueOf(sum == null ? 0L : sum[0]) : null));
            if (sum != null) {
                // 第十八批 DH 段第 395 条 SVC-R6（追-111、追-119）：门票综合服务费名目注明合了多少追溯、或原账单已作废重开在哪个月。
                String note = "门票综合服务费".equals(fee.name()) ? serviceFeeRetro.billNote(merchantId, YearMonth.parse(period)) : "";
                lines.add(new BillLine(fee.name() + note, sum[0], sum[1], sum[2]));
            }
        }
        extra.forEach((name, sum) -> lines.add(new BillLine(name, sum[0], sum[1], sum[2])));
        // E1-R14（追-116）、第 766 条：追溯调整与退票应退单成一行，费用总表追加同一行；该交多少、已付、未付三列照列。
        retro.forEach((name, sum) -> {
            feeItems.add(new FeeItem(name, null, merchantName, sum[0]));
            lines.add(new BillLine(name, sum[0], sum[1], sum[2]));
        });
        long total = lines.stream().mapToLong(BillLine::amountCent).sum();
        long paid = lines.stream().mapToLong(BillLine::paidAmountCent).sum();
        long unpaid = lines.stream().mapToLong(BillLine::unpaidAmountCent).sum();
        // 合同计划保留整期。只有进入该项目营业月的未出账计划进入明细，已挂账后以应收行为准。
        Instant now = Instant.now();
        Map<String, YearMonth> current = new java.util.HashMap<>();
        List<MerchantFeePlan> plans = jdbc.query("""
                SELECT p.id, p.project_id, p.contract_id, p.period, p.fee_type, p.amount_cent, p.ar_ap_item_id,
                       c.rent_terms ->> 'rentMode' AS rent_mode
                  FROM contract_fee_plans p JOIN contracts c ON c.id=p.contract_id AND c.merchant_id=p.merchant_id
                 WHERE p.merchant_id=? AND p.voided_at IS NULL
                 ORDER BY p.period, p.contract_id, p.fee_type
                """, (rs, i) -> {
                    String month = rs.getString("period");
                    String name = switch (rs.getString("fee_type")) {
                        case "property_fee" -> "物业费";
                        case "parking_monthly" -> "车位月租";
                        default -> rentFeeName("fixed_only", rs.getString("rent_mode"));
                    };
                    long amount = rs.getLong("amount_cent");
                    boolean billed = rs.getString("ar_ap_item_id") != null;
                    if (!billed && period.equals(month) && !YearMonth.parse(month).isAfter(current.computeIfAbsent(
                            rs.getString("project_id"), project -> YearMonth.from(businessDays.businessDate(project, null, now))))) {
                        entries.add(new MerchantFeeEntry(rs.getString("id"), name, amount, false, null, null, null));
                    }
                    return new MerchantFeePlan(rs.getString("contract_id"), month, name, amount, billed);
                }, merchantId);
        return new FeeStatement(period, merchantId, merchantName, feeItems, new Bill(lines, total, paid, unpaid), entries, plans);
    }

    /** 第 92 条（BSM:1597「首页保留未读账单提醒，该提醒不因异议期届满而消失」）：综合账单里本商户还没看过的台账行，按计费自然月计笔数，新月在前。 */
    public List<UnreadMonth> unreadMonths(String merchantId) {
        return jdbc.query("SELECT bill_month, count(DISTINCT id) AS unread_count FROM (" + BILL_ROWS + ") r"
                        + " WHERE NOT EXISTS (SELECT 1 FROM merchant_bill_reads b WHERE b.merchant_id = ? AND b.bill_kind = 'ar_ap_item'"
                        + " AND b.bill_id = r.id) GROUP BY bill_month ORDER BY bill_month DESC",
                (rs, i) -> new UnreadMonth(rs.getString("bill_month"), rs.getLong("unread_count")), merchantId, merchantId, merchantId);
    }

    /**
     * 1119-R2（BSM:1348「当前月均应缴费用……随最新账单动态更新」；DEC-R8-12 当期各项合计、不求平均）：商户在该综合体的一个月应缴＝各项各取自己最近一个净额大于 0
     * 的计费月相加，台账没写综合体的按商户档案认。房租、物业费、车位月租、能源费每份合同各取各的，只算 owners（生效合同及其变更链上的合同编号 → 生效合同编号）里的；
     * 独立物业费一店一月一张，按账单分段归到合同。按票计的三项不分合同，比最近账单早一个月以上的是已经停了，不算。渠道晚到的补收、作废重开不是当月费用，不算。
     */
    public long recentMonthlyDueCent(String merchantId, String projectId, Map<String, String> owners) {
        List<String> contractIds = List.copyOf(owners.keySet());
        return jdbc.queryForObject("""
                WITH fees AS (
                    SELECT CASE source_type WHEN 'property_fee' THEN 'contract_property_fee' ELSE source_type END AS fee, owner, bill_month, SUM(cent) AS cent
                      FROM (""" + BILL_ROWS + """
                      ) r
                     CROSS JOIN LATERAL (
                        SELECT split_part(root_source_id, '|', 1) AS contract_id, amount AS cent WHERE source_type NOT IN ('energy_fee', 'property_fee')
                        UNION ALL
                        SELECT DISTINCT e.contract_id, amount FROM energy_actual_charges e WHERE e.ar_ap_item_id = root_id
                        UNION ALL
                        SELECT s ->> 'contractId', amount * (s ->> 'amountCent')::numeric / b.amount_cent
                          FROM property_fee_bills b, jsonb_array_elements(b.segments) s WHERE b.ar_ap_item_id = root_id
                     ) part
                      LEFT JOIN unnest(?::text[], ?::text[]) AS known(contract_id, owner) USING (contract_id)
                     WHERE retro_label IS NULL AND source_type IN """ + MONTHLY_FEES_SQL + """
                       AND (owner IS NOT NULL OR source_type IN ('single_bar_service_fee', 'ticket_points_issuance', 'parking_credit_cost'))
                       AND NOT EXISTS (SELECT 1 FROM single_bar_service_fee_adjustments adj WHERE adj.supplement_item_id = root_id)
                       AND COALESCE(project_id, (SELECT project_id FROM merchants WHERE id = ?)) = ?
                     GROUP BY 1, 2, 3 HAVING SUM(cent) > 0
                ), latest AS (SELECT DISTINCT ON (fee, owner) owner, bill_month, cent FROM fees ORDER BY fee, owner, bill_month DESC)
                SELECT COALESCE(ROUND(SUM(cent)), 0) FROM latest
                 WHERE owner IS NOT NULL
                    OR to_date(bill_month, 'YYYY-MM') >= (SELECT to_date(MAX(bill_month), 'YYYY-MM') - INTERVAL '1 month' FROM latest)
                """, Long.class, merchantId, merchantId, contractIds.toArray(String[]::new),
                contractIds.stream().map(owners::get).toArray(String[]::new), merchantId, projectId);
    }

    /** E1-R14：追溯调整行名＝根行款项中文名（缺则来源中文名）＋「（所属 2026 年 11 月）」。 */
    private static String retroName(String label, String source, String months) {
        String name = label.isBlank() ? FinanceService.sourceTypeLabel(source) : label;
        List<String> owned = months == null || months.isBlank() ? List.of()
                : Arrays.stream(months.split(",")).map(m -> RetroText.month(YearMonth.parse(m))).toList();
        return owned.isEmpty() ? name : name + "（所属 " + String.join("、", owned) + "）";
    }

    /** ENUM:257 把「保底与抽成取高」「保底加抽成叠加」列为营业额抽成模式：凡用到提成的收租方式归营业额抽成租金，账单金额照原值、不拆分。 */
    private static String rentFeeName(String billingMode, String rentMode) {
        if (billingMode == null || "fixed_only".equals(billingMode)) {
            return "per_sqm".equals(rentMode) ? PER_SQM_RENT : FIXED_RENT;
        }
        return TURNOVER_RENT;
    }
}
