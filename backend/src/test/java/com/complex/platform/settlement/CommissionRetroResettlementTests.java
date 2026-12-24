package com.complex.platform.settlement;

// 文件版本：V0.02

import static org.assertj.core.api.Assertions.assertThat;

import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Transactional;

/** 第 822 条。追溯后重结补的差额计入已执行的追溯影响，再追溯不会重复调。 */
@SpringBootTest(properties = {
        "spring.datasource.url=${COMPLEX_DATABASE_URL:jdbc:postgresql://127.0.0.1:5432/complex_test}",
        "spring.datasource.username=${COMPLEX_DATABASE_USERNAME:complex}",
        "spring.datasource.password=${COMPLEX_DATABASE_PASSWORD:complex_dev_pwd}"})
@Transactional
class CommissionRetroResettlementTests {
    @Autowired private JdbcTemplate jdbc;
    @Autowired private CommissionRetroResettlement resettlement;
    @Autowired private JdbcSettlementConfigRetroRepository retros;

    @Test
    void everyResettlementAddsOnlyTheMissingRetroDifference() {
        String s = UUID.randomUUID().toString().substring(0, 8), project = "crr_project_" + s, bar = "crr_bar_" + s, user = "crr_user_" + s;
        String bill = "crr_bill_" + s, commission = "crr_cm_" + s, config = "crr_rate_" + s, application = "crr_app_" + s, ledger = "crr_scr_" + s;
        jdbc.update("INSERT INTO projects(id,venue_type,name,status,created_at,updated_at) VALUES(?,'complex','追溯重结综合体','active',now(),now())", project);
        jdbc.update("INSERT INTO merchants(id,merchant_name,merchant_type,status,created_at,updated_at,project_id) "
                + "VALUES(?,'追溯重结酒吧','bar','active',now(),now(),?)", bar, project);
        jdbc.update("INSERT INTO access_users(id,username,account_type,organization_id,status,created_at) VALUES(?,?,'staff',?,'active',now())",
                user, user, project);
        jdbc.update("INSERT INTO staff_profiles(id,project_id,user_id,name,registration_status,status,created_at,updated_at) "
                + "VALUES(?,?,?,'追溯重结员工','approved','active',now(),now())", "crr_staff_" + s, project, user);
        jdbc.update("INSERT INTO bar_tables(id,bar_id,table_code,table_name,table_type,status,created_at,updated_at) "
                + "VALUES(?,?,?,'追溯重结卡座','booth','available',now(),now())", "crr_table_" + s, bar, s);
        jdbc.update("INSERT INTO bar_orders(id,bar_id,table_id,order_source,status,total_amount_cent,created_at,updated_at) "
                + "VALUES(?,?,?,'staff','settled',100000,now(),now())", "crr_order_" + s, bar, "crr_table_" + s);
        jdbc.update("INSERT INTO bar_bills(id,bill_no,order_id,bar_id,merchant_id,table_id,subtotal_amount_cent,payable_amount_cent,paid_amount_cent,"
                + "payment_status,settlement_status,sales_staff_id,created_at,updated_at) VALUES(?,?,?,?,?,?,100000,100000,100000,'paid','settled',?,now(),now())",
                bill, bill, "crr_order_" + s, bar, bar, "crr_table_" + s, user);
        jdbc.update("INSERT INTO bar_commission_calculations(id,bill_id,sales_staff_id,sales_role_type,commission_base_cent,commission_rate_bp,"
                + "commission_amount_cent,status,created_at,source_bill_id) VALUES(?,?,?,'sales',100000,1500,15000,'calculated',now(),?)", commission, bill, user, bill);
        jdbc.update("INSERT INTO bar_commission_rate_configs(id,project_id,merchant_id,role_type,rate_bp,status) VALUES(?,?,?,'sales',2000,'active')",
                config, project, bar);
        jdbc.update("INSERT INTO settlement_config_retro_applications(id,config_type,config_id,retro_from,retro_to,reason,reason_category,status,"
                + "submitted_by,executed_at) VALUES(?,'commission_rate',?,DATE '2025-06-01',DATE '2025-06-30','合同晚签','late_contract','executed',?,now())",
                application, config, user);
        jdbc.update("INSERT INTO settlement_config_retro_items(application_id,phase,document_type,document_id,business_date,original_amount_cent,"
                + "retro_amount_cent,impact_cent,adjustment_ref) VALUES(?,'executed','bar_commission_calculation',?,DATE '2025-06-15',15000,20000,5000,?)",
                application, commission, ledger);
        jdbc.update("INSERT INTO staff_commission_ledger(id,user_id,month,source_type,source_id,amount_cent,created_at,project_id) "
                + "VALUES(?,?,'2025-06','settlement_retro',?,5000,now(),?)", ledger, user, application, project);

        assertThat(resettlement.settle(commission, 80_000L, 12_000L, "1")).isEqualTo(-1_000L);
        assertThat(resettlement.settle(commission, 80_000L, 12_000L, "2")).isZero();
        assertThat(resettlement.settle(commission, 60_000L, 9_000L, "3")).isEqualTo(-1_000L);
        assertThat(retros.executedImpacts("bar_commission_calculation")).containsEntry(commission, 3_000L);
        assertThat(resettlement.settle(commission, 0L, 0L, "void")).isEqualTo(-3_000L);

        // 第 1106 条：同一张收款账单还收着另一桌的钱，那桌的提成也追溯过。只退那桌，只调那桌的人，说明里写那桌自己的单号。
        String other = "crr_other_" + s, side = "crr_side_" + s, sideCommission = "crr_cm2_" + s, sideLedger = "crr_scr2_" + s;
        jdbc.update("INSERT INTO bar_bills(id,bill_no,order_id,bar_id,merchant_id,table_id,subtotal_amount_cent,payable_amount_cent,paid_amount_cent,"
                + "payment_status,settlement_status,sales_staff_id,created_at,updated_at) VALUES(?,?,?,?,?,?,0,0,0,'merged','merged',?,now(),now())",
                side, side, "crr_order_" + s, bar, bar, "crr_table_" + s, other);
        jdbc.update("INSERT INTO bar_commission_calculations(id,bill_id,sales_staff_id,sales_role_type,commission_base_cent,commission_rate_bp,"
                + "commission_amount_cent,status,created_at,source_bill_id) VALUES(?,?,?,'sales',60000,1500,9000,'calculated',now(),?)",
                sideCommission, bill, other, side);
        jdbc.update("INSERT INTO settlement_config_retro_items(application_id,phase,document_type,document_id,business_date,original_amount_cent,"
                + "retro_amount_cent,impact_cent,adjustment_ref) VALUES(?,'executed','bar_commission_calculation',?,DATE '2025-06-15',9000,12000,3000,?)",
                application, sideCommission, sideLedger);
        jdbc.update("INSERT INTO staff_commission_ledger(id,user_id,month,source_type,source_id,amount_cent,created_at,project_id) "
                + "VALUES(?,?,'2025-06','settlement_retro',?,3000,now(),?)", sideLedger, other, application, project);

        assertThat(resettlement.settle(sideCommission, 40_000L, 6_000L, "4")).isEqualTo(-1_000L);
        assertThat(jdbc.queryForObject("SELECT note FROM staff_commission_ledger WHERE user_id=? AND id=?", String.class, other, sideLedger + "~4"))
                .contains(side);
        assertThat(jdbc.queryForObject("SELECT sum(amount_cent) FROM staff_commission_ledger WHERE user_id=?", Long.class, user)).isZero();
    }
}
