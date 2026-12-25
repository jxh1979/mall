package com.complex.platform.merchantexpense;

// 文件版本：V0.11

import static com.complex.platform.common.jdbc.JdbcTimestamps.nullableInstant;
import static com.complex.platform.common.jdbc.JdbcTimestamps.timestampWithTimeZone;

import com.complex.platform.access.AuditDataWindow;
import com.complex.platform.access.staff.JdbcStaffRepository;
import com.complex.platform.common.BusinessDayResolver;
import com.complex.platform.common.api.PageResponse;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Types;
import java.time.Instant;
import java.time.YearMonth;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;

/** 商户费用归集台账 JDBC 仓储（append-only：只 INSERT ON CONFLICT DO NOTHING）。 */
@Repository
class JdbcMerchantExpenseRepository implements MerchantExpenseRepository {

    private static final String COLS =
            "id, merchant_id, period, expense_type, amount_cent, source, source_ref, note, operator_user_id, created_at,"
                    + " dispatch_record_id, dispatch_cost_kind";

    // 分红期间关账锁：某商户某月被非 preview 且 approved/paid 正式单按 [period_start,period_end] 覆盖即关账。
    // 自动挂接对已关账 (商户,月份) 跳过 → 相关子查询 NOT EXISTS（商户列表达式随上游别名注入 :lock_merchant_expr）。
    private static String lockNotExists(String merchantExpr) {
        return "\n                   AND NOT EXISTS (SELECT 1 FROM dividend_statements ds"
                + " WHERE ds.merchant_id = " + merchantExpr
                + " AND ds.kind <> 'preview' AND ds.status IN ('approved', 'paid')"
                + " AND ds.period_start <= :month_end AND ds.period_end >= :month_start)";
    }

    // 第十八批 DH 段第 395 条 EC-R1 三 0（2026-12-02 EC-Q5c）：追溯台账行（scr_ 为逐笔明细 adjustment_ref、scrv_ 为 reversal_ref）经明细找回被追溯那笔提成所在
    // 账单的酒吧（取法同派驻拨付 COALESCE(b.merchant_id, b.bar_id)）；scr_id 是原追溯行编号，派驻按它有没有挂过拨付判。以台账行别名代入 %1$s。
    // 第 822 条：重结补的追溯行编号＝原行编号＋「~」＋序号，自己挂自己的拨付。第 889 条：payer 是当时发这笔提成的公司。
    private static final String RETRO_ORIGIN_BAR = """
                  JOIN LATERAL (SELECT COALESCE(rb.merchant_id, rb.bar_id) AS merchant_id,
                                       CASE WHEN strpos(%1$s.id, '~') > 0 THEN %1$s.id ELSE ri.adjustment_ref END AS scr_id,
                                       (SELECT ps.payer_company_id FROM staff_payroll_statement_lines pl JOIN staff_payroll_statements ps ON ps.id = pl.statement_id
                                         WHERE pl.source_type = 'bar_commission' AND pl.source_id = rc.id) AS payer
                                  FROM settlement_config_retro_items ri
                                  JOIN bar_commission_calculations rc ON rc.id = ri.document_id
                                  JOIN bar_bills rb ON rb.id = rc.bill_id
                                 WHERE (ri.adjustment_ref = split_part(%1$s.id, '~', 1) OR ri.reversal_ref = %1$s.id)
                                   AND ri.phase = 'executed' AND ri.document_type = 'bar_commission_calculation'
                                 LIMIT 1) ob ON TRUE""";

    // 第 1017 条：本月向离职员工追收的卡座提成（应收来源行），配上当初发这笔提成的工资单。
    private static final String CHASED_COMMISSIONS = """
                  FROM ar_ap_items i
                  JOIN ar_ap_item_sources src ON src.ar_ap_item_id = i.id AND src.source_type = 'bar_commission_reversal'
                  JOIN staff_payroll_statement_lines l ON l.source_type = 'bar_commission' AND l.source_id = src.source_id
                  JOIN staff_payroll_statements s ON s.id = l.statement_id
                       AND i.source_type = 'staff_bar_recovery' AND i.accounting_period = :period""";

    private static void addMonthBounds(MapSqlParameterSource params, String period) {
        YearMonth month = YearMonth.parse(period);
        params.addValue("month_start", month.atDay(1), Types.DATE)
                .addValue("month_end", month.atEndOfMonth(), Types.DATE);
    }

    private final NamedParameterJdbcTemplate jdbcTemplate;
    private final JdbcStaffRepository staffRepository;
    private final BusinessDayResolver businessDays;

    JdbcMerchantExpenseRepository(NamedParameterJdbcTemplate jdbcTemplate, JdbcStaffRepository staffRepository, BusinessDayResolver businessDays) {
        this.jdbcTemplate = jdbcTemplate;
        this.staffRepository = staffRepository;
        this.businessDays = businessDays;
    }

    private static MapSqlParameterSource filterParams(
            String merchantId, String period, String expenseType, String source) {
        return new MapSqlParameterSource()
                .addValue("merchant_id", merchantId, Types.VARCHAR)
                .addValue("period", period, Types.VARCHAR)
                .addValue("expense_type", expenseType, Types.VARCHAR)
                .addValue("source", source, Types.VARCHAR);
    }

    private static final String FILTER_WHERE = """
             WHERE (:merchant_id IS NULL OR merchant_id = :merchant_id)
               AND (:period IS NULL OR period = :period)
               AND (:expense_type IS NULL OR expense_type = :expense_type)
               AND (:source IS NULL OR source = :source)
            """;

    @Override
    public PageResponse<MerchantExpenseEntryRecord> listEntries(
            String merchantId, String period, String expenseType, String source, int page, int pageSize,
            java.util.Collection<String> merchantIds) {
        if (merchantIds != null && merchantIds.isEmpty()) {
            return new PageResponse<>(List.of(), page, pageSize, 0L); // 459-R3：可触及项目里没有商户
        }
        // 459-R5（第十八批裁决 77）：划了时段的外审只列整月落在时段内的月份（同 372-S3-R1）
        String where = (merchantIds == null ? FILTER_WHERE : FILTER_WHERE + "   AND merchant_id IN (:merchant_ids)")
                + AuditDataWindow.andMonth("period");
        MapSqlParameterSource params = filterParams(merchantId, period, expenseType, source)
                .addValue("merchant_ids", merchantIds)
                .addValue("limit", pageSize)
                .addValue("offset", (long) (page - 1) * pageSize);
        List<MerchantExpenseEntryRecord> items = jdbcTemplate.query(
                "SELECT " + COLS + " FROM merchant_expense_entries" + where
                        + " ORDER BY created_at DESC, id DESC LIMIT :limit OFFSET :offset",
                params, this::mapEntry);
        Long total = jdbcTemplate.queryForObject(
                "SELECT count(*) FROM merchant_expense_entries" + where,
                params, Long.class);
        return new PageResponse<>(items, page, pageSize, total == null ? 0L : total);
    }

    @Override
    public List<MerchantExpenseSummaryRecord> summarize(String period, String merchantId) {
        return jdbcTemplate.query("""
                SELECT merchant_id, period, expense_type, SUM(amount_cent) AS total_cent
                  FROM merchant_expense_entries
                 WHERE period = :period
                   AND (:merchant_id IS NULL OR merchant_id = :merchant_id)
                 GROUP BY merchant_id, period, expense_type
                 ORDER BY merchant_id, expense_type
                """,
                new MapSqlParameterSource()
                        .addValue("period", period)
                        .addValue("merchant_id", merchantId, Types.VARCHAR),
                (rs, n) -> new MerchantExpenseSummaryRecord(
                        rs.getString("merchant_id"), rs.getString("period"),
                        rs.getString("expense_type"), rs.getLong("total_cent")));
    }

    @Override
    public Optional<MerchantExpenseEntryRecord> findById(String id) {
        return jdbcTemplate.query("SELECT " + COLS + " FROM merchant_expense_entries WHERE id = :id",
                new MapSqlParameterSource("id", id), this::mapEntry).stream().findFirst();
    }

    @Override
    public boolean insertEntry(MerchantExpenseEntryRecord entry) {
        int inserted = jdbcTemplate.update("""
                INSERT INTO merchant_expense_entries (
                    id, merchant_id, period, expense_type, amount_cent, source, source_ref,
                    note, operator_user_id, created_at, dispatch_record_id, dispatch_cost_kind
                )
                VALUES (
                    :id, :merchant_id, :period, :expense_type, :amount_cent, :source, :source_ref,
                    :note, :operator_user_id, :created_at, :dispatch_record_id, :dispatch_cost_kind
                )
                ON CONFLICT (id) DO NOTHING
                """, new MapSqlParameterSource()
                .addValue("id", entry.id())
                .addValue("merchant_id", entry.merchantId())
                .addValue("period", entry.period())
                .addValue("expense_type", entry.expenseType())
                .addValue("amount_cent", entry.amountCent())
                .addValue("source", entry.source())
                .addValue("source_ref", entry.sourceRef(), Types.VARCHAR)
                .addValue("note", entry.note(), Types.VARCHAR)
                .addValue("operator_user_id", entry.operatorUserId(), Types.VARCHAR)
                .addValue("created_at", timestampWithTimeZone(entry.createdAt()))
                .addValue("dispatch_record_id", entry.dispatchRecordId(), Types.VARCHAR)
                .addValue("dispatch_cost_kind", entry.dispatchCostKind(), Types.VARCHAR));
        return inserted > 0;
    }

    @Override
    public Optional<String> dispatchMerchantId(String dispatchRecordId) {
        return jdbcTemplate.queryForList("SELECT merchant_id FROM staff_dispatch_records WHERE id = :id",
                new MapSqlParameterSource("id", dispatchRecordId), String.class).stream().findFirst();
    }

    @Override
    public boolean isPeriodLocked(String merchantId, String period) {
        MapSqlParameterSource params = new MapSqlParameterSource().addValue("merchant_id", merchantId);
        addMonthBounds(params, period);
        Boolean locked = jdbcTemplate.queryForObject("""
                SELECT EXISTS (SELECT 1 FROM dividend_statements ds
                 WHERE ds.merchant_id = :merchant_id
                   AND ds.kind <> 'preview'
                   AND ds.status IN ('approved', 'paid')
                   AND ds.period_start <= :month_end
                   AND ds.period_end >= :month_start)
                """, params, Boolean.class);
        return Boolean.TRUE.equals(locked);
    }

    @Override
    public List<String> listLockedMerchants(String period) {
        MapSqlParameterSource params = new MapSqlParameterSource();
        addMonthBounds(params, period);
        return jdbcTemplate.queryForList("""
                SELECT DISTINCT ds.merchant_id FROM dividend_statements ds
                 WHERE ds.kind <> 'preview'
                   AND ds.status IN ('approved', 'paid')
                   AND ds.period_start <= :month_end
                   AND ds.period_end >= :month_start
                 ORDER BY ds.merchant_id
                """, params, String.class);
    }

    /**
     * 第 1201 条（BSM:1761「已封账历史账单不回改，跨月退款和调整在当期生成冲正」）：该月退成的费用退款每笔挂一行负数，冲原费用的类别；关账月份照样不挂。
     * 月窗同公司收入那边的退款（EntityIncomeService.platform），按综合体营业日、不用酒吧自己的，两边才在同一个月对上。
     */
    private int attachRefunds(MapSqlParameterSource params, String expenseType, String source, String... feeSources) {
        YearMonth month = YearMonth.parse((String) params.getValue("period"));
        String project = businessDays.soleProject();
        params.addValue("from", timestampWithTimeZone(businessDays.start(project, null, month.atDay(1))))
                .addValue("to", timestampWithTimeZone(businessDays.end(project, null, month.atEndOfMonth())))
                .addValue("expense_type", expenseType).addValue("source", source).addValue("fee_sources", List.of(feeSources));
        return jdbcTemplate.update("""
                INSERT INTO merchant_expense_entries (
                    id, merchant_id, period, expense_type, amount_cent, source, source_ref,
                    note, operator_user_id, created_at
                )
                SELECT 'mex_rfd_' || r.id, i.merchant_id, :period, :expense_type, -r.refund_amount_cent, :source, r.id,
                       '应收单 ' || i.item_no || ' 退款冲减（所属 ' || i.accounting_period || '）', :operator, :created_at
                """ + FEE_REFUNDS + " AND i.source_type IN (:fee_sources)"
                + lockNotExists("i.merchant_id")
                + "\n                ON CONFLICT (id) DO NOTHING", params);
    }

    /**
     * 能耗费自动挂接：金额口径 = ar_ap_items.amount_cent（应收全额，非已收），
     * 行 id 由上游单据 id 派生（'mex_ae_' || id）+ (source, source_ref) 部分唯一索引，双重幂等。
     */
    @Override
    public int attachEnergyFees(String period, String operatorUserId, Instant now) {
        MapSqlParameterSource params = new MapSqlParameterSource()
                .addValue("period", period)
                .addValue("operator", operatorUserId, Types.VARCHAR)
                .addValue("created_at", timestampWithTimeZone(now));
        addMonthBounds(params, period);
        return jdbcTemplate.update("""
                INSERT INTO merchant_expense_entries (
                    id, merchant_id, period, expense_type, amount_cent, source, source_ref,
                    note, operator_user_id, created_at
                )
                SELECT 'mex_ae_' || i.id, i.merchant_id, :period, 'energy', i.amount_cent, 'auto_energy', i.id,
                       '能耗费自动挂接（应收单 ' || i.item_no || '）', :operator, :created_at
                  FROM ar_ap_items i
                 WHERE i.direction = 'receivable'
                   AND i.source_type = 'energy_fee'
                   AND i.accounting_period = :period
                   AND i.merchant_id IS NOT NULL
                   AND i.amount_cent <> 0"""
                + lockNotExists("i.merchant_id")
                + "\n                ON CONFLICT (id) DO NOTHING", params)
                + attachRefunds(params, "energy", "auto_energy", "energy_fee");
    }

    /**
     * 物业费自动挂接：金额口径 = property_fee_bills.amount_cent（每平米单价 × 面积，不退不补）。
     * amount_cent <> 0 守卫：0 元账单会撞台账 chk_mex_amount_nonzero，整期 sync 报错——直接跳过不计入。
     */
    @Override
    public int attachPropertyFees(String period, String operatorUserId, Instant now) {
        MapSqlParameterSource params = new MapSqlParameterSource()
                .addValue("period", period)
                .addValue("operator", operatorUserId, Types.VARCHAR)
                .addValue("created_at", timestampWithTimeZone(now));
        addMonthBounds(params, period);
        return jdbcTemplate.update("""
                INSERT INTO merchant_expense_entries (
                    id, merchant_id, period, expense_type, amount_cent, source, source_ref,
                    note, operator_user_id, created_at
                )
                SELECT 'mex_ap_' || b.id, b.merchant_id, b.period, 'property_fee', b.amount_cent, 'auto_property', b.id,
                       '物业费自动挂接（账单 ' || b.id || '）', :operator, :created_at
                  FROM property_fee_bills b
                 WHERE b.period = :period
                   AND b.amount_cent <> 0"""
                + lockNotExists("b.merchant_id")
                + "\n                ON CONFLICT (id) DO NOTHING", params)
                + attachRefunds(params, "property_fee", "auto_property", "property_fee");
    }

    /**
     * 租金自动挂接（2026-07-18 拍板：租金计入费用台账、分红基数默认扣减）。
     * 覆盖全部租金出账路径：contract_rent（合同租金，单期 billRentPeriod 与整租期批量预排两路都经
     * ContractService.genFeeBill → insertRentBill，accounting_period=期间）+ turnover_rent（营业额抽成租金，
     * 历史行无期间标记不挂接）。
     * expense_type 同归 rent_allocation；id 前缀 mex_arn_（8+64≤120）；(source,source_ref) 部分唯一索引幂等；
     * 漂移报告 listAutoDrift 按 id 前缀走 ar_ap_items 分支，自动覆盖本源。
     * 第十八批 U 段第 155 条 155-R2（BSM:1692「台账只追加、更正走红字冲销，不回改历史」）：营业额抽成冲正应付
     * （payable，source_type=turnover_rent_reversal）按其账期挂负额红字租金分录，分红基数随之少扣。
     */
    @Override
    public int attachContractRent(String period, String operatorUserId, Instant now) {
        MapSqlParameterSource params = new MapSqlParameterSource()
                .addValue("period", period)
                .addValue("operator", operatorUserId, Types.VARCHAR)
                .addValue("created_at", timestampWithTimeZone(now));
        addMonthBounds(params, period);
        return jdbcTemplate.update("""
                INSERT INTO merchant_expense_entries (
                    id, merchant_id, period, expense_type, amount_cent, source, source_ref,
                    note, operator_user_id, created_at
                )
                SELECT 'mex_arn_' || i.id, i.merchant_id, :period, 'rent_allocation',
                       CASE WHEN i.direction = 'payable' THEN -i.amount_cent ELSE i.amount_cent END, 'auto_rent', i.id,
                       CASE WHEN i.direction = 'payable' THEN '营业额抽成冲正自动挂接（应付单 ' ELSE '租金自动挂接（应收单 ' END
                           || i.item_no || '）', :operator, :created_at
                  FROM ar_ap_items i
                 WHERE ((i.direction = 'receivable' AND i.source_type IN ('contract_rent', 'turnover_rent'))
                        OR (i.direction = 'payable' AND i.source_type = 'turnover_rent_reversal'))
                   AND i.accounting_period = :period
                   AND i.merchant_id IS NOT NULL
                   AND i.amount_cent <> 0"""
                + lockNotExists("i.merchant_id")
                + "\n                ON CONFLICT (id) DO NOTHING", params)
                + attachRefunds(params, "rent_allocation", "auto_rent", "contract_rent", "turnover_rent");
    }

    /**
     * 第 1112 条（BSM:1437「获赠券的成本由该卡座所属酒吧承担，按内部结算价与城市项目公司按月结算」）：月结挂给这家酒吧的停车抵免券应收记进其他类；
     * 同月后补齐的券另有一笔应收，另记一行。漂移报告走 ar_ap_items 分支。
     */
    @Override
    public int attachParkingCredit(String period, String operatorUserId, Instant now) {
        MapSqlParameterSource params = new MapSqlParameterSource()
                .addValue("period", period)
                .addValue("operator", operatorUserId, Types.VARCHAR)
                .addValue("created_at", timestampWithTimeZone(now));
        addMonthBounds(params, period);
        return jdbcTemplate.update("""
                INSERT INTO merchant_expense_entries (
                    id, merchant_id, period, expense_type, amount_cent, source, source_ref,
                    note, operator_user_id, created_at
                )
                SELECT 'mex_apk_' || i.id, i.merchant_id, :period, 'other', i.amount_cent, 'auto_parking', i.id,
                       '停车抵免券成本自动挂接（应收单 ' || i.item_no || '）', :operator, :created_at
                  FROM ar_ap_items i
                 WHERE i.direction = 'receivable'
                   AND i.source_type = 'parking_credit_cost'
                   AND i.accounting_period = :period
                   AND i.merchant_id IS NOT NULL
                   AND i.amount_cent <> 0"""
                + lockNotExists("i.merchant_id")
                + "\n                ON CONFLICT (id) DO NOTHING", params)
                + attachRefunds(params, "other", "auto_parking", "parking_credit_cost");
    }

    /**
     * 人工成本自动挂接（第十八批 AC 段第 210 条 210-R1，BSM:1801「连接工资单月结，拿到这期的人工成本」；BSM:1774 人工成本「含薪资、销售提成、绩效、
     * 奖金与社保，并含主理人本人的报酬」）。两段，都记 labor、来源 auto_payroll，关账月份不挂（BSM:1787）：
     * (a) 本店员工工资单：该月已定格（表内行即已定格）、发放主体就是该店经营主体（生效绑定的运营主体，否则档案上的 business_entity_id，
     * 同 StaffRegistrationService.companyChain）的工资单，金额＝税前应发（total_cent＋tax_cent）去掉小费与服务费应发（BSM:1719 代收代付）；
     * 派驻、营销人员的工资单由其所属主体发放、基本薪资由所属主体承担（BSM:1142、1143），不挂。
     * 18AC 复核修复：本店员工派驻到别家酒吧时，工资单里在那家（≠工资单商户）促成、计提时点所属那家营业日在派驻期内的提成行（bar_commission）及其
     * 作废冲回行（bar_commission_reversal）已由那家经 (b) 拨付承担（BSM:1143「除此之外的一切费用一律由使用方酒吧承担——包括但不限于该人员在该酒吧
     * 促成订单产生的提成」），从 (a) 金额里扣掉，扣完为 0 的不挂；派驻在期判法同 JdbcStaffRepository#aggregateDispatchedCommissions
     * （JdbcStaffRepository#dispatchAt，第十八批裁决 46 按计提营业日）。
     * 第 889 条（规矩 102）：员工换了发薪公司后，新公司工资单里替原公司扣回、补发的提成行（快照 former_payer_id 非空）从 (a) 金额里拿掉，另记到原公司那张工资单的
     * 店（mex_afp_，仍由原公司经营才记）；追溯行照旧由 mex_arr_ 记原单酒吧，按当时发这笔提成的公司判。
     * 第 1104 条（BSM:1715「其余份额记到服务提供人名下、月结进其薪资提成」；BSM:1144）：服务点单份额没进任何一家的收入，也不当人工，从 (a) 金额里拿掉。
     * (b) 派驻、营销人员提成拨付：ar_ap_items source_type=dispatch_commission_transfer，应付取正、作废冲回应收取负，按其会计期间归月；
     * 卡座提成追溯调整（settlement_retro）同样应付取正、应收取负，说明取该提成台账行的说明（第十八批 CR 段第 395 条）。
     * 第 1194 条（BSM:1144）：派驻人员所属公司就是酒吧自己结算公司的没有拨付，提成从工资行逐行记进促成订单那家酒吧（mex_ads_），追溯行由 mex_arr_、mex_aer_ 记。
     * 第 1017 条（BSM:1490、1775）：离职结算办完后账单作废、退款重算多发的卡座提成向员工追收，没有工资行可记负数，在挂应收当月减当初计这笔人工的店（mex_abr_）；
     * 派驻到别家公司店里的已由拨付冲回（mex_adc_）减过，不记；追收的小费、服务费本来就不计人工，也不记。
     */
    @Override
    public int attachPayrollLabor(String period, String operatorUserId, Instant now) {
        MapSqlParameterSource params = new MapSqlParameterSource()
                .addValue("period", period)
                .addValue("operator", operatorUserId, Types.VARCHAR)
                .addValue("created_at", timestampWithTimeZone(now));
        addMonthBounds(params, period);
        List<String> dispatchedLines = new ArrayList<>();
        List<String> sameCompanyLines = new ArrayList<>();
        jdbcTemplate.query("""
                SELECT p.id, c.sales_staff_id, COALESCE(b.merchant_id, b.bar_id) AS bar_merchant_id, c.created_at, %s AS bar_company
                  FROM (SELECT l.id, split_part(l.source_id, '#', 1) AS commission_id,
                               CASE WHEN l.calculation_snapshot->>'former_payer_id' IS NULL THEN s.merchant_id
                                    ELSE l.calculation_snapshot->>'former_merchant_id' END AS paid_shop
                          FROM staff_payroll_statements s
                          JOIN staff_payroll_statement_lines l ON l.statement_id = s.id
                         WHERE s.month = :period
                           AND l.source_type IN ('bar_commission', 'bar_commission_reversal', 'bar_commission_adjustment')
                        UNION ALL
                        SELECT src.id, src.source_id, s.merchant_id
                %s
                       ) p
                  JOIN bar_commission_calculations c ON c.id = p.commission_id
                  JOIN bar_bills b ON b.id = c.bill_id
                  LEFT JOIN merchants m ON m.id = COALESCE(b.merchant_id, b.bar_id)
                 WHERE c.sales_staff_id IS NOT NULL
                   AND COALESCE(b.merchant_id, b.bar_id) IS DISTINCT FROM p.paid_shop
                """.formatted(JdbcStaffRepository.BAR_SETTLEMENT_COMPANY, CHASED_COMMISSIONS), params, rs -> {
                    var dispatch = staffRepository.dispatchAt(rs.getString("sales_staff_id"), rs.getString("bar_merchant_id"),
                            rs.getTimestamp("created_at").toInstant());
                    if (dispatch.isPresent()) {
                        dispatchedLines.add(rs.getString("id"));
                        if (dispatch.get().companyId().equals(rs.getString("bar_company"))) {
                            sameCompanyLines.add(rs.getString("id"));
                        }
                    }
                });
        params.addValue("dispatched_lines", dispatchedLines);
        int statements = jdbcTemplate.update("""
                INSERT INTO merchant_expense_entries (
                    id, merchant_id, period, expense_type, amount_cent, source, source_ref,
                    note, operator_user_id, created_at
                )
                SELECT 'mex_apy_' || s.id, m.id, :period, 'labor',
                       s.total_cent + s.tax_cent - s.tip_cent - s.service_fee_cent - dc.cent, 'auto_payroll', s.id,
                       '工资单月结人工成本（工资单 ' || s.id || '）', :operator, :created_at
                  FROM staff_payroll_statements s
                  JOIN merchants m ON m.id = s.merchant_id
                  LEFT JOIN LATERAL (SELECT b.operation_entity_id FROM business_entity_bindings b
                                      WHERE b.merchant_id = m.id AND b.status = 'active'
                                      ORDER BY b.created_at DESC, b.id LIMIT 1) bb ON TRUE
                  CROSS JOIN LATERAL (SELECT COALESCE(SUM(l.amount_cent), 0) AS cent FROM staff_payroll_statement_lines l
                                       WHERE l.statement_id = s.id
                                         AND (l.id IN (%s)
                                              OR (l.component_type = 'commission' AND l.calculation_snapshot->>'former_payer_id' IS NOT NULL)
                                              OR (l.source_type = 'staff_commission_ledger'
                                                  AND EXISTS (SELECT 1 FROM staff_commission_ledger c
                                                               WHERE c.id = split_part(l.source_id, '#', 1)
                                                                 AND c.source_type IN ('settlement_retro', 'service_order'))))) dc
                 WHERE s.month = :period
                   AND s.payer_company_id = COALESCE(bb.operation_entity_id, m.business_entity_id)
                   AND s.total_cent + s.tax_cent - s.tip_cent - s.service_fee_cent - dc.cent <> 0"""
                .formatted(dispatchedLines.isEmpty() ? "NULL" : ":dispatched_lines")
                + lockNotExists("m.id")
                + "\n                ON CONFLICT (id) DO NOTHING", params);
        statements += jdbcTemplate.update("""
                INSERT INTO merchant_expense_entries (
                    id, merchant_id, period, expense_type, amount_cent, source, source_ref,
                    note, operator_user_id, created_at
                )
                SELECT 'mex_afp_' || l.id, m.id, :period, 'labor', l.amount_cent, 'auto_payroll', l.id,
                       l.description || '（员工现公司工资单 ' || s.id || '，两家公司往来结算）', :operator, :created_at
                  FROM staff_payroll_statements s
                  JOIN staff_payroll_statement_lines l ON l.statement_id = s.id AND l.component_type = 'commission'
                       AND l.source_type <> 'staff_commission_ledger' AND l.id NOT IN (%s)
                  JOIN merchants m ON m.id = l.calculation_snapshot->>'former_merchant_id'
                  LEFT JOIN LATERAL (SELECT b.operation_entity_id FROM business_entity_bindings b
                                      WHERE b.merchant_id = m.id AND b.status = 'active'
                                      ORDER BY b.created_at DESC, b.id LIMIT 1) bb ON TRUE
                 WHERE s.month = :period
                   AND l.calculation_snapshot->>'former_payer_id' = COALESCE(bb.operation_entity_id, m.business_entity_id)"""
                .formatted(dispatchedLines.isEmpty() ? "''" : ":dispatched_lines")
                + lockNotExists("m.id")
                + "\n                ON CONFLICT (id) DO NOTHING", params);
        // EC-R1 三 1（EC-Q5b「1 月不再减」）：凡从追溯台账行来的工资行（首扣与以后分期）都从工资单金额里拿掉，由下面的 mex_arr_ 在原单酒吧一次计足额。
        statements += jdbcTemplate.update("""
                INSERT INTO merchant_expense_entries (
                    id, merchant_id, period, expense_type, amount_cent, source, source_ref,
                    note, operator_user_id, created_at
                )
                SELECT 'mex_adc_' || i.id, i.merchant_id, :period, 'labor',
                       CASE WHEN i.direction = 'payable' THEN i.amount_cent ELSE -i.amount_cent END, 'auto_payroll', i.id,
                       COALESCE((SELECT '派驻、营销人员' || l.note FROM staff_commission_ledger l
                                  WHERE l.id = i.source_id AND l.source_type = 'settlement_retro'),
                                i.display_label,
                                CASE WHEN i.direction = 'payable' THEN '派驻、营销人员提成拨付' ELSE '派驻、营销人员提成作废冲回' END)
                           || CASE WHEN i.direction = 'payable' THEN '（应付单 ' ELSE '（应收单 ' END
                           || i.item_no || '）', :operator, :created_at
                  FROM ar_ap_items i
                 WHERE i.source_type = 'dispatch_commission_transfer'
                   AND i.accounting_period = :period
                   AND i.merchant_id IS NOT NULL
                   AND i.amount_cent <> 0"""
                + lockNotExists("i.merchant_id")
                + "\n                ON CONFLICT (id) DO NOTHING", params);
        params.addValue("same_company_lines", sameCompanyLines);
        if (!sameCompanyLines.isEmpty()) {
            statements += jdbcTemplate.update("""
                    INSERT INTO merchant_expense_entries (
                        id, merchant_id, period, expense_type, amount_cent, source, source_ref,
                        note, operator_user_id, created_at
                    )
                    SELECT 'mex_ads_' || l.id, COALESCE(b.merchant_id, b.bar_id), :period, 'labor', l.amount_cent, 'auto_payroll', l.id,
                           '派驻人员提成（所属公司就是本店结算公司，工资单 ' || l.statement_id || '）', :operator, :created_at
                      FROM staff_payroll_statement_lines l
                      JOIN bar_commission_calculations c ON c.id = split_part(l.source_id, '#', 1)
                      JOIN bar_bills b ON b.id = c.bill_id
                     WHERE l.id IN (:same_company_lines) AND l.amount_cent <> 0"""
                    + lockNotExists("COALESCE(b.merchant_id, b.bar_id)")
                    + "\n                ON CONFLICT (id) DO NOTHING", params);
        }
        // 第十八批 DH 段第 395 条 EC-R1 三 2（2026-12-02 EC-Q5「执行月一次减」、EC-Q5b、EC-Q5c「减在原单那家」）：追溯台账行在所属月（执行或冲回当月）记原单酒吧
        // 一次足额；本店＝当时发这笔提成的公司（没发过的取该月发薪公司）是原单酒吧经营主体或结算公司（第 1194 条，两者可以不同）。派驻到别家挂过拨付的由那家经拨付拿回，执行时已离职结算整笔记应收的由下一句记，都不在这里。
        statements += jdbcTemplate.update("""
                INSERT INTO merchant_expense_entries (
                    id, merchant_id, period, expense_type, amount_cent, source, source_ref,
                    note, operator_user_id, created_at
                )
                SELECT 'mex_arr_' || c.id, m.id, :period, 'labor', c.amount_cent, 'auto_payroll', c.id,
                       CASE WHEN c.amount_cent < 0 THEN c.note || '（执行当月一次计足额，以后工资里接着扣的不再计）' ELSE c.note END,
                       :operator, :created_at
                  FROM staff_commission_ledger c
                %s
                  JOIN merchants m ON m.id = ob.merchant_id
                  LEFT JOIN LATERAL (SELECT v.payer_company_id FROM staff_payroll_scheme_versions v
                                      WHERE v.user_id = c.user_id AND v.status = 'approved'
                                        AND v.effective_from <= :month_start AND (v.effective_to IS NULL OR v.effective_to >= :month_end)
                                      ORDER BY v.effective_from DESC LIMIT 1) v ON TRUE
                  LEFT JOIN LATERAL (SELECT p.company_id FROM staff_profiles p
                                      WHERE p.user_id = c.user_id AND p.delete_status <> 'approved'
                                      ORDER BY p.created_at DESC, p.id LIMIT 1) p ON TRUE
                  LEFT JOIN LATERAL (SELECT b.operation_entity_id FROM business_entity_bindings b
                                      WHERE b.merchant_id = m.id AND b.status = 'active'
                                      ORDER BY b.created_at DESC, b.id LIMIT 1) bb ON TRUE
                 WHERE c.source_type = 'settlement_retro' AND c.month = :period AND c.amount_cent <> 0
                   AND COALESCE(ob.payer, v.payer_company_id, p.company_id) IN (COALESCE(bb.operation_entity_id, m.business_entity_id), %s)
                   AND NOT EXISTS (SELECT 1 FROM ar_ap_items d WHERE d.source_type = 'dispatch_commission_transfer' AND d.source_id = ob.scr_id)
                   AND NOT EXISTS (SELECT 1 FROM ar_ap_item_sources x WHERE x.source_type = 'staff_commission_ledger' AND x.source_id = c.id
                                    AND starts_with(x.id, 'arap_src_rx_'))""".formatted(RETRO_ORIGIN_BAR.formatted("c"), JdbcStaffRepository.BAR_SETTLEMENT_COMPANY)
                + lockNotExists("m.id")
                + "\n                ON CONFLICT (id) DO NOTHING", params);
        // EC-R3（EC-Q5、EC-Q5c）：执行时已离职结算完、整笔直接记应收的（来源 arap_src_rx_）在挂应收当月记原单酒吧单独一行；派驻那部分不记。
        statements += jdbcTemplate.update("""
                INSERT INTO merchant_expense_entries (
                    id, merchant_id, period, expense_type, amount_cent, source, source_ref,
                    note, operator_user_id, created_at
                )
                SELECT 'mex_aer_' || src.id, m.id, :period, 'labor', -src.amount_cent, 'auto_payroll', src.id,
                       l.note || '（离职员工应收单 ' || i.item_no || '）', :operator, :created_at
                  FROM ar_ap_item_sources src
                  JOIN staff_commission_ledger l ON src.source_type = 'staff_commission_ledger' AND l.id = src.source_id
                  JOIN ar_ap_items i ON i.id = src.ar_ap_item_id AND i.source_type = 'staff_retro_recovery'
                  JOIN staff_payroll_statements s ON s.id = split_part(i.source_id, ':', 1)
                %s
                  JOIN merchants m ON m.id = ob.merchant_id
                  LEFT JOIN LATERAL (SELECT b.operation_entity_id FROM business_entity_bindings b
                                      WHERE b.merchant_id = m.id AND b.status = 'active'
                                      ORDER BY b.created_at DESC, b.id LIMIT 1) bb ON TRUE
                 WHERE i.accounting_period = :period AND starts_with(src.id, 'arap_src_rx_')
                   AND s.payer_company_id IN (COALESCE(bb.operation_entity_id, m.business_entity_id), %s)
                   AND NOT EXISTS (SELECT 1 FROM ar_ap_items d WHERE d.source_type = 'dispatch_commission_transfer' AND d.source_id = ob.scr_id)"""
                .formatted(RETRO_ORIGIN_BAR.formatted("l"), JdbcStaffRepository.BAR_SETTLEMENT_COMPANY)
                + lockNotExists("m.id")
                + "\n                ON CONFLICT (id) DO NOTHING", params);
        // 第 1017 条：在同公司派驻清单里的记促成订单那家店（同 mex_ads_），没派驻的记当初那张工资单的店（经营公司就是当时的发薪公司，同 mex_apy_）。
        statements += jdbcTemplate.update("""
                INSERT INTO merchant_expense_entries (
                    id, merchant_id, period, expense_type, amount_cent, source, source_ref,
                    note, operator_user_id, created_at
                )
                SELECT 'mex_abr_' || src.id, m.id, :period, 'labor', -src.amount_cent, 'auto_payroll', src.id,
                       '离职员工卡座提成追收（离职员工应收单 ' || i.item_no || '）', :operator, :created_at
                %1$s
                  JOIN bar_commission_calculations c ON c.id = src.source_id
                  JOIN bar_bills b ON b.id = c.bill_id
                  JOIN merchants m ON m.id = CASE WHEN src.id IN (%2$s) THEN COALESCE(b.merchant_id, b.bar_id) ELSE s.merchant_id END
                  LEFT JOIN LATERAL (SELECT b.operation_entity_id FROM business_entity_bindings b
                                      WHERE b.merchant_id = m.id AND b.status = 'active'
                                      ORDER BY b.created_at DESC, b.id LIMIT 1) bb ON TRUE
                 WHERE (src.id IN (%2$s) OR (src.id NOT IN (%3$s) AND s.payer_company_id = COALESCE(bb.operation_entity_id, m.business_entity_id)))"""
                .formatted(CHASED_COMMISSIONS, sameCompanyLines.isEmpty() ? "''" : ":same_company_lines", dispatchedLines.isEmpty() ? "''" : ":dispatched_lines")
                + lockNotExists("m.id")
                + "\n                ON CONFLICT (id) DO NOTHING", params);
        // EC-R10 五（2026-12-03 EC-Q5a「把 200 元加回甲酒吧确认当月的人工」、EC-Q5a-6「撤销当月人工再减回」）：只给在酒吧人工里确有减项（mex_arr_／mex_aer_）的台账行
        // 加回，店取那条减项的店；撤销只减回本记录真加回过的。两句分开执行：同一条语句里的子查询看不到本句刚插的 mex_aru_。
        statements += jdbcTemplate.update("""
                INSERT INTO merchant_expense_entries (
                    id, merchant_id, period, expense_type, amount_cent, source, source_ref,
                    note, operator_user_id, created_at
                )
                SELECT 'mex_aru_' || u.id, e.merchant_id, :period, 'labor', u.amount_cent, 'auto_payroll', u.id,
                       '离职员工提成追收转坏账，加回人工（离职员工应收单 ' || r.item_no || '）', :operator, :created_at
                  FROM staff_retro_bad_debts b JOIN ar_ap_items i ON i.id = b.reversal_item_id AND i.accounting_period = :period
                  JOIN ar_ap_item_sources u ON u.ar_ap_item_id = b.reversal_item_id AND u.source_type = 'staff_retro_uncollectible'
                  JOIN ar_ap_item_sources x ON x.source_type = 'staff_commission_ledger' AND x.source_id = u.source_id
                       AND (starts_with(x.id, 'arap_src_rr_') OR starts_with(x.id, 'arap_src_rx_'))
                  JOIN ar_ap_items r ON r.id = x.ar_ap_item_id
                  JOIN merchant_expense_entries e ON e.id IN ('mex_arr_' || u.source_id, 'mex_aer_' || x.id)
                 WHERE TRUE"""
                + lockNotExists("e.merchant_id")
                + "\n                ON CONFLICT (id) DO NOTHING", params);
        statements += jdbcTemplate.update("""
                INSERT INTO merchant_expense_entries (
                    id, merchant_id, period, expense_type, amount_cent, source, source_ref,
                    note, operator_user_id, created_at
                )
                SELECT 'mex_arv_' || u.id, e.merchant_id, :period, 'labor', -u.amount_cent, 'auto_payroll', 'rv_' || u.id,
                       '离职员工提成追收撤销转坏账，减回人工（离职员工应收单 ' || r.item_no || '）', :operator, :created_at
                  FROM staff_retro_bad_debts b JOIN ar_ap_items v ON v.id = b.revoke_item_id AND v.accounting_period = :period
                  JOIN ar_ap_item_sources u ON u.ar_ap_item_id = b.reversal_item_id AND u.source_type = 'staff_retro_uncollectible'
                  JOIN ar_ap_item_sources x ON x.source_type = 'staff_commission_ledger' AND x.source_id = u.source_id
                       AND (starts_with(x.id, 'arap_src_rr_') OR starts_with(x.id, 'arap_src_rx_'))
                  JOIN ar_ap_items r ON r.id = x.ar_ap_item_id
                  JOIN merchant_expense_entries e ON e.id IN ('mex_arr_' || u.source_id, 'mex_aer_' || x.id)
                 WHERE EXISTS (SELECT 1 FROM merchant_expense_entries a WHERE a.id = 'mex_aru_' || u.id)"""
                + lockNotExists("e.merchant_id")
                + "\n                ON CONFLICT (id) DO NOTHING", params);
        return statements;
    }

    /**
     * 金额漂移报告：上游（ar_ap_items 锁定后补录审批可原地改 amount_cent）改账后，快照式挂接不自动追改。
     * 本查询对该期每个 auto 挂接行，算台账净额 = 原行 + 指向它的红字冲销行合计，与上游当前金额比对，
     * 不等则列入清单（处置 SOP：红字冲销旧行 + 手工录入修正额）。上游表按行 id 前缀区分
     * （mex_ap_=property_fee_bills，其余=ar_ap_items；ar_ap_items 应付按负额比，同 attachContractRent 的红字分录，155-R2）。
     * auto_payroll（210-R1）不比：工资单定格后不改，提成拨付与作废冲回各为独立单据。
     * auto_route_fee（511-R1）不比：没有单张上游单据，重跑即按现状补差。退款冲减行（第 1201 条）不比：来源单号是退款，不是应收。
     */
    @Override
    public List<MerchantExpenseDriftRecord> listAutoDrift(String period) {
        return jdbcTemplate.query("""
                SELECT base.id AS entry_id, base.merchant_id, base.source, base.source_ref,
                       base.net_cent,
                       COALESCE(CASE WHEN base.id LIKE 'mex\\_ap\\_%' THEN pb.amount_cent ELSE CASE WHEN ar.direction = 'payable' THEN -ar.amount_cent ELSE ar.amount_cent END END, 0)
                           AS upstream_cent
                  FROM (
                        SELECT e.id, e.merchant_id, e.source, e.source_ref,
                               e.amount_cent + COALESCE(rv.sum_cent, 0) AS net_cent
                          FROM merchant_expense_entries e
                          LEFT JOIN (SELECT source_ref, SUM(amount_cent) AS sum_cent
                                       FROM merchant_expense_entries
                                      WHERE source = 'manual' AND source_ref IS NOT NULL
                                      GROUP BY source_ref) rv ON rv.source_ref = e.id
                         WHERE e.period = :period AND e.source NOT IN ('manual', 'auto_payroll', 'auto_route_fee')
                           AND NOT starts_with(e.id, 'mex_rfd_')
                       ) base
                  LEFT JOIN ar_ap_items ar ON ar.id = base.source_ref
                  LEFT JOIN property_fee_bills pb ON pb.id = base.source_ref
                 WHERE base.net_cent <> COALESCE(
                        CASE WHEN base.id LIKE 'mex\\_ap\\_%' THEN pb.amount_cent ELSE CASE WHEN ar.direction = 'payable' THEN -ar.amount_cent ELSE ar.amount_cent END END, 0)
                 ORDER BY base.id
                """,
                new MapSqlParameterSource("period", period),
                (rs, n) -> new MerchantExpenseDriftRecord(
                        rs.getString("entry_id"), rs.getString("merchant_id"), rs.getString("source"),
                        rs.getString("source_ref"), rs.getLong("net_cent"), rs.getLong("upstream_cent")));
    }

    private MerchantExpenseEntryRecord mapEntry(ResultSet rs, int n) throws SQLException {
        return new MerchantExpenseEntryRecord(
                rs.getString("id"),
                rs.getString("merchant_id"),
                rs.getString("period"),
                rs.getString("expense_type"),
                rs.getLong("amount_cent"),
                rs.getString("source"),
                rs.getString("source_ref"),
                rs.getString("note"),
                rs.getString("operator_user_id"),
                nullableInstant(rs, "created_at"),
                rs.getString("dispatch_record_id"),
                rs.getString("dispatch_cost_kind"));
    }
}
