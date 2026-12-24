package com.complex.platform.settlement;

// 文件版本：V0.02

import com.complex.platform.common.api.ApiException;
import com.complex.platform.finance.FinanceService;
import com.complex.platform.settlement.SettlementConfigRetroRecalculator.RetroDocument;
import com.complex.platform.settlement.SettlementConfigRetroRecalculator.RetroScope;
import java.time.Instant;
import java.time.LocalDate;
import java.time.YearMonth;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Predicate;
import java.util.function.ToLongFunction;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.springframework.stereotype.Component;

/**
 * 第十八批 DH 段第 395 条共用框架 E1-R4：批准与执行前的闸，缺一整份不办、状态不动，最高权限也一样；只在全局执行锁之后跑（E1-R2 三 4）。
 * ①标最终（ENUM:190；追-19、追-74、追-75、已-2）②重算器自己的拦（前面月份的单没出，追-50；池变负与追溯激励，追-79、追-136）③付账日规则「追溯补退」
 * （追-26、追-54）④要等对方结清的类须已登记（追-94）。提交时同样这些只作提示、不拦（{@link #hints}）。
 */
@Component
public class RetroGates {

    static final List<String> FINAL_CATEGORIES = List.of("orders_verifications", "refunds_reversals");
    private static final Pattern ISO_DATE = Pattern.compile("(\\d{4})-(\\d{2})-(\\d{2})");

    private final InternalPayDayService payDays;
    private final PassPoolRetroGuard poolGuard;

    public RetroGates(InternalPayDayService payDays, PassPoolRetroGuard poolGuard) {
        this.payDays = payDays;
        this.poolGuard = poolGuard;
    }

    /**
     * 通票池类的拦（E1-R20 三；追-79、追-136）：池变负一律不许，第一段超池须有五项全同的已批追溯激励。提交、改交、批准、执行、补分都跑，
     * 批准以后都在全局执行锁之后（申请到批准之间别的追溯可能先动了池）。
     */
    List<String> poolBlockers(RetroScope scope, SettlementConfigRetroRecalculator r, List<RetroDocument> docs) {
        return r.poolComponent() == null ? List.of() : poolGuard.blockers(r.poolComponent(), r.poolIncreases(scope, docs), scope);
    }

    /** 提交时的提示（不抛）。 */
    public List<String> hints(RetroScope scope, SettlementConfigRetroRecalculator r, List<RetroDocument> docs, YearMonth executionMonth,
                              Instant now) {
        List<String> hints = new ArrayList<>();
        List<String> notFinal = r.nonFinalDays(scope, docs);
        if (!notFinal.isEmpty()) {
            hints.add(chineseDates("以下营业日数据尚未标记为最终，批准前须标完：" + FinanceService.describeNonFinalDays(notFinal)));
        }
        r.executeBlockers(scope, docs, executionMonth).forEach(hints::add);
        if (r.usesPayDayRules()) {
            try {
                payDays.requireRetroRoute(scope.projectIds(), executionMonth, now);
            } catch (ApiException missing) {
                hints.add(missing.getMessage());
            }
        }
        return hints;
    }

    /** 批准、执行、补分时的闸：按序抛 409。registered＝已有对方结清登记。 */
    public void requireExecutable(RetroScope scope, SettlementConfigRetroRecalculator r, List<RetroDocument> docs, YearMonth executionMonth,
                                  boolean registered, Instant now) {
        List<String> notFinal = r.nonFinalDays(scope, docs);
        if (!notFinal.isEmpty()) {
            throw ApiException.conflict("SETTLEMENT_DATA_NOT_FINAL", chineseDates("以下营业日数据尚未标记为最终，不能执行追溯："
                    + FinanceService.describeNonFinalDays(notFinal)));
        }
        List<String> blockers = new ArrayList<>(r.executeBlockers(scope, docs, executionMonth));
        blockers.addAll(poolBlockers(scope, r, docs));
        if (!blockers.isEmpty()) {
            throw ApiException.conflict("RETRO_NOT_ALLOWED", String.join("；", blockers));
        }
        if (r.usesPayDayRules()) {
            payDays.requireRetroRoute(scope.projectIds(), executionMonth, now);
        }
        if (!registered && awaitsCounterparty(r, docs, RetroDocument::impactCent, RetroDocument::collectedByOthers)) {
            throw counterpartyRequired();
        }
    }

    /** 要不要等对方结清：这类要登记，且有影响的单据不全是别家自己收的（2026-12-02 RF-Q3「游乐公司等自收那部分不等登记」）；一笔有影响的都没有的照旧要登记。 */
    static <T> boolean awaitsCounterparty(SettlementConfigRetroRecalculator r, List<T> docs, ToLongFunction<T> impact, Predicate<T> others) {
        List<T> affected = docs.stream().filter(d -> impact.applyAsLong(d) != 0L).toList();
        return r.needsCounterpartySettlement() && (affected.isEmpty() || !affected.stream().allMatch(others));
    }

    static ApiException counterpartyRequired() {
        return ApiException.conflict("RETRO_COUNTERPARTY_SETTLEMENT_REQUIRED", "等对方结清后再执行：请财务先登记对方真退回（或我们真补付）的金额和凭证；"
                + "对方已按此费率结过的，登记 0 元并传对账单");
    }

    /** 提示里的「2026-11-25」写成「2026 年 11 月 25 日」。 */
    static String chineseDates(String text) {
        Matcher m = ISO_DATE.matcher(text);
        StringBuilder out = new StringBuilder();
        while (m.find()) {
            m.appendReplacement(out, RetroText.date(LocalDate.of(Integer.parseInt(m.group(1)), Integer.parseInt(m.group(2)),
                    Integer.parseInt(m.group(3)))));
        }
        m.appendTail(out);
        return out.toString();
    }
}
