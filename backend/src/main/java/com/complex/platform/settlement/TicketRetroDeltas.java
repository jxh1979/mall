package com.complex.platform.settlement;

// 文件版本：V0.02

import com.complex.platform.settlement.SettlementConfigRetroRecalculator.RetroDocument;
import com.complex.platform.settlement.SettlementConfigRetroRecalculator.RetroExecution;
import java.sql.Timestamp;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;

/**
 * 第十八批 DH 段第 395 条 E1-R9：票务固化额追溯差额（通路费、佣金、预估成本、通票服务费共用）怎么写、怎么按时刻叠加读。
 *
 * <p>差额只插不改（追-2、追-13）：原单、原快照一分不动，新数＝原数＋执行时刻早于读取时刻的差额（追-73「以后直接按新数」、追-76）。
 * 冲正行的差额恒为原核销行之反，不写镜像行；先冲后追、先追后冲都对。读池快照见 {@link JdbcPassPoolRepository.Snapshot#asOf}。
 */
@Repository
public class TicketRetroDeltas {

    /**
     * 结算事实行的差额：%1$s＝费种，%2$s＝事实行别名；:retro_cutoff 为空即一条不取（当月结算、撤销追收都只看核销那一刻有效的数，追-49、追-51）。
     */
    public static final String FACT_DELTA = """
            (COALESCE((SELECT SUM(rd.delta_cent) FROM ticket_retro_deltas rd
                        WHERE rd.component = '%1$s' AND rd.target_type = 'settlement_fact'
                          AND rd.target_id = CASE %2$s.transaction_type WHEN 'verification_reversed' THEN 'st_vs_' || %2$s.verification_id
                                                                         ELSE %2$s.id END
                          AND rd.executed_at < CAST(:retro_cutoff AS timestamptz)), 0)
             * CASE %2$s.transaction_type WHEN 'verification_reversed' THEN -1 ELSE 1 END)""";

    /** 池快照某费种的差额：%1$s＝费种，%2$s＝票编号表达式，%3$s＝事实时刻表达式；取「事实时刻与 :retro_cutoff 较晚者」之前执行的。 */
    public static final String SNAPSHOT_DELTA = """
            COALESCE((SELECT SUM(rd.delta_cent) FROM ticket_retro_deltas rd
                       WHERE rd.component = '%1$s' AND rd.target_type = 'pool_snapshot' AND rd.target_id = %2$s
                         AND rd.executed_at < GREATEST(%3$s, CAST(:retro_cutoff AS timestamptz))), 0)""";

    /**
     * 第十八批 DH 段第 395 条 E1C-R4（追-73；2026-12-02 E1C-Q4「也按比例打折」）：执行时还没落账的非池部分（ticket 行）摊给执行之后才落账的事实——
     * 每行差额按「事实金额 ÷ base_cent」摊（四舍五入同 MoneyRounding.prorate）。%1$s＝费种，%2$s＝事实行别名，%3$s＝事实金额表达式。
     * 只取执行时刻早于本行落账时刻的（冲正行按原核销行的落账时刻判；冲正行金额恒为原核销额之反，摊额随之取反）；执行时已落账的事实走
     * {@link #FACT_DELTA}，两者以落账时刻与执行时刻先后分、互斥，与 :retro_cutoff 无关。
     * // ponytail: 核销事务在执行取时刻之前开始、却在执行提交之后才落账的那一笔两边都不算（追-24 极端）；要堵就让核销落账先取全局执行锁的共享锁。
     */
    public static final String TICKET_DELTA = """
            COALESCE((SELECT SUM(ROUND(rd.delta_cent::numeric * (%3$s) / rd.base_cent)) FROM ticket_retro_deltas rd
                       WHERE rd.component = '%1$s' AND rd.target_type = 'ticket'
                         AND rd.target_id = COALESCE(%2$s.parent_ticket_id, %2$s.entitlement_id)
                         AND rd.executed_at < CASE %2$s.transaction_type
                                                WHEN 'verification_reversed' THEN (SELECT ov.created_at FROM settlement_transactions ov
                                                                                    WHERE ov.id = 'st_vs_' || %2$s.verification_id)
                                                ELSE %2$s.created_at END), 0)""";

    private final NamedParameterJdbcTemplate jdbc;

    public TicketRetroDeltas(NamedParameterJdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** 写一行本轮差额；0 不写。同一（申请, 轮次, 费种, 目标）再写撞主键（补分轮只写「目标 − 已写」，E1-R21）。 */
    public void insert(RetroExecution exec, String component, String targetType, String targetId, String orderId, RetroDocument doc,
                       long deltaCent) {
        insert(exec, component, targetType, targetId, orderId, doc, deltaCent, null);
    }

    /**
     * 同上，另记 base_cent：ticket 行是本轮执行时该票还没落账的非池未退金额（E1C-R3 c）；receipt 行（门票以外的一笔收款，order_id 也写收款编号）是执行时
     * 扣掉已退的净额，以后的退款按比例冲回（1113-R5）。
     */
    public void insert(RetroExecution exec, String component, String targetType, String targetId, String orderId, RetroDocument doc,
                       long deltaCent, Long baseCent) {
        if (deltaCent == 0L) {
            return;
        }
        jdbc.update("""
                INSERT INTO ticket_retro_deltas (application_id, round_no, component, target_type, target_id, order_id, document_type,
                    document_id, delta_cent, base_cent, executed_at)
                VALUES (:app, :round, :component, :target_type, :target_id, :order_id, :document_type, :document_id, :delta, :base, :at)
                """, new MapSqlParameterSource().addValue("app", exec.applicationId()).addValue("round", exec.round())
                .addValue("component", component).addValue("target_type", targetType).addValue("target_id", targetId)
                .addValue("order_id", orderId).addValue("document_type", doc == null ? null : doc.documentType())
                .addValue("document_id", doc == null ? null : doc.documentId()).addValue("delta", deltaCent)
                .addValue("base", baseCent).addValue("at", Timestamp.from(exec.executedAt())));
    }

    /** 本申请此前各轮已写到该目标的差额之和。 */
    public long written(String applicationId, String component, String targetType, String targetId) {
        Long sum = jdbc.queryForObject("""
                SELECT COALESCE(SUM(delta_cent), 0) FROM ticket_retro_deltas
                 WHERE application_id = :app AND component = :component AND target_type = :target_type AND target_id = :target_id
                """, new MapSqlParameterSource().addValue("app", applicationId).addValue("component", component)
                .addValue("target_type", targetType).addValue("target_id", targetId), Long.class);
        return sum == null ? 0L : sum;
    }
}
