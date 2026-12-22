package com.complex.platform.support;

// 文件版本：V0.02

import com.complex.platform.evidence.EvidenceEventService;
import com.complex.platform.finance.ArApAdjustmentRecord;
import com.complex.platform.finance.FinanceService;
import com.complex.platform.governance.review.SupervisorReviewDecisionRecord;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockMultipartFile;

/**
 * 第十八批 AL 段第 245 条 245-R1、第 253 条 253-R1：服务层用例办锁账补录的两个前提——以当前操作人经证据服务真上传一份原始凭证（银行回单 pdf，
 * business_type=finance_locked_backfill），以及以当前操作人（终审或驳回节点审批人）对补录复核单下结论（等同统一审批终态发出的结论事件）。
 * 审批链、时限与自审另由 LockedBackfillReviewJdbcTests 走真实接口。
 */
public final class LockedBackfillFixture {

    private LockedBackfillFixture() {
    }

    /** 以当前操作人上传一份锁账补录原始凭证，返回附件编号。 */
    public static String evidence(EvidenceEventService evidence) {
        return evidence.uploadAttachment(new MockMultipartFile("file", "bank-receipt.pdf", "application/pdf",
                "%PDF-1.4 locked backfill receipt".getBytes(StandardCharsets.UTF_8)), "finance_locked_backfill", null, null).id();
    }

    /** 照金额补录批准的落账写法（FinanceService.correctionItem）：冲掉 item 这一行、追加未付的重述行 cent，两行都回指 item；返回重述行编号。 */
    public static String restate(JdbcTemplate jdbc, String item, long cent) {
        jdbc.update("""
                INSERT INTO ar_ap_items (id, item_no, direction, counterparty_id, source_type, source_id, amount_cent, paid_amount_cent, unpaid_amount_cent,
                    currency, due_date, accounting_period, status, created_at, updated_at, merchant_id, project_id, origin_item_id)
                SELECT a.id || v.mark, a.id || v.mark, a.direction, a.counterparty_id, a.source_type, a.source_id, v.cent, 0, v.cent,
                       a.currency, a.due_date, a.accounting_period, v.state, now(), now(), a.merchant_id, a.project_id, a.id
                  FROM ar_ap_items a
                 CROSS JOIN LATERAL (VALUES ('_cz', -a.amount_cent, 'reversed'), ('_bl', CAST(? AS bigint), 'pending_payment')) v(mark, cent, state)
                 WHERE a.id = ?
                """, cent, item);
        return item + "_bl";
    }

    /** 以当前操作人对该补录的复核单下终态结论（通过或驳回）。 */
    public static void decide(FinanceService finance, ArApAdjustmentRecord adjustment, boolean approve) {
        String status = approve ? "approved" : "rejected";
        finance.lockedBackfillDecided(new SupervisorReviewDecisionRecord(adjustment.reviewId(), "finance_locked_backfill_review",
                "finance.locked_backfill.review", "ar_ap_adjustment", adjustment.id(), false, status, 1, null, status, null, List.of(),
                Instant.now(), adjustment.requestedBy(), "one_level_up", null));
    }
}
