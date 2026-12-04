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
 * 第十八批 DH 段第 395 条 E1P-R1（V774）：发券锁价三列的成对约束、价目每份件数、逐笔冲回表主键、两张新表只授 SELECT/INSERT、
 * 抽成快照来源种类列宽。违反约束的插入放在保存点里，夹具随测试事务回滚。旧库没有这些列与表、列宽 16，红。
 */
@SpringBootTest(properties = {
        "spring.datasource.url=${SETTLE_TEST_DB_URL:jdbc:postgresql://127.0.0.1:5432/complex_test}",
        "spring.datasource.username=complex",
        "spring.datasource.password=${COMPLEX_DATABASE_PASSWORD:complex_dev_pwd}"
})
@Transactional
class InternalPriceRetroMigrationJdbcTests {

    @Autowired private JdbcTemplate jdbc;
    @Autowired private PlatformTransactionManager transactions;

    private final String s = UUID.randomUUID().toString().replace("-", "").substring(0, 10);

    @Test
    void voucherPriceLockNeedsIssueDate() {
        String merchant = merchant();
        String definition = "vd_e1p_" + s;
        jdbc.update("""
                INSERT INTO voucher_definitions (id, name, voucher_kind, redeem_method, settlement_mode, merchant_id, face_value_cent,
                    internal_price_cent, status) VALUES (?, '迁移券', 'merchant_discount', 'in_store_staff', 'internal_price', ?, 1000, 800, 'active')""",
                definition, merchant);
        assertThat(violates(() -> instance(definition, "a", "8000", "NULL"))).as("只填锁价不填发券日").isTrue();
        assertThat(violates(() -> instance(definition, "b", "NULL", "DATE '2031-05-01'"))).as("只填发券日不填锁价").isTrue();
        assertThatCode(() -> instance(definition, "c", "8000", "DATE '2031-05-01'")).doesNotThrowAnyException();
        assertThatCode(() -> instance(definition, "d", "NULL", "NULL")).as("营销赠发不锁").doesNotThrowAnyException();
        assertThat(jdbc.queryForList("""
                SELECT column_name FROM information_schema.columns
                 WHERE table_name = 'voucher_redemption_records' AND column_name IN ('business_date', 'payer_entity_id')
                """, String.class)).as("核销记录两列").hasSize(2);
    }

    @Test
    void catalogPackQuantityMustBePositive() {
        String merchant = merchant();
        String id = "ipc_e1p_" + s;
        jdbc.update("INSERT INTO internal_price_catalog (id, item_code, merchant_id, category, item_name, price_cent, status, is_draft)"
                + " VALUES (?, ?, ?, 'drink', '迁移啤酒', 3000, 'inactive', FALSE)", id, "e1p_item_" + s, merchant);
        assertThat(jdbc.queryForObject("SELECT pack_quantity FROM internal_price_catalog WHERE id = ?", Integer.class, id)).as("默认一份 1 件").isEqualTo(1);
        assertThat(violates(() -> jdbc.update("UPDATE internal_price_catalog SET pack_quantity = 0 WHERE id = ?", id))).as("pack_quantity=0").isTrue();
    }

    @Test
    void reversalOncePerDocumentAndAppendOnlyGrants() {
        String app = "scra_e1p_" + s;
        jdbc.update("INSERT INTO settlement_config_retro_applications (id, config_type, config_id, retro_from, retro_to, reason, status, submitted_by,"
                + " reason_category) VALUES (?, 'internal_price_item', 'ipc_e1p', DATE '2031-05-01', DATE '2031-05-31', '约束', 'pending_review',"
                + " 'usr_e1p', 'late_contract')", app);
        assertThatCode(() -> reversal(app, 500)).doesNotThrowAnyException();
        assertThat(violates(() -> reversal(app, 600))).as("同一（申请, 类型, 编号）第二条").isTrue();

        Boolean role = jdbc.queryForObject("SELECT EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'complex_app')", Boolean.class);
        if (Boolean.TRUE.equals(role)) {
            for (String table : List.of("internal_price_retro_costs", "internal_price_retro_reversals")) {
                for (String privilege : List.of("SELECT", "INSERT")) {
                    assertThat(jdbc.queryForObject("SELECT has_table_privilege('complex_app', '" + table + "', '" + privilege + "')", Boolean.class))
                            .as("%s %s", table, privilege).isTrue();
                }
                for (String privilege : List.of("UPDATE", "DELETE")) {
                    assertThat(jdbc.queryForObject("SELECT has_table_privilege('complex_app', '" + table + "', '" + privilege + "')", Boolean.class))
                            .as("%s %s 不授", table, privilege).isFalse();
                }
            }
        }
    }

    @Test
    void turnoverSnapshotAcceptsVoucherSettlement() {
        assertThatCode(() -> jdbc.update("""
                INSERT INTO turnover_rent_sale_snapshots (source_kind, source_id, merchant_id, period, net_amount_cent, segments, billed_by_minimum)
                VALUES ('voucher_settlement', ?, 'mch_e1p', '2031-05', 1000, '[]'::jsonb, FALSE)""", "pay_e1p_" + s)).doesNotThrowAnyException();
    }

    private String merchant() {
        String project = "prj_e1p_" + s;
        String merchant = "mch_e1p_" + s;
        jdbc.update("INSERT INTO projects (id, venue_type, name, status, created_at, updated_at) VALUES (?, 'complex', '内部价迁移综合体', 'active', now(), now())"
                + " ON CONFLICT DO NOTHING", project);
        jdbc.update("INSERT INTO merchants (id, merchant_name, merchant_type, project_id, status, created_at, updated_at) VALUES (?, '内部价迁移酒吧', 'bar', ?,"
                + " 'active', now(), now()) ON CONFLICT DO NOTHING", merchant, project);
        return merchant;
    }

    private void instance(String definition, String tag, String price, String issueDate) {
        jdbc.update("INSERT INTO voucher_instances (id, definition_id, customer_id, code, source_type, source_ref, status, issued_at,"
                + " settlement_price_cent, settlement_issue_date) VALUES (?, ?, 'cus_e1p', ?, 'points_redemption', 'ref', 'issued', now(), "
                + price + ", " + issueDate + ")", "vi_e1p_" + tag + "_" + s, definition, "code_e1p_" + tag + "_" + s);
    }

    private void reversal(String app, long impact) {
        jdbc.update("INSERT INTO internal_price_retro_reversals (application_id, document_type, document_id, impact_cent, reason)"
                + " VALUES (?, 'pass_gift_drink_verification', 'tv_e1p', ?, 'verification_reversed')", app, impact);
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
