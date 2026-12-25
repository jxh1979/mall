package com.complex.platform.contract;

// 文件版本：V0.03

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

import com.complex.platform.common.LocalZone;
import com.complex.platform.finance.MerchantFeeScheduleFixture;
import com.complex.platform.merchantbilling.MerchantAmountChangeNotifier;
import com.complex.platform.support.ContractProdFlowFixture;
import com.complex.platform.support.WebLoginFixture;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.LocalDate;
import java.time.YearMonth;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.annotation.Transactional;

/**
 * 第 797 条：退租结算办结后，退租月之后的租金、物业费与车位月租不再出账。变更、退租、审批与商户费用总表都走真实接口，
 * 到出账日由每日作业的同一方法出账。生效与变更按当天落账，故账期取当月起的相对月份。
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
class ContractExitVoidsLaterFeesProdHttpTests {

    @DynamicPropertySource
    static void masterPublicKey(DynamicPropertyRegistry registry) {
        WebLoginFixture.masterPublicKey(registry);
    }

    @Autowired private MockMvc mockMvc;
    @Autowired private ObjectMapper json;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private ContractFeePlans feePlans;
    /** 本类回滚，提交后才发的短信发不出去，只核交给通知器的内容。 */
    @MockitoSpyBean private MerchantAmountChangeNotifier notifier;

    private final LocalDate day = ContractProdFlowFixture.businessDate();
    private final YearMonth exit = YearMonth.from(day);
    private final LocalDate expiry = exit.plusMonths(5).atEndOfMonth();
    private ContractProdFlowFixture flow;

    @BeforeEach
    void seed() throws Exception {
        flow = new ContractProdFlowFixture(mockMvc, jdbc, json);
        MerchantFeeScheduleFixture.seed(jdbc, flow.project);
    }

    @Test
    void parkingLeftOnTheAmendedContractStopsAfterTheReplacementMovesOut() throws Exception {
        String original = lease("a");
        change(original, "area_change", Map.of("base_rent_cent", 150000L, "deposit_deadline", day.plusMonths(1).toString(),
                "resolved_area_sqm", 50));
        String current = jdbc.queryForObject("SELECT id FROM contracts WHERE rent_terms->>'parentContractId'=?", String.class, original);
        issue(exit);
        assertThat(billed(exit)).containsExactlyInAnyOrder(original + "|parking_monthly", current + "|property_fee", current + "|rent");

        flow.moveOut(current, day);
        issue(exit.plusMonths(1));
        issue(exit.plusMonths(2));

        assertThat(billed(exit.plusMonths(1))).as("退租后的月份不再出账").isEmpty();
        assertThat(billed(exit.plusMonths(2))).isEmpty();
        assertThat(billed(exit)).as("退租当月照旧").hasSize(3);
        assertThat(statementPlanMonths()).as("商户费用总表").isNotEmpty().containsOnly(exit.toString());
        verify(notifier, never().description("只作废计划、没有红冲的不发调整短信"))
                .notifyAfterCommit(any(), eq("adjustment"), anyLong(), any(), any(), any(), any(), any());
    }

    @Test
    void feesIssuedWhileTheFinalApprovalWasPendingAreReversed() throws Exception {
        String contract = lease("a");
        issue(exit);
        String review = flow.post(flow.drafter, "/api/v1/contracts/" + contract + "/changes", Map.of("idempotency_key", flow.key("exit"),
                "change_type", "early_termination", "payload", Map.of("move_out_date", day.toString()), "final_approver_id", flow.gm,
                "parallel_lines", flow.parallelLines(), "reason", "提前退租")).path("review_id").asText();
        flow.post(flow.drafter, "/api/v1/contracts/settlements/" + jdbc.queryForObject("SELECT id FROM contract_settlements WHERE contract_id=?",
                String.class, contract) + "/documents-check", Map.of("idempotency_key", flow.key("docs")));
        issue(exit.plusMonths(1));
        assertThat(billed(exit.plusMonths(1))).as("终审拖过出账日，次月租金、车位已挂账；物业费按天算，退租日以后没有天数，不挂")
                .containsExactlyInAnyOrder(contract + "|rent", contract + "|parking_monthly");

        flow.approveAll(review);

        assertThat(statementPlanMonths()).as("商户专区不再列以后月份的「计划中」").containsOnly(exit.toString());
        assertThat(receivable(exit.plusMonths(1))).as("退租月之后已挂的全部冲回").isZero();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM ar_ap_items WHERE merchant_id=? AND accounting_period=? AND status='reversed'",
                Integer.class, flow.merchant, exit.plusMonths(1).toString())).isEqualTo(2);
        assertThat(billed(exit.plusMonths(1))).isEmpty();
        assertThat(billed(exit)).as("退租当月不动").hasSize(3);
        assertThat(receivable(exit)).isEqualTo(150000L);
        verify(notifier).notifyAfterCommit(eq(flow.merchant), eq("adjustment"), eq(130000L),
                eq("退租结算办结，冲回 " + exit.plusMonths(1) + " 合同租金、车位月租，不用再付"), isNull(), any(LocalDate.class),
                eq(flow.project), eq("contract-exit:" + contract));
    }

    @Test
    void aRenewedLeaseOfTheSameMerchantKeepsItsPlans() throws Exception {
        String leaving = lease("a");
        String staying = lease("b");
        LocalDate renewed = exit.plusMonths(8).atEndOfMonth();
        change(staying, "renewal", Map.of("base_rent_cent", 120000L, "new_expiry_date", renewed.toString(),
                "deposit_deadline", day.plusMonths(1).toString()));
        issue(exit);

        flow.moveOut(leaving, day);
        issue(exit.plusMonths(1));

        assertThat(openPlans(leaving)).isZero();
        assertThat(billed(exit.plusMonths(1))).containsExactlyInAnyOrder(
                staying + "|parking_monthly", staying + "|property_fee", staying + "|rent");
        assertThat(openPlans(staying)).as("到续租后的到期月").isEqualTo(3 * 7);
    }

    /** 第 817 条：看板把固定费用记在账期首日，补排已过去的账期要登记该日重算。 */
    @Test
    void plansOfPastPeriodsAskTheDashboardToRecount() throws Exception {
        LocalDate past = exit.minusMonths(1).atDay(1);
        jdbc.update("DELETE FROM analytics_revenue_refresh_dates");

        lease("a", past);

        assertThat(jdbc.queryForList("SELECT business_date FROM analytics_revenue_refresh_dates", LocalDate.class))
                .contains(past).doesNotContain(exit.plusMonths(1).atDay(1));
    }

    private String lease(String tag) throws Exception {
        return lease(tag, exit.atDay(1));
    }

    /** 月租 1000 元、物业费 200 元、车位月租 300 元，自起租月起到六个月后的月底。 */
    private String lease(String tag, LocalDate start) throws Exception {
        String id = flow.draft(Map.of("base_rent_cent", 100000L, "property_fee_cent", 20000L, "parking_monthly_cent", 30000L),
                start, expiry, flow.shop(tag, 50));
        flow.approveAll(flow.submit(id));
        flow.activate(id);
        return id;
    }

    private void change(String id, String type, Map<String, Object> payload) throws Exception {
        flow.approveAll(flow.post(flow.drafter, "/api/v1/contracts/" + id + "/changes", Map.of("idempotency_key", flow.key(type),
                "change_type", type, "payload", payload, "final_approver_id", flow.gm, "parallel_lines", flow.parallelLines(),
                "reason", "调整合同")).path("review_id").asText());
    }

    /** 某月费用在次月 3 日出账。 */
    private void issue(YearMonth month) {
        feePlans.issueDue(month.plusMonths(1).atDay(3).atTime(18, 0).atZone(LocalZone.ID).toInstant());
    }

    private List<String> billed(YearMonth month) {
        return jdbc.queryForList("SELECT contract_id||'|'||fee_type FROM contract_rent_bills WHERE merchant_id=? AND period=?"
                + " AND ar_ap_item_id IS NOT NULL AND voided_at IS NULL", String.class, flow.merchant, month.toString());
    }

    private long receivable(YearMonth month) {
        return jdbc.queryForObject("SELECT sum(unpaid_amount_cent) FROM ar_ap_items WHERE merchant_id=? AND accounting_period=?"
                + " AND source_type IN ('contract_rent','contract_property_fee','contract_parking_monthly')",
                Long.class, flow.merchant, month.toString());
    }

    private int openPlans(String contract) {
        return jdbc.queryForObject("SELECT count(*) FROM contract_fee_plans WHERE contract_id=? AND voided_at IS NULL AND ar_ap_item_id IS NULL",
                Integer.class, contract);
    }

    private List<String> statementPlanMonths() throws Exception {
        String account = "u_exit_" + System.nanoTime();
        JsonNode statement = flow.get(new WebLoginFixture(mockMvc, jdbc).staff(account, "staff", flow.project, flow.merchant,
                "merchant.billing.view"), "/api/v1/merchant-portal/fee-statement?month=" + exit);
        List<String> months = new ArrayList<>();
        statement.path("contract_plans").forEach(plan -> months.add(plan.path("period").asText()));
        return months;
    }
}
