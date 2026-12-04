package com.complex.platform.settlement;

// 文件版本：V0.01

import com.complex.platform.settlement.SettlementConfigRetroRecalculator.CounterpartySettled;
import com.complex.platform.settlement.SettlementConfigRetroRecalculator.RetroDocument;
import java.math.BigInteger;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 第十八批 DH 段第 395 条共用框架 E1-R21（2026-12-02 E1-Q1 所选原文「能，按登记的金额等比例分：各方按登记数（例 6500）分，差的（例 100 元）等对方补来再补」；
 * E1-Q3 所选「最多按系统算的分：这份最多分系统数，多出来的留在收款公司」；RF-Q3「游乐公司等自收那部分不等登记，执行时按系统数改」；
 * RF-Q1/E1C-Q1 0 元登记「对方已按此费率结过」照系统数执行）：按登记金额把两个方向的系统影响分到逐单。
 */
public final class RetroCounterpartyAllocation {

    private RetroCounterpartyAllocation() {
    }

    /**
     * 单据编号 → 本轮累计目标影响。counterparty 为空（不需要对方结清，或提交、改交的预览）或已按此费率结过：各单全额。否则两个方向分开：
     * 影响为正的（对方该退）按 min(登记退回累计, 系统数)、影响为负的（我们该补）按 min(登记补付累计, 系统数)，按各单 |影响| 最大余数法分到逐单，
     * 余数相同按单据编号升序先得；别家自收的单（collectedByOthers）不进比例、取全额。
     */
    public static Map<String, Long> allocate(List<RetroDocument> docs, CounterpartySettled counterparty) {
        Map<String, Long> targets = new LinkedHashMap<>();
        List<RetroDocument> up = new ArrayList<>();
        List<RetroDocument> down = new ArrayList<>();
        for (RetroDocument doc : docs) {
            long impact = doc.impactCent();
            if (counterparty == null || counterparty.alreadyAtRate() || doc.collectedByOthers() || impact == 0L) {
                targets.put(doc.documentId(), impact);
            } else {
                (impact > 0 ? up : down).add(doc);
            }
        }
        if (counterparty != null) {
            spread(up, counterparty.refundedCum(), 1, targets);
            spread(down, counterparty.paidCum(), -1, targets);
        }
        return targets;
    }

    /** 一个方向的系统数：正向（对方该退）与负向（我们该补，取绝对值），自收单不计（E1-R6 详情用）。 */
    public static long[] systemTotals(List<RetroDocument> docs) {
        long up = 0L;
        long down = 0L;
        for (RetroDocument doc : docs) {
            if (!doc.collectedByOthers()) {
                long impact = doc.impactCent();
                up += Math.max(impact, 0L);
                down += Math.max(-impact, 0L);
            }
        }
        return new long[]{up, down};
    }

    private static void spread(List<RetroDocument> docs, long registered, int sign, Map<String, Long> targets) {
        if (docs.isEmpty()) {
            return;
        }
        BigInteger total = BigInteger.ZERO;
        for (RetroDocument doc : docs) {
            total = total.add(BigInteger.valueOf(Math.abs(doc.impactCent())));
        }
        BigInteger amount = BigInteger.valueOf(Math.max(0L, registered)).min(total);
        long given = 0L;
        List<Object[]> remainders = new ArrayList<>();
        for (RetroDocument doc : docs) {
            BigInteger[] qr = amount.multiply(BigInteger.valueOf(Math.abs(doc.impactCent()))).divideAndRemainder(total);
            long base = qr[0].longValueExact();
            given += base;
            targets.put(doc.documentId(), sign * base);
            remainders.add(new Object[]{doc.documentId(), qr[1]});
        }
        remainders.sort(Comparator.<Object[], BigInteger>comparing(r -> (BigInteger) r[1]).reversed()
                .thenComparing(r -> (String) r[0]));
        long left = amount.longValueExact() - given;
        for (int i = 0; i < left; i++) {
            String id = (String) remainders.get(i)[0];
            targets.put(id, targets.get(id) + sign);
        }
    }
}
