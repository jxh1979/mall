package com.complex.platform.finance;

// 文件版本：V0.01

import com.complex.platform.common.api.ApiException;
import org.springframework.jdbc.core.JdbcTemplate;

/** 第 862 条：锁账金额补录的底数行。补录过一次后有效的是那次的重述行，再补录须接着它改；仍拿原行做底数会多出一条可收付的台账。 */
final class LockedBackfillCurrentItem {

    private LockedBackfillCurrentItem() {
    }

    /** 从已加锁的 item 起，沿回指它的重述行逐级加锁到当前有效的一条；只剩冲正行的（已作废）409。 */
    static ArApItemRecord lock(JdbcTemplate jdbc, FinanceRepository repository, ArApItemRecord item) {
        ArApItemRecord current = item;
        while (repository.hasCorrectionItems(current.id())) {
            current = jdbc.queryForList("SELECT id FROM ar_ap_items WHERE origin_item_id = ? AND amount_cent > 0", String.class, current.id())
                    .stream().findFirst().flatMap(repository::findArApItemByIdForUpdate)
                    .orElseThrow(() -> ApiException.conflict("AR_AP_ITEM_REVERSED", "该应收应付已被冲正作废，没有当前有效的款项可补录"));
        }
        return current;
    }
}
