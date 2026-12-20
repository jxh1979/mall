package com.complex.platform.inventory;

// 文件版本：V0.01

import com.fasterxml.jackson.annotation.JsonIgnore;
import java.time.Instant;
import java.util.List;

public record InventoryStockBatchRecord(
        String id,
        String itemId,
        String locationId,
        String batchNo,
        String supplierId,
        int quantity,
        Instant expireAt,
        String status,
        List<String> evidenceAttachmentIds,
        Instant createdAt,
        Instant updatedAt,
        @JsonIgnore String merchantId,
        @JsonIgnore String originBatchId
) {
    public InventoryStockBatchRecord(String id, String itemId, String locationId, String batchNo, String supplierId,
            int quantity, Instant expireAt, String status, List<String> evidenceAttachmentIds,
            Instant createdAt, Instant updatedAt, String merchantId) {
        this(id, itemId, locationId, batchNo, supplierId, quantity, expireAt, status, evidenceAttachmentIds,
                createdAt, updatedAt, merchantId, null);
    }
}
