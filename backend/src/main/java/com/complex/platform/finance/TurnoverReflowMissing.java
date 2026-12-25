package com.complex.platform.finance;

// 文件版本：V0.01

import com.complex.platform.common.ParameterBounds;
import com.complex.platform.common.api.ApiException;
import com.complex.platform.finance.dto.TurnoverRentRuleRequest;
import java.time.LocalDate;
import java.time.YearMonth;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Stream;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

/**
 * 第 1120 条（ENUM:257、BSM:1348「第三方收银未按约定回流的……」；2026-12-25 操作员答复）：餐饮、零售店没按约定回传收银数据的月份，应收租金取
 * 「保底额的两倍」与「保底额加参照期内最高一个月的抽成额」中高的一个，多收的就是约定赔偿，不另计违约金。
 */
@Service
public class TurnoverReflowMissing {

    private final JdbcTemplate jdbc;
    private final FinanceRepository finance;

    public TurnoverReflowMissing(JdbcTemplate jdbc, FinanceRepository finance) {
        this.jdbc = jdbc;
        this.finance = finance;
    }

    /** period、shareCent 是取用的那个月和它的抽成额，按保底额两倍计收的为空。 */
    public record Basis(long amountCent, String reason, int months, String period, Long shareCent) {
    }

    /** 餐饮、零售店的抽成规则必须填参照期和上下限（BSM:521）；别的店由平台自己收银，没有回传，不收。 */
    void requireReference(String merchantId, TurnoverRentRuleRequest rule) {
        if (reflows(merchantId)) {
            ParameterBounds.require("没按约定回传时的参照期（月）", 1, rule.referenceMonthsMin(), rule.referenceMonths(), rule.referenceMonthsMax(), null);
        } else if (rule.referenceMonths() != null || rule.referenceMonthsMin() != null || rule.referenceMonthsMax() != null) {
            throw ApiException.badRequest("VALIDATION_FAILED", "只有餐饮、零售店的抽成规则填没按约定回传时的参照期");
        }
    }

    /** chain＝本合同与它的变更链前序合同；baseRent 传本期月租，只收抽成的传 0。调用方先授权。 */
    public Basis basis(String merchantId, String projectId, List<String> chain, String period, String ruleId, long baseRent, String reason) {
        if (!reflows(merchantId)) {
            throw ApiException.badRequest("VALIDATION_FAILED", "只有餐饮、零售店能标没按约定回传");
        }
        TurnoverRentRuleRecord rule = finance.findTurnoverRentRuleById(ruleId).orElseThrow();
        if (rule.referenceMonths() == null) {
            throw ApiException.badRequest("VALIDATION_FAILED", "本期抽成规则没填没按约定回传时的参照期，请先补一版规则");
        }
        YearMonth month = YearMonth.parse(period);
        YearMonth from = month.minusMonths(rule.referenceMonths());
        requireBilled(merchantId, chain, from, month);
        // 换过合同的照样算，所以按商户和综合体取，不按合同取。
        Map.Entry<String, Long> best = jdbc.query("""
                SELECT period, turnover_share_cent FROM contract_rent_bills
                 WHERE merchant_id = ? AND project_id IS NOT DISTINCT FROM ? AND fee_type = 'rent' AND voided_at IS NULL
                   AND turnover_share_cent IS NOT NULL AND reflow_missing_reason IS NULL AND period >= ? AND period < ?
                 ORDER BY turnover_share_cent DESC, period DESC LIMIT 1
                """, (rs, n) -> Map.entry(rs.getString(1), rs.getLong(2)), merchantId, projectId, from.toString(), period)
                .stream().findFirst().orElse(null);
        long minimum = Math.max(baseRent, rule.minAmountCent() == null ? 0L : rule.minAmountCent());
        return best != null && best.getValue() > minimum
                ? new Basis(minimum + best.getValue(), reason, rule.referenceMonths(), best.getKey(), best.getValue())
                : new Basis(2 * minimum, reason, rule.referenceMonths(), null, null);
    }

    /** 参照期内规则已生效却没出账的月份先补出来，免得少算最高的那个月。 */
    private void requireBilled(String merchantId, List<String> chain, YearMonth from, YearMonth month) {
        Object ids = chain.toArray(String[]::new);
        YearMonth lease = YearMonth.from(jdbc.queryForObject("SELECT min(effective_date) FROM contracts WHERE id = ANY(?)", LocalDate.class, ids));
        Set<String> billed = new HashSet<>(jdbc.queryForList("SELECT period FROM contract_rent_bills WHERE contract_id = ANY(?)"
                + " AND fee_type = 'rent' AND voided_at IS NULL", String.class, ids));
        List<String> unbilled = Stream.iterate(from.isBefore(lease) ? lease : from, month::isAfter, m -> m.plusMonths(1))
                .filter(m -> !billed.contains(m.toString()) && chain.stream().anyMatch(id ->
                        finance.findTurnoverRentRulesForPeriod(id, merchantId, m.atDay(1), m.atEndOfMonth()).size() == 1))
                .map(YearMonth::toString).toList();
        if (!unbilled.isEmpty()) {
            throw ApiException.conflict("TURNOVER_RENT_REFERENCE_UNBILLED",
                    "请先出 " + String.join("、", unbilled) + " 的租金账单，再标没按约定回传");
        }
    }

    private boolean reflows(String merchantId) {
        return !jdbc.queryForList("SELECT 1 FROM merchants WHERE id = ? AND merchant_type IN ('catering', 'retail')", merchantId).isEmpty();
    }
}
