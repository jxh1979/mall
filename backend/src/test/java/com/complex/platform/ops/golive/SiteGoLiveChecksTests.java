package com.complex.platform.ops.golive;

// 文件版本：V0.08

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.complex.platform.access.staff.JdbcStaffRepository;
import com.complex.platform.access.staff.StaffNumericSetting;
import com.complex.platform.common.LocalZone;
import com.complex.platform.common.crypto.PiiCipher;
import com.complex.platform.governance.review.SupervisorReviewService;
import com.complex.platform.parking.ParkingCustomerService;
import com.complex.platform.parking.ParkingVoucherSettlement;
import com.complex.platform.support.WebLoginFixture;
import java.time.LocalDate;
import java.time.YearMonth;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Collectors;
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

    private static final String NO_REVIEW_SETTINGS = "能耗核实期限、上下限和能耗主管还没定";
    private static final String NO_THRESHOLDS = "能耗异常阈值和上下限还没定，现在用的是系统带的 50%";
    private static final String THRESHOLDS = Stream.of("electricity", "water", "gas", "heat_cold")
            .map(type -> "\"" + type + "\":{\"surge_pct\":40,\"drop_pct\":60,\"min_pct\":10,\"max_pct\":90}").collect(Collectors.joining(",", "{", "}"));

    @DynamicPropertySource
    static void masterPublicKey(DynamicPropertyRegistry registry) {
        WebLoginFixture.masterPublicKey(registry);
    }

    @Autowired private SiteGoLiveChecks checks;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private PiiCipher pii;
    @Autowired private ParkingCustomerService parkingCustomers;
    @Autowired private ParkingVoucherSettlement parkingVouchers;
    @Autowired private SupervisorReviewService reviews;
    @Autowired private JdbcStaffRepository staffSettings;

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
        jdbc.update("UPDATE bar_deposit_rules SET fixed_amount_cent = 0, min_deposit_value = NULL, max_deposit_value = NULL"
                + " WHERE bar_id = ? AND scope_type = 'table_type'", bar);
        assertThat(missing("deposit_rules")).as("停用的不用填上下限").isEmpty();
    }

    /** 1091-R10（BSM:1063「须同时配置上下限」）：只看业务真会取到的那条规则；免费取消时限只有全店规则填，台型规则只查定金数额的上下限。 */
    @Test
    void depositRulesInUseNeedTheirBounds() {
        String unbounded = "「夜色酒吧」的定金规则还没定上限和下限";
        table("A1卡座", "card_seat", 100000);
        rule("bar", bar, "fixed", 20000L, null);
        jdbc.update("UPDATE bar_deposit_rules SET min_deposit_value = NULL, max_deposit_value = NULL WHERE bar_id = ?", bar);
        assertThat(missing("deposit_rules")).containsExactly(unbounded);
        jdbc.update("UPDATE bar_deposit_rules SET min_deposit_value = 10000, max_deposit_value = 50000, min_cancel_free_minutes = NULL,"
                + " max_cancel_free_minutes = NULL WHERE bar_id = ?", bar);
        assertThat(missing("deposit_rules")).as("只缺免费取消时限的").containsExactly(unbounded);

        // 重建一条带上下限的：旧的那条被盖住，业务取不到，不列。
        jdbc.update("UPDATE bar_deposit_rules SET created_at = now() - interval '1 day' WHERE bar_id = ?", bar);
        rule("bar", bar, "fixed", 20000L, null);
        assertThat(missing("deposit_rules")).isEmpty();

        rule("table_type", "card_seat", "min_consumption_ratio", null, 2000);
        assertThat(missing("deposit_rules")).isEmpty();
        jdbc.update("UPDATE bar_deposit_rules SET min_cancel_free_minutes = NULL, max_cancel_free_minutes = NULL WHERE bar_id = ? AND scope_type = 'bar'", bar);
        assertThat(missing("deposit_rules")).as("每张台都有台型规则，取消时照样取全店规则的时限").containsExactly(unbounded);
        jdbc.update("UPDATE bar_deposit_rules SET min_cancel_free_minutes = 0, max_cancel_free_minutes = 60 WHERE bar_id = ? AND scope_type = 'bar'", bar);
        jdbc.update("UPDATE bar_deposit_rules SET min_deposit_value = NULL, max_deposit_value = NULL WHERE bar_id = ? AND scope_type = 'table_type'", bar);
        assertThat(missing("deposit_rules")).containsExactly(unbounded);
    }

    /** 与业务报错一致（第 886 条 R16，BSM:1970「只要有一处没配，就不能确认上线」）：没配时客人查停车抵免券、兑换取价真的报错；只填了收费、停车抵免券三项没填的照样挡住；配好后业务能办、本项也变完成。 */
    @Test
    void parkingRatesAgreeWithTheBusinessErrors() {
        String vendor = "停车系统还没接到本综合体（接口编号没填）";
        String policy = "停车收费标准和停车抵免券参数还没填（每张抵多久、要多少积分、卖多少钱）";
        assertThat(missing("parking_rates")).containsExactly(policy, "要恰好一家城市项目公司关联本综合体，现在 0 家", vendor);

        String company = "b200_com_" + s;
        jdbc.update("INSERT INTO business_entities(id,entity_name,entity_role,status,created_at,updated_at)"
                + " VALUES(?,'长沙项目公司','project_company','active',now(),now())", company);
        jdbc.update("INSERT INTO business_entity_projects(business_entity_id,project_id) VALUES(?,?)", company, project);
        refused("PARKING_POLICY_NOT_CONFIGURED", () -> parkingCustomers.vouchers("b200_cus_" + s, project));
        refused("PARKING_CREDIT_PRICE_MISSING", () -> parkingVouchers.hourPrice(company));
        assertThat(missing("parking_rates")).containsExactly(policy,
                "「长沙项目公司」的停车抵免每小时内部结算价要恰好一条在用，现在不是", vendor);

        jdbc.update("""
                INSERT INTO parking_policies (project_id, free_minutes, free_minutes_min, free_minutes_max, hourly_rate_cent,
                    hourly_rate_cent_min, hourly_rate_cent_max, daily_cap_cent, daily_cap_cent_min, daily_cap_cent_max,
                    exit_grace_minutes, exit_grace_minutes_min, exit_grace_minutes_max, credit_minutes, credit_minutes_min, credit_minutes_max,
                    staff_discount_bp, staff_discount_bp_min, staff_discount_bp_max)
                VALUES (?,30,0,120,500,0,2000,3000,0,10000,15,0,60,120,1,480,5000,0,10000)""", project);
        assertThat(missing("parking_rates")).as("收费填了、停车抵免券三项没填齐").contains(policy);
        refused("PARKING_POLICY_NOT_CONFIGURED", () -> parkingCustomers.vouchers("b200_cus_" + s, project));
        jdbc.update("UPDATE parking_policies SET voucher_points_cost=100, voucher_points_cost_min=1, voucher_points_cost_max=1000, voucher_price_cent=500,"
                + " voucher_price_cent_min=1, voucher_price_cent_max=5000 WHERE project_id=?", project);
        assertThat(missing("parking_rates")).containsExactly("「长沙项目公司」的停车抵免每小时内部结算价要恰好一条在用，现在不是", vendor);
        jdbc.update("INSERT INTO internal_price_catalog(id,item_code,provider_entity_id,category,item_name,price_cent,is_draft)"
                + " VALUES(?,?,?,'parking_credit','停车抵免每小时',300,FALSE)", "b200_ipc_" + s, "b200_ipc_" + s, company);
        assertThatCode(() -> parkingCustomers.vouchers("b200_cus_" + s, project)).doesNotThrowAnyException();
        assertThat(parkingVouchers.hourPrice(company).priceCent()).isEqualTo(300);
        // 1091-R12（BSM:1434「入出场记录和车位占用由第三方停车系统回传」）：绑给别的综合体的不算本综合体接好了。
        jdbc.update("INSERT INTO parking_vendor_bindings(endpoint_key,project_id) VALUES(?,?)", "b200_gate_a_" + s, elsewhere());
        assertThat(missing("parking_rates")).containsExactly(vendor);
        jdbc.update("INSERT INTO parking_vendor_bindings(endpoint_key,project_id) VALUES(?,?)", "b200_gate_b_" + s, project);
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
        whitelist("app", true);
        whitelist("site", true);
        assertThat(missing("work_phones")).containsExactly("这些在职员工还没有绑定本人的工作手机：「张三」");

        device("staff_work_phone", "bound", null, null, zhang);
        assertThat(missing("work_phones")).isEmpty();
        // 下班归还后仍是他自己那台，不能每天下班就变成没绑定。
        jdbc.update("UPDATE terminal_devices SET status = 'returned' WHERE staff_id = ?", zhang);
        assertThat(missing("work_phones")).isEmpty();
        jdbc.update("UPDATE terminal_devices SET status = 'lost' WHERE staff_id = ?", zhang);
        assertThat(missing("work_phones")).hasSize(1);
    }

    /** 1091-R5（BSM:950「只允许访问白名单网站；清单由后台维护」）：清单一条在用的都没有时，每个软件、每个网站都会判违规。 */
    @Test
    void workPhonesNeedAppAndSiteWhitelists() {
        jdbc.update("UPDATE mdm_app_whitelist SET enabled = FALSE");
        jdbc.update("UPDATE mdm_site_whitelist SET enabled = FALSE");
        whitelist("app", false);
        assertThat(missing("work_phones")).as("停用的不算").containsExactly("预装软件清单还是空的", "网站白名单还是空的");
        whitelist("app", true);
        assertThat(missing("work_phones")).containsExactly("网站白名单还是空的");
        whitelist("site", true);
        assertThat(missing("work_phones")).isEmpty();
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
        workOrderDeadlines();
        jdbc.update("DELETE FROM facility_alarm_response_policies");
        assertThat(missing("alarm_deadlines")).hasSize(12).contains("「电梯扶梯」的「紧急」告警还没定响应时限和上下限",
                "「给排水消防」的「普通」告警还没定响应时限和上下限");

        jdbc.update("""
                INSERT INTO facility_alarm_response_policies(alarm_type, priority, response_minutes, min_response_minutes, max_response_minutes, active)
                SELECT t, p, 30, 10, 60, NOT (t = 'hvac' AND p = 'high')
                  FROM unnest(ARRAY['elevator','hvac','power','water_fire']) t, unnest(ARRAY['urgent','high','normal']) p""");
        String hvac = "「暖通空调」的「高」告警还没定响应时限和上下限";
        assertThat(missing("alarm_deadlines")).containsExactly(hvac);
        // 1100-R9：时限定了、上下限没填的照列。
        jdbc.update("UPDATE facility_alarm_response_policies SET active = TRUE, min_response_minutes = NULL, max_response_minutes = NULL"
                + " WHERE alarm_type = 'hvac' AND priority = 'high'");
        assertThat(missing("alarm_deadlines")).containsExactly(hvac);
        jdbc.update("UPDATE facility_alarm_response_policies SET min_response_minutes = 10, max_response_minutes = 60");
        assertThat(missing("alarm_deadlines")).isEmpty();
    }

    /** 1091-R6（BSM:1386「响应/处理时限按「工单类型×优先级」矩阵后台配置，超时自动升级通知主管」）、1100-R9：逐类写出还缺哪几档；设施工单出厂只带 11 格的时限，上下限一格都没有。 */
    @Test
    void workOrderDeadlinesAreListedByTypeAndPriority() {
        String merchant = "商户服务工单还没定处理时限和上下限：";
        String facility = "设施工单还没定响应、处理时限和上下限：";
        jdbc.update("DELETE FROM merchant_service_work_order_policies");
        jdbc.update("DELETE FROM facility_work_order_policy WHERE id NOT LIKE 'fwop\\_%'");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM facility_work_order_policy WHERE active", Integer.class)).as("出厂带的格数").isEqualTo(11);
        jdbc.update("UPDATE facility_work_order_policy SET min_response_minutes = NULL, max_response_minutes = NULL, min_handle_minutes = NULL, max_handle_minutes = NULL");
        assertThat(deadlines(merchant, facility)).containsExactly(
                merchant + "报修（低、中、高、紧急）、保洁（低、中、高、紧急）、投诉（低、中、高、紧急）、其他服务请求（低、中、高、紧急）",
                facility + "报修（普通、高、紧急）、保洁（普通、高、紧急）、投诉（普通、高、紧急）、整改（普通、高、紧急）、巡检（普通、高、紧急）、内部协作工单（普通、高、紧急）、其他（普通、高、紧急）");

        workOrderDeadlines();
        assertThat(deadlines(merchant, facility)).isEmpty();
        jdbc.update("DELETE FROM merchant_service_work_order_policies WHERE work_order_type = 'complaint' AND priority IN ('critical', 'low')");
        jdbc.update("UPDATE facility_work_order_policy SET active = FALSE WHERE work_order_type = 'repair' AND priority = 'high'");
        assertThat(deadlines(merchant, facility)).containsExactly(merchant + "投诉（低、紧急）", facility + "报修（高）");
        jdbc.update("UPDATE merchant_service_work_order_policies SET min_handle_minutes = NULL, max_handle_minutes = NULL WHERE work_order_type = 'repair' AND priority = 'low'");
        jdbc.update("UPDATE facility_work_order_policy SET min_handle_minutes = NULL, max_handle_minutes = NULL WHERE work_order_type = 'inspection' AND priority = 'urgent'");
        assertThat(deadlines(merchant, facility)).as("只填了响应的上下限、没填处理的照列")
                .containsExactly(merchant + "报修（低）、投诉（低、紧急）", facility + "报修（高）、巡检（紧急）");
    }

    private List<String> deadlines(String... starts) {
        return missing("alarm_deadlines").stream().filter(line -> Stream.of(starts).anyMatch(line::startsWith)).toList();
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
        String hours = "还没填场地营业时间";
        assertThat(missing("holidays")).containsExactlyElementsOf(
                Stream.concat(years.stream().map(year -> year + " 年的法定节假日还没录入"), Stream.of(hours)).toList());

        years.forEach(this::holiday);
        assertThat(missing("holidays")).containsExactly(hours);
        // 1091-R6（BSM:857「查看综合体介绍、营业时间」）：别的综合体填过、只有草稿的，本综合体的客人都看不到。
        venueHours(elsewhere(), false);
        venueHours(project, true);
        assertThat(missing("holidays")).containsExactly(hours);
        venueHours(project, false);
        assertThat(missing("holidays")).isEmpty();
    }

    /** 还在用出厂值、没定上限和下限的参数按名称列出；逐张填好后变完成。 */
    @Test
    void parameterBounds() {
        String ticket = "b200_tt_" + s;
        ticketType(ticket, "狂欢通票");
        jdbc.update("INSERT INTO entitlement_templates(id,name,entitlement_type,default_total_times,default_value_cent,status,merchant_id,created_at,updated_at)"
                + " VALUES(?,'迎宾酒','gift_drink',1,0,'active',?,now(),now())", "b200_tpl_" + s, bar);
        jdbc.update("INSERT INTO ticket_type_entitlements(id,ticket_type_id,entitlement_template_id,quantity,total_times,created_at,updated_at)"
                + " VALUES(?,?,?,1,1,now(),now())", "b200_tte_" + s, ticket, "b200_tpl_" + s);

        jdbc.update("DELETE FROM approval_deadline_settings");
        List<String> before = missing("parameter_bounds");
        assertThat(before).hasSize(10);
        assertThat(before.get(0)).startsWith("这些参数还没定上限和下限：").contains("合同押金收取月数", "欠费清退月数", "对账差异停留时限", "分红代扣税率", "补录期限", "通票分账档位比例",
                "会员等级保护期", "待追回积分豁免线", "证照到期预警提前月数");
        assertThat(before.get(1)).startsWith("「夜色酒吧」还没定上限和下限：").contains("待清台提醒时长", "出酒损耗率", "转台次数", "员工代订爽约率", "到店后保留时长",
                "账单调整复核层级", "存酒转存顺延天数");
        assertThat(before.subList(2, 10)).containsExactly("通票「狂欢通票」还没定每张最低赠酒杯数的上限和下限", "卡座服务费的收费比例还没定上限和下限",
                "综合体营业日还没定上限和下限", "还有 " + reviews.listApprovalDeadlines().size() + " 种审批的时限没定上限和下限",
                NO_REVIEW_SETTINGS, NO_THRESHOLDS, "本月起的物业费单价还没定", "铺位即将到期的颜色和提前天数还没按本综合体填过");
        // 只有出厂那一版（上下限为空）同样算没定
        jdbc.update("""
                INSERT INTO amusement_business_day_configs(id, project_id, version, zone_id, cutoff_hour, close_hour, effective_at, status, reason,
                    created_by, created_at, decided_by, decided_at)
                VALUES (?, ?, 'V0.00', 'Asia/Shanghai', 10, 7, '2000-01-02', 'approved', '出厂默认', 'system', '2000-01-01', 'system', '2000-01-01')""",
                "b200_day0_" + s, project);
        assertThat(missing("parameter_bounds")).contains("综合体营业日还没定上限和下限");

        // 豁免线要在生效前公告才用得上：批准了没公告的那一版到了时间，业务仍按出厂 100 分办，照列。
        jdbc.update("""
                INSERT INTO ticket_reward_config_versions(id, kind, version, payload, effective_at, status, created_by, created_at, approved_at)
                VALUES (?, 'recovery_waiver', 'V9.00', '{"fixedValue":50,"minimumValue":0,"maximumValue":200}', now() - interval '30 minutes', 'approved',
                       'b200', now() - interval '3 hour', now() - interval '2 hour')""", "b200_rwv_" + s);
        assertThat(blank()).contains("待追回积分豁免线");

        fillBounds(ticket);
        assertThat(missing("parameter_bounds")).isEmpty();
        // 第 1100 条：逐项抽掉一样，每次只多出对应那一句。
        List<String> expected = new ArrayList<>();
        for (String[] taken : new String[][] {
                {"UPDATE customer_churn_alert_settings SET min_threshold = NULL, max_threshold = NULL", "这些参数还没定上限和下限：一年内注销与注册合计次数"},
                {"UPDATE merchants SET adjustment_review_level = NULL, adjustment_review_min_level = NULL, adjustment_review_max_level = NULL",
                        "「夜色酒吧」还没定上限和下限：账单调整复核层级"},
                {"UPDATE ticket_price_rules SET min_value = NULL, max_value = NULL", "「狂欢通票」的学生票价还没定上限和下限"},
                {"UPDATE property_fee_rates SET min_rate_per_square_meter_cent = NULL, max_rate_per_square_meter_cent = NULL", "物业费单价还没定上限和下限"},
                {"UPDATE space_expiry_color_rules SET min_threshold_days = NULL, max_threshold_days = NULL", "铺位到期提前天数还没定上限和下限"}}) {
            jdbc.update(taken[0]);
            expected.add(taken[1]);
            assertThat(missing("parameter_bounds")).containsExactlyInAnyOrderElementsOf(expected);
        }
    }

    /** 1100-R10（BSM:2013「新人优惠、学生票、多人票由后台配置规则（业务参数，按票种可配，须同时配置上下限）」）：会员价不强制；没上架的票、停用或已存档的规则用不上，不列。 */
    @Test
    void derivedPricesOfTicketsOnSaleNeedTheirBounds() {
        String onSale = "b200_tt_" + s;
        String draft = "b200_td_" + s;
        ticketType(onSale, "狂欢通票");
        ticketType(draft, "筹备通票");
        jdbc.update("UPDATE ticket_types SET status = 'draft' WHERE id = ?", draft);
        priceRule(draft, "student", false);
        priceRule(onSale, "member", false);
        priceRule(onSale, "group", false);
        jdbc.update("UPDATE ticket_price_rules SET archived_at = now() WHERE ticket_type_id = ? AND variant_type = 'group'", onSale);
        priceRule(onSale, "new_customer", false);
        jdbc.update("UPDATE ticket_price_rules SET status = 'inactive' WHERE ticket_type_id = ? AND variant_type = 'new_customer'", onSale);
        assertThat(missing("parameter_bounds")).noneMatch(line -> line.contains("票价还没定上限和下限"));

        priceRule(onSale, "student", true);
        priceRule(onSale, "student", false);
        assertThat(missing("parameter_bounds")).contains("「狂欢通票」的学生票价还没定上限和下限").noneMatch(line -> line.contains("筹备通票"));
        jdbc.update("UPDATE ticket_price_rules SET min_value = 50, max_value = 100 WHERE ticket_type_id = ?", onSale);
        assertThat(missing("parameter_bounds")).noneMatch(line -> line.contains("票价还没定上限和下限"));
    }

    /** 1091-R3：有表有页面、以前没查的五样，各自没填时列、填好后不列；上下限是代码或迁移自带、没人填过的也列。 */
    @Test
    void theOtherParametersWithBoundsAreListedUntilFilled() {
        jdbc.update("DELETE FROM merchant_card_exit_notice_policy");
        jdbc.update("UPDATE staff_policy_settings SET numeric_value = 2000, min_value = 0, max_value = 10000, updated_by = NULL"
                + " WHERE policy_key = 'payroll_penalty_cap_bps'");
        assertThat(blank()).contains("商户卡退出公示天数", "一次性存档条数", "综合体通用卡充值赠送比例", "证照宽限期天数", "员工扣除合计上限");

        exitNoticeDays();
        assertThat(blank()).doesNotContain("商户卡退出公示天数");

        archiveLimit(elsewhere());
        assertThat(blank()).as("别的综合体填的不算").contains("一次性存档条数");
        archiveLimit(project);
        assertThat(blank()).doesNotContain("一次性存档条数");

        storedValueBonus(1, "now() + interval '1 day'");
        assertThat(blank()).as("还没到生效时间").contains("综合体通用卡充值赠送比例");
        storedValueBonus(2, "now() - interval '1 hour'");
        assertThat(blank()).as("不送赠送金就填 0，也算填好").doesNotContain("综合体通用卡充值赠送比例");

        itemTypes();
        assertThat(blank()).as("保险没有宽限期，装修截止日不是证照").doesNotContain("证照宽限期天数");
        jdbc.update("UPDATE compliance_item_type_configs SET grace_days = NULL, grace_min_days = NULL, grace_max_days = NULL WHERE item_type = 'food_license'");
        assertThat(blank()).contains("证照宽限期天数");

        // 数值不变、只补上下限，也走三审后落库。
        String review = "b200_cap_" + s;
        staffSettings.savePenaltyCapRevision(review, staffSettings.numericSetting("payroll_penalty_cap_bps", "global"),
                new StaffNumericSetting(2000, 1000, 2500), "b200");
        assertThat(blank()).as("还没批准").contains("员工扣除合计上限");
        staffSettings.applyPenaltyCapRevision(review);
        assertThat(blank()).doesNotContain("员工扣除合计上限");
    }

    /** 1139-R5（BSM:521「未填写上下限的参数不得上线」）：一个综合体一份，别的综合体的、在审的、批准了还没到日的都不算。 */
    @Test
    void settlementEffectiveDateRangeMustBeInUseForThisComplex() {
        String range = "结算规则生效日期范围";
        assertThat(blank()).contains(range);
        effectiveDateRange(elsewhere(), "active", false);
        effectiveDateRange(project, "active", true);
        effectiveDateRange(project, "scheduled", false);
        assertThat(blank()).contains(range);
        jdbc.update("UPDATE settlement_effective_date_ranges SET status = 'active' WHERE project_id = ? AND status = 'scheduled'", project);
        assertThat(blank()).doesNotContain(range);
    }

    /** 1122-R2（BSM:1070「须同时配置上下限」）：出厂那一份没有上下限不算定了，别的综合体的、在审的、批准了还没到日的也不算。 */
    @Test
    void onSiteDiscountFloorMustBeInUseForThisComplex() {
        String floor = "现场打折下限";
        assertThat(blank()).contains(floor);
        discountRule(elsewhere(), "active", false);
        discountRule(project, "active", true);
        discountRule(project, "scheduled", false);
        assertThat(blank()).contains(floor);
        jdbc.update("UPDATE bar_discount_rules SET status = 'active' WHERE project_id = ? AND status = 'scheduled'", project);
        assertThat(blank()).doesNotContain(floor);
    }

    /** 1091-R9（PGM:502、BSM:1834）：出厂只有数值、没有上下限；原数不动、只补上下限也算有人定过。 */
    @Test
    void reminderDaysAndAnomalySensitivityNeedBounds() {
        String[] reminders = {"线索未跟进提醒天数", "合同续约提醒天数"};
        jdbc.update("UPDATE notification_windows SET min_days = NULL, max_days = NULL");
        jdbc.update("UPDATE analytics_anomaly_config SET min_pct = NULL, max_pct = NULL");
        assertThat(blank()).contains(reminders).contains("经营指标异常提醒灵敏度");

        jdbc.update("UPDATE notification_windows SET min_days = days, max_days = days WHERE window_key = 'leasing.lead_follow_up'");
        assertThat(blank()).doesNotContain(reminders[0]).contains(reminders[1]);
        jdbc.update("UPDATE notification_windows SET min_days = days, max_days = days WHERE window_key = 'contract.renewal'");
        assertThat(blank()).doesNotContain(reminders).contains("经营指标异常提醒灵敏度");
        jdbc.update("UPDATE analytics_anomaly_config SET min_pct = 0.3, max_pct = 0.9");
        assertThat(blank()).doesNotContain("经营指标异常提醒灵敏度");
    }

    /** 1091-R3（PGM:529「按审批类型可配……须同时配置上下限」）：1～30 个工作日是系统自带的，逐种填过才算。 */
    @Test
    void approvalDeadlinesCountDownAsEachTypeIsSet() {
        jdbc.update("DELETE FROM approval_deadline_settings");
        List<String> types = reviews.listApprovalDeadlines().stream().map(SupervisorReviewService.ApprovalDeadline::actionType).toList();
        assertThat(missing("parameter_bounds")).contains("还有 " + types.size() + " 种审批的时限没定上限和下限");
        approvalDeadline(types.getFirst());
        assertThat(missing("parameter_bounds")).contains("还有 " + (types.size() - 1) + " 种审批的时限没定上限和下限");
        types.stream().skip(1).forEach(this::approvalDeadline);
        assertThat(missing("parameter_bounds")).noneMatch(line -> line.contains("种审批的时限"));
    }

    /** 1091-R3、R11（PGM:834「异常阈值后台按表计类型分别配置」）：没有已批准的那一份两样都没定；旧的那份不带阈值，只差阈值。 */
    @Test
    void energyNeedsReviewSettingsAndThresholds() {
        energySettings(project, "pending_review", 1, THRESHOLDS);
        energySettings(elsewhere(), "approved", 2, THRESHOLDS);
        assertThat(missing("parameter_bounds")).contains(NO_REVIEW_SETTINGS, NO_THRESHOLDS);
        energySettings(project, "approved", 3, null);
        assertThat(missing("parameter_bounds")).doesNotContain(NO_REVIEW_SETTINGS).contains(NO_THRESHOLDS);
        energySettings(project, "approved", 4, THRESHOLDS);
        assertThat(missing("parameter_bounds")).doesNotContain(NO_REVIEW_SETTINGS, NO_THRESHOLDS);
    }

    /** 1091-R3（BSM:1689）：单价按月取，只有下个月起用的那版时本月出不了账。1116-R1：面积看本综合体生效合同登记的，不看商户档案，别的综合体登记了也不算。 */
    @Test
    void propertyFeeNeedsThisMonthsRateAndTheAreaOfEveryLease() {
        String noRate = "本月起的物业费单价还没定";
        String noArea = "「夜色酒吧」的合同没登记计租面积，物业费出不了账";
        String contract = lease(bar, project, "shop", null);
        LocalDate month = YearMonth.now(LocalZone.ID).atDay(1);
        propertyFeeRate(month.plusMonths(1), 1500);
        assertThat(missing("parameter_bounds")).contains(noRate).doesNotContain(noArea);
        propertyFeeRate(month, 0);
        assertThat(missing("parameter_bounds")).as("填 0 算已定，也用不到面积").doesNotContain(noRate, noArea);
        jdbc.update("DELETE FROM property_fee_rates WHERE project_id = ?", project);
        propertyFeeRate(null, 1500);

        shop("b200_far_" + s, "别处酒吧", "bar", elsewhere());
        lease("b200_far_" + s, elsewhere(), "shop", null);
        shop("b200_off_" + s, "退租酒吧", "bar", project);
        jdbc.update("UPDATE contracts SET lifecycle_status = 'terminated' WHERE id = ?", lease("b200_off_" + s, project, "shop", null));
        jdbc.update("UPDATE merchants SET area_square_meter = 86.5 WHERE id = ?", bar);
        lease(bar, elsewhere(), "shop", 100);
        assertThat(missing("parameter_bounds")).as("没写起用日的（自始有效）也算定了").doesNotContain(noRate).contains(noArea)
                .doesNotContain(noArea.replace("夜色", "别处"), noArea.replace("夜色", "退租"));
        jdbc.update("UPDATE contracts SET rent_terms = '{\"resolvedAreaSqm\":0}' WHERE id = ?", contract);
        assertThat(missing("parameter_bounds")).as("没有铺位的登记 0").doesNotContain(noArea);
        jdbc.update("UPDATE merchants SET area_square_meter = NULL WHERE id = ?", bar);
        jdbc.update("UPDATE contracts SET rent_terms = '{\"resolvedAreaSqm\":86.5}' WHERE id = ?", contract);
        assertThat(missing("parameter_bounds")).doesNotContain(noArea);
    }

    @Test
    void spaceExpiryColoursMustBeThisComplexsOwn() {
        String colours = "铺位即将到期的颜色和提前天数还没按本综合体填过";
        expiryColour(elsewhere(), true);
        expiryColour(project, false);
        assertThat(missing("parameter_bounds")).as("平台默认、别的综合体、停用的都不算").contains(colours);
        expiryColour(project, true);
        assertThat(missing("parameter_bounds")).doesNotContain(colours);
    }

    /** 1091-R4、R8（BSM:1683「酒吧仍按每家酒吧配置…须同时配置上下限」；BSM:1071）：逐店那一行还要看营业日、提成费率变更通告期、提成费率。 */
    @Test
    void eachBarNeedsBusinessDayNoticePeriodAndCommissionBounds() {
        jdbc.update("UPDATE bar_commission_rate_configs SET min_rate_bp = NULL, max_rate_bp = NULL");
        assertThat(barBlank()).contains("营业日、提成费率变更通告期、卡座提成费率（销售、非销售）");

        barBusinessDay(2, "now() + interval '1 day'");
        assertThat(barBlank()).as("还没到生效时间").contains("营业日");
        barBusinessDay(1, "now() - interval '1 day'");
        assertThat(barBlank()).doesNotContain("营业日").contains("提成费率变更通告期");

        commissionNoticePeriod(true);
        assertThat(barBlank()).as("只有草稿").contains("提成费率变更通告期");
        commissionNoticePeriod(false);
        assertThat(barBlank()).doesNotContain("提成费率变更通告期");

        commissionRate("sales", 1500);
        assertThat(barBlank()).contains("卡座提成费率（非销售）");
        commissionRate("non_sales", 1000);
        assertThat(barBlank()).doesNotContain("卡座提成费率");
    }

    /** 1091-R4（BSM:1268、1301）：没有软上限时超了不提示，没有点位清单时巡检按手填项走。 */
    @Test
    void eachAmusementRideNeedsASoftCapAndInspectionPoints() {
        String park = "b200_amu_" + s;
        shop(park, "欢乐游乐场", "amusement", project);
        String far = "b200_amf_" + s;
        shop(far, "别处游乐场", "amusement", elsewhere());
        ride("碰碰车", park);
        ride("过山车", far);
        assertThat(rides()).containsExactly("游乐项目「碰碰车」还没填：运营容量（软上限）、巡检点位");

        softCap("碰碰车", 0, true);
        assertThat(rides()).as("软上限是 0 等于没填").containsExactly("游乐项目「碰碰车」还没填：运营容量（软上限）、巡检点位");
        softCap("碰碰车", 30, false);
        assertThat(rides()).as("没启用").containsExactly("游乐项目「碰碰车」还没填：运营容量（软上限）、巡检点位");
        softCap("碰碰车", 50, true);
        assertThat(rides()).as("1100-R11：比安全容量 40 还大等于没有软上限").containsExactly("游乐项目「碰碰车」还没填：运营容量（软上限）、巡检点位");
        softCap("碰碰车", 40, true);
        assertThat(rides()).containsExactly("游乐项目「碰碰车」还没填：巡检点位");
        jdbc.update("UPDATE amusement_projects SET inspection_points = '[{\"point_name\":\"一号点\",\"point_code\":\"P1\"}]' WHERE project_name = '碰碰车'"
                + " AND merchant_id = ?", park);
        assertThat(rides()).isEmpty();
    }

    /** 「这些参数还没定上限和下限」那一行列出的名称。 */
    private List<String> blank() {
        return missing("parameter_bounds").stream().filter(line -> line.startsWith("这些参数还没定上限和下限："))
                .flatMap(line -> Stream.of(line.substring(line.indexOf('：') + 1).split("、"))).toList();
    }

    private String barBlank() {
        return missing("parameter_bounds").stream().filter(line -> line.startsWith("「夜色酒吧」还没定上限和下限：")).collect(Collectors.joining());
    }

    private List<String> rides() {
        return missing("parameter_bounds").stream().filter(line -> line.startsWith("游乐项目")).toList();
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
                {"contract_deposit_refund_wait_policy", "min_arrears_months", "max_arrears_months", "arrears_months"},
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
        exitNoticeDays();
        archiveLimit(project);
        storedValueBonus(1, "now() - interval '1 hour'");
        jdbc.update("UPDATE staff_policy_settings SET updated_by = 'b200' WHERE policy_key = 'payroll_penalty_cap_bps'");
        jdbc.update("UPDATE notification_windows SET min_days = days, max_days = days");
        jdbc.update("UPDATE analytics_anomaly_config SET min_pct = surge_pct, max_pct = high_pct");
        reviews.listApprovalDeadlines().forEach(row -> approvalDeadline(row.actionType()));
        energySettings(project, "approved", 1, THRESHOLDS);
        propertyFeeRate(null, 1500);
        effectiveDateRange(project, "active", false);
        discountRule(project, "active", false);
        expiryColour(project, true);
        priceRule(ticket, "student", true);
        priceRule(ticket, "member", false);
        barBusinessDay(1, "now() - interval '1 day'");
        commissionNoticePeriod(false);
        commissionRate("sales", 1500);
        commissionRate("non_sales", 1000);
        jdbc.update("UPDATE dividend_tax_rate_versions SET rounding_mode = 'HALF_UP'");
        jdbc.update("UPDATE contract_approval_flows SET min_main_levels = 1, max_main_levels = 5");
        jdbc.update("UPDATE saved_bottle_manual_pickup_policy SET min_orders = 1, max_orders = 100");
        jdbc.update("""
                INSERT INTO ticket_reward_config_versions(id, kind, version, payload, effective_at, status, created_by, created_at, approved_at, published_at)
                SELECT 'b200_' || k || ?, k, 'V9.01', '{"fixedValue":12,"minimumValue":1,"maximumValue":99}', now() - interval '1 hour', 'approved', 'b200',
                       now() - interval '3 hour', now() - interval '2 hour', now() - interval '90 minutes'
                  FROM unnest(ARRAY['level_rolling_months','level_protection_months','level_notice_days','recovery_waiver']) k""", "_" + s);
        itemTypes();
        jdbc.update("INSERT INTO finance_reconciliation_stage_limits(project_id,stage,working_days,min_working_days,max_working_days)"
                + " VALUES(?,'pending_identification',3,1,5),(?,'pending_handling',3,1,5)", project, project);
        jdbc.update("""
                UPDATE merchants SET pending_clear_alert_minutes = 10, pending_clear_alert_min_minutes = 5, pending_clear_alert_max_minutes = 30,
                       pour_loss_rate_pct = 3, pour_loss_rate_min_pct = 1, pour_loss_rate_max_pct = 5,
                       table_transfer_limit = 2, table_transfer_limit_min = 1, table_transfer_limit_max = 5,
                       arrived_hold_extension_minutes = 60, arrived_hold_extension_min_minutes = 30, arrived_hold_extension_max_minutes = 90,
                       staff_booking_no_show_limit_pct = 20, staff_booking_no_show_limit_min_pct = 10, staff_booking_no_show_limit_max_pct = 30,
                       adjustment_review_level = 2, adjustment_review_min_level = 1, adjustment_review_max_level = 3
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

    private void exitNoticeDays() {
        jdbc.update("INSERT INTO merchant_card_exit_notice_policy(scope_id,publish_days,min_days,max_days) VALUES('global',30,15,60) ON CONFLICT DO NOTHING");
    }

    private void archiveLimit(String projectId) {
        jdbc.update("INSERT INTO archive_batch_limit_settings(project_id,limit_count,limit_min,limit_max) VALUES(?,20,1,100)", projectId);
    }

    /** 不送赠送金：比例、下限都填 0。 */
    private void storedValueBonus(int version, String effectiveAt) {
        jdbc.update("INSERT INTO ticket_reward_config_versions(id,kind,project_id,version,payload,effective_at,status,created_by,created_at,approved_at)"
                + " VALUES(?,'stored_value_bonus',?,?,'{\"fixedValue\":0,\"minimumValue\":0,\"maximumValue\":2000}'," + effectiveAt
                + ",'approved','b200',now() - interval '3 hour',now() - interval '2 hour')", "b200_svb" + version + "_" + s, project, "V0.0" + version);
    }

    /** 每类证照都填预警月数；宽限期除保险（没有宽限期）和装修截止日（不是证照）外都填。 */
    private void itemTypes() {
        jdbc.update("""
                INSERT INTO compliance_item_type_configs(item_type, warning_months, warning_min_months, warning_max_months, updated_by)
                SELECT t, 3, 1, 6, 'b200' FROM unnest(ARRAY['business_license','food_license','alcohol_license','fire_certificate','special_equipment',
                    'insurance','supplier_qualification','inspection_certificate','custom','fitout_deadline']) t
                ON CONFLICT (item_type) DO UPDATE SET warning_months = 3, warning_min_months = 1, warning_max_months = 6""");
        jdbc.update("UPDATE compliance_item_type_configs SET grace_days = 7, grace_min_days = 1, grace_max_days = 30"
                + " WHERE item_type NOT IN ('insurance', 'fitout_deadline')");
    }

    private void approvalDeadline(String actionType) {
        jdbc.update("INSERT INTO approval_deadline_settings(action_type,deadline_working_days,min_working_days,max_working_days) VALUES(?,3,1,5)"
                + " ON CONFLICT DO NOTHING", actionType);
    }

    private void energySettings(String projectId, String status, int order, String thresholds) {
        String keeper = "b200_eng_" + s;
        jdbc.update("INSERT INTO access_users(id,username,account_type,status,created_at) VALUES(?,?,'staff','active',now()) ON CONFLICT DO NOTHING", keeper, keeper);
        jdbc.update("INSERT INTO energy_review_settings(id,project_id,days,min_days,max_days,supervisor_id,review_id,status,created_at,anomaly_thresholds)"
                + " VALUES(?,?,7,1,30,?,?,?,now() + ? * interval '1 second',?::jsonb)", "b200_ers" + order + "_" + s, projectId, keeper,
                "b200_err" + order + "_" + s, status, order, thresholds);
    }

    /** 已批准的一版物业费单价；起用日在今天以后的待生效。 */
    private void propertyFeeRate(LocalDate from, long cents) {
        jdbc.update("INSERT INTO property_fee_rates(id,project_id,effective_from,status,rate_per_square_meter_cent,min_rate_per_square_meter_cent,"
                + "max_rate_per_square_meter_cent) VALUES(?,?,?,?,?,0,5000)", "b200_pfr_" + System.nanoTime(), project, from,
                from != null && from.isAfter(LocalDate.now(LocalZone.ID)) ? "scheduled" : "active", cents);
    }

    private void effectiveDateRange(String projectId, String status, boolean draft) {
        jdbc.update("INSERT INTO settlement_effective_date_ranges(id,project_id,earliest_days,latest_days,effective_from,status,is_draft)"
                + " VALUES(?,?,0,30,CURRENT_DATE,?,?)", "b200_edr_" + System.nanoTime(), projectId, status, draft);
    }

    private void discountRule(String projectId, String status, boolean draft) {
        jdbc.update("INSERT INTO bar_discount_rules(id,project_id,floor_bps,min_floor_bps,max_floor_bps,store_manager_bps,owner_bps,marketing_head_bps,"
                + "night_duty_manager_bps,entertainment_company_head_bps,project_head_or_above_bps,reason_categories,effective_from,status,is_draft)"
                + " VALUES(?,?,8000,6000,10000,8000,8000,8000,8000,8000,8000,ARRAY['招待'],CURRENT_DATE,?,?)", "b224_bdr_" + System.nanoTime(), projectId, status, draft);
    }

    private void expiryColour(String projectId, boolean active) {
        jdbc.update("INSERT INTO space_expiry_color_rules(id,project_id,category_name,color,threshold_days,min_threshold_days,max_threshold_days,active)"
                + " VALUES(?,?,'即将到期','#F59E0B',60,30,90,?)",
                "b200_col_" + System.nanoTime(), projectId, active);
    }

    private void barBusinessDay(int version, String effectiveAt) {
        jdbc.update("INSERT INTO bar_business_day_configs(id,bar_id,project_id,version,cutoff_hour,min_cutoff_hour,max_cutoff_hour,close_hour,min_close_hour,"
                + "max_close_hour,effective_at,status,reason,created_by,created_at,decided_by,decided_at) VALUES(?,?,?,?,7,5,9,6,5,8," + effectiveAt
                + ",'approved','上线核对','b200',now() - interval '3 day','b200',now() - interval '2 day')", "b200_bbd_" + version + "_" + s, bar, project,
                "V0.0" + version);
    }

    private void commissionNoticePeriod(boolean draft) {
        jdbc.update("INSERT INTO bar_commission_notice_periods(id,merchant_id,project_id,notice_days,min_days,max_days,effective_from,is_draft,updated_by)"
                + " VALUES(?,?,?,7,1,30,DATE '2026-01-01',?,'b200')", "b200_cnp_" + System.nanoTime(), bar, project, draft);
    }

    private void commissionRate(String role, int bps) {
        jdbc.update("INSERT INTO bar_commission_rate_configs(id,project_id,merchant_id,role_type,rate_bp,min_rate_bp,max_rate_bp,is_draft)"
                + " VALUES(?,?,?,?,?,500,2000,FALSE)", "b200_bcr_" + role.charAt(0) + "_" + s, project, bar, role, bps);
    }

    private void ride(String name, String merchant) {
        jdbc.update("INSERT INTO amusement_projects(id,project_name,capacity,open_status,merchant_id,created_at,updated_at) VALUES(?,?,40,'open',?,now(),now())",
                "b200_ride_" + System.nanoTime(), name, merchant);
    }

    private void softCap(String ride, int capacity, boolean enabled) {
        jdbc.update("INSERT INTO amusement_over_capacity_policy(project_id,operating_capacity,enabled,created_at,updated_at)"
                + " SELECT a.id, ?, ?, now(), now() FROM amusement_projects a JOIN merchants m ON m.id = a.merchant_id WHERE a.project_name = ? AND m.project_id = ?"
                + " ON CONFLICT (project_id) DO UPDATE SET operating_capacity = EXCLUDED.operating_capacity, enabled = EXCLUDED.enabled",
                capacity, enabled, ride, project);
    }

    private void ticketType(String id, String name) {
        jdbc.update("INSERT INTO ticket_types(id,ticket_name,base_calendar_price_mode,status,project_id,created_at,updated_at)"
                + " VALUES(?,?,'weekday_weekend_holiday','published',?,now(),now())", id, name, project);
    }

    /** 打八折；bounded 为假＝没填上下限。 */
    private void priceRule(String ticket, String variant, boolean bounded) {
        jdbc.update("INSERT INTO ticket_price_rules(id,ticket_type_id,variant_type,price_mode,discount_rate,min_value,max_value,status,created_at,updated_at)"
                + " VALUES(?,?,?,'derive_from_calendar_price',80,?,?,'active',now(),now())", "b200_tpr_" + System.nanoTime(), ticket, variant,
                bounded ? 50 : null, bounded ? 100 : null);
    }

    /** 商户服务工单、设施工单每一格都定好时限和上下限。 */
    private void workOrderDeadlines() {
        jdbc.update("""
                INSERT INTO merchant_service_work_order_policies(work_order_type, priority, handle_minutes, min_handle_minutes, max_handle_minutes)
                SELECT t, p, 60, 1, 10000 FROM unnest(ARRAY['repair','cleaning','complaint','service']) t, unnest(ARRAY['low','medium','high','critical']) p
                ON CONFLICT (work_order_type, priority) DO UPDATE SET handle_minutes = 60, min_handle_minutes = 1, max_handle_minutes = 10000""");
        jdbc.update("""
                INSERT INTO facility_work_order_policy(id, work_order_type, priority, response_minutes, min_response_minutes, max_response_minutes,
                    handle_minutes, min_handle_minutes, max_handle_minutes)
                SELECT 'b200_' || t || '_' || p, t, p, 30, 1, 10000, 240, 1, 10000
                  FROM unnest(ARRAY['repair','cleaning','complaint','rectification','inspection','internal_collaboration','other']) t,
                       unnest(ARRAY['urgent','high','normal']) p
                ON CONFLICT (work_order_type, priority) DO UPDATE SET active = TRUE, response_minutes = 30, min_response_minutes = 1, max_response_minutes = 10000,
                    handle_minutes = 240, min_handle_minutes = 1, max_handle_minutes = 10000""");
    }

    private void whitelist(String kind, boolean enabled) {
        jdbc.update("INSERT INTO mdm_" + kind + "_whitelist(id," + ("app".equals(kind) ? "package_name" : "domain") + ",enabled) VALUES(?,?,?)",
                "b200_wl_" + System.nanoTime(), "work.example." + System.nanoTime(), enabled);
    }

    private void venueHours(String projectId, boolean draft) {
        String space = "b200_ven_" + System.nanoTime();
        jdbc.update("INSERT INTO spaces(id,project_id,space_name,space_type,status,created_at,updated_at) VALUES(?,?,'主场馆','venue','active',now(),now())",
                space, projectId);
        jdbc.update("INSERT INTO venue_business_hours(id,venue_id,day_of_week,open_time,close_time,is_draft) VALUES(?,?,1,'10:00','22:00',?)",
                "b200_vbh_" + System.nanoTime(), space, draft);
    }

    private void shop(String id, String name, String type, String projectId) {
        jdbc.update("INSERT INTO merchants(id,merchant_name,merchant_type,status,project_id,created_at,updated_at) VALUES(?,?,?,'active',?,now(),now())",
                id, name, type, projectId);
    }

    /** 绑了一个空间的生效合同；计租面积空＝没登记。 */
    private String lease(String merchant, String projectId, String spaceType, Integer area) {
        String id = "b200_ctr_" + System.nanoTime();
        jdbc.update("INSERT INTO spaces(id,project_id,space_name,space_type,status,created_at,updated_at) VALUES(?,?,'铺位',?,'active',now(),now())",
                id, projectId, spaceType);
        jdbc.update("INSERT INTO contracts(id,merchant_id,contract_subject_id,settlement_subject_id,effective_date,expiry_date,rent_terms,lifecycle_status,"
                + "project_id,created_at,updated_at) VALUES(?,?,'cs','ss','2026-01-01','2030-12-31',jsonb_strip_nulls(jsonb_build_object('resolvedAreaSqm',?::int)),"
                + "'effective',?,now(),now())", id, merchant, area, projectId);
        jdbc.update("INSERT INTO contract_spaces(contract_id,space_id,project_id,created_at) VALUES(?,?,?,now())", id, id, projectId);
        return id;
    }

    /** 另一个综合体，同一用例里多次要用同一个。 */
    private String elsewhere() {
        String id = "b200_els_" + s;
        jdbc.update("INSERT INTO projects(id,venue_type,name,status,created_at,updated_at) VALUES(?,'complex',?,'active',now(),now()) ON CONFLICT DO NOTHING",
                id, "别的综合体" + s);
        return id;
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

    /** 定金数额的上下限两种规则都带；免费取消时限只有全店规则填。 */
    private void rule(String scopeType, String scopeId, String mode, Long fixed, Integer ratio) {
        Integer cancel = "bar".equals(scopeType) ? 0 : null;
        jdbc.update("INSERT INTO bar_deposit_rules(id,bar_id,merchant_id,scope_type,scope_id,mode,fixed_amount_cent,ratio_bps,min_deposit_value,max_deposit_value,"
                + "min_cancel_free_minutes,max_cancel_free_minutes) VALUES(?,?,?,?,?,?,?,?,0,1000000,?,?)", "b200_dep_" + System.nanoTime(), bar, bar, scopeType,
                scopeId, mode, fixed, ratio, cancel, cancel);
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
