package com.complex.platform.finance;

// 文件版本：V0.04

import static com.complex.platform.common.jdbc.JdbcTimestamps.timestampWithTimeZone;

import com.complex.platform.finance.FinanceRepository.TurnoverSourceRow;
import java.math.BigInteger;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;

/**
 * 第十八批 DH 段第 395 条 E1P-R8（追-180「补按当月档，退按原月档（现在别的追收都按当月冲，改就一起改）」；ENUM:257「冲正金额一律按该笔款项在其原账期
 * 实际计费时所适用的档位与费率原额冲回，不按冲正发生当期的档位与费率重算」）：非酒吧商户营业额抽成里，各类追收的实际收回逐笔找回当初付给该店的那笔应付及其各笔付款，
 * 按（原应付份额 × 该笔付款占比）拆成整分，每份一行 kind=voucher_recovery（id＝收款编号|原付款编号，金额取负，originId、originAt＝原付款编号与付款时刻）；
 * 找不到原付款的（原单还没付）照旧在收回当月减（kind=voucher_settlement 负额）。
 *
 * <p>五种追收：①追溯冲回（追溯台账 entry=reversal：被冲的那条差额行，全额；补差按执行时刻计入，冲的就是它自己、不找它的付款，第 1221 条）；②追溯追收（entry=adjust：按已执行的负影响逐笔找原应付——积分券、营销券取核销记录的往来，
 * 补偿取原补偿应付，游乐取该结算行的往来，指定店套餐取原月结算单同店专属直付明细的往来）；③月结撤销追收（按原月结算单拆分的金额，对原单同店专属直付明细）；
 * ④补偿已付追收（冲正行回指的原应付，全额）；⑤游乐跨月追收（撤销行对同一核销的 settled 行）。原应付另含回指它的重述行上的付款。
 *
 * <p>第 1246 条：追收没付清又补录或撤掉一部分的，店家付在重述行上，一律沿回指找回最早那条追收再取份额；②里后来撤掉的单据不再占份额。
 */
final class VoucherRecoveryRows {

    static final String KIND = "voucher_recovery";

    private VoucherRecoveryRows() {
    }

    private record RecoveryReceipt(String id, String itemId, long amountCent, Instant at) {
    }

    private record Share(String originItemId, long cent) {
    }

    private record RecoveryPayment(String id, long cent, Instant at) {
    }

    static List<TurnoverSourceRow> list(NamedParameterJdbcTemplate jdbc, String merchantId, String projectId, Instant fromInclusive,
            Instant toExclusive) {
        List<RecoveryReceipt> receipts = jdbc.query(RECEIPTS, new MapSqlParameterSource()
                .addValue("merchant_id", merchantId)
                .addValue("project_id", projectId, java.sql.Types.VARCHAR)
                .addValue("from_inclusive", timestampWithTimeZone(fromInclusive))
                .addValue("to_exclusive", timestampWithTimeZone(toExclusive)), (rs, n) -> new RecoveryReceipt(rs.getString("id"),
                rs.getString("ar_ap_item_id"), rs.getLong("amount_cent"), rs.getTimestamp("payment_time").toInstant()));
        if (receipts.isEmpty()) {
            return List.of();
        }
        Map<String, List<Share>> shares = new LinkedHashMap<>();
        jdbc.query(SHARES, new MapSqlParameterSource("items", receipts.stream().map(RecoveryReceipt::itemId).distinct().toList()), rs -> {
            shares.computeIfAbsent(rs.getString("item"), k -> new ArrayList<>()).add(new Share(rs.getString("origin"), rs.getLong("cent")));
        });
        Map<String, List<RecoveryPayment>> payments = new HashMap<>();
        List<String> origins = shares.values().stream().flatMap(List::stream).map(Share::originItemId).distinct().toList();
        if (!origins.isEmpty()) {
            jdbc.query(PAYMENTS, new MapSqlParameterSource("origins", origins), rs -> {
                payments.computeIfAbsent(rs.getString("origin"), k -> new ArrayList<>())
                        .add(new RecoveryPayment(rs.getString("id"), rs.getLong("amount_cent"), rs.getTimestamp("payment_time").toInstant()));
            });
        }
        List<TurnoverSourceRow> out = new ArrayList<>();
        for (RecoveryReceipt r : receipts) {
            List<Share> own = shares.getOrDefault(r.itemId(), List.of());
            if (own.isEmpty()) {
                out.add(new TurnoverSourceRow("voucher_settlement", r.id(), r.at(), null, -r.amountCent(), null, null));
                continue;
            }
            long[] byOrigin = split(r.amountCent(), own.stream().mapToLong(Share::cent).toArray());
            for (int k = 0; k < own.size(); k++) {
                List<RecoveryPayment> paid = payments.getOrDefault(own.get(k).originItemId(), List.of());
                if (byOrigin[k] == 0L) {
                    continue;
                }
                if (paid.isEmpty()) {
                    out.add(new TurnoverSourceRow("voucher_settlement", r.id() + "|" + own.get(k).originItemId(), r.at(), null, -byOrigin[k],
                            null, null));
                    continue;
                }
                long[] byPayment = split(byOrigin[k], paid.stream().mapToLong(RecoveryPayment::cent).toArray());
                for (int j = 0; j < paid.size(); j++) {
                    if (byPayment[j] != 0L) {
                        RecoveryPayment p = paid.get(j);
                        out.add(new TurnoverSourceRow(KIND, r.id() + "|" + p.id(), r.at(), null, -byPayment[j], p.id(), p.at()));
                    }
                }
            }
        }
        return out;
    }

    /** 按权重累计差分摊成整分：第 k 份＝⌊总额 × 前 k 个权重之和 ÷ 权重合计⌋ − 前一项，末份补齐到总额。 */
    static long[] split(long amount, long[] weights) {
        BigInteger total = BigInteger.ZERO;
        for (long w : weights) {
            total = total.add(BigInteger.valueOf(w));
        }
        long[] out = new long[weights.length];
        BigInteger cumulative = BigInteger.ZERO;
        long previous = 0L;
        for (int i = 0; i < weights.length; i++) {
            cumulative = cumulative.add(BigInteger.valueOf(weights[i]));
            long upTo = BigInteger.valueOf(amount).multiply(cumulative).divide(total).longValueExact();
            out[i] = upTo - previous;
            previous = upTo;
        }
        return out;
    }

    /** ar_ap_item_id＝沿 origin_item_id 逐级往上找到的最早那条追收。 */
    private static final String RECEIPTS = """
            WITH RECURSIVE up(id, amount_cent, payment_time, ar_ap_item_id, origin_item_id) AS (
                SELECT p.id, p.amount_cent, p.payment_time, i.id, i.origin_item_id
                  FROM ar_ap_payments p
                  JOIN ar_ap_items i ON i.id = p.ar_ap_item_id
                 WHERE i.direction = 'receivable'
                   AND i.source_type IN ('ticket_distribution_recovery', 'compensation_fulfillment_recovery', 'amusement_domain_settlement',
                                         'partner_voucher')
                   AND i.counterparty_id = :merchant_id
                   AND COALESCE(i.project_id, (SELECT project_id FROM merchants WHERE id = :merchant_id)) = :project_id
                   AND p.payment_time >= :from_inclusive
                   AND p.payment_time < :to_exclusive
                UNION ALL
                SELECT up.id, up.amount_cent, up.payment_time, i.id, i.origin_item_id FROM up JOIN ar_ap_items i ON i.id = up.origin_item_id)
            SELECT id, ar_ap_item_id, amount_cent, payment_time FROM up WHERE origin_item_id IS NULL ORDER BY payment_time, id
            """;

    /**
     * 每条追收应收对应的原应付及份额（正数），五种取法见类注释。撤掉一张单据的数（InternalPriceRetroPosting#cancelCompensation）＝它的 arap_rtx_ 冲正行
     * 取反，减同后缀 arap_rtc_ 重述行的金额。
     */
    private static final String SHARES = """
            SELECT item, origin, SUM(cent) AS cent FROM (
                SELECT l.ar_ap_item_id AS item, l.reverses_item_id AS origin, i.amount_cent AS cent
                  FROM settlement_config_retro_ledger l JOIN ar_ap_items i ON i.id = l.ar_ap_item_id
                 WHERE l.ar_ap_item_id IN (:items) AND l.entry = 'reversal'
                UNION ALL
                SELECT t.adjustment_ref, COALESCE(vr.ar_ap_item_id, gr.ar_ap_item_id, cf.payable_item_id, al.ar_ap_item_id, si.ar_ap_item_id),
                       -t.impact_cent + COALESCE(x.amount_cent + COALESCE(rest.amount_cent, 0), 0)
                  FROM settlement_config_retro_items t
                  JOIN settlement_config_retro_ledger l ON l.ar_ap_item_id = t.adjustment_ref AND l.entry = 'adjust'
                  LEFT JOIN voucher_redemption_records vr ON t.document_type = 'points_voucher' AND vr.voucher_instance_id = t.document_id
                  LEFT JOIN voucher_redemption_records gr ON t.document_type = 'gift_voucher_redemption' AND gr.id = t.document_id
                  LEFT JOIN amusement_compensation_fulfillments cf ON t.document_type = 'compensation_fulfillment' AND cf.id = t.document_id
                  LEFT JOIN amusement_domain_settlement_lines al ON t.document_type = 'amusement_domain_settlement_line' AND al.id = t.document_id
                  LEFT JOIN settlement_bills ob ON t.document_type = 'pass_exclusive_verification'
                                               AND t.business_date BETWEEN ob.period_start AND ob.period_end
                                               AND (ob.project_id = t.project_id OR ob.project_id IS NULL)
                  LEFT JOIN settlement_items si ON si.bill_id = ob.id AND si.merchant_id = t.merchant_id AND si.distribution_method = 'exclusive_full'
                  LEFT JOIN internal_price_retro_reversals v ON v.application_id = t.application_id AND v.document_type = t.document_type
                                                            AND v.document_id = t.document_id
                  LEFT JOIN ar_ap_items x ON x.id = v.ar_ap_item_id AND left(x.id, 9) = 'arap_rtx_'
                  LEFT JOIN ar_ap_items rest ON rest.id = 'arap_rtc_' || substr(x.id, 10)
                 WHERE t.adjustment_ref IN (:items) AND t.phase = 'executed' AND t.impact_cent < 0
                UNION ALL
                SELECT i.id, si.ar_ap_item_id, -r.amount_cent
                  FROM ar_ap_items i
                  JOIN settlement_item_recoveries r ON r.item_id = i.source_id
                  JOIN settlement_items si ON si.bill_id = r.original_bill_id AND si.merchant_id = i.counterparty_id
                                          AND si.distribution_method = 'exclusive_full'
                 WHERE i.id IN (:items) AND i.source_type = 'ticket_distribution_recovery'
                UNION ALL
                SELECT i.id, x.origin_item_id, i.amount_cent
                  FROM ar_ap_items i JOIN ar_ap_items x ON x.id = i.source_id
                 WHERE i.id IN (:items) AND i.source_type = 'compensation_fulfillment_recovery'
                UNION ALL
                SELECT r.ar_ap_item_id, s.ar_ap_item_id, -r.amount_cent
                  FROM amusement_domain_settlement_lines r
                  JOIN amusement_domain_settlement_lines s ON s.verification_id = r.verification_id AND s.kind = 'settled'
                 WHERE r.ar_ap_item_id IN (:items) AND r.kind = 'reversed'
            ) x
             WHERE origin IS NOT NULL
             GROUP BY item, origin
            HAVING SUM(cent) > 0
             ORDER BY item, origin
            """;

    /** 原应付（含逐级回指它的重述行）上的各笔付款；原应付是追溯补差的，就是它自己。 */
    private static final String PAYMENTS = """
            WITH RECURSIVE line(id, origin) AS (
                SELECT id, id FROM ar_ap_items WHERE id IN (:origins)
                UNION ALL
                SELECT a.id, line.origin FROM ar_ap_items a JOIN line ON a.origin_item_id = line.id WHERE a.id NOT IN (:origins))
            SELECT line.origin, p.id, p.amount_cent, p.payment_time
              FROM line
              JOIN ar_ap_payments p ON p.ar_ap_item_id = line.id
             WHERE line.origin NOT IN (SELECT ar_ap_item_id FROM settlement_config_retro_ledger WHERE ar_ap_item_id IN (:origins) AND entry = 'adjust')
            UNION ALL
            SELECT i.id, i.id, i.amount_cent, l.created_at
              FROM settlement_config_retro_ledger l
              JOIN ar_ap_items i ON i.id = l.ar_ap_item_id
             WHERE l.ar_ap_item_id IN (:origins) AND l.entry = 'adjust'
             ORDER BY payment_time, id
            """;
}
