package com.complex.platform.settlement;

// 文件版本：V0.06

import static org.assertj.core.api.Assertions.assertThat;

import com.complex.platform.common.LocalZone;
import com.complex.platform.common.crypto.PiiCipher;
import com.complex.platform.notification.UnconfiguredSmsSender;
import com.complex.platform.support.InternalPayDayFixtures;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.time.YearMonth;
import java.time.temporal.ChronoUnit;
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

    /** 本类真提交：停用自建综合体，清掉加密手机号，免得影响后面的类。 */
    @AfterEach
    void cleanUp() {
        jdbc.update("DELETE FROM notification_send_log WHERE domain='merchant_amount' AND params->>'merchant_id'=?", merchant);
        jdbc.update("UPDATE merchants SET contact_phone=NULL WHERE id=?", merchant);
        jdbc.update("UPDATE projects SET status='suspended' WHERE id=?", project);
    }

    @Test
    void visibleMerchantStatementNotifiedOnceWithDeadlineAndPassDrinkTotal() {
        Instant past = Instant.now().minusSeconds(3600);
        LocalDate deadline = LocalDate.now(LocalZone.ID).plusDays(12);
        String statement = schedule("ticket_distribution", merchant, "payable", 5_000L, past, deadline);
        String future = schedule("ticket_distribution", merchant, "payable", 6_000L, Instant.now().plusSeconds(86_400), deadline);
        jdbc.update("UPDATE internal_payable_schedules SET billing_period_start=? WHERE ar_ap_item_id=?", period.plusMonths(1), future);
        String entity = schedule("ticket_distribution", "mss_entity_" + suffix, "payable", 800L, past, deadline);
        String drink1 = schedule("pass_drink_settlement", merchant, "payable", 3_000L, past, deadline);
        String drink2 = schedule("pass_drink_settlement", merchant, "payable", 3_000L, past, deadline);
        String drinkReversal = schedule("pass_drink_settlement", merchant, "receivable", 3_000L, past, deadline);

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
        schedule("pass_drink_settlement", merchant, "payable", 3_000L, past, deadline);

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
        String app = "scra_mss_" + suffix;
        jdbc.update("INSERT INTO settlement_config_retro_applications (id, config_type, config_id, retro_from, retro_to, reason, status, submitted_by,"
                + " reason_category, fee_label) VALUES (?, 'channel_fee', ?, DATE '2026-05-01', DATE '2026-05-31', '合同晚签', 'executed', 'tester',"
                + " 'late_contract', '支付通路费')", app, "cfc_mss_" + suffix);
        String statement = schedule("ticket_distribution", merchant, "payable", 5_000L, past, deadline);
        String retroPay = retroLedger(schedule("retro_adjustment", merchant, "payable", 1_200L, past, deadline), app, "pay");
        retroLedger(schedule("retro_adjustment", merchant, "receivable", 400L, past, deadline), app, "collect");
        String correction = schedule("retro_adjustment", merchant, "payable", 1_200L, past, deadline);
        jdbc.update("UPDATE ar_ap_items SET origin_item_id = ?, amount_cent = -1200, unpaid_amount_cent = -1200 WHERE id = ?", retroPay, correction);
        schedule("pass_drink_settlement", merchant, "payable", 3_000L, past, deadline);
        retroLedger(schedule("retro_adjustment", "pass_drink_settlement", merchant, "payable", 3_000L, past, deadline), app, "pay");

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

        assertThat(reasons()).singleElement().satisfies(reason ->
                assertThat(reason).contains("通票分账 50.00 元", "赠饮 0.00 元", "合计应付 50.00 元"));
        job.notifyVisibleStatements(now.plusSeconds(86_401));
        assertThat(reasons()).hasSize(2).last().satisfies(reason ->
                assertThat(reason).contains("通票分账 0.00 元", "赠饮 30.00 元", "合计应付 30.00 元"));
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

    /** 第 798 条：同期已发过短信后才到的分账另发一条，只写新增部分。 */
    @Test
    void lateLineIsNotifiedOnceWithOnlyTheAddedAmount() {
        Instant now = Instant.now();
        LocalDate deadline = LocalDate.now(LocalZone.ID).plusDays(12);
        schedule("pass_drink_settlement", merchant, "payable", 3_000L, now, deadline);
        schedule("pass_drink_settlement", merchant, "payable", 2_000L, now, deadline);
        job.notifyVisibleStatements(now);
        schedule("ticket_distribution", merchant, "payable", 3_000L, now.plusSeconds(1), deadline);
        job.notifyVisibleStatements(now.plusSeconds(2));
        job.notifyVisibleStatements(now.plusSeconds(3));
        assertThat(reasons()).containsExactly(
                YearMonth.from(period) + " 通票分账 0.00 元，赠饮 50.00 元，合计应付 50.00 元，扣回 0.00 元",
                YearMonth.from(period) + " 通票分账 30.00 元，赠饮 0.00 元，合计应付 30.00 元，扣回 0.00 元");
    }

    /** 第 798 条：没发出去也没留下发送记录的，下一轮连同晚到的一起补发一条。 */
    @Test
    void unsentBatchIsSentTogetherWithTheLateLine() {
        Instant now = Instant.now();
        LocalDate deadline = LocalDate.now(LocalZone.ID).plusDays(12);
        schedule("pass_drink_settlement", merchant, "payable", 3_000L, now, deadline);
        schedule("pass_drink_settlement", merchant, "payable", 2_000L, now, deadline);
        jdbc.update("UPDATE merchants SET contact_phone=NULL WHERE id=?", merchant);
        job.notifyVisibleStatements(now);
        assertThat(reasons()).isEmpty();
        jdbc.update("UPDATE merchants SET contact_phone=? WHERE id=?", cipher.encrypt(phone), merchant);
        schedule("ticket_distribution", merchant, "payable", 3_000L, now.plusSeconds(1), deadline);
        job.notifyVisibleStatements(now.plusSeconds(2));
        job.notifyVisibleStatements(now.plusSeconds(3));
        assertThat(reasons()).containsExactly(
                YearMonth.from(period) + " 通票分账 30.00 元，赠饮 50.00 元，合计应付 80.00 元，扣回 0.00 元");
    }

    /** 第 799 条：内部价券按店按账期汇总一条，不与通票并在一起；晚到的券只发新增部分。 */
    @Test
    void vouchersOfOneMonthAreSentAsOneNoticeApartFromThePass() {
        Instant now = Instant.now();
        LocalDate deadline = LocalDate.now(LocalZone.ID).plusDays(12);
        schedule("partner_voucher", merchant, "payable", 1_000L, now, deadline);
        schedule("partner_voucher", merchant, "payable", 2_000L, now, deadline.minusDays(2));
        schedule("ticket_distribution", merchant, "payable", 5_000L, now, deadline);
        job.notifyVisibleStatements(now);
        job.notifyVisibleStatements(now);
        String month = YearMonth.from(period).toString();
        assertThat(jdbc.queryForList("""
                SELECT params->>'reason' AS reason, params->>'amount_cent' AS amount, params->>'objection_deadline' AS deadline
                  FROM notification_send_log WHERE domain='merchant_amount' AND params->>'merchant_id'=?
                """, merchant)).containsExactlyInAnyOrder(
                Map.of("reason", month + " 内部价券结算 2 张，合计应付 30.00 元", "amount", "3000", "deadline", deadline.minusDays(2).toString()),
                Map.of("reason", month + " 通票分账 50.00 元，赠饮 0.00 元，合计应付 50.00 元，扣回 0.00 元", "amount", "5000",
                        "deadline", deadline.toString()));
        schedule("partner_voucher", merchant, "payable", 500L, now.plusSeconds(1), deadline);
        job.notifyVisibleStatements(now.plusSeconds(2));
        assertThat(reasons()).hasSize(3).last().isEqualTo(month + " 内部价券结算 1 张，合计应付 5.00 元");
    }

    /** 第 801 条：合同与商户费用写单据的中文费用名，所有钱路的短信都不漏英文代码。 */
    @Test
    void noticeNamesTheFeeInChineseForEveryRoute() {
        Instant now = Instant.now();
        LocalDate deadline = LocalDate.now(LocalZone.ID).plusDays(12);
        for (String source : List.of("contract_rent", "contract_parking_monthly", "property_fee", "work_order_material",
                "termination_penalty")) {
            schedule("merchant_fee", source, merchant, "receivable", 1_000L, now, deadline);
        }
        schedule("turnover_rent", merchant, "receivable", 1_000L, now, deadline);
        InternalPayDayService.ROUTES.forEach(route -> schedule(route, merchant, "payable", 1_000L, now, deadline));
        job.notifyVisibleStatements(now);
        assertThat(reasons()).contains("合同租金出账：商户应付", "物业费出账：商户应付", "车位月租出账：商户应付", "工单用料费（商户承担）出账：商户应付",
                "退租违约金出账：商户应付", "营业额抽成租金出账：商户应付").allSatisfy(reason -> assertThat(reason).doesNotContainPattern("[A-Za-z_]"));
    }

    /** 第 797 条：出账当天终审就红冲掉的租金，下一轮不再通知商户应付（冲回已另发调整短信）。 */
    @Test
    void rentReversedBeforeTheNextRoundIsNotNotifiedAsDue() {
        Instant now = Instant.now();
        String rent = schedule("merchant_fee", "contract_rent", merchant, "receivable", 1_000L, now, LocalDate.now(LocalZone.ID).plusDays(12));
        reverse(rent);
        job.notifyVisibleStatements(now);
        assertThat(reasons()).isEmpty();
    }

    /** 第 797、844 条：首发失败的租金在补发前已被退租终审红冲，不再补发应付通知。 */
    @Test
    void failedRentNoticeIsNotResentOnceTheRentIsReversed() {
        Instant now = Instant.now();
        String rent = schedule("merchant_fee", "contract_rent", merchant, "receivable", 1_000L, now, LocalDate.now(LocalZone.ID).plusDays(12));
        job.notifyVisibleStatements(now);
        outcome("failed", "SMS_PROVIDER_TIMEOUT");
        reverse(rent);
        job.notifyVisibleStatements(now.plus(1, ChronoUnit.DAYS));
        assertThat(requests()).containsExactly(rent);
    }

    /** 第 826 条：退租时已用押金抵清的违约金，出账短信写「已结清」；没抵清的照写「商户应付」。金额与异议截止日照写。 */
    @Test
    void receivableAlreadyPaidOffIsReportedAsSettled() {
        Instant now = Instant.now();
        LocalDate deadline = LocalDate.now(LocalZone.ID).plusDays(12);
        String settled = schedule("merchant_fee", "termination_penalty", merchant, "receivable", 1_000_000L, now, deadline);
        jdbc.update("UPDATE ar_ap_items SET paid_amount_cent=amount_cent, unpaid_amount_cent=0, status='settled' WHERE id=?", settled);
        String partly = schedule("merchant_fee", "property_fee", merchant, "receivable", 2_000L, now, deadline);
        jdbc.update("UPDATE ar_ap_items SET paid_amount_cent=1500, unpaid_amount_cent=500 WHERE id=?", partly);
        job.notifyVisibleStatements(now);
        assertThat(jdbc.queryForList("""
                SELECT params->>'reason' AS reason, params->>'amount_cent' AS amount, params->>'objection_deadline' AS deadline
                  FROM notification_send_log WHERE domain='merchant_amount' AND params->>'merchant_id'=?
                """, merchant)).containsExactlyInAnyOrder(
                Map.of("reason", "退租违约金出账：已结清", "amount", "1000000", "deadline", deadline.toString()),
                Map.of("reason", "物业费出账：商户应付", "amount", "2000", "deadline", deadline.toString()));
    }

    /** 第 844 条：发送失败或被限流的，异议截止日（含当天）前每天补一次，发成功或过了截止日就停。 */
    @Test
    void failedNoticeIsResentOnceADayUntilSentOrTheObjectionDeadlinePasses() {
        Instant now = Instant.now();
        LocalDate today = LocalDate.now(LocalZone.ID);
        String sent = schedule("merchant_fee", "property_fee", merchant, "receivable", 1_000L, now, today.plusDays(12));
        String late = schedule("merchant_fee", "contract_rent", merchant, "receivable", 2_000L, now, today.plusDays(2));
        job.notifyVisibleStatements(now);
        outcome("failed", "SMS_PROVIDER_TIMEOUT");
        job.notifyVisibleStatements(now);
        assertThat(requests()).as("同一天不重复补发").hasSize(2);

        job.notifyVisibleStatements(now.plus(1, ChronoUnit.DAYS));
        outcome("throttled", "SMS_RATE_LIMITED");
        job.notifyVisibleStatements(now.plus(2, ChronoUnit.DAYS));
        outcome("failed", "SMS_PROVIDER_TIMEOUT");
        job.notifyVisibleStatements(now.plus(3, ChronoUnit.DAYS));
        assertThat(requests()).containsExactlyInAnyOrder(sent, sent + ":" + today.plusDays(1), sent + ":" + today.plusDays(2),
                sent + ":" + today.plusDays(3), late, late + ":" + today.plusDays(1), late + ":" + today.plusDays(2));

        jdbc.update("UPDATE notification_send_log SET status='sent', reason=NULL WHERE request_id=?",
                "mamt:settlement_statement:" + sent + ":" + today.plusDays(3));
        job.notifyVisibleStatements(now.plus(4, ChronoUnit.DAYS));
        assertThat(requests()).as("补发成功后不再发").hasSize(7);
    }

    /** 第 844 条：汇总短信补发沿用原代表单据，补发前晚到的行并进同一条。 */
    @Test
    void failedSummaryIsResentUnderTheSameRepresentativeWithLateLines() {
        Instant now = Instant.now();
        LocalDate today = LocalDate.now(LocalZone.ID);
        String drink = schedule("pass_drink_settlement", merchant, "payable", 3_000L, now, today.plusDays(12));
        job.notifyVisibleStatements(now);
        outcome("failed", "SMS_PROVIDER_TIMEOUT");
        schedule("ticket_distribution", merchant, "payable", 5_000L, now.plusSeconds(1), today.plusDays(12));
        job.notifyVisibleStatements(now.plus(1, ChronoUnit.DAYS));
        job.notifyVisibleStatements(now.plus(1, ChronoUnit.DAYS));
        assertThat(requests()).containsExactly(drink, drink + ":" + today.plusDays(1));
        assertThat(reasons()).last().isEqualTo(YearMonth.from(period) + " 通票分账 50.00 元，赠饮 30.00 元，合计应付 80.00 元，扣回 0.00 元");
        assertThat(jdbc.queryForList("SELECT DISTINCT notice_item_id FROM internal_payable_schedules WHERE counterparty_id=?",
                String.class, merchant)).containsExactly(drink);
    }

    /** 第 844 条：还没接短信供应商的失败不补发。 */
    @Test
    void noticeIsNotResentWhileNoSmsProviderIsConfigured() {
        Instant now = Instant.now();
        LocalDate deadline = LocalDate.now(LocalZone.ID).plusDays(12);
        schedule("merchant_fee", "property_fee", merchant, "receivable", 1_000L, now, deadline);
        schedule("pass_drink_settlement", merchant, "payable", 3_000L, now, deadline);
        job.notifyVisibleStatements(now);
        outcome("failed", new UnconfiguredSmsSender().send(null).reason());
        job.notifyVisibleStatements(now.plus(1, ChronoUnit.DAYS));
        assertThat(requests()).hasSize(2);
    }

    private void outcome(String status, String reason) {
        jdbc.update("UPDATE notification_send_log SET status=?, reason=? WHERE domain='merchant_amount' AND params->>'merchant_id'=?",
                status, reason, merchant);
    }

    private List<String> requests() {
        return jdbc.queryForList("""
                SELECT substr(request_id, length('mamt:settlement_statement:') + 1) FROM notification_send_log
                 WHERE domain='merchant_amount' AND params->>'merchant_id'=? ORDER BY created_at, id
                """, String.class, merchant);
    }

    private List<String> reasons() {
        return jdbc.queryForList("""
                SELECT params->>'reason' FROM notification_send_log WHERE domain='merchant_amount' AND params->>'merchant_id'=?
                 ORDER BY created_at, id
                """, String.class, merchant);
    }

    private void reverse(String rent) {
        jdbc.update("INSERT INTO ar_ap_items(id,item_no,direction,counterparty_id,source_type,source_id,amount_cent,paid_amount_cent,unpaid_amount_cent,"
                + "currency,due_date,accounting_period,status,created_at,updated_at,merchant_id,project_id,origin_item_id) SELECT 'arap_void_'||id,"
                + "'CZ-'||id,direction,counterparty_id,source_type,source_id,-amount_cent,0,-unpaid_amount_cent,currency,due_date,accounting_period,"
                + "'reversed',now(),now(),merchant_id,project_id,id FROM ar_ap_items WHERE id=?", rent);
    }

    private String schedule(String route, String counterparty, String direction, long amount, Instant visibleAt, LocalDate deadline) {
        return schedule(route, route, counterparty, direction, amount, visibleAt, deadline);
    }

    private String schedule(String route, String source, String counterparty, String direction, long amount, Instant visibleAt,
                            LocalDate deadline) {
        String item = "mss_i_" + UUID.randomUUID().toString().substring(0, 12);
        jdbc.update("""
                INSERT INTO ar_ap_items(id,item_no,direction,counterparty_id,source_type,source_id,amount_cent,paid_amount_cent,
                    unpaid_amount_cent,currency,due_date,accounting_period,status,created_at,updated_at,merchant_id,project_id)
                VALUES(?,?,?,?,?,?,?,0,?,'CNY',?,?,?,now(),now(),NULL,?)
                """, item, "MSS-" + item, direction, counterparty, source, item, amount, amount, deadline, period.toString().substring(0, 7),
                "payable".equals(direction) ? "pending_payment" : "pending_collection", project);
        jdbc.update("""
                INSERT INTO internal_payable_schedules(ar_ap_item_id,route,project_id,counterparty_id,billing_period_start,visible_at,
                    objection_deadline,designated_pay_day,scheduled_due_date,pay_days_rule_id,route_rule_id,objection_working_days)
                VALUES(?,?,?,?,?,?,?,?,?,'ipdr_initial_pay_days','ipdr_fixture_ticket_distribution',10)
                """, item, route, project, counterparty, period, Timestamp.from(visibleAt), deadline, deadline, deadline);
        return item;
    }
}
