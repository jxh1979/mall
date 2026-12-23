package com.complex.platform.customer;

// 文件版本：V0.01

import com.complex.platform.common.LocalZone;
import com.complex.platform.common.money.MoneyRounding;
import com.fasterxml.jackson.annotation.JsonIgnore;
import java.sql.Date;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/**
 * 第十八批 EC 段第 467 条 467-R3（ENUM:86「每笔充值固化当时的……退款规则版本。」；裁决 87「规则管新账，旧账逐笔改」）：商户卡按各笔充值当时的退款规则退。
 * 公示中的退场公告是商户对持卡人的承诺（同条「能否退、退多少比例」），与充值时固化的规则比，取对客人有利的；公告更差时仍按固化的。
 * 调用方已锁卡行，批次不另加锁。
 */
@Component
class StoredValueRefundRules {

    /** 一笔还有剩余本金的充值及其生效的退款规则；不可退时比例为 0。 */
    record RefundBatch(@JsonIgnore String id, Instant paidAt, long remainingPrincipalCent, boolean refundAllowed, int refundRatioBps) {
    }

    /** 一张商户卡此刻的可退情况，批次按充值先后。 */
    record Quote(List<RefundBatch> batches) {

        long refundablePrincipalCent() {
            return batches.stream().filter(RefundBatch::refundAllowed).mapToLong(RefundBatch::remainingPrincipalCent).sum();
        }

        long nonRefundablePrincipalCent() {
            return batches.stream().filter(batch -> !batch.refundAllowed()).mapToLong(RefundBatch::remainingPrincipalCent).sum();
        }

        /** 退这么多本金实付多少：按各笔可退剩余加权的比例，只四舍五入一次到分。 */
        long payoutCent(long principalCent) {
            long refundable = refundablePrincipalCent();
            return refundable == 0 ? 0L : MoneyRounding.prorate(principalCent,
                    batches.stream().mapToLong(batch -> batch.remainingPrincipalCent() * batch.refundRatioBps()).sum(),
                    refundable * MoneyRounding.BPS_DENOMINATOR);
        }
    }

    private final JdbcTemplate jdbc;

    StoredValueRefundRules(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    Quote quote(String accountId, String merchantId) {
        return new Quote(jdbc.query("""
                SELECT b.id, b.paid_at, b.remaining_principal_cent, b.refund_allowed OR COALESCE(n.refundable, FALSE) AS refund_allowed,
                       GREATEST(CASE WHEN b.refund_allowed THEN b.refund_ratio_bps ELSE 0 END,
                                CASE WHEN n.refundable THEN n.refund_ratio_bps ELSE 0 END) AS refund_ratio_bps
                  FROM stored_value_topup_batches b
                  LEFT JOIN (SELECT refundable, refund_ratio_bps FROM merchant_card_exit_notices
                                      WHERE merchant_id = ? AND publish_until >= ? ORDER BY publish_from DESC, id DESC LIMIT 1) n ON TRUE
                 WHERE b.account_id = ? AND b.remaining_principal_cent > 0
                 ORDER BY b.paid_at, b.id
                """, (rs, n) -> new RefundBatch(rs.getString("id"), rs.getTimestamp("paid_at").toInstant(), rs.getLong("remaining_principal_cent"),
                rs.getBoolean("refund_allowed"), rs.getInt("refund_ratio_bps")), merchantId, Date.valueOf(LocalDate.now(LocalZone.ID)), accountId));
    }

    /** 部分退或退清可退部分：按各笔可退剩余比例扣减批次。 */
    void consume(Quote quote, long principalCent) {
        long[] shares = StoredValueService.allocateProRata(principalCent,
                quote.batches().stream().mapToLong(batch -> batch.refundAllowed() ? batch.remainingPrincipalCent() : 0L).toArray());
        for (int i = 0; i < shares.length; i++) {
            if (shares[i] > 0) {
                jdbc.update("UPDATE stored_value_topup_batches SET remaining_principal_cent = remaining_principal_cent - ? WHERE id = ?",
                        shares[i], quote.batches().get(i).id());
            }
        }
    }

    /** 账户关闭登记的待退事项一次结清全部本金：批次剩余全部归零。 */
    void clear(String accountId) {
        jdbc.update("UPDATE stored_value_topup_batches SET remaining_principal_cent = 0 WHERE account_id = ? AND remaining_principal_cent > 0",
                accountId);
    }
}
