package com.complex.platform.governance.review;

// 文件版本：V0.01

import com.complex.platform.access.AuditDataWindow;
import java.time.OffsetDateTime;
import java.util.Map;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Component;

/**
 * 第十八批 DK 段第 612 条 612-R4（PGM:682「外部审计/监管只能查看划定的范围与时间段」；第十八批裁决 77「各清单、明细、导出只看得到这段时间发生的记录」）：
 * 外审读复核单原件与审批链按发起时刻判。发起时刻取 supervisor_review_decisions.initiated_at（V857，建单写入、审批办结后不变）；
 * evaluated_at 办结时被改写成办结时刻，不能用。
 */
@Component
class SupervisorReviewInitiatedAt {

    private final NamedParameterJdbcTemplate jdbc;

    SupervisorReviewInitiatedAt(NamedParameterJdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** 无时段不查库；有时段且该复核单发起时刻不在时段内 403 OUT_OF_AUDIT_DATA_WINDOW。调用方已确认复核单存在。 */
    void requireCovers(String reviewId) {
        if (AuditDataWindow.current().isPresent()) {
            AuditDataWindow.requireCovers(jdbc.queryForObject("SELECT initiated_at FROM supervisor_review_decisions WHERE review_id = :id",
                    Map.of("id", reviewId), OffsetDateTime.class).toInstant());
        }
    }
}
