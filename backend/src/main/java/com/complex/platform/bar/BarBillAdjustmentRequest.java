package com.complex.platform.bar;
// 文件版本：V0.02
import com.complex.platform.gate.ReviewNoted;
import java.math.BigDecimal;
import java.util.List;
public record BarBillAdjustmentRequest(String idempotencyKey,String operatorNote,List<String> evidenceAttachmentIds,
        String adjustmentType,Long amountCent,String reason,String requestedByUserId,List<RefundLine> refundLines) implements ReviewNoted {
    public record RefundLine(String sourceBillId,String componentType,long amountCent) {}
    public BarBillAdjustmentRequest(String idempotencyKey,String operatorNote,List<String> evidenceAttachmentIds,
            String adjustmentType,Long amountCent,String reason,String requestedByUserId) {
        this(idempotencyKey,operatorNote,evidenceAttachmentIds,adjustmentType,amountCent,reason,requestedByUserId,List.of());
    }
    /** 例：退款 200.00 元，理由：酒水洒了。送审在字段校验之前，缺金额、缺理由也要写得出来。 */
    @Override
    public String reviewNote() {
        String what = switch (adjustmentType == null ? "" : adjustmentType.strip()) {
            case "refund" -> "退款";
            case "waiver" -> "免单";
            case "service_fee" -> "服务费";
            case "on_account" -> "挂账";
            default -> null;
        };
        if (what == null) {
            return null;
        }
        String amount = amountCent == null || amountCent == 0L ? "" : " " + BigDecimal.valueOf(amountCent, 2).toPlainString() + " 元";
        return what + amount + "，理由：" + (reason == null || reason.isBlank() ? "未填写" : reason);
    }
}
