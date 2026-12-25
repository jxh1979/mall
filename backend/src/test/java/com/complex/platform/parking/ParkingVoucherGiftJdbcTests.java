package com.complex.platform.parking;

// 文件版本：V0.02

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.complex.platform.support.AdmissionReviewFixture;
import com.jayway.jsonpath.JsonPath;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.RequestPostProcessor;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * 886-R4、1186-R1（BSM:1437「当天的卡座预订人达到最低消费、开台成功后在当场次获赠一张。被邀请人不获赠，只能用积分兑换或者购买」「获赠券按次数抵扣……
 * 赠送时间后满 24 小时车辆仍未入场的，这张券作废。获赠券的成本由该卡座所属酒吧承担」；
 * BSM:870 开卡人＝订下这个卡座的人；第十八批裁决 34「我是订台人」）：酒吧主管网页登录开台、代订、签发邀请函，客人在小程序认领与查看，都是真接口。
 */
class ParkingVoucherGiftJdbcTests extends ParkingVoucherProdHttpSupport {

    private static final String[] BAR_WORK = {"bar.table_session.create", "bar.table_session.transfer", "bar.table_session.merge", "bar.table.open_close",
            "bar.order.create", "bar.reservation.create", "bar.reservation.manage", "bar.reservation.view", "bar.reservation.invitation.manage"};

    private String bar;
    private String entity;
    private String space;
    private String managerId;
    private RequestPostProcessor manager;
    private int seq;

    @BeforeEach
    void seedBar() {
        String[] m = f.merchant("bar", "bar");
        bar = m[0];
        entity = m[1];
        space = space(bar);
        managerId = "usr_pvg_a_" + f.suffix;
        manager = barManager("a", bar);
    }

    /** ①：卡座订台开台→订台客人一张赠券：按次抵、不记分钟，哪家酒吧哪个场次、赠送满 24 小时没入场作废、成本归该酒吧的合同主体；客人自己查得到。 */
    @Test
    void theReservationHolderOfACardSeatGetsOneVoucher() throws Exception {
        String seat = table("card_seat");
        String reservation = reservation(seat, customer);
        open(seat, reservation).andExpect(status().isOk());

        Map<String, Object> v = gift(customer);
        LocalDate day = sessionDay(reservation);
        assertThat(v).containsEntry("source_type", "parking_open_gift").containsEntry("source_ref", reservation).containsEntry("status", "issued")
                .containsEntry("project_id", f.project).containsEntry("customer_id", customer).containsEntry("credit_minutes", null)
                .containsEntry("bar_id", bar).containsEntry("reservation_id", reservation).containsEntry("bearer_entity_id", entity)
                .containsEntry("business_date", java.sql.Date.valueOf(day)).containsEntry("settlement_price_cent", null)
                .containsEntry("entered_from", Timestamp.from(businessDays.start(null, bar, day)))
                .containsEntry("entered_until", dayAfterGift(v)).containsEntry("expires_at", dayAfterGift(v));
        assertThat(audits("parking.voucher.gifted", (String) v.get("voucher_instance_id"))).isEqualTo(1);
        customerGet(token, PARKING + "/vouchers?project_id=" + f.project).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.available_count").value(1));
    }

    /** ②③：VIP 包座同样赠；散台、直接到店开台、台上登记的别的会员都不赠。 */
    @Test
    void onlyReservedCardSeatsAndVipSeatsAreGifted() throws Exception {
        String[] vip = f.customer(customers, "vip");
        String room = table("vip");
        open(room, reservation(room, vip[0])).andExpect(status().isOk());
        assertThat(vouchersOf(vip[0])).hasSize(1);

        String loose = table("loose_table");
        open(loose, reservation(loose, customer)).andExpect(status().isOk());
        open(manager, bar, table("card_seat"), null, customer, null).andExpect(status().isOk());
        assertThat(vouchersOf(customer)).isEmpty();

        String[] holder = f.customer(customers, "holder");
        String seat = table("card_seat");
        open(manager, bar, seat, reservation(seat, holder[0]), customer, null).andExpect(status().isOk());
        assertThat(vouchersOf(holder[0])).hasSize(1);
        assertThat(vouchersOf(customer)).as("收券人只看订台").isEmpty();
    }

    /** ④：开台前后接受邀请的参与者都没有，还是只有订台人那一张。 */
    @Test
    void invitedGuestsGetNothing() throws Exception {
        String seat = table("card_seat");
        String reservation = reservation(seat, customer);
        Invitation invitation = invite(reservation, seat);
        String[] early = f.customer(customers, "early");
        String[] late = f.customer(customers, "late");
        confirm(early[1], invitation, false).andExpect(status().isOk());
        open(seat, reservation).andExpect(status().isOk());
        confirm(late[1], invitation, false).andExpect(status().isOk());
        assertThat(vouchersOf(early[0])).isEmpty();
        assertThat(vouchersOf(late[0])).isEmpty();
        assertThat(vouchersOf(customer)).hasSize(1);
    }

    /** ⑤：员工代订留的手机号是会员→发给他；不是会员→先没有，本人之后点「我是订台人」当场补一张。 */
    @Test
    void staffBookingGoesToTheMemberOfThatPhoneOrToWhoeverClaims() throws Exception {
        String seat = table("card_seat");
        open(seat, staffBook(seat, phone(customer))).andExpect(status().isOk());
        assertThat(vouchersOf(customer)).hasSize(1);

        String[] claimer = f.customer(customers, "claimer");
        String other = table("card_seat");
        String reservation = staffBook(other, "13800000086");
        Invitation invitation = invite(reservation, other);
        open(other, reservation).andExpect(status().isOk());
        assertThat(giftsOf(reservation)).isZero();
        Timestamp claimed = Timestamp.from(Instant.now());
        confirm(claimer[1], invitation, true).andExpect(status().isOk());
        Map<String, Object> late = gift(claimer[0]);
        assertThat(late).containsEntry("reservation_id", reservation).containsEntry("bar_id", bar).containsEntry("bearer_entity_id", entity)
                .containsEntry("entered_until", dayAfterGift(late));
        assertThat((Timestamp) late.get("issued_at")).as("24 小时从归名补赠那一刻数，不从开台数").isAfterOrEqualTo(claimed);
    }

    /** ⑥：开台时已赠给留存手机号的会员甲，乙再点「我是订台人」归名成功，全台仍只有甲那一张。 */
    @Test
    void claimingAfterTheGiftDoesNotGiveASecondOne() throws Exception {
        String[] claimer = f.customer(customers, "claimer");
        String seat = table("card_seat");
        String reservation = staffBook(seat, phone(customer));
        Invitation invitation = invite(reservation, seat);
        open(seat, reservation).andExpect(status().isOk());
        confirm(claimer[1], invitation, true).andExpect(status().isOk());
        assertThat(jdbc.queryForObject("SELECT customer_id FROM bar_reservations WHERE id=?", String.class, reservation)).isEqualTo(claimer[0]);
        assertThat(giftsOf(reservation)).isEqualTo(1);
        assertThat(vouchersOf(customer)).hasSize(1);
        assertThat(vouchersOf(claimer[0])).isEmpty();
    }

    /** ⑦：没开台就归名不赠；过了那个营业日再归名不补。 */
    @Test
    void claimingBeforeOpeningOrAfterTheSessionGivesNothing() throws Exception {
        String seat = table("card_seat");
        String reservation = staffBook(seat, "13800000087");
        Invitation invitation = invite(reservation, seat);
        open(seat, reservation).andExpect(status().isOk());
        jdbc.update("UPDATE bar_table_sessions SET business_date=business_date-1 WHERE reservation_id=?", reservation);
        confirm(token, invitation, true).andExpect(status().isOk());
        assertThat(vouchersOf(customer)).isEmpty();

        String next = table("card_seat");
        String unopened = staffBook(next, "13800000088");
        confirm(token, invite(unopened, next), true).andExpect(status().isOk());
        assertThat(vouchersOf(customer)).isEmpty();
        open(next, unopened).andExpect(status().isOk());
        assertThat(vouchersOf(customer)).as("开台时照常赠").hasSize(1);
    }

    /** ⑧：转台、同场次同酒吧第二张卡座、并台、关台重开都还是一张；同一晚另一家酒吧的卡座另有一张。 */
    @Test
    void oneVoucherPerHolderPerBarPerSession() throws Exception {
        String seat = table("card_seat");
        String reservation = reservation(seat, customer);
        String session = id(open(seat, reservation).andExpect(status().isOk()));
        jdbc.update("INSERT INTO staff_profiles(id,project_id,merchant_id,user_id,name,company_id,registration_status,status,employment_status,"
                + "is_sales_position,created_at,updated_at) VALUES(?,?,?,?,'当班服务员',?,'approved','active','employed',false,now(),now())",
                "pro_pvg_" + f.suffix, f.project, bar, managerId, entity);
        jdbc.update("INSERT INTO staff_shift_schedules(id,user_id,work_date,start_at,end_at,point_space_ids,created_by,project_id)"
                + " VALUES(?,?,current_date,now() - interval '2 hours',now() + interval '4 hours',jsonb_build_array(?::text),?,?)",
                "sft_pvg_" + f.suffix, managerId, space, managerId, f.project);
        staff("/api/v1/bar/table-sessions/" + session + "/transfer", Map.of("idempotency_key", key(), "target_table_id", table("card_seat"),
                "target_service_staff_id", managerId, "reason", "客人换台", "session_version", version(session))).andExpect(status().isOk());
        String second = table("card_seat");
        String secondSession = id(open(second, reservation(second, customer)).andExpect(status().isOk()));
        staff("/api/v1/bar/table-sessions/" + session + "/merge", Map.of("idempotency_key", key(), "merged_session_id", secondSession,
                "reason", "两桌拼在一起", "primary_session_version", version(session), "merged_session_version", version(secondSession)))
                .andExpect(status().isOk());
        assertThat(vouchersOf(customer)).hasSize(1);

        String[] again = f.customer(customers, "again");
        String wrong = table("card_seat");
        String mistaken = reservation(wrong, again[0]);
        String closed = id(open(wrong, mistaken).andExpect(status().isOk()));
        staff("/api/v1/bar/table-sessions/" + closed + "/service-close", Map.of("idempotency_key", key(), "session_version", version(closed),
                "reason", "误开台")).andExpect(status().isOk());
        jdbc.update("UPDATE bar_tables SET status='active' WHERE id=?", wrong);
        open(wrong, mistaken).andExpect(status().isOk());
        assertThat(vouchersOf(again[0])).hasSize(1);

        String[] neighbour = f.merchant("bar2", "bar");
        String there = table(neighbour[0], neighbour[0], "card_seat", 0);
        open(barManager("b", neighbour[0]), neighbour[0], there, reservation(neighbour[0], there, customer), null, null).andExpect(status().isOk());
        assertThat(vouchersOf(customer)).hasSize(2);
        assertThat(jdbc.queryForList("SELECT bearer_entity_id FROM parking_vouchers WHERE customer_id=?", String.class, customer))
                .containsExactlyInAnyOrder(entity, neighbour[1]);
    }

    /** ⑨：平台管理员替直营酒吧开台，会话商户是占位值，赠券酒吧照取台位所在酒吧。 */
    @Test
    void platformAdminOpeningADirectlyRunBarStillNamesTheBar() throws Exception {
        String seat = table(bar, null, "card_seat", 0);
        String reservation = reservation(seat, customer);
        RequestPostProcessor admin = web.staff("usr_pvg_adm_" + f.suffix, "platform_admin", "platform-company", null, "bar.table_session.create");
        open(admin, bar, seat, reservation, null, null).andExpect(status().isOk());
        assertThat(jdbc.queryForObject("SELECT merchant_id FROM bar_table_sessions WHERE reservation_id=?", String.class, reservation))
                .isEqualTo("__platform__");
        assertThat(gift(customer)).containsEntry("bar_id", bar).containsEntry("project_id", f.project).containsEntry("bearer_entity_id", entity);
    }

    /** ⑩：承担主体取开台营业日生效的主体绑定，没有绑定取商户自己的合同主体，都没有就留空，照样开台、照样赠。 */
    @Test
    void theBearerIsTheContractPartyOnTheOpeningDay() throws Exception {
        jdbc.update("UPDATE merchants SET contract_entity_id=NULL WHERE id=?", bar);
        String seat = table("card_seat");
        open(seat, reservation(seat, customer)).andExpect(status().isOk());
        assertThat(gift(customer)).containsEntry("bearer_entity_id", null).containsEntry("credit_minutes", null);

        // 午夜后换了合同主体、但仍在同一场次里开台：取那个营业日的旧主体。
        LocalDate day = businessDays.businessDate(null, bar, Instant.now());
        String old = f.merchant("old", "retail")[1];
        String fresh = f.merchant("fresh", "retail")[1];
        jdbc.update("UPDATE merchants SET contract_entity_id=? WHERE id=?", fresh, bar);
        binding(old, "inactive", day.minusDays(30), day);
        binding(fresh, "active", day.plusDays(1), null);
        String[] next = f.customer(customers, "next");
        String other = table("card_seat");
        open(other, reservation(other, next[0])).andExpect(status().isOk());
        assertThat(gift(next[0])).containsEntry("bearer_entity_id", old);
    }

    /** ⑪：停车参数没配齐→照样开台、不赠，留一条写明原因的记录。 */
    @Test
    void missingParkingParametersDoNotBlockTheOpening() throws Exception {
        jdbc.update("DELETE FROM parking_policies WHERE project_id=?", f.project);
        String seat = table("card_seat");
        String reservation = reservation(seat, customer);
        open(seat, reservation).andExpect(status().isOk());
        assertThat(vouchersOf(customer)).isEmpty();
        assertThat(audits("parking.voucher.gift_skipped", reservation)).isEqualTo(1);
    }

    /** ⑫：首单不达标，开台整笔不成立，赠券也没有；补足首单再开就有。不开测试事务才看得到真回滚。 */
    @Test
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    void aRejectedFirstOrderLeavesNoVoucher() throws Exception {
        try {
            String wine = "pvg_wine_" + f.suffix;
            jdbc.update("INSERT INTO bar_products (id, bar_id, merchant_id, product_name, product_type, price_cent, currency, stock_location_id,"
                    + " stock_deduction_required, status, created_at, updated_at)"
                    + " VALUES (?, ?, ?, '干红', 'beverage', 10000, 'CNY', 'default', FALSE, 'active', now(), now())", wine, bar, bar);
            String seat = table(bar, bar, "card_seat", 68_000);
            String reservation = reservation(seat, customer);
            open(manager, bar, seat, reservation, null, List.of(Map.of("product_id", wine, "quantity", 6))).andExpect(status().isConflict())
                    .andExpect(jsonPath("$.detail_code").value("BAR_MIN_CONSUMPTION_NOT_MET"));
            assertThat(vouchersOf(customer)).isEmpty();
            open(manager, bar, seat, reservation, null, List.of(Map.of("product_id", wine, "quantity", 7))).andExpect(status().isOk());
            assertThat(vouchersOf(customer)).hasSize(1);
        } finally {
            cleanUp();
        }
    }

    // ── 工具 ─────────────────────────────────────────────

    private record Invitation(String token, String signature, String table, int capacity) {}

    private RequestPostProcessor barManager(String tag, String merchant) {
        return new AdmissionReviewFixture(jdbc).webApplicant(web, "usr_pvg_" + tag + "_" + f.suffix, "usr_pvg_" + tag + "s_" + f.suffix, f.project,
                merchant, BAR_WORK);
    }

    private void binding(String entityId, String status, LocalDate from, LocalDate to) {
        jdbc.update("INSERT INTO business_entity_bindings (id, source_entity_type, source_entity_id, target_entity_type, target_entity_id, binding_type,"
                + " status, created_at, merchant_id, operation_entity_id, contract_entity_id, settlement_entity_id, effective_from, effective_to, updated_at)"
                + " VALUES (gen_random_uuid(), 'merchant', ?, 'business_entity', ?, 'four_party', ?, now(), ?, ?, ?, ?, ?, ?, now())",
                bar, entityId, status, bar, entityId, entityId, entityId, from, to);
    }

    private String space(String merchant) {
        String id = "sp_pvg_" + ++seq + "_" + f.suffix;
        jdbc.update("INSERT INTO spaces(id,project_id,merchant_id,space_name,space_type,area_square_meter,status,created_at,updated_at)"
                + " VALUES(?,?,?,'卡座区','unit',20,'active',now(),now())", id, f.project, merchant);
        return id;
    }

    private String table(String type) {
        return table(bar, bar, type, 0);
    }

    private String table(String barId, String merchant, String type, long minCent) {
        String id = "pvg_tbl_" + ++seq + "_" + f.suffix;
        jdbc.update("INSERT INTO bar_tables(id,bar_id,merchant_id,table_code,table_name,table_type,capacity,allowed_pass_free_guest_count,"
                + "min_consumption_cent,currency,status,created_at,updated_at,space_id) VALUES(?,?,?,?,'台位',?,8,8,?,'CNY','active',now(),now(),?)",
                id, barId, merchant, "P" + id, type, minCent, barId.equals(bar) ? space : space(barId));
        return id;
    }

    private String reservation(String table, String holder) {
        return reservation(bar, table, holder);
    }

    /** 客人自助订台：200 元微信定金已付、占着台位。 */
    private String reservation(String barId, String table, String holder) {
        String id = "pvg_res_" + ++seq + "_" + f.suffix;
        jdbc.update("INSERT INTO bar_reservations(id,bar_id,merchant_id,table_id,customer_id,reserved_at,guest_count,allowed_pass_free_guest_count,"
                + "deposit_amount_cent,deposit_status,deposit_channel,deposit_paid_at,order_source,status,created_at,updated_at,latest_arrival_at,hold_status)"
                + " VALUES(?,?,?,?,?,now() + interval '1 hour',2,8,20000,'paid','wechat',now(),'miniapp','reserved',now(),now(),now() + interval '2 hours','held')",
                id, barId, barId, table, holder);
        return id;
    }

    /** 后台「卡座与订台」员工代订的真实请求（必录客人手机号）。 */
    private String staffBook(String table, String phone) throws Exception {
        return id(staff("/api/v1/bar/reservations", Map.of("idempotency_key", key(), "bar_id", bar, "table_id", table,
                "reservation_time", Instant.now().plusSeconds(3600).toString(), "latest_arrival_at", Instant.now().plusSeconds(7200).toString(),
                "guest_count", 3, "customer_phone", phone)).andExpect(status().isOk()));
    }

    private String phone(String customerId) {
        return customers.findCustomerById(customerId).orElseThrow().phone();
    }

    private Invitation invite(String reservation, String table) throws Exception {
        String issued = body(staff("/api/v1/bar/reservations/" + reservation + "/invitation", Map.of("idempotency_key", key())).andExpect(status().isOk()));
        return new Invitation(JsonPath.read(issued, "$.data.invitation_token"), JsonPath.read(issued, "$.data.invitation_signature"), table,
                JsonPath.read(issued, "$.data.capacity"));
    }

    private ResultActions confirm(String who, Invitation invitation, boolean asHolder) throws Exception {
        return customerPost(who, "/api/v1/customer/bar-invitations/confirm", Map.of("idempotency_key", key(), "invitation_token", invitation.token(),
                "invitation_signature", invitation.signature(), "table_id", invitation.table(), "capacity", invitation.capacity(), "as_holder", asHolder));
    }

    private ResultActions open(String table, String reservation) throws Exception {
        return open(manager, bar, table, reservation, null, null);
    }

    /** 后台卡座页「开台」。 */
    private ResultActions open(RequestPostProcessor who, String barId, String table, String reservation, String guest, List<Map<String, Object>> items)
            throws Exception {
        Map<String, Object> body = new LinkedHashMap<>(Map.of("idempotency_key", key(), "bar_id", barId, "table_id", table, "guest_count", 2));
        if (reservation != null) {
            body.put("reservation_id", reservation);
        }
        if (guest != null) {
            body.put("customer_id", guest);
        }
        if (items != null) {
            body.put("items", items);
        }
        return staff(who, "/api/v1/bar/table-sessions", body);
    }

    private ResultActions staff(String path, Map<String, ?> body) throws Exception {
        return staff(manager, path, body);
    }

    private ResultActions staff(RequestPostProcessor who, String path, Map<String, ?> body) throws Exception {
        return mockMvc.perform(post(path).with(who).contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsString(body)));
    }

    private long version(String session) {
        return jdbc.queryForObject("SELECT session_version FROM bar_table_sessions WHERE id=?", Long.class, session);
    }

    private LocalDate sessionDay(String reservation) {
        return jdbc.queryForObject("SELECT business_date FROM bar_table_sessions WHERE reservation_id=?", LocalDate.class, reservation);
    }

    private int giftsOf(String reservation) {
        return jdbc.queryForObject("SELECT count(*) FROM parking_vouchers WHERE reservation_id=?", Integer.class, reservation);
    }

    /** 赠送时间后满 24 小时。 */
    private static Timestamp dayAfterGift(Map<String, Object> voucher) {
        return Timestamp.from(((Timestamp) voucher.get("issued_at")).toInstant().plusSeconds(86_400));
    }

    /** 客人名下唯一的那张赠券。 */
    private Map<String, Object> gift(String customerId) {
        assertThat(vouchersOf(customerId)).as("赠券张数").hasSize(1);
        return voucher(vouchersOf(customerId).getFirst());
    }
}
