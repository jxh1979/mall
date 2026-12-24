package com.complex.platform.aiprefill;

// 文件版本：V0.02

import com.complex.platform.common.api.ApiException;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.function.UnaryOperator;

/**
 * 第 888 条 888-R2：一次「AI 预填」从发起到交完（ai_prefill_batches 一行）。
 *
 * @param status         复核中 reviewing、提交中 submitting、已完成 done、已放弃 abandoned
 * @param callSize       一次送模型几条，超时或答非所问时减半
 * @param singleFailures 只剩一条仍失败的连续次数，到 3 就停
 * @param input          整批共用的输入（岗位名称与职责、合同里挑出的句子），已隐去个人信息；新建时写入，之后不改
 */
public record PrefillBatch(String id, String scene, String target, String ownerUserId, String merchantId, String providerEntityId, String status,
                           List<PrefillRow> rows, String model, int callSize, int singleFailures, Instant confirmedAt, Instant createdAt,
                           Map<String, Object> input) {

    static final String REVIEWING = "reviewing";
    static final String SUBMITTING = "submitting";
    static final String DONE = "done";
    static final String ABANDONED = "abandoned";

    boolean open() {
        return REVIEWING.equals(status) || SUBMITTING.equals(status);
    }

    PrefillRow row(String rowKey) {
        return rows.stream().filter(row -> row.rowKey().equals(rowKey)).findFirst()
                .orElseThrow(() -> ApiException.badRequest("VALIDATION_FAILED", "这批里没有这一条"));
    }

    PrefillBatch status(String next, Instant confirmed) {
        return new PrefillBatch(id, scene, target, ownerUserId, merchantId, providerEntityId, next, rows, model, callSize, singleFailures, confirmed,
                createdAt, input);
    }

    PrefillBatch rows(UnaryOperator<PrefillRow> change) {
        return called(rows.stream().map(change).toList(), model, callSize, singleFailures);
    }

    PrefillBatch called(List<PrefillRow> next, String usedModel, int nextCallSize, int failures) {
        return new PrefillBatch(id, scene, target, ownerUserId, merchantId, providerEntityId, status, next, usedModel, nextCallSize, failures,
                confirmedAt, createdAt, input);
    }

    /** 提交中且每条都处理完，转已完成。 */
    PrefillBatch doneWhenFinished() {
        return SUBMITTING.equals(status) && rows.stream().allMatch(PrefillRow::finished) ? status(DONE, confirmedAt) : this;
    }
}
