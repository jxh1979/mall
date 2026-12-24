package com.complex.platform.access;

// 文件版本：V0.02

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.authentication;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.complex.platform.auth.SessionIssuer;
import com.complex.platform.customer.CustomerRecord;
import com.complex.platform.customer.CustomerRepository;
import com.complex.platform.support.StaffRequestFixture;
import com.jayway.jsonpath.JsonPath;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.RequestPostProcessor;
import org.springframework.transaction.annotation.Transactional;

/**
 * 第十八批 DK 段第 612 条 612-R1、612-R2（PGM:682「外部审计/监管只能查看划定的范围与时间段」；判-3 操作员选②「划了哪些就给哪些」，逐项放开、全部加时段；
 * 第十八批裁决 77「各清单、明细、导出只看得到这段时间发生的记录；没有发生日期的资料照常显示」）：临时授权放开的停车记录（按入场时刻）、停车抵免券
 * （按发券时刻）、储值流水（按发生时刻，变动后本金与赠送金仍按全部流水累计）对外审按时段截。外审外包（时段 2026-03-01～2026-03-31，经最高权限临时授权
 * 拿到查看码）与挂外部审计角色、有同一时段的员工同口径；不划时段的项目员工、平台管理员、最高权限照旧全看。真库＋真实接口＋真实授权链，夹具随测试事务回滚。
 */
@SpringBootTest(properties = {
        "spring.datasource.url=${SETTLE_TEST_DB_URL:jdbc:postgresql://127.0.0.1:5432/complex_test}",
        "spring.datasource.username=complex",
        "spring.datasource.password=${COMPLEX_DATABASE_PASSWORD:complex_dev_pwd}"
})
@AutoConfigureMockMvc
@Transactional
class AuditDataWindowParkingCustomerJdbcIntegrationTests {

    static {
        System.setProperty("java.awt.headless", "true");
    }

    /** 四个贴边时刻：时段外、起日 0 点、止日末秒、止日次日 0 点。 */
    private static final String[] EDGES = {"2026-02-28T23:59:59+08:00", "2026-03-01T00:00:00+08:00", "2026-03-31T23:59:59+08:00",
            "2026-04-01T00:00:00+08:00"};
    private static final String[] PERMISSIONS = {"parking.ops.view", "customer.stored_value.view"};

    @Autowired private MockMvc mockMvc;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private CustomerRepository customers;

    private final String s = String.valueOf(System.nanoTime());
    private final String p1 = "adwpc_p1_" + s;
    private final String auditor = "usr_adwpc_aud_" + s;
    private StaffRequestFixture staffs;
    private RequestPostProcessor auditorRequest;
    private RequestPostProcessor markedStaffRequest;
    private RequestPostProcessor controlRequest;
    private RequestPostProcessor adminRequest;

    @BeforeEach
    void setUp() throws Exception {
        jdbc.update("INSERT INTO projects(id,venue_type,name,status,created_at,updated_at) VALUES(?,'complex','外审时段停车综合体','active',now(),now())", p1);
        staffs = new StaffRequestFixture(jdbc);
        // 外审外包：挂外部审计角色（空角色），先划时段，再经最高权限临时授权拿到两个查看码（判-3「划了哪些就给哪些」）。
        auditorRequest = staffs.staff(auditor, "outsourced_vendor", p1, null);
        jdbc.update("INSERT INTO user_roles (user_id, role_id) VALUES (?, 'role_auditor_external')", auditor);
        mockMvc.perform(put("/api/v1/access/users/" + auditor + "/audit-data-window").with(master())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"idempotency_key\":\"adwpc-" + UUID.randomUUID() + "\",\"data_from\":\"2026-03-01\",\"data_to\":\"2026-03-31\"}"))
                .andExpect(status().isOk());
        temporaryGrant(auditor).andExpect(status().isOk());
        // 第 613 条 613-R1：挂外部审计角色、有同一时段的员工。
        String markedStaff = "usr_adwpc_mstaff_" + s;
        markedStaffRequest = staffs.staff(markedStaff, "staff", p1, null, PERMISSIONS);
        jdbc.update("INSERT INTO audit_data_windows (user_id, data_from, data_to) VALUES (?, DATE '2026-03-01', DATE '2026-03-31')", markedStaff);
        jdbc.update("INSERT INTO user_roles (user_id, role_id) VALUES (?, 'role_auditor_external')", markedStaff);
        controlRequest = staffs.staff("usr_adwpc_ctl_" + s, "staff", p1, null, PERMISSIONS);
        adminRequest = staffs.staff("usr_adwpc_admin_" + s, "platform_admin", null, null, PERMISSIONS);
    }

    // ---------- 612-R1 停车记录（入场时刻）与停车抵免券（发券时刻） ----------

    @Test
    void parkingOverviewKeepsSessionsEnteredInsideWindowWhileOccupancyStaysCurrent() throws Exception {
        String[] sessions = new String[4];
        for (int i = 0; i < 4; i++) {
            sessions[i] = "pks_adwpc_" + i + "_" + s;
            jdbc.update("INSERT INTO parking_sessions (id, project_id, vendor_session_ref, plate_no, entered_at, status)"
                    + " VALUES (?, ?, ?, ?, CAST(? AS timestamptz), 'in_lot')", sessions[i], p1, "REF-" + sessions[i], "粤B" + i + "0001", EDGES[i]);
        }
        jdbc.update("INSERT INTO parking_occupancy_snapshots (project_id, reported_at, total_spaces, occupied_total)"
                + " VALUES (?, CAST('2026-11-30T10:00:00+08:00' AS timestamptz), 500, 37)", p1);
        String url = "/api/v1/parking/overview?project_id=" + p1;
        for (RequestPostProcessor who : List.of(auditorRequest, markedStaffRequest)) {
            String body = read(url, who);
            assertThat(ids(body, "$.data.sessions[*].id")).containsExactly(sessions[2], sessions[1]);
            assertThat(((Number) JsonPath.read(body, "$.data.occupancy.occupied_total")).intValue()).isEqualTo(37);
        }
        for (RequestPostProcessor who : List.of(controlRequest, adminRequest, master())) {
            assertThat(ids(read(url, who), "$.data.sessions[*].id")).containsExactly(sessions[3], sessions[2], sessions[1], sessions[0]);
        }
    }

    @Test
    void parkingVouchersKeepOnlyThoseIssuedInsideWindow() throws Exception {
        String member = member();
        String definition = "vdef_adwpc_" + s;
        jdbc.update("INSERT INTO voucher_definitions (id, name, voucher_kind, redeem_method, settlement_mode, status, transferable)"
                + " VALUES (?, '停车抵免券（外审时段）', 'parking', 'parking_payment', 'none', 'active', FALSE)", definition);
        String[] vouchers = new String[4];
        for (int i = 0; i < 4; i++) {
            vouchers[i] = "vi_adwpc_" + i + "_" + s;
            jdbc.update("INSERT INTO voucher_instances (id, definition_id, customer_id, code, source_type, status, issued_at)"
                    + " VALUES (?, ?, ?, ?, 'purchase', 'issued', CAST(? AS timestamptz))", vouchers[i], definition, member, "VC" + vouchers[i], EDGES[i]);
            jdbc.update("INSERT INTO parking_vouchers (voucher_instance_id, project_id, customer_id, credit_minutes) VALUES (?, ?, ?, 120)",
                    vouchers[i], p1, member);
        }
        String url = "/api/v1/parking/vouchers?project_id=" + p1;
        for (RequestPostProcessor who : List.of(auditorRequest, markedStaffRequest)) {
            assertThat(ids(read(url, who), "$.data.items[*].id")).containsExactly(vouchers[2], vouchers[1]);
        }
        for (RequestPostProcessor who : List.of(controlRequest, adminRequest, master())) {
            assertThat(ids(read(url, who), "$.data.items[*].id")).containsExactly(vouchers[3], vouchers[2], vouchers[1], vouchers[0]);
        }
    }

    // ---------- 612-R2 储值流水（发生时刻；变动后本金与赠送金按全部流水累计） ----------

    @Test
    void storedValueLedgerKeepsTransactionsInsideWindowButRunningBalancesCountEveryTransaction() throws Exception {
        String phone = "139" + String.format("%08d", ThreadLocalRandom.current().nextInt(100_000_000));
        String member = member(phone);
        String card = "svacc_adwpc_" + s;
        jdbc.update("INSERT INTO customer_stored_value_accounts (id, customer_id, project_id, merchant_id, balance_cent, status, created_at, updated_at)"
                + " VALUES (?, ?, ?, NULL, 4400, 'active', now(), now())", card, member, p1);
        String[] txns = new String[4];
        for (int i = 0; i < 4; i++) {
            txns[i] = "svtxn_adwpc_" + i + "_" + s;
            jdbc.update("INSERT INTO customer_stored_value_transactions (id, account_id, customer_id, txn_type, amount_cent, balance_after_cent,"
                    + " reason, idempotency_key, created_at, principal_cent, bonus_cent) VALUES (?, ?, ?, 'topup', 1100, ?, '外审时段充值', ?,"
                    + " CAST(? AS timestamptz), 1000, 100)", txns[i], card, member, 1100L * (i + 1), "adwpc-" + txns[i], EDGES[i]);
        }
        String query = "{\"phone\":\"" + phone + "\",\"page\":1,\"size\":20}";
        String all = ledger(master(), query);
        assertThat(ids(all, "$.data.items[*].txn_id")).containsExactly(txns[3], txns[2], txns[1], txns[0]);
        for (RequestPostProcessor who : List.of(auditorRequest, markedStaffRequest)) {
            String body = ledger(who, query);
            assertThat(ids(body, "$.data.items[*].txn_id")).containsExactly(txns[2], txns[1]);
            assertThat(((Number) JsonPath.read(body, "$.data.total")).longValue()).isEqualTo(2L);
            Map<String, Object> first = row(body, txns[1]);
            assertThat(cent(first, "principal_after_cent")).isEqualTo(2000L).isEqualTo(cent(row(all, txns[1]), "principal_after_cent"));
            assertThat(cent(first, "bonus_after_cent")).isEqualTo(200L).isEqualTo(cent(row(all, txns[1]), "bonus_after_cent"));
        }
        for (RequestPostProcessor who : List.of(controlRequest, adminRequest)) {
            assertThat(ids(ledger(who, query), "$.data.items[*].txn_id")).hasSize(4);
        }
    }

    @Test
    void voucherInstancesStayClosedToAuditorsWithoutMerchant() throws Exception {
        // 612-R2 回归（不改代码，设计 not_doing「券实例、券核销、券总览、券定义四个读口加时段」）：不挂商户的外审外包与挂外审角色的员工读券实例照旧 403。
        RequestPostProcessor vendor = staffs.staff("usr_adwpc_vchv_" + s, "outsourced_vendor", p1, null, "customer.voucher.view");
        RequestPostProcessor marked = staffs.staff("usr_adwpc_vchs_" + s, "staff", p1, null, "customer.voucher.view");
        jdbc.update("INSERT INTO user_roles (user_id, role_id) VALUES (?, 'role_auditor_external')", "usr_adwpc_vchs_" + s);
        jdbc.update("INSERT INTO audit_data_windows (user_id, data_from, data_to) VALUES (?, DATE '2026-03-01', DATE '2026-03-31')", "usr_adwpc_vchs_" + s);
        for (RequestPostProcessor who : List.of(vendor, marked)) {
            mockMvc.perform(get("/api/v1/vouchers/instances").with(who))
                    .andExpect(status().isForbidden())
                    .andExpect(jsonPath("$.detail_code").value("MERCHANT_SCOPE_REQUIRED"));
        }
    }

    @Test
    void temporaryGrantToExternalAuditorWithoutWindowIsStillRefused() throws Exception {
        // 回归（既有闸）：挂外部审计角色、没划时段的外部人员账号，临时授权 409 AUDIT_DATA_WINDOW_REQUIRED。
        String unwindowed = "usr_adwpc_nowin_" + s;
        staffs.staff(unwindowed, "outsourced_vendor", p1, null);
        jdbc.update("INSERT INTO user_roles (user_id, role_id) VALUES (?, 'role_auditor_external')", unwindowed);
        temporaryGrant(unwindowed)
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.detail_code").value("AUDIT_DATA_WINDOW_REQUIRED"));
    }

    // ---------- helpers ----------

    private org.springframework.test.web.servlet.ResultActions temporaryGrant(String userId) throws Exception {
        return mockMvc.perform(post("/api/v1/access/temporary-grants").with(master())
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"idempotency_key\":\"adwpc-" + UUID.randomUUID() + "\",\"target_user_id\":\"" + userId + "\","
                        + "\"permission_codes\":[\"parking.ops.view\",\"customer.stored_value.view\"],\"valid_until\":\"2099-01-01T00:00:00Z\","
                        + "\"reason\":\"外审进场\"}"));
    }

    private String read(String url, RequestPostProcessor who) throws Exception {
        return mockMvc.perform(get(url).with(who)).andExpect(status().isOk()).andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
    }

    private String ledger(RequestPostProcessor who, String body) throws Exception {
        return mockMvc.perform(post("/api/v1/loyalty/stored-value/ledger/query").with(who)
                        .contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
    }

    private static List<String> ids(String body, String path) {
        return JsonPath.read(body, path);
    }

    private static Map<String, Object> row(String body, String txnId) {
        List<Map<String, Object>> rows = JsonPath.read(body, "$.data.items[?(@.txn_id == '" + txnId + "')]");
        assertThat(rows).hasSize(1);
        return rows.getFirst();
    }

    private static long cent(Map<String, Object> row, String field) {
        return ((Number) row.get(field)).longValue();
    }

    private String member() {
        return member("137" + String.format("%08d", ThreadLocalRandom.current().nextInt(100_000_000)));
    }

    private String member(String phone) {
        String id = "c_adwpc_" + UUID.randomUUID().toString().replace("-", "");
        Instant t = Instant.parse("2025-01-01T00:00:00Z");
        customers.saveCustomer(new CustomerRecord(id, phone, phone.substring(0, 3) + "****" + phone.substring(7), "active", null, null, t, t));
        return id;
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
