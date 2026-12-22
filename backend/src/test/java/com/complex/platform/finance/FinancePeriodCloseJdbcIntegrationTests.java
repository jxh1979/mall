package com.complex.platform.finance;

// 文件版本：V0.05

import static com.complex.platform.support.DailyCloseFixture.closeWithMarks;
import static com.complex.platform.support.DailyCloseFixture.markRangeFinal;
import static org.hamcrest.Matchers.contains;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.complex.platform.common.LocalZone;
import com.complex.platform.support.StaffRequestFixture;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.LocalDate;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import java.util.stream.Stream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.RequestPostProcessor;
import org.springframework.transaction.annotation.Transactional;

/**
 * 第十八批 Z 段第 188 条 188-R1 封账真库回归（真实入口、真实授权链、蛇形键）。依据：BSM:1803「封账由财务部门执行，条件是账目已算清楚、经确认无误、四流一致。」；
 * PGM:664「跨主体与平台层面的财务工作——三方对账、分账复核、封账……由财务中心负责。」；ENUM:190「非最终快照的数据一律不得进入……对账关账」；
 * 第十八批裁决 41「财务中心按综合体＋月份在平台办理；只放行该月每天五类数据都已最终、日结都已锁定的月份……封账不能撤销，不另加拦截」；
 * 第十八批 ET 段第 753 条 753-R3（BSM:1804「封账时对本期实际发生的每一类业务逐项核对，缺少生效配置、缺任一项核对结果或差异未清的，一律不得封账。」）。
 *
 * <p>夹具随测试事务回滚（建档时间回填到 2026-01-01，会进检查单位集合）：综合体 P 与其下酒吧 A，月份 2026-02。P 的 project 日结、A 的 bar 日结
 * 按营业日直插并标五类（{@code DailyCloseFixture.markRangeFinal}），确认与锁定走真实日结接口。</p>
 */
@SpringBootTest(properties = {
        "spring.datasource.url=${SETTLE_TEST_DB_URL:jdbc:postgresql://127.0.0.1:5432/complex_test}",
        "spring.datasource.username=complex",
        "spring.datasource.password=${COMPLEX_DATABASE_PASSWORD:complex_dev_pwd}"
})
@AutoConfigureMockMvc
@Transactional
class FinancePeriodCloseJdbcIntegrationTests {

    private static final LocalDate FROM = LocalDate.of(2026, 2, 1);
    private static final LocalDate TO = LocalDate.of(2026, 2, 28);
    private static final LocalDate D15 = LocalDate.of(2026, 2, 15);

    @Autowired private MockMvc mockMvc;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private ObjectMapper json;

    private final String s = UUID.randomUUID().toString().replace("-", "").substring(0, 10);
    private final String project = "prj_fpc_" + s;
    private final String projectName = "封账综合体" + s;
    private final String otherProject = "prj_fpc_q_" + s;
    private final String bar = "mer_fpc_a_" + s;
    private final String barName = "封账酒吧" + s;
    private final String financeUser = "usr_fpc_fin_" + s;
    private RequestPostProcessor finance;
    private StaffRequestFixture staffs;

    @BeforeEach
    void seed() {
        jdbc.update("INSERT INTO projects (id, venue_type, name, status, created_at, updated_at)"
                + " VALUES (?, 'complex', ?, 'active', TIMESTAMPTZ '2026-01-01 00:00:00+08', now())", project, projectName);
        jdbc.update("INSERT INTO projects (id, venue_type, name, status, created_at, updated_at)"
                + " VALUES (?, 'complex', ?, 'active', TIMESTAMPTZ '2026-01-01 00:00:00+08', now())", otherProject, "封账别的综合体" + s);
        jdbc.update("INSERT INTO merchants (id, merchant_name, merchant_type, project_id, status, created_at, updated_at)"
                + " VALUES (?, ?, 'bar', ?, 'active', TIMESTAMPTZ '2026-01-01 00:00:00+08', now())", bar, barName, project);
        staffs = new StaffRequestFixture(jdbc);
        finance = staffs.staff(financeUser, "staff", project, null,
                "finance.period_close.execute", "finance.daily_close.lock", "finance.locked_backfill.request", "evidence.attachment.create");
    }

    /** ①②③④⑤⑦⑧：缺一类 → 未最终；有一天未锁 → 未锁定；都锁好 → 封账；再封 → 已封账；列表可查；封账后锁定后补录照常可申请。 */
    @Test
    void closesMonthOnlyWhenEveryDayFinalAndLocked() throws Exception {
        markRangeFinal(jdbc, "project", project, FROM, TO);
        markRangeFinal(jdbc, "bar", bar, FROM, TO.minusDays(1));
        closeWithMarks(jdbc, "bar", bar, TO, List.of("orders_verifications", "refunds_reversals", "production_handover",
                "anomaly_resolutions"));
        String item = "fpc_item_" + s;
        jdbc.update("""
                INSERT INTO ar_ap_items(id,item_no,direction,counterparty_id,source_type,source_id,amount_cent,paid_amount_cent,
                    unpaid_amount_cent,currency,due_date,accounting_period,status,created_at,updated_at,merchant_id,project_id)
                VALUES(?,?,'receivable',?,'manual',?,100,0,100,'CNY',DATE '2026-02-10','2026-02','pending_collection',now(),now(),?,?)
                """, item, "FPC-" + item, bar, item, bar, project);

        close(finance, "c1").andExpect(status().isConflict())
                .andExpect(jsonPath("$.detail_code").value("PERIOD_CLOSE_DATA_NOT_FINAL"))
                .andExpect(jsonPath("$.message").value("以下营业日数据尚未标记为最终，不能封账：" + TO + " " + barName + "：当日考勤记录"));

        closeWithMarks(jdbc, "bar", bar, TO, List.of("attendance"));
        for (LocalDate day = FROM; !day.isAfter(TO); day = day.plusDays(1)) {
            lock("bar", bar, day);
            if (!day.equals(D15)) {
                lock("project", project, day);
            }
        }
        close(finance, "c2").andExpect(status().isConflict())
                .andExpect(jsonPath("$.detail_code").value("PERIOD_CLOSE_DAY_NOT_LOCKED"))
                .andExpect(jsonPath("$.message").value("以下营业日的日结尚未锁定，不能封账：" + D15 + " " + projectName));

        lock("project", project, D15);
        close(finance, "c4").andExpect(status().isOk())
                .andExpect(jsonPath("$.data.project_id").value(project))
                .andExpect(jsonPath("$.data.period_month").value("2026-02"))
                .andExpect(jsonPath("$.data.closed_by").value(financeUser))
                .andExpect(jsonPath("$.data.closed_at").isNotEmpty());
        close(finance, "c5").andExpect(status().isConflict())
                .andExpect(jsonPath("$.detail_code").value("PERIOD_ALREADY_CLOSED"));

        mockMvc.perform(get("/api/v1/finance/period-closes").param("project_id", project).with(finance))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.items.length()").value(1))
                .andExpect(jsonPath("$.data.items[0].period_month").value("2026-02"))
                .andExpect(jsonPath("$.data.items[0].closed_by").value(financeUser));

        String supervisor = "usr_fpc_mgr_" + s;
        staffs.staff(supervisor, "staff", project, null, "governance.supervisor_review.view", "governance.supervisor_review.approve");
        jdbc.update("INSERT INTO org_hierarchy(user_id,superior_id) VALUES(?,?)", financeUser, supervisor);
        // ⑧ 封账不另加拦截：该月锁定台账的锁定后补录照常可申请（第十八批 AL 段第 253 条：先上传原始凭证、写责任人）。
        String evidence = com.jayway.jsonpath.JsonPath.read(mockMvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders
                        .multipart("/api/v1/evidence/attachments/upload")
                        .file(new org.springframework.mock.web.MockMultipartFile("file", "bank-receipt.pdf", "application/pdf",
                                "%PDF-1.4 receipt".getBytes(java.nio.charset.StandardCharsets.UTF_8)))
                        .param("business_type", "finance_locked_backfill").with(finance))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString(), "$.data.id");
        mockMvc.perform(post("/api/v1/finance/ar-ap-adjustments").with(finance).contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsString(Map.of("idempotency_key", "fpc-adj-" + s, "ar_ap_item_id", item,
                                "adjustment_amount_cent", 10, "reason", "封账后补录", "evidence_attachment_ids", List.of(evidence),
                                "responsible_staff_id", financeUser))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.approval_status").value("pending"));
    }

    /** ⑥ 无权限 403；别的项目的财务 403 CROSS_PROJECT_FORBIDDEN；商户账号 403 CROSS_MERCHANT_FORBIDDEN。 */
    @Test
    void rejectsWithoutPermissionOtherProjectAndMerchantAccount() throws Exception {
        close(staffs.staff("usr_fpc_none_" + s, "staff", project, null, "finance.daily_close.lock"), "n1")
                .andExpect(status().isForbidden());
        close(staffs.staff("usr_fpc_q_" + s, "staff", otherProject, null, "finance.period_close.execute"), "q1")
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.detail_code").value("CROSS_PROJECT_FORBIDDEN"));
        close(staffs.staff("usr_fpc_m_" + s, "staff", project, bar, "finance.period_close.execute"), "m1")
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.detail_code").value("CROSS_MERCHANT_FORBIDDEN"));
    }

    /**
     * 第十八批 AZ 段 356-R1（ENUM:190「非最终快照的数据一律不得进入……对账关账」）：停用（未存档、未登记关停结算）的酒吧照在营口径计入封账的
     * 五类与锁定校验。A 五类全标、只有 02-15 没锁，停用后封账 409 PERIOD_CLOSE_DAY_NOT_LOCKED。修复前停用酒吧不在检查单位里，封账 200（断言红）。
     */
    @Test
    void deactivatedBarStillCountsForLockedDays() throws Exception {
        markRangeFinal(jdbc, "project", project, FROM, TO);
        markRangeFinal(jdbc, "bar", bar, FROM, TO);
        for (LocalDate day = FROM; !day.isAfter(TO); day = day.plusDays(1)) {
            lock("project", project, day);
            if (!day.equals(D15)) {
                lock("bar", bar, day);
            }
        }
        jdbc.update("UPDATE merchants SET status = 'inactive' WHERE id = ?", bar);

        close(finance, "i1").andExpect(status().isConflict())
                .andExpect(jsonPath("$.detail_code").value("PERIOD_CLOSE_DAY_NOT_LOCKED"))
                .andExpect(jsonPath("$.message").value("以下营业日的日结尚未锁定，不能封账：" + D15 + " " + barName));
    }

    /**
     * 356-R1（BSM:569「存档……不再被新业务选用」；BSM:1787「酒吧关闭须完成关停结算」）：存档时刻所在营业日之后、关停结算最后营业日之后的营业日
     * 不再要求标记与锁定，不把整个综合体的封账永久拦住。A 于北京 02-15 12:00 存档、只标与锁到 02-15；B 停用并登记关停结算（最后营业日 02-10）、
     * 只标与锁到 02-10：封账 200。
     */
    @Test
    void archivedAndClosedOutBarsDoNotBlockAfterTheirLastDay() throws Exception {
        String closedBar = "mer_fpc_b_" + s;
        LocalDate d10 = LocalDate.of(2026, 2, 10);
        jdbc.update("INSERT INTO merchants (id, merchant_name, merchant_type, project_id, status, created_at, updated_at)"
                + " VALUES (?, ?, 'bar', ?, 'active', TIMESTAMPTZ '2026-01-01 00:00:00+08', now())", closedBar, "封账关店酒吧" + s, project);
        markRangeFinal(jdbc, "project", project, FROM, TO);
        markRangeFinal(jdbc, "bar", bar, FROM, D15);
        markRangeFinal(jdbc, "bar", closedBar, FROM, d10);
        for (LocalDate day = FROM; !day.isAfter(TO); day = day.plusDays(1)) {
            lock("project", project, day);
            if (!day.isAfter(D15)) {
                lock("bar", bar, day);
            }
            if (!day.isAfter(d10)) {
                lock("bar", closedBar, day);
            }
        }
        jdbc.update("UPDATE merchants SET archived_at = TIMESTAMPTZ '2026-02-15 12:00:00+08' WHERE id = ?", bar);
        jdbc.update("UPDATE merchants SET status = 'inactive' WHERE id = ?", closedBar);
        jdbc.update("INSERT INTO dividend_closeouts (id, merchant_id, closed_business_date, reason, status, created_by)"
                + " VALUES (?, ?, ?, '封账关停结算回归', 'open', ?)", "dco_fpc_" + s, closedBar, d10, financeUser);

        close(finance, "a1").andExpect(status().isOk())
                .andExpect(jsonPath("$.data.period_month").value("2026-02"));
    }

    /** 753-R3 ①②：该月日结七个来源都为 0、只有一行二月落账的台账业务，没有生效配置 → 409。修复前勾选即封账 200（断言红）。 */
    @Test
    void occurredTypeWithoutConfigBlocksClose() throws Exception {
        lockMonth(finance, project, bar);
        ledger("p", "bar_payroll_transfer", "bpt_" + s, "be_fpc", null, project);
        refused(close(finance, "f1"), "PERIOD_CLOSE_FOUR_FLOW_CONFIG_MISSING",
                "以下本期发生的业务类型没有已生效的四流核对配置，不能封账：酒吧报酬月结拨付");
    }

    /** ①：有生效配置、一项没有核对结果 → 409（修复前 200，断言红）。 */
    @Test
    void missingResultBlocksClose() throws Exception {
        lockMonth(finance, project, bar);
        ledger("p", "bar_payroll_transfer", "bpt_" + s, "be_fpc", null, project);
        configured("bar_payroll_transfer");
        checked("bar_payroll_transfer", 0, null);
        jdbc.update("DELETE FROM finance_four_flow_checks WHERE project_id = ? AND item_no = 3", project);
        refused(close(finance, "r1"), "PERIOD_CLOSE_FOUR_FLOW_RESULT_MISSING", "以下四流核对项还没有核对结果，不能封账：酒吧报酬月结拨付：核对3");
    }

    /** ①：一项「差异未清」→ 409（修复前 200，断言红）；经接口改填「核对通过」后封账。 */
    @Test
    void openDifferenceBlocksCloseUntilItPasses() throws Exception {
        lockMonth(finance, project, bar);
        ledger("p", "bar_payroll_transfer", "bpt_" + s, "be_fpc", null, project);
        configured("bar_payroll_transfer");
        checked("bar_payroll_transfer", 2, "少一笔");
        refused(close(finance, "d1"), "PERIOD_CLOSE_FOUR_FLOW_DIFFERENCE_OPEN", "以下四流核对项差异未清，不能封账：酒吧报酬月结拨付：核对2");
        mockMvc.perform(post(CHECKS).with(finance).contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsString(Map.of("idempotency_key", "fpc-chk-" + s, "project_id", project, "period_month", "2026-02",
                                "type", "bar_payroll_transfer", "results", List.of(Map.of("item_no", 2, "name", "核对2", "method", "方法2", "result", "passed"))))))
                .andExpect(status().isOk());
        close(finance, "d2").andExpect(status().isOk());
    }

    /**
     * 753-R3 ③④⑧（J8、J10；BSM:833「平台不代收」）：归属列都空的线上售票、停车费、服务点单、外部合作餐厅的券、平台激励补贴按来源单或往来酒吧反查到甲
     * 综合体，通用卡充值取储值账户的综合体；乙综合体当月只有一笔商户级卡充值，不列、不拦、照常封账；甲缺配置被拦，售票只列官方售票与渠道售票，合同物业费
     * 并在「物业费」（没并的话排到最前，整句对不上）。
     */
    @Test
    void platformReceiptsCountOnlyForTheComplexOfTheirSource() throws Exception {
        lockMonth(finance, project, bar);
        String ticketType = "fpc_tt_" + s;
        jdbc.update("INSERT INTO ticket_types (id, ticket_name, base_calendar_price_mode, status, created_at, updated_at)"
                + " VALUES (?, '封账门票', 'fixed', 'active', now(), now())", ticketType);
        for (String channel : List.of("miniapp", "meituan")) {
            String order = "fpc_to_" + channel + s;
            jdbc.update("INSERT INTO ticket_orders (id, order_no, ticket_type_id, quantity, sales_channel, amount_cent, pay_status, issue_status,"
                    + " status, created_at, updated_at, project_id) VALUES (?, ?, ?, 1, ?, 100, 'paid', 'issued', 'created', now(), now(), ?)",
                    order, order, ticketType, channel, project);
            ledger(channel, "ticket_order", order, "platform_self", null, null);
        }
        String customer = "fpc_cus_" + s;
        jdbc.update("INSERT INTO customers (id, phone, masked_phone, status, created_at, updated_at) VALUES (?, ?, '***', 'active', now(), now())",
                customer, "enc:v1:" + customer);
        String parking = "fpc_pk_" + s;
        jdbc.update("INSERT INTO parking_sessions (id, project_id, vendor_session_ref, temp_code, entered_at, status)"
                + " VALUES (?, ?, ?, ?, now(), 'exited')", parking, project, parking, parking);
        jdbc.update("INSERT INTO parking_payments (id, project_id, session_id, customer_id, amount_cent, payment_intent_id, receiver_entity_id,"
                + " idempotency_key) VALUES (?, ?, ?, ?, 100, ?, 'be_fpc', ?)", parking, project, parking, customer, parking, parking);
        ledger("pk", "parking_fee", parking, "platform_self", null, null);
        String service = "fpc_so_" + s;
        jdbc.update("INSERT INTO service_orders (id, catalog_item_id, item_name, price_cent, bar_id, performer_user_id, status)"
                + " VALUES (?, 'fpc_cat', '封账服务', 100, ?, 'usr_fpc_p', 'paid')", service, bar);
        ledger("so", "service_order", service, "company", null, null);
        ledger("pis", "platform_incentive_subsidy", "pis_" + s, bar, null, null);
        ledger("pf", "contract_property_fee", "pf_" + s, bar, bar, project);
        String voucher = "fpc_pv_" + s;
        jdbc.update("INSERT INTO entitlement_templates (id, name, entitlement_type, default_total_times, default_value_cent, status, created_at,"
                + " updated_at) VALUES (?, '外部餐厅套餐券', 'voucher', 1, 0, 'active', now(), now())", voucher);
        jdbc.update("INSERT INTO issued_entitlements (id, ticket_type_id, order_id, entitlement_template_id, entitlement_code, entitlement_type,"
                + " total_times, used_times, status, valid_from, valid_to, created_at, updated_at)"
                + " VALUES (?, ?, ?, ?, ?, 'voucher', 1, 1, 'active', now(), now(), now(), now())", voucher, ticketType, "fpc_to_miniapp" + s, voucher,
                voucher);
        jdbc.update("INSERT INTO partner_voucher_redemptions (id, issued_entitlement_id, entitlement_code, partner_kind, partner_id, settlement_mode,"
                + " redeemed_at, source) VALUES (?, ?, ?, 'external_partner', 'fpc_partner', 'internal_purchased', now(), 'reconciliation_import')",
                voucher, voucher, voucher);
        ledger("pv", "partner_voucher", voucher, "fpc_partner", null, null);
        ledger("sv", "stored_value_topup", customer, "platform_self", null, null);
        topup("g", customer, project, null);
        String shop = "mer_fpc_shop_" + s;
        jdbc.update("INSERT INTO merchants (id, merchant_name, merchant_type, project_id, status, created_at, updated_at)"
                + " VALUES (?, '封账零售店', 'retail', ?, 'active', TIMESTAMPTZ '2026-01-01 00:00:00+08', now())", shop, otherProject);
        topup("m", customer, otherProject, shop);

        RequestPostProcessor other = staffs.staff("usr_fpc_o_" + s, "staff", otherProject, null,
                "finance.period_close.execute", "finance.daily_close.lock");
        lockMonth(other, otherProject, null);
        sheet(other, otherProject).andExpect(jsonPath("$.data.types.length()").value(0))
                .andExpect(jsonPath("$.data.missing_config.length()").value(0));
        close(other, "o1", otherProject).andExpect(status().isOk());

        refused(close(finance, "t1"), "PERIOD_CLOSE_FOUR_FLOW_CONFIG_MISSING", "以下本期发生的业务类型没有已生效的四流核对配置，不能封账："
                + "官方售票；渠道售票；停车费；内部价券结算；平台激励补贴；物业费；服务点单；通用卡储值充值");
    }

    /**
     * 753-R3（J9 按落账那一刻归月；ENUM:302「待释放（本期留下暂扣、还没发）/ 已释放（后来按规则手动、下期或年度末发还给主理人）」）：释放只把原台账行的来源改成
     * 已释放、不落新行，所以「已释放」按释放时刻归月。二月留存、三月释放：二月只列待释放，三月只列已释放。修复前二月列已释放、三月不列（断言红）。
     */
    @Test
    void releasedDividendReserveCountsInTheMonthItIsReleased() throws Exception {
        ledger("dr", "dividend_reserve_released", "fpc_st_" + s, "usr_fpc_p", bar, null);
        jdbc.update("INSERT INTO dividend_reserve_releases (id, statement_id, merchant_id, principal_user_id, reserve_cent, ar_ap_item_id,"
                + " trigger_type, released_by, released_at) VALUES (?, ?, ?, 'usr_fpc_p', 100, ?, 'manual', ?, TIMESTAMPTZ '2026-03-10 12:00:00+08')",
                "fpc_drr_" + s, "fpc_st_" + s, bar, "fpc_l_dr_" + s, financeUser);
        sheet(finance, project).andExpect(jsonPath("$.data.missing_config", contains("分红留存待释放")));
        sheet(finance, project, "2026-03").andExpect(jsonPath("$.data.missing_config", contains("分红留存已释放")));
    }

    /** 753-R3 ⑨（J10；规矩 43）：来源为空、反查后仍没有任何归属的手工行，各综合体都算发生。 */
    @Test
    void ledgerRowWithoutAnyComplexCountsForAll() throws Exception {
        ledger("any", null, null, "be_fpc", null, null);
        RequestPostProcessor other = staffs.staff("usr_fpc_o_" + s, "staff", otherProject, null, "finance.period_close.execute");
        sheet(finance, project).andExpect(jsonPath("$.data.missing_config[0]").value("手工录入"));
        sheet(other, otherProject).andExpect(jsonPath("$.data.missing_config[0]").value("手工录入"));
    }

    /**
     * 753-R3 ⑤⑥（J14、J15；ENUM:191「高价值差异所涉营业日的日结不得确认锁定；低价值差异单独列示带账进入下期」）：日结锁定后才登记的高价值差异，酒吧批次与
     * 综合体批次上的都拦封账，关闭后放行；低价值差异未关闭不拦、也不算一类业务。
     */
    @Test
    void openHighValueDifferenceBlocksCloseWhileLowValueIsCarried() throws Exception {
        difference("low", "bar", bar, LocalDate.of(2026, 2, 10), 400_000L);
        lockMonth(finance, project, bar);
        ledger("p", "bar_payroll_transfer", "bpt_" + s, "be_fpc", null, project);
        configured("bar_payroll_transfer");
        checked("bar_payroll_transfer", 0, "低价值差异带入下期");
        difference("hb", "bar", bar, D15, 600_000L);
        difference("hp", "project", project, D15, 600_000L);

        refused(close(finance, "h1"), "PERIOD_CLOSE_FOUR_FLOW_DIFFERENCE_OPEN",
                "以下营业日有未关闭的高价值对账差异，不能封账：" + D15 + " " + barName + "；" + D15 + " " + projectName);
        jdbc.update("UPDATE finance_reconciliation_differences SET status = 'closed' WHERE id = ?", "fpc_hb_" + s);
        refused(close(finance, "h2"), "PERIOD_CLOSE_FOUR_FLOW_DIFFERENCE_OPEN", "以下营业日有未关闭的高价值对账差异，不能封账：" + D15 + " " + projectName);
        jdbc.update("UPDATE finance_reconciliation_differences SET status = 'closed' WHERE id = ?", "fpc_hp_" + s);
        close(finance, "h3").andExpect(status().isOk());
    }

    private static final String CHECKS = "/api/v1/finance/period-closes/four-flow-checks";

    /** 该综合体（及一家酒吧）二月每天五类最终、日结锁定。 */
    private void lockMonth(RequestPostProcessor who, String projectId, String barId) throws Exception {
        markRangeFinal(jdbc, "project", projectId, FROM, TO);
        if (barId != null) {
            markRangeFinal(jdbc, "bar", barId, FROM, TO);
        }
        for (LocalDate day = FROM; !day.isAfter(TO); day = day.plusDays(1)) {
            lock(who, "project", projectId, day);
            if (barId != null) {
                lock(who, "bar", barId, day);
            }
        }
    }

    /** 一行二月落账的台账。 */
    private void ledger(String tag, String sourceType, String sourceId, String counterparty, String merchant, String projectId) {
        String id = "fpc_l_" + tag + "_" + s;
        jdbc.update("""
                INSERT INTO ar_ap_items(id,item_no,direction,counterparty_id,source_type,source_id,amount_cent,paid_amount_cent,
                    unpaid_amount_cent,currency,due_date,status,created_at,updated_at,merchant_id,project_id)
                VALUES(?,?,'payable',?,?,?,100,0,100,'CNY',DATE '2026-02-28','pending_payment',TIMESTAMPTZ '2026-02-20 12:00:00+08',now(),?,?)
                """, id, id, counterparty, sourceType, sourceId, merchant, projectId);
    }

    /** 一张储值卡（merchant 为空＝通用卡）二月的一笔充值。 */
    private void topup(String tag, String customer, String projectId, String merchant) {
        String id = "fpc_sv" + tag + "_" + s;
        jdbc.update("INSERT INTO customer_stored_value_accounts (id, customer_id, project_id, merchant_id, balance_cent, status)"
                + " VALUES (?, ?, ?, ?, 100, 'active')", id, customer, projectId, merchant);
        jdbc.update("INSERT INTO customer_stored_value_transactions (id, account_id, customer_id, txn_type, amount_cent, balance_after_cent,"
                + " idempotency_key, created_at) VALUES (?, ?, ?, 'topup', 100, 100, ?, TIMESTAMPTZ '2026-02-20 12:00:00+08')", id, id, customer, id);
    }

    /** 今天起生效的已批准配置：各类四项名称「核对1～4」、方法「方法1～4」。 */
    private void configured(String... types) {
        String items = IntStream.rangeClosed(1, 4).mapToObj(i -> "{\"name\":\"核对" + i + "\",\"method\":\"方法" + i + "\"}")
                .collect(Collectors.joining(",", "[", "]"));
        jdbc.update("INSERT INTO finance_four_flow_config_versions (id, types, effective_from, reason, status, submitted_by, decided_by, decided_at)"
                + " VALUES (?, ?::jsonb, ?, '封账回归', 'approved', 'usr_fpc', 'usr_fpc', clock_timestamp())", "ffc_fpc_" + s,
                Stream.of(types).map(type -> "{\"type\":\"" + type + "\",\"items\":" + items + "}").collect(Collectors.joining(",", "[", "]")),
                LocalDate.now(LocalZone.ID));
    }

    /** 本综合体二月该类四项都已核对通过，differenceItem 那一项为差异未清（0＝没有）。 */
    private void checked(String type, int differenceItem, String note) {
        jdbc.update("INSERT INTO finance_four_flow_checks (project_id, period_month, type_key, item_no, item_name, method, result, note, checked_by,"
                + " checked_at) SELECT ?, DATE '2026-02-01', ?, n, '核对' || n, '方法' || n, CASE WHEN n = ? THEN 'difference' ELSE 'passed' END,"
                + " ?, 'usr_fpc', now() FROM generate_series(1, 4) n", project, type, differenceItem, note);
    }

    /** 对账批次与其上一条未关闭的金额差异（差异编号 fpc_标记_后缀）。 */
    private void difference(String tag, String scopeType, String scopeId, LocalDate day, long amountCent) {
        String id = "fpc_" + tag + "_" + s;
        jdbc.update("INSERT INTO finance_reconciliation_batches (id, batch_no, scope_type, scope_id, business_date, status, created_at)"
                + " VALUES (?, ?, ?, ?, ?, 'open', now())", id, id, scopeType, scopeId, day);
        jdbc.update("INSERT INTO finance_reconciliation_differences (id, batch_id, difference_type, business_ref, amount_cent,"
                + " expected_amount_cent, actual_amount_cent, source, status, created_at)"
                + " VALUES (?, ?, 'amount', ?, ?, 0, ?, 'system', 'pending_identification', now())", id, id, id, amountCent, amountCent);
    }

    private ResultActions sheet(RequestPostProcessor who, String projectId) throws Exception {
        return sheet(who, projectId, "2026-02");
    }

    private ResultActions sheet(RequestPostProcessor who, String projectId, String month) throws Exception {
        return mockMvc.perform(get(CHECKS).param("project_id", projectId).param("period_month", month).with(who)).andExpect(status().isOk());
    }

    private static void refused(ResultActions result, String code, String message) throws Exception {
        result.andExpect(status().isConflict()).andExpect(jsonPath("$.detail_code").value(code)).andExpect(jsonPath("$.message").value(message));
    }

    private ResultActions close(RequestPostProcessor who, String key) throws Exception {
        return close(who, key, project);
    }

    private ResultActions close(RequestPostProcessor who, String key, String projectId) throws Exception {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("idempotency_key", "fpc-" + key + "-" + s);
        body.put("project_id", projectId);
        body.put("period_month", "2026-02");
        return mockMvc.perform(post("/api/v1/finance/period-closes").with(who).contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(body)));
    }

    /** 已直插并标齐五类的日结经真实接口确认、锁定。 */
    private void lock(String scopeType, String scopeId, LocalDate day) throws Exception {
        lock(finance, scopeType, scopeId, day);
    }

    private void lock(RequestPostProcessor who, String scopeType, String scopeId, LocalDate day) throws Exception {
        String id = closeWithMarks(jdbc, scopeType, scopeId, day, List.of());
        for (String action : List.of("confirm", "lock")) {
            mockMvc.perform(post("/api/v1/finance/daily-closes/" + id + "/" + action).with(who)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(json.writeValueAsString(Map.of("idempotency_key", "fpc-" + action + "-" + id))))
                    .andExpect(status().isOk());
        }
    }
}
