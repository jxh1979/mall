package com.complex.platform.settlement;

// 文件版本：V0.03

import static org.assertj.core.api.Assertions.assertThat;

import com.complex.platform.common.LocalZone;
import com.complex.platform.common.crypto.PiiCipher;
import com.complex.platform.support.InternalPayDayFixtures;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * 第十八批第 13 条（BSM 第 1597 行「结算金额出账……通知中写明金额、原因与异议截止日期……异议期自该账单在商户专区可查看之日的次日起算」）：
 * 普通内部结算往来到出账日（商户专区可查看）逐笔通知对方商户，异议截止日取往来固化值；未到出账日、对方非商户不发；
 * 重跑不重发。操作员裁决第十八批第 2 条：通票赠饮应付不逐笔发，在门票分销出账短信里一并写明本期净额。
 */
@SpringBootTest(properties = {
        "spring.datasource.url=${COMPLEX_DATABASE_URL:jdbc:postgresql://127.0.0.1:5432/complex_test}",
        "spring.datasource.username=${COMPLEX_DATABASE_USERNAME:complex}",
        "spring.datasource.password=${COMPLEX_DATABASE_PASSWORD:complex_dev_pwd}",
        "spring.task.scheduling.enabled=false"
})
class MerchantSettlementStatementNoticeJobTests {

    @Autowired MerchantSettlementStatementNoticeJob job;
    @Autowired JdbcTemplate jdbc;
    @Autowired PiiCipher cipher;

    String suffix, project, merchant, phone;
    LocalDate period;

    @BeforeEach
    void seed() {
        InternalPayDayFixtures.seed(jdbc);
        suffix = UUID.randomUUID().toString().substring(0, 8);
        project = "mss_p_" + suffix;
        merchant = "mss_m_" + suffix;
        phone = "137" + String.format("%08d", Math.floorMod(suffix.hashCode(), 100_000_000));
        period = LocalDate.now(LocalZone.ID).withDayOfMonth(1).minusMonths(1);
        jdbc.update("INSERT INTO projects(id,venue_type,name,status,created_at,updated_at) VALUES(?,'complex','出账通知项目','active',now(),now())", project);
        jdbc.update("""
                INSERT INTO merchants(id,merchant_name,merchant_type,project_id,contact_name,contact_phone,status,created_at,updated_at)
                VALUES(?,'出账通知酒吧','bar',?,'主要联系人',?,'active',now(),now())
                """, merchant, project, cipher.encrypt(phone));
    }

    /**
     * 本类不套事务：追溯补退钱路规则只在追溯用例里配，用完连同推出的付账日清掉（别的用例要验「没配不许批」，同 TicketRetroEngineJdbcTests）。
     */
    @AfterEach
    void dropRetroRouteRule() {
        jdbc.update("DELETE FROM internal_payable_schedules WHERE route_rule_id = 'ipdr_fixture_retro_adjustment'");
        jdbc.update("DELETE FROM internal_pay_day_rules WHERE id = 'ipdr_fixture_retro_adjustment'");
    }

    @Test
    void visibleMerchantStatementNotifiedOnceWithDeadlineAndPassDrinkTotal() {
        Instant past = Instant.now().minusSeconds(3600);
        LocalDate deadline = LocalDate.now(LocalZone.ID).plusDays(12);
        String statement = schedule("ticket_distribution", merchant, "payable", 5_000L, past, deadline);
        String future = schedule("ticket_distribution", merchant, "payable", 6_000L, Instant.now().plusSeconds(86_400), deadline);
        jdbc.update("UPDATE internal_payable_schedules SET billing_period_start=? WHERE ar_ap_item_id=?", period.plusMonths(1), future);
        String entity = schedule("ticket_distribution", "mss_entity_" + suffix, "payable", 800L, past, deadline);
        String drink1 = drink("payable", "v1");
        String drink2 = drink("payable", "v2");
        String drinkReversal = drink("receivable", "v2");

        job.notifyVisibleStatements(Instant.now());
        job.notifyVisibleStatements(Instant.now());

        List<Map<String, Object>> rows = jdbc.queryForList("""
                SELECT request_id, event_key, template_code, recipient, params->>'amount_cent' AS amount, params->>'reason' AS reason,
                       params->>'objection_deadline' AS deadline
                  FROM notification_send_log WHERE domain='merchant_amount' AND params->>'merchant_id'=?
                """, merchant);
        assertThat(rows).singleElement().satisfies(r -> {
            assertThat(r.get("request_id")).isEqualTo("mamt:settlement_statement:" + statement);
            assertThat(r.get("event_key")).isEqualTo("settlement_statement");
            assertThat(r.get("template_code")).isEqualTo("sms.merchant_amount.settlement_statement");
            assertThat(cipher.decrypt((String) r.get("recipient"))).isEqualTo(phone);
            assertThat(r.get("amount")).isEqualTo("11000");
            assertThat(r.get("deadline")).isEqualTo(deadline.toString());
            assertThat((String) r.get("reason")).contains("通票分账 50.00 元", "赠饮 60.00 元", "扣回 30.00 元");
        });
        assertThat(jdbc.queryForObject("SELECT count(*) FROM notification_send_log WHERE request_id LIKE 'mamt:%' AND (request_id LIKE ? "
                        + "OR request_id LIKE ? OR request_id LIKE ? OR request_id LIKE ? OR request_id LIKE ?)",
                Integer.class, "%" + future, "%" + entity, "%" + drink1, "%" + drink2, "%" + drinkReversal)).isZero();
    }

    /**
     * 同一酒吧同一期的分账、赠饮和扣回只发一条汇总，付款与扣回分别列明。
     */
    @Test
    void passDrinkTotalWrittenIntoOnlyOneStatementPerMerchantAndPeriod() {
        Instant past = Instant.now().minusSeconds(3600);
        LocalDate deadline = LocalDate.now(LocalZone.ID).plusDays(12);
        schedule("ticket_distribution", merchant, "payable", 5_000L, past, deadline);
        schedule("ticket_distribution", merchant, "payable", 2_000L, past, deadline);
        schedule("ticket_distribution_recovery", merchant, "receivable", 300L, past, deadline);
        drink("payable", "v1");

        job.notifyVisibleStatements(Instant.now());

        List<String> reasons = jdbc.queryForList("""
                SELECT params->>'reason' FROM notification_send_log WHERE domain='merchant_amount' AND params->>'merchant_id'=?
                """, String.class, merchant);
        assertThat(reasons).singleElement().satisfies(reason ->
                assertThat(reason).contains("通票分账 70.00 元", "赠饮 30.00 元", "合计应付 100.00 元", "扣回 3.00 元"));
    }

    /**
     * 第十八批 DH 段第 395 条 E1-R14（追-44）：冲正链根行在追溯台账登记的往来（追溯补付、追收及其冲正行）不逐笔发；本期赠饮净额不含追溯行。
     * 没有追溯的门票分销往来照发，金额与赠饮净额一分不变。
     */
    @Test
    void retroRowsAndTheirCorrectionsNotNotifiedAndDrinkTotalExcludesRetro() {
        Instant past = Instant.now().minusSeconds(3600);
        LocalDate deadline = LocalDate.now(LocalZone.ID).plusDays(12);
        jdbc.update("""
                INSERT INTO internal_pay_day_rules (id, kind, route, statement_day, pay_slot, effective_from, status, reason, submitted_by, decided_by, decided_at)
                VALUES ('ipdr_fixture_retro_adjustment', 'route', 'retro_adjustment', 1, 1, DATE '2000-01-01', 'approved', '测试夹具', 'fixture-finance',
                        'fixture-approver', now())
                ON CONFLICT (id) DO NOTHING
                """);
        String app = "scra_mss_" + suffix;
        jdbc.update("INSERT INTO settlement_config_retro_applications (id, config_type, config_id, retro_from, retro_to, reason, status, submitted_by,"
                + " reason_category, fee_label) VALUES (?, 'channel_fee', ?, DATE '2026-05-01', DATE '2026-05-31', '合同晚签', 'executed', 'tester',"
                + " 'late_contract', '支付通路费')", app, "cfc_mss_" + suffix);
        String statement = schedule("ticket_distribution", merchant, "payable", 5_000L, past, deadline);
        String retroPay = retroLedger(schedule("retro_adjustment", merchant, "payable", 1_200L, past, deadline), app, "pay");
        retroLedger(schedule("retro_adjustment", merchant, "receivable", 400L, past, deadline), app, "collect");
        String correction = schedule("retro_adjustment", merchant, "payable", 1_200L, past, deadline);
        jdbc.update("UPDATE ar_ap_items SET origin_item_id = ?, amount_cent = -1200, unpaid_amount_cent = -1200 WHERE id = ?", retroPay, correction);
        drink("payable", "v1");
        retroLedger(drink("payable", "v9"), app, "pay");

        job.notifyVisibleStatements(Instant.now());

        List<Map<String, Object>> rows = jdbc.queryForList("""
                SELECT request_id, params->>'amount_cent' AS amount, params->>'reason' AS reason
                  FROM notification_send_log WHERE domain='merchant_amount' AND params->>'merchant_id'=?
                """, merchant);
        assertThat(rows).singleElement().satisfies(r -> {
            assertThat(r.get("request_id")).isEqualTo("mamt:settlement_statement:" + statement);
            assertThat(r.get("amount")).isEqualTo("8000");
            assertThat((String) r.get("reason")).contains("赠饮 30.00 元");
        });
    }

    /** 追溯台账一行（差额行、所属 2026-05）。 */
    private String retroLedger(String item, String app, String baseSide) {
        jdbc.update("INSERT INTO settlement_config_retro_ledger (ar_ap_item_id, application_id, entry, base_side, original_months)"
                + " VALUES (?, ?, 'adjust', ?, ARRAY['2026-05']::text[])", item, app, baseSide);
        return item;
    }

    @Test
    void scheduledDrinksAndTheirReversalAreIncludedOnceWithoutPerCupMessages() {
        Instant now = Instant.now();
        LocalDate deadline = LocalDate.now(LocalZone.ID).plusDays(12);
        String statement = schedule("ticket_distribution", merchant, "payable", 5_000L, now, deadline);
        schedule("pass_drink_settlement", merchant, "payable", 3_000L, now, deadline);
        schedule("pass_drink_settlement", merchant, "payable", 4_000L, now, deadline);
        schedule("pass_drink_settlement", merchant, "receivable", 3_000L, now, deadline);

        job.notifyVisibleStatements(now);
        job.notifyVisibleStatements(now);

        assertThat(jdbc.queryForList("""
                SELECT request_id, params->>'reason' AS reason FROM notification_send_log
                 WHERE domain='merchant_amount' AND params->>'merchant_id'=?
                """, merchant)).singleElement().satisfies(row -> {
            assertThat(row.get("request_id")).isEqualTo("mamt:settlement_statement:" + statement);
            assertThat((String) row.get("reason")).contains("赠饮 70.00 元", "扣回 30.00 元");
        });
    }

    @Test
    void distributionMessageCannotDiscloseDrinksBeforeTheirStatementDate() {
        Instant now = Instant.now();
        LocalDate deadline = LocalDate.now(LocalZone.ID).plusDays(12);
        schedule("ticket_distribution", merchant, "payable", 5_000L, now, deadline);
        schedule("pass_drink_settlement", merchant, "payable", 3_000L, now.plusSeconds(86_400), deadline.plusDays(1));

        job.notifyVisibleStatements(now);

        assertThat(jdbc.queryForList("""
                SELECT params->>'reason' FROM notification_send_log
                 WHERE domain='merchant_amount' AND params->>'merchant_id'=?
                """, String.class, merchant)).isEmpty();
        job.notifyVisibleStatements(now.plusSeconds(86_401));
        assertThat(jdbc.queryForList("""
                SELECT params->>'reason' FROM notification_send_log
                 WHERE domain='merchant_amount' AND params->>'merchant_id'=?
                """, String.class, merchant)).singleElement().satisfies(reason ->
                assertThat(reason).contains("通票分账 50.00 元", "赠饮 30.00 元"));
    }

    @Test
    void recoveryOnlyMonthNotifiesOnceEvenWithoutADistributionPayable() {
        Instant now = Instant.now();
        LocalDate deadline = LocalDate.now(LocalZone.ID).plusDays(12);
        schedule("ticket_distribution_recovery", merchant, "receivable", 500L, now, deadline);
        schedule("pass_drink_settlement", merchant, "receivable", 3_000L, now, deadline);
        job.notifyVisibleStatements(now);
        job.notifyVisibleStatements(now);
        assertThat(jdbc.queryForList("""
                SELECT params->>'reason' AS reason, params->>'amount_cent' AS amount FROM notification_send_log
                 WHERE domain='merchant_amount' AND params->>'merchant_id'=?
                """, merchant)).singleElement().satisfies(row -> {
            assertThat(row.get("amount")).isEqualTo("3500");
            assertThat((String) row.get("reason")).contains("扣回 35.00 元");
        });
    }

    @Test
    void drinkOnlyMonthNotifiesOnceAndDoesNotResendAfterAnAdditionalLine() {
        Instant now = Instant.now();
        LocalDate deadline = LocalDate.now(LocalZone.ID).plusDays(12);
        schedule("pass_drink_settlement", merchant, "payable", 3_000L, now, deadline);
        schedule("pass_drink_settlement", merchant, "payable", 2_000L, now, deadline);
        job.notifyVisibleStatements(now);
        schedule("ticket_distribution", merchant, "payable", 3_000L, now.plusSeconds(1), deadline);
        job.notifyVisibleStatements(now.plusSeconds(2));
        assertThat(jdbc.queryForList("""
                SELECT params->>'reason' FROM notification_send_log
                 WHERE domain='merchant_amount' AND params->>'merchant_id'=?
                """, String.class, merchant)).singleElement().satisfies(reason -> assertThat(reason).contains("赠饮 50.00 元"));
    }

    private String schedule(String route, String counterparty, String direction, long amount, Instant visibleAt, LocalDate deadline) {
        String item = "mss_i_" + UUID.randomUUID().toString().substring(0, 12);
        jdbc.update("""
                INSERT INTO ar_ap_items(id,item_no,direction,counterparty_id,source_type,source_id,amount_cent,paid_amount_cent,
                    unpaid_amount_cent,currency,due_date,accounting_period,status,created_at,updated_at,merchant_id,project_id)
                VALUES(?,?,?,?,?,?,?,0,?,'CNY',?,?,?,now(),now(),NULL,?)
                """, item, "MSS-" + item, direction, counterparty, route, item, amount, amount, deadline, period.toString().substring(0, 7),
                "payable".equals(direction) ? "pending_payment" : "pending_collection", project);
        jdbc.update("""
                INSERT INTO internal_payable_schedules(ar_ap_item_id,route,project_id,counterparty_id,billing_period_start,visible_at,
                    objection_deadline,designated_pay_day,scheduled_due_date,pay_days_rule_id,route_rule_id,objection_working_days)
                VALUES(?,?,?,?,?,?,?,?,?,'ipdr_initial_pay_days',?,10)
                """, item, route, project, counterparty, period, Timestamp.from(visibleAt), deadline, deadline, deadline,
                "ipdr_fixture_" + route);
        return item;
    }

    /** 赠饮核销按内部结算价逐杯挂给出品酒吧的应付（冲正为同来源反向应收），记账期＝核销所在月。 */
    private String drink(String direction, String verification) {
        String item = "mss_d_" + UUID.randomUUID().toString().substring(0, 12);
        jdbc.update("""
                INSERT INTO ar_ap_items(id,item_no,direction,counterparty_id,source_type,source_id,amount_cent,paid_amount_cent,
                    unpaid_amount_cent,currency,due_date,accounting_period,status,created_at,updated_at,merchant_id,project_id)
                VALUES(?,?,?,?,'pass_drink_settlement',?,3000,0,3000,'CNY',?,?,?,now(),now(),?,NULL)
                """, item, "MSS-" + item, direction, merchant, "mss_v_" + suffix + "_" + verification, period.plusDays(30),
                period.toString().substring(0, 7), "payable".equals(direction) ? "pending_payment" : "pending_collection", merchant);
        return item;
    }
}
