package com.complex.platform.contract;

// 文件版本：V0.01

import static org.assertj.core.api.Assertions.assertThat;

import com.complex.platform.analytics.AnalyticsRepository;
import com.complex.platform.common.LocalZone;
import com.complex.platform.finance.MerchantFeeScheduleFixture;
import com.complex.platform.support.ContractProdFlowFixture;
import com.complex.platform.support.InternalPayDayFixtures;
import com.complex.platform.support.WebLoginFixture;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.LocalDate;
import java.time.YearMonth;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.annotation.Transactional;

/**
 * 第 1115 条 1115-R3（BSM:1689 物业费首期末期按实际占用天数折算；PGM:538）：合同里约定的物业费按期出账时同样按天折，租金与车位月租不折。
 * 合同约定月租 1000 元、物业费 200 元、车位月租 300 元，变更、退租走真实接口，到出账日由每日作业的同一方法出账。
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
class ContractPropertyFeeProrationProdHttpTests {

    @DynamicPropertySource
    static void masterPublicKey(DynamicPropertyRegistry registry) {
        WebLoginFixture.masterPublicKey(registry);
    }

    @Autowired private MockMvc mockMvc;
    @Autowired private ObjectMapper json;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private ContractFeePlans feePlans;
    @Autowired private AnalyticsRepository analytics;
    private ContractProdFlowFixture flow;

    @BeforeEach
    void seed() throws Exception {
        flow = new ContractProdFlowFixture(mockMvc, jdbc, json);
        MerchantFeeScheduleFixture.seed(jdbc, flow.project);
        InternalPayDayFixtures.allWorking(jdbc, LocalDate.of(2026, 3, 1), LocalDate.of(2026, 8, 31));
    }

    @Test
    @DisplayName("6 月 15 日退租：6 月物业费只收 15 天，5 月整月，租金车位不折；计划金额随之改、看板重算，再跑一次不多挂")
    void moveOutMonthIsChargedByDays() throws Exception {
        String contract = lease(LocalDate.of(2026, 3, 1), LocalDate.of(2030, 12, 31));
        change(contract, "move_out", Map.of("move_out_date", "2026-06-15"));
        jdbc.update("DELETE FROM analytics_revenue_refresh_dates");

        issue(YearMonth.of(2026, 6));

        assertThat(charged("2026-06", "property_fee")).isEqualTo(10000L);
        assertThat(charged("2026-05", "property_fee")).isEqualTo(20000L);
        assertThat(charged("2026-06", "rent")).isEqualTo(100000L);
        assertThat(charged("2026-06", "parking_monthly")).isEqualTo(30000L);
        assertThat(jdbc.queryForList("SELECT business_date FROM analytics_revenue_refresh_dates", LocalDate.class)).containsExactly(LocalDate.of(2026, 6, 1));
        assertThat(analytics.sumContractRentReceivableByMerchant(LocalDate.of(2026, 6, 1), "merchant").get(flow.merchant)).isEqualByComparingTo("140000");
        issue(YearMonth.of(2026, 6));
        assertThat(jdbc.queryForObject("SELECT count(*) FROM ar_ap_items WHERE merchant_id = ? AND accounting_period = '2026-06'", Integer.class,
                flow.merchant)).isEqualTo(3);
    }

    @Test
    @DisplayName("3 月 20 日生效：3 月物业费只收 12 天，租金照旧收整月")
    void firstMonthIsChargedByDays() throws Exception {
        lease(LocalDate.of(2026, 3, 20), LocalDate.of(2030, 12, 31));

        issue(YearMonth.of(2026, 3));

        assertThat(charged("2026-03", "property_fee")).isEqualTo(7742L);
        assertThat(charged("2026-03", "rent")).isEqualTo(100000L);
    }

    @Test
    @DisplayName("上月计划还没挂就办完面积变更：原合同上月那笔仍按整月挂，之后退租齐单不报上月缺物业费")
    void lastMonthOfTheAmendedContractIsStillChargedInFull() throws Exception {
        LocalDate today = ContractProdFlowFixture.businessDate();
        YearMonth now = YearMonth.from(today);
        String contract = lease(now.minusMonths(1).atDay(1), now.plusMonths(6).atEndOfMonth());
        flow.approveAll(change(contract, "area_change", Map.of("base_rent_cent", 150000L, "deposit_deadline", today.plusMonths(1).toString(),
                "resolved_area_sqm", 120)));
        issue(now);

        assertThat(jdbc.queryForObject("SELECT contract_id || '|' || amount_cent FROM contract_rent_bills WHERE merchant_id = ? AND period = ?"
                + " AND fee_type = 'property_fee' AND ar_ap_item_id IS NOT NULL", String.class, flow.merchant, now.minusMonths(1).toString()))
                .isEqualTo(contract + "|20000");
        flow.moveOut(jdbc.queryForObject("SELECT id FROM contracts WHERE rent_terms->>'parentContractId' = ?", String.class, contract), today);
    }

    private String lease(LocalDate start, LocalDate end) throws Exception {
        String id = flow.draft(Map.of("base_rent_cent", 100000L, "property_fee_cent", 20000L, "parking_monthly_cent", 30000L), start, end, flow.shop("a", 100));
        flow.approveAll(flow.submit(id));
        flow.activate(id);
        return id;
    }

    private String change(String contract, String type, Map<String, Object> payload) throws Exception {
        return flow.post(flow.drafter, "/api/v1/contracts/" + contract + "/changes", Map.of("idempotency_key", flow.key(type), "change_type", type,
                "payload", payload, "final_approver_id", flow.gm, "parallel_lines", flow.parallelLines(), "reason", "调整合同")).path("review_id").asText();
    }

    /** 到该月的下月 3 日出账。 */
    private void issue(YearMonth month) {
        feePlans.issueDue(month.plusMonths(1).atDay(3).atTime(18, 0).atZone(LocalZone.ID).toInstant());
    }

    /** 某月某费目：计划金额与已挂应收一致，返回该金额。 */
    private long charged(String month, String fee) {
        Map<String, Object> row = jdbc.queryForMap("SELECT b.amount_cent AS plan, a.amount_cent AS receivable FROM contract_rent_bills b"
                + " JOIN ar_ap_items a ON a.id = b.ar_ap_item_id WHERE b.merchant_id = ? AND b.period = ? AND b.fee_type = ?", flow.merchant, month, fee);
        assertThat(row.get("plan")).isEqualTo(row.get("receivable"));
        return (Long) row.get("receivable");
    }
}
