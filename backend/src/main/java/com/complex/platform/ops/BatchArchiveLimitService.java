package com.complex.platform.ops;

// 文件版本：V0.01

import com.complex.platform.access.AuthorizationService;
import com.complex.platform.common.api.ApiException;
import com.complex.platform.common.idempotency.IdempotencyService;
import com.complex.platform.evidence.AuditEventService;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * 第十八批 CY 段第 454 条 454-R1（BSM:569「一次性存档超过后台配置条数的……须经审批后执行（业务参数，按综合体可配，须同时配置上下限）」；
 * BSM:521「还必须写明取值的上限与下限，超出该区间的配置一律拒绝生效，未填写上下限的参数不得上线。」）：一次性存档条数上限按综合体配置，
 * 值与上下限同填、1 ≤ 下限 ≤ 上限值 ≤ 上限，变更留痕前后值。无出厂默认（HTML 未给数值，同 DEC-R7-18）：未配置期间批量存档一次多于 1 条
 * 即须审批（BatchArchiveService）。写法同 CustomerAccountStatusService.configureFrequentEntryAlertSetting（V619）。
 */
@Service
public class BatchArchiveLimitService {

    static final String MANAGE = "governance.project.manage";
    static final String VIEW = "governance.project.view";
    private static final String BUSINESS_TYPE = "archive_batch_limit_setting";

    private final JdbcTemplate jdbc;
    private final AuthorizationService auth;
    private final AuditEventService audit;
    private final IdempotencyService idempotency;

    public BatchArchiveLimitService(JdbcTemplate jdbc, AuthorizationService auth, AuditEventService audit, IdempotencyService idempotency) {
        this.jdbc = jdbc;
        this.auth = auth;
        this.audit = audit;
        this.idempotency = idempotency;
    }

    public BatchArchiveLimitRecord get(String projectId) {
        return read(auth.requireReachableProject(projectId, VIEW, AuthorizationService.PROJECT_OUT_OF_REACH));
    }

    @Transactional
    public BatchArchiveLimitRecord configure(String projectId, BatchArchiveLimitRequest request) {
        String key = request == null ? null : request.idempotencyKey();
        try {
            String project = auth.requireReachableProject(projectId, MANAGE, AuthorizationService.PROJECT_OUT_OF_REACH);
            if (!Boolean.TRUE.equals(jdbc.queryForObject("SELECT EXISTS (SELECT 1 FROM projects WHERE id = ?)", Boolean.class, project))) {
                throw ApiException.notFound("PROJECT_NOT_FOUND", "项目不存在");
            }
            if (request == null || request.limitCount() == null || request.limitMin() == null || request.limitMax() == null
                    || request.limitMin() < 1 || request.limitMin() > request.limitCount() || request.limitCount() > request.limitMax()) {
                throw ApiException.badRequest("VALIDATION_FAILED", "一次性存档条数上限须与下限、上限同时填写，且 1 ≤ 下限 ≤ 上限值 ≤ 上限");
            }
            return idempotency.execute("configureBatchArchiveLimit:" + project, key, request, () -> {
                BatchArchiveLimitRecord before = read(project);
                jdbc.update("""
                        INSERT INTO archive_batch_limit_settings (project_id, limit_count, limit_min, limit_max, updated_by, updated_at)
                        VALUES (?, ?, ?, ?, ?, now())
                        ON CONFLICT (project_id) DO UPDATE SET limit_count = EXCLUDED.limit_count, limit_min = EXCLUDED.limit_min,
                            limit_max = EXCLUDED.limit_max, updated_by = EXCLUDED.updated_by, updated_at = EXCLUDED.updated_at
                        """, project, request.limitCount(), request.limitMin(), request.limitMax(), auth.currentActor().id());
                Map<String, Object> change = new LinkedHashMap<>();
                if (before.configured()) { // 留痕元数据不收空值：首次配置没有前值
                    change.put("limit_count_before", before.limitCount());
                    change.put("limit_min_before", before.limitMin());
                    change.put("limit_max_before", before.limitMax());
                }
                change.put("limit_count", request.limitCount());
                change.put("limit_min", request.limitMin());
                change.put("limit_max", request.limitMax());
                audit.recordSuccess("data.batch_archive_limit.configured", MANAGE, "archive_batch_limit_setting", project, null, key, change);
                return read(project);
            }, BatchArchiveLimitRecord.class);
        } catch (RuntimeException exception) {
            audit.recordFailure("data.batch_archive_limit.config_failed", MANAGE, BUSINESS_TYPE, projectId, null, key,
                    exception instanceof ApiException api ? api.code() : exception.getClass().getSimpleName());
            throw exception;
        }
    }

    /** 本综合体配置的一次性存档条数上限；未配置或综合体为空返回 null（调用方按 1 条）。 */
    Integer configuredLimit(String projectId) {
        if (projectId == null) {
            return null;
        }
        return jdbc.queryForList("SELECT limit_count FROM archive_batch_limit_settings WHERE project_id = ?", Integer.class, projectId)
                .stream().findFirst().orElse(null);
    }

    private BatchArchiveLimitRecord read(String project) {
        return jdbc.query("SELECT limit_count, limit_min, limit_max, updated_by, updated_at FROM archive_batch_limit_settings WHERE project_id = ?",
                        (rs, n) -> new BatchArchiveLimitRecord(project, true, rs.getInt("limit_count"), rs.getInt("limit_min"), rs.getInt("limit_max"),
                                rs.getString("updated_by"), rs.getTimestamp("updated_at").toInstant()), project)
                .stream().findFirst().orElse(new BatchArchiveLimitRecord(project, false, null, null, null, null, null));
    }

    /** 一次性存档条数上限（configured=false 时三值为空）。 */
    public record BatchArchiveLimitRecord(String projectId, boolean configured, Integer limitCount, Integer limitMin, Integer limitMax,
            String updatedBy, Instant updatedAt) {
    }

    /** 设置请求：上限值与上下限须同填。 */
    public record BatchArchiveLimitRequest(Integer limitCount, Integer limitMin, Integer limitMax, String idempotencyKey) {
    }
}
