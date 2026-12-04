package com.complex.platform.amusement;

// 文件版本：V0.01

import com.complex.platform.common.api.ApiException;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/**
 * 第十八批 CV 段第 442 条 442-R1（BSM:1300「……检修后必须主管确认才能恢复营业（禁止巡检员单人闭环）。」；BSM:1270「主管确认检修通过后，设施才能恢复营业。」；
 * BSM:940 操作人按登录会话定位）：批准恢复营业的人不能是本单经手人——巡检人、走点人（检查项的 checked_by）、提交、整改、复检的操作人。
 * 最高权限本人除外（2026-12-01 操作员答复安全红线⑥「做过巡检的人不能批自己恢复营业，最高权限除外」），由调用方放行。
 */
@Component
class AmusementSingleHandCloseGuard {

    private final JdbcTemplate jdbc;

    AmusementSingleHandCloseGuard(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    void requireOutsideTicket(AmusementSafetyInspectionRecord inspection, String approverId) {
        Set<String> hands = new HashSet<>(jdbc.queryForList(
                "SELECT operator_id FROM amusement_safety_actions WHERE inspection_id=? AND operator_id IS NOT NULL", String.class, inspection.id()));
        hands.add(inspection.inspectorId());
        for (Map<String, Object> item : inspection.items()) {
            if (item != null && item.get("checked_by") != null) {
                hands.add(String.valueOf(item.get("checked_by")));
            }
        }
        if (hands.contains(approverId)) {
            throw ApiException.conflict("SINGLE_HAND_CLOSE_FORBIDDEN",
                    "禁止巡检员单人闭环：本单的巡检、走点、提交、整改或复检人不能批准恢复营业，须由其他主管或最高权限批准");
        }
    }
}
