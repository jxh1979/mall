package com.complex.platform.finance;

// 文件版本：V0.02

import com.complex.platform.common.api.ApiException;
import com.fasterxml.jackson.annotation.JsonInclude;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.time.YearMonth;
import java.time.format.DateTimeParseException;
import java.time.temporal.ChronoUnit;
import java.util.List;

/** 物业费按天、按段算（BSM:1689、ENUM:198）：首期末期按实际占用天数、当月天数为分母，面积变更前后两段分别算。独立出账、合同按期出账与退租齐单共用。 */
public final class PropertyFeeProration {

    /** 合同 c 自己的止日：到期日与退租日较早的那天。在审、已批的退租和提前终止都算，被驳回的不算。 */
    public static final String LEASE_END_SQL = """
            LEAST(c.expiry_date, (SELECT MIN((x.payload->>'moveOutDate')::date) FROM contract_changes x WHERE x.contract_id = c.id
                  AND x.change_type IN ('move_out', 'early_termination') AND x.approval_status <> 'rejected'))""";

    /** 每份合同的租约区间与计租面积。变更子合同沿用原合同的生效日，实际从终审当天（建档日）起，原合同到前一天止。 */
    public static final String LEASES_SQL = """
            SELECT c.id AS contract_id, c.merchant_id, c.project_id, GREATEST(c.effective_date,
                   CASE WHEN c.rent_terms->>'parentContractId' IS NOT NULL THEN (c.created_at AT TIME ZONE 'Asia/Shanghai')::date END) AS from_date,
                   COALESCE((SELECT MIN(GREATEST(k.effective_date, (k.created_at AT TIME ZONE 'Asia/Shanghai')::date)) - 1 FROM contracts k
                              WHERE k.rent_terms->>'parentContractId' = c.id), %s) AS to_date,
                   (c.rent_terms->>'resolvedAreaSqm')::numeric AS area
              FROM contracts c WHERE c.lifecycle_status IN ('effective', 'expired', 'terminated', 'amended')
            """.formatted(LEASE_END_SQL);

    private PropertyFeeProration() {
    }

    /** 一份合同的租约区间（两头都含）与计租面积（空＝没登记）。 */
    public record Lease(String contractId, LocalDate from, LocalDate to, BigDecimal areaSquareMeter) {
    }

    /** 账单分段。名单接口不带金额。 */
    public record FeeSegment(String contractId, LocalDate from, LocalDate to, int days, BigDecimal areaSquareMeter,
                          @JsonInclude(JsonInclude.Include.NON_NULL) Long amountCent) {
    }

    /** 某月的一家店：已出过账的带账单分段（没出过为空），租约只列当月在租的。 */
    public record Shop(String merchantId, String merchantName, List<FeeSegment> billedSegments, boolean hasContract, List<Lease> leases) {

        /** 出不了账的原因，能出的为空。每月只有一张账单，几份合同里有一份没登记面积就整家不出。 */
        public String problem() {
            if (leases.isEmpty()) return hasContract ? "当月不在租" : "没有生效合同";
            if (leases.stream().anyMatch(lease -> lease.areaSquareMeter() == null)) return "合同没登记计租面积";
            return leases.stream().allMatch(lease -> lease.areaSquareMeter().signum() == 0) ? "面积登记为 0，不收物业费" : null;
        }
    }

    /** 某月名单上的一家店（1116-R4）；已出账的分段取自那张账单。 */
    public record ShopArea(String merchantId, String merchantName, boolean billed, boolean billable, String reason, List<FeeSegment> segments) {
    }

    /** 账期 yyyy-MM；写错的账期会生成对不上的孤儿账单，入口即拒。 */
    static YearMonth month(String period) {
        try {
            return YearMonth.parse(period);
        } catch (DateTimeParseException e) {
            throw ApiException.badRequest("VALIDATION_FAILED", "账期格式不正确，应为 yyyy-MM（如 2026-07）");
        }
    }

    /** [from, to] 落在这个月里的天数，两头都算；不在这个月的为 0。 */
    public static int days(YearMonth month, LocalDate from, LocalDate to) {
        return (int) Math.max(0, ChronoUnit.DAYS.between(later(from, month.atDay(1)), earlier(to, month.atEndOfMonth())) + 1);
    }

    /** 整月金额 × 天数 ÷ 当月天数，四舍五入到分。 */
    public static long prorate(BigDecimal monthlyCent, YearMonth month, int days) {
        return monthlyCent.multiply(BigDecimal.valueOf(days)).divide(BigDecimal.valueOf(month.lengthOfMonth()), 0, RoundingMode.HALF_UP).longValueExact();
    }

    /** 单价为空时只分段、不算金额。面积空或 0、当月不在租的没有分段。 */
    static List<FeeSegment> segments(YearMonth month, Long rateCent, List<Lease> leases) {
        return leases.stream().filter(lease -> lease.areaSquareMeter() != null && lease.areaSquareMeter().signum() > 0
                        && days(month, lease.from(), lease.to()) > 0)
                .map(lease -> {
                    int days = days(month, lease.from(), lease.to());
                    return new FeeSegment(lease.contractId(), later(lease.from(), month.atDay(1)), earlier(lease.to(), month.atEndOfMonth()), days,
                            lease.areaSquareMeter(),
                            rateCent == null ? null : prorate(BigDecimal.valueOf(rateCent).multiply(lease.areaSquareMeter()), month, days));
                }).toList();
    }

    private static LocalDate later(LocalDate a, LocalDate b) {
        return a.isAfter(b) ? a : b;
    }

    private static LocalDate earlier(LocalDate a, LocalDate b) {
        return a.isBefore(b) ? a : b;
    }
}
