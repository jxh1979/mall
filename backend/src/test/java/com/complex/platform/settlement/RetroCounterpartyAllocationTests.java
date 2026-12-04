package com.complex.platform.settlement;

// 文件版本：V0.01

import static org.assertj.core.api.Assertions.assertThat;

import com.complex.platform.settlement.SettlementConfigRetroRecalculator.CounterpartySettled;
import com.complex.platform.settlement.SettlementConfigRetroRecalculator.RetroDocument;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * 第十八批 DH 段第 395 条共用框架 E1-R21（2026-12-02 E1-Q1 所选「能，按登记的金额等比例分：各方按登记数（例 6500）分，差的（例 100 元）等对方补来再补」；
 * E1-Q3 所选「最多按系统算的分：这份最多分系统数，多出来的留在收款公司」；RF-Q3「游乐公司等自收那部分不等登记，执行时按系统数改」）：按登记金额把两个方向的
 * 系统影响分到逐单（最大余数法、Σ＝登记数），纯函数。
 */
class RetroCounterpartyAllocationTests {

    /** 两笔各 22（U＝44），登记退回 33 → 17、16，Σ＝33；再登 11（累计 44）→ 22、22，第 2 轮增量 5、6。逐单四舍五入会得 17＋17＝34。 */
    @Test
    void largestRemainderSumsToRegisteredAndSecondRoundTopsUp() {
        List<RetroDocument> docs = List.of(doc("a", 22, false), doc("b", 22, false));

        Map<String, Long> first = RetroCounterpartyAllocation.allocate(docs, new CounterpartySettled(33, 0, false));
        assertThat(first).containsExactly(Map.entry("a", 17L), Map.entry("b", 16L));
        assertThat(first.values().stream().mapToLong(Long::longValue).sum()).isEqualTo(33L);

        Map<String, Long> second = RetroCounterpartyAllocation.allocate(docs, new CounterpartySettled(44, 0, false));
        assertThat(second).containsExactly(Map.entry("a", 22L), Map.entry("b", 22L));
        assertThat(second.get("a") - first.get("a")).isEqualTo(5L);
        assertThat(second.get("b") - first.get("b")).isEqualTo(6L);
    }

    /** 先降后升：U＝44（22、22）、D＝30（−10、−20），登记退回 44、补付 15 → U 全额、D 按 15 分成 −5、−10。 */
    @Test
    void twoDirectionsAreSplitSeparately() {
        List<RetroDocument> docs = List.of(doc("u1", 22, false), doc("u2", 22, false), doc("d1", -10, false), doc("d2", -20, false));

        Map<String, Long> targets = RetroCounterpartyAllocation.allocate(docs, new CounterpartySettled(44, 15, false));

        assertThat(targets).containsEntry("u1", 22L).containsEntry("u2", 22L).containsEntry("d1", -5L).containsEntry("d2", -10L);
        assertThat(RetroCounterpartyAllocation.systemTotals(docs)).containsExactly(44L, 30L);
    }

    /** 登记多于系统数（E1-Q3）：系统 6,600、登记 7,000 → 最多分 6,600，逐单全额。 */
    @Test
    void registeredAboveSystemIsCappedAtSystem() {
        List<RetroDocument> docs = List.of(doc("a", 3300, false), doc("b", 3300, false));

        assertThat(RetroCounterpartyAllocation.allocate(docs, new CounterpartySettled(7000, 0, false)))
                .containsExactly(Map.entry("a", 3300L), Map.entry("b", 3300L));
    }

    /** 不需要对方结清或提交预览（登记为空）、「对方已按此费率结过」：各单全额。 */
    @Test
    void noCounterpartyOrAlreadyAtRateTakesFullImpact() {
        List<RetroDocument> docs = List.of(doc("a", 22, false), doc("b", -7, false));

        assertThat(RetroCounterpartyAllocation.allocate(docs, null)).containsExactly(Map.entry("a", 22L), Map.entry("b", -7L));
        assertThat(RetroCounterpartyAllocation.allocate(docs, new CounterpartySettled(0, 0, true)))
                .containsExactly(Map.entry("a", 22L), Map.entry("b", -7L));
    }

    /**
     * 到期归自己的单照进比例：X 纯酒吧通票到期没用（selfOnly 真、collectedByOthers 假）、Y 已入场，各 22，登记 33 → 17、16；纯游乐票（collectedByOthers 真）
     * 不等登记、取全额 22。拿 selfOnly 判分法会给 X 全额 22。
     */
    @Test
    void onlyCollectedByOthersSkipsProportion() {
        RetroDocument x = new RetroDocument("ticket", "x", "到期没用的纯酒吧通票", LocalDate.of(2026, 11, 20), "prj", "m1", null, "bar", "m1",
                "cfg", "0.3%", 0L, 22L, null, null, true, false, List.of());
        List<RetroDocument> docs = List.of(x, doc("y", 22, false), doc("z", 22, true));

        Map<String, Long> targets = RetroCounterpartyAllocation.allocate(docs, new CounterpartySettled(33, 0, false));

        assertThat(targets).containsEntry("x", 17L).containsEntry("y", 16L).containsEntry("z", 22L);
        assertThat(RetroCounterpartyAllocation.systemTotals(docs)).containsExactly(44L, 0L);
    }

    private static RetroDocument doc(String id, long impact, boolean collectedByOthers) {
        return new RetroDocument("ticket", id, "单据 " + id, LocalDate.of(2026, 11, 20), "prj", "m1", null, "bar", "m1", "cfg", "0.3%",
                0L, impact, null, null, false, collectedByOthers, List.of());
    }
}
