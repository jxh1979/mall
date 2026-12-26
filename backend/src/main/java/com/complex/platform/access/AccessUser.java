package com.complex.platform.access;

// 文件版本：V0.03

import java.time.Instant;
import java.util.List;

public record AccessUser(
        String id,
        String username,
        String accountType,
        String organizationId,
        String merchantId,
        String status,
        Instant createdAt,
        @com.fasterxml.jackson.annotation.JsonIgnore String phoneHash,
        String createdVia,
        String consentReference,
        List<String> evidenceAttachmentIds,
        String operatorNote,
        @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
        String merchantOwnerSource,
        /** 只在账号列表里给：员工档案姓名，没有档案的不带。 */
        @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
        String staffName
) {
    public AccessUser(String id, String username, String accountType, String organizationId, String merchantId,
                      String status, Instant createdAt, String phoneHash, String createdVia, String consentReference,
                      List<String> evidenceAttachmentIds, String operatorNote) {
        this(id, username, accountType, organizationId, merchantId, status, createdAt, phoneHash, createdVia,
                consentReference, evidenceAttachmentIds, operatorNote, null, null);
    }

    public AccessUser withMerchantOwnerSource(String source) {
        return new AccessUser(id, username, accountType, organizationId, merchantId, status, createdAt, phoneHash,
                createdVia, consentReference, evidenceAttachmentIds, operatorNote, source, staffName);
    }

    public AccessUser withStaffName(String name) {
        return new AccessUser(id, username, accountType, organizationId, merchantId, status, createdAt, phoneHash,
                createdVia, consentReference, evidenceAttachmentIds, operatorNote, merchantOwnerSource, name);
    }

    public AccessUser {
        evidenceAttachmentIds = evidenceAttachmentIds == null ? List.of() : List.copyOf(evidenceAttachmentIds);
    }

    public AccessUser(
            String id,
            String username,
            String accountType,
            String organizationId,
            String merchantId,
            String status,
            Instant createdAt
    ) {
        this(id, username, accountType, organizationId, merchantId, status, createdAt, null, "legacy", null, List.of(), null);
    }
}
