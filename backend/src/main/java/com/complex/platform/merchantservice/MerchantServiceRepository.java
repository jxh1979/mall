package com.complex.platform.merchantservice;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

public interface MerchantServiceRepository {
    List<MerchantWorkOrderRecord> findWorkOrdersByScope(Optional<String> merchantScope, int limit);

    /**
     * V264：列表按 scope，includeArchived=false 时默认排除已存档/已审批删除的工单。默认委托旧签名（内存桩无存档概念、不管 offset）。
     * 383-R1：offset 为跳过的条数（分页）。
     */
    default List<MerchantWorkOrderRecord> findWorkOrdersByScope(Optional<String> merchantScope, boolean includeArchived, int limit, long offset) {
        return findWorkOrdersByScope(merchantScope, limit);
    }

    /**
     * 第 93 条 93-R3：在这些项目经营的商户（主项目或追加的经营项目，裁决 M737-iter7）的工单，供非平台管理员的平台员工列表用；
     * projectIds 非空。默认空（内存桩没有经营项目表）。
     */
    default List<MerchantWorkOrderRecord> findWorkOrdersByMerchantProjects(Set<String> projectIds, boolean includeArchived, int limit, long offset) {
        return List.of();
    }

    /**
     * 第十八批 M 段第 111 条 111-R1：派给该员工（负责人）的工单，不含已存档与已审批删除的，供员工手机「我的工单」只读列出。
     * 默认空（内存桩）。
     */
    default List<MerchantWorkOrderRecord> findWorkOrdersByOwner(String userId) {
        return List.of();
    }

    /**
     * 第十八批 EP 段第 664 条（PGM:681「查看下属工作完成情况」）：这些负责人名下、提单商户在该综合体经营的工单数
     * （负责人账号 -> [总数, 办完数]），已处理待关闭、已关闭算办完。默认空（内存桩）。
     */
    default Map<String, int[]> countCompletionByOwners(List<String> ownerIds, String projectId) {
        return Map.of();
    }

    Optional<MerchantWorkOrderRecord> findWorkOrderById(String id);

    /** 第十八批 BI 段第 261 条 261-B17-R1：锁行读（SELECT … FOR UPDATE），写入口据此串行；内存替身照普通读。 */
    default Optional<MerchantWorkOrderRecord> findWorkOrderByIdForUpdate(String id) {
        return findWorkOrderById(id);
    }

    /**
     * SLA 扫描：返回 due_at 已过期（&lt;= now）、未完成（status 非 resolved/closed/cancelled）
     * 且尚未升级（escalated_at IS NULL）的工单，供定时升级任务处理。
     */
    List<MerchantWorkOrderRecord> findOverdueOpenWorkOrders(Instant now, int limit);

    MerchantWorkOrderRecord saveWorkOrder(MerchantWorkOrderRecord record);

    /**
     * SLA 条件升级（并发幂等护栏）：仅当该工单 escalated_at IS NULL 时，原子地打标
     * sla_breached=true、escalated_at=now、updated_at=now，并返回受影响行数（1 表示本调用赢得升级，
     * 0 表示已被其它并发事务（定时 vs 手动触发）抢先升级，应跳过留痕避免双重升级/双留痕）。
     * 不改变 status（升级是横切标记，非状态迁移）。
     */
    int markSlaBreachedIfNotEscalated(String id, java.time.Instant now);

    /**
     * V264：活引用计数（=1 拒删）。工单子表 merchant_service_work_order_actions 走 ON DELETE CASCADE 不算活引用；
     * 真正的“在用”判定是工单非终态（status 不在 closed/cancelled）——非终态工单不得硬删，须先流转关闭再删。
     */
    default long countWorkOrderReferences(String id) {
        return 0L;
    }

    /** V264：物理删除工单（子表 actions 随 CASCADE 清除）。 */
    default void deleteWorkOrder(String id) {
    }

    MerchantWorkOrderActionRecord saveAction(MerchantWorkOrderActionRecord record);

    List<MerchantWorkOrderActionRecord> findActionsByWorkOrderId(String workOrderId);

    /** V271 存档理由定向写入(reason 非空=存档,null=取消存档清空)。 */
    void setWorkOrderArchiveReason(String id, String reason);

    /** 第十八批 I 段 77-R3：该类型×优先级配置的处理时限（分钟）；未配置为空。默认空（内存桩无时限表＝一律未配置）。 */
    default Optional<Integer> findHandleMinutes(String workOrderType, String priority) {
        return Optional.empty();
    }

    /** 77-R3：已配置的处理时限，按类型、优先级排序。 */
    default List<MerchantWorkOrderPolicyRecord> listPolicies() {
        return List.of();
    }

    /** 77-R3：按类型×优先级写入处理时限（已有则改）。 */
    default MerchantWorkOrderPolicyRecord savePolicy(MerchantWorkOrderPolicyRecord policy) {
        throw new UnsupportedOperationException("savePolicy");
    }

    /** 第 102 条 102-R3：报修或其他服务请求的关单方式（V585 出厂预置）。默认员工验收后关闭（内存桩没有配置表，照旧由员工关单）。 */
    default String findCloseMethod(String workOrderType) {
        return "staff_acceptance";
    }

    /** 102-R3：报修、其他服务请求的关单方式，按类型排序。 */
    default List<MerchantWorkOrderCloseMethodRecord> listCloseMethods() {
        return List.of();
    }

    /** 102-R3：改一类工单的关单方式。 */
    default MerchantWorkOrderCloseMethodRecord saveCloseMethod(MerchantWorkOrderCloseMethodRecord closeMethod) {
        throw new UnsupportedOperationException("saveCloseMethod");
    }
}
