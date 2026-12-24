package com.complex.platform.parking;

// 文件版本：V0.01

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.complex.platform.customer.CustomerPointsAccountRecord;
import com.complex.platform.customer.ParkingRedemptionItems;
import com.complex.platform.settlement.InternalPriceRetroRecalculator;
import com.complex.platform.voucher.ParkingVoucherDefinitions;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * 886-R5（BSM:1437「用积分兑换」「兑换券按积分兑换的既有规则结算」；BSM:825「发券时扣积分、锁定项目和全部价格及规则版本」；ENUM:81）：
 * 客人在小程序用积分换停车抵免券，发券当时就锁好抵扣分钟、内部结算额、价目条目、发券营业日与出钱公司。
 */
class ParkingVoucherRedeemJdbcTests extends ParkingVoucherProdHttpSupport {

    private static final String REDEMPTIONS = "/api/v1/customer/points/redemptions";

    @Autowired private ParkingRedemptionItems items;
    @Autowired private InternalPriceRetroRecalculator retro;

    @BeforeEach
    void seedPoints() {
        items.save(f.project, ParkingVoucherDefinitions.id(f.project), "停车抵免券（停车回归项目，抵 120 分钟）", 100);
        f.hourPrice(company, 1_000);
        Instant now = Instant.now();
        customers.savePoints(new CustomerPointsAccountRecord("points_" + customer, customer, 1_000L, "base", Map.of(), 0L, "active", now, 0L,
                null, null, 0, now, now));
    }

    /** ①③：换一张→扣 100 积分、得一张没有到期时刻的券，锁价五列都写上，兑换记录没有货品；换完再改停车参数与内部价，这张券不变、照样抵 120 分。 */
    @Test
    void oneRedemptionLocksEverythingOnTheVoucher() throws Exception {
        String center = "pk_ctr_" + f.suffix;
        jdbc.update("INSERT INTO business_entities(id,entity_name,entity_role,status,created_at,updated_at) VALUES(?,'积分结算中心','platform','active',now(),now())",
                center);
        String config = "trc_pvr_" + f.suffix;
        Instant at = Instant.now().minusMillis(1);
        jdbc.update("INSERT INTO ticket_reward_config_versions(id,kind,version,payload,effective_at,published_at,status,created_by,created_at,approved_at)"
                + " VALUES(?,'national',?,?::jsonb,?,?,'approved','usr_pvr',now(),?)", config, "V" + (10000 + (int) (Math.random() * 80000)) + ".01",
                "{\"receiverEntityId\":\"" + center + "\"}", Timestamp.from(at), Timestamp.from(at.minusSeconds(5)), Timestamp.from(at.minusSeconds(10)));

        redeem(1, key()).andExpect(status().isOk()).andExpect(jsonPath("$.data.total_points").value(100))
                .andExpect(jsonPath("$.data.stock_quantity").isEmpty());
        assertThat(balance()).isEqualTo(900L);
        assertThat(jdbc.queryForMap("SELECT inventory_item_id, stock_location_id, stock_quantity FROM customer_points_redemptions WHERE customer_id=?",
                customer)).containsEntry("inventory_item_id", null).containsEntry("stock_location_id", null).containsEntry("stock_quantity", null);
        customerGet(token, REDEMPTIONS).andExpect(status().isOk());

        assertThat(vouchersOf(customer)).hasSize(1);
        String id = vouchersOf(customer).getFirst();
        jdbc.update("UPDATE parking_policies SET credit_minutes=180 WHERE project_id=?", f.project);
        jdbc.update("UPDATE internal_price_catalog SET price_cent=5000 WHERE id=?", "ipc_pk_" + f.suffix);
        assertThat(voucher(id)).containsEntry("source_type", "points_redemption").containsEntry("status", "issued").containsEntry("expires_at", null)
                .containsEntry("project_id", f.project).containsEntry("customer_id", customer).containsEntry("credit_minutes", 120)
                .containsEntry("bar_id", null).containsEntry("settlement_price_cent", 2_000L)
                .containsEntry("settlement_catalog_entry_id", "ipc_pk_" + f.suffix)
                .containsEntry("settlement_issue_date", java.sql.Date.valueOf(businessDays.businessDate(f.project, null, Instant.now())))
                .containsEntry("settlement_payer_entity_id", center).containsEntry("settlement_payer_config_id", config);

        String session = f.session("pvr_" + f.suffix, "粤R10001", Instant.now().minusSeconds(140 * 60).toString());
        customerPost(token, PARKING + "/payments", Map.of("idempotency_key", key(), "parking_session_id", session)).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value("paid"));
        assertThat(voucher(id)).containsEntry("status", "redeemed").containsEntry("used_session_id", session).containsEntry("offset_hours", 2);
    }

    /** ②：抵 90 分钟、每小时 801 分→1201.5 分，四舍五入 1202 分。 */
    @Test
    void theLockedAmountIsRoundedHalfUpToTheCent() throws Exception {
        jdbc.update("UPDATE parking_policies SET credit_minutes=90 WHERE project_id=?", f.project);
        jdbc.update("UPDATE internal_price_catalog SET price_cent=801 WHERE id=?", "ipc_pk_" + f.suffix);
        redeem(1, key()).andExpect(status().isOk());
        assertThat(voucher(vouchersOf(customer).getFirst())).containsEntry("credit_minutes", 90).containsEntry("settlement_price_cent", 1_202L);
    }

    /** ⑤⑥：一次换两件→两张、扣 200 积分；同一请求编号重放不多发、不多扣。 */
    @Test
    void twoPiecesAreTwoVouchersAndReplayGivesNoMore() throws Exception {
        String key = key();
        redeem(2, key).andExpect(status().isOk());
        redeem(2, key).andExpect(status().isOk());
        assertThat(vouchersOf(customer)).hasSize(2);
        assertThat(balance()).isEqualTo(800L);
        vouchersOf(customer).forEach(v -> assertThat(voucher(v)).containsEntry("credit_minutes", 120).containsEntry("settlement_price_cent", 2_000L));
    }

    /** ④：没有每小时内部价、没有唯一的城市项目公司→409，积分不扣、没有券、没有兑换记录。不开测试事务才看得到真回滚。 */
    @Test
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    void withoutAPriceOrACompanyNothingIsDeducted() throws Exception {
        try {
            jdbc.update("DELETE FROM internal_price_catalog WHERE id=?", "ipc_pk_" + f.suffix);
            refused("PARKING_CREDIT_PRICE_MISSING");
            f.hourPrice(company, 1_000);
            jdbc.update("DELETE FROM business_entity_projects WHERE project_id=?", f.project);
            refused("CITY_PROJECT_COMPANY_MISSING");
        } finally {
            cleanUp();
        }
    }

    private void refused(String code) throws Exception {
        redeem(1, key()).andExpect(status().isConflict()).andExpect(jsonPath("$.detail_code").value(code));
        assertThat(balance()).isEqualTo(1_000L);
        assertThat(vouchersOf(customer)).isEmpty();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM customer_points_redemptions WHERE customer_id=?", Integer.class, customer)).isZero();
    }

    /** ⑦：某综合体停了小程序客人端，这个综合体的兑换券、赠券、购买券都判得到归属并拒绝。 */
    @Test
    void everyKindOfParkingVoucherFollowsItsProjectSwitch() throws Exception {
        redeem(1, key()).andExpect(status().isOk());
        Instant now = Instant.now();
        List<String> all = List.of(vouchersOf(customer).getFirst(), f.voucher(customer, "purchase"),
                f.gift(customer, f.merchant("bar", "bar"), now.minusSeconds(3600), now.plusSeconds(3600)));
        closeCustomerTerminal();
        for (String id : all) {
            customerGet(token, "/api/v1/customer/vouchers/" + id + "/redeem-code").andExpect(status().isForbidden())
                    .andExpect(jsonPath("$.detail_code").value("TERMINAL_DISABLED"));
        }
    }

    /** ⑧：「停车抵免（每小时）」换了新价，这个条目不挂商户、进不了内部价追溯，已兑出的券锁定的结算额不变。 */
    @Test
    void repricingTheHourDoesNotTouchIssuedVouchers() throws Exception {
        redeem(1, key()).andExpect(status().isOk());
        jdbc.update("UPDATE internal_price_catalog SET status='inactive' WHERE id=?", "ipc_pk_" + f.suffix);
        String version = "ipc_pk2_" + f.suffix;
        jdbc.update("INSERT INTO internal_price_catalog(id,item_code,provider_entity_id,category,item_name,price_cent,status,is_draft,updated_by,effective_from,"
                + "activated_at) VALUES(?,?,?,'parking_credit','停车抵免（每小时）',1500,'active',FALSE,'pk_fixture',current_date,now())", version,
                "sku_pk_" + f.suffix, company);
        assertThat(retro.version(version)).isNull();
        assertThat(voucher(vouchersOf(customer).getFirst())).containsEntry("settlement_price_cent", 2_000L);
    }

    private ResultActions redeem(int quantity, String key) throws Exception {
        return customerPost(token, REDEMPTIONS, Map.of("idempotency_key", key, "catalog_item_id", ParkingRedemptionItems.id(f.project), "quantity", quantity));
    }

    private long balance() {
        return jdbc.queryForObject("SELECT balance FROM customer_points_accounts WHERE customer_id=?", Long.class, customer);
    }
}
