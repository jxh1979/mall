package com.complex.platform.settlement;

// 文件版本：V0.01

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;

import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * 第十八批 DH 段第 395 条 SVC-R1（V773）：逐票追溯记录表的主键与 CHECK、只授 SELECT/INSERT；调整表新列不填时为 0。每条违反约束的插入放在保存点里，
 * 夹具随测试事务回滚。旧库没有这些表与列，红。
 */
@SpringBootTest(properties = {
        "spring.datasource.url=${SETTLE_TEST_DB_URL:jdbc:postgresql://127.0.0.1:5432/complex_test}",
        "spring.datasource.username=complex",
        "spring.datasource.password=${COMPLEX_DATABASE_PASSWORD:complex_dev_pwd}"
})
@Transactional
class SingleBarServiceFeeRetroMigrationTests {

    @Autowired private JdbcTemplate jdbc;
    @Autowired private PlatformTransactionManager transactions;

    private final String s = UUID.randomUUID().toString().replace("-", "").substring(0, 10);

    @Test
    void ticketRetroKeysChecksAndGrants() {
        assertThat(jdbc.queryForObject("SELECT to_regclass('single_bar_service_fee_ticket_retros') IS NOT NULL", Boolean.class))
                .as("逐票追溯记录表").isTrue();
        String month = month();
        String ticket = ticket(month, "a");
        String app = application();
        assertThatCode(() -> retro(ticket, app, month, 4000)).doesNotThrowAnyException();
        assertThat(violates(() -> retro(ticket, app, month, 4100))).as("同一 (票, 申请) 第二行违反主键").isTrue();
        String app2 = application();
        assertThat(violates(() -> retro(ticket, app2, month, -1))).as("fee_cent 不得为负").isTrue();
        assertThat(jdbc.queryForObject("SELECT locks_month_cap FROM single_bar_service_fee_ticket_retros WHERE parent_ticket_id = ? AND application_id = ?",
                Boolean.class, ticket, app)).as("locks_month_cap 默认假").isFalse();

        Boolean role = jdbc.queryForObject("SELECT EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'complex_app')", Boolean.class);
        if (Boolean.TRUE.equals(role)) {
            for (String privilege : List.of("SELECT", "INSERT")) {
                assertThat(jdbc.queryForObject("SELECT has_table_privilege('complex_app', 'single_bar_service_fee_ticket_retros', '" + privilege + "')",
                        Boolean.class)).as(privilege).isTrue();
            }
            for (String privilege : List.of("UPDATE", "DELETE")) {
                assertThat(jdbc.queryForObject("SELECT has_table_privilege('complex_app', 'single_bar_service_fee_ticket_retros', '" + privilege + "')",
                        Boolean.class)).as("%s 不授", privilege).isFalse();
            }
        }
    }

    @Test
    void adjustmentNewColumnsDefaultToZero() {
        assertThat(jdbc.queryForList("""
                SELECT column_name FROM information_schema.columns
                 WHERE table_name = 'single_bar_service_fee_adjustments' AND column_name IN ('carried_cent', 'supplement_cent', 'reopened_cent',
                       'retro_due_cent', 'retro_application_id')
                """, String.class)).as("调整表新列").hasSize(5);
        String month = month();
        String refund = "sbfm_k8_r_" + s;
        jdbc.update("""
                INSERT INTO single_bar_service_fee_adjustments (refund_id, month_id, accounting_period, before_cent, after_cent, pending_cut_cent,
                    refund_due_cent) VALUES (?, ?, '2031-05', 100, 50, 50, 0)""", refund, month);
        assertThat(jdbc.queryForList("""
                SELECT carried_cent, supplement_cent, reopened_cent, retro_due_cent FROM single_bar_service_fee_adjustments WHERE refund_id = ?
                """, refund).getFirst().values()).extracting(v -> ((Number) v).longValue()).containsExactly(0L, 0L, 0L, 0L);
        assertThat(jdbc.queryForObject("SELECT retro_application_id FROM single_bar_service_fee_adjustments WHERE refund_id = ?", String.class, refund))
                .isNull();
        assertThat(violates(() -> jdbc.update("UPDATE single_bar_service_fee_adjustments SET supplement_cent = -1 WHERE refund_id = ?", refund)))
                .as("补收额不得为负").isTrue();
        assertThat(jdbc.queryForObject("SELECT posted_retro_cent FROM single_bar_service_fee_months WHERE id = ?", Long.class, month)).isZero();
    }

    private String month() {
        String project = "prj_k8m_" + s;
        String bar = "bar_k8m_" + s;
        jdbc.update("INSERT INTO projects (id, venue_type, name, status, created_at, updated_at) VALUES (?, 'complex', '服务费迁移综合体', 'active', now(), now())"
                + " ON CONFLICT DO NOTHING", project);
        jdbc.update("INSERT INTO merchants (id, merchant_name, merchant_type, project_id, status, created_at, updated_at) VALUES (?, '服务费迁移酒吧', 'bar', ?,"
                + " 'active', now(), now()) ON CONFLICT DO NOTHING", bar, project);
        String id = "sbfm_k8m_" + s;
        jdbc.update("INSERT INTO single_bar_service_fee_months (id, project_id, bar_merchant_id, billing_month) VALUES (?, ?, ?, DATE '2031-05-01')"
                + " ON CONFLICT DO NOTHING", id, project, bar);
        return id;
    }

    private String ticket(String month, String tag) {
        String id = "tk_k8m_" + tag + "_" + s;
        jdbc.update("INSERT INTO single_bar_service_fee_tickets (parent_ticket_id, order_id, month_id, base_cent, config_id, fee_bps, fee_cent)"
                + " VALUES (?, ?, ?, 50000, 'csfc_k8m', 500, 2500)", id, "ord_k8m_" + s, month);
        return id;
    }

    private String application() {
        String id = "scra_k8m_" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
        jdbc.update("INSERT INTO settlement_config_retro_applications (id, config_type, config_id, retro_from, retro_to, reason, status, submitted_by,"
                + " reason_category) VALUES (?, 'comprehensive_service_fee', 'csfc_k8m', DATE '2031-05-01', DATE '2031-05-31', '约束', 'pending_review',"
                + " 'usr_k8m', 'late_contract')", id);
        return id;
    }

    private void retro(String ticket, String app, String month, long fee) {
        jdbc.update("""
                INSERT INTO single_bar_service_fee_ticket_retros (parent_ticket_id, application_id, month_id, config_id, fee_bps, fee_cent,
                    prev_config_id, prev_fee_cent, executed_at) VALUES (?, ?, ?, 'csfc_k8m_new', 800, ?, 'csfc_k8m', 2500, clock_timestamp())""",
                ticket, app, month, fee);
    }

    /** 在保存点里执行，违反约束返回真并回到保存点。 */
    private boolean violates(Runnable statement) {
        TransactionTemplate nested = new TransactionTemplate(transactions);
        nested.setPropagationBehavior(TransactionDefinition.PROPAGATION_NESTED);
        try {
            nested.executeWithoutResult(tx -> {
                statement.run();
                tx.setRollbackOnly();
            });
            return false;
        } catch (org.springframework.dao.DataAccessException expected) {
            return true;
        }
    }
}
