package com.complex.platform.settlement;

// 文件版本：V0.01

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Instant;
import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * 第十八批 DH 段第 395 条共用框架 E1-R1（V772）：申请状态与原因闭集、提交时与执行时两份明细并存、配置编号放宽到 80、票务差额与结算单追溯行的约束、
 * 五张配置表转正那一刻由触发器记下启用时刻（追-32、追-34）。每条违反约束的插入放在保存点里，夹具随测试事务回滚。
 */
@SpringBootTest(properties = {
        "spring.datasource.url=${SETTLE_TEST_DB_URL:jdbc:postgresql://127.0.0.1:5432/complex_test}",
        "spring.datasource.username=complex",
        "spring.datasource.password=${COMPLEX_DATABASE_PASSWORD:complex_dev_pwd}"
})
@Transactional
class RetroApplicationMigrationJdbcTests {

    @Autowired private JdbcTemplate jdbc;
    @Autowired private PlatformTransactionManager transactions;
    @Autowired private SettlementConfigScheduledActivationService activation;

    private final String s = UUID.randomUUID().toString().replace("-", "").substring(0, 10);

    /**
     * 约束与闭集：同一（申请, 单据类型, 单据编号）submitted、executed 各一条，第三条违反主键；status 写 rejected 违反 CHECK、写 abandoned 合法；
     * reason_category 为空违反 NOT NULL；config_id 长 80 的申请插得进（旧 48 位插不进）；ticket_retro_deltas 写 delta_cent=0 违反 CHECK。
     */
    @Test
    void applicationAndItemConstraints() {
        String app = application("scra_k1m_" + s, "c".repeat(80));
        assertThat(jdbc.queryForObject("SELECT length(config_id) FROM settlement_config_retro_applications WHERE id = ?", Integer.class, app))
                .isEqualTo(80);
        assertThatCode(() -> item(app, "submitted")).doesNotThrowAnyException();
        assertThatCode(() -> item(app, "executed")).doesNotThrowAnyException();
        assertThat(violates(() -> item(app, "executed"))).as("同一阶段同一单据第二条违反主键").isTrue();

        assertThat(violates(() -> jdbc.update("UPDATE settlement_config_retro_applications SET status = 'rejected' WHERE id = ?", app)))
                .as("rejected 不在状态闭集").isTrue();
        assertThatCode(() -> jdbc.update("UPDATE settlement_config_retro_applications SET status = 'abandoned' WHERE id = ?", app))
                .doesNotThrowAnyException();
        assertThat(violates(() -> jdbc.update("UPDATE settlement_config_retro_applications SET reason_category = NULL WHERE id = ?", app)))
                .as("原因分类必填").isTrue();
        assertThat(violates(() -> jdbc.update("UPDATE settlement_config_retro_applications SET reason_category = 'other' WHERE id = ?", app)))
                .as("原因分类三选一").isTrue();

        assertThat(violates(() -> jdbc.update("INSERT INTO ticket_retro_deltas (application_id, component, target_type, target_id, order_id,"
                + " delta_cent, executed_at) VALUES (?, 'route_fee', 'payment', ?, ?, 0, now())", app, "pay_k1m_" + s, "ord_k1m_" + s)))
                .as("票务差额不记 0").isTrue();
        assertThatCode(() -> jdbc.update("INSERT INTO ticket_retro_deltas (application_id, component, target_type, target_id, order_id,"
                + " delta_cent, executed_at) VALUES (?, 'route_fee', 'payment', ?, ?, 12, now())", app, "pay_k1m_" + s, "ord_k1m_" + s))
                .doesNotThrowAnyException();
    }

    /** 结算单追溯行：同一 (单, 申请, adjust, pooled, A 酒吧) 插 +12 与 −7 各一行成功（补一条、退一条，绝不净额）；再插 +5 违反唯一。 */
    @Test
    void billRetroLinesKeepOnePayAndOneCollect() {
        String app = application("scra_k1b_" + s, "cfg_k1b_" + s);
        String project = "prj_k1b_" + s;
        String bill = "sb_k1b_" + s;
        jdbc.update("INSERT INTO projects (id, venue_type, name, status, created_at, updated_at) VALUES (?, 'complex', '追溯约束综合体', 'active',"
                + " now(), now())", project);
        jdbc.update("INSERT INTO settlement_bills (id, project_id, period_start, period_end, status) VALUES (?, ?, DATE '2031-05-01',"
                + " DATE '2031-05-31', 'confirmed')", bill, project);

        assertThatCode(() -> line(bill, app, "a", 1200)).doesNotThrowAnyException();
        assertThatCode(() -> line(bill, app, "b", -700)).doesNotThrowAnyException();
        assertThat(violates(() -> line(bill, app, "c", 500))).as("同向第二条违反唯一").isTrue();
    }

    /**
     * 触发器：channel_fee_configs 插一行待生效（scheduled、非草案）→ 启用时刻为空；到日转正（activateDue 传入的时刻）→ 启用时刻等于传入时刻（不是
     * 数据库 now()）；再停用 → 启用时刻不变。
     */
    @Test
    void activatedAtIsStampedWhenScheduledRowGoesLive() {
        String project = "prj_k1t_" + s;
        String id = "cfc_k1t_" + s;
        jdbc.update("INSERT INTO projects (id, venue_type, name, status, created_at, updated_at) VALUES (?, 'complex', '启用时刻综合体', 'active',"
                + " now(), now())", project);
        jdbc.update("INSERT INTO channel_fee_configs (id, project_id, channel, fee_bps, effective_from, status, is_draft)"
                + " VALUES (?, ?, ?, 30, ?, 'scheduled', FALSE)", id, project, "k1t_" + s, LocalDate.now().minusDays(1));
        assertThat(activatedAt(id)).isNull();

        Instant at = Instant.now().plus(2, ChronoUnit.HOURS).truncatedTo(ChronoUnit.MICROS);
        activation.activateDue(at);
        assertThat(jdbc.queryForObject("SELECT status FROM channel_fee_configs WHERE id = ?", String.class, id)).isEqualTo("active");
        assertThat(activatedAt(id)).isEqualTo(at);

        jdbc.update("UPDATE channel_fee_configs SET status = 'inactive', updated_at = ? WHERE id = ?",
                java.sql.Timestamp.from(at.plus(1, ChronoUnit.DAYS)), id);
        assertThat(activatedAt(id)).isEqualTo(at);
    }

    private Instant activatedAt(String id) {
        java.sql.Timestamp at = jdbc.queryForObject("SELECT activated_at FROM channel_fee_configs WHERE id = ?", java.sql.Timestamp.class, id);
        return at == null ? null : at.toInstant();
    }

    private String application(String id, String configId) {
        jdbc.update("INSERT INTO settlement_config_retro_applications (id, config_type, config_id, retro_from, retro_to, reason, status,"
                + " submitted_by, reason_category) VALUES (?, 'channel_fee', ?, DATE '2026-11-01', DATE '2026-11-30', '约束', 'pending_review',"
                + " 'usr_k1m', 'late_contract')", id, configId);
        return id;
    }

    private void item(String app, String phase) {
        jdbc.update("INSERT INTO settlement_config_retro_items (application_id, phase, document_type, document_id, business_date,"
                + " original_amount_cent, retro_amount_cent, impact_cent) VALUES (?, ?, 'ticket', ?, DATE '2026-11-20', 100, 120, 20)",
                app, phase, "doc_k1m_" + s);
    }

    private void line(String bill, String app, String tag, long amount) {
        jdbc.update("INSERT INTO settlement_bill_retro_lines (id, bill_id, application_id, line_type, kind, merchant_id, amount_cent)"
                + " VALUES (?, ?, ?, 'adjust', 'pooled', ?, ?)", "sbrl_k1b_" + tag + "_" + s, bill, app, "bar_k1b_a_" + s, amount);
    }

    /** 在保存点里执行，违反约束（含 NOT NULL、CHECK、唯一、主键）返回真并回到保存点。 */
    private boolean violates(Runnable statement) {
        TransactionTemplate nested = new TransactionTemplate(transactions);
        nested.setPropagationBehavior(TransactionDefinition.PROPAGATION_NESTED);
        try {
            nested.executeWithoutResult(tx -> statement.run());
            return false;
        } catch (DataIntegrityViolationException expected) {
            return true;
        }
    }
}
