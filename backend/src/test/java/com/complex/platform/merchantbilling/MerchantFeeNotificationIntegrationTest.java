package com.complex.platform.merchantbilling;

// 文件版本：V0.02

import static org.assertj.core.api.Assertions.assertThat;

import com.complex.platform.contract.ContractRenewalNotificationJob;
import com.complex.platform.merchantbilling.dto.MerchantFeeNotificationRecipientRequest;
import com.complex.platform.merchantbilling.dto.MerchantBillCreateRequest;
import com.complex.platform.merchantbilling.dto.MerchantBillDunningRequest;
import com.complex.platform.merchantbilling.dto.MerchantBillLineRequest;
import com.complex.platform.support.TestSecurityActors;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;

@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:postgresql://127.0.0.1:5432/complex_test",
        "spring.datasource.username=complex",
        "spring.datasource.password=${COMPLEX_DATABASE_PASSWORD:complex_dev_pwd}",
        "spring.task.scheduling.enabled=false"
})
class MerchantFeeNotificationIntegrationTest {

    private static final String PHONE_PREFIX = "15577";

    @Autowired
    private MerchantBillingService merchantBillingService;

    @Autowired
    private MerchantFeeNotificationRecipientService recipientService;

    @Autowired
    private ContractRenewalNotificationJob contractRenewalNotificationJob;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    // V339（P0-A/GAP-07）：merchants.contact_phone 落库必须是 enc:v1: 信封密文（DB CHECK 强制）。
    // 本测试绕过仓库直插，需自己加密后再写。
    @Autowired
    private com.complex.platform.common.crypto.PiiCipher piiCipher;

    @BeforeEach
    void setUp() {
        TestSecurityActors.asPlatformAdmin();
        cleanupData();
        setSwitch("sms_notification", true);
        setSwitch("sms.notify.merchant_fee", true);
        setSwitch("sms.notify.merchant_fee.rent", true);
        setSwitch("sms.notify.merchant_fee.utilities", true);
        setSwitch("sms.notify.merchant_fee.property", true);
        setSwitch("sms.notify.merchant_fee.renewal", true);
        setSwitch("sms.notify.merchant_fee.rent_dunning", true);
    }

    @AfterEach
    void tearDown() {
        cleanupData();
        setSwitch("sms_notification", false);
        setSwitch("sms.notify.merchant_fee", true);
        setSwitch("sms.notify.merchant_fee.rent", true);
        setSwitch("sms.notify.merchant_fee.utilities", true);
        setSwitch("sms.notify.merchant_fee.property", true);
        setSwitch("sms.notify.merchant_fee.renewal", true);
        setSwitch("sms.notify.merchant_fee.rent_dunning", true);
        TestSecurityActors.clear();
    }

    @Test
    void createBillWritesRentNotificationLogWhenSwitchesOn() {
        String prefix = unique("bill");
        String merchantId = prefix + "_merchant";
        String arApItemId = prefix + "_arap";
        String phone = uniquePhone();
        insertMerchant(merchantId, phone);
        insertArApItem(arApItemId, merchantId, 168_800L);

        MerchantBillRecord bill = merchantBillingService.createBill(createBillRequest(
                prefix + "_create",
                merchantId,
                arApItemId,
                168_800L,
                List.of(
                        new MerchantBillLineRequest("rent", "June rent", 128_800L),
                        new MerchantBillLineRequest("cam", "June CAM", 40_000L)
                )
        ));

        assertThat(logCount("rent", phone)).isEqualTo(1);
        assertThat(logValue("rent", phone, "request_id")).isEqualTo("mfbill:" + bill.id() + ":rent");
        assertThat(logValue("rent", phone, "template_code")).isEqualTo("sms.merchant_fee.rent");
        assertThat(logValue("rent", phone, "status")).isEqualTo("sent");
        assertThat(logParam("rent", phone, "bill_id")).isEqualTo(bill.id());
        assertThat(logParam("rent", phone, "merchant_id")).isEqualTo(merchantId);
        assertThat(logParam("rent", phone, "amount_cent")).isEqualTo("128800");
        assertThat(logCount("utilities", phone)).isZero();
        assertThat(logCount("property", phone)).isZero();
    }

    /** 第 1134 条 1134-R1（BSM「凡涉及商户应收应付金额发生变化的事项一律短信通知」；规矩 35 不许漏）：后面又进了 500 家，早建的店照样收到出账短信。 */
    @Test
    void billSmsStillReachesMerchantBehindFiveHundredNewerOnes() {
        String prefix = unique("oldest");
        String merchantId = prefix + "_merchant";
        String arApItemId = prefix + "_arap";
        String phone = uniquePhone();
        insertMerchant(merchantId, phone);
        jdbcTemplate.update("INSERT INTO merchants (id, merchant_name, merchant_type, status, created_at, updated_at)"
                + " SELECT ?::text || no, '后进的店' || no, 'retail', 'active', now(), now() FROM generate_series(1, 500) no", prefix + "_newer_");
        insertArApItem(arApItemId, merchantId, 128_800L);

        merchantBillingService.createBill(createBillRequest(prefix + "_create", merchantId, arApItemId, 128_800L,
                List.of(new MerchantBillLineRequest("rent", "六月租金", 128_800L))));

        assertThat(logCount("rent", phone)).isEqualTo(1);
        assertThat(logValue("rent", phone, "status")).isEqualTo("sent");
    }

    @Test
    void recordDunningWritesMerchantFeeNotificationLog() {
        String prefix = unique("dunning");
        String merchantId = prefix + "_merchant";
        String arApItemId = prefix + "_arap";
        String phone = uniquePhone();
        insertMerchant(merchantId, phone);
        insertArApItem(arApItemId, merchantId, 168_800L);
        MerchantBillRecord bill = merchantBillingService.createBill(createBillRequest(
                prefix + "_create",
                merchantId,
                arApItemId,
                168_800L,
                List.of(
                        new MerchantBillLineRequest("rent", "June rent", 128_800L),
                        new MerchantBillLineRequest("cam", "June CAM", 40_000L)
                )
        ));

        MerchantBillDunningRecord dunning = merchantBillingService.recordDunning(
                bill.id(),
                new MerchantBillDunningRequest(
                        prefix + "_dunning",
                        "first reminder",
                        "sms",
                        "rent_overdue_first_notice",
                        "sent",
                        Instant.parse("2026-06-29T02:00:00Z"),
                        "staff_finance"
                ));

        String requestId = "mfdun:" + dunning.id() + ":rent";
        assertThat(logCountByRequestId(requestId)).isEqualTo(1);
        assertThat(logValueByRequestId(requestId, "domain")).isEqualTo("merchant_fee");
        assertThat(logValueByRequestId(requestId, "event_key")).isEqualTo("rent_dunning");
        assertThat(logValueByRequestId(requestId, "recipient")).isEqualTo(phone);
        assertThat(logValueByRequestId(requestId, "template_code")).isEqualTo("sms.merchant_fee.rent_dunning");
        assertThat(logValueByRequestId(requestId, "status")).isEqualTo("sent");
        assertThat(logParamByRequestId(requestId, "dunning_id")).isEqualTo(dunning.id());
        assertThat(logParamByRequestId(requestId, "dunning_channel")).isEqualTo("sms");
    }

    @Test
    void renewalScanWritesMerchantFeeRenewalNotificationLog() {
        LocalDate asOf = LocalDate.parse("2026-06-29");
        LocalDate expiryDate = asOf.plusDays(10);
        String prefix = unique("renewal");
        String merchantId = prefix + "_merchant";
        String contractId = prefix + "_contract";
        String phone = uniquePhone();
        insertMerchant(merchantId, phone);
        insertEffectiveContract(contractId, merchantId, LocalDate.parse("2026-01-01"), expiryDate);

        contractRenewalNotificationJob.runOnce(asOf);

        String requestId = "mfrenewal:" + contractId + ":" + expiryDate;
        assertThat(logCountByRequestId(requestId)).isEqualTo(1);
        assertThat(logValueByRequestId(requestId, "domain")).isEqualTo("merchant_fee");
        assertThat(logValueByRequestId(requestId, "event_key")).isEqualTo("renewal");
        assertThat(logValueByRequestId(requestId, "recipient")).isEqualTo(phone);
        assertThat(logValueByRequestId(requestId, "template_code")).isEqualTo("sms.merchant_fee.renewal");
        assertThat(logValueByRequestId(requestId, "status")).isEqualTo("sent");
        assertThat(logParamByRequestId(requestId, "contract_id")).isEqualTo(contractId);
        assertThat(logParamByRequestId(requestId, "expiry_date")).isEqualTo(expiryDate.toString());
        assertThat(logParamByRequestId(requestId, "days_to_expiry")).isEqualTo("10");

        contractRenewalNotificationJob.runOnce(asOf.plusDays(1));

        assertThat(logCountByRequestId(requestId)).isEqualTo(1);
    }

    /**
     * OBS-13-04（BSM 第 1598 行「涉及商户应收应付金额发生变化的通知」不在可关闭范围内；BSM 第 1597 行异议期适用于房租、水电、物业等
     * 非积分类商户账单）：总开关、商户费用域开关、房租事件开关全关，房租账单照发。
     */
    @Test
    void createBillStillSendsRentBillWhenMainDomainAndEventSwitchesAllOff() {
        setSwitch("sms_notification", false);
        setSwitch("sms.notify.merchant_fee", false);
        setSwitch("sms.notify.merchant_fee.rent", false);
        String prefix = unique("off");
        String merchantId = prefix + "_merchant";
        String arApItemId = prefix + "_arap";
        String phone = uniquePhone();
        insertMerchant(merchantId, phone);
        insertArApItem(arApItemId, merchantId, 128_800L);

        merchantBillingService.createBill(createBillRequest(
                prefix + "_create",
                merchantId,
                arApItemId,
                128_800L,
                List.of(new MerchantBillLineRequest("rent", "June rent", 128_800L))
        ));

        assertThat(logCount("rent", phone)).isEqualTo(1);
        assertThat(logValue("rent", phone, "status")).isEqualTo("sent");
    }

    /**
     * OBS-13-04：催缴不改变应收应付金额，属 BSM 第 1598 行首句「管理员可在后台自行决定哪些提醒发短信」——催缴用独立事件键 rent_dunning，
     * 关掉只跳过催缴，同一账单的出单通知照发；收件人仍按房租费用事件配置的指定接收人。
     */
    @Test
    void dunningSwitchOffSkipsOnlyDunningAndKeepsRentRecipient() {
        setSwitch("sms.notify.merchant_fee.rent_dunning", false);
        String prefix = unique("dunoff");
        String merchantId = prefix + "_merchant";
        String arApItemId = prefix + "_arap";
        String exactPhone = uniquePhone();
        insertMerchant(merchantId, uniquePhone());
        insertArApItem(arApItemId, merchantId, 128_800L);
        recipientService.upsert(new MerchantFeeNotificationRecipientRequest(
                merchantId, "rent", "费用接收人", exactPhone, "staff_finance"));
        MerchantBillRecord bill = merchantBillingService.createBill(createBillRequest(
                prefix + "_create", merchantId, arApItemId, 128_800L,
                List.of(new MerchantBillLineRequest("rent", "June rent", 128_800L))));

        MerchantBillDunningRecord dunning = merchantBillingService.recordDunning(bill.id(), new MerchantBillDunningRequest(
                prefix + "_dunning", "first reminder", "sms", "rent_overdue_first_notice", "sent",
                Instant.parse("2026-06-29T02:00:00Z"), "staff_finance"));

        assertThat(logValueByRequestId("mfbill:" + bill.id() + ":rent", "status")).isEqualTo("sent");
        String dunningRequest = "mfdun:" + dunning.id() + ":rent";
        assertThat(logValueByRequestId(dunningRequest, "event_key")).isEqualTo("rent_dunning");
        assertThat(logValueByRequestId(dunningRequest, "recipient")).isEqualTo(exactPhone);
        assertThat(logValueByRequestId(dunningRequest, "status")).isEqualTo("skipped_switch_off");
        assertThat(logValueByRequestId(dunningRequest, "reason")).isEqualTo("switch_off:sms.notify.merchant_fee.rent_dunning");
    }

    @Test
    void billNotificationUsesExactConfiguredRecipient() {
        String prefix = unique("exact");
        String merchantId = prefix + "_merchant";
        String arApItemId = prefix + "_arap";
        String primaryPhone = uniquePhone();
        String exactPhone = uniquePhone();
        insertMerchant(merchantId, primaryPhone);
        insertArApItem(arApItemId, merchantId, 128_800L);
        recipientService.upsert(new MerchantFeeNotificationRecipientRequest(
                merchantId, "rent", "费用接收人", exactPhone, "staff_finance"));

        MerchantBillRecord bill = merchantBillingService.createBill(createBillRequest(
                prefix + "_create",
                merchantId,
                arApItemId,
                128_800L,
                List.of(new MerchantBillLineRequest("rent", "June rent", 128_800L))
        ));

        String requestId = "mfbill:" + bill.id() + ":rent";
        assertThat(logValueByRequestId(requestId, "recipient")).isEqualTo(exactPhone);
        assertThat(logCount("rent", primaryPhone)).isZero();
    }

    @Test
    void merchantDefaultRecipientCoversAllBillFeeEventsAndRenewal() {
        LocalDate asOf = LocalDate.parse("2026-06-29");
        LocalDate expiryDate = asOf.plusDays(10);
        String prefix = unique("default");
        String merchantId = prefix + "_merchant";
        String arApItemId = prefix + "_arap";
        String contractId = prefix + "_contract";
        String primaryPhone = uniquePhone();
        String defaultPhone = uniquePhone();
        insertMerchant(merchantId, primaryPhone);
        insertArApItem(arApItemId, merchantId, 600L);
        insertEffectiveContract(contractId, merchantId, LocalDate.parse("2026-01-01"), expiryDate);
        recipientService.upsert(new MerchantFeeNotificationRecipientRequest(
                merchantId, null, "费用接收人", defaultPhone, "staff_finance"));

        merchantBillingService.createBill(createBillRequest(
                prefix + "_create",
                merchantId,
                arApItemId,
                600L,
                List.of(
                        new MerchantBillLineRequest("rent", "June rent", 100L),
                        new MerchantBillLineRequest("energy_fee", "June utilities", 200L),
                        new MerchantBillLineRequest("property_fee", "June property", 300L)
                )
        ));
        contractRenewalNotificationJob.runOnce(asOf);

        assertThat(logCount("rent", defaultPhone)).isEqualTo(1);
        assertThat(logCount("utilities", defaultPhone)).isEqualTo(1);
        assertThat(logCount("property", defaultPhone)).isEqualTo(1);
        assertThat(logValueByRequestId("mfrenewal:" + contractId + ":" + expiryDate, "recipient"))
                .isEqualTo(defaultPhone);
        assertThat(logCount("rent", primaryPhone)).isZero();
        assertThat(logCount("utilities", primaryPhone)).isZero();
        assertThat(logCount("property", primaryPhone)).isZero();
    }

    @Test
    void deactivatedRecipientFallsBackToMerchantPrimaryContact() {
        String prefix = unique("inactive");
        String merchantId = prefix + "_merchant";
        String arApItemId = prefix + "_arap";
        String primaryPhone = uniquePhone();
        String configuredPhone = uniquePhone();
        insertMerchant(merchantId, primaryPhone);
        insertArApItem(arApItemId, merchantId, 128_800L);
        MerchantFeeNotificationRecipientRecord recipient = recipientService.upsert(
                new MerchantFeeNotificationRecipientRequest(
                        merchantId, "rent", "费用接收人", configuredPhone, "staff_finance"));
        recipientService.deactivate(recipient.id());

        MerchantBillRecord bill = merchantBillingService.createBill(createBillRequest(
                prefix + "_create",
                merchantId,
                arApItemId,
                128_800L,
                List.of(new MerchantBillLineRequest("rent", "June rent", 128_800L))
        ));

        String requestId = "mfbill:" + bill.id() + ":rent";
        assertThat(logValueByRequestId(requestId, "recipient")).isEqualTo(primaryPhone);
        assertThat(logCount("rent", configuredPhone)).isZero();
    }

    private MerchantBillCreateRequest createBillRequest(
            String idempotencyKey,
            String merchantId,
            String arApItemId,
            long totalAmountCent,
            List<MerchantBillLineRequest> lines
    ) {
        return new MerchantBillCreateRequest(
                idempotencyKey,
                "issue bill",
                merchantId,
                arApItemId,
                LocalDate.parse("2026-06-01"),
                LocalDate.parse("2026-06-30"),
                LocalDate.parse("2026-07-05"),
                totalAmountCent,
                "manual",
                idempotencyKey + "_batch",
                lines
        );
    }

    private void insertMerchant(String merchantId, String phone) {
        jdbcTemplate.update("""
                INSERT INTO merchants (
                    id, merchant_name, merchant_type, business_entity_id, contract_entity_id,
                    settlement_entity_id, contact_name, contact_phone, status, created_at, updated_at
                )
                VALUES (?, ?, 'retail', NULL, NULL, NULL, '账单联系人', ?, 'active', now(), now())
                ON CONFLICT (id) DO UPDATE SET
                    merchant_name = EXCLUDED.merchant_name,
                    contact_name = EXCLUDED.contact_name,
                    contact_phone = EXCLUDED.contact_phone,
                    status = EXCLUDED.status,
                    updated_at = now()
                """, merchantId, "账单通知商户" + (merchantId.hashCode() & 0xffffffffL), piiCipher.encrypt(phone));
    }

    private void insertArApItem(String id, String merchantId, long amountCent) {
        jdbcTemplate.update("""
                INSERT INTO ar_ap_items (
                    id, item_no, direction, counterparty_id, source_type, source_id,
                    amount_cent, paid_amount_cent, unpaid_amount_cent, currency,
                    due_date, accounting_period, status, created_at, updated_at, merchant_id
                )
                VALUES (?, ?, 'receivable', ?, 'manual', ?, ?, 0, ?, 'CNY',
                        DATE '2026-07-05', '2026-06', 'pending_collection', now(), now(), ?)
                ON CONFLICT (id) DO UPDATE SET
                    counterparty_id = EXCLUDED.counterparty_id,
                    source_type = EXCLUDED.source_type,
                    source_id = EXCLUDED.source_id,
                    amount_cent = EXCLUDED.amount_cent,
                    paid_amount_cent = EXCLUDED.paid_amount_cent,
                    unpaid_amount_cent = EXCLUDED.unpaid_amount_cent,
                    due_date = EXCLUDED.due_date,
                    accounting_period = EXCLUDED.accounting_period,
                    status = EXCLUDED.status,
                    merchant_id = EXCLUDED.merchant_id,
                    updated_at = now()
                """, id, "ARAP-" + id, merchantId, id, amountCent, amountCent, merchantId);
    }

    private void insertEffectiveContract(
            String contractId,
            String merchantId,
            LocalDate effectiveDate,
            LocalDate expiryDate
    ) {
        jdbcTemplate.update("""
                INSERT INTO contracts (
                    id, merchant_id, contract_subject_id, operation_subject_id, settlement_subject_id,
                    effective_date, expiry_date, rent_terms, commission_mode, energy_fee_basis, deposit_cent,
                    penalty_terms, settlement_rules, snapshot, shareholder_ratio_for_report, attachment_ids,
                    lifecycle_status, project_id, terminated_at, termination_reason, renewed_from_contract_id,
                    created_at, updated_at
                )
                VALUES (
                    ?, ?, ?, NULL, ?, ?, ?, '{}'::jsonb, NULL, 'none', NULL,
                    '{}'::jsonb, '[]'::jsonb, NULL, NULL, '[]'::jsonb,
                    'effective', ?, NULL, NULL, NULL, now(), now()
                )
                ON CONFLICT (id) DO UPDATE SET
                    merchant_id = EXCLUDED.merchant_id,
                    effective_date = EXCLUDED.effective_date,
                    expiry_date = EXCLUDED.expiry_date,
                    lifecycle_status = EXCLUDED.lifecycle_status,
                    project_id = EXCLUDED.project_id,
                    updated_at = now()
                """, contractId, merchantId, contractId + "_subject", contractId + "_settlement",
                effectiveDate, expiryDate, contractId + "_project");
    }

    private void setSwitch(String capabilityCode, boolean enabled) {
        jdbcTemplate.update("""
                INSERT INTO terminal_capability_switches (
                    id, terminal_type, capability_code, scope_type, scope_id, enabled, reason, created_at, updated_at
                )
                VALUES (?, '*', ?, 'global', 'global', ?, 'merchant fee notification test switch override', now(), now())
                ON CONFLICT (terminal_type, capability_code, scope_type, scope_id) DO UPDATE SET
                    enabled = EXCLUDED.enabled,
                    reason = EXCLUDED.reason,
                    updated_at = now()
                """, idFor(capabilityCode), capabilityCode, enabled);
    }

    private void cleanupData() {
        jdbcTemplate.update("""
                DELETE FROM idempotency_records
                 WHERE idempotency_key LIKE 'mf_notif_%'
                    OR idempotency_key LIKE 'mfbill:mbill_mf_notif_%'
                    OR idempotency_key LIKE 'mfdun:mbill_dunning_mf_notif_%'
                    OR idempotency_key LIKE 'mfrenewal:mf_notif_%'
                """);
        // 收件人手机号落密文（V547）：取出解密后按测试手机号前缀筛。
        com.complex.platform.support.NotificationSendLogRows.delete(jdbcTemplate, com.complex.platform.support.NotificationSendLogRows.ids(
                jdbcTemplate, piiCipher, "merchant_fee", null, r -> r.startsWith(PHONE_PREFIX)));
        jdbcTemplate.update("""
                DELETE FROM merchant_bill_dunning_records
                 WHERE merchant_id LIKE 'mf_notif_%'
                    OR bill_id IN (
                        SELECT id FROM merchant_bills WHERE merchant_id LIKE 'mf_notif_%'
                    )
                """);
        jdbcTemplate.update("""
                DELETE FROM merchant_bill_disputes
                 WHERE merchant_id LIKE 'mf_notif_%'
                    OR bill_id IN (
                        SELECT id FROM merchant_bills WHERE merchant_id LIKE 'mf_notif_%'
                    )
                """);
        jdbcTemplate.update("DELETE FROM merchant_bills WHERE merchant_id LIKE 'mf_notif_%'");
        jdbcTemplate.update("""
                DELETE FROM contract_approvals
                 WHERE contract_id IN (SELECT id FROM contracts WHERE merchant_id LIKE 'mf_notif_%')
                """);
        jdbcTemplate.update("""
                DELETE FROM contract_changes
                 WHERE contract_id IN (SELECT id FROM contracts WHERE merchant_id LIKE 'mf_notif_%')
                """);
        jdbcTemplate.update("""
                DELETE FROM contract_settlements
                 WHERE contract_id IN (SELECT id FROM contracts WHERE merchant_id LIKE 'mf_notif_%')
                """);
        jdbcTemplate.update("""
                DELETE FROM merchant_fee_notification_recipient
                 WHERE merchant_id LIKE 'mf_notif_%'
                    OR recipient_phone LIKE ?
                """, PHONE_PREFIX + "%");
        jdbcTemplate.update("""
                DELETE FROM contract_rent_bills
                 WHERE contract_id IN (SELECT id FROM contracts WHERE merchant_id LIKE 'mf_notif_%')
                """);
        jdbcTemplate.update("""
                DELETE FROM contract_spaces
                 WHERE contract_id IN (SELECT id FROM contracts WHERE merchant_id LIKE 'mf_notif_%')
                """);
        jdbcTemplate.update("DELETE FROM contracts WHERE merchant_id LIKE 'mf_notif_%'");
        jdbcTemplate.update("DELETE FROM merchants WHERE id LIKE 'mf_notif_%'");
    }

    private String idFor(String capabilityCode) {
        return "test_tcs_" + capabilityCode.replace(".", "_");
    }

    private int logCount(String event, String recipient) {
        return logIds(event, recipient).size();
    }

    private int logCountByRequestId(String requestId) {
        Integer count = jdbcTemplate.queryForObject("""
                SELECT count(*)
                  FROM notification_send_log
                 WHERE request_id = ?
                """, Integer.class, requestId);
        return count == null ? 0 : count;
    }

    private String logValue(String event, String recipient, String column) {
        return jdbcTemplate.queryForObject("SELECT %s FROM notification_send_log WHERE id = ?".formatted(column), String.class,
                logIds(event, recipient).getFirst());
    }

    private String logValueByRequestId(String requestId, String column) {
        String value = jdbcTemplate.queryForObject("""
                SELECT %s
                  FROM notification_send_log
                 WHERE request_id = ?
                 LIMIT 1
                """.formatted(column), String.class, requestId);
        return "recipient".equals(column) ? piiCipher.decrypt(value) : value; // 收件人手机号落密文（V547）
    }

    private String logParam(String event, String recipient, String key) {
        return jdbcTemplate.queryForObject("SELECT params ->> ? FROM notification_send_log WHERE id = ?", String.class, key,
                logIds(event, recipient).getFirst());
    }

    /** 收件人手机号落密文（V547），按明文筛行须解密后比。 */
    private java.util.List<String> logIds(String event, String recipient) {
        return com.complex.platform.support.NotificationSendLogRows.ids(jdbcTemplate, piiCipher, "merchant_fee", event, recipient::equals);
    }

    private String logParamByRequestId(String requestId, String key) {
        return jdbcTemplate.queryForObject("""
                SELECT params ->> ?
                  FROM notification_send_log
                 WHERE request_id = ?
                 LIMIT 1
                """, String.class, key, requestId);
    }

    private String unique(String label) {
        return "mf_notif_" + label + "_" + UUID.randomUUID().toString().replace("-", "").substring(0, 8);
    }

    private String uniquePhone() {
        String digits = UUID.randomUUID().toString().replaceAll("\\D", "");
        while (digits.length() < 6) {
            digits += "0";
        }
        return PHONE_PREFIX + digits.substring(0, 6);
    }
}
