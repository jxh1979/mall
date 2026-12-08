package com.complex.platform.bar;

// 文件版本：V0.01

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.authentication;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.complex.platform.access.AccessActor;
import com.complex.platform.auth.SessionIssuer;
import com.complex.platform.support.StaffRequestFixture;
import com.jayway.jsonpath.JsonPath;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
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
 * 第十八批 DE 段第 461 条 461-R1、461-R2（PGM:682「审计人员分两类：内部稽核可查看本综合体全部数据，外部审计/监管只能查看划定的范围与时间段；
 * 两类都只能查看、不能修改任何业务数据。」；PGM:659；第十八批裁决 77「各清单、明细、导出只看得到这段时间发生的记录；没有发生日期的资料照常显示」）：
 * 内部稽核（真种子角色 role_auditor_internal）与不挂商户的项目侧员工读卡座、开台会话、订台三张清单按可触及项目列出，读订单页账单奖励按账单
 * 所属酒吧的项目核；外审按时段筛（开台会话按营业日、订台按建立时刻，卡座是资料照常显示）；商户账号与最高权限读法不变。
 * 修复前前两类一律 403 MERCHANT_SCOPE_REQUIRED。真库＋真实接口＋真实授权链，夹具随测试事务回滚。
 */
@SpringBootTest(properties = {
        "spring.datasource.url=${SETTLE_TEST_DB_URL:jdbc:postgresql://127.0.0.1:5432/complex_test}",
        "spring.datasource.username=complex",
        "spring.datasource.password=${COMPLEX_DATABASE_PASSWORD:complex_dev_pwd}"
})
@AutoConfigureMockMvc
@Transactional
class BarProjectSideReadJdbcIntegrationTests {

    private static final String[] CODES = {"bar.table.view", "bar.table_session.view", "bar.reservation.view", "bar.order.view"};

    @Autowired private MockMvc mockMvc;
    @Autowired private JdbcTemplate jdbc;

    private final String s = Long.toString(ThreadLocalRandom.current().nextLong(1_000_000_000L, 10_000_000_000L));
    private final String now = Instant.now().toString();
    private int seq;
    private StaffRequestFixture staffs;
    private Bar a;
    private Bar b;

    /** 一个综合体里一家酒吧的夹具编号。 */
    private record Bar(String project, String id, String table, String session, String reservation, String bill) {
    }

    @BeforeEach
    void seed() {
        staffs = new StaffRequestFixture(jdbc);
        a = bar("a", "甲", true);
        b = bar("b", "乙", true);
    }

    @AfterEach
    void signOut() {
        SecurityContextHolder.clearContext();
    }

    /** ① 461-R1：内部稽核（本人项目甲）读三张清单 200，只含甲综合体的行。 */
    @Test
    void internalAuditorSeesOnlyOwnComplexTablesSessionsAndReservations() throws Exception {
        RequestPostProcessor auditor = internalAuditor();
        String tables = body(auditor, "/api/v1/bar/tables");
        assertThat(ids(tables)).containsExactly(a.table());
        assertThat(JsonPath.<String>read(tables, "$.data.items[0].bar_id")).isEqualTo(a.id());
        assertThat(total(tables)).isEqualTo(1L);
        String sessions = body(auditor, "/api/v1/bar/table-sessions");
        assertThat(ids(sessions)).containsExactly(a.session());
        assertThat(total(sessions)).isEqualTo(1L);
        String reservations = body(auditor, "/api/v1/bar/reservations");
        assertThat(ids(reservations)).containsExactly(a.reservation());
        assertThat(total(reservations)).isEqualTo(1L);
    }

    /** ② 461-R1：不挂商户的项目侧员工（持三个查看码）只看本人项目。 */
    @Test
    void projectStaffWithoutMerchantReadsOwnProject() throws Exception {
        RequestPostProcessor staff = staffs.staff("r461stf_" + s, "staff", a.project(), null, CODES);
        assertThat(ids(body(staff, "/api/v1/bar/tables"))).containsExactly(a.table());
        assertThat(ids(body(staff, "/api/v1/bar/table-sessions"))).containsExactly(a.session());
        assertThat(ids(body(staff, "/api/v1/bar/reservations"))).containsExactly(a.reservation());
    }

    /** ③ 商户账号只见本酒吧；最高权限两个综合体都见（读法不变）。 */
    @Test
    void merchantAndMasterUnchanged() throws Exception {
        RequestPostProcessor merchant = staffs.staff("r461mer_" + s, "staff", a.project(), a.id(), CODES);
        assertThat(ids(body(merchant, "/api/v1/bar/tables"))).containsExactly(a.table());
        assertThat(ids(body(merchant, "/api/v1/bar/table-sessions"))).containsExactly(a.session());
        assertThat(ids(body(merchant, "/api/v1/bar/reservations"))).containsExactly(a.reservation());
        assertThat(ids(body(master(), "/api/v1/bar/tables"))).contains(a.table(), b.table());
        assertThat(ids(body(master(), "/api/v1/bar/table-sessions"))).contains(a.session(), b.session());
        assertThat(ids(body(master(), "/api/v1/bar/reservations"))).contains(a.reservation(), b.reservation());
    }

    /** ④ 461-R1：划定 2026-01-01～2026-12-31 的外审，开台会话按营业日、订台按建立时刻筛，总数同口径；卡座照常显示（建立时刻在时段外也显示）。 */
    @Test
    void windowedExternalAuditorSeesSessionsByBusinessDateAndReservationsByCreatedAt() throws Exception {
        Bar c = bar("c", "丙", false);
        jdbc.update("UPDATE bar_tables SET created_at = CAST(? AS timestamptz) WHERE id = ?", "2025-06-01T12:00:00+08:00", c.table());
        session(c, "2025-12-31");
        String inside = session(c, "2026-01-01");
        session(c, "2027-01-01");
        reservation(c, "2025-12-31T23:30:00+08:00");
        String insideReservation = reservation(c, "2026-01-01T00:10:00+08:00");
        String external = "r461ext_" + s;
        RequestPostProcessor auditor = staffs.staff(external, "outsourced_vendor", c.project(), null, CODES);
        setWindow(external, "2026-01-01", "2026-12-31");

        String sessions = body(auditor, "/api/v1/bar/table-sessions");
        assertThat(ids(sessions)).containsExactly(inside);
        assertThat(total(sessions)).isEqualTo(1L);
        String reservations = body(auditor, "/api/v1/bar/reservations");
        assertThat(ids(reservations)).containsExactly(insideReservation);
        assertThat(total(reservations)).isEqualTo(1L);
        assertThat(ids(body(auditor, "/api/v1/bar/tables"))).containsExactly(c.table());
    }

    /** ⑤ 461-R2：内部稽核读本综合体账单的奖励 200；读别的综合体账单 403 CROSS_PROJECT_FORBIDDEN。 */
    @Test
    void internalAuditorReadsRewardsOfOwnComplexBillOnly() throws Exception {
        RequestPostProcessor auditor = internalAuditor();
        String rewards = body(auditor, "/api/v1/bar/bills/" + a.bill() + "/rewards");
        assertThat(JsonPath.<Object>read(rewards, "$.data.items")).isInstanceOf(List.class);
        mockMvc.perform(get("/api/v1/bar/bills/" + b.bill() + "/rewards").with(auditor))
                .andExpect(status().isForbidden()).andExpect(jsonPath("$.detail_code").value("CROSS_PROJECT_FORBIDDEN"));
    }

    /** ⑥ 461-R2：别家酒吧的商户账号读本店账单奖励仍 403 CROSS_MERCHANT_FORBIDDEN；最高权限两张都 200。 */
    @Test
    void rewardsMerchantAndMasterUnchanged() throws Exception {
        RequestPostProcessor merchantB = staffs.staff("r461merb_" + s, "staff", b.project(), b.id(), "bar.order.view");
        mockMvc.perform(get("/api/v1/bar/bills/" + a.bill() + "/rewards").with(merchantB))
                .andExpect(status().isForbidden()).andExpect(jsonPath("$.detail_code").value("CROSS_MERCHANT_FORBIDDEN"));
        body(master(), "/api/v1/bar/bills/" + a.bill() + "/rewards");
        body(master(), "/api/v1/bar/bills/" + b.bill() + "/rewards");
    }

    // ---------- 夹具 ----------

    /** 一个综合体里一家酒吧：卡座（挂铺位）、一单一账单；withRows 时另带一个营业日为今天的开台会话与一笔此刻建立的订台。 */
    private Bar bar(String tag, String label, boolean withRows) {
        String n = tag + "_" + s;
        String project = "r461prj_" + n;
        String bar = "r461bar_" + n;
        jdbc.update("INSERT INTO projects(id,venue_type,name,status,created_at,updated_at) VALUES(?,'complex',?,'active',now(),now())",
                project, "内部稽核读酒吧回归综合体" + label);
        jdbc.update("INSERT INTO merchants(id,merchant_name,merchant_type,status,project_id,created_at,updated_at) VALUES(?,?,'bar','active',?,now(),now())",
                bar, "内部稽核读酒吧回归酒吧" + label + s, project);
        String space = "r461spc_" + n;
        jdbc.update("INSERT INTO spaces(id,project_id,merchant_id,space_name,space_type,status,created_at,updated_at)"
                + " VALUES(?,?,?,'卡座区','unit','active',now(),now())", space, project, bar);
        String table = "r461tbl_" + n;
        jdbc.update("INSERT INTO bar_tables(id,bar_id,merchant_id,table_code,table_name,table_type,capacity,allowed_pass_free_guest_count,"
                + "min_consumption_cent,currency,status,created_at,updated_at,space_id) VALUES(?,?,?,?,'卡座','card_seat',4,0,0,'CNY','active',now(),now(),?)",
                table, bar, bar, "K" + n, space);
        String order = "r461ord_" + n;
        jdbc.update("INSERT INTO bar_orders(id,bar_id,merchant_id,table_id,order_source,status,total_amount_cent,currency,created_at,updated_at)"
                + " VALUES(?,?,?,?,'staff','submitted',5000,'CNY',now(),now())", order, bar, bar, table);
        String bill = "r461bil_" + n;
        jdbc.update("INSERT INTO bar_bills(id,bill_no,order_id,bar_id,merchant_id,table_id,subtotal_amount_cent,discount_amount_cent,deposit_deduct_amount_cent,"
                + "payable_amount_cent,paid_amount_cent,currency,payment_status,settlement_status,tip_amount_cent,created_at,updated_at)"
                + " VALUES(?,?,?,?,?,?,5000,0,0,5000,0,'CNY','unpaid','unsettled',0,now(),now())", bill, "B" + n, order, bar, bar, table);
        Bar created = new Bar(project, bar, table, null, null, bill);
        return withRows ? new Bar(project, bar, table, session(created, java.time.LocalDate.now().toString()), reservation(created, now), bill)
                : created;
    }

    /** 该酒吧卡座上的一个开台会话（营业日 businessDate）。 */
    private String session(Bar bar, String businessDate) {
        String id = "r461ses_" + s + "_" + (++seq);
        jdbc.update("INSERT INTO bar_table_sessions(id,bar_id,merchant_id,business_date,table_id,status,opened_at,created_at,updated_at)"
                + " VALUES(?,?,?,CAST(? AS date),?,'open',now(),now(),now())", id, bar.id(), bar.id(), businessDate, bar.table());
        return id;
    }

    /** 该酒吧卡座上的一笔订台（建立时刻 createdAt）。 */
    private String reservation(Bar bar, String createdAt) {
        String id = "r461rsv_" + s + "_" + (++seq);
        jdbc.update("INSERT INTO bar_reservations(id,bar_id,merchant_id,table_id,reserved_at,guest_count,deposit_status,order_source,status,"
                + "created_at,updated_at) VALUES(?,?,?,?,now(),2,'paid','app','reserved',CAST(? AS timestamptz),now())",
                id, bar.id(), bar.id(), bar.table(), createdAt);
        return id;
    }

    /** 内部稽核：本人项目甲、不挂商户，只挂真种子角色 role_auditor_internal（不是可跨项目角色）。 */
    private RequestPostProcessor internalAuditor() {
        String id = "r461aud_" + s;
        RequestPostProcessor auditor = staffs.staff(id, "staff", a.project(), null);
        jdbc.update("INSERT INTO user_roles (user_id, role_id) VALUES (?, 'role_auditor_internal')", id);
        return auditor;
    }

    private void setWindow(String user, String from, String to) throws Exception {
        mockMvc.perform(put("/api/v1/access/users/" + user + "/audit-data-window").with(master())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"idempotency_key\":\"r461-" + UUID.randomUUID() + "\",\"data_from\":\"" + from + "\",\"data_to\":\"" + to + "\"}"))
                .andExpect(status().isOk());
    }

    // ---------- 断言与请求 ----------

    private String body(RequestPostProcessor who, String url) throws Exception {
        return mockMvc.perform(get(url).with(who)).andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
    }

    private static List<String> ids(String body) {
        return JsonPath.read(body, "$.data.items[*].id");
    }

    private static long total(String body) {
        return ((Number) JsonPath.read(body, "$.data.total")).longValue();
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
