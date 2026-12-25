package com.complex.platform.finance;

// 文件版本：V0.03

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

/**
 * 第 1187 条（BSM:1348、ENUM:257「保底与抽成取高的，原账期按保底计租的不冲，只留记录；原账期按抽成计租的，累计最多冲到该月保底金额为止」）：
 * 出账时算好这个月的销售以后退款最多能冲回多少，退款冲正时按原账期已经冲过的累计封顶。
 */
@Service
public class TurnoverRentReversalCap {

    private final JdbcTemplate jdbc;

    public TurnoverRentReversalCap(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** billedByMinimum＝这个月按保底计租，以后退款不冲；capCent＝累计最多冲多少，空为不封顶。 */
    public record Terms(boolean billedByMinimum, Long capCent) {

        /**
         * 取高合同的保底额是本月月租与规则保底中高的，其他合同只看规则保底；叠加合同、没有保底的不封顶。
         * reflowMissing＝标了没按约定回传，不是按当月销售计的租，同按保底（第 1120 条）。
         */
        public static Terms of(String mode, long baseRentCent, FinanceService.TurnoverCalc calc, boolean reflowMissing) {
            long minimum = "higher_of".equals(mode) ? Math.max(baseRentCent, calc.ruleMinimumCent()) : calc.ruleMinimumCent();
            return new Terms(reflowMissing || calc.shareCent() < minimum,
                    minimum == 0 || "sum".equals(mode) ? null : (Long) Math.max(0L, calc.shareCent() - minimum));
        }
    }

    /** 这笔退款实际能冲多少；同一商户在几个综合体各有合同的，各用各的上限（第 1211 条）。 */
    long allowed(String merchantId, String projectId, FinanceService.TurnoverReversal reversal) {
        Terms origin = reversal.origin().terms();
        if (origin.billedByMinimum()) {
            return 0L;
        }
        if (origin.capCent() == null) {
            return reversal.amountCent();
        }
        long reversed = jdbc.queryForObject("SELECT COALESCE(SUM(amount_cent), 0) FROM ar_ap_items"
                + " WHERE source_type = 'turnover_rent_reversal' AND merchant_id = ? AND project_id IS NOT DISTINCT FROM ? AND origin_period = ?",
                Long.class, merchantId, projectId, reversal.origin().period());
        return Math.min(reversal.amountCent(), Math.max(0L, origin.capCent() - reversed));
    }

    /** 冲正应付记下冲的是哪个账期，累计才算得出。 */
    void tagOrigin(String arApItemId, String originPeriod) {
        jdbc.update("UPDATE ar_ap_items SET origin_period = ? WHERE id = ?", originPeriod, arApItemId);
    }
}
