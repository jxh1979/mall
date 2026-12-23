package com.complex.platform.ops.golive;

// 文件版本：V0.01

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.complex.platform.common.LocalZone;
import com.complex.platform.common.crypto.PiiCipher;
import com.complex.platform.parking.ParkingCreditService;
import com.complex.platform.parking.ParkingCustomerService;
import com.complex.platform.support.WebLoginFixture;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;
import org.assertj.core.api.ThrowableAssert.ThrowingCallable;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.annotation.Transactional;

/** 第 1058 条 1058-R2：门店与现场十项自动核对——没配时说出缺哪家店、哪张台、哪个人，配好后变完成；停车一项另证与业务报错一致。 */
@ActiveProfiles("prod")
@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:postgresql://127.0.0.1:5432/complex_test",
        "spring.datasource.username=complex",
        "spring.datasource.password=${COMPLEX_DATABASE_PASSWORD:complex_dev_pwd}",
        "complex.database.credential-separation.enforced=false",
        "refund.tiered_authorization.enabled=true",
        "ticket.credential.signing.secret=prod-test-ticket-signing-secret-32-bytes-minimum",
        "bar.invitation.signing.secret=prod-test-bar-invitation-signing-secret-32-bytes-minimum",
        "compliance.wecom.webhook.signing.secret=prod-test-wecom-webhook-signing-secret-32-bytes-minimum",
        "keyvault.keys.pii=prod-test-pii-keyvault-secret-32-bytes-minimum",
        "keyvault.keys.pii-index=prod-test-pii-index-blind-secret-32-bytes-minimum"
})
@Transactional
class SiteGoLiveChecksTests {

    @DynamicPropertySource
    static void masterPublicKey(DynamicPropertyRegistry registry) {
        WebLoginFixture.masterPublicKey(registry);
    }

    @Autowired private SiteGoLiveChecks checks;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private PiiCipher pii;
    @Autowired private ParkingCustomerService parkingCustomers;
    @Autowired private ParkingCreditService parkingCredits;

    private final String s = String.valueOf(System.nanoTime());
    private final String project = "b200_prj_" + s;
    private final String bar = "b200_bar_" + s;

    @BeforeEach
    void seed() {
        jdbc.update("INSERT INTO projects(id,venue_type,name,status,created_at,updated_at) VALUES(?,'complex',?,'active',now(),now())",
                project, "上线核对综合体" + s);
        jdbc.update("INSERT INTO merchants(id,merchant_name,merchant_type,status,project_id,created_at,updated_at)"
                + " VALUES(?,'夜色酒吧','bar','active',?,now(),now())", bar, project);
    }

    @Test
    void depositRules() {
        assertThat(missing("deposit_rules")).containsExactly("「夜色酒吧」还没有在用的订台定金规则");

        table("A1卡座", "card_seat", 0);
        rule("bar", bar, "min_consumption_ratio", null, 2000);
        assertThat(missing("deposit_rules")).containsExactly("「夜色酒吧」的「A1卡座」按现在的规则算出来定金是 0");

        // 同业务取数：台型规则优先于全店规则。
        rule("table_type", "card_seat", "fixed", 20000L, null);
        assertThat(missing("deposit_rules")).isEmpty();
        // 页面「停用」登记的是 0 元：这种台不开放自助订台，不算还差。
        jdbc.update("UPDATE bar_deposit_rules SET fixed_amount_cent = 0 WHERE bar_id = ? AND scope_type = 'table_type'", bar);
        assertThat(missing("deposit_rules")).isEmpty();
    }

    /** 与业务报错一致：没配时客人查停车抵免、抵免取价真的报错，配好后业务能办、本项也变完成。 */
    @Test
    void parkingRatesAgreeWithTheBusinessErrors() {
        assertThat(missing("parking_rates")).containsExactly("停车收费标准和抵免参数还没填", "要恰好一家城市项目公司关联本综合体，现在 0 家");

        String company = "b200_com_" + s;
        jdbc.update("INSERT INTO business_entities(id,entity_name,entity_role,status,created_at,updated_at)"
                + " VALUES(?,'长沙项目公司','project_company','active',now(),now())", company);
        jdbc.update("INSERT INTO business_entity_projects(business_entity_id,project_id) VALUES(?,?)", company, project);
        refused("PARKING_POLICY_NOT_CONFIGURED", () -> parkingCustomers.credit("b200_cus_" + s, project));
        refused("PARKING_CREDIT_PRICE_MISSING", () -> parkingCredits.hourPrice(company));
        assertThat(missing("parking_rates")).containsExactly("停车收费标准和抵免参数还没填",
                "「长沙项目公司」的停车抵免每小时内部结算价要恰好一条在用，现在不是");

        jdbc.update("""
                INSERT INTO parking_policies (project_id, free_minutes, free_minutes_min, free_minutes_max, hourly_rate_cent,
                    hourly_rate_cent_min, hourly_rate_cent_max, daily_cap_cent, daily_cap_cent_min, daily_cap_cent_max,
                    exit_grace_minutes, exit_grace_minutes_min, exit_grace_minutes_max, credit_threshold_cent,
                    credit_threshold_cent_min, credit_threshold_cent_max, credit_minutes, credit_minutes_min, credit_minutes_max,
                    staff_discount_bp, staff_discount_bp_min, staff_discount_bp_max)
                VALUES (?,30,0,120,500,0,2000,3000,0,10000,15,0,60,20000,0,100000,120,0,480,5000,0,10000)""", project);
        jdbc.update("INSERT INTO internal_price_catalog(id,item_code,provider_entity_id,category,item_name,price_cent,is_draft)"
                + " VALUES(?,?,?,'parking_credit','停车抵免每小时',300,FALSE)", "b200_ipc_" + s, "b200_ipc_" + s, company);
        assertThatCode(() -> parkingCustomers.credit("b200_cus_" + s, project)).doesNotThrowAnyException();
        assertThat(parkingCredits.hourPrice(company).priceCent()).isEqualTo(300);
        assertThat(missing("parking_rates")).isEmpty();
    }

    @Test
    void sensitiveRange() {
        assertThat(missing("sensitive_range")).containsExactly("还没填本综合体的中心位置和允许办理敏感操作的半径");

        jdbc.update("INSERT INTO project_sensitive_operation_ranges(project_id,center_latitude,center_longitude,radius_meters,min_radius_meters,max_radius_meters)"
                + " VALUES(?,28.2,112.9,300,100,500)", project);
        assertThat(missing("sensitive_range")).isEmpty();
    }

    @Test
    void redeemDevices() {
        jdbc.update("INSERT INTO entitlement_templates(id,name,entitlement_type,default_total_times,default_value_cent,status,merchant_id,created_at,updated_at)"
                + " VALUES(?,'迎宾酒','gift_drink',1,0,'active',?,now(),now())", "b200_tpl_" + s, bar);
        String bindShop = "「夜色酒吧」要兑付自己的权益，还没有绑定本店的在用核销设备";
        assertThat(missing("redeem_devices")).containsExactly("本综合体还没有在用的核销设备", bindShop);

        String space = "b200_spa_" + s;
        jdbc.update("INSERT INTO spaces(id,project_id,space_name,space_type,status,created_at,updated_at) VALUES(?,?,'一号门','gate','active',now(),now())",
                space, project);
        device("ticket_gate", "bound", space, null, null);
        device("security_xray", "bound", null, bar, null);
        assertThat(missing("redeem_devices")).containsExactly(bindShop);

        device("scanner", "bound", null, bar, null);
        assertThat(missing("redeem_devices")).isEmpty();
    }

    @Test
    void workPhones() {
        String zhang = staff("1", "张三", "employed");
        staff("2", "李四", "departed");
        assertThat(missing("work_phones")).containsExactly("这些在职员工还没有绑定本人的工作手机：「张三」");

        device("staff_work_phone", "bound", null, null, zhang);
        assertThat(missing("work_phones")).isEmpty();
        // 下班归还后仍是他自己那台，不能每天下班就变成没绑定。
        jdbc.update("UPDATE terminal_devices SET status = 'returned' WHERE staff_id = ?", zhang);
        assertThat(missing("work_phones")).isEmpty();
        jdbc.update("UPDATE terminal_devices SET status = 'lost' WHERE staff_id = ?", zhang);
        assertThat(missing("work_phones")).hasSize(1);
    }

    @Test
    void wineStorage() {
        assertThat(missing("wine_storage")).containsExactly("「夜色酒吧」还没有在用的存酒库房");

        warehouse("一号存酒库");
        assertThat(missing("wine_storage")).isEmpty();
        warehouse("二号存酒库");
        assertThat(missing("wine_storage")).containsExactly("「夜色酒吧」有 2 个在用的存酒库房，只能留 1 个");
    }

    /** 本综合体的店＝主项目或已批准的经营项目在本综合体；删除已批准的店不算。 */
    @Test
    void shopsAreTheOnesOperatingHere() {
        jdbc.update("UPDATE merchants SET project_id = NULL WHERE id = ?", bar);
        assertThat(missing("wine_storage")).isEmpty();

        jdbc.update("INSERT INTO merchant_projects(merchant_id,project_id) VALUES(?,?)", bar, project);
        assertThat(missing("wine_storage")).containsExactly("「夜色酒吧」还没有在用的存酒库房");
        assertThat(missing("deposit_rules")).containsExactly("「夜色酒吧」还没有在用的订台定金规则");
        assertThat(missing("parameter_bounds")).anyMatch(line -> line.startsWith("「夜色酒吧」还没定上限和下限："));

        jdbc.update("UPDATE merchants SET delete_status = 'approved' WHERE id = ?", bar);
        assertThat(missing("wine_storage")).isEmpty();
    }

    @Test
    void alarmDeadlines() {
        jdbc.update("DELETE FROM facility_alarm_response_policies");
        assertThat(missing("alarm_deadlines")).hasSize(12).contains("「电梯扶梯」的「紧急」告警还没定响应时限", "「给排水消防」的「普通」告警还没定响应时限");

        jdbc.update("""
                INSERT INTO facility_alarm_response_policies(alarm_type, priority, response_minutes, active)
                SELECT t, p, 30, NOT (t = 'hvac' AND p = 'high')
                  FROM unnest(ARRAY['elevator','hvac','power','water_fire']) t, unnest(ARRAY['urgent','high','normal']) p""");
        assertThat(missing("alarm_deadlines")).containsExactly("「暖通空调」的「高」告警还没定响应时限");
        jdbc.update("UPDATE facility_alarm_response_policies SET active = TRUE");
        assertThat(missing("alarm_deadlines")).isEmpty();
    }

    @Test
    void penaltyBounds() {
        assertThat(missing("penalty_bounds")).containsExactly("还没定商户每次扣分的上限和下限");

        jdbc.update("INSERT INTO merchant_penalty_point_bounds(project_id,min_penalty_points,max_penalty_points,updated_by) VALUES(?,1,12,'b200')", project);
        assertThat(missing("penalty_bounds")).isEmpty();
    }

    @Test
    void holidays() {
        LocalDate today = LocalDate.now(LocalZone.ID);
        List<Integer> years = Stream.of(today.getYear(), GoLiveChecks.calendarYear(today)).distinct().toList();
        jdbc.update("DELETE FROM holiday_calendar WHERE holiday_year >= ?", today.getYear());
        assertThat(missing("holidays")).containsExactlyElementsOf(years.stream().map(year -> year + " 年的法定节假日还没录入").toList());

        years.forEach(this::holiday);
        assertThat(missing("holidays")).isEmpty();
    }

    /** 还在用出厂值、没定上限和下限的参数按名称列出；逐张填好后变完成。 */
    @Test
    void parameterBounds() {
        String ticket = "b200_tt_" + s;
        jdbc.update("INSERT INTO ticket_types(id,ticket_name,base_calendar_price_mode,status,project_id,created_at,updated_at)"
                + " VALUES(?,'狂欢通票','weekday_weekend_holiday','published',?,now(),now())", ticket, project);
        jdbc.update("INSERT INTO entitlement_templates(id,name,entitlement_type,default_total_times,default_value_cent,status,merchant_id,created_at,updated_at)"
                + " VALUES(?,'迎宾酒','gift_drink',1,0,'active',?,now(),now())", "b200_tpl_" + s, bar);
        jdbc.update("INSERT INTO ticket_type_entitlements(id,ticket_type_id,entitlement_template_id,quantity,total_times,created_at,updated_at)"
                + " VALUES(?,?,?,1,1,now(),now())", "b200_tte_" + s, ticket, "b200_tpl_" + s);

        List<String> before = missing("parameter_bounds");
        assertThat(before).hasSize(5);
        assertThat(before.get(0)).startsWith("这些参数还没定上限和下限：").contains("合同押金收取月数", "对账差异停留时限", "分红代扣税率", "补录期限", "通票分账档位比例",
                "会员等级保护期", "证照到期预警提前月数");
        assertThat(before.get(1)).startsWith("「夜色酒吧」还没定上限和下限：").contains("待清台提醒时长", "出酒损耗率", "转台次数", "员工代订爽约率", "到店后保留时长",
                "存酒转存顺延天数");
        assertThat(before.subList(2, 5)).containsExactly("通票「狂欢通票」还没定每张最低赠酒杯数的上限和下限", "卡座服务费的收费比例还没有已生效的规则",
                "综合体营业日的起止时刻还没有已生效的规则");

        fillBounds(ticket);
        assertThat(missing("parameter_bounds")).isEmpty();
        jdbc.update("UPDATE customer_churn_alert_settings SET min_threshold = NULL, max_threshold = NULL");
        assertThat(missing("parameter_bounds")).containsExactly("这些参数还没定上限和下限：一年内注销与注册合计次数");
    }

    /** 每张表的上下限都填成与现值相同。 */
    private void fillBounds(String ticket) {
        for (String[] t : new String[][] {{"contract_deposit_policy", "min_months", "max_months", "deposit_months"},
                {"customer_churn_alert_settings", "min_threshold", "max_threshold", "threshold"},
                {"high_value_thresholds", "high_value_threshold_min_cent", "high_value_threshold_max_cent", "high_value_threshold_cent"},
                {"dividend_tax_rate_versions", "min_bps", "max_bps", "rate_bps"},
                {"ticket_combo_discount_configs", "rounding_tolerance_min_cent", "rounding_tolerance_max_cent", "rounding_tolerance_cent"},
                {"ticket_distribution_notice_period", "min_value", "max_value", "period_value"},
                {"contract_deposit_refund_wait_policy", "min_days", "max_days", "wait_days"},
                {"settlement_objection_period_policy", "min_days", "max_days", "working_days"},
                {"customer_restriction_settings", "min_days", "max_days", "duration_days"},
                {"ticket_expiry_reminder_policies", "min_hours", "max_hours", "remind_hours"},
                {"bar_arrival_reminder_policies", "min_minutes", "max_minutes", "remind_minutes"},
                {"manual_backfill_policies", "window_min_days", "window_max_days", "window_days"},
                {"manual_backfill_policies", "lead_min_minutes", "lead_max_minutes", "recording_lead_minutes"},
                {"customer_frequent_entry_alert_settings", "night_min", "night_max", "night_threshold"},
                {"customer_frequent_entry_alert_settings", "two_day_min", "two_day_max", "two_day_threshold"},
                {"amusement_spot_check_policies", "min_minutes", "max_minutes", "interval_minutes"},
                {"saved_bottle_renewal_policy", "min_value", "max_value", "numeric_value"},
                {"ticket_distribution_configs", "special_approval_term_min_value", "special_approval_term_max_value", "special_approval_term_value"},
                {"ticket_distribution_participant_tiers", "min_bps", "max_bps", "share_bps"}}) {
            jdbc.update("UPDATE " + t[0] + " SET " + t[1] + " = " + t[3] + ", " + t[2] + " = " + t[3]);
        }
        jdbc.update("UPDATE dividend_tax_rate_versions SET rounding_mode = 'HALF_UP'");
        jdbc.update("UPDATE contract_approval_flows SET min_main_levels = 1, max_main_levels = 5");
        jdbc.update("UPDATE saved_bottle_manual_pickup_policy SET min_orders = 1, max_orders = 100");
        jdbc.update("""
                INSERT INTO ticket_reward_config_versions(id, kind, version, payload, effective_at, status, created_by, created_at, approved_at)
                SELECT 'b200_' || k || ?, k, 'V9.01', '{"fixedValue":12,"minimumValue":1,"maximumValue":99}', now() - interval '1 hour', 'approved', 'b200',
                       now() - interval '3 hour', now() - interval '2 hour'
                  FROM unnest(ARRAY['level_rolling_months','level_protection_months','level_notice_days']) k""", "_" + s);
        jdbc.update("""
                INSERT INTO compliance_item_type_configs(item_type, warning_months, warning_min_months, warning_max_months, updated_by)
                SELECT t, 3, 1, 6, 'b200' FROM unnest(ARRAY['business_license','food_license','alcohol_license','fire_certificate','special_equipment',
                    'insurance','supplier_qualification','inspection_certificate','custom','fitout_deadline']) t
                ON CONFLICT (item_type) DO UPDATE SET warning_months = 3, warning_min_months = 1, warning_max_months = 6""");
        jdbc.update("INSERT INTO finance_reconciliation_stage_limits(project_id,stage,working_days,min_working_days,max_working_days)"
                + " VALUES(?,'pending_identification',3,1,5),(?,'pending_handling',3,1,5)", project, project);
        jdbc.update("""
                UPDATE merchants SET pending_clear_alert_minutes = 10, pending_clear_alert_min_minutes = 5, pending_clear_alert_max_minutes = 30,
                       pour_loss_rate_pct = 3, pour_loss_rate_min_pct = 1, pour_loss_rate_max_pct = 5,
                       table_transfer_limit = 2, table_transfer_limit_min = 1, table_transfer_limit_max = 5,
                       arrived_hold_extension_minutes = 60, arrived_hold_extension_min_minutes = 30, arrived_hold_extension_max_minutes = 90,
                       staff_booking_no_show_limit_pct = 20, staff_booking_no_show_limit_min_pct = 10, staff_booking_no_show_limit_max_pct = 30
                 WHERE id = ?""", bar);
        jdbc.update("INSERT INTO ticket_type_gift_floors(ticket_type_id,min_cups,min_cups_lower,min_cups_upper) VALUES(?,1,1,3)", ticket);
        jdbc.update("INSERT INTO bar_payroll_rules(id,rule_kind,project_id,effective_from,version,rule_json,reason,status,platform_company_id,created_by)"
                + " VALUES(?,'charge',?,DATE '2026-01-01','V0.01','{}','上线核对','approved','b200_com','b200')", "b200_chg_" + s, project);
        jdbc.update("""
                INSERT INTO amusement_business_day_configs(id, project_id, version, zone_id, cutoff_hour, min_cutoff_hour, max_cutoff_hour,
                    close_hour, min_close_hour, max_close_hour, effective_at, status, reason, created_by, created_at, decided_by, decided_at)
                VALUES (?, ?, 'V0.01', 'Asia/Shanghai', 10, 8, 12, 7, 6, 8, now() - interval '1 day', 'approved', '上线核对', 'b200',
                    now() - interval '3 day', 'b200', now() - interval '2 day')""", "b200_day_" + s, project);
    }

    private List<String> missing(String key) {
        List<String> out = new ArrayList<>();
        assertThatCode(() -> out.addAll(checks.byKey().get(key).apply(project))).as(key).doesNotThrowAnyException();
        return out;
    }

    private static void refused(String code, ThrowingCallable call) {
        assertThatThrownBy(call).hasFieldOrPropertyWithValue("code", code);
    }

    private void table(String name, String type, long minConsumption) {
        jdbc.update("INSERT INTO bar_tables(id,bar_id,merchant_id,table_code,table_name,table_type,min_consumption_cent,status,created_at,updated_at)"
                + " VALUES(?,?,?,?,?,?,?,'active',now(),now())", "b200_tab_" + s, bar, bar, "A1", name, type, minConsumption);
    }

    private void rule(String scopeType, String scopeId, String mode, Long fixed, Integer ratio) {
        jdbc.update("INSERT INTO bar_deposit_rules(id,bar_id,merchant_id,scope_type,scope_id,mode,fixed_amount_cent,ratio_bps) VALUES(?,?,?,?,?,?,?,?)",
                "b200_dep_" + scopeType + "_" + s, bar, bar, scopeType, scopeId, mode, fixed, ratio);
    }

    private void device(String type, String status, String space, String merchant, String staffId) {
        String id = "b200_dev_" + System.nanoTime();
        jdbc.update("INSERT INTO terminal_devices(id,device_id,device_code,terminal_type,binding_scope,bound_space_id,merchant_id,staff_id,status,created_at,updated_at)"
                + " VALUES(?,?,?,?,'project',?,?,?,?,now(),now())", id, id, id, type, space, merchant, staffId, status);
    }

    private String staff(String tag, String name, String employment) {
        String user = "b200_usr" + tag + "_" + s;
        String profile = "b200_sta" + tag + "_" + s;
        jdbc.update("INSERT INTO access_users(id,username,account_type,organization_id,status,created_at) VALUES(?,?,'staff',?,'active',now())",
                user, user, project);
        jdbc.update("INSERT INTO staff_profiles(id,project_id,user_id,name,registration_status,status,employment_status) VALUES(?,?,?,?,'approved','active',?)",
                profile, project, user, pii.encrypt(name), employment);
        return profile;
    }

    private void warehouse(String name) {
        jdbc.update("INSERT INTO warehouses(id,project_id,merchant_id,warehouse_type,name) VALUES(?,?,?,'saved_bottle',?)",
                "b200_wh_" + System.nanoTime(), project, bar, name);
    }

    private void holiday(int year) {
        jdbc.update("INSERT INTO holiday_calendar(id,holiday_name,holiday_year,start_date,end_date) VALUES(?,'元旦',?,?,?)", "b200_hol_" + year + s, year,
                LocalDate.of(year, 1, 1), LocalDate.of(year, 1, 1));
    }
}
