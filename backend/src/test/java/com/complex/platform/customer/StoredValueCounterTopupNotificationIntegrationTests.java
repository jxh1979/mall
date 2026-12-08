package com.complex.platform.customer;

// 文件版本：V0.01

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.complex.platform.common.crypto.PiiCipher;
import com.complex.platform.support.CustomerTicketPaymentFixture;
import com.complex.platform.support.NotificationSendLogRows;
import com.complex.platform.support.StaffRequestFixture;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.RequestPostProcessor;

/**
 * 第十八批 CT 段第 424 条 424-R3（BSM:1598「涉及客人金额发生变化的通知（储值消费扣款、储值充值到账……）」不在可关闭范围内）：
 * 发卡商户柜台开卡充值成功、业务事务提交后给客人发储值充值到账短信。真库、真实接口、蛇形键；短信在提交后才发，本类不开测试事务，
 * 写法照 StoredValueNotificationIntegrationTest（打开短信开关，结束清理该客人的通知日志并复原开关）。
 */
@SpringBootTest(properties = {
        "spring.datasource.url=${SETTLE_TEST_DB_URL:jdbc:postgresql://127.0.0.1:5432/complex_test}",
        "spring.datasource.username=complex",
        "spring.datasource.password=${COMPLEX_DATABASE_PASSWORD:complex_dev_pwd}"
})
@AutoConfigureMockMvc
class StoredValueCounterTopupNotificationIntegrationTests {

    @Autowired private MockMvc mockMvc;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private ObjectMapper json;
    @Autowired private CustomerRepository customers;
    @Autowired private PiiCipher piiCipher;

    private CustomerTicketPaymentFixture f;

    @BeforeEach
    void seed() {
        setSwitch("sms_notification", true);
        setSwitch("sms.notify.stored_value", true);
        setSwitch("sms.notify.stored_value.topup", true);
        f = new CustomerTicketPaymentFixture(mockMvc, jdbc, json, customers, 0L);
        jdbc.update("INSERT INTO stored_value_merchant_refund_rules (merchant_id, card_issuance_enabled) VALUES (?, TRUE)", f.merchantId);
    }

    @AfterEach
    void tearDown() {
        if (f != null) {
            NotificationSendLogRows.delete(jdbc, NotificationSendLogRows.ids(jdbc, piiCipher, "stored_value", null, f.phone::equals));
        }
        setSwitch("sms_notification", false);
        setSwitch("sms.notify.stored_value", true);
        setSwitch("sms.notify.stored_value.topup", true);
    }

    @Test
    void counterTopupSendsStoredValueTopupSmsToCustomer() throws Exception {
        RequestPostProcessor cashier = new StaffRequestFixture(jdbc).staff("usr_ctn_cash_" + f.suffix, "staff", f.projectId, f.merchantId,
                "customer.stored_value.topup");
        Map<String, Object> body = Map.of("idempotency_key", "ctn-" + f.suffix, "phone", f.phone, "amount_cent", 10000,
                "payment_method", "cash");
        String txnId = CustomerTicketPaymentFixture.read(mockMvc.perform(post("/api/v1/loyalty/stored-value/counter-topup").with(cashier)
                .contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsString(body))).andExpect(status().isOk()), "$.data.id");

        List<String> logs = NotificationSendLogRows.ids(jdbc, piiCipher, "stored_value", StoredValueService.NOTIFICATION_EVENT_TOPUP,
                f.phone::equals);
        assertThat(logs).hasSize(1);
        assertThat(jdbc.queryForMap("SELECT request_id, template_code FROM notification_send_log WHERE id = ?", logs.get(0)))
                .containsEntry("request_id", "svtopup:" + txnId)
                .containsEntry("template_code", "sms.stored_value.topup");
    }

    /**
     * 第十八批裁决 105 A4（BSM:1596「储值充值到账、储值消费扣款等金额变动」、BSM:1598「涉及客人金额发生变化的通知」不可关闭）：柜台开卡充值录错撤销，
     * 直接上级批准、业务事务提交后给客人发「柜台充值撤销扣回」短信，去重键 svtopuprev:{申请号}。修复前没有撤销接口：状态断言红。
     */
    @Test
    void counterTopupReversalSendsAmountChangeSmsToCustomer() throws Exception {
        StaffRequestFixture staffs = new StaffRequestFixture(jdbc);
        String deskId = "usr_ctn_desk_" + f.suffix;
        String bossId = "usr_ctn_boss_" + f.suffix;
        RequestPostProcessor desk = staffs.staff(deskId, "staff", f.projectId, null, "customer.stored_value.topup");
        RequestPostProcessor boss = staffs.staff(bossId, "staff", f.projectId, null, "governance.supervisor_review.approve");
        jdbc.update("INSERT INTO org_hierarchy (user_id, superior_id) VALUES (?, ?)", deskId, bossId);
        String txnId = CustomerTicketPaymentFixture.read(send(desk, "/api/v1/loyalty/stored-value/counter-topup", Map.of("idempotency_key",
                "ctn-rev-" + f.suffix, "phone", f.phone, "amount_cent", 10000, "payment_method", "cash", "project_id", f.projectId))
                .andExpect(status().isOk()), "$.data.id");
        String requestId = CustomerTicketPaymentFixture.read(send(desk, "/api/v1/loyalty/stored-value/counter-topups/" + txnId
                + "/reversal-requests", Map.of("idempotency_key", "ctn-revreq-" + f.suffix, "reason", "金额录错")).andExpect(status().isOk()),
                "$.data.id");
        String reviewId = jdbc.queryForObject("SELECT review_id FROM stored_value_counter_topup_reversal_requests WHERE id = ?", String.class,
                requestId);
        send(boss, "/api/v1/platform/supervisor-review/" + reviewId + "/approve", Map.of("decision", "approved", "comment", "核对属实",
                "idempotency_key", "ctn-revap-" + f.suffix)).andExpect(status().isOk());

        List<String> logs = NotificationSendLogRows.ids(jdbc, piiCipher, "stored_value", "counter_topup_reversal", f.phone::equals);
        assertThat(logs).hasSize(1);
        assertThat(jdbc.queryForMap("SELECT request_id, template_code FROM notification_send_log WHERE id = ?", logs.get(0)))
                .containsEntry("request_id", "svtopuprev:" + requestId)
                .containsEntry("template_code", "sms.stored_value.counter_topup_reversal");
    }

    private org.springframework.test.web.servlet.ResultActions send(RequestPostProcessor who, String path, Map<String, Object> body)
            throws Exception {
        return mockMvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post(path).with(who)
                .contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsString(body)));
    }

    private void setSwitch(String capabilityCode, boolean enabled) {
        jdbc.update("""
                INSERT INTO terminal_capability_switches (
                    id, terminal_type, capability_code, scope_type, scope_id, enabled, reason, created_at, updated_at
                )
                VALUES (?, '*', ?, 'global', 'global', ?, 'stored value notification test switch override', now(), now())
                ON CONFLICT (terminal_type, capability_code, scope_type, scope_id) DO UPDATE SET
                    enabled = EXCLUDED.enabled,
                    reason = EXCLUDED.reason,
                    updated_at = now()
                """, "test_tcs_" + capabilityCode.replace(".", "_"), capabilityCode, enabled);
    }
}
