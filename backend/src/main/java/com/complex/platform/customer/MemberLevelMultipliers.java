package com.complex.platform.customer;

// 文件版本：V0.01

import com.complex.platform.common.api.ApiException;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Component;

/**
 * 第 1140 条 1140-R1（BSM:821「积分获取倍率按等级递增」）：会员等级提交和批准时核倍率高于前一级、低于后一级。六个等级逐级提交、逐级批准，
 * 所以只核本版会用到的那段日子：从它的起用日到本级下一个已批准版起用为止。整体上调从最高一级往下办，整体下调从最低一级往上办，每一步都过得去。
 */
@Component
public class MemberLevelMultipliers {

    /** 同一等级按起用日换版，同一天的后批准的顶掉先批准的，待复核的草案排在最后。 */
    private static final String VERSIONS = """
            SELECT level_code, level_name, level_rank, point_multiplier_basis_points, effective_from, status FROM customer_member_levels
             WHERE status = 'scheduled' OR (status = 'active' AND (NOT is_draft OR ?))
             ORDER BY effective_from NULLS FIRST, is_draft, updated_at, id
            """;
    private static final RowMapper<Version> VERSION = (rs, n) -> new Version(rs.getString("level_code"), rs.getString("level_name"), rs.getInt("level_rank"),
            rs.getInt("point_multiplier_basis_points"), rs.getObject("effective_from", LocalDate.class), "scheduled".equals(rs.getString("status")));

    private record Version(String code, String name, int rank, int multiplier, LocalDate effectiveFrom, boolean scheduled) {

        /** 空＝自始有效。 */
        LocalDate from() {
            return effectiveFrom == null ? LocalDate.MIN : effectiveFrom;
        }
    }

    private final JdbcTemplate jdbc;

    MemberLevelMultipliers(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** 提交时核：别的等级待复核的草案当作已批准，免得整体调整时要批一级才能交下一级。 */
    void requireAscendingOnSubmit(String code, String name, int rank, int multiplier, LocalDate effectiveFrom) {
        requireAscending(new Version(code, name, rank, multiplier, effectiveFrom, false), true);
    }

    /** 批准时再核一遍，只认别的等级已批准的版本；不是待复核的草案不核，由转正那一步报。 */
    public void requireAscendingOnApproval(String draftId) {
        jdbc.query("SELECT level_code, level_name, level_rank, point_multiplier_basis_points, effective_from, status FROM customer_member_levels"
                + " WHERE id = ? AND is_draft AND status = 'active'", VERSION, draftId).forEach(draft -> requireAscending(draft, false));
    }

    private void requireAscending(Version mine, boolean withDrafts) {
        Map<String, TreeMap<LocalDate, Version>> others = new HashMap<>();
        LocalDate until = LocalDate.MAX;
        for (Version version : jdbc.query(VERSIONS, VERSION, withDrafts)) {
            if (!version.code().equals(mine.code())) {
                others.computeIfAbsent(version.code(), code -> new TreeMap<>()).put(version.from(), version);
            } else if (version.scheduled() && version.from().isAfter(mine.from()) && version.from().isBefore(until)) {
                until = version.from();
            }
        }
        for (TreeMap<LocalDate, Version> timeline : others.values()) {
            List<Version> meanwhile = new ArrayList<>(timeline.subMap(mine.from(), false, until, false).values());
            if (timeline.floorKey(mine.from()) != null) {
                meanwhile.addFirst(timeline.floorEntry(mine.from()).getValue());
            }
            meanwhile.forEach(other -> requireAscending(mine, other, withDrafts ? "提交" : "批准"));
        }
    }

    private static void requireAscending(Version mine, Version other, String step) {
        if (other.rank() == mine.rank()) {
            throw refused("「" + mine.name() + "」的排序和「" + other.name() + "」重复，每个等级的排序要各不相同");
        }
        boolean above = other.rank() > mine.rank();
        if (above ? other.multiplier() <= mine.multiplier() : other.multiplier() >= mine.multiplier()) {
            throw refused("积分倍率要逐级递增：「" + mine.name() + "」填了 " + times(mine) + "，要" + (above ? "低" : "高") + "于「" + other.name() + "」"
                    + (other.effectiveFrom() == null ? "在用" : " " + other.effectiveFrom() + " 起") + "的 " + times(other)
                    + "。要一起调整的，请先" + step + "「" + other.name() + "」的新倍率");
        }
    }

    private static ApiException refused(String message) {
        return ApiException.conflict("MEMBER_LEVEL_MULTIPLIER_NOT_ASCENDING", message);
    }

    private static String times(Version version) {
        return BigDecimal.valueOf(version.multiplier(), 4).stripTrailingZeros().toPlainString() + " 倍";
    }
}
