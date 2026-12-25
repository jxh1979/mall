package com.complex.platform.finance;

// 文件版本：V0.03

import static com.complex.platform.common.jdbc.JdbcTimestamps.nullableInstant;

import com.complex.platform.access.AuthorizationService;
import com.complex.platform.common.BusinessDayResolver;
import com.complex.platform.common.LocalZone;
import com.complex.platform.common.Strings;
import com.complex.platform.common.api.ApiException;
import com.complex.platform.evidence.AuditDisplayNames;
import com.complex.platform.evidence.AuditedOperation;
import com.complex.platform.evidence.AuditedOperationExecutor;
import com.complex.platform.inventory.HighValueThresholdPort;
import com.complex.platform.ticketing.TicketOrderService;
import java.sql.Timestamp;
import java.time.DateTimeException;
import java.time.Instant;
import java.time.LocalDate;
import java.time.YearMonth;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * 第十八批 ET 段第 753 条 753-R2、753-R3 封账四流逐类核对（BSM:1804「封账时对本期实际发生的每一类业务逐项核对，缺少生效配置、缺任一项核对结果或差异未清的，
 * 一律不得封账」；BSM:2036）。
 * <ul>
 *   <li>本期发生了哪几类由系统按来源判（{@link #occurred}），财务不能手工勾「没发生」；核对项与方法取办理当天生效的配置（{@link FinanceFourFlowConfigService}）。</li>
 *   <li>结果按综合体＋月份各填各的，只有核对通过、差异未清两种；配置改了哪一项只重核哪一项；已封账月份只读，按当时存下的名称与方法显示。</li>
 * </ul>
 */
@Service
public class FinanceFourFlowCheckService {

    static final String OBJECT = "finance_four_flow_check";
    private static final String EXECUTE = "finance.period_close.execute";
    private static final String EVENT = "finance.four_flow_check.";
    private static final String PASSED = "passed";
    private static final String DIFFERENCE = "difference";
    private static final String OF_MONTH = " FROM finance_four_flow_checks WHERE project_id = :project AND period_month = :month";

    /** 一个核对项与它的结果；还没有有效结果时 result 及其后各列为空。 */
    public record SheetItem(int itemNo, String name, String method, String result, String note, String checkedBy, String checkedByName,
                            Instant checkedAt) {
    }

    public record SheetType(String type, String typeLabel, List<SheetItem> items) {
    }

    /** 核对单：missingConfig 为本期发生、但没有生效配置的业务类型中文名。 */
    public record Sheet(String projectId, String periodMonth, boolean closed, List<String> missingConfig, List<SheetType> types) {
    }

    /** name、method 是财务在核对单上看到的，只用来比对，存的是现行配置。 */
    public record ItemResult(Integer itemNo, String name, String method, String result, String note) {
    }

    /** 一次提交一类业务的 1 到 4 项结果。 */
    public record SaveRequest(String idempotencyKey, String projectId, String periodMonth, String type, List<ItemResult> results) {
    }

    private final NamedParameterJdbcTemplate jdbc;
    private final FinanceService finance;
    private final FinanceRepository repository;
    private final FinanceFourFlowConfigService configs;
    private final BusinessDayResolver businessDays;
    private final HighValueThresholdPort highValueThresholds;
    private final AuthorizationService auth;
    private final AuditedOperationExecutor operations;
    private final AuditDisplayNames displayNames;

    public FinanceFourFlowCheckService(NamedParameterJdbcTemplate jdbc, FinanceService finance, FinanceRepository repository,
                                       FinanceFourFlowConfigService configs, BusinessDayResolver businessDays,
                                       HighValueThresholdPort highValueThresholds, AuthorizationService auth, AuditedOperationExecutor operations,
                                       AuditDisplayNames displayNames) {
        this.jdbc = jdbc;
        this.finance = finance;
        this.repository = repository;
        this.configs = configs;
        this.businessDays = businessDays;
        this.highValueThresholds = highValueThresholds;
        this.auth = auth;
        this.operations = operations;
        this.displayNames = displayNames;
    }

    public Sheet sheet(String projectId, String periodMonth) {
        String project = scoped(projectId);
        return operations.readSingle(AuditedOperation.of(EVENT + "viewed", EVENT + "view_failed", EXECUTE, OBJECT),
                () -> load(project, month(periodMonth)), FinanceFourFlowCheckService::businessId);
    }

    /** 保存一类业务的核对结果：数据都已最终、未封账才能填（ENUM:190）；名称与方法取当天生效的配置，前一次的结果由审计可查。 */
    @Transactional
    public Sheet save(SaveRequest r) {
        if (r == null) {
            throw invalid("请求内容不能为空");
        }
        String project = scoped(r.projectId());
        Map<String, Object> detail = new HashMap<>();
        detail.put("type_label", label(r.type()));
        detail.put("results", r.results());
        return operations.executeWrite("saveFinanceFourFlowChecks", r.idempotencyKey(), r, Sheet.class,
                AuditedOperation.of(EVENT + "saved", EVENT + "save_failed", EXECUTE, OBJECT), () -> {
                    YearMonth month = month(r.periodMonth());
                    lock(project, month);
                    if (repository.periodCloseExists(project, month.atDay(1))) {
                        throw ApiException.conflict("PERIOD_ALREADY_CLOSED", "该综合体该月已封账，不能再填核对结果");
                    }
                    refuse("PERIOD_CLOSE_DATA_NOT_FINAL", "以下营业日数据尚未标记为最终，不能核对：", finance.nonFinalDaysAllUnits(project,
                            month.atDay(1), month.atEndOfMonth(), FinanceService.FINAL_MARK_CATEGORIES.keySet()));
                    if (!occurred(project, month).contains(r.type())) {
                        throw invalid("该业务类型本月没有发生，不需要核对");
                    }
                    List<FinanceFourFlowConfigService.Item> items = config().get(r.type());
                    if (items == null) {
                        throw invalid("「" + label(r.type()) + "」还没有已生效的四流核对配置，不能核对");
                    }
                    upsert(project, month, r.type(), items, r.results());
                    return load(project, month);
                }, FinanceFourFlowCheckService::businessId, detail);
    }

    /** 封账前逐类核对，由 {@link FinanceService#closePeriod} 在封账事务里调。低价值对账差异不拦（ENUM:191 带账进入下期）。 */
    void requireCleared(String project, YearMonth month) {
        lock(project, month);
        Sheet sheet = load(project, month);
        refuse("PERIOD_CLOSE_FOUR_FLOW_CONFIG_MISSING", "以下本期发生的业务类型没有已生效的四流核对配置，不能封账：", sheet.missingConfig());
        refuse("PERIOD_CLOSE_FOUR_FLOW_RESULT_MISSING", "以下四流核对项还没有核对结果，不能封账：", itemsWith(sheet, null));
        refuse("PERIOD_CLOSE_FOUR_FLOW_DIFFERENCE_OPEN", "以下四流核对项差异未清，不能封账：", itemsWith(sheet, DIFFERENCE));
        // 日结锁定之后仍能登记高价值差异（渠道对账单次日才到），封账时再查一遍，口径同日结闸。
        // shortcut: 逐单位逐日查一次；一个综合体酒吧数到几十家时改成一条按月的 SQL。
        Long threshold = highValueThresholds.findHighValueThresholdCent();
        refuse("PERIOD_CLOSE_FOUR_FLOW_DIFFERENCE_OPEN", "以下营业日有未关闭的高价值对账差异，不能封账：",
                repository.listFinalMarkUnits().stream().filter(unit -> project.equals(unit.project()))
                        .flatMap(unit -> month.atDay(1).datesUntil(month.plusMonths(1).atDay(1))
                                .filter(day -> repository.openHighValueReconciliationDifferenceExists(day, unit.bar() == null ? "project" : "bar",
                                        unit.id(), threshold))
                                .map(day -> day + " " + unit.name()))
                        .toList());
    }

    /**
     * 本期发生了哪几类业务（按 {@link FinanceFourFlowConfigService#TYPES} 的次序）：当月日结汇总里有金额、退款或笔数的来源；当月通用卡充值；当月落账的台账来源。
     * 商户级卡平台不代收，不算（BSM:833）。台账行没写综合体的先按商户、往来商户、来源单反查；仍没有归属的平台级往来，各综合体都算发生（161-R3、规矩 43）。
     * 停车费与停车抵免券购买的内部核算行来源编号是付款单号，按付款单反查；线上售票同样记付款单号，订单号在来源明细里（1123-R1）。
     * 台账里通用卡线上充值行不带综合体，已按充值流水算，不重复判。分红留存释放只改原台账行的来源、不落新行：那一行算当初的留存，释放按释放时刻算。
     */
    private List<String> occurred(String project, YearMonth month) {
        List<String> order = new ArrayList<>(FinanceFourFlowConfigService.TYPES.keySet());
        return jdbc.queryForList("""
                SELECT s.source_stream
                  FROM finance_daily_close_summaries s
                  JOIN finance_daily_closes c ON c.id = s.daily_close_id
                 WHERE c.business_date BETWEEN :first AND :last
                   AND s.source_stream <> 'low_value_difference'
                   AND (s.amount_cent <> 0 OR s.refund_cent <> 0 OR s.order_count <> 0)
                   AND CASE WHEN c.scope_type = 'project' THEN c.scope_id
                            ELSE (SELECT m.project_id FROM merchants m WHERE m.id = c.scope_id) END = :project
                UNION
                SELECT 'stored_value_topup'
                  FROM customer_stored_value_transactions t
                  JOIN customer_stored_value_accounts a ON a.id = t.account_id
                 WHERE t.txn_type = 'topup' AND a.merchant_id IS NULL AND a.project_id = :project
                   AND t.created_at >= :from AND t.created_at < :to
                UNION
                SELECT 'dividend_reserve_released'
                  FROM dividend_reserve_releases r
                  JOIN merchants m ON m.id = r.merchant_id
                 WHERE m.project_id = :project AND r.released_at >= :from AND r.released_at < :to
                UNION
                SELECT CASE WHEN i.source_type = 'ticket_order' AND o.sales_channel IN (:official) THEN 'official_ticket'
                            WHEN i.source_type = 'ticket_order' THEN 'channel_ticket'
                            WHEN i.source_type = 'contract_property_fee' THEN 'property_fee'
                            WHEN i.source_type = 'dividend_reserve_released' THEN 'dividend_reserve_withheld'
                            ELSE COALESCE(i.source_type, 'manual') END
                  FROM ar_ap_items i
                  LEFT JOIN merchants m ON m.id = i.merchant_id
                  LEFT JOIN merchants cp ON cp.id = i.counterparty_id
                  LEFT JOIN partner_voucher_redemptions pv ON i.source_type = 'partner_voucher' AND pv.id = i.source_id
                  LEFT JOIN issued_entitlements e ON e.id = pv.issued_entitlement_id
                  LEFT JOIN ar_ap_item_sources src ON i.source_type = 'ticket_order' AND src.ar_ap_item_id = i.id AND src.source_type = 'ticket_order'
                  LEFT JOIN ticket_orders o ON o.id = CASE WHEN i.source_type = 'ticket_order' THEN COALESCE(src.source_id, i.source_id) ELSE e.order_id END
                  LEFT JOIN parking_payments p ON i.source_type = 'parking_fee' AND p.payment_intent_id = i.source_id
                  LEFT JOIN parking_voucher_orders vo ON i.source_type = 'parking_voucher' AND vo.payment_intent_id = i.source_id
                  LEFT JOIN service_orders so ON i.source_type = 'service_order' AND so.id = i.source_id
                  LEFT JOIN merchants sb ON sb.id = so.bar_id
                 WHERE i.created_at >= :from AND i.created_at < :to
                   AND (i.source_type IS DISTINCT FROM 'stored_value_topup' OR i.project_id IS NOT NULL)
                   AND COALESCE(i.project_id, m.project_id, cp.project_id, o.project_id, p.project_id, vo.project_id, so.project_id, sb.project_id,
                                :project) = :project
                """, new MapSqlParameterSource().addValue("project", project)
                .addValue("first", month.atDay(1)).addValue("last", month.atEndOfMonth())
                .addValue("from", Timestamp.from(businessDays.start(project, null, month.atDay(1))))
                .addValue("to", Timestamp.from(businessDays.end(project, null, month.atEndOfMonth())))
                .addValue("official", TicketOrderService.OFFICIAL_SALES_CHANNELS), String.class)
                .stream().sorted(Comparator.comparing(order::indexOf)).toList();
    }

    private Sheet load(String project, YearMonth month) {
        Map<String, List<SheetItem>> saved = saved(project, month);
        if (repository.periodCloseExists(project, month.atDay(1))) {
            return new Sheet(project, month.toString(), true, List.of(), FinanceFourFlowConfigService.TYPES.keySet().stream().filter(saved::containsKey)
                    .map(type -> new SheetType(type, label(type), saved.get(type))).toList());
        }
        Map<String, List<FinanceFourFlowConfigService.Item>> config = config();
        List<String> occurred = occurred(project, month);
        return new Sheet(project, month.toString(), false, occurred.stream().filter(type -> !config.containsKey(type)).map(FinanceFourFlowCheckService::label).toList(),
                occurred.stream().filter(config::containsKey)
                        .map(type -> new SheetType(type, label(type), merged(config.get(type), saved.getOrDefault(type, List.of())))).toList());
    }

    /** 已存结果只有名称与方法都和现行配置同一项次一致才算有效，否则按没填返回。 */
    private static List<SheetItem> merged(List<FinanceFourFlowConfigService.Item> config, List<SheetItem> saved) {
        return IntStream.rangeClosed(1, config.size()).mapToObj(no -> {
            FinanceFourFlowConfigService.Item item = config.get(no - 1);
            return saved.stream().filter(row -> row.itemNo() == no && row.name().equals(item.name()) && row.method().equals(item.method())).findFirst()
                    .orElseGet(() -> new SheetItem(no, item.name(), item.method(), null, null, null, null, null));
        }).toList();
    }

    private Map<String, List<SheetItem>> saved(String project, YearMonth month) {
        Map<String, Object> params = Map.of("project", project, "month", month.atDay(1));
        Map<String, String> names = displayNames.staffNames(jdbc.queryForList("SELECT DISTINCT checked_by" + OF_MONTH, params, String.class));
        Map<String, List<SheetItem>> rows = new HashMap<>();
        jdbc.query("SELECT *" + OF_MONTH + " ORDER BY item_no", params, rs -> {
            rows.computeIfAbsent(rs.getString("type_key"), type -> new ArrayList<>()).add(new SheetItem(rs.getInt("item_no"), rs.getString("item_name"),
                    rs.getString("method"), rs.getString("result"), rs.getString("note"), rs.getString("checked_by"), names.get(rs.getString("checked_by")),
                    nullableInstant(rs, "checked_at")));
        });
        return rows;
    }

    private void upsert(String project, YearMonth month, String type, List<FinanceFourFlowConfigService.Item> items, List<ItemResult> results) {
        if (results == null || results.isEmpty()) {
            throw invalid("请至少填写一项核对结果");
        }
        Set<Integer> seen = new HashSet<>();
        for (ItemResult r : results) {
            if (r == null || r.itemNo() == null || r.itemNo() < 1 || r.itemNo() > items.size() || !seen.add(r.itemNo())) {
                throw invalid("核对项次须为 1 到 4，且不能重复");
            }
            FinanceFourFlowConfigService.Item item = items.get(r.itemNo() - 1);
            if (!item.equals(new FinanceFourFlowConfigService.Item(r.name(), r.method()))) {
                throw ApiException.conflict("PERIOD_CLOSE_FOUR_FLOW_ITEM_CHANGED", "核对项或核对方法已更新，请重新打开核对单后再核对");
            }
            String note = Strings.trimToNull(r.note());
            if (!PASSED.equals(r.result()) && !DIFFERENCE.equals(r.result())) {
                throw invalid("「" + item.name() + "」的核对结果只能是核对通过或差异未清");
            }
            if (note == null && DIFFERENCE.equals(r.result())) {
                throw invalid("「" + item.name() + "」差异未清，请填写说明");
            }
            if (note != null && note.length() > 500) {
                throw invalid("「" + item.name() + "」的说明不能超过 500 字");
            }
            jdbc.update("INSERT INTO finance_four_flow_checks (project_id, period_month, type_key, item_no, item_name, method, result, note, checked_by,"
                            + " checked_at) VALUES (:project, :month, :type, :no, :name, :method, :result, :note, :by, clock_timestamp())"
                            + " ON CONFLICT (project_id, period_month, type_key, item_no) DO UPDATE SET item_name = EXCLUDED.item_name,"
                            + " method = EXCLUDED.method, result = EXCLUDED.result, note = EXCLUDED.note, checked_by = EXCLUDED.checked_by,"
                            + " checked_at = EXCLUDED.checked_at",
                    new MapSqlParameterSource().addValue("project", project).addValue("month", month.atDay(1)).addValue("type", type)
                            .addValue("no", r.itemNo()).addValue("name", item.name()).addValue("method", item.method())
                            .addValue("result", r.result()).addValue("note", note).addValue("by", auth.currentActor().id()));
        }
    }

    /** 今天生效的配置：业务类型键 → 四项。 */
    private Map<String, List<FinanceFourFlowConfigService.Item>> config() {
        FinanceFourFlowConfigService.Version current = configs.current(LocalDate.now(LocalZone.ID));
        return current == null ? Map.of() : current.types().stream().collect(Collectors.toMap(FinanceFourFlowConfigService.TypeView::type,
                FinanceFourFlowConfigService.TypeView::items));
    }

    /** 填结果与封账互斥，防止一边封账一边把结果改成差异未清。 */
    private void lock(String project, YearMonth month) {
        jdbc.query("SELECT pg_advisory_xact_lock(hashtextextended(:key, 0))", Map.of("key", "period-close:" + project + ":" + month), rs -> { });
    }

    /** 范围闸同封账（商户账号 403，综合体须在可触及范围内），放在幂等之前。 */
    private String scoped(String projectId) {
        String project = Strings.requireText(projectId, "project_id");
        finance.requireDailyCloseScope("project", project, EXECUTE, "封账核对");
        return project;
    }

    private static List<String> itemsWith(Sheet sheet, String result) {
        return sheet.types().stream().flatMap(type -> type.items().stream().filter(item -> Objects.equals(result, item.result()))
                .map(item -> type.typeLabel() + "：" + item.name())).toList();
    }

    private static void refuse(String code, String message, List<String> lines) {
        if (!lines.isEmpty()) {
            throw ApiException.conflict(code, message + FinanceService.describeNonFinalDays(lines));
        }
    }

    private static String label(String type) {
        return FinanceFourFlowConfigService.TYPES.getOrDefault(type, FinanceService.sourceTypeLabel(type));
    }

    private static String businessId(Object sheet) {
        return ((Sheet) sheet).projectId() + ":" + ((Sheet) sheet).periodMonth();
    }

    private static YearMonth month(String periodMonth) {
        try {
            return YearMonth.parse(Strings.requireText(periodMonth, "period_month"));
        } catch (DateTimeException exception) {
            throw invalid("月份格式不正确，应为 YYYY-MM");
        }
    }

    private static ApiException invalid(String message) {
        return ApiException.badRequest("VALIDATION_FAILED", message);
    }
}
