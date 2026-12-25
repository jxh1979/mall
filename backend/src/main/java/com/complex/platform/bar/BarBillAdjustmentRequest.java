package com.complex.platform.bar;
// 文件版本：V0.04
import com.complex.platform.gate.ReviewNoted;
import java.math.BigDecimal;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
public record BarBillAdjustmentRequest(String idempotencyKey,String operatorNote,List<String> evidenceAttachmentIds,
        String adjustmentType,Long amountCent,String reason,String requestedByUserId,List<RefundLine> refundLines,String circumstance,
        Integer payableRatioBps,String reasonCategory) implements ReviewNoted {
    /** 第 745 条（BSM:1070 情形二）：事故免单只认这三种情形。 */
    static final Map<String,String> CIRCUMSTANCES = new LinkedHashMap<>();
    static {
        CIRCUMSTANCES.put("major_accident","重大责任事故");
        CIRCUMSTANCES.put("guest_injury","客人在店内受伤");
        CIRCUMSTANCES.put("severe_harassment","客人遭受严重骚扰");
    }
    public record RefundLine(String sourceBillId,String componentType,long amountCent) {}
    public BarBillAdjustmentRequest(String idempotencyKey,String operatorNote,List<String> evidenceAttachmentIds,
            String adjustmentType,Long amountCent,String reason,String requestedByUserId) {
        this(idempotencyKey,operatorNote,evidenceAttachmentIds,adjustmentType,amountCent,reason,requestedByUserId,List.of(),null);
    }
    public BarBillAdjustmentRequest(String idempotencyKey,String operatorNote,List<String> evidenceAttachmentIds,
            String adjustmentType,Long amountCent,String reason,String requestedByUserId,List<RefundLine> refundLines,String circumstance) {
        this(idempotencyKey,operatorNote,evidenceAttachmentIds,adjustmentType,amountCent,reason,requestedByUserId,refundLines,circumstance,null,null);
    }
    /** 例：退款 200.00 元，理由：酒水洒了。送审在字段校验之前，缺金额、缺理由也要写得出来。 */
    @Override
    public String reviewNote() {
        String what = switch (adjustmentType == null ? "" : adjustmentType.strip()) {
            case "refund" -> "退款";
            case "waiver" -> "免单（" + CIRCUMSTANCES.getOrDefault(circumstance,"未选情形") + "）";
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
