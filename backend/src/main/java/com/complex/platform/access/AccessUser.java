package com.complex.platform.access;

// 文件版本：V0.02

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
        String merchantOwnerSource
) {
    public AccessUser(String id, String username, String accountType, String organizationId, String merchantId,
                      String status, Instant createdAt, String phoneHash, String createdVia, String consentReference,
                      List<String> evidenceAttachmentIds, String operatorNote) {
        this(id, username, accountType, organizationId, merchantId, status, createdAt, phoneHash, createdVia,
                consentReference, evidenceAttachmentIds, operatorNote, null);
    }

    public AccessUser withMerchantOwnerSource(String source) {
        return new AccessUser(id, username, accountType, organizationId, merchantId, status, createdAt, phoneHash,
                createdVia, consentReference, evidenceAttachmentIds, operatorNote, source);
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
