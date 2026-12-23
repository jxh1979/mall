package com.complex.platform.common;

// 文件版本：V0.01

import static com.complex.platform.common.jdbc.JdbcTimestamps.timestampWithTimeZone;

import java.time.Instant;
import java.util.Map;
import java.util.stream.Collectors;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;

/**
 * 第十八批 EO 段第 585 条 585-R1（BSM:1683「起止时点由后台配置（安全阈值，按综合体分别配置……）」；ENUM:187「按每个项目、每家酒吧可配」）：
 * 跨综合体汇总的 SQL 按每行自己的综合体取营业日窗。片段是静态文字、窗口全走绑参；窗口与默认口径相同的、停用的、没有综合体的行用默认窗
 * （:start、:end），所以平台合计＝各综合体之和，不丢行。
 */
public final class ProjectDayWindows {

    private ProjectDayWindows() {
    }

    /** 时刻列落在该行综合体的窗内。win_min、win_max 是各窗的外包，只为走时刻列的索引。 */
    public static String within(String column, String project) {
        return "(" + column + " >= :win_min AND " + column + " < :win_max AND " + column + " >= " + bound("win_from", "start", project)
                + " AND " + column + " < " + to(project) + ")";
    }

    /** 该行综合体的窗末（不含）。 */
    public static String to(String project) {
        return bound("win_to", "end", project);
    }

    private static String bound(String windows, String standard, String project) {
        return "COALESCE((string_to_array(:" + windows + ", ',')::timestamptz[])[array_position(string_to_array(:win_projects, ','),"
                + " CAST(" + project + " AS text))], :" + standard + ")";
    }

    /** 绑定片段用到的全部参数；start、end 是默认口径的窗（{@link BusinessDayResolver#soleProject}）。 */
    public static MapSqlParameterSource bind(MapSqlParameterSource params, Instant start, Instant end, BusinessDayResolver days) {
        Map<String, Instant[]> windows = days.projectWindows(days.businessDate(null, null, start),
                days.businessDate(null, null, end.minusNanos(1)));
        return params
                .addValue("start", timestampWithTimeZone(start))
                .addValue("end", timestampWithTimeZone(end))
                .addValue("win_projects", String.join(",", windows.keySet()))
                .addValue("win_from", windows.values().stream().map(window -> window[0].toString()).collect(Collectors.joining(",")))
                .addValue("win_to", windows.values().stream().map(window -> window[1].toString()).collect(Collectors.joining(",")))
                .addValue("win_min", timestampWithTimeZone(windows.values().stream().map(window -> window[0])
                        .reduce(start, (a, b) -> a.isBefore(b) ? a : b)))
                .addValue("win_max", timestampWithTimeZone(windows.values().stream().map(window -> window[1])
                        .reduce(end, (a, b) -> a.isAfter(b) ? a : b)));
    }
}
