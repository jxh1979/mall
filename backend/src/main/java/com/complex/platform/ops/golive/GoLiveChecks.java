package com.complex.platform.ops.golive;

// 文件版本：V0.01

import com.complex.platform.evidence.AuditDisplayNames;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.stream.Collectors;

/** 一类自动核对：名单里的项目键 → 只读检查。检查收综合体编号，返回还差什么的中文短句（写公司名、店名、票名，不写编号），空＝已配好。 */
interface GoLiveChecks {

    Map<String, Function<String, List<String>>> byKey();

    /** 日历要录到哪一年年底：国务院一般 11 月前后才公布次年放假安排，12 月起才要求下一年的。 */
    static int calendarYear(LocalDate today) {
        return today.plusMonths(1).getYear();
    }

    /** 员工名字并列；没登记姓名的只写个数，不写编号。 */
    static String people(AuditDisplayNames displayNames, Collection<String> userIds) {
        Collection<String> names = displayNames.staffNames(userIds).values();
        List<String> parts = names.stream().sorted().map(name -> "「" + name + "」").collect(Collectors.toCollection(ArrayList::new));
        if (names.size() < userIds.size()) {
            parts.add((userIds.size() - names.size()) + " 个没登记姓名的账号");
        }
        return String.join("、", parts);
    }
}
