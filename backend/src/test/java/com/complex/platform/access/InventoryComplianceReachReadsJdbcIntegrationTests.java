package com.complex.platform.access;

// 文件版本：V0.01

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.authentication;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.complex.platform.auth.SessionIssuer;
import com.complex.platform.support.StaffRequestFixture;
import com.jayway.jsonpath.JsonPath;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.RequestPostProcessor;
import org.springframework.transaction.annotation.Transactional;

/**
 * 第十八批 DF 段第 463 条（真库、真实入口、真实授权链、蛇形键）。
 * 463-R5（看-39「按权限管得到的项目放开查看，盘点时可直接选物料，这个是权限设置的问题」；PGM:659「被分配了可跨项目角色的员工（含经岗位得到），
 * 在所分配的权限内可以查看、处理该角色可查看项目的数据。」；PGM:660「没有相应价格权限的……不得查看」；第十八批裁决 71）：库存台账页五个读取
 * （物料、余额、流水、出库成本汇总、吧台消耗统计）对不挂商户的员工按入口权限码可触及的项目放开（成本汇总按 inventory.cost.view，其余按
 * inventory.stock.view），流水的成本列按成本码可触及的范围显示；合规关键日期、证照台账、到期提醒三张清单按各自查看码可触及的项目读。
 * 463-R6（2026-12-01 判-3②「划了哪些就给哪些」，逐项放开、全部加时段；第十八批裁决 77「外审账号在各清单、明细和导出里只看得到这段时间内发生的记录；
 * 没有发生日期的资料……照常显示」；PGM:682「外部审计/监管只能查看划定的范围与时间段」）：外部人员账号只到本人项目，划了时段的流水按建立时刻、
 * 成本汇总与吧台消耗按与时段重叠的营业日、合同关键日期与到期提醒按到期日截；物料、结存、证照照常。修复前不挂商户的员工与外部人员账号一律
 * 403 MERCHANT_SCOPE_REQUIRED。回归：最高权限与平台管理员看全部；商户账号只看本商户。
 */
@SpringBootTest(properties = {
        "spring.datasource.url=${SETTLE_TEST_DB_URL:jdbc:postgresql://127.0.0.1:5432/complex_test}",
        "spring.datasource.username=complex",
        "spring.datasource.password=${COMPLEX_DATABASE_PASSWORD:complex_dev_pwd}"
})
@AutoConfigureMockMvc
@Transactional
class InventoryComplianceReachReadsJdbcIntegrationTests {

    /** 流水与出品时刻、统计期间、到期日：取远期，共享库里别的用例不会落在这几天。 */
    private static final String MAY_AT = "TIMESTAMPTZ '2097-05-21 12:00:00+08'";
    private static final String JUL_AT = "TIMESTAMPTZ '2097-07-01 12:00:00+08'";
    private static final String APR_AT = "TIMESTAMPTZ '2097-04-20 12:00:00+08'";
    private static final String MAY = "?period_start=2097-05-01&period_end=2097-05-31";
    private static final String MAY_TO_JUL = "?period_start=2097-05-01&period_end=2097-07-31";
    private static final String JUL = "?period_start=2097-07-01&period_end=2097-07-31";
    private static final String APR_TO_MAY = "?period_start=2097-04-01&period_end=2097-05-31";
    private static final String ITEMS = "/api/v1/inventory/items";
    private static final String BALANCES = "/api/v1/inventory/stock-balances";
    private static final String MOVEMENTS = "/api/v1/inventory/stock-movements?size=200";
    private static final String COST = "/api/v1/inventory/cost-summary";
    private static final String CONSUMPTION = "/api/v1/inventory/bar-consumption-stats";
    private static final String KEY_DATES = "/api/v1/compliance/contract-key-dates";
    private static final String EXPIRY_ITEMS = "/api/v1/compliance/expiry-items";
    private static final String REMINDERS = "/api/v1/compliance/reminders";
    private static final String STOCK_VIEW = "inventory.stock.view";
    private static final String COST_VIEW = "inventory.cost.view";
    private static final String[] COMPLIANCE_CODES = {"compliance.contract_key_date.view", "compliance.expiry_item.view",
            "compliance.reminder.view"};
    private static final String[] VENDOR_CODES = {STOCK_VIEW, COST_VIEW, "compliance.contract_key_date.view",
            "compliance.expiry_item.view", "compliance.reminder.view"};

    @Autowired private MockMvc mockMvc;
    @Autowired private JdbcTemplate jdbc;

    private final String s = Long.toString(ThreadLocalRandom.current().nextLong(1_000_000_000L, 10_000_000_000L));
    private StaffRequestFixture staffs;
    private String p1;
    private Bar a;
    private Bar b;
    private String platformItem;
    /** p1 酒吧另有的一笔 7 月 1 日出库流水（成本 50000）、到期日 6 月 30 日的合同关键日期与到期提醒。 */
    private String julMovement;
    /** p1 酒吧另有的一笔 4 月 20 日出库流水（成本 70000）与同日一瓶已出品：早于外审时段起日。 */
    private String aprMovement;
    private String junKeyDate;
    private String junReminder;

    /** 一个综合体里一家酒吧（即商户）的夹具编号：物料、余额、5 月 21 日出库流水（成本 30000）、5 月 20 日到期的合同关键日期与提醒、证照。 */
    private record Bar(String project, String merchant, String item, String balance, String movement, String keyDate,
            String expiryItem, String reminder) {
    }

    @BeforeEach
    void seed() {
        staffs = new StaffRequestFixture(jdbc);
        a = bar("1", "甲");
        b = bar("2", "乙");
        p1 = a.project();
        platformItem = "r463itm_0_" + s;
        jdbc.update("INSERT INTO inventory_items (id, item_name, item_type, unit, status, created_at, updated_at)"
                + " VALUES (?, '第463条回归平台自有物料', 'consumable', '件', 'active', now(), now())", platformItem);
        julMovement = movement("1j_" + s, a, JUL_AT, 50000);
        order("1_" + s, a.merchant(), "1j_" + s, JUL_AT);
        aprMovement = movement("1a_" + s, a, APR_AT, 70000);
        order("1_" + s, a.merchant(), "1a_" + s, APR_AT);
        junKeyDate = keyDate("1j_" + s, a.merchant(), "2097-06-30");
        junReminder = reminder("1j_" + s, a.merchant(), a.expiryItem(), "2097-06-30");
    }

    @AfterEach
    void signOut() {
        SecurityContextHolder.clearContext();
    }

    /** 463-R5 a 平台库管（本人在 p1、不挂商户、普通角色持库存查看码）：物料、余额、流水、吧台消耗只见 p1 与平台自有物料。修复前 403。 */
    @Test
    void platformKeeperReadsReachableProjectInventory() throws Exception {
        RequestPostProcessor keeper = staffs.staff("r463usr_kp_" + s, "staff", p1, null, STOCK_VIEW);
        assertThat(this.<String>read(keeper, ITEMS, "$.data.items[*].id")).contains(a.item(), platformItem).doesNotContain(b.item());
        assertThat(this.<String>read(keeper, BALANCES, "$.data.items[*].id")).contains(a.balance()).doesNotContain(b.balance());
        assertThat(this.<String>read(keeper, BALANCES, "$.data.items[?(@.id == '" + a.balance() + "')].item_id")).containsExactly(a.item());
        assertThat(this.<String>read(keeper, BALANCES, "$.data.items[?(@.id == '" + a.balance() + "')].location_id"))
                .containsExactly("r463loc_1_" + s);
        assertThat(this.<Map<String, Object>>read(keeper, BALANCES, "$.data.items[?(@.id == '" + a.balance() + "')]").getFirst())
                .containsKey("location_name");
        assertThat(this.<String>read(keeper, MOVEMENTS, "$.data.items[*].id")).containsExactlyInAnyOrder(a.movement(), julMovement, aprMovement);
        mockMvc.perform(get(MOVEMENTS).with(keeper)).andExpect(jsonPath("$.data.total").value(3));
        assertThat(this.<String>read(keeper, CONSUMPTION + MAY, "$.data[*].bar_id")).containsExactly(a.merchant());
    }

    /** 463-R5 b 财务 BP（本人在 p1，持库存与成本查看码）：出库成本汇总只算 p1；带 p2 酒吧的 merchant_id 得 200、金额 0。修复前 403。 */
    @Test
    void financeBpCostSummaryCountsReachableProjectOnly() throws Exception {
        RequestPostProcessor bp = staffs.staff("r463usr_bp_" + s, "staff", p1, null, STOCK_VIEW, COST_VIEW);
        mockMvc.perform(get(COST + MAY).with(bp)).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.outbound_total_cost_cent").value(30000))
                .andExpect(jsonPath("$.data.outbound_movement_count").value(1));
        mockMvc.perform(get(COST + MAY + "&merchant_id=" + b.merchant()).with(bp)).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.outbound_total_cost_cent").value(0))
                .andExpect(jsonPath("$.data.outbound_movement_count").value(0));
    }

    /**
     * 463-R5 c 账号一（PGM:660 成本按价格权限可触及的范围）：库存查看码来自勾了全部项目的角色、成本查看码只来自普通角色（本人在 p1）——
     * 流水见 p1、p2，p2 那条不显示成本；出库成本汇总只计 p1。修复前 403。
     */
    @Test
    void costColumnFollowsCostCodeReachNotStockCodeReach() throws Exception {
        String id = "r463usr_c1_" + s;
        RequestPostProcessor narrowCost = staffs.staff(id, "staff", p1, null, COST_VIEW);
        extraRole(id, "1", true, STOCK_VIEW);
        assertThat(this.<String>read(narrowCost, MOVEMENTS, "$.data.items[*].id")).contains(a.movement(), julMovement, b.movement());
        assertThat(this.<Object>read(narrowCost, MOVEMENTS, "$.data.items[?(@.id == '" + b.movement() + "')].total_cost_cent"))
                .containsExactly((Object) null);
        assertThat(this.<Object>read(narrowCost, MOVEMENTS, "$.data.items[?(@.id == '" + a.movement() + "')].total_cost_cent"))
                .containsExactly(30000);
        mockMvc.perform(get(COST + MAY).with(narrowCost)).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.outbound_total_cost_cent").value(30000));
    }

    /** 463-R5 c 账号二：两个码都来自勾了 p1、p2 的可跨项目角色——成本汇总两家都计（60000、2 笔），两条流水都带成本。修复前 403。 */
    @Test
    void crossProjectRoleReadsBothProjectsCosts() throws Exception {
        String id = "r463usr_c2_" + s;
        RequestPostProcessor both = staffs.staff(id, "staff", p1, null, STOCK_VIEW, COST_VIEW);
        tick("role_" + id, p1, b.project());
        mockMvc.perform(get(COST + MAY).with(both)).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.outbound_total_cost_cent").value(60000))
                .andExpect(jsonPath("$.data.outbound_movement_count").value(2));
        assertThat(this.<Object>read(both, MOVEMENTS, "$.data.items[?(@.id == '" + a.movement() + "')].total_cost_cent"))
                .containsExactly(30000);
        assertThat(this.<Object>read(both, MOVEMENTS, "$.data.items[?(@.id == '" + b.movement() + "')].total_cost_cent"))
                .containsExactly(30000);
    }

    /** 463-R5 c 账号三（M736：码只来自逐个勾选的可跨项目角色时，只到勾中的项目，本人项目不算）：本人在 p1、角色只勾了 p2——只见 p2。修复前 403。 */
    @Test
    void tickedRoleReachesTickedProjectOnly() throws Exception {
        String id = "r463usr_c3_" + s;
        RequestPostProcessor ticked = staffs.staff(id, "staff", p1, null, STOCK_VIEW);
        tick("role_" + id, b.project());
        assertThat(this.<String>read(ticked, ITEMS, "$.data.items[*].id")).contains(b.item()).doesNotContain(a.item());
        assertThat(this.<String>read(ticked, MOVEMENTS, "$.data.items[*].id")).contains(b.movement()).doesNotContain(a.movement());
    }

    /** 463-R5 d 内部稽核（本人在 p1、挂内部审计种子角色）：四个库存查看码读取只见 p1；种子角色没有成本查看码，成本汇总照实 403（第 494 条补授）。 */
    @Test
    void internalAuditorReadsOwnProjectStockButNotCost() throws Exception {
        RequestPostProcessor auditor = internalAuditor("r463usr_ia_" + s, p1);
        assertThat(this.<String>read(auditor, ITEMS, "$.data.items[*].id")).contains(a.item()).doesNotContain(b.item());
        assertThat(this.<String>read(auditor, BALANCES, "$.data.items[*].id")).contains(a.balance()).doesNotContain(b.balance());
        assertThat(this.<String>read(auditor, MOVEMENTS, "$.data.items[*].id")).containsExactlyInAnyOrder(a.movement(), julMovement, aprMovement);
        assertThat(this.<String>read(auditor, CONSUMPTION + MAY, "$.data[*].bar_id")).containsExactly(a.merchant());
        mockMvc.perform(get(COST + MAY).with(auditor)).andExpect(status().isForbidden())
                .andExpect(jsonPath("$.detail_code").value("PERMISSION_DENIED"));
    }

    /** 463-R5 e 没有项目归属的员工 403 PROJECT_SCOPE_REQUIRED。 */
    @Test
    void homelessStaffNeedsProject() throws Exception {
        RequestPostProcessor homeless = staffs.staff("r463usr_np_" + s, "staff", null, null, STOCK_VIEW);
        mockMvc.perform(get(MOVEMENTS).with(homeless)).andExpect(status().isForbidden())
                .andExpect(jsonPath("$.detail_code").value("PROJECT_SCOPE_REQUIRED"));
    }

    /** 463-R5 f 回归：最高权限与平台管理员两家全见。 */
    @Test
    void masterAndPlatformAdminReadEveryProject() throws Exception {
        RequestPostProcessor admin = staffs.staff("r463usr_pa_" + s, "platform_admin", null, null, STOCK_VIEW, COST_VIEW);
        for (RequestPostProcessor who : List.of(master(), admin)) {
            assertThat(this.<String>read(who, ITEMS, "$.data.items[*].id")).contains(a.item(), b.item(), platformItem);
            assertThat(this.<String>read(who, BALANCES, "$.data.items[*].id")).contains(a.balance(), b.balance());
            assertThat(this.<String>read(who, MOVEMENTS, "$.data.items[*].id")).contains(a.movement(), b.movement());
            assertThat(this.<String>read(who, CONSUMPTION + MAY, "$.data[*].bar_id")).contains(a.merchant(), b.merchant());
        }
    }

    /** 463-R5 g 回归：商户账号只看本商户（物料里没有平台自有物料）；成本汇总带别家 merchant_id 仍只计本商户。 */
    @Test
    void merchantKeepsOwnScope() throws Exception {
        RequestPostProcessor merchant = staffs.staff("r463usr_ma_" + s, "staff", p1, a.merchant(), STOCK_VIEW, COST_VIEW);
        assertThat(this.<String>read(merchant, ITEMS, "$.data.items[*].id")).contains(a.item()).doesNotContain(b.item(), platformItem);
        mockMvc.perform(get(COST + MAY + "&merchant_id=" + b.merchant()).with(merchant)).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.outbound_total_cost_cent").value(30000));
    }

    /** 463-R5 h（J459-01、J461-04）：平台公司员工没配可跨项目角色——p1、p2 的余额、流水、吧台消耗都不在，物料只剩平台自有，成本汇总为 0。 */
    @Test
    void platformCompanyStaffWithoutCrossRoleSeesPlatformItemsOnly() throws Exception {
        RequestPostProcessor hq = staffs.staff("r463usr_hq_" + s, "staff", "platform-company", null, STOCK_VIEW, COST_VIEW);
        assertThat(this.<String>read(hq, ITEMS, "$.data.items[*].id")).contains(platformItem).doesNotContain(a.item(), b.item());
        assertThat(this.<String>read(hq, BALANCES, "$.data.items[*].id")).doesNotContain(a.balance(), b.balance());
        assertThat(this.<String>read(hq, MOVEMENTS, "$.data.items[*].id")).doesNotContain(a.movement(), julMovement, b.movement());
        assertThat(this.<String>read(hq, CONSUMPTION + MAY, "$.data[*].bar_id")).doesNotContain(a.merchant(), b.merchant());
        mockMvc.perform(get(COST + MAY + "&merchant_id=" + a.merchant()).with(hq)).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.outbound_total_cost_cent").value(0));
    }

    /** 463-R3 ① 内部稽核、② 本项目不挂商户的合规员读合规三清单：只看本项目经营的商户。 */
    @Test
    void auditorAndProjectComplianceStaffReadOwnProjectsComplianceLists() throws Exception {
        RequestPostProcessor auditor = internalAuditor("r463usr_cia_" + s, p1);
        RequestPostProcessor officer = staffs.staff("r463usr_co_" + s, "staff", p1, null, COMPLIANCE_CODES);
        for (RequestPostProcessor who : List.of(auditor, officer)) {
            assertThat(this.<String>read(who, KEY_DATES, "$.data.items[*].merchant_id")).containsOnly(a.merchant());
            assertThat(this.<String>read(who, EXPIRY_ITEMS, "$.data.items[*].merchant_id")).containsOnly(a.merchant());
            assertThat(this.<String>read(who, REMINDERS, "$.data.items[*].id")).contains(a.reminder()).doesNotContain(b.reminder());
        }
    }

    /** 463-R3 ③ 可查看全部项目的员工、⑤ 最高权限两家都在；⑥ 商户账号只看本商户。 */
    @Test
    void allProjectsStaffAndMasterReadEveryComplianceListMerchantKeepsOwn() throws Exception {
        String allId = "r463usr_call_" + s;
        RequestPostProcessor allProjects = staffs.staff(allId, "staff", p1, null, COMPLIANCE_CODES);
        jdbc.update("UPDATE roles SET view_all_projects = TRUE WHERE id = ?", "role_" + allId);
        for (RequestPostProcessor who : List.of(allProjects, master())) {
            assertThat(this.<String>read(who, KEY_DATES, "$.data.items[*].merchant_id")).contains(a.merchant(), b.merchant());
            assertThat(this.<String>read(who, EXPIRY_ITEMS, "$.data.items[*].merchant_id")).contains(a.merchant(), b.merchant());
            assertThat(this.<String>read(who, REMINDERS, "$.data.items[*].id")).contains(a.reminder(), b.reminder());
        }
        RequestPostProcessor merchantA = staffs.staff("r463usr_cma_" + s, "staff", p1, a.merchant(), COMPLIANCE_CODES);
        assertThat(this.<String>read(merchantA, KEY_DATES, "$.data.items[*].merchant_id")).containsOnly(a.merchant());
    }

    /**
     * 463-R6 A.3 划了 2097-05-01～2097-05-31 的外部人员账号（本人在 p1）：物料、结存、证照照常只到 p1；流水只见时段内建立的；成本汇总与吧台消耗
     * 只算所选期间与时段重叠的营业日、没有重叠得 0 或空表（期间回显原请求）；合同关键日期与到期提醒按到期日截。修复前 403。
     * 所选期间起日早于时段起日（2097-04-01～2097-05-31）：4 月 20 日那笔出库与出品不计，钉住按时段起日截取的一侧。
     */
    @Test
    void windowedExternalAuditorReadsOwnProjectInventoryAndComplianceInsideWindow() throws Exception {
        String extId = "r463usr_ext_" + s;
        RequestPostProcessor ext = staffs.staff(extId, "outsourced_vendor", p1, null, VENDOR_CODES);
        setWindow(extId, "2097-05-01", "2097-05-31");

        assertThat(this.<String>read(ext, ITEMS, "$.data.items[*].id")).contains(a.item()).doesNotContain(b.item());
        assertThat(this.<String>read(ext, BALANCES, "$.data.items[*].id")).contains(a.balance()).doesNotContain(b.balance());
        assertThat(this.<String>read(ext, MOVEMENTS, "$.data.items[*].id")).containsExactly(a.movement());
        mockMvc.perform(get(MOVEMENTS).with(ext)).andExpect(jsonPath("$.data.total").value(1));

        mockMvc.perform(get(COST + MAY_TO_JUL).with(ext)).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.outbound_total_cost_cent").value(30000))
                .andExpect(jsonPath("$.data.outbound_movement_count").value(1))
                .andExpect(jsonPath("$.data.period_start").value("2097-05-01"))
                .andExpect(jsonPath("$.data.period_end").value("2097-07-31"));
        mockMvc.perform(get(COST + APR_TO_MAY).with(ext)).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.outbound_total_cost_cent").value(30000))
                .andExpect(jsonPath("$.data.outbound_movement_count").value(1))
                .andExpect(jsonPath("$.data.period_start").value("2097-04-01"));
        mockMvc.perform(get(COST + JUL).with(ext)).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.outbound_total_cost_cent").value(0))
                .andExpect(jsonPath("$.data.outbound_movement_count").value(0));
        assertThat(this.<Integer>read(ext, CONSUMPTION + MAY_TO_JUL, "$.data[?(@.bar_id == '" + a.merchant() + "')].quantity"))
                .containsExactly(1);
        assertThat(this.<Integer>read(ext, CONSUMPTION + APR_TO_MAY, "$.data[?(@.bar_id == '" + a.merchant() + "')].quantity"))
                .containsExactly(1);
        assertThat(this.<String>read(ext, CONSUMPTION + JUL, "$.data[*].bar_id")).isEmpty();

        assertThat(this.<String>read(ext, KEY_DATES, "$.data.items[*].id")).contains(a.keyDate()).doesNotContain(junKeyDate, b.keyDate());
        assertThat(this.<String>read(ext, REMINDERS, "$.data.items[*].id")).contains(a.reminder()).doesNotContain(junReminder, b.reminder());
        assertThat(this.<String>read(ext, EXPIRY_ITEMS, "$.data.items[*].id")).contains(a.expiryItem()).doesNotContain(b.expiryItem());
    }

    /** 463-R6 A.4 没划时段的外部人员账号（全表 #235）：看本人项目的全部时间。修复前 403。 */
    @Test
    void unwindowedExternalAuditorSeesOwnProjectAllTime() throws Exception {
        RequestPostProcessor ext = staffs.staff("r463usr_exn_" + s, "outsourced_vendor", p1, null, VENDOR_CODES);
        assertThat(this.<String>read(ext, MOVEMENTS, "$.data.items[*].id")).contains(a.movement(), julMovement).doesNotContain(b.movement());
        assertThat(this.<String>read(ext, REMINDERS, "$.data.items[*].id")).contains(a.reminder(), junReminder).doesNotContain(b.reminder());
    }

    // ---------- 夹具 ----------

    /** 一个综合体、一家酒吧：物料、余额、5 月 21 日出库流水与出品、5 月 20 日到期的合同关键日期与到期提醒、9 月 30 日到期的证照。 */
    private Bar bar(String tag, String label) {
        String n = tag + "_" + s;
        String project = "r463prj_" + n;
        String merchant = "r463bar_" + n;
        jdbc.update("INSERT INTO projects(id,venue_type,name,status,created_at,updated_at) VALUES(?,'complex',?,'active',now(),now())",
                project, "第463条回归综合体" + label + s);
        jdbc.update("INSERT INTO merchants(id,merchant_name,merchant_type,status,project_id,created_at,updated_at)"
                + " VALUES(?,?,'bar','active',?,now(),now())", merchant, "第463条回归酒吧" + label + s, project);
        String item = "r463itm_" + n;
        jdbc.update("INSERT INTO inventory_items (id, item_name, item_type, unit, status, merchant_id, created_at, updated_at)"
                + " VALUES (?, '第463条回归酒水', 'spirit', '瓶', 'active', ?, now(), now())", item, merchant);
        String balance = "r463bal_" + n;
        jdbc.update("INSERT INTO inventory_stock_balances (id, item_id, location_id, quantity, reserved_quantity, available_quantity,"
                + " merchant_id, project_id, updated_at) VALUES (?, ?, ?, 10, 0, 10, ?, ?, now())", balance, item, "r463loc_" + n, merchant, project);
        Bar bar = new Bar(project, merchant, item, balance, null, null, null, null);
        String movement = movement(n, bar, MAY_AT, 30000);
        jdbc.update("INSERT INTO bar_tables (id, bar_id, merchant_id, table_code, table_name, table_type, status, created_at, updated_at)"
                + " VALUES (?, ?, ?, 'K1', '卡座 K1', 'card_seat', 'available', now(), now())", "r463tbl_" + n, merchant, merchant);
        jdbc.update("INSERT INTO bar_products (id, bar_id, merchant_id, product_name, product_type, price_cent, inventory_item_id, status,"
                + " created_at, updated_at) VALUES (?, ?, ?, '第463条回归酒水 整瓶', 'liquor', 88800, ?, 'active', now(), now())",
                "r463bp_" + n, merchant, merchant, item);
        order(n, merchant, n, MAY_AT);
        String keyDate = keyDate(n, merchant, "2097-05-20");
        String expiryItem = "r463exp_" + n;
        jdbc.update("INSERT INTO compliance_expiry_items (id, subject_type, subject_id, merchant_id, item_type, item_name, valid_to,"
                + " expiry_action, status, owner_user_id, source_type, human_confirmed, created_at, updated_at) VALUES (?, 'merchant', ?, ?,"
                + " 'business_license', '营业执照', DATE '2097-09-30', 'remind_only', 'active', 'r463_owner', 'manual', TRUE, now(), now())",
                expiryItem, merchant, merchant);
        String reminder = reminder(n, merchant, expiryItem, "2097-05-20");
        return new Bar(project, merchant, item, balance, movement, keyDate, expiryItem, reminder);
    }

    /** 一条带成本的出库流水（只有源库位）。 */
    private String movement(String n, Bar bar, String at, int costCent) {
        String id = "r463mv_" + n;
        jdbc.update("INSERT INTO inventory_stock_movements (id, movement_type, item_id, source_location_id, target_location_id, quantity, merchant_id,"
                + " project_id, unit_cost_cent, total_cost_cent, status, created_at) VALUES (?, 'outbound', ?, ?, NULL, 1, ?, ?, ?, ?,"
                + " 'completed', " + at + ")", id, bar.item(), "r463loc_" + n, bar.merchant(), bar.project(), costCent, costCent);
        return id;
    }

    /** 该酒吧卡座 K1 一张酒水订单、一瓶整瓶已出品（商品与卡座在 bar() 里建，编号后缀取 barTag）。 */
    private void order(String barTag, String merchant, String orderTag, String at) {
        jdbc.update("INSERT INTO bar_orders (id, bar_id, merchant_id, table_id, order_source, status, total_amount_cent, created_at, updated_at)"
                + " VALUES (?, ?, ?, ?, 'staff', 'submitted', 88800, now(), now())", "r463bo_" + orderTag, merchant, merchant, "r463tbl_" + barTag);
        jdbc.update("INSERT INTO bar_order_items (id, order_id, product_id, product_name, quantity, unit_price_cent, amount_cent, delivery_status,"
                + " delivered_at, created_at, updated_at) VALUES (?, ?, ?, '第463条回归酒水 整瓶', 1, 88800, 88800, 'delivered', " + at + ", now(), now())",
                "r463boi_" + orderTag, "r463bo_" + orderTag, "r463bp_" + barTag);
    }

    private String keyDate(String n, String merchant, String due) {
        String id = "r463ckd_" + n;
        jdbc.update("INSERT INTO contract_key_dates (id, contract_id, merchant_id, date_type, title, due_date, status, owner_user_id,"
                + " source_type, human_confirmed, created_at, updated_at) VALUES (?, ?, ?, 'contract_end', '第463条回归合同到期日',"
                + " ?::date, 'active', 'r463_owner', 'manual', TRUE, now(), now())", id, "r463ctr_" + n, merchant, due);
        return id;
    }

    private String reminder(String n, String merchant, String expiryItem, String due) {
        String id = "r463rmd_" + n;
        jdbc.update("INSERT INTO compliance_reminders (id, source_type, source_id, reminder_type, due_date, reminder_at, severity, status,"
                + " blocking_suggested, message, generated_at, merchant_id) VALUES (?, 'compliance_expiry_item', ?, 'upcoming', ?::date,"
                + " DATE '2097-04-30', 'medium', 'open', FALSE, '营业执照即将到期', now(), ?)", id, expiryItem, due, merchant);
        return id;
    }

    /** 内部稽核：不挂商户的员工账号，挂内部审计种子角色；库存与合规查看码另由本人角色持有（不依赖种子授码时点），不持成本查看码。 */
    private RequestPostProcessor internalAuditor(String id, String project) {
        RequestPostProcessor auditor = staffs.staff(id, "staff", project, null, STOCK_VIEW, "compliance.contract_key_date.view",
                "compliance.expiry_item.view", "compliance.reminder.view");
        jdbc.update("INSERT INTO user_roles (user_id, role_id) VALUES (?, 'role_auditor_internal')", id);
        return auditor;
    }

    /** 另给本人挂一个角色（照 DividendFinanceReadScopeJdbcIntegrationTests.allProjectsFinance）：viewAll＝勾了「可以查看全部项目」。 */
    private void extraRole(String userId, String tag, boolean viewAll, String... codes) {
        String role = "role_" + userId + "_" + tag;
        jdbc.update("INSERT INTO roles (id, role_name, description, data_scope, status, created_at, view_all_projects)"
                + " VALUES (?, ?, '第463条回归', 'project', 'active', now(), ?)", role, "第463条回归角色" + tag + s, viewAll);
        for (String code : codes) {
            jdbc.update("INSERT INTO role_permissions (role_id, permission_code) VALUES (?, ?)", role, code);
        }
        jdbc.update("INSERT INTO user_roles (user_id, role_id) VALUES (?, ?)", userId, role);
    }

    /** 角色逐个勾选可查看的项目（可跨项目角色，照 AmusementIncidentWriteScopeJdbcIntegrationTests）。 */
    private void tick(String role, String... projects) {
        for (String project : projects) {
            jdbc.update("INSERT INTO role_viewable_projects (role_id, viewable_id) VALUES (?, ?)", role, project);
        }
    }

    // ---------- 请求 ----------

    /** 最高权限在「账号与权限」页给外部人员账号划外审数据时段（照 DividendFinanceReadScopeJdbcIntegrationTests）。 */
    private void setWindow(String user, String from, String to) throws Exception {
        mockMvc.perform(put("/api/v1/access/users/" + user + "/audit-data-window").with(master())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"idempotency_key\":\"r463-" + UUID.randomUUID() + "\",\"data_from\":\"" + from + "\",\"data_to\":\"" + to + "\"}"))
                .andExpect(status().isOk());
    }

    private <T> List<T> read(RequestPostProcessor who, String url, String path) throws Exception {
        String body = mockMvc.perform(get(url).with(who)).andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        return JsonPath.read(body, path);
    }

    /** 最高权限本人（保留超管账号，组织 platform-company、无商户），经后台 Web 终端。 */
    private RequestPostProcessor master() {
        AccessActor actor = new AccessActor(SessionIssuer.MASTER_USER_ID, SessionIssuer.MASTER_USERNAME,
                SessionIssuer.MASTER_ACCOUNT_TYPE, "platform-company", null, "active");
        return request -> {
            request.addHeader("X-Terminal-Type", "web");
            return authentication(new UsernamePasswordAuthenticationToken(actor, null,
                    List.of(new SimpleGrantedAuthority("ROLE_P0_STAFF")))).postProcessRequest(request);
        };
    }
}
