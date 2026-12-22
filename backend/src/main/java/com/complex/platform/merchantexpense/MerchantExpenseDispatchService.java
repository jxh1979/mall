package com.complex.platform.merchantexpense;

// 文件版本：V0.01

import static com.complex.platform.common.Strings.requireText;
import static com.complex.platform.common.Strings.trimToNull;

import com.complex.platform.access.AuditDataWindow;
import com.complex.platform.access.AuthorizationService;
import com.complex.platform.access.MerchantDataReadScope;
import com.complex.platform.access.staff.StaffDispatchDirectory;
import com.complex.platform.access.staff.StaffDispatchDirectory.StaffDispatchOption;
import com.complex.platform.evidence.AuditedOperation;
import com.complex.platform.evidence.AuditedOperationExecutor;
import java.sql.Date;
import java.sql.Types;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;

/**
 * 第十八批 EY 段第 785 条 785-R2（BSM「派驻人员的成本与报酬」：「每一名派驻人员的所属主体、派驻酒吧、派驻起止时间，以及……由酒吧承担并拨付的各项金额，
 * 均须分别记录、可分别统计，不得只保存合并后的净额。」）：派驻人员非报酬费用按派驻登记逐人统计，与录入时的派驻人员选项。
 * 785-R3：从本店库存领出的（成本已进出库成本，不在费用台账）另成一行、不合并；那一行是成本价，按 inventory.cost.view 及其可触及范围给（PGM:660，
 * 写法同 463-R5），看不到的留空，费用台账那一行任何人看到的都一样。
 */
@Service
public class MerchantExpenseDispatchService {

    private static final String BUSINESS_TYPE = "merchant_expense_entry";
    private static final String COST_PERM = "inventory.cost.view";

    /**
     * 一条派驻登记在一个来源（costSource）下的合计，已减去红字冲销。merchant_expense＝费用台账，五个金额必有值、unpricedCount 为 0；
     * stock_issue＝从库存领出，没有成本权限或全部未录进价时金额为空，unpricedCount 为未录进价的登记笔数。
     */
    public record DispatchCostRow(String dispatchRecordId, String userId, String staffLabel, String companyId, String companyName,
            String merchantId, String merchantName, LocalDate startDate, LocalDate endDate, String costSource,
            Long uniformCent, Long trainingCent, Long suppliesCent, Long otherCent, Long totalCent, long unpricedCount) {
    }

    private final NamedParameterJdbcTemplate jdbc;
    private final AuthorizationService authorizationService;
    private final AuditedOperationExecutor operations;
    private final MerchantDataReadScope readScope;
    private final StaffDispatchDirectory directory;

    public MerchantExpenseDispatchService(NamedParameterJdbcTemplate jdbc, AuthorizationService authorizationService,
            AuditedOperationExecutor operations, MerchantDataReadScope readScope, StaffDispatchDirectory directory) {
        this.jdbc = jdbc;
        this.authorizationService = authorizationService;
        this.operations = operations;
        this.readScope = readScope;
        this.directory = directory;
    }

    /** 逐人统计：period 为空表示全部月份；净额为 0（已冲销）的行照样返回，供台账行对出人名。 */
    public List<DispatchCostRow> costs(String period, String merchantId) {
        authorizationService.requirePermission(MerchantExpenseService.VIEW_PERM);
        String requested = trimToNull(period);
        return operations.readSingle(
                AuditedOperation.of("merchant_expense.dispatch_costs_viewed", "merchant_expense.dispatch_costs_view_failed",
                        MerchantExpenseService.VIEW_PERM, BUSINESS_TYPE),
                () -> {
                    String month = requested == null ? null : MerchantExpenseService.requirePeriod(requested);
                    MerchantDataReadScope.Read read = readScope.forReach(MerchantExpenseService.VIEW_PERM);
                    if (read.merchantIds() != null && read.merchantIds().isEmpty()) {
                        return List.<DispatchCostRow>of();
                    }
                    MerchantDataReadScope.Read cost = authorizationService.currentActorHasPermission(COST_PERM) ? readScope.forReach(COST_PERM) : null;
                    List<Map<String, Object>> rows = jdbc.queryForList("SELECT d.id, d.user_id, d.company_id, b.entity_name, d.merchant_id,"
                            + " m.merchant_name, d.start_date, d.end_date, e.cost_source, COUNT(*) FILTER (WHERE e.amount_cent IS NULL) AS unpriced,"
                            + kindSum("uniform") + kindSum("training") + kindSum("supplies") + kindSum("other")
                            + " CAST(SUM(e.amount_cent) AS BIGINT) AS total"
                            + """
                             FROM (SELECT dispatch_record_id, merchant_id, period, 'merchant_expense' AS cost_source,
                                          dispatch_cost_kind AS cost_kind, amount_cent
                                     FROM merchant_expense_entries WHERE dispatch_record_id IS NOT NULL
                                   UNION ALL
                                   SELECT dispatch_record_id, merchant_id, period, 'stock_issue', cost_kind, amount_cent
                                     FROM staff_dispatch_stock_costs WHERE voided_at IS NULL) e
                             JOIN staff_dispatch_records d ON d.id = e.dispatch_record_id
                             LEFT JOIN business_entities b ON b.id = d.company_id
                             LEFT JOIN merchants m ON m.id = d.merchant_id
                            WHERE (:merchant_id IS NULL OR e.merchant_id = :merchant_id) AND (:period IS NULL OR e.period = :period)
                            """
                            + (read.merchantIds() == null ? "" : " AND e.merchant_id IN (:merchant_ids)")
                            + AuditDataWindow.andMonth("e.period")
                            + " GROUP BY d.id, b.entity_name, m.merchant_name, e.cost_source"
                            + " ORDER BY m.merchant_name, d.start_date, d.user_id, e.cost_source, d.id",
                            new MapSqlParameterSource()
                                    .addValue("merchant_id", read.merchantFilter(merchantId), Types.VARCHAR)
                                    .addValue("period", month, Types.VARCHAR)
                                    .addValue("merchant_ids", read.merchantIds()));
                    Map<String, String> labels = directory.labels(rows.stream().map(row -> (String) row.get("user_id")).toList());
                    return rows.stream().map(row -> view(row, labels, cost)).toList();
                },
                result -> "period:" + (requested == null ? "all" : requested));
    }

    /** 录入时可选的派驻人员：该店全部派驻登记，含已结束的（不卡派驻起止，费用按实际发生的月份录）。 */
    public List<StaffDispatchOption> options(String merchantId) {
        authorizationService.requirePermission(MerchantExpenseService.MANAGE_PERM);
        return operations.readSingle(
                AuditedOperation.of("merchant_expense.dispatch_options_viewed", "merchant_expense.dispatch_options_view_failed",
                        MerchantExpenseService.MANAGE_PERM, BUSINESS_TYPE),
                () -> {
                    MerchantDataReadScope.Read scope = readScope.forWrite(MerchantExpenseService.MANAGE_PERM);
                    String id = requireText(merchantId, "merchant_id");
                    readScope.requireReadable(scope, id);
                    return directory.options(id);
                },
                result -> "merchant:" + merchantId);
    }

    /** 一种费用的合计：没有这种的为 0；有这种但全部未录进价的为空，不当 0 冒充有价。 */
    private static String kindSum(String kind) {
        String filter = " FILTER (WHERE e.cost_kind = '" + kind + "')";
        return " CASE WHEN COUNT(*)" + filter + " = 0 THEN 0 ELSE CAST(SUM(e.amount_cent)" + filter + " AS BIGINT) END AS " + kind + ",";
    }

    private static DispatchCostRow view(Map<String, Object> row, Map<String, String> labels, MerchantDataReadScope.Read cost) {
        String userId = (String) row.get("user_id");
        String merchantId = (String) row.get("merchant_id");
        String source = (String) row.get("cost_source");
        boolean priced = "merchant_expense".equals(source) || (cost != null && cost.covers(merchantId));
        Date end = (Date) row.get("end_date");
        return new DispatchCostRow((String) row.get("id"), userId, labels.get(userId), (String) row.get("company_id"),
                (String) row.get("entity_name"), merchantId, (String) row.get("merchant_name"),
                ((Date) row.get("start_date")).toLocalDate(), end == null ? null : end.toLocalDate(), source,
                priced ? (Long) row.get("uniform") : null, priced ? (Long) row.get("training") : null,
                priced ? (Long) row.get("supplies") : null, priced ? (Long) row.get("other") : null,
                priced ? (Long) row.get("total") : null, (Long) row.get("unpriced"));
    }
}
