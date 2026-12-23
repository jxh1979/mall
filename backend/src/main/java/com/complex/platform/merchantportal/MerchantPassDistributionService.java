package com.complex.platform.merchantportal;

// 文件版本：V0.01

import com.complex.platform.access.AuthorizationService;
import com.complex.platform.common.Strings;
import com.complex.platform.common.api.ApiException;
import com.complex.platform.common.api.PageResponse;
import java.math.BigDecimal;
import java.util.List;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;

/**
 * 第 660 条 商户专区通票分账明细（ENUM:52「通票分账的计算规则对该酒吧主理人完全可见，包括本店当期核销入场人数、本店在第二段的排名与流量名次、
 * 本店适用的第一段固定额或单价、以及每一张票本店能分到多少；仅其他酒吧分得的具体金额不对其开放」；BSM:1796「主理人侧只看不改」）。
 * 只读本店自己的逐份结果，别家只给参与家数；准入照 {@link MerchantZoneNoticeService}。
 */
@Service
public class MerchantPassDistributionService {

    private static final String VIEW = "merchant.portal.settlement.view";

    /** 平台统一出的结算单不分项目，projectName 为空。 */
    public record Bill(String billId, String month, String projectName) {
    }

    /**
     * 一张票的一份（第几人份、第几次入场）。status：settled 已核销分得、unverified 未核销不分、suspended 暂挂待补配、resumed 补配后续算。
     * 第一段只有 rule 两项，第二段只有参与家数、本票内名次、适用比例（百分数）与第二段余额，只有两家参与时后两项为空。
     */
    public record PassShare(String ticketNo, String ticketName, int personNo, int visitNo, int segment, String ruleType, Long ruleAmountCent,
                        Integer participantCount, Integer rankNo, BigDecimal sharePct, Long segmentPoolCent, long amountCent, String status) {
    }

    /** flowRank 为空＝本店当月在第二段没有分得，没编流量名次。没有可看的单时除 bills 为空数组外其余都空。 */
    public record PassDistribution(List<Bill> bills, String billId, Integer guestCount, Integer flowRank, Long totalAmountCent,
                                   PageResponse<PassShare> items) {
    }

    private record Summary(int guestCount, Integer flowRank, long totalAmountCent, long rows) {
    }

    private final NamedParameterJdbcTemplate jdbc;
    private final AuthorizationService auth;

    public MerchantPassDistributionService(NamedParameterJdbcTemplate jdbc, AuthorizationService auth) {
        this.jdbc = jdbc;
        this.auth = auth;
    }

    public PassDistribution distribution(String billId, int page, int size) {
        auth.requirePermission(VIEW);
        String merchant = auth.currentMerchantIdQuietly()
                .orElseThrow(() -> ApiException.forbidden("MERCHANT_SCOPE_REQUIRED", "此操作必须在商户范围内进行"));
        MapSqlParameterSource params = new MapSqlParameterSource("merchant", merchant);
        // 与「结算往来」里本店在该单的应付（含超池补贴那笔）同一时刻出现；本店在该单没有应付的，过账即可看。
        List<Bill> bills = jdbc.query("""
                SELECT b.id, to_char(b.period_start, 'YYYY-MM') AS month, p.name
                  FROM settlement_bills b LEFT JOIN projects p ON p.id = b.project_id
                 WHERE b.status = 'settled'
                   AND b.id IN (SELECT bill_id FROM pass_pool_unit_results WHERE merchant_id = :merchant)
                   AND NOT EXISTS (SELECT 1 FROM internal_payable_schedules s JOIN ar_ap_items a ON a.id = s.ar_ap_item_id
                                     JOIN settlement_items i ON i.id = a.source_id
                                    WHERE s.counterparty_id = :merchant AND s.visible_at > now() AND i.bill_id = b.id)
                 ORDER BY b.period_start DESC, b.id
                """, params, (rs, i) -> new Bill(rs.getString(1), rs.getString(2), rs.getString(3)));
        String wanted = Strings.trimToNull(billId);
        String bill = wanted == null ? bills.stream().map(Bill::billId).findFirst().orElse(null) : wanted;
        if (bill == null) {
            return new PassDistribution(bills, null, null, null, null, null);
        }
        if (bills.stream().noneMatch(b -> b.billId().equals(bill))) {
            throw ApiException.notFound("SETTLEMENT_BILL_NOT_FOUND", "没有这张可查看的通票分账单");
        }
        int safePage = Math.max(1, page);
        int safeSize = Math.min(200, Math.max(1, size));
        params.addValue("bill", bill).addValue("limit", safeSize).addValue("offset", (long) (safePage - 1) * safeSize);
        // 人数每行同值，取最大不相加；续算行记的是原月人数，不算本月。只在第一段的店从结算明细取。
        Summary summary = jdbc.queryForObject("""
                SELECT count(*) AS rows, COALESCE(sum(amount_cent) FILTER (WHERE verified), 0) AS total_amount_cent,
                       COALESCE(max(entry_people) FILTER (WHERE segment = 2 AND status <> 'resumed'),
                                (SELECT max(guest_count) FROM settlement_items WHERE bill_id = :bill AND merchant_id = :merchant
                                    AND distribution_method IN ('by_venue_per_guest', 'by_fixed_amount')), 0) AS guest_count,
                       (SELECT max(rank_no) FROM settlement_items WHERE bill_id = :bill AND merchant_id = :merchant
                           AND distribution_method = 'by_rank_tier') AS flow_rank
                  FROM pass_pool_unit_results WHERE bill_id = :bill AND merchant_id = :merchant
                """, params, (rs, i) -> new Summary(rs.getInt("guest_count"), (Integer) rs.getObject("flow_rank"),
                rs.getLong("total_amount_cent"), rs.getLong("rows")));
        // 未核销行库里记的是减除额，不是本店所得，回 0。
        List<PassShare> items = jdbc.query("""
                SELECT COALESCE(t.ticket_no, r.ticket_instance_id) AS ticket_no, tt.ticket_name, r.slot_index, r.visit_no, r.segment,
                       f.rule_type, f.amount_cent AS rule_amount_cent,
                       CASE WHEN r.segment = 2 THEN (SELECT count(*)::int FROM pass_pool_unit_results o
                             WHERE o.bill_id = r.bill_id AND o.ticket_instance_id = r.ticket_instance_id AND o.slot_index = r.slot_index
                               AND o.visit_no = r.visit_no AND o.segment = 2) END AS participant_count,
                       r.rank_no, r.pct, r.segment_pool_cent, CASE WHEN r.verified THEN r.amount_cent ELSE 0 END AS amount_cent,
                       CASE WHEN r.verified THEN r.status ELSE 'unverified' END AS status
                  FROM pass_pool_unit_results r
                  LEFT JOIN ticket_instances t ON t.id = r.ticket_instance_id
                  LEFT JOIN ticket_types tt ON tt.id = t.ticket_type_id
                  LEFT JOIN pass_pool_snapshot_first_segment f ON r.segment = 1 AND f.ticket_instance_id = r.ticket_instance_id
                       AND f.merchant_id = r.merchant_id
                 WHERE r.bill_id = :bill AND r.merchant_id = :merchant
                 ORDER BY 1, r.slot_index, r.visit_no
                 LIMIT :limit OFFSET :offset
                """, params, (rs, i) -> {
            Integer participants = (Integer) rs.getObject("participant_count");
            // 只有两家时，比例或余额配上本店分得就能算出另一家的金额（结算 PRD §5.1a），两项都不给。
            boolean pair = Integer.valueOf(2).equals(participants);
            return new PassShare(rs.getString("ticket_no"), rs.getString("ticket_name"), rs.getInt("slot_index"),
                    rs.getInt("visit_no"), rs.getInt("segment"), rs.getString("rule_type"), (Long) rs.getObject("rule_amount_cent"),
                    participants, (Integer) rs.getObject("rank_no"), pair ? null : rs.getBigDecimal("pct"),
                    pair ? null : (Long) rs.getObject("segment_pool_cent"), rs.getLong("amount_cent"), rs.getString("status"));
        });
        return new PassDistribution(bills, bill, summary.guestCount(), summary.flowRank(), summary.totalAmountCent(),
                new PageResponse<>(items, safePage, safeSize, summary.rows()));
    }
}
