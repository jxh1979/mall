package com.complex.platform.contract;

// 文件版本：V0.04

import com.complex.platform.common.api.ApiException;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.YearMonth;
import java.time.format.DateTimeParseException;
import java.time.temporal.ChronoUnit;
import java.util.HashMap;
import java.util.Map;

/**
 * 租金规则数学（合同域拥有语义）：按 rent_terms 算某期应收 = （基础租金 + 递增）×（当月天数 − 当月免租天数）÷ 当月天数。
 * finance 计费应调本函数取代「平 baseRentCent」（见 REBUILD-CUTOVER-contract §G）。
 *
 * rent_terms 约定：
 *   baseRentCent: number（基础月租，分）
 *   rentFreeStart、rentFreeEnd: "yyyy-MM-dd"（免租期起止日，含首尾，可选、须成对；第十八批 DV 段 485-R2，规矩 67「合同免租期按起止日期录，
 *     免租期覆盖的那几天当月租金按天折算；其余月份（含生效首月）照旧按整月收」）：账期月租按当月实际天数折算，免租覆盖整月为 0；只免租金
 *     （物业费、车位月租照收，JDV-23）。取代原整月免租月数 freeRentMonths（研发期无存量，不兼容旧键，UD-07）。
 *   increase: { mode: "ratio"|"amount", value: number, everyMonths: number=12 }（按年递增，可选）
 *   increaseFrom: "yyyy-MM-dd"（递增起算日，可选；缺省＝合同生效日）。第三轮裁决第 3 条「续租/变更录入的月租就是新的基数；原递增条款的周期与比例沿用，
 *     但从续租/变更生效日起重新计期」：续租终审、面积/位置变更子合同写入该日，递增期数自该日起算（免租期按所录起止日，不随之移动）。
 *   resolvedAreaSqm: number（计租面积，平方米；第 1116 条，BSM:1689：物业费按它收。每平米计租的生效时按铺位算，其他合同可以起草时登记，不填也按铺位算）
 *   fitoutDeadline: "yyyy-MM-dd"（装修截止日，可选；第十八批 DB 段 440-R1，BSM:1347「装修截止日……均须录入系统」：只录入留存、
 *     随租金规则快照固化，不参与本类计算）
 */
public final class ContractRentMath {

    private ContractRentMath() {
    }

    /** 算 period（"YYYY-MM"）该合同应收（分）；生效前返回 0，免租期按当月实际天数折算（覆盖整月为 0）。 */
    public static long periodAmountCent(Map<String, Object> rentTerms, LocalDate effectiveDate, String period) {
        if (rentTerms == null || effectiveDate == null || period == null) {
            return 0L;
        }
        long base = longVal(rentTerms.get("baseRentCent"));
        if (base <= 0) {
            return 0L;
        }
        int monthsElapsed = monthsBetween(effectiveDate, period);
        if (monthsElapsed < 0) {
            return 0L;   // 生效前不起租
        }
        double monthly = base;   // 该期应收月租（递增后，未舍入）
        if (rentTerms.get("increase") instanceof Map<?, ?> inc) {
            int everyMonths = (int) Math.max(1, longVal(inc.get("everyMonths")) == 0 ? 12 : longVal(inc.get("everyMonths")));
            Object from = rentTerms.get("increaseFrom");
            int periods = (from == null ? monthsElapsed : monthsBetween(LocalDate.parse(from.toString()), period))
                    / everyMonths;     // 自递增起算日满几个递增周期（免租期内的月份计入，JDV-25）
            if (periods > 0) {
                String mode = String.valueOf(inc.get("mode"));
                double value = doubleVal(inc.get("value"));
                if ("amount".equals(mode)) {
                    monthly = base + value * periods;                   // 定额递增（分/周期）
                } else if ("ratio".equals(mode)) {
                    monthly = base * Math.pow(1.0 + value, periods);    // 比例复利递增（在上一期基础上滚算，JDV-24）
                }
            }
        }
        YearMonth month = YearMonth.from(effectiveDate).plusMonths(monthsElapsed);
        int days = month.lengthOfMonth();
        return Math.round(monthly * (days - rentFreeDays(rentTerms, month)) / days);   // 只在最后一步舍入一次
    }

    /** 账期内落在免租期（起止日含首尾）的天数；没约定免租为 0。 */
    private static int rentFreeDays(Map<String, Object> rentTerms, YearMonth month) {
        Object start = rentTerms.get("rentFreeStart");
        Object end = rentTerms.get("rentFreeEnd");
        if (start == null || end == null) {
            return 0;
        }
        LocalDate from = LocalDate.parse(start.toString());
        LocalDate to = LocalDate.parse(end.toString());
        from = from.isAfter(month.atDay(1)) ? from : month.atDay(1);
        to = to.isBefore(month.atEndOfMonth()) ? to : month.atEndOfMonth();
        return from.isAfter(to) ? 0 : (int) ChronoUnit.DAYS.between(from, to) + 1;
    }

    /**
     * 第十八批 DV 段 485-R2（规矩 67 免租期按起止日期录；JDV-28、BSM:1348「系统只据以计算、不对约定本身作判断」）：免租起止日须成对、止日不早于起日，
     * 不核是否落在租期内。起草（归一后的条款）与草稿编辑（合并后的条款）共用；都不带即没有免租。
     */
    public static void requireValidRentFree(Map<String, Object> rentTerms) {
        Object start = rentTerms == null ? null : rentTerms.get("rentFreeStart");
        Object end = rentTerms == null ? null : rentTerms.get("rentFreeEnd");
        if (start == null && end == null) {
            return;
        }
        if (start == null || end == null) {
            throw ApiException.badRequest("VALIDATION_FAILED", "免租期须同时填写起日和止日");
        }
        boolean endBeforeStart;
        try {
            endBeforeStart = LocalDate.parse(end.toString()).isBefore(LocalDate.parse(start.toString()));
        } catch (DateTimeParseException exception) {
            throw ApiException.badRequest("VALIDATION_FAILED", "免租期起止日格式不正确，应为 YYYY-MM-DD");
        }
        if (endBeforeStart) {
            throw ApiException.badRequest("VALIDATION_FAILED", "免租期止日不能早于起日");
        }
    }

    /** 第 1116 条（BSM:1689）：条款里登记的计租面积，没登记返回 null；须为不小于 0、最多两位小数的数。 */
    public static BigDecimal validArea(Map<String, Object> rentTerms) {
        Object value = rentTerms == null ? null : rentTerms.get("resolvedAreaSqm");
        if (value == null) {
            return null;
        }
        try {
            BigDecimal area = new BigDecimal(value.toString());
            if (area.signum() >= 0 && area.stripTrailingZeros().scale() <= 2) {
                return area;
            }
        } catch (NumberFormatException notANumber) {
            // 落到下面一并拒绝
        }
        throw ApiException.badRequest("VALIDATION_FAILED", "计租面积须为不小于 0 的数字，最多两位小数");
    }

    /** 1116-R2（BSM:1354、BSM:1689）：面积、位置变更须给变更后的计租面积；每平米计租的按新铺位算，不收。原合同没登记的先更正，不然变更前那几天永远没有面积。 */
    static void requireChangedArea(Map<String, Object> rentTerms, Map<String, Object> payload, boolean perSqm) {
        if (perSqm) {
            if (payload.get("resolvedAreaSqm") != null) {
                throw ApiException.badRequest("VALIDATION_FAILED", "每平米计租的合同按新铺位登记面积算计租面积，不用填写");
            }
            return;
        }
        if (validArea(payload) == null) {
            throw ApiException.badRequest("VALIDATION_FAILED", "面积或位置变更须填写变更后的计租面积");
        }
        if (validArea(rentTerms) == null) {
            throw ApiException.conflict("CONTRACT_AREA_REQUIRED", "原合同还没登记计租面积，先更正原来的计租面积，再办面积或位置变更");
        }
    }

    /** 1116-R3（规矩 14、32、53）：计租面积登记错了的更正载荷，只留更正后面积、原面积和备注。 */
    static Map<String, Object> areaCorrection(Map<String, Object> rentTerms, Map<String, Object> payload, String reason, boolean perSqm) {
        if (perSqm) {
            throw ApiException.badRequest("VALIDATION_FAILED", "每平米计租的合同，先改铺位登记面积，再用原单价办租金调整");
        }
        BigDecimal area = validArea(payload);
        if (area == null) {
            throw ApiException.badRequest("VALIDATION_FAILED", "更正须填写正确的计租面积");
        }
        if (reason == null || reason.isBlank()) {
            throw ApiException.badRequest("VALIDATION_FAILED", "更正计租面积须写明理由");
        }
        Map<String, Object> correction = new HashMap<>(Map.of("correction", true, "resolvedAreaSqm", area));
        correction.computeIfAbsent("priorAreaSqm", key -> validArea(rentTerms));
        correction.computeIfAbsent("note", payload::get);
        return correction;
    }

    /** period("YYYY-MM") 与生效月相差的整月数（period − effective）。 */
    private static int monthsBetween(LocalDate effectiveDate, String period) {
        String[] ym = period.split("-");
        int year = Integer.parseInt(ym[0].trim());
        int month = Integer.parseInt(ym[1].trim());
        return (year - effectiveDate.getYear()) * 12 + (month - effectiveDate.getMonthValue());
    }

    private static long longVal(Object o) {
        return o instanceof Number n ? n.longValue() : 0L;
    }

    private static double doubleVal(Object o) {
        return o instanceof Number n ? n.doubleValue() : 0.0;
    }

    /** 自检：base / 第二年比例递增 / 定额递增 / 免租期按天折算。 */
    public static void main(String[] args) {
        LocalDate eff = LocalDate.parse("2026-01-01");
        Map<String, Object> flat = Map.of("baseRentCent", 100000);
        assert periodAmountCent(flat, eff, "2026-06") == 100000 : "flat base";

        Map<String, Object> ratio = Map.of("baseRentCent", 100000,
                "increase", Map.of("mode", "ratio", "value", 0.10, "everyMonths", 12));
        assert periodAmountCent(ratio, eff, "2026-06") == 100000 : "year1 no increase";
        assert periodAmountCent(ratio, eff, "2027-03") == 110000 : "year2 +10%";
        assert periodAmountCent(ratio, eff, "2028-03") == 121000 : "year3 compound";

        Map<String, Object> amount = Map.of("baseRentCent", 100000,
                "increase", Map.of("mode", "amount", "value", 5000));
        assert periodAmountCent(amount, eff, "2027-03") == 105000 : "year2 +5000";

        Map<String, Object> free = Map.of("baseRentCent", 100000, "rentFreeStart", "2027-03-20", "rentFreeEnd", "2027-05-04");
        LocalDate eff27 = LocalDate.parse("2027-03-01");
        assert periodAmountCent(free, eff27, "2027-03") == 61290 : "free from 3/20: 19/31";
        assert periodAmountCent(free, eff27, "2027-04") == 0 : "whole month free";
        assert periodAmountCent(free, eff27, "2027-05") == 87097 : "free till 5/4: 27/31";
        assert periodAmountCent(free, eff27, "2027-06") == 100000 : "after free-rent";
        assert periodAmountCent(flat, eff, "2025-12") == 0 : "before effective";
        Map<String, Object> renewed = Map.of("baseRentCent", 120000, "increaseFrom", "2027-07-01",
                "increase", Map.of("mode", "ratio", "value", 0.10, "everyMonths", 12));
        assert periodAmountCent(renewed, eff, "2028-06") == 120000 : "restart: first cycle on new base";
        assert periodAmountCent(renewed, eff, "2028-07") == 132000 : "restart: +10% after one full cycle";
        System.out.println("ContractRentMath self-check OK");
    }
}
