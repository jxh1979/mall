package com.complex.platform.finance;

// 文件版本：V0.01

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonInclude;
import java.time.Instant;
import java.time.LocalDate;

public record ArApItemRecord(
        String id,
        String itemNo,
        String direction,
        String counterpartyId,
        String sourceType,
        String sourceId,
        long amountCent,
        long paidAmountCent,
        long unpaidAmountCent,
        String currency,
        LocalDate dueDate,
        String accountingPeriod,
        String status,
        Instant createdAt,
        Instant updatedAt,
        @JsonIgnore String merchantId,
        // P1-A 财务项目级隔离(与储值同范式):综合体维度,可空(推不出来源项目的历史行留空)。
        @JsonIgnore String projectId,
        // P0-B 红冲溯源(V344):本行冲正/重述的原台账行 id。原始行为 null;
        //   非空且金额为负=冲正行(原行的严格取反),非空且金额为正=重述行(原额+补录额)。
        String originItemId,
        // P0-B 红冲溯源(V344):产生本行的「锁定后补录」审批工单 id。原始行为 null。
        String adjustmentId,
        // 第十八批 DH 段第 395 条 E1-R7（V772）：款项中文名（追溯调整行「派驻、营销人员提成（卡座提成费率追溯补付）」），空＝按来源类型取名。
        String displayLabel,
        @JsonInclude(JsonInclude.Include.NON_NULL) String counterparty,
        @JsonInclude(JsonInclude.Include.NON_NULL) String sourceDoc
) {
    // 往来名称和来源单号是列表投影，不参与挂账、付款或重述。
    public ArApItemRecord(
            String id, String itemNo, String direction, String counterpartyId,
            String sourceType, String sourceId, long amountCent, long paidAmountCent,
            long unpaidAmountCent, String currency, LocalDate dueDate, String accountingPeriod,
            String status, Instant createdAt, Instant updatedAt, String merchantId, String projectId,
            String originItemId, String adjustmentId, String displayLabel) {
        this(id, itemNo, direction, counterpartyId, sourceType, sourceId, amountCent, paidAmountCent, unpaidAmountCent,
                currency, dueDate, accountingPeriod, status, createdAt, updatedAt, merchantId, projectId,
                originItemId, adjustmentId, displayLabel, null, null);
    }

    ArApItemRecord withLabels(String party, String doc) {
        return new ArApItemRecord(id, itemNo, direction, counterpartyId, sourceType, sourceId, amountCent,
                paidAmountCent, unpaidAmountCent, currency, dueDate, accountingPeriod, status, createdAt,
                updatedAt, merchantId, projectId, originItemId, adjustmentId, displayLabel, party, doc);
    }

    /** 向后兼容构造(无款项中文名):既有写入方不变,displayLabel 置 null。 */
    public ArApItemRecord(
            String id, String itemNo, String direction, String counterpartyId,
            String sourceType, String sourceId, long amountCent, long paidAmountCent,
            long unpaidAmountCent, String currency, LocalDate dueDate, String accountingPeriod,
            String status, Instant createdAt, Instant updatedAt, String merchantId, String projectId,
            String originItemId, String adjustmentId) {
        this(id, itemNo, direction, counterpartyId, sourceType, sourceId, amountCent,
                paidAmountCent, unpaidAmountCent, currency, dueDate, accountingPeriod,
                status, createdAt, updatedAt, merchantId, projectId, originItemId, adjustmentId, null);
    }

    /** 向后兼容构造(无红冲溯源列):既有原始行写入方不变,originItemId/adjustmentId 置 null。 */
    public ArApItemRecord(
            String id, String itemNo, String direction, String counterpartyId,
            String sourceType, String sourceId, long amountCent, long paidAmountCent,
            long unpaidAmountCent, String currency, LocalDate dueDate, String accountingPeriod,
            String status, Instant createdAt, Instant updatedAt, String merchantId, String projectId) {
        this(id, itemNo, direction, counterpartyId, sourceType, sourceId, amountCent,
                paidAmountCent, unpaidAmountCent, currency, dueDate, accountingPeriod,
                status, createdAt, updatedAt, merchantId, projectId, null, null, null);
    }

    /** 向后兼容构造(无 projectId):供未按项目落账的历史/内部调用方使用,projectId 置 null。 */
    public ArApItemRecord(
            String id, String itemNo, String direction, String counterpartyId,
            String sourceType, String sourceId, long amountCent, long paidAmountCent,
            long unpaidAmountCent, String currency, LocalDate dueDate, String accountingPeriod,
            String status, Instant createdAt, Instant updatedAt, String merchantId) {
        this(id, itemNo, direction, counterpartyId, sourceType, sourceId, amountCent,
                paidAmountCent, unpaidAmountCent, currency, dueDate, accountingPeriod,
                status, createdAt, updatedAt, merchantId, null, null, null, null);
    }
}
