package com.complex.platform.access.staff;

// 文件版本：V0.01

import com.complex.platform.evidence.AuditDisplayNames;
import java.sql.Date;
import java.time.LocalDate;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Component;

/**
 * 第十八批 EY 段第 785 条：一家店的派驻人员选项与「姓名（账号）」写法（规矩 40），费用台账录入与库存领用登记共用。含已结束的派驻——服装常在到岗前买、
 * 培训账单常在派驻结束后才到。本类不判权限，由调用方先过范围闸。
 */
@Component
public class StaffDispatchDirectory {

    /** 一条派驻登记：员工（staffLabel 为「姓名（账号）」）、所属主体、派驻酒吧与起止。 */
    public record StaffDispatchOption(String dispatchRecordId, String userId, String staffLabel, String companyId, String companyName,
            String merchantId, LocalDate startDate, LocalDate endDate, String status) {
    }

    private final NamedParameterJdbcTemplate jdbc;
    private final AuditDisplayNames displayNames;

    public StaffDispatchDirectory(NamedParameterJdbcTemplate jdbc, AuditDisplayNames displayNames) {
        this.jdbc = jdbc;
        this.displayNames = displayNames;
    }

    public List<StaffDispatchOption> options(String merchantId) {
        List<Map<String, Object>> rows = jdbc.queryForList("""
                SELECT d.id, d.user_id, d.company_id, b.entity_name, d.merchant_id, d.start_date, d.end_date, d.status
                  FROM staff_dispatch_records d
                  LEFT JOIN business_entities b ON b.id = d.company_id
                 WHERE d.merchant_id = :merchant_id
                 ORDER BY d.start_date DESC, d.id
                """, Map.of("merchant_id", merchantId));
        Map<String, String> labels = labels(rows.stream().map(row -> (String) row.get("user_id")).toList());
        return rows.stream().map(row -> new StaffDispatchOption((String) row.get("id"), (String) row.get("user_id"), labels.get(row.get("user_id")),
                (String) row.get("company_id"), (String) row.get("entity_name"), (String) row.get("merchant_id"),
                localDate(row.get("start_date")), localDate(row.get("end_date")), (String) row.get("status"))).toList();
    }

    /** 账号 → 「姓名（账号）」；取不到姓名时只写账号。姓名是加密列，只能解密后拼。 */
    public Map<String, String> labels(Collection<String> userIds) {
        Map<String, String> names = displayNames.staffNames(userIds);
        return userIds.stream().distinct().collect(Collectors.toMap(id -> id,
                id -> names.containsKey(id) ? names.get(id) + "（" + id + "）" : id));
    }

    private static LocalDate localDate(Object value) {
        return value == null ? null : ((Date) value).toLocalDate();
    }
}
