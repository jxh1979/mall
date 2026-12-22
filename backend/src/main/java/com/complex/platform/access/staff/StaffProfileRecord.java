package com.complex.platform.access.staff;

// 文件版本：V0.08

import java.time.Instant;

/**
 * 员工档案（R5 T1）。注册 → 审批状态机。
 * 隔离键：project_id（NOT NULL）、merchant_id（NULL=平台员工）、company_id（写入必填；兼容构造取 project_id——main 项目范围即所属组织/公司，U05-010）。
 * 姓名、手机号与证件原值由仓储统一加密；日常接口返回脱敏副本。
 * registration_status: submitted/approved/rejected/suspended；status: active/inactive。
 */
public record StaffProfileRecord(
        String id,
        String projectId,
        String merchantId,
        String userId,
        String name,
        String phone,
        String idDoc,
        String staffLevelId,
        String registrationStatus,
        String approvedBy,
        Instant approvedAt,
        String rejectReason,
        String status,
        Instant createdAt,
        Instant updatedAt,
        // V264 数据存档与审批后删除范式（照 V259 商户先例）。存档=软标记可恢复；删除=审批后软删除。
        Instant archivedAt,
        String archivedBy,
        String deleteStatus,
        String deleteRequestedBy,
        Instant deleteRequestedAt,
        String deleteReason,
        // V349 销售岗标识：卡座提成按员工岗位判档的唯一依据（TRUE=销售人员费率，FALSE=非销售人员费率）。
        // 出厂 FALSE——资金口径不就高不就低；由人事在「员工档案」页显式勾选，不按单次是否指派销售人员临时判。
        boolean salesPosition,
        String employmentStatus,
        String companyId,
        String registrationSource,
        // 第十八批 BY 段第 387 条 387-R1（第十八批裁决 81「每个分类都显示存档理由」）：含已存档列表带出存档理由（V271 archive_reason 列）。
        String archiveReason,
        // 第十八批 DT 段第 721 条（规矩 65：域公司的人只读看本域商户的全部员工）：只因本公司是员工所属商户业态的域公司才列出的行为 true——
        // 除审批商户代交的待审注册外不能办理任何写操作。只在员工档案列表里置位，不落库。
        boolean readOnly
) {
    /** 721：只读标记之前的签名，既有构造点零改动，readOnly 取 false。 */
    public StaffProfileRecord(String id, String projectId, String merchantId, String userId, String name, String phone, String idDoc, String staffLevelId, String registrationStatus, String approvedBy, Instant approvedAt, String rejectReason, String status, Instant createdAt, Instant updatedAt, Instant archivedAt, String archivedBy, String deleteStatus, String deleteRequestedBy, Instant deleteRequestedAt, String deleteReason, boolean salesPosition, String employmentStatus, String companyId, String registrationSource, String archiveReason) {
        this(id, projectId, merchantId, userId, name, phone, idDoc, staffLevelId, registrationStatus, approvedBy, approvedAt, rejectReason, status, createdAt, updatedAt, archivedAt, archivedBy, deleteStatus, deleteRequestedBy, deleteRequestedAt, deleteReason, salesPosition, employmentStatus, companyId, registrationSource, archiveReason, false);
    }

    /** 387-R1：存档理由之前的签名，既有构造点零改动，archiveReason 取空。 */
    public StaffProfileRecord(String id, String projectId, String merchantId, String userId, String name, String phone, String idDoc, String staffLevelId, String registrationStatus, String approvedBy, Instant approvedAt, String rejectReason, String status, Instant createdAt, Instant updatedAt, Instant archivedAt, String archivedBy, String deleteStatus, String deleteRequestedBy, Instant deleteRequestedAt, String deleteReason, boolean salesPosition, String employmentStatus, String companyId, String registrationSource) {
        this(id, projectId, merchantId, userId, name, phone, idDoc, staffLevelId, registrationStatus, approvedBy, approvedAt, rejectReason, status, createdAt, updatedAt, archivedAt, archivedBy, deleteStatus, deleteRequestedBy, deleteRequestedAt, deleteReason, salesPosition, employmentStatus, companyId, registrationSource, null);
    }


    /** 向后兼容构造器（V264 存档/删除前签名）：既有调用方零改动，默认未存档 + delete_status=none + 非销售岗。 */
    public StaffProfileRecord(
            String id,
            String projectId,
            String merchantId,
            String userId,
            String name,
            String phone,
            String idDoc,
            String staffLevelId,
            String registrationStatus,
            String approvedBy,
            Instant approvedAt,
            String rejectReason,
            String status,
            Instant createdAt,
            Instant updatedAt
    ) {
        this(id, projectId, merchantId, userId, name, phone, idDoc, staffLevelId, registrationStatus,
                approvedBy, approvedAt, rejectReason, status, createdAt, updatedAt,
                null, null, "none", null, null, null, false, "pending_entry", projectId, null);
    }

    public StaffProfileRecord(String id, String projectId, String merchantId, String userId, String name,
            String phone, String idDoc, String staffLevelId, String registrationStatus, String approvedBy,
            Instant approvedAt, String rejectReason, String status, Instant createdAt, Instant updatedAt,
            Instant archivedAt, String archivedBy, String deleteStatus, String deleteRequestedBy,
            Instant deleteRequestedAt, String deleteReason, boolean salesPosition) {
        this(id, projectId, merchantId, userId, name, phone, idDoc, staffLevelId, registrationStatus,
                approvedBy, approvedAt, rejectReason, status, createdAt, updatedAt, archivedAt, archivedBy,
                deleteStatus, deleteRequestedBy, deleteRequestedAt, deleteReason, salesPosition, "pending_entry", projectId, null);
    }

    public StaffProfileRecord(String id, String projectId, String merchantId, String userId, String name,
            String phone, String idDoc, String staffLevelId, String registrationStatus, String approvedBy,
            Instant approvedAt, String rejectReason, String status, Instant createdAt, Instant updatedAt,
            Instant archivedAt, String archivedBy, String deleteStatus, String deleteRequestedBy,
            Instant deleteRequestedAt, String deleteReason, boolean salesPosition, String employmentStatus) {
        this(id,projectId,merchantId,userId,name,phone,idDoc,staffLevelId,registrationStatus,approvedBy,approvedAt,
                rejectReason,status,createdAt,updatedAt,archivedAt,archivedBy,deleteStatus,deleteRequestedBy,
                deleteRequestedAt,deleteReason,salesPosition,employmentStatus,null,null);
    }

    public StaffProfileRecord withCompanyRoute(String companyId, String registrationSource) {
        return new StaffProfileRecord(id,projectId,merchantId,userId,name,phone,idDoc,staffLevelId,registrationStatus,
                approvedBy,approvedAt,rejectReason,status,createdAt,updatedAt,archivedAt,archivedBy,deleteStatus,
                deleteRequestedBy,deleteRequestedAt,deleteReason,salesPosition,employmentStatus,companyId,registrationSource, archiveReason);
    }

    public StaffProfileRecord withEmploymentStatus(String employmentStatus, Instant updatedAt) {
        return new StaffProfileRecord(id, projectId, merchantId, userId, name, phone, idDoc, staffLevelId,
                registrationStatus, approvedBy, approvedAt, rejectReason, status, createdAt, updatedAt,
                archivedAt, archivedBy, deleteStatus, deleteRequestedBy, deleteRequestedAt, deleteReason,
                salesPosition, employmentStatus, companyId, registrationSource, archiveReason);
    }

    public StaffProfileRecord withPhone(String phone, Instant updatedAt) {
        return new StaffProfileRecord(id, projectId, merchantId, userId, name, phone, idDoc, staffLevelId,
                registrationStatus, approvedBy, approvedAt, rejectReason, status, createdAt, updatedAt,
                archivedAt, archivedBy, deleteStatus, deleteRequestedBy, deleteRequestedAt, deleteReason,
                salesPosition, employmentStatus, companyId, registrationSource, archiveReason);
    }

    public StaffProfileRecord maskedPersonalInfo() {
        return new StaffProfileRecord(id, projectId, merchantId, userId, name,
                com.complex.platform.common.PhoneMask.mask(phone), idDoc == null ? null : "******",
                staffLevelId, registrationStatus, approvedBy, approvedAt, rejectReason, status,
                createdAt, updatedAt, archivedAt, archivedBy, deleteStatus, deleteRequestedBy,
                deleteRequestedAt, deleteReason, salesPosition, employmentStatus, companyId, registrationSource, archiveReason, readOnly);
    }

    /** 721（规矩 65）：列表里只读带出的同一行。 */
    public StaffProfileRecord asReadOnly() {
        return new StaffProfileRecord(id, projectId, merchantId, userId, name, phone, idDoc, staffLevelId, registrationStatus, approvedBy,
                approvedAt, rejectReason, status, createdAt, updatedAt, archivedAt, archivedBy, deleteStatus, deleteRequestedBy,
                deleteRequestedAt, deleteReason, salesPosition, employmentStatus, companyId, registrationSource, archiveReason, true);
    }

    public StaffProfileRecord withRegistrationReview(String userId, String registrationStatus,
            String approvedBy, Instant reviewedAt, String rejectReason) {
        return new StaffProfileRecord(id, projectId, merchantId, userId, name, phone, idDoc, staffLevelId,
                registrationStatus, approvedBy, reviewedAt, rejectReason, status, createdAt, reviewedAt,
                archivedAt, archivedBy, deleteStatus, deleteRequestedBy, deleteRequestedAt, deleteReason,
                salesPosition, employmentStatus, companyId, registrationSource, archiveReason);
    }

    // --- V264 存档/删除范式：不可变 record 的字段更新辅助。 ---
    public StaffProfileRecord withArchive(Instant archivedAt, String archivedBy, Instant updatedAt) {
        return new StaffProfileRecord(id, projectId, merchantId, userId, name, phone, idDoc, staffLevelId,
                registrationStatus, approvedBy, approvedAt, rejectReason, status, createdAt, updatedAt,
                archivedAt, archivedBy, deleteStatus, deleteRequestedBy, deleteRequestedAt, deleteReason,
                salesPosition, employmentStatus, companyId, registrationSource, archivedAt == null ? null : archiveReason);
    }

    public StaffProfileRecord withDelete(String deleteStatus, String deleteRequestedBy,
            Instant deleteRequestedAt, String deleteReason, Instant updatedAt) {
        return new StaffProfileRecord(id, projectId, merchantId, userId, name, phone, idDoc, staffLevelId,
                registrationStatus, approvedBy, approvedAt, rejectReason, status, createdAt, updatedAt,
                archivedAt, archivedBy, deleteStatus, deleteRequestedBy, deleteRequestedAt, deleteReason,
                salesPosition, employmentStatus, companyId, registrationSource, archiveReason);
    }

    /** V349：设/撤销销售岗（人事在员工档案页维护，落审计）。 */
    public StaffProfileRecord withSalesPosition(boolean salesPosition, Instant updatedAt) {
        return new StaffProfileRecord(id, projectId, merchantId, userId, name, phone, idDoc, staffLevelId,
                registrationStatus, approvedBy, approvedAt, rejectReason, status, createdAt, updatedAt,
                archivedAt, archivedBy, deleteStatus, deleteRequestedBy, deleteRequestedAt, deleteReason,
                salesPosition, employmentStatus, companyId, registrationSource, archiveReason);
    }
}
