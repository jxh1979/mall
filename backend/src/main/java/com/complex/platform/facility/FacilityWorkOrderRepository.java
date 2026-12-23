package com.complex.platform.facility;

// 文件版本：V0.04

import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

public interface FacilityWorkOrderRepository {
    Optional<FacilityWorkOrderPolicyRecord> findPolicy(String workOrderType, String priority);

    FacilityWorkOrderPolicyRecord savePolicy(FacilityWorkOrderPolicyRecord record);

    void insertWorkOrder(FacilityWorkOrderRecord record);

    void updateWorkOrder(FacilityWorkOrderRecord record);

    Optional<FacilityWorkOrderRecord> findById(String id);

    /** HP-F02 双闸两方各自写入同一工单：读时锁行（Jdbc 为 SELECT … FOR UPDATE），在调用方事务内串行。 */
    default Optional<FacilityWorkOrderRecord> findByIdForUpdate(String id) {
        return findById(id);
    }

    List<FacilityWorkOrderRecord> list();

    /**
     * 3.7 批量：一组下属在项目下的工单完成统计（assigneeId -> [total, done]）。
     * 默认逐个查（供 InMemory 测试双子），Jdbc 覆盖为 GROUP BY 单查（消除 N+1）。
     */
    default java.util.Map<String, int[]> countCompletionByAssignees(
            java.util.Collection<String> assigneeIds, String projectId) {
        java.util.Map<String, int[]> result = new java.util.LinkedHashMap<>();
        if (assigneeIds == null) {
            return result;
        }
        for (String assigneeId : assigneeIds) {
            java.util.List<FacilityWorkOrderRecord> list = listAssignedTo(assigneeId, projectId);
            int done = (int) list.stream().filter(w -> w.completedAt() != null).count();
            result.put(assigneeId, new int[] {list.size(), done});
        }
        return result;
    }

    /** BYOD 一期:员工自有手机「我的工单」——派给本人的，加待本人提单确认的（第十二批裁决第 13 条）；不限 project、不限条数（480-R1）。 */
    List<FacilityWorkOrderRecord> listAssignedToMe(String userId);

    default List<FacilityWorkOrderRecord> listAssignedTo(String assigneeId, String projectId) {
        return list().stream()
                .filter(record -> Objects.equals(assigneeId, record.assigneeId()))
                .filter(record -> Objects.equals(projectId, record.projectId()))
                .toList();
    }

    List<FacilityWorkOrderRecord> listOverdue(Instant now);

    /** 第 77 条 77-R1：响应超时待升级——待派单／已派单、未开始处理、已过响应时限、不是设备告警来源（接警升级按告警条）、响应还没升级过。 */
    List<FacilityWorkOrderRecord> listResponseEscalationDue(Instant now);

    /** 第 77 条 77-R1：处理超时待升级——在办六态、已过处理时限、处理还没升级过。 */
    List<FacilityWorkOrderRecord> listHandleEscalationDue(Instant now);

    /** 第 77 条 77-R1：置超时标记并记该类（response｜handle）升级时刻；只在该类还没升级过时写入，返回本次是否赢得升级。 */
    boolean markEscalated(String id, String kind, Instant now);

    /** ROOT-03 clients-R8：本人客人投诉（来源 customer、提单方＝本人），新到旧。默认按内存全量过滤（供 InMemory 测试双子），Jdbc 覆盖。 */
    default List<FacilityWorkOrderRecord> listCustomerComplaints(String customerId) {
        return list().stream()
                .filter(record -> "customer".equals(record.source()) && Objects.equals(customerId, record.reporterId()))
                .toList();
    }

    /** ROOT-03 clients-R8：关闭客人投诉时记录的客人反馈（V540 customer_feedback）。内存双子不落库。 */
    default void saveCustomerFeedback(String workOrderId, String customerFeedback) {
    }
}
