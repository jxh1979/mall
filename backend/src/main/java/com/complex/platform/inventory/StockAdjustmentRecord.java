package com.complex.platform.inventory;

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonProperty;
import java.time.Instant;
import java.util.List;

public record StockAdjustmentRecord(
        String id,
        String itemId,
        String locationId,
        String adjustmentType,
        int quantity,
        String reason,
        List<String> evidenceAttachmentIds,
        String status,
        Instant createdAt,
        @JsonIgnore String merchantId,
        // R5 T6-4：调整单价（整数分，可空）。高价值判定 = quantity × unitCostCents ≥ 物料阈值；approve 时复算/留痕。
        Long unitCostCents,
        // 第 570 条：报已开瓶余量的毫升数，此时 quantity 为 0；按瓶为空。
        Integer volumeMl,
        String createdBy,
        List<String> photoAttachmentIds,
        List<String> videoAttachmentIds,
        // 即时扣减时逐个批次扣了多少，更正时按此加回。
        List<ConsumedBatch> consumedBatches
) {
    // 库里 consumed_batches 与接口响应同一键名；仓储的 ObjectMapper 不带蛇形策略，须写明。
    public record ConsumedBatch(@JsonProperty("batch_id") String batchId, int quantity) {
    }
}
