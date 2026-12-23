package com.complex.platform.access;

// 文件版本：V0.02

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.authentication;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.complex.platform.auth.SessionIssuer;
import com.complex.platform.common.LocalZone;
import com.complex.platform.customer.CustomerRecord;
import com.complex.platform.customer.CustomerRepository;
import com.complex.platform.governance.review.SupervisorReviewDecisionRecord;
import com.complex.platform.governance.review.SupervisorReviewRepository;
import com.complex.platform.support.StaffRequestFixture;
import com.jayway.jsonpath.JsonPath;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.List;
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
 * 第十八批 DK 段第 612 条 612-R3～R7（PGM:682「外部审计/监管只能查看划定的范围与时间段」；判-3 操作员选②「划了哪些就给哪些」，逐项放开、全部加时段；
 * 第十八批裁决 77「各清单、明细、导出只看得到这段时间发生的记录；没有发生日期的资料照常显示」；规矩 54「外审点开时段内的一张单，它的付款、退款、
 * 发货签收等子记录不管哪天发生都全列，不按各自时刻截」）：经销、对接、演出、终端违规、转赠、票券实例、主管复核、员工考勤与派驻与打卡回执、
 * 授权申请清单与汇总按时段截。外审外包（本人项目 p1、时段 2026-03-01～2026-03-31）对照同权限、不划时段的 p1 项目员工；
 * 授权申请一组因「近 N 天」窗另用以今天为准的时段。真库＋真实接口＋真实授权链，夹具随测试事务回滚。
 */
@SpringBootTest(properties = {
        "spring.datasource.url=${SETTLE_TEST_DB_URL:jdbc:postgresql://127.0.0.1:5432/complex_test}",
        "spring.datasource.username=complex",
        "spring.datasource.password=${COMPLEX_DATABASE_PASSWORD:complex_dev_pwd}"
})
@AutoConfigureMockMvc
@Transactional
class AuditDataWindowOtherDomainsJdbcIntegrationTests {

    static {
        System.setProperty("java.awt.headless", "true");
    }

    /** 四个贴边时刻：时段外、起日 0 点、止日末秒、止日次日 0 点。 */
    private static final String[] EDGES = {"2026-02-28T23:59:59+08:00", "2026-03-01T00:00:00+08:00", "2026-03-31T23:59:59+08:00",
            "2026-04-01T00:00:00+08:00"};
    private static final String[] DAYS = {"2026-02-28", "2026-03-01", "2026-03-31", "2026-04-01"};
    private static final String OUT = "OUT_OF_AUDIT_DATA_WINDOW";
    private static final String[] PERMISSIONS = {"dealer.view", "dealer.order.view", "dealer.return.view",
            "integration.provider_adapter.view", "integration.order_sync.view", "integration.retry.view", "integration.compensation.view",
            "integration.reconciliation.view", "integration.video.view", "media.performance.view", "mdm.violation.view",
            "ticket.transfer.read", "ticket.verify.view", "governance.supervisor_review.view", "staff.attendance.view", "staff.profile.view",
            "access.grant_request.view"};

    @Autowired private MockMvc mockMvc;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private CustomerRepository customers;
    @Autowired private SupervisorReviewRepository reviews;

    private final String s = Long.toString(ThreadLocalRandom.current().nextLong(1_000_000_000L, 10_000_000_000L));
    private int dealers;
    private final String p1 = "adwo_p1_" + s;
    private final String m1 = "adwo_m1_" + s;
    private final String auditor = "usr_adwo_aud_" + s;
    private final String control = "usr_adwo_ctl_" + s;
    private StaffRequestFixture staffs;
    private RequestPostProcessor auditorRequest;
    private RequestPostProcessor controlRequest;

    @BeforeEach
    void setUp() throws Exception {
        jdbc.update("INSERT INTO projects(id,venue_type,name,status,created_at,updated_at) VALUES(?,'complex','外审时段其他域综合体','active',now(),now())", p1);
        jdbc.update("INSERT INTO merchants (id, merchant_name, merchant_type, project_id, status, created_at, updated_at) "
                + "VALUES (?, '外审时段传媒公司', 'media', ?, 'active', now(), now())", m1, p1);
        staffs = new StaffRequestFixture(jdbc);
        auditorRequest = staffs.staff(auditor, "outsourced_vendor", p1, null, PERMISSIONS);
        controlRequest = staffs.staff(control, "staff", p1, null, PERMISSIONS);
        setWindow(auditor, "2026-03-01", "2026-03-31");
    }

    // ---------- 612-R3 经销 ----------

    @Test
    void dealerOrderOverpaymentAndInquiryListsKeepRecordsCreatedInsideWindow() throws Exception {
        Dealer d = dealer();
        String[] orders = new String[4];
        for (int i = 0; i < 4; i++) {
            orders[i] = dealerOrder(d, "o" + i, EDGES[i]);
        }
        String payment = dealerPayment(orders[2], "pay", "2026-04-02T10:00:00+08:00");
        String[] overpayments = new String[4];
        String[] inquiries = new String[4];
        for (int i = 0; i < 4; i++) {
            overpayments[i] = "dop_adwo_" + i + "_" + s;
            jdbc.update("INSERT INTO dealer_order_overpayments (id, order_id, dealer_id, sales_entity_id, payment_id, amount_cent, status, created_at)"
                    + " VALUES (?, ?, ?, ?, ?, 100, 'unconfirmed', CAST(? AS timestamptz))", overpayments[i], orders[2], d.id, d.entity, payment, EDGES[i]);
            inquiries[i] = "diq_adwo_" + i + "_" + s;
            jdbc.update("INSERT INTO dealer_inquiries (id, dealer_id, dealer_contract_id, item_id, quantity, created_at)"
                    + " VALUES (?, ?, ?, ?, 1, CAST(? AS timestamptz))", inquiries[i], d.id, d.contract, d.item, EDGES[i]);
        }
        assertThat(ids(read("/api/v1/dealers/" + d.id + "/orders", auditorRequest), "$.data.items[*].id")).containsExactly(orders[2], orders[1]);
        assertThat(ids(read("/api/v1/dealers/" + d.id + "/overpayments", auditorRequest), "$.data.items[*].id"))
                .containsExactly(overpayments[2], overpayments[1]);
        assertThat(ids(read("/api/v1/dealers/" + d.id + "/inquiries", auditorRequest), "$.data.items[*].id"))
                .containsExactly(inquiries[2], inquiries[1]);
        assertThat(ids(read("/api/v1/dealers/" + d.id + "/orders", controlRequest), "$.data.items[*].id")).hasSize(4);
        assertThat(ids(read("/api/v1/dealers/" + d.id + "/overpayments", controlRequest), "$.data.items[*].id")).hasSize(4);
        assertThat(ids(read("/api/v1/dealers/" + d.id + "/inquiries", controlRequest), "$.data.items[*].id")).hasSize(4);
        // 照常：经销商目录对外审全出。
        assertThat(ids(read("/api/v1/dealers", auditorRequest), "$.data.items[*].id")).contains(d.id);
    }

    @Test
    void dealerOrderChildRecordsFollowTheOrderNotTheirOwnTime() throws Exception {
        // 规矩 54（18DK 控制席判定改动 2）：3 月 31 日的订单、4 月 2 日的付款与退款，时段 3 月，外审看得到；时段外订单的明细与各子清单 403。
        Dealer d = dealer();
        String inside = dealerOrder(d, "in", EDGES[2]);
        String outside = dealerOrder(d, "out", EDGES[3]);
        String payment = dealerPayment(inside, "late", "2026-04-02T10:00:00+08:00");
        String refund = "dref_adwo_" + s;
        jdbc.update("INSERT INTO dealer_order_refunds (id, order_id, payment_id, amount_cent, status, created_at)"
                + " VALUES (?, ?, ?, 100, 'pending_request', CAST('2026-04-02T11:00:00+08:00' AS timestamptz))", refund, inside, payment);
        dealerPayment(outside, "outpay", EDGES[3]);
        assertThat(ids(read("/api/v1/dealers/orders/" + inside + "/payments", auditorRequest), "$.data.items[*].id")).containsExactly(payment);
        assertThat(ids(read("/api/v1/dealers/orders/" + inside + "/refunds", auditorRequest), "$.data.items[*].id")).containsExactly(refund);
        for (String suffix : List.of("", "/lines", "/payments", "/refunds", "/delivery", "/invoices", "/return-sources",
                "/counterparty-confirmations")) {
            read("/api/v1/dealers/orders/" + inside + suffix, auditorRequest);
            outOfWindow("/api/v1/dealers/orders/" + outside + suffix, auditorRequest);
            read("/api/v1/dealers/orders/" + outside + suffix, controlRequest);
        }
    }

    @Test
    void dealerReturnsListByTheirOwnTimeAndTheirChildRecordsFollowTheReturn() throws Exception {
        // 设计 612-R3「退货：清单按 created_at 截，明细 requireCovers」；18DK 控制席判定改动 2「退货单的子记录同理随退货单」。
        Dealer d = dealer();
        String order = dealerOrder(d, "ret", EDGES[2]);
        String inside = dealerReturn(d, order, "in", EDGES[2]);
        String outside = dealerReturn(d, order, "out", EDGES[3]);
        assertThat(ids(read("/api/v1/dealers/orders/" + order + "/returns", auditorRequest), "$.data.items[*].id")).containsExactly(inside);
        assertThat(ids(read("/api/v1/dealers/orders/" + order + "/returns", controlRequest), "$.data.items[*].id")).hasSize(2);
        for (String suffix : List.of("", "/lines", "/financial")) {
            read("/api/v1/dealers/returns/" + inside + suffix, auditorRequest);
            outOfWindow("/api/v1/dealers/returns/" + outside + suffix, auditorRequest);
            read("/api/v1/dealers/returns/" + outside + suffix, controlRequest);
        }
    }

    // ---------- 612-R3 对接 ----------

    @Test
    void integrationOrderSyncsTasksAndDifferencesKeepRecordsCreatedInsideWindow() throws Exception {
        onlyOwnComplexActive();
        String prefix = "adwo_int_" + s + "_";
        for (int i = 0; i < 4; i++) {
            jdbc.update("INSERT INTO integration_order_syncs (id, provider_code, business_type, sync_type, external_business_id, status, amount_cent,"
                    + " currency, provider_payload_json, created_at, updated_at) VALUES (?, 'adwo_provider', 'catering', 'order', ?, 'received', 0, 'CNY',"
                    + " '{}'::jsonb, CAST(? AS timestamptz), CAST(? AS timestamptz))", prefix + "sync" + i, prefix + "ext" + i, EDGES[i], EDGES[i]);
            for (String table : List.of("integration_retry_tasks", "integration_compensation_tasks")) {
            String tag = table.contains("retry") ? "rt" : "ct";
                jdbc.update("INSERT INTO " + table + " (id, provider_code, task_type, business_type, external_business_id, status, retry_count,"
                        + " max_retry_count, payload_json, evidence_attachment_ids, created_at, updated_at) VALUES (?, 'adwo_provider', 'order_sync',"
                        + " 'catering', ?, 'open', 0, 3, '{}'::jsonb, '[]'::jsonb, CAST(? AS timestamptz), CAST(? AS timestamptz))",
                        prefix + tag + i, prefix + "ext" + i, EDGES[i], EDGES[i]);
            }
        }
        String batch = reconciliationBatch(prefix + "batch", "2026-03-01", "2026-03-31");
        for (int i = 0; i < 4; i++) {
            jdbc.update("INSERT INTO integration_reconciliation_differences (id, batch_id, provider_code, business_type, external_business_id,"
                    + " difference_type, internal_amount_cent, provider_amount_cent, difference_amount_cent, status, provider_payload_json,"
                    + " evidence_attachment_ids, created_at, updated_at) VALUES (?, ?, 'adwo_provider', 'catering', ?, 'amount_mismatch', 100, 90, 10,"
                    + " 'open', '{}'::jsonb, '[]'::jsonb, CAST(? AS timestamptz), CAST(? AS timestamptz))",
                    prefix + "diff" + i, batch, prefix + "ext" + i, EDGES[i], EDGES[i]);
        }
        assertThat(mine("/api/v1/integration/order-syncs", prefix)).containsExactly(prefix + "sync2", prefix + "sync1");
        assertThat(mine("/api/v1/integration/order-syncs/unattributed", prefix)).containsExactly(prefix + "sync2", prefix + "sync1");
        assertThat(mine("/api/v1/integration/retry-tasks", prefix))
                .containsExactly(prefix + "rt2", prefix + "rt1");
        assertThat(mine("/api/v1/integration/compensation-tasks", prefix))
                .containsExactly(prefix + "ct2", prefix + "ct1");
        assertThat(mine("/api/v1/integration/reconciliation/differences", prefix)).containsExactly(prefix + "diff2", prefix + "diff1");
    }

    @Test
    void integrationReconciliationBatchesNeedTheWholePeriodInsideWindow() throws Exception {
        onlyOwnComplexActive();
        String prefix = "adwo_rb_" + s + "_";
        String whole = reconciliationBatch(prefix + "whole", "2026-03-01", "2026-03-31");
        reconciliationBatch(prefix + "start", "2026-02-28", "2026-03-30");
        reconciliationBatch(prefix + "end", "2026-03-02", "2026-04-01");
        assertThat(mine("/api/v1/integration/reconciliation/batches", prefix)).containsExactly(whole);
    }

    @Test
    void integrationEventLedgersFollowWindowWhileDeviceLedgerStaysAsIs() throws Exception {
        // 第十八批裁决 77「没有发生日期的资料（规则设置、设备台账、平面图等）照常显示」：设备台账照常；设备事件按记录时刻截。
        onlyOwnComplexActive();
        String prefix = "adwo_led_" + s + "_";
        for (int i = 0; i < 4; i++) {
            for (String type : List.of("device_event", "device")) {
                jdbc.update("INSERT INTO integration_read_ledger (id, ledger_type, provider_code, business_id, status, payload_json, created_at, updated_at)"
                        + " VALUES (?, ?, 'adwo_provider', ?, 'received', '{}'::jsonb, CAST(? AS timestamptz), CAST(? AS timestamptz))",
                        prefix + type + i, type, prefix + type + i, EDGES[i], EDGES[i]);
            }
        }
        assertThat(mine("/api/v1/integration/devices/events", prefix)).containsExactly(prefix + "device_event2", prefix + "device_event1");
        assertThat(mine("/api/v1/integration/devices", prefix)).hasSize(4);
    }

    @Test
    void integrationVideoAnchorsKeepEventTimesInsideWindow() throws Exception {
        onlyOwnComplexActive();
        String prefix = "adwo_va_" + s + "_";
        String point = prefix + "point";
        String approval = prefix + "approval";
        jdbc.update("INSERT INTO integration_video_access_approvals (id, viewer_user_id, point_id, status, approved_by, valid_until)"
                + " VALUES (?, ?, ?, 'approved', ?, CAST('2099-01-01T00:00:00Z' AS timestamptz))", approval, auditor, point, control);
        for (int i = 0; i < 4; i++) {
            jdbc.update("INSERT INTO integration_video_anchors (id, point_id, event_time) VALUES (?, ?, CAST(? AS timestamptz))",
                    prefix + i, point, EDGES[i]);
        }
        assertThat(mine("/api/v1/integration/video-anchors?approval_ref=" + approval, prefix)).containsExactly(prefix + "2", prefix + "1");
    }

    // ---------- 612-R3 演出、终端违规、转赠 ----------

    @Test
    void mediaShowsListByShowDateAndDetailOutsideWindowIsForbidden() throws Exception {
        String[] shows = new String[4];
        for (int i = 0; i < 4; i++) {
            shows[i] = "mps_adwo_" + i + "_" + s;
            jdbc.update("INSERT INTO media_performance_shows (id, show_group_id, project_id, media_merchant_id, show_kind, show_date, created_by)"
                    + " VALUES (?, ?, ?, ?, 'self_hosted', CAST(? AS date), ?)", shows[i], shows[i], p1, m1, DAYS[i], control);
        }
        assertThat(ids(read("/api/v1/settlement/media-shows", auditorRequest), "$.data[*].id")).containsExactly(shows[2], shows[1]);
        assertThat(ids(read("/api/v1/settlement/media-shows", controlRequest), "$.data[*].id")).hasSize(4);
        read("/api/v1/settlement/media-shows/" + shows[1], auditorRequest);
        outOfWindow("/api/v1/settlement/media-shows/" + shows[3], auditorRequest);
        read("/api/v1/settlement/media-shows/" + shows[3], controlRequest);
    }

    @Test
    void mdmViolationsKeepOccurrencesInsideWindow() throws Exception {
        String device = "adwo-dev-" + s;
        jdbc.update("INSERT INTO terminal_devices (id, device_id, device_code, terminal_type, binding_scope, merchant_id, status, created_at, updated_at)"
                + " VALUES (?, ?, ?, 'staff_work_phone', 'project', ?, 'bound', now(), now())", "td_" + device, device, "DC-" + device, m1);
        String[] violations = new String[4];
        for (int i = 0; i < 4; i++) {
            violations[i] = "mdv_adwo_" + i + "_" + s;
            jdbc.update("INSERT INTO mdm_policy_violations (id, device_id, violation_type, detail, occurred_at) VALUES (?, ?, 'other', '外审时段违规',"
                    + " CAST(? AS timestamptz))", violations[i], device, EDGES[i]);
        }
        String url = "/api/v1/terminals/mdm/violations?device_id=" + device;
        assertThat(ids(read(url, auditorRequest), "$.data.items[*].id")).containsExactly(violations[2], violations[1]);
        assertThat(ids(read(url, controlRequest), "$.data.items[*].id")).hasSize(4);
        assertThat(mine("/api/v1/terminals/mdm/violations", "mdv_adwo_")).contains(violations[2], violations[1])
                .doesNotContain(violations[0], violations[3]);
    }

    @Test
    void ticketTransfersAndTicketInstancesKeepRecordsCreatedInsideWindow() throws Exception {
        // 612-R3 转赠；612-R7（18DK 控制席判定改动 4）：票券实例清单按建立时刻截。
        String type = "tt_adwo_" + s;
        jdbc.update("INSERT INTO ticket_types (id, ticket_name, base_calendar_price_mode, status, created_at, updated_at)"
                + " VALUES (?, '外审时段门票', 'fixed', 'active', now(), now())", type);
        String order = "to_adwo_" + s;
        jdbc.update("INSERT INTO ticket_orders (id, order_no, ticket_type_id, quantity, sales_channel, amount_cent, pay_status, issue_status, status,"
                + " created_at, updated_at, merchant_id, bar_id, project_id) VALUES (?, ?, ?, 4, 'web', 8800, 'paid', 'issued', 'created',"
                + " CAST(? AS timestamptz), now(), NULL, NULL, ?)", order, "ADWO-" + order, type, EDGES[0], p1);
        String member = member();
        String prefix = "adwo_ti_" + s + "_";
        for (int i = 0; i < 4; i++) {
            jdbc.update("INSERT INTO ticket_instances (id, ticket_no, order_id, ticket_type_id, seq_in_order, num_people, total_times,"
                    + " status, created_at, updated_at) VALUES (?, ?, ?, ?, ?, 4, 1, 'active', CAST(? AS timestamptz), now())",
                    prefix + "inst" + i, "TN-" + prefix + i, order, type, i + 1, EDGES[i]);
            jdbc.update("INSERT INTO ticket_transfers (id, parent_ticket_id, slot_index, initiator_customer_id, channel, claim_code, status,"
                    + " created_at, updated_at) VALUES (?, ?, ?, ?, 'link', ?, 'pending', CAST(? AS timestamptz), CAST(? AS timestamptz))",
                    prefix + "xfer" + i, prefix + "inst0", i + 1, member, prefix + "code" + i, EDGES[i], EDGES[i]);
        }
        assertThat(mine("/api/v1/ticketing/ticket-transfers", prefix)).containsExactly(prefix + "xfer2", prefix + "xfer1");
        assertThat(mine("/api/v1/ticketing/ticket-instances", prefix)).containsExactly(prefix + "inst2", prefix + "inst1");
        assertThat(mine(controlRequest, "/api/v1/ticketing/ticket-transfers", prefix)).hasSize(4);
        assertThat(mine(controlRequest, "/api/v1/ticketing/ticket-instances", prefix)).hasSize(4);
    }

    // ---------- 612-R4 主管复核 ----------

    @Test
    void supervisorReviewPendingDetailAndChainFollowTheInitiatedTime() throws Exception {
        String prefix = "review_adwo_" + s + "_";
        for (int i = 0; i < 4; i++) {
            jdbc.update("INSERT INTO supervisor_review_decisions (review_id, policy_code, action_type, object_type, object_id, blocked, review_status,"
                    + " required_level, evaluated_at, initiated_by, due_at, initiated_at) VALUES (?, 'adwo_probe', 'adwo_probe', 'adwo_probe', ?, TRUE,"
                    + " 'pending_review', 1, CAST(? AS timestamptz), ?, CAST('2000-01-01T00:00:00Z' AS timestamptz), CAST(? AS timestamptz))",
                    prefix + i, prefix + "obj" + i, EDGES[i], control, EDGES[i]);
        }
        assertThat(ids(read("/api/v1/platform/supervisor-review/pending", auditorRequest), "$.data.items[*].decision.review_id").stream()
                .filter(id -> id.startsWith(prefix)).toList()).containsExactlyInAnyOrder(prefix + "1", prefix + "2");
        assertThat(ids(read("/api/v1/platform/supervisor-review/pending", controlRequest), "$.data.items[*].decision.review_id").stream()
                .filter(id -> id.startsWith(prefix)).toList()).hasSize(4);
        for (String suffix : List.of("", "/chain")) {
            read("/api/v1/platform/supervisor-review/" + prefix + "2" + suffix, auditorRequest);
            outOfWindow("/api/v1/platform/supervisor-review/" + prefix + "3" + suffix, auditorRequest);
            outOfWindow("/api/v1/platform/supervisor-review/" + prefix + "0" + suffix, auditorRequest);
            read("/api/v1/platform/supervisor-review/" + prefix + "0" + suffix, controlRequest);
        }
        // 照常：复核规则与审批时限是配置。
        read("/api/v1/platform/supervisor-review-policies", auditorRequest);
        read("/api/v1/platform/approval-deadlines", auditorRequest);
    }

    @Test
    void supervisorReviewDetailAndChainKeepTheInitiatedTimeAfterTheDecision() throws Exception {
        // 审批办结时 evaluated_at 改写成办结时刻，发起时刻不变：3 月 30 日发起、4 月 2 日批准的，三月时段外审看得到；
        // 2 月 27 日发起、3 月 2 日批准的看不到。
        String inside = decidedReview("in", "2026-03-30T10:00:00+08:00", "2026-04-02T10:00:00+08:00");
        String outside = decidedReview("out", "2026-02-27T10:00:00+08:00", "2026-03-02T10:00:00+08:00");
        for (String suffix : List.of("", "/chain")) {
            read("/api/v1/platform/supervisor-review/" + inside + suffix, auditorRequest);
            outOfWindow("/api/v1/platform/supervisor-review/" + outside + suffix, auditorRequest);
            read("/api/v1/platform/supervisor-review/" + outside + suffix, controlRequest);
        }
    }

    // ---------- 612-R5 员工考勤、派驻、打卡回执与复核明细 ----------

    @Test
    void staffAttendanceDispatchesAndReceiptEventsFollowWindow() throws Exception {
        String employee = employee();
        String[] punches = new String[4];
        String[] dispatches = new String[4];
        String[] events = new String[4];
        for (int i = 0; i < 4; i++) {
            punches[i] = "att_adwo_" + i + "_" + s;
            jdbc.update("INSERT INTO staff_attendance_records (id, user_id, punch_type, punched_at, method, judgement, project_id)"
                    + " VALUES (?, ?, 'check_in', CAST(? AS timestamptz), 'manual', 'no_shift', ?)", punches[i], employee, EDGES[i], p1);
            dispatches[i] = "sdr_adwo_" + i + "_" + s;
            jdbc.update("INSERT INTO staff_dispatch_records (id, user_id, company_id, merchant_id, project_id, start_date, end_date, status)"
                    + " VALUES (?, ?, ?, ?, ?, CAST(? AS date), CAST(? AS date), 'ended')", dispatches[i], employee, p1, m1, p1, DAYS[i], DAYS[i]);
            events[i] = "wpe_adwo_" + i + "_" + s;
            jdbc.update("INSERT INTO staff_work_phone_events (id, submitted_by, device_id, method, payload, user_id, status, received_at)"
                    + " VALUES (?, ?, ?, 'nfc', '{}'::jsonb, ?, 'pending_review', CAST(? AS timestamptz))", events[i], employee, "adwo-phone-" + s,
                    employee, EDGES[i]);
        }
        for (int i = 0; i < 4; i++) {
            String url = "/api/v1/staff/attendance?date=" + DAYS[i];
            List<String> seen = ids(read(url, auditorRequest), "$.data.items[*].id");
            if (i == 1 || i == 2) {
                assertThat(seen).as("考勤日 %s 在时段内", DAYS[i]).containsExactly(punches[i]);
            } else {
                assertThat(seen).as("考勤日 %s 在时段外", DAYS[i]).isEmpty();
            }
            assertThat(ids(read(url, controlRequest), "$.data.items[*].id")).containsExactly(punches[i]);
        }
        String dispatchUrl = "/api/v1/staff/dispatches?user_id=" + employee;
        assertThat(ids(read(dispatchUrl, auditorRequest), "$.data.items[*].id")).containsExactly(dispatches[2], dispatches[1]);
        assertThat(ids(read(dispatchUrl, controlRequest), "$.data.items[*].id")).hasSize(4);
        String receiptUrl = "/api/v1/staff/attendance/receipt-events?user_id=" + employee;
        assertThat(ids(read(receiptUrl, auditorRequest), "$.data[*].id")).containsExactly(events[2], events[1]);
        assertThat(ids(read(receiptUrl, controlRequest), "$.data[*].id")).hasSize(4);
        read("/api/v1/staff/attendance/receipt-events/" + events[1] + "/reviews", auditorRequest);
        outOfWindow("/api/v1/staff/attendance/receipt-events/" + events[3] + "/reviews", auditorRequest);
        read("/api/v1/staff/attendance/receipt-events/" + events[3] + "/reviews", controlRequest);
    }

    // ---------- 612-R6 授权申请清单与汇总 ----------

    @Test
    void grantRequestListAndSummaryKeepRequestsCreatedInsideWindowWithinTheRecentDays() throws Exception {
        // 「近 N 天」窗（授权政策 windowDays＝30）内另划一段以今天为准的时段：起日＝今天往前 10 天，止日＝今天往前 3 天。
        jdbc.update("UPDATE supervisor_review_policies SET enabled = TRUE, parameters = jsonb_set(jsonb_set(parameters, '{windowDays,value}', '30'),"
                + " '{userThreshold,value}', '3') WHERE policy_code = 'access_grant'");
        LocalDate today = LocalDate.now(LocalZone.ID);
        LocalDate from = today.minusDays(10);
        LocalDate to = today.minusDays(3);
        String grantAuditor = "usr_adwo_gaud_" + s;
        RequestPostProcessor grantAuditorRequest = staffs.staff(grantAuditor, "outsourced_vendor", p1, null, "access.grant_request.view");
        setWindow(grantAuditor, from.toString(), to.toString());
        // 挂外审角色、经可跨项目角色（勾了「可以查看全部项目」）持查看码的员工：走内存筛选那一支。
        String crossStaff = "usr_adwo_gcross_" + s;
        RequestPostProcessor crossStaffRequest = staffs.staff(crossStaff, "staff", p1, null, "access.grant_request.view");
        jdbc.update("UPDATE roles SET view_all_projects = TRUE WHERE id = ?", "role_" + crossStaff);
        jdbc.update("INSERT INTO user_roles (user_id, role_id) VALUES (?, 'role_auditor_external')", crossStaff);
        jdbc.update("INSERT INTO audit_data_windows (user_id, data_from, data_to) VALUES (?, ?, ?)", crossStaff,
                java.sql.Date.valueOf(from), java.sql.Date.valueOf(to));
        String target = "usr_adwo_gtarget_" + s;
        staffs.staff(target, "staff", p1, null);
        Instant[] edges = {from.atStartOfDay(LocalZone.ID).toInstant().minusSeconds(1), from.atStartOfDay(LocalZone.ID).toInstant(),
                to.plusDays(1).atStartOfDay(LocalZone.ID).toInstant().minusSeconds(1), to.plusDays(1).atStartOfDay(LocalZone.ID).toInstant()};
        String prefix = "agr_adwo_" + s + "_";
        for (int i = 0; i < 4; i++) {
            jdbc.update("INSERT INTO access_grant_requests (id, request_type, target_user_id, permission_codes, status, reason, requested_by,"
                    + " created_at, updated_at) VALUES (?, 'temporary_permission', ?, 'parking.ops.view', 'pending', '外审时段申请', ?, ?, ?)",
                    prefix + i, target, control, java.sql.Timestamp.from(edges[i]), java.sql.Timestamp.from(edges[i]));
        }
        String list = read("/api/v1/access/grant-requests", grantAuditorRequest);
        assertThat(ids(list, "$.data.items[*].id")).containsExactly(prefix + "2", prefix + "1");
        assertThat(((Number) JsonPath.read(list, "$.data.total")).longValue()).isEqualTo(2L);
        assertThat(mine(crossStaffRequest, "/api/v1/access/grant-requests", prefix)).containsExactly(prefix + "2", prefix + "1");
        assertThat(ids(read("/api/v1/access/grant-requests", controlRequest), "$.data.items[*].id")).hasSize(4);
        // 汇总：时段内只有 2 张，不到频繁阈值 3；不划时段的看得到 4 张，算频繁。
        for (RequestPostProcessor who : List.of(grantAuditorRequest, crossStaffRequest)) {
            assertThat(ids(read("/api/v1/access/grant-requests/summary", who), "$.data.user_anomalies[*].user_id")).doesNotContain(target);
        }
        assertThat(ids(read("/api/v1/access/grant-requests/summary", controlRequest), "$.data.user_anomalies[*].user_id")).contains(target);
    }

    // ---------- helpers ----------

    private record Dealer(String id, String entity, String contract, String warehouse, String item) {
    }

    private Dealer dealer() {
        String id = "dlr" + (++dealers) + "_" + s;
        jdbc.update("INSERT INTO dealers (id, project_id, dealer_name, status) VALUES (?, ?, '外审时段经销商', 'approved')", id, p1);
        String entity = "be_" + id;
        jdbc.update("INSERT INTO business_entities (id, entity_name, entity_role, status, created_at, updated_at)"
                + " VALUES (?, '外审时段销售主体', 'project_company', 'active', now(), now())", entity);
        String warehouse = "wh_" + id;
        jdbc.update("INSERT INTO warehouses (id, project_id, warehouse_type, name, status) VALUES (?, ?, 'main', '外审时段中心仓', 'active')", warehouse, p1);
        String contract = "dc_" + id;
        jdbc.update("INSERT INTO dealer_contracts (id, dealer_id, contract_no, sales_entity_id, central_warehouse_id, valid_from, valid_to)"
                + " VALUES (?, ?, ?, ?, ?, DATE '2026-01-01', DATE '2027-12-31')", contract, id, "DC-" + contract, entity, warehouse);
        String item = "item_" + id;
        jdbc.update("INSERT INTO inventory_items (id, item_name, item_type, unit, status, created_at, updated_at)"
                + " VALUES (?, '外审时段询价酒水', 'drink', '瓶', 'active', now(), now())", item);
        return new Dealer(id, entity, contract, warehouse, item);
    }

    private String dealerOrder(Dealer d, String tag, String createdAt) {
        String id = "do_" + tag + "_" + d.id;
        jdbc.update("INSERT INTO dealer_orders (id, order_no, dealer_id, dealer_contract_id, sales_entity_id, central_warehouse_id, status,"
                + " total_amount_cent, paid_amount_cent, created_at, updated_at) VALUES (?, ?, ?, ?, ?, ?, 'pending_shipment', 10000, 0,"
                + " CAST(? AS timestamptz), CAST(? AS timestamptz))", id, "DO-" + id, d.id, d.contract, d.entity, d.warehouse, createdAt, createdAt);
        return id;
    }

    private String dealerPayment(String order, String tag, String createdAt) {
        String id = "dpay_" + tag + "_" + order;
        jdbc.update("INSERT INTO dealer_order_payments (id, order_id, method, amount_cent, received_at, status, applied_cent, created_at)"
                + " VALUES (?, ?, 'bank_transfer', 10000, CAST(? AS timestamptz), 'verified', 10000, CAST(? AS timestamptz))", id, order, createdAt, createdAt);
        return id;
    }

    private String dealerReturn(Dealer d, String order, String tag, String createdAt) {
        String id = "dret_" + tag + "_" + d.id;
        jdbc.update("INSERT INTO dealer_returns (id, return_no, order_id, dealer_id, sales_entity_id, reason_type, created_at, updated_at)"
                + " VALUES (?, ?, ?, ?, ?, 'quality_issue', CAST(? AS timestamptz), CAST(? AS timestamptz))", id, "DR-" + id, order, d.id, d.entity,
                createdAt, createdAt);
        return id;
    }

    /** 经仓储建单（待审，evaluated_at 取发起时刻），再按同一编号存批准结果（evaluated_at 取办结时刻），同主管复核裁决定案的写法。 */
    private String decidedReview(String tag, String initiatedAt, String decidedAt) {
        String id = "review_adwo_" + tag + "_" + s;
        reviews.saveSupervisorReview(new SupervisorReviewDecisionRecord(id, "adwo_probe", "adwo_probe", "adwo_probe", id + "_obj", true,
                "pending_review", 1, null, null, null, List.of(), OffsetDateTime.parse(initiatedAt).toInstant(), control, null, null));
        reviews.saveSupervisorReview(new SupervisorReviewDecisionRecord(id, "adwo_probe", "adwo_probe", "adwo_probe", id + "_obj", true,
                "approved", 1, 1, "approved", "外审时段复核", List.of(), OffsetDateTime.parse(decidedAt).toInstant(), control, null, null));
        return id;
    }

    /** 第 685 条：归不到综合体的对接记录只给能触及全部启用综合体的账号，这里只留本人项目 p1 启用，单看时段。 */
    private void onlyOwnComplexActive() {
        jdbc.update("UPDATE projects SET status = 'suspended' WHERE status = 'active' AND id <> ?", p1);
    }

    private String reconciliationBatch(String id, String start, String end) {
        jdbc.update("INSERT INTO integration_reconciliation_batches (id, provider_code, business_type, period_start, period_end, status,"
                + " expected_count, actual_count, difference_count, total_difference_cent, created_at, updated_at) VALUES (?, 'adwo_provider',"
                + " 'catering', CAST(? AS date), CAST(? AS date), 'open', 0, 0, 0, 0, now(), now())", id, start, end);
        return id;
    }

    /** 员工账号（档案登记项目与所属公司都是 p1：人事列表按调用者所属公司取档案）。 */
    private String employee() {
        String id = "usr_adwo_emp_" + s;
        staffs.staff(id, "staff", p1, null);
        jdbc.update("INSERT INTO staff_profiles (id, project_id, merchant_id, user_id, name, company_id, registration_status, status, created_at,"
                + " updated_at) VALUES (?, ?, NULL, ?, '外审时段员工', ?, 'approved', 'active', now(), now())", "sp_adwo_" + s, p1, id, p1);
        return id;
    }

    private String member() {
        String id = "c_adwo_" + UUID.randomUUID().toString().replace("-", "");
        String phone = "136" + String.format("%08d", ThreadLocalRandom.current().nextInt(100_000_000));
        Instant t = Instant.parse("2025-01-01T00:00:00Z");
        customers.saveCustomer(new CustomerRecord(id, phone, "136****" + phone.substring(7), "active", null, null, t, t));
        return id;
    }

    private void setWindow(String userId, String from, String to) throws Exception {
        mockMvc.perform(put("/api/v1/access/users/" + userId + "/audit-data-window").with(master())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"idempotency_key\":\"adwo-" + UUID.randomUUID() + "\",\"data_from\":\"" + from + "\",\"data_to\":\"" + to + "\"}"))
                .andExpect(status().isOk());
    }

    private String read(String url, RequestPostProcessor who) throws Exception {
        return mockMvc.perform(get(url).with(who)).andExpect(status().isOk()).andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
    }

    private void outOfWindow(String url, RequestPostProcessor who) throws Exception {
        mockMvc.perform(get(url).with(who))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.detail_code").value(OUT))
                .andExpect(jsonPath("$.message").value("该记录不在划定的数据时段内"));
    }

    /** 全平台清单（不分项目、带条数上限）只比本用例造的那几条。 */
    private List<String> mine(String url, String prefix) throws Exception {
        return mine(auditorRequest, url, prefix);
    }

    private List<String> mine(RequestPostProcessor who, String url, String prefix) throws Exception {
        return ids(read(url, who), "$.data.items[*].id").stream().filter(id -> id.startsWith(prefix)).toList();
    }

    private static List<String> ids(String body, String path) {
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
