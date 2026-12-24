package com.complex.platform.evidence;

// 文件版本：V0.01

import com.fasterxml.jackson.annotation.JsonUnwrapped;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.Function;

/**
 * 第 1136 条 1136-R8（规矩 40「姓名（账号）」）：业务页上配置版本列表的一行，待复核草案另带提交人档案姓名。批准以后 updated_by 记的是批准人，不带姓名。
 * 写法同 {@link AuditController.OperationEventRow} 的 @JsonUnwrapped。
 */
public record ConfigVersionRow<T>(@JsonUnwrapped T row, String updatedByName) {

    /** drafter 给待复核草案的提交人账号，其余行给 null。 */
    public static <T> List<ConfigVersionRow<T>> of(List<T> rows, Function<T, String> drafter, AuditDisplayNames displayNames) {
        Map<String, String> names = displayNames.staffNames(rows.stream().map(drafter).filter(Objects::nonNull).toList());
        return rows.stream().map(row -> new ConfigVersionRow<>(row, names.get(drafter.apply(row)))).toList();
    }
}
