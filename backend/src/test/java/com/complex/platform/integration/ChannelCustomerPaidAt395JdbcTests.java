package com.complex.platform.integration;

// 文件版本：V0.02

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.complex.platform.common.api.ApiException;
import com.complex.platform.ticketing.TicketTypeEntitlementRecord;
import com.complex.platform.ticketing.TicketTypeRecord;
import com.complex.platform.ticketing.TicketingRepository;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.temporal.ChronoUnit;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * 第十八批 DH 段第 395 条 E1C-R1（追-71「以后的单存客人付款时间，追溯范围按它判；以前的单没存，仍按收到那天」；
 * 2026-12-02 E1C-Q3 答复「照收照出票，按收到那天算」）：第三方回流门票单把 provider_payload.paid_at 存进
 * ticket_orders.customer_paid_at，不改 paid_at；没带或格式不对照收照出票、该列空；已出过票的单不补写。
 * 真提交（出票链走真实装配），各例以唯一 provider、项目、票种隔离。
 */
@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:postgresql://127.0.0.1:5432/complex_test",
        "spring.datasource.username=complex",
        "spring.datasource.password=${COMPLEX_DATABASE_PASSWORD:complex_dev_pwd}"
})
class ChannelCustomerPaidAt395JdbcTests {

    @Autowired
    private IntegrationService integrationService;
    @Autowired
    private TicketingRepository ticketingRepository;
    @Autowired
    private JdbcTemplate jdbcTemplate;
    @Autowired
    private com.fasterxml.jackson.databind.ObjectMapper json;

    private String suffix;
    private String provider;
    private String ticketTypeId;

    @BeforeEach
    void setUp() {
        com.complex.platform.support.TestSecurityActors.asPlatformAdmin();
        suffix = Long.toString(System.nanoTime());
        provider = "cpa-" + suffix;
        ticketTypeId = "tt_cpa_" + suffix;
        String projectId = "project_cpa_" + suffix;
        String merchantId = "merchant_cpa_" + suffix;
        jdbcTemplate.update("INSERT INTO projects(id,venue_type,name,status,created_at,updated_at) VALUES(?,'complex','付款时间测试综合体','active',now(),now())", projectId);
        jdbcTemplate.update("INSERT INTO merchants(id,merchant_name,merchant_type,status,project_id,created_at,updated_at) VALUES(?,'付款时间履约商户','amusement','active',?,now(),now())", merchantId, projectId);
        jdbcTemplate.update(
                "UPDATE terminal_capability_switches SET enabled = TRUE WHERE capability_code = 'integration.ticket_channel.sync'");
        Instant now = Instant.now();
        ticketingRepository.saveTicketType(new TicketTypeRecord(
                ticketTypeId, "付款时间测试通票", "fixed", 8800L, 8800L, 8800L,
                false, "published", 2, null, now, now, null, 0, null, false, null, TicketTypeRecord.NO_COMBO_DISCOUNT));
        jdbcTemplate.update("""
                INSERT INTO entitlement_templates (id, name, entitlement_type, default_total_times,
                    default_value_cent, status, merchant_id, created_at, updated_at)
                VALUES (?, '入场', 'entry', 1, 0, 'active', ?, now(), now())
                """, "et_cpa_" + suffix, merchantId);
        ticketingRepository.saveTicketTypeEntitlement(new TicketTypeEntitlementRecord(
                "tte_cpa_" + suffix, ticketTypeId, "et_cpa_" + suffix, 1, 1, 8800L, null, 1, 8800L, now, now));
        com.complex.platform.support.TicketSalesContractTestFixtures.approvedPublished(
                jdbcTemplate, json, ticketTypeId, projectId, merchantId);
        jdbcTemplate.update("""
                INSERT INTO integration_provider_adapters (id, provider_code, adapter_type, mode, capabilities,
                    environment, status, webhook_enabled, polling_check_enabled, field_mapping_json,
                    webhook_config_json, polling_config_json, production_ready, created_at, updated_at)
                VALUES (?, ?, 'ticket_channel', 'mock', '["webhook"]'::jsonb, 'mock', 'pending',
                    TRUE, FALSE, '{}'::jsonb, '{}'::jsonb, '{}'::jsonb, FALSE, now(), now())
                """, "adapter_cpa_" + suffix, provider);
        integrationService.saveChannelTicketTypeMap(new IntegrationChannelTicketTypeMapRequest(
                "map-cpa-" + suffix, provider, "meituan", "mt-prod-" + suffix, ticketTypeId, null));
    }

    @AfterEach
    void cleanup() {
        com.complex.platform.support.TestSecurityActors.clear();
        jdbcTemplate.update(
                "UPDATE terminal_capability_switches SET enabled = FALSE WHERE capability_code = 'integration.ticket_channel.sync'");
        jdbcTemplate.update("DELETE FROM integration_retry_tasks WHERE provider_code = ?", provider);
        jdbcTemplate.update("UPDATE integration_provider_adapters SET webhook_enabled=FALSE, polling_check_enabled=FALSE WHERE provider_code=?", provider);
    }

    private IntegrationOrderSyncRequest reflow(String key, String externalId, String product, Object paidAt) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("external_product_id", product);
        payload.put("quantity", 1);
        if (paidAt != null) payload.put("paid_at", paidAt);
        return new IntegrationOrderSyncRequest(
                key, "付款时间", List.of(), provider, "ticket", "order",
                externalId, "received", 8800L, "CNY", "meituan", "mtord-" + externalId, null, payload);
    }

    private Map<String, Object> order(IntegrationOrderSyncRecord sync) {
        return jdbcTemplate.queryForMap("SELECT paid_at, customer_paid_at, issue_status FROM ticket_orders WHERE id = ?",
                sync.providerPayload().get("local_ticket_order_id").toString());
    }

    private static Instant instant(Object value) {
        return value == null ? null : ((Timestamp) value).toInstant();
    }

    @Test
    void customerPaidAtFromPayloadIsStoredWithoutTouchingPaidAt() {
        IntegrationOrderSyncRecord sync = integrationService.createOrderSync(
                reflow("cpa-1-" + suffix, "ext-1-" + suffix, "mt-prod-" + suffix, "2026-11-29T20:15:00+08:00"));
        Map<String, Object> row = order(sync);
        assertThat(row.get("issue_status")).isEqualTo("issued");
        assertThat(instant(row.get("customer_paid_at"))).as("客人在第三方平台付款成功的时刻")
                .isEqualTo(Instant.parse("2026-11-29T12:15:00Z"));
        assertThat(Math.abs(ChronoUnit.HOURS.between(instant(row.get("paid_at")), Instant.now())))
                .as("paid_at 仍为系统收到那一刻").isLessThan(1);
        assertThat(ChronoUnit.HOURS.between(instant(row.get("customer_paid_at")), instant(row.get("paid_at"))))
                .isGreaterThan(24);
    }

    @Test
    void paidAtWithoutZoneIsAcceptedAndLeftEmpty() {
        IntegrationOrderSyncRecord sync = integrationService.createOrderSync(
                reflow("cpa-2-" + suffix, "ext-2-" + suffix, "mt-prod-" + suffix, "2026-11-29 20:15"));
        assertThat(sync.status()).isEqualTo("synced");
        assertThat(order(sync).get("customer_paid_at")).isNull();
        assertThat(sync.providerPayload()).containsEntry("paid_at", "2026-11-29 20:15");
        assertThat(jdbcTemplate.queryForObject(
                "SELECT provider_payload_json->>'paid_at' FROM integration_order_syncs WHERE id = ?", String.class, sync.id()))
                .isEqualTo("2026-11-29 20:15");
    }

    @Test
    void paidAtLaterThanReceiptIsCappedAtReceipt() {
        IntegrationOrderSyncRecord sync = integrationService.createOrderSync(reflow("cpa-3-" + suffix, "ext-3-" + suffix,
                "mt-prod-" + suffix, OffsetDateTime.now().plusMinutes(10).toString()));
        Map<String, Object> row = order(sync);
        assertThat(row.get("customer_paid_at")).isNotNull();
        // 第十八批 DU 段第 513 条 513-R1：付款时刻在确认收款之前先记，按收到那一刻封顶（收到早于 paid_at 写入的那几毫秒）。
        assertThat(instant(row.get("customer_paid_at"))).isBeforeOrEqualTo(instant(row.get("paid_at")))
                .isAfter(instant(row.get("paid_at")).minusSeconds(60));
    }

    @Test
    void missingMappingStillFailsFirstWhenPaidAtGiven() {
        assertThatThrownBy(() -> integrationService.createOrderSync(reflow("cpa-4-" + suffix, "ext-4-" + suffix,
                "mt-prod-unknown-" + suffix, "2026-11-29T20:15:00+08:00")))
                .isInstanceOfSatisfying(ApiException.class,
                        exception -> assertThat(exception.code()).isEqualTo("INTEGRATION_CHANNEL_TICKET_MAP_MISSING"));
        assertThat(jdbcTemplate.queryForObject(
                "SELECT count(*) FROM integration_order_syncs WHERE provider_code = ?", Long.class, provider)).isZero();
    }

    @Test
    void alreadyIssuedOrderIsNotBackfilledByLaterReflow() {
        String externalId = "ext-5-" + suffix;
        IntegrationOrderSyncRecord first = integrationService.createOrderSync(
                reflow("cpa-5a-" + suffix, externalId, "mt-prod-" + suffix, null));
        IntegrationOrderSyncRecord replay = integrationService.createOrderSync(
                reflow("cpa-5b-" + suffix, externalId, "mt-prod-" + suffix, "2026-11-29T20:15:00+08:00"));
        assertThat(replay.id()).isEqualTo(first.id());
        assertThat(order(first).get("customer_paid_at")).isNull();
    }

    @Test
    void absentPaidAtIsAcceptedAndLeftEmpty() {
        IntegrationOrderSyncRecord sync = integrationService.createOrderSync(
                reflow("cpa-6-" + suffix, "ext-6-" + suffix, "mt-prod-" + suffix, null));
        assertThat(sync.status()).isEqualTo("synced");
        Map<String, Object> row = order(sync);
        assertThat(row.get("issue_status")).isEqualTo("issued");
        assertThat(row.get("customer_paid_at")).isNull();
    }
}
