package com.complex.platform.settlement;

// 文件版本：V0.01

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.transaction.annotation.Transactional;

/**
 * 第十八批 DH 段第 395 条 E1-R9：票务固化额追溯差额的共用件——池快照 asOf（严格早于执行时刻才叠加、版本号随差额换）、结算事实差额片段
 * FACT_DELTA（冲正行按同一核销取反）、池快照差额片段 SNAPSHOT_DELTA（取事实时刻与截止较晚者）、补分轮只写「目标 − 已写」。
 */
@SpringBootTest(properties = {
        "spring.datasource.url=${SETTLE_TEST_DB_URL:jdbc:postgresql://127.0.0.1:5432/complex_test}",
        "spring.datasource.username=complex",
        "spring.datasource.password=${COMPLEX_DATABASE_PASSWORD:complex_dev_pwd}"
})
@Transactional
class TicketRetroDeltasTests {

    private static final Instant DEC_04 = Instant.parse("2015-12-04T02:00:00Z");
    private static final Instant DEC_05 = Instant.parse("2015-12-05T02:00:00Z");
    private static final Instant DEC_06 = Instant.parse("2015-12-06T02:00:00Z");
    private static final Instant DEC_10 = Instant.parse("2015-12-10T02:00:00Z");
    private static final Instant DEC_20 = Instant.parse("2015-12-20T02:00:00Z");

    @Autowired private JdbcTemplate jdbc;
    @Autowired private NamedParameterJdbcTemplate named;
    @Autowired private TicketRetroDeltas deltas;

    private final String s = UUID.randomUUID().toString().replace("-", "").substring(0, 10);

    /** 池快照 route_fee 60，差额 −22（12-05 执行）、+10（12-20 执行）：asOf 只叠加执行时刻严格早于 t 的。 */
    @Test
    void asOfAddsDeltasExecutedStrictlyBefore() {
        JdbcPassPoolRepository.Snapshot base = snapshot(List.of(
                new JdbcPassPoolRepository.RetroDelta("route_fee", -22L, DEC_05, "a1", "c1"),
                new JdbcPassPoolRepository.RetroDelta("route_fee", 10L, DEC_20, "a2", "c2")));

        assertThat(base.asOf(DEC_06).routeFeeCent()).isEqualTo(38L);
        assertThat(base.asOf(DEC_20.plusSeconds(86_400L)).routeFeeCent()).isEqualTo(48L);
        assertThat(base.asOf(DEC_04).routeFeeCent()).isEqualTo(60L);
        assertThat(base.asOf(DEC_05).routeFeeCent()).as("执行时刻本身不叠加（严格早于）").isEqualTo(60L);
        assertThat(base.asOf(DEC_06).retroDeltas()).isEmpty();
    }

    /** 核销事实差额 −22，同 verification_id 的冲正行经 FACT_DELTA 得 +22；先写差额后有冲正、先有冲正后写差额都合计 0。 */
    @Test
    void reversalFactNegatesTheVerificationDelta() {
        String app = app();
        String vid = "vrf_k3d_" + s;
        assertThat(factDelta(vid, "verification_reversed", DEC_10)).as("先有冲正、还没写差额").isZero();

        deltas.insert(exec(app, 1, DEC_05), "route_fee", "settlement_fact", "st_vs_" + vid, "o_k3d_" + s, null, -22L);

        assertThat(factDelta(vid, "verification_settled", DEC_10)).isEqualTo(-22L);
        assertThat(factDelta(vid, "verification_reversed", DEC_10)).isEqualTo(22L);
        assertThat(factDelta(vid, "verification_settled", DEC_10) + factDelta(vid, "verification_reversed", DEC_10)).isZero();
        assertThat(factDelta(vid, "verification_settled", DEC_05)).as("截止在执行时刻本身不取").isZero();
        assertThat(factDelta(vid, "verification_settled", null)).as("截止为空一条不取").isZero();
    }

    /** 池快照 sales_fee 差额 +200（12-05 执行）：12-04 的事实读 0、12-06 的读 200；截止 12-10 时 12-04 的事实也读 200。 */
    @Test
    void snapshotDeltaTakesTheLaterOfFactTimeAndCutoff() {
        String app = app();
        String ticket = "tk_k3d_" + s;
        deltas.insert(exec(app, 1, DEC_05), "sales_fee", "pool_snapshot", ticket, "o_k3d_" + s, null, 200L);

        assertThat(snapshotDelta(ticket, DEC_04, null)).isZero();
        assertThat(snapshotDelta(ticket, DEC_06, null)).isEqualTo(200L);
        assertThat(snapshotDelta(ticket, DEC_04, DEC_10)).isEqualTo(200L);
    }

    /** asOf 换版本号（预估成本 P0 → v）；补分：第 1 轮写 −17、第 2 轮目标 −22 只写 −5；同一（申请, 轮次, 目标）再写撞主键。 */
    @Test
    void asOfSwitchesConfigAndRoundsWriteOnlyTheIncrement() {
        JdbcPassPoolRepository.Snapshot base = snapshot(List.of(
                new JdbcPassPoolRepository.RetroDelta("gift_cost", -30L, DEC_05, "a1", "v")));
        assertThat(base.asOf(DEC_06).giftCostConfigId()).isEqualTo("v");
        assertThat(base.asOf(DEC_06).giftCostCent()).isEqualTo(470L);
        assertThat(base.asOf(DEC_05).giftCostConfigId()).isEqualTo("P0");

        String app = app();
        String ticket = "tk_k3w_" + s;
        deltas.insert(exec(app, 1, DEC_05), "gift_cost", "pool_snapshot", ticket, "o_k3d_" + s, null, -17L);
        assertThat(deltas.written(app, "gift_cost", "pool_snapshot", ticket)).isEqualTo(-17L);
        deltas.insert(exec(app, 2, DEC_20), "gift_cost", "pool_snapshot", ticket, "o_k3d_" + s, null,
                -22L - deltas.written(app, "gift_cost", "pool_snapshot", ticket));
        assertThat(jdbc.queryForList("SELECT round_no || ':' || delta_cent FROM ticket_retro_deltas WHERE application_id = ? ORDER BY round_no",
                String.class, app)).containsExactly("1:-17", "2:-5");
        assertThat(deltas.written(app, "gift_cost", "pool_snapshot", ticket)).isEqualTo(-22L);
        assertThatThrownBy(() -> deltas.insert(exec(app, 2, DEC_20), "gift_cost", "pool_snapshot", ticket, "o_k3d_" + s, null, -1L))
                .isInstanceOf(DuplicateKeyException.class);
    }

    private JdbcPassPoolRepository.Snapshot snapshot(List<JdbcPassPoolRepository.RetroDelta> retroDeltas) {
        return new JdbcPassPoolRepository.Snapshot("tk_" + s, "prj_" + s, 1, 1, 10_000L, 0L, 60L, 300L, "S0", 500L, "P0", 0L,
                "tdsv_factory", DEC_04.minusSeconds(86_400L * 365), List.of("m1"), List.of(), retroDeltas);
    }

    private String app() {
        String id = "scra_k3d_" + s;
        jdbc.update("INSERT INTO settlement_config_retro_applications (id, config_type, config_id, retro_from, retro_to, reason, status,"
                + " submitted_by, reason_category, fee_label) VALUES (?, 'channel_fee', ?, DATE '2015-11-01', DATE '2015-11-30', '差额共用件',"
                + " 'executed', 'usr_k3d', 'late_contract', '支付通路费') ON CONFLICT (id) DO NOTHING", id, "cfc_k3d_" + s);
        return id;
    }

    private static SettlementConfigRetroRecalculator.RetroExecution exec(String app, int round, Instant at) {
        return new SettlementConfigRetroRecalculator.RetroExecution(app, null, "支付通路费", at, false, null, "2015-12", round, null,
                Map.of(), 0L, null);
    }

    /** 一条核销事实（或同一核销的冲正）经 FACT_DELTA 读到的通路费差额。 */
    private long factDelta(String vid, String type, Instant cutoff) {
        String id = "verification_reversed".equals(type) ? "st_vr_k3d_" + s : "st_vs_" + vid;
        return named.queryForObject("SELECT " + TicketRetroDeltas.FACT_DELTA.formatted("route_fee", "st")
                + " FROM (VALUES (CAST(:id AS text), CAST(:type AS text), CAST(:vid AS text))) AS st(id, transaction_type, verification_id)",
                new MapSqlParameterSource().addValue("id", id).addValue("type", type).addValue("vid", vid)
                        .addValue("retro_cutoff", cutoff == null ? null : Timestamp.from(cutoff), java.sql.Types.TIMESTAMP), Long.class);
    }

    private long snapshotDelta(String ticket, Instant factAt, Instant cutoff) {
        return named.queryForObject("SELECT " + TicketRetroDeltas.SNAPSHOT_DELTA.formatted("sales_fee", "CAST(:tk AS text)",
                        "CAST(:at AS timestamptz)"),
                new MapSqlParameterSource().addValue("tk", ticket).addValue("at", Timestamp.from(factAt))
                        .addValue("retro_cutoff", cutoff == null ? null : Timestamp.from(cutoff), java.sql.Types.TIMESTAMP), Long.class);
    }
}
