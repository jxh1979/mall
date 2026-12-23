package com.complex.platform.merchantbilling;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.groups.Tuple.tuple;

import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Transactional;

@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:postgresql://127.0.0.1:5432/complex_test",
        "spring.datasource.username=complex",
        "spring.datasource.password=${COMPLEX_DATABASE_PASSWORD:complex_dev_pwd}"
})
@Transactional
class MerchantBillingJdbcIntegrationTests {

    @Autowired
    private JdbcMerchantBillingRepository repository;

    @Autowired
    private JdbcMerchantFeeNotificationRecipientRepository recipientRepository;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Test
    void migrationCreatesMerchantBillingTablesAndSeedsPermissions() {
        assertThat(regclass("merchant_bills")).isEqualTo("merchant_bills");
        assertThat(regclass("merchant_bill_lines")).isEqualTo("merchant_bill_lines");
        assertThat(regclass("merchant_bill_disputes")).isEqualTo("merchant_bill_disputes");
        assertThat(regclass("merchant_bill_dunning_records")).isEqualTo("merchant_bill_dunning_records");
        assertThat(regclass("merchant_fee_notification_recipient"))
                .isEqualTo("merchant_fee_notification_recipient");
        assertThat(currentFlywayVersion()).isEqualTo(com.complex.platform.support.MigrationVersions.latest());

        assertThat(permissionCodes()).contains(
                "merchant.billing.view",
                "merchant.billing.manage",
                "merchant.billing.confirm",
                "merchant.billing.dispute.submit",
                "merchant.billing.dunning.record"
        );
        assertThat(permissionRequiresApproval("merchant.billing.manage")).isTrue();
        assertThat(platformAdminPermissionCodes()).contains(
                "merchant.billing.manage",
                "merchant.billing.confirm",
                "merchant.billing.dispute.submit",
                "merchant.billing.dunning.record"
        );
    }

    @Test
    void saveAndReadMerchantBillDisputesAndDunningRecords() {
        Instant now = Instant.parse("2026-06-14T00:00:00Z");
        repository.saveBill(new MerchantBillRecord(
                "mbill_jdbc",
                "merchant_jdbc",
                "arap_jdbc",
                "MBILL-JDBC-001",
                LocalDate.parse("2026-06-01"),
                LocalDate.parse("2026-06-30"),
                LocalDate.parse("2026-07-05"),
                168800L,
                "CNY",
                "issued",
                0,
                "manual",
                "billing_batch_jdbc",
                List.of(
                        new MerchantBillLineRecord("mbill_line_rent_jdbc", "mbill_jdbc", "rent", "June rent", 128800L, "CNY", now),
                        new MerchantBillLineRecord("mbill_line_cam_jdbc", "mbill_jdbc", "cam", "June CAM", 40000L, "CNY", now)
                ),
                now,
                now
        ));
        repository.saveDispute(new MerchantBillDisputeRecord(
                "mbill_dispute_jdbc",
                "mbill_jdbc",
                "merchant_jdbc",
                "energy_amount_mismatch",
                "Energy reading mismatch",
                "submitted",
                List.of("att_meter_photo"),
                "staff_finance",
                now,
                now
        ));
        repository.saveDunningRecord(new MerchantBillDunningRecord(
                "mbill_dunning_jdbc",
                "mbill_jdbc",
                "merchant_jdbc",
                "wecom",
                "rent_overdue_first_notice",
                "sent",
                Instant.parse("2026-06-16T02:00:00Z"),
                "staff_finance",
                now
        ));

        assertThat(repository.findBillById("mbill_jdbc"))
                .get()
                .extracting(MerchantBillRecord::merchantId, MerchantBillRecord::status, MerchantBillRecord::totalAmountCent)
                .containsExactly("merchant_jdbc", "issued", 168800L);
        assertThat(repository.findBillById("mbill_jdbc").orElseThrow().lines())
                .extracting(MerchantBillLineRecord::feeType, MerchantBillLineRecord::amountCent)
                .containsExactly(tuple("rent", 128800L), tuple("cam", 40000L));
        assertThat(repository.findAllBills())
                .extracting(MerchantBillRecord::id, MerchantBillRecord::billNo)
                .contains(tuple("mbill_jdbc", "MBILL-JDBC-001"));
        assertThat(repository.findDisputesByBillId("mbill_jdbc"))
                .extracting(MerchantBillDisputeRecord::reasonCode, MerchantBillDisputeRecord::evidenceAttachmentIds)
                .contains(tuple("energy_amount_mismatch", List.of("att_meter_photo")));
        assertThat(repository.findDunningRecordsByBillId("mbill_jdbc"))
                .extracting(MerchantBillDunningRecord::dunningChannel, MerchantBillDunningRecord::status)
                .contains(tuple("wecom", "sent"));
    }

    /** 第十八批 EP 段第 595 条 595-R1（BSM:1324「我的账单（该交多少、交了多少、还欠多少）」；裁决 98「不设条数上限、不静默截断」）：账单取全部。 */
    @Test
    void billsAreNotCutOffAtTwoHundred() {
        seedBills("mch_595_a", 205);
        seedBills("mch_595_b", 3);

        assertThat(repository.findBillsByMerchantId("mch_595_a")).hasSize(205)
                .allSatisfy(bill -> assertThat(bill.merchantId()).isEqualTo("mch_595_a"))
                .last().satisfies(oldest -> {
                    assertThat(oldest.id()).isEqualTo("mch_595_a_1");
                    assertThat(oldest.lines()).hasSize(1);
                });
        assertThat(repository.findAllBills()).filteredOn(bill -> bill.merchantId().startsWith("mch_595_")).hasSize(208);
    }

    /** 编号 1 最早；时间固定，每张一行租金。 */
    private void seedBills(String merchantId, int count) {
        jdbcTemplate.update("""
                INSERT INTO merchant_bills (id, merchant_id, ar_ap_item_id, bill_no, bill_period_start, bill_period_end, due_date,
                        total_amount_cent, currency, status, aging_days, source_type, source_id, created_at, updated_at)
                SELECT ? || '_' || n, ?, 'arap_' || ? || '_' || n, 'MB-' || ? || '-' || n, DATE '2026-06-01', DATE '2026-06-30', DATE '2026-07-05',
                       100, 'CNY', 'issued', 0, 'manual', 'batch', TIMESTAMPTZ '2026-06-01 00:00:00+00' + n * interval '1 hour',
                       TIMESTAMPTZ '2026-06-01 00:00:00+00' + n * interval '1 hour'
                  FROM generate_series(1, ?) n""", merchantId, merchantId, merchantId, merchantId, count);
        jdbcTemplate.update("""
                INSERT INTO merchant_bill_lines (id, bill_id, fee_type, description, amount_cent, currency, created_at)
                SELECT 'line_' || id, id, 'rent', '六月租金', 100, 'CNY', created_at FROM merchant_bills WHERE merchant_id = ?""", merchantId);
    }

    @Test
    void upsertFindAndDeactivateMerchantFeeNotificationRecipients() {
        Instant now = Instant.parse("2026-06-14T00:00:00Z");
        MerchantFeeNotificationRecipientRecord rent = recipientRepository.upsertFeeNotificationRecipient(
                new MerchantFeeNotificationRecipientRecord(
                        "mfnr_jdbc_rent",
                        "merchant_jdbc",
                        "rent",
                        "Rent Owner",
                        "15577000001",
                        "active",
                        "staff_finance",
                        now,
                        now,
                        null
                ));
        MerchantFeeNotificationRecipientRecord all = recipientRepository.upsertFeeNotificationRecipient(
                new MerchantFeeNotificationRecipientRecord(
                        "mfnr_jdbc_all",
                        "merchant_jdbc",
                        null,
                        "Default Owner",
                        "15577000002",
                        "active",
                        "staff_finance",
                        now,
                        now,
                        null
                ));

        assertThat(recipientRepository.listFeeNotificationRecipients("merchant_jdbc"))
                .extracting(MerchantFeeNotificationRecipientRecord::id)
                .containsExactly(all.id(), rent.id());
        assertThat(recipientRepository.findActiveFeeNotificationRecipient("merchant_jdbc", "rent"))
                .get()
                .extracting(MerchantFeeNotificationRecipientRecord::recipientPhone)
                .isEqualTo("15577000001");
        assertThat(recipientRepository.findActiveFeeNotificationRecipient("merchant_jdbc", null))
                .get()
                .extracting(MerchantFeeNotificationRecipientRecord::recipientPhone)
                .isEqualTo("15577000002");

        MerchantFeeNotificationRecipientRecord updatedRent = recipientRepository.upsertFeeNotificationRecipient(
                new MerchantFeeNotificationRecipientRecord(
                        "mfnr_jdbc_rent_new_id_ignored",
                        "merchant_jdbc",
                        "rent",
                        "Rent Owner Updated",
                        "15577000003",
                        "active",
                        "staff_finance",
                        now,
                        now.plusSeconds(60),
                        null
                ));
        assertThat(updatedRent.id()).isEqualTo(rent.id());
        assertThat(updatedRent.recipientPhone()).isEqualTo("15577000003");

        MerchantFeeNotificationRecipientRecord inactive =
                recipientRepository.deactivateFeeNotificationRecipient(rent.id()).orElseThrow();
        assertThat(inactive.status()).isEqualTo("inactive");
        assertThat(inactive.deletedAt()).isNotNull();
        assertThat(recipientRepository.findActiveFeeNotificationRecipient("merchant_jdbc", "rent")).isEmpty();
    }

    private String regclass(String tableName) {
        return jdbcTemplate.queryForObject("SELECT to_regclass('public." + tableName + "')::text", String.class);
    }

    private String currentFlywayVersion() {
        return jdbcTemplate.queryForObject("""
                SELECT version
                  FROM flyway_schema_history
                 WHERE success = true
                 ORDER BY installed_rank DESC
                 LIMIT 1
                """, String.class);
    }

    private List<String> permissionCodes() {
        return jdbcTemplate.queryForList("""
                SELECT permission_code
                  FROM permissions
                 ORDER BY permission_code
                """, String.class);
    }

    private boolean permissionRequiresApproval(String permissionCode) {
        Boolean value = jdbcTemplate.queryForObject("""
                SELECT requires_approval
                  FROM permissions
                 WHERE permission_code = ?
                """, Boolean.class, permissionCode);
        return Boolean.TRUE.equals(value);
    }

    private List<String> platformAdminPermissionCodes() {
        return jdbcTemplate.queryForList("""
                SELECT permission_code
                  FROM role_permissions
                 WHERE role_id = 'role_platform_admin'
                 ORDER BY permission_code
                """, String.class);
    }
}
