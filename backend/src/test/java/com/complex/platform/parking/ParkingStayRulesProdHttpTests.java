package com.complex.platform.parking;

// 文件版本：V0.02

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.complex.platform.support.InternalPayDayFixtures;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.web.servlet.ResultActions;

/**
 * 第 1185 条（BSM:1435「超过免费时长的，从入场时起全部收费……从入场起每满 24 小时为一天，每天收费不超过封顶金额，与营业日无关」）、
 * 第 1186 条（BSM:1437「获赠券按次数抵扣，一张抵一次停车……从车辆入场起免费，最多免费 24 小时，并且最晚免费到赠送时间后满 24 小时」）、第 703 条查费按钮：
 * 客人查费、缴费，停车系统拉缴费记录、回写出场，都走真接口。免费 30 分、5 元/时、每天封顶 30 元、每小时内部价 10 元。
 */
class ParkingStayRulesProdHttpTests extends ParkingVoucherProdHttpSupport {

    @Autowired private ParkingCreditCostMonthlyJob job;

    private String[] bar;
    private Instant now;

    @BeforeEach
    void seedBar() {
        f.hourPrice(company, 1_000);
        f.vendor(true);
        bar = f.merchant("bar", "bar");
        now = Instant.now().truncatedTo(ChronoUnit.MILLIS);
    }

    // ── 计费（1185-R1）─────────────────────────────────────────────

    /** 停 2 小时 10 分：从入场起算 3 小时 15 元，不减免费的 30 分钟。 */
    @Test
    void theQuoteChargesFromEntry() throws Exception {
        park("粤W10001", 130);
        lookup(token, "粤W10001").andExpect(status().isOk()).andExpect(jsonPath("$.data.gross_fee_cent").value(1_500))
                .andExpect(jsonPath("$.data.due_cent").value(1_500)).andExpect(jsonPath("$.data.free_until").hasJsonPath())
                .andExpect(jsonPath("$.data.free_until").isEmpty()).andExpect(jsonPath("$.data.new_voucher_included").value(false));
    }

    /** 停不到 18 小时、中途过了营业日：不满 24 小时只封一次顶。 */
    @Test
    void anOvernightStayIsCappedOnce() throws Exception {
        park("粤W10002", 1_073);
        lookup(token, "粤W10002").andExpect(status().isOk()).andExpect(jsonPath("$.data.gross_fee_cent").value(3_000))
                .andExpect(jsonPath("$.data.due_cent").value(3_000));
    }

    /** 第 1260 条（BSM:1438 商户月租车位按月出账）：停车系统入场时标为月租的，停 9 小时 30 分应缴 0、不能下单；同样停法的临停车封顶 30 元。 */
    @Test
    void aMonthlyCarOwesNothing() throws Exception {
        park("粤W10003", "monthly", 0);
        park("粤W10004", "temporary", 3_000);
        String monthly = jdbc.queryForObject("SELECT id FROM parking_sessions WHERE vendor_session_ref=?", String.class, ref("粤W10003"));
        pay(monthly).andExpect(status().isConflict()).andExpect(jsonPath("$.detail_code").value("PARKING_NO_FEE_DUE"));
    }

    /** 停车系统回写 9 小时 30 分前入场，再查费。 */
    private void park(String plate, String kind, int dueCent) throws Exception {
        mockMvc.perform(f.webhook("vehicle_entered", key(), Map.of("session_ref", ref(plate), "plate_no", plate, "vehicle_kind", kind,
                "entered_at", ago(570).toString()))).andExpect(status().isOk());
        lookup(token, plate).andExpect(status().isOk()).andExpect(jsonPath("$.data.gross_fee_cent").value(dueCent))
                .andExpect(jsonPath("$.data.due_cent").value(dueCent));
    }

    // ── 赠券（1186-R2）─────────────────────────────────────────────

    /** 停近 4 小时，一张赠券全免，不按 120 分钟抵；免费到入场满 24 小时（比赠送满 24 小时早）。 */
    @Test
    void aGiftCoversTheWholeStay() throws Exception {
        gift(customer, 60);
        park("粤W20001", 235);
        lookup(token, "粤W20001").andExpect(status().isOk()).andExpect(jsonPath("$.data.gross_fee_cent").value(2_000))
                .andExpect(jsonPath("$.data.voucher_count").value(1)).andExpect(jsonPath("$.data.due_cent").value(0))
                .andExpect(jsonPath("$.data.credit_minutes").value(0)).andExpect(jsonPath("$.data.credit_offset_hours").value(4))
                .andExpect(jsonPath("$.data.free_until").value(ago(235).plus(Duration.ofDays(1)).toString()))
                .andExpect(jsonPath("$.data.new_voucher_included").value(true));
    }

    /** 停 25.5 小时、赠送也已满 24 小时：车在场的仍能用，只收入场满 24 小时之后的 1.5 小时；酒吧承担封顶 30 元折的 6 小时。 */
    @Test
    void aGiftStillWorksAfterTheBusinessDayAnd24Hours() throws Exception {
        String gift = gift(customer, 1_460);
        String session = park("粤W20002", 1_530);
        lookup(token, "粤W20002").andExpect(status().isOk()).andExpect(jsonPath("$.data.voucher_available_count").value(1))
                .andExpect(jsonPath("$.data.gross_fee_cent").value(4_000)).andExpect(jsonPath("$.data.due_cent").value(1_000))
                .andExpect(jsonPath("$.data.free_until").value(ago(90).toString()));
        paid(id(pay(session).andExpect(status().isOk()).andExpect(jsonPath("$.data.amount_cent").value(1_000))));
        used(gift, session, 6, 6_000L);
    }

    /** 赠送后 15 小时入场的能用，免费到赠送满 24 小时；24 小时 30 分才入场的用不了。 */
    @Test
    void aCarEnteringWithin24HoursAfterTheGiftIsCovered() throws Exception {
        gift(customer, 1_495);
        park("粤W20003", 595);
        lookup(token, "粤W20003").andExpect(status().isOk()).andExpect(jsonPath("$.data.voucher_available_count").value(1))
                .andExpect(jsonPath("$.data.due_cent").value(500)).andExpect(jsonPath("$.data.credit_offset_hours").value(5))
                .andExpect(jsonPath("$.data.free_until").value(ago(55).toString()));
        String[] late = f.customer(customers, "late");
        gift(late[0], 1_800);
        park("粤W20004", 330);
        lookup(late[1], "粤W20004").andExpect(status().isOk()).andExpect(jsonPath("$.data.voucher_available_count").value(0))
                .andExpect(jsonPath("$.data.due_cent").value(3_000));
    }

    /** 赠券先抵、购买券从免费截止接着抵：赠券记 6 小时 60 元，购买券记剩下的 2 小时。再停到第二天也封顶，购买券不再少收钱，续缴时只退回它。 */
    @Test
    void aGiftPlusABoughtVoucher() throws Exception {
        String bought = f.voucher(customer, "purchase");
        String gift = gift(customer, 1_410);
        String session = park("粤W20005", 1_530);
        lookup(token, "粤W20005").andExpect(status().isOk()).andExpect(jsonPath("$.data.voucher_count").value(2))
                .andExpect(jsonPath("$.data.due_cent").value(0)).andExpect(jsonPath("$.data.credit_minutes").value(120))
                .andExpect(jsonPath("$.data.credit_offset_hours").value(8)).andExpect(jsonPath("$.data.free_until").value(ago(90).toString()));
        pay(session).andExpect(status().isOk()).andExpect(jsonPath("$.data.status").value("paid"));
        used(gift, session, 6, 6_000L);
        used(bought, session, 2, null);

        hoursPass(session, 10);
        paid(id(pay(session).andExpect(status().isOk()).andExpect(jsonPath("$.data.voucher_count").value(1))
                .andExpect(jsonPath("$.data.amount_cent").value(3_000))));
        used(gift, session, 6, 6_000L);
        assertThat(voucher(bought)).containsEntry("status", "issued").containsEntry("used_session_id", null).containsEntry("offset_hours", null);
    }

    /** 免费截止之后还停了 11 小时、照样封顶：一分没少收，赠券不算用掉。 */
    @Test
    void aCappedGiftIsNotConsumed() throws Exception {
        String gift = gift(customer, 2_100);
        String session = park("粤W20006", 1_195);
        lookup(token, "粤W20006").andExpect(status().isOk()).andExpect(jsonPath("$.data.voucher_available_count").value(1))
                .andExpect(jsonPath("$.data.voucher_count").value(0)).andExpect(jsonPath("$.data.due_cent").value(3_000))
                .andExpect(jsonPath("$.data.credit_offset_hours").value(0)).andExpect(jsonPath("$.data.free_until").isEmpty());
        paid(id(pay(session).andExpect(status().isOk()).andExpect(jsonPath("$.data.amount_cent").value(3_000))));
        assertThat(voucher(gift)).containsEntry("status", "issued").containsEntry("used_session_id", null).containsEntry("offset_hours", null);
    }

    // ── 缴费单与下发（1186-R3）─────────────────────────────────────────────

    /** 赠券抵到 0 元：离场截止就是免费截止，停车系统拉到免费截止、抵扣分钟为 0；截止前不用再缴，过了截止只收之后的。 */
    @Test
    void aGiftPaymentTellsTheGateHowLongItIsFree() throws Exception {
        gift(customer, 100);
        String session = park("粤W30001", 175);
        String freeUntil = ago(175).plus(Duration.ofDays(1)).toString();
        pay(session).andExpect(status().isOk()).andExpect(jsonPath("$.data.status").value("paid")).andExpect(jsonPath("$.data.amount_cent").value(0))
                .andExpect(jsonPath("$.data.grace_until").value(freeUntil));
        mockMvc.perform(f.openGet("/parking/payments")).andExpect(status().isOk()).andExpect(jsonPath("$.data.length()").value(1))
                .andExpect(jsonPath("$.data[0].credit_minutes").value(0)).andExpect(jsonPath("$.data[0].free_until").value(freeUntil))
                .andExpect(jsonPath("$.data[0].grace_until").value(freeUntil));
        pay(session).andExpect(status().isConflict()).andExpect(jsonPath("$.detail_code").value("PARKING_ALREADY_PAID"));

        hoursPass(session, 23);
        lookup(token, "粤W30001").andExpect(status().isOk()).andExpect(jsonPath("$.data.voucher_count").value(1))
                .andExpect(jsonPath("$.data.due_cent").value(1_000)).andExpect(jsonPath("$.data.new_voucher_included").value(false));
    }

    /** 离免费截止只剩 5 分钟时用券：离场截止取晚的那个，照样有 15 分钟离场宽限。 */
    @Test
    void theLeaveGraceStillAppliesWhenTheFreeTimeIsAlmostOver() throws Exception {
        gift(customer, 1_435);
        String payment = id(pay(park("粤W30002", 175)).andExpect(status().isOk()).andExpect(jsonPath("$.data.status").value("paid")));
        assertThat(jdbc.queryForObject("SELECT grace_until = paid_at + interval '15 minutes' FROM parking_payments WHERE id=?", Boolean.class, payment))
                .isTrue();
    }

    // ── 出场（1186-R4）─────────────────────────────────────────────

    /** 停近 3 小时时点了用券，停到近 6 小时才走：酒吧按 6 小时承担；重复回写不变；月结按 60 元挂应收。 */
    @Test
    void theBarBearsTheHoursUntilTheCarLeaves() throws Exception {
        String gift = gift(customer, 100);
        String session = park("粤W40001", 175);
        pay(session).andExpect(status().isOk()).andExpect(jsonPath("$.data.status").value("paid"));
        used(gift, session, 3, 3_000L);

        exit("粤W40001", 355);
        used(gift, session, 6, 6_000L);
        assertThat(audits("parking.voucher.used", gift)).isEqualTo(2);
        exit("粤W40001", 1_000);
        used(gift, session, 6, 6_000L);

        InternalPayDayFixtures.seed(jdbc);
        assertThat(job.run(now.plus(Duration.ofDays(40)))).isPositive();
        assertThat(jdbc.queryForList("SELECT amount_cent FROM ar_ap_items WHERE source_type='parking_credit_cost' AND project_id=? AND counterparty_id=?",
                Long.class, f.project, bar[0])).containsExactly(6_000L);
    }

    /** 点用券时少收过，停到免费截止之后又封了顶：整次停车一分没少收，酒吧不承担。 */
    @Test
    void aGiftThatSavedNothingAtExitCostsTheBarNothing() throws Exception {
        String gift = gift(customer, 1_200);
        String session = park("粤W40002", 175);
        pay(session).andExpect(status().isOk()).andExpect(jsonPath("$.data.status").value("paid"));
        used(gift, session, 3, 3_000L);
        exit("粤W40002", 1_435);
        used(gift, session, 0, 0L);
    }

    /** 已经月结的赠券，之后出场也不改。 */
    @Test
    void aSettledGiftKeepsItsHoursAtExit() throws Exception {
        String gift = gift(customer, 100);
        String session = park("粤W40003", 175);
        pay(session).andExpect(status().isOk());
        jdbc.update("UPDATE parking_vouchers SET settled_at=now() WHERE voucher_instance_id=?", gift);
        exit("粤W40003", 355);
        used(gift, session, 3, 3_000L);
    }

    // ── 查费按钮（703-R1）─────────────────────────────────────────────

    /** 没用过的券写「有新用的券」；已用在这次停车上的、过了离场宽限再查就不是新的，应缴 0 也不能再下单。 */
    @Test
    void aVoucherAlreadyUsedHereIsNotNew() throws Exception {
        f.voucher(customer, "purchase");
        String session = park("粤W50001", 110);
        lookup(token, "粤W50001").andExpect(status().isOk()).andExpect(jsonPath("$.data.due_cent").value(0))
                .andExpect(jsonPath("$.data.new_voucher_included").value(true));
        pay(session).andExpect(status().isOk()).andExpect(jsonPath("$.data.status").value("paid"));
        jdbc.update("UPDATE parking_payments SET grace_until=now() - interval '1 minute' WHERE session_id=?", session);
        lookup(token, "粤W50001").andExpect(status().isOk()).andExpect(jsonPath("$.data.due_cent").value(0))
                .andExpect(jsonPath("$.data.voucher_count").value(1)).andExpect(jsonPath("$.data.new_voucher_included").value(false));
        pay(session).andExpect(status().isConflict()).andExpect(jsonPath("$.detail_code").value("PARKING_NO_FEE_DUE"));
    }

    // ── 工具 ─────────────────────────────────────────────

    private Instant ago(int minutes) {
        return now.minus(Duration.ofMinutes(minutes));
    }

    /** minutesAgo 分钟前开台赠出的一张券：开台营业日起、赠送后满 24 小时前入场的车能抵。 */
    private String gift(String holder, int minutesAgo) {
        Instant given = ago(minutesAgo);
        return f.gift(holder, bar, given.minus(Duration.ofHours(12)), given.plus(Duration.ofDays(1)));
    }

    private String park(String plate, int minutesAgo) {
        return f.session(ref(plate), plate, ago(minutesAgo).toString());
    }

    private String ref(String plate) {
        return "psr_" + plate.substring(1) + "_" + f.suffix;
    }

    /** 这次停车缴过费之后又过去 hours 小时。 */
    private void hoursPass(String session, int hours) {
        jdbc.update("UPDATE parking_sessions SET entered_at=entered_at - make_interval(hours => ?) WHERE id=?", hours, session);
        jdbc.update("UPDATE parking_vouchers SET entered_from=entered_from - make_interval(hours => ?), entered_until=entered_until - make_interval(hours => ?)"
                + " WHERE used_session_id=?", hours, hours, session);
        jdbc.update("UPDATE parking_payments SET grace_until=grace_until - make_interval(hours => ?), paid_at=paid_at - make_interval(hours => ?)"
                + " WHERE session_id=?", hours, hours, session);
    }

    /** 停车系统回写：入场后 minutes 分钟出场。 */
    private void exit(String plate, int minutes) throws Exception {
        Instant entered = jdbc.queryForObject("SELECT entered_at FROM parking_sessions WHERE vendor_session_ref=?", Timestamp.class, ref(plate)).toInstant();
        mockMvc.perform(f.webhook("vehicle_exited", key(), Map.of("session_ref", ref(plate), "exited_at",
                entered.plus(Duration.ofMinutes(minutes)).toString(), "fee_cent", 0, "paid_cent", 0))).andExpect(status().isOk());
    }

    private ResultActions lookup(String who, String plate) throws Exception {
        return customerGet(who, PARKING + "/sessions?project_id=" + f.project + "&plate_no=" + plate);
    }

    private ResultActions pay(String session) throws Exception {
        return customerPost(token, PARKING + "/payments", Map.of("idempotency_key", key(), "parking_session_id", session));
    }

    private void paid(String payment) throws Exception {
        succeedAtGateway("parking_fee", payment);
        customerPost(token, PARKING + "/payments/" + payment + "/confirm", Map.of()).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value("paid"));
    }

    private void used(String id, String session, int hours, Long settlementCent) {
        assertThat(voucher(id)).as(id).containsEntry("status", "redeemed").containsEntry("used_session_id", session).containsEntry("offset_hours", hours)
                .containsEntry("settlement_cent", settlementCent);
    }
}
