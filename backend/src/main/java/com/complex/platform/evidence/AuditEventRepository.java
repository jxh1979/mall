package com.complex.platform.evidence;

import com.complex.platform.common.api.PageResponse;
import java.time.Instant;
import java.util.List;

public interface AuditEventRepository {

    AuditEvent save(AuditEvent event);

    /**
     * 条目4 跨对象操作留痕查询：按业务类型/业务对象/操作人/事件名/时间范围过滤 audit_events（null 过滤项忽略），
     * 按发生时间倒序，最多 limit 条（上限 1000）。供审计人员跨对象搜索/导出操作日志。
     */
    default List<AuditEvent> searchOperationEvents(String businessType, String businessId, String actorId,
            String eventName, Instant from, Instant to, int limit, String merchantScope) {
        return List.of();
    }

    /**
     * 第十八批 EQ 段第 541 条 541-R1：同上筛选按页取（page 从 1 起，每页 1～200 条）并带总数。第十八批 BA 段第 324 条 324-R1：projectScope 非 null 时
     * 只取操作人或其商户归属该项目集合的留痕（空集合取不到）；启用中的综合体都在该集合内时另含归不到任何项目的留痕（第 370 条 370-R1）。
     */
    default PageResponse<AuditEvent> searchOperationEventsPage(String businessType, String businessId, String actorId,
            String eventName, Instant from, Instant to, int page, int size, String merchantScope, java.util.Set<String> projectScope) {
        return PageResponse.of(List.of(), page, size);
    }

    /** 第十八批 CU 段（第十八批裁决 98②）：操作留痕导出分批取全——同上口径，取排在 after 之后（发生时间倒序、同刻按主键）的至多 limit 条，after 为空从头取。 */
    default List<AuditEvent> searchOperationEventsAfter(String businessType, String businessId, String actorId, String eventName,
            Instant from, Instant to, AuditEvent after, int limit, String merchantScope, java.util.Set<String> projectScope) {
        return List.of();
    }
}
