package com.complex.platform.inventory;

// 文件版本：V0.01

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.complex.platform.common.crypto.PiiCipher;
import com.complex.platform.support.WebLoginFixture;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.RequestPostProcessor;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * 第十八批 EY 段第 785 条 785-R3（BSM「派驻人员的成本与报酬」：「该酒吧要求的专用服装、专属培训、专用物料……均须分别记录、可分别统计」；BSM:1166「商户领用
 * 或出库时就按这个平均单价计成本」；BSM:1775 净利润同时扣进货成本与费用台账，同一笔不能扣两次；PGM:660 没有相应价格权限的不得查看成本价；规矩 32 登记错了
 * 可以修改）：店内普通出库登记给了哪名派驻人员，按出库成本计到人、不进费用台账、可作废重登，并入逐人统计单独成行。
 *
 * <p>prod 档：账号走真实网页登录与真实授权链，派驻经真实入口登记，出库经真实库存接口；综合体甲有酒吧甲、综合体乙有酒吧乙，张三、李四派驻甲，王五派驻乙；
 * 出库时刻改写为固定时刻。除并发一条外都随测试事务回滚。</p>
 */
@AutoConfigureMockMvc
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
class DispatchStockCostProdHttpTests {

    private static final String ROOT = "/api/v1/inventory/dispatch-issues";
    private static final String EXPENSES = "/api/v1/finance/merchant-expenses";
    private static final String MOVE = "inventory.stock.move";
    private static final String VIEW = "finance.merchant_expense.view";
    private static final String COST = "inventory.cost.view";
    private static final String JUNE = "2026-06-12T20:00:00+08:00";

    @DynamicPropertySource
    static void masterPublicKey(DynamicPropertyRegistry registry) {
        WebLoginFixture.masterPublicKey(registry);
    }

    @Autowired private MockMvc mockMvc;
    @Autowired private ObjectMapper json;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private PiiCipher piiCipher;
    @Autowired private InventoryRepository stock;

    private final String s = String.valueOf(System.nanoTime());
    private final String projectA = "prj_dsc_a_" + s;
    private final String projectB = "prj_dsc_b_" + s;
    private final String company = "ent_dsc_" + s;
    private final String barA = "mer_dsc_a_" + s;
    private final String barB = "mer_dsc_b_" + s;
    private final String zhangUser = "usr_dsc_zhang_" + s;
    private final String liUser = "usr_dsc_li_" + s;
    private final String wangUser = "usr_dsc_wang_" + s;
    private WebLoginFixture web;
    private RequestPostProcessor keeperA;
    private RequestPostProcessor keeperB;
    private RequestPostProcessor finance;
    private String zhang;
    private String li;
    private String wang;
    private int seq;

    @BeforeEach
    void seed() throws Exception {
        for (Map.Entry<String, String> project : Map.of(projectA, "甲", projectB, "乙").entrySet()) {
            jdbc.update("INSERT INTO projects (id, venue_type, name, status, created_at, updated_at) VALUES (?, 'complex', ?, 'active',"
                    + " TIMESTAMPTZ '2026-01-01 00:00:00+08', now())", project.getKey(), "领用登记综合体" + project.getValue() + s);
        }
        jdbc.update("INSERT INTO business_entities (id, entity_name, entity_role, status, created_at, updated_at)"
                + " VALUES (?, ?, 'management_company', 'active', now(), now())", company, "派驻人员所属公司" + s);
        bar(barA, "领用甲酒吧", projectA);
        bar(barB, "领用乙酒吧", projectB);
        employee(zhangUser, "张三");
        employee(liUser, "李四");
        employee(wangUser, "王五");
        web = new WebLoginFixture(mockMvc, jdbc);
        RequestPostProcessor hr = web.staff("usr_dsc_hr_" + s, "platform_admin", projectA, null, "staff.profile.review");
        zhang = dispatch(hr, zhangUser, barA);
        li = dispatch(hr, liUser, barA);
        wang = dispatch(hr, wangUser, barB);
        keeperA = web.staff("usr_dsc_keepa_" + s, "staff", projectA, barA, MOVE);
        keeperB = web.staff("usr_dsc_keepb_" + s, "staff", projectB, barB, MOVE);
        finance = web.staff("usr_dsc_fin_" + s, "platform_admin", projectA, null, VIEW, COST);
    }

    /**
     * 店里按每件 50 元进 10 件工装、出库 3 件：张三 2 件专用服装 100 元、李四 1 件专用物料 50 元，两人合计等于出库成本 150 元；费用台账一行不增、当月出库成本
     * 不变；清单写出已登记与剩余，清单与登记响应不带任何金额。改前没有登记接口：状态断言红。
     */
    @Test
    void issuedStockIsChargedToDispatchedStaffAtOutboundCost() throws Exception {
        Shelf shelf = shelf(barA, projectA, "工装");
        inbound(shelf, 10, 5_000L);
        String movement = issue(keeperA, shelf, 3, JUNE);

        JsonNode before = onlyIssue(keeperA, "?period=2026-06");
        assertThat(before.path("movement_id").asText()).isEqualTo(movement);
        assertThat(quantities(before)).isEqualTo("3|0|3");
        assertThat(before.path("item_name").asText()).isEqualTo("工装" + s);
        assertThat(before.path("unit").asText()).isEqualTo("件");
        assertThat(before.path("merchant_name").asText()).isEqualTo("领用甲酒吧" + s);
        assertThat(before.path("location_id").asText()).isEqualTo(shelf.location());
        assertThat(before.path("location_name").isNull()).isTrue();

        ResultActions first = assign(keeperA, movement, zhang, "uniform", 2).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.movement_id").value(movement))
                .andExpect(jsonPath("$.data.dispatch_record_id").value(zhang))
                .andExpect(jsonPath("$.data.staff_label").value("张三（" + zhangUser + "）"))
                .andExpect(jsonPath("$.data.cost_kind").value("uniform"))
                .andExpect(jsonPath("$.data.quantity").value(2));
        assertThat(data(first).toString()).doesNotContain("cent");
        assign(keeperA, movement, li, "supplies", 1).andExpect(status().isOk());

        JsonNode after = onlyIssue(keeperA, "");
        assertThat(quantities(after)).isEqualTo("3|3|0");
        assertThat(rows(after.path("assignments"))).extracting(row -> row.path("staff_label").asText() + row.path("cost_kind").asText()
                + row.path("quantity").asText()).containsExactly("张三（" + zhangUser + "）uniform2", "李四（" + liUser + "）supplies1");
        assertThat(after.toString()).doesNotContain("cent");

        List<JsonNode> costs = costs(finance, "?period=2026-06&merchant_id=" + barA);
        assertThat(costs).extracting(DispatchStockCostProdHttpTests::line).containsExactlyInAnyOrder(
                zhang + "|stock_issue|10000|0|0|0|10000|0", li + "|stock_issue|0|0|5000|0|5000|0");
        assertThat(costs).allSatisfy(row -> {
            assertThat(row.path("merchant_name").asText()).isEqualTo("领用甲酒吧" + s);
            assertThat(row.path("company_name").asText()).isEqualTo("派驻人员所属公司" + s);
        });
        assertThat(costs(finance, "?period=2026-05&merchant_id=" + barA)).isEmpty();
        assertThat(expenseRows()).isZero();
        assertThat(outboundCost()).isEqualTo(15_000L);
        assertThat(audits("listed")).isEqualTo(2);
        assertThat(audits("assigned")).isEqualTo(2);
    }

    /**
     * 清单只列本店普通出库、按时间倒序分页且总数是真的：201 条更晚的酒吧出品把它挤出库存流水首页，这里照样找得到、能登记能作废；入库、调拨、工单领料、
     * 平台代出库（没有商户）都不在内；月份按出库时刻的北京自然月筛。改前没有清单接口：状态断言红。
     */
    @Test
    void listFindsPlainIssuesBehindHundredsOfBarPours() throws Exception {
        Shelf shelf = shelf(barA, projectA, "工装");
        inbound(shelf, 20, 5_000L);
        String movement = issue(keeperA, shelf, 3, JUNE);
        transfer(shelf);
        background(shelf, "work_order", 1, barA);
        background(shelf, "manual", 1, null);
        background(shelf, "bar_order", 201, barA);

        assertThat(onlyIssue(keeperA, "").path("movement_id").asText()).isEqualTo(movement);
        String assignment = id(assign(keeperA, movement, zhang, "uniform", 3).andExpect(status().isOk()));
        voidAssignment(keeperA, assignment, "登记错了人").andExpect(status().isOk());

        String july = issue(keeperA, shelf, 1, "2026-07-01T00:00:00+08:00");
        assertThat(movements(keeperA, "")).containsExactly(july, movement);
        assertThat(movements(keeperA, "?period=2026-06")).containsExactly(movement);
        assertThat(movements(keeperA, "?period=2026-07")).containsExactly(july);
        JsonNode second = data(mockMvc.perform(get(ROOT + "?page=2&page_size=1").with(keeperA)).andExpect(status().isOk()));
        assertThat(second.path("total").asInt()).isEqualTo(2);
        assertThat(second.path("page").asInt()).isEqualTo(2);
        assertThat(second.path("page_size").asInt()).isEqualTo(1);
        assertThat(second.path("items").get(0).path("movement_id").asText()).isEqualTo(movement);
        mockMvc.perform(get(ROOT + "?period=202606").with(keeperA)).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.detail_code").value("VALIDATION_FAILED"));
    }

    /** 除不尽：出库 3 件成本共 100 元，三人各 1 件，登满的那一笔取剩余金额，三笔合计恰为 100 元。改前没有登记接口：状态断言红。 */
    @Test
    void splitAmountsAddUpToTheOutboundCost() throws Exception {
        Shelf shelf = shelf(barA, projectA, "胸牌");
        inbound(shelf, 1, 3_334L);
        inbound(shelf, 2, 3_333L);
        String movement = issue(keeperA, shelf, 3, JUNE);
        for (String person : List.of(zhang, li, zhang)) {
            assign(keeperA, movement, person, "other", 1).andExpect(status().isOk());
        }
        assertThat(jdbc.queryForList("SELECT amount_cent FROM staff_dispatch_stock_costs WHERE movement_id = ? ORDER BY created_at", Long.class,
                movement)).containsExactly(3_333L, 3_333L, 3_334L);
        assertThat(costs(finance, "?merchant_id=" + barA)).extracting(DispatchStockCostProdHttpTests::line).containsExactlyInAnyOrder(
                zhang + "|stock_issue|0|0|0|6667|6667|0", li + "|stock_issue|0|0|0|3333|3333|0");
    }

    /**
     * 反例：超过剩余 409 并写明剩几件；别店派驻人员、种类不在三种之内、数量小于 1 都 400；派驻登记或出库记录不存在 404；入库、调拨、工单领料、没有商户的
     * 出库 409；别店账号与外部人员账号 403。一行都不落。改前没有登记接口：状态断言红。
     */
    @Test
    void mismatchedAssignmentsAreRejected() throws Exception {
        Shelf shelf = shelf(barA, projectA, "工装");
        String inbound = inbound(shelf, 20, 5_000L);
        String movement = issue(keeperA, shelf, 3, JUNE);

        assign(keeperA, movement, zhang, "uniform", 4).andExpect(status().isConflict())
                .andExpect(jsonPath("$.detail_code").value("DISPATCH_STOCK_QUANTITY_EXCEEDED"))
                .andExpect(jsonPath("$.message").value("这笔出库还没登记的数量只剩 3"));
        invalid(assign(keeperA, movement, wang, "uniform", 1)).andExpect(jsonPath("$.message").value("该派驻人员不在这家店"));
        invalid(assign(keeperA, movement, zhang, "training", 1));
        invalid(assign(keeperA, movement, zhang, "uniform", 0));
        assign(keeperA, movement, "dsp_none_" + s, "uniform", 1).andExpect(status().isNotFound())
                .andExpect(jsonPath("$.detail_code").value("STAFF_DISPATCH_NOT_FOUND"));
        assign(keeperA, "mov_none_" + s, zhang, "uniform", 1).andExpect(status().isNotFound())
                .andExpect(jsonPath("$.detail_code").value("STOCK_MOVEMENT_NOT_FOUND"));
        for (String other : List.of(inbound, transfer(shelf), background(shelf, "work_order", 1, barA))) {
            assign(keeperA, other, zhang, "uniform", 1).andExpect(status().isConflict())
                    .andExpect(jsonPath("$.detail_code").value("STOCK_MOVEMENT_NOT_ASSIGNABLE"));
        }
        assign(web.master(), background(shelf, "manual", 1, null), zhang, "uniform", 1).andExpect(status().isConflict())
                .andExpect(jsonPath("$.detail_code").value("STOCK_MOVEMENT_NOT_ASSIGNABLE"));
        assign(keeperB, movement, zhang, "uniform", 1).andExpect(status().isForbidden())
                .andExpect(jsonPath("$.detail_code").value("CROSS_MERCHANT_FORBIDDEN"));
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM staff_dispatch_stock_costs WHERE merchant_id = ?", Integer.class, barA)).isZero();
    }

    /**
     * 登记错了人：作废后逐人统计不再计、数量放回，可重新登记给正确的人；理由必填，重复作废 409，不存在 404，别店账号 403。改前没有作废接口：状态断言红。
     */
    @Test
    void voidedAssignmentReleasesTheQuantity() throws Exception {
        Shelf shelf = shelf(barA, projectA, "工装");
        inbound(shelf, 10, 5_000L);
        String movement = issue(keeperA, shelf, 1, JUNE);
        String wrong = id(assign(keeperA, movement, li, "uniform", 1).andExpect(status().isOk()));

        invalid(voidAssignment(keeperA, wrong, " "));
        invalid(voidAssignment(keeperA, wrong, "长".repeat(501)));
        voidAssignment(keeperB, wrong, "登记错了人").andExpect(status().isForbidden())
                .andExpect(jsonPath("$.detail_code").value("CROSS_MERCHANT_FORBIDDEN"));
        voidAssignment(keeperA, "sdc_none_" + s, "登记错了人").andExpect(status().isNotFound());
        voidAssignment(keeperA, wrong, "登记错了人").andExpect(status().isOk()).andExpect(jsonPath("$.data.id").value(wrong));
        voidAssignment(keeperA, wrong, "登记错了人").andExpect(status().isConflict())
                .andExpect(jsonPath("$.detail_code").value("DISPATCH_STOCK_COST_ALREADY_VOIDED"));
        assertThat(jdbc.queryForObject("SELECT voided_by || '|' || void_reason FROM staff_dispatch_stock_costs WHERE id = ? AND voided_at IS NOT NULL",
                String.class, wrong)).isEqualTo("usr_dsc_keepa_" + s + "|登记错了人");
        assertThat(costs(finance, "?merchant_id=" + barA)).isEmpty();
        assertThat(quantities(onlyIssue(keeperA, ""))).isEqualTo("1|0|1");

        assign(keeperA, movement, zhang, "uniform", 1).andExpect(status().isOk());
        assertThat(costs(finance, "?merchant_id=" + barA)).extracting(DispatchStockCostProdHttpTests::line)
                .containsExactly(zhang + "|stock_issue|5000|0|0|0|5000|0");
        assertThat(audits("voided")).isEqualTo(1);
    }

    /**
     * 范围（PGM:659、PGM:682）：没有出库权限 403；外部人员账号四个接口都 403；酒吧账号只见本店、选别店人员 403；不挂商户的综合体甲员工只见甲；最高权限都能办。
     * 选人列出本店全部派驻登记。改前没有这四个接口：状态断言红。
     */
    @Test
    void reachFollowsTheStockMovePermission() throws Exception {
        Shelf shelfA = shelf(barA, projectA, "工装");
        inbound(shelfA, 10, 5_000L);
        String issuedA = issue(keeperA, shelfA, 2, JUNE);
        Shelf shelfB = shelf(barB, projectB, "工装");
        inbound(shelfB, 10, 5_000L);
        String issuedB = issue(keeperB, shelfB, 2, JUNE);
        String assignment = id(assign(web.master(), issuedA, zhang, "uniform", 1).andExpect(status().isOk()));

        RequestPostProcessor local = web.staff("usr_dsc_local_" + s, "staff", projectA, null, MOVE);
        assertThat(movements(keeperA, "")).containsExactly(issuedA);
        assertThat(movements(keeperB, "")).containsExactly(issuedB);
        assertThat(movements(local, "")).containsExactly(issuedA);
        assertThat(movements(web.master(), "")).contains(issuedA, issuedB);
        assign(local, issuedB, wang, "uniform", 1).andExpect(status().isForbidden())
                .andExpect(jsonPath("$.detail_code").value("CROSS_PROJECT_FORBIDDEN"));

        List<JsonNode> options = rows(data(mockMvc.perform(get(options(barA)).with(keeperA)).andExpect(status().isOk())));
        assertThat(options).extracting(row -> row.path("dispatch_record_id").asText()).containsExactlyInAnyOrder(zhang, li);
        mockMvc.perform(get(options(barB)).with(keeperA)).andExpect(status().isForbidden())
                .andExpect(jsonPath("$.detail_code").value("CROSS_MERCHANT_FORBIDDEN"));

        RequestPostProcessor vendor = web.staff("usr_dsc_vendor_" + s, "outsourced_vendor", projectA, null, MOVE);
        for (ResultActions denied : List.of(mockMvc.perform(get(ROOT).with(vendor)), mockMvc.perform(get(options(barA)).with(vendor)),
                assign(vendor, issuedA, zhang, "uniform", 1), voidAssignment(vendor, assignment, "登记错了人"))) {
            denied.andExpect(status().isForbidden()).andExpect(jsonPath("$.detail_code").value("MERCHANT_SCOPE_REQUIRED"));
        }
        RequestPostProcessor viewer = web.staff("usr_dsc_view_" + s, "staff", projectA, barA, "inventory.stock.view");
        mockMvc.perform(get(ROOT).with(viewer)).andExpect(status().isForbidden());
        assign(viewer, issuedA, zhang, "uniform", 1).andExpect(status().isForbidden());
    }

    /**
     * 成本价分别授权（PGM:660；写法同 463-R5）：没有成本查看权限的，库存领用行金额全空；费用查看到甲乙两个综合体、成本查看只到甲的，只有甲的行有金额；
     * 费用台账行任何人看到的合计都一样。改前没有库存领用行：断言红。
     */
    @Test
    void stockAmountsFollowTheCostPermissionAndItsReach() throws Exception {
        Shelf shelfA = shelf(barA, projectA, "工装");
        inbound(shelfA, 10, 5_000L);
        assign(keeperA, issue(keeperA, shelfA, 1, JUNE), zhang, "uniform", 1).andExpect(status().isOk());
        Shelf shelfB = shelf(barB, projectB, "工装");
        inbound(shelfB, 10, 7_000L);
        assign(keeperB, issue(keeperB, shelfB, 1, JUNE), wang, "uniform", 1).andExpect(status().isOk());
        RequestPostProcessor clerk = web.staff("usr_dsc_clerk_" + s, "platform_admin", projectA, null, "finance.merchant_expense.manage");
        send(clerk, EXPENSES, Map.of("merchant_id", barA, "period", "2026-06", "expense_type", "other", "amount_cent", 60_000L, "note", "六月工装",
                "dispatch_record_id", zhang, "dispatch_cost_kind", "uniform")).andExpect(status().isOk());
        String ledger = zhang + "|merchant_expense|60000|0|0|0|60000|0";

        RequestPostProcessor blind = web.staff("usr_dsc_blind_" + s, "staff", projectA, null, VIEW);
        assertThat(costs(blind, "")).extracting(DispatchStockCostProdHttpTests::line)
                .containsExactly(ledger, zhang + "|stock_issue|null|null|null|null|null|0");

        String partialId = "usr_dsc_part_" + s;
        RequestPostProcessor partial = web.staff(partialId, "staff", projectA, null, VIEW);
        for (String project : List.of(projectA, projectB)) {
            jdbc.update("INSERT INTO role_viewable_projects (role_id, viewable_id) VALUES (?, ?)", "role_" + partialId, project);
        }
        String costRole = "role_cost_" + s;
        jdbc.update("INSERT INTO roles (id, role_name, description, data_scope, status, created_at)"
                + " VALUES (?, ?, '领用成本回归', 'project', 'active', now())", costRole, "领用成本回归角色" + s);
        jdbc.update("INSERT INTO role_permissions (role_id, permission_code) VALUES (?, ?)", costRole, COST);
        jdbc.update("INSERT INTO user_roles (user_id, role_id) VALUES (?, ?)", partialId, costRole);
        assertThat(costs(partial, "")).extracting(DispatchStockCostProdHttpTests::line).containsExactlyInAnyOrder(ledger,
                zhang + "|stock_issue|5000|0|0|0|5000|0", wang + "|stock_issue|null|null|null|null|null|0");
    }

    /**
     * 没录进价的出库照样能登记，金额为空：逐人统计写明几笔未录进价，合计只加有价的，全都没价的合计留空、不当 0。改前没有登记接口：状态断言红。
     */
    @Test
    void unpricedIssuesAreCountedInsteadOfShownAsZero() throws Exception {
        Shelf unpriced = shelf(barA, projectA, "旧工装");
        inbound(unpriced, 10, null);
        String movement = issue(keeperA, unpriced, 2, JUNE);
        assign(keeperA, movement, zhang, "uniform", 1).andExpect(status().isOk());
        assign(keeperA, movement, li, "uniform", 1).andExpect(status().isOk());
        Shelf priced = shelf(barA, projectA, "手环");
        inbound(priced, 10, 300L);
        assign(keeperA, issue(keeperA, priced, 1, JUNE), li, "supplies", 1).andExpect(status().isOk());

        assertThat(costs(finance, "?period=2026-06&merchant_id=" + barA)).extracting(DispatchStockCostProdHttpTests::line)
                .containsExactlyInAnyOrder(zhang + "|stock_issue|null|0|0|0|null|1", li + "|stock_issue|null|0|300|0|300|1");
        RequestPostProcessor blind = web.staff("usr_dsc_blind_" + s, "staff", projectA, null, VIEW);
        assertThat(costs(blind, "")).extracting(row -> row.path("unpriced_count").asInt()).containsExactly(1, 1);
    }

    /**
     * 登记的月份按该店营业日取，与主体利润同口径：7 月 1 日凌晨 2 点的出库属 6 月 30 日营业日、计 6 月；划了时段的外部人员账号只见整月落在时段内的
     * （PGM:682），员工挂外审岗位划了时段的，清单只见时段内的出库。改前没有登记接口：状态断言红。
     */
    @Test
    void monthFollowsTheStoreBusinessDayAndAuditWindow() throws Exception {
        Shelf shelf = shelf(barA, projectA, "工装");
        inbound(shelf, 10, 5_000L);
        assign(keeperA, issue(keeperA, shelf, 1, "2026-07-01T02:00:00+08:00"), zhang, "uniform", 1).andExpect(status().isOk());
        assign(keeperA, issue(keeperA, shelf, 1, "2026-05-10T20:00:00+08:00"), li, "uniform", 1).andExpect(status().isOk());
        assertThat(costs(finance, "?period=2026-06&merchant_id=" + barA)).extracting(DispatchStockCostProdHttpTests::line)
                .containsExactly(zhang + "|stock_issue|5000|0|0|0|5000|0");
        assertThat(costs(finance, "?period=2026-07&merchant_id=" + barA)).isEmpty();

        String auditorId = "usr_dsc_audit_" + s;
        RequestPostProcessor auditor = web.staff(auditorId, "outsourced_vendor", projectA, null, VIEW, COST);
        jdbc.update("INSERT INTO audit_data_windows (user_id, data_from, data_to) VALUES (?, DATE '2026-06-01', DATE '2026-06-30')", auditorId);
        assertThat(costs(auditor, "")).extracting(DispatchStockCostProdHttpTests::line)
                .containsExactly(zhang + "|stock_issue|5000|0|0|0|5000|0");

        String june = issue(keeperA, shelf, 1, JUNE);
        String innerId = "usr_dsc_inner_" + s;
        RequestPostProcessor inner = web.staff(innerId, "staff", projectA, null, MOVE);
        assertThat(movements(inner, "")).hasSize(3);
        jdbc.update("INSERT INTO user_roles (user_id, role_id) VALUES (?, 'role_auditor_external')", innerId);
        jdbc.update("INSERT INTO audit_data_windows (user_id, data_from, data_to) VALUES (?, DATE '2026-06-01', DATE '2026-06-30')", innerId);
        assertThat(movements(inner, "")).containsExactly(june);
    }

    /**
     * 分红单已通过的月份仍可登记库存给了谁（BSM:1788 锁的是费用，登记不改费用台账、出库成本与分红）。改前没有登记接口：状态断言红。
     */
    @Test
    void closedMonthStillAcceptsAssignments() throws Exception {
        Shelf shelf = shelf(barA, projectA, "工装");
        inbound(shelf, 10, 5_000L);
        String movement = issue(keeperA, shelf, 3, JUNE);
        String plan = "divp_dsc_" + s;
        jdbc.update("INSERT INTO dividend_plans (id, merchant_id, principal_user_id, period_type, revenue_domains, payout_pay_slot, status,"
                + " effective_from) VALUES (?, ?, 'usr_dsc_principal', 'monthly', 'bar', 1, 'active', DATE '2026-01-01')", plan, barA);
        jdbc.update("INSERT INTO dividend_statements (id, merchant_id, plan_id, kind, period_label, period_start, period_end,"
                + " principal_user_id, platform_share_bps, tax_rate_bps, revenue_domains, include_inventory_cost, expense_types,"
                + " revenue_cent, cost_cent, expense_cent, net_profit_cent, distributable_cent, platform_share_cent, principal_gross_cent,"
                + " tax_cent, principal_net_cent, status) VALUES (?, ?, ?, 'official', '2026-06', DATE '2026-06-01', DATE '2026-06-30',"
                + " 'usr_dsc_principal', 8000, 2000, 'bar', TRUE, 'other', 0, 0, 0, 0, 0, 0, 0, 0, 0, 'approved')",
                "divs_dsc_" + s, barA, plan);
        String statement = statement();
        assign(keeperA, movement, zhang, "uniform", 3).andExpect(status().isOk());
        assertThat(statement()).isEqualTo(statement);
        assertThat(expenseRows()).isZero();
        assertThat(outboundCost()).isEqualTo(15_000L);
    }

    /**
     * 两人同时登记最后 1 件：只成功一个，另一个 409（锁住出库流水行后再算剩余）。改前没有登记接口：状态断言红。
     * 本例真提交：结束时删掉员工档案——姓名用本类的密钥加密，留在库里会让别的测试类解密报错。
     */
    @Test
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    void concurrentAssignmentsCannotExceedTheIssuedQuantity() throws Exception {
        Shelf shelf = shelf(barA, projectA, "工装");
        inbound(shelf, 10, 5_000L);
        String movement = issue(keeperA, shelf, 1, JUNE);
        CountDownLatch start = new CountDownLatch(1);
        try (var threads = Executors.newFixedThreadPool(2)) {
            List<Future<Integer>> results = new ArrayList<>();
            for (String person : List.of(zhang, li)) {
                Map<String, Object> body = Map.of("movement_id", movement, "dispatch_record_id", person, "cost_kind", "uniform", "quantity", 1,
                        "idempotency_key", "dsc-race-" + person);
                results.add(threads.submit(() -> {
                    start.await();
                    return mockMvc.perform(post(ROOT).with(keeperA).contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsString(body)))
                            .andReturn().getResponse().getStatus();
                }));
            }
            start.countDown();
            assertThat(List.of(results.get(0).get(30, TimeUnit.SECONDS), results.get(1).get(30, TimeUnit.SECONDS)))
                    .containsExactlyInAnyOrder(200, 409);
        } finally {
            jdbc.update("DELETE FROM staff_profiles WHERE user_id IN (?, ?, ?)", zhangUser, liUser, wangUser);
        }
        assertThat(jdbc.queryForObject("SELECT SUM(quantity) FROM staff_dispatch_stock_costs WHERE movement_id = ?", Integer.class, movement)).isEqualTo(1);
    }

    // ---- 夹具 ----

    /** 一家店的一种物料与它所在的库位。 */
    private record Shelf(String item, String merchant, String project, String warehouse, String location) {
    }

    private void bar(String id, String name, String project) {
        jdbc.update("INSERT INTO merchants (id, merchant_name, merchant_type, project_id, status, created_at, updated_at)"
                + " VALUES (?, ?, 'bar', ?, 'active', TIMESTAMPTZ '2026-01-01 00:00:00+08', now())", id, name + s, project);
    }

    private void employee(String user, String name) {
        jdbc.update("INSERT INTO access_users (id, username, account_type, organization_id, merchant_id, status, created_at)"
                + " VALUES (?, ?, 'staff', ?, NULL, 'active', now())", user, user, projectA);
        jdbc.update("INSERT INTO staff_profiles (id, project_id, user_id, name, company_id, registration_status, status, employment_status,"
                + " created_at, updated_at) VALUES (?, ?, ?, ?, ?, 'approved', 'active', 'employed', now(), now())",
                "prof_" + user, projectA, user, piiCipher.encrypt(name), company);
    }

    private String dispatch(RequestPostProcessor hr, String user, String merchant) throws Exception {
        return id(send(hr, "/api/v1/staff/dispatches", Map.of("user_id", user, "merchant_id", merchant, "start_date", "2026-06-01",
                "note", "派驻到店")).andExpect(status().isOk()));
    }

    private Shelf shelf(String merchant, String project, String name) {
        String tag = (++seq) + "_" + s;
        Shelf shelf = new Shelf("item_dsc_" + tag, merchant, project, "wh_dsc_" + tag, "loc_dsc_" + tag);
        jdbc.update("INSERT INTO inventory_items (id, item_name, item_type, unit, min_quantity, status, merchant_id, created_at, updated_at)"
                + " VALUES (?, ?, 'consumable', '件', 0, 'active', ?, now(), now())", shelf.item(), name + s, merchant);
        for (String suffix : List.of("", "_2")) {
            jdbc.update("INSERT INTO warehouses (id, project_id, warehouse_type, name, status, merchant_id) VALUES (?, ?, 'bar', ?, 'active', ?)",
                    shelf.warehouse() + suffix, project, "领用库房" + seq + suffix.length() + s, merchant);
            jdbc.update("INSERT INTO warehouse_locations (id, warehouse_id) VALUES (?, ?)", shelf.location() + suffix, shelf.warehouse() + suffix);
        }
        return shelf;
    }

    /** 采购入库一笔（unitCent 为空＝没录进价），成本由仓储层按移动加权均价滚动。 */
    private String inbound(Shelf shelf, int quantity, Long unitCent) {
        String id = "mov_dsc_in_" + (++seq) + "_" + s;
        stock.atomicIncreaseStockBalance(shelf.item(), shelf.location(), quantity, "bal_" + id, shelf.merchant(), shelf.warehouse(), shelf.project());
        stock.saveStockMovement(new StockMovementRecord(id, "inbound", shelf.item(), null, shelf.location(), quantity, unitCent, null,
                "purchase_request", "pr_" + id, null, null, List.of(), "completed", Instant.parse("2026-05-01T04:00:00Z"), shelf.merchant()), shelf.project());
        return id;
    }

    /** 经真实库存接口出库，再把出库时刻改写成固定时刻。 */
    private String issue(RequestPostProcessor keeper, Shelf shelf, int quantity, String at) throws Exception {
        String id = id(send(keeper, "/api/v1/inventory/stock-movements", Map.of("from_location_id", shelf.location(), "operator_note", "领出",
                "items", List.of(Map.of("item_id", shelf.item(), "quantity", quantity, "unit", "件")))).andExpect(status().isOk()));
        jdbc.update("UPDATE inventory_stock_movements SET created_at = CAST(? AS TIMESTAMPTZ) WHERE id = ?", at, id);
        return id;
    }

    private String transfer(Shelf shelf) throws Exception {
        return id(send(keeperA, "/api/v1/inventory/stock-movements/transfer", Map.of("warehouse_id", shelf.warehouse() + "_2",
                "from_location_id", shelf.location(), "to_location_id", shelf.location() + "_2",
                "items", List.of(Map.of("item_id", shelf.item(), "quantity", 1, "unit", "件")))).andExpect(status().isOk()));
    }

    /** 直插若干笔别的来源的出库流水作背景，时刻都晚于 {@link #JUNE}。 */
    private String background(Shelf shelf, String businessType, int count, String merchant) {
        String prefix = "mov_dsc_bg_" + (++seq) + "_" + s + "_";
        jdbc.update("INSERT INTO inventory_stock_movements (id, movement_type, item_id, source_location_id, quantity, business_type, business_id, status,"
                + " created_at, merchant_id) SELECT ? || g, 'outbound', ?, ?, 1, ?, ? || g, 'completed',"
                + " TIMESTAMPTZ '2026-06-20 20:00:00+08' + g * INTERVAL '1 minute', ? FROM generate_series(1, ?) g",
                prefix, shelf.item(), shelf.location(), businessType, prefix, merchant, count);
        return prefix + 1;
    }

    // ---- 请求与断言 ----

    private ResultActions assign(RequestPostProcessor actor, String movement, String dispatchId, String kind, int quantity) throws Exception {
        return send(actor, ROOT, Map.of("movement_id", movement, "dispatch_record_id", dispatchId, "cost_kind", kind, "quantity", quantity));
    }

    private ResultActions voidAssignment(RequestPostProcessor actor, String assignment, String reason) throws Exception {
        return send(actor, ROOT + "/" + assignment + "/void", Map.of("reason", reason));
    }

    private ResultActions send(RequestPostProcessor actor, String url, Map<String, ?> body) throws Exception {
        Map<String, Object> request = new HashMap<>(body);
        request.put("idempotency_key", "dsc-" + (++seq) + "-" + s);
        return mockMvc.perform(post(url).with(actor).contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsString(request)));
    }

    private static ResultActions invalid(ResultActions result) throws Exception {
        return result.andExpect(status().isBadRequest()).andExpect(jsonPath("$.detail_code").value("VALIDATION_FAILED"));
    }

    private static String options(String merchant) {
        return ROOT + "/staff-options?merchant_id=" + merchant;
    }

    private JsonNode onlyIssue(RequestPostProcessor actor, String query) throws Exception {
        JsonNode page = data(mockMvc.perform(get(ROOT + query).with(actor)).andExpect(status().isOk()));
        assertThat(page.path("total").asInt()).isEqualTo(1);
        assertThat(page.path("items")).hasSize(1);
        return page.path("items").get(0);
    }

    private List<String> movements(RequestPostProcessor actor, String query) throws Exception {
        return rows(data(mockMvc.perform(get(ROOT + query).with(actor)).andExpect(status().isOk())).path("items")).stream()
                .map(row -> row.path("movement_id").asText()).toList();
    }

    private List<JsonNode> costs(RequestPostProcessor actor, String query) throws Exception {
        return rows(data(mockMvc.perform(get(EXPENSES + "/dispatch-costs" + query).with(actor)).andExpect(status().isOk())));
    }

    /** 出库数量|已登记|剩余。 */
    private static String quantities(JsonNode row) {
        return row.path("quantity").asText() + "|" + row.path("assigned_quantity").asText() + "|" + row.path("remaining_quantity").asText();
    }

    /** 派驻登记|来源|专用服装|专属培训|专用物料|其他|合计|未录进价笔数。 */
    private static String line(JsonNode row) {
        return String.join("|", row.path("dispatch_record_id").asText(), row.path("cost_source").asText(), row.path("uniform_cent").asText(),
                row.path("training_cent").asText(), row.path("supplies_cent").asText(), row.path("other_cent").asText(),
                row.path("total_cent").asText(), row.path("unpriced_count").asText());
    }

    private int expenseRows() {
        return jdbc.queryForObject("SELECT COUNT(*) FROM merchant_expense_entries WHERE merchant_id = ?", Integer.class, barA);
    }

    private long outboundCost() throws Exception {
        return data(mockMvc.perform(get("/api/v1/inventory/cost-summary?period_start=2026-06-01&period_end=2026-06-30&merchant_id=" + barA).with(finance))
                .andExpect(status().isOk())).path("outbound_total_cost_cent").asLong();
    }

    private String statement() {
        return jdbc.queryForObject("SELECT to_jsonb(d)::text FROM dividend_statements d WHERE id = ?", String.class, "divs_dsc_" + s);
    }

    private int audits(String event) {
        return jdbc.queryForObject("SELECT COUNT(*) FROM audit_events WHERE actor_id = ? AND event_name = ?", Integer.class,
                "usr_dsc_keepa_" + s, "inventory.dispatch_issue." + event);
    }

    private JsonNode data(ResultActions result) throws Exception {
        return json.readTree(result.andReturn().getResponse().getContentAsByteArray()).path("data");
    }

    private String id(ResultActions result) throws Exception {
        return data(result).path("id").asText();
    }

    private static List<JsonNode> rows(JsonNode array) {
        List<JsonNode> rows = new ArrayList<>();
        array.forEach(rows::add);
        return rows;
    }
}
