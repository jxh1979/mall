package com.complex.platform.settlement;

// 文件版本：V0.01

import static com.complex.platform.settlement.InternalPriceRetroFixture.at;
import static com.complex.platform.settlement.InternalPriceRetroFixture.master;
import static com.complex.platform.support.DailyCloseFixture.markRangeFinal;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.complex.platform.common.BusinessDayResolver;
import com.complex.platform.support.StaffRequestFixture;
import com.complex.platform.voucher.VoucherSettlementPrice;
import com.fasterxml.jackson.databind.JsonNode;
import java.sql.Timestamp;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.RequestPostProcessor;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * 第十八批 DH 段第 395 条 E1P-R4（追-1、追-2、追-32、追-145～156、追-162～168、追-195）：内部结算价追溯——六类单据、只认同一条价目、只列给过店家钱的、
 * 积分券按发券日且没核销的也列、二次追溯只补差、标最终、本公司可见、没核销张数另列。结算配置页真实请求（蛇形键），夹具随测试事务回滚。
 * 旧码没有这一类：提交一律 400「该配置类型不能申请追溯适用」，红。
 */
@SpringBootTest(properties = {
        "spring.datasource.url=${SETTLE_TEST_DB_URL:jdbc:postgresql://127.0.0.1:5432/complex_test}",
        "spring.datasource.username=complex",
        "spring.datasource.password=${COMPLEX_DATABASE_PASSWORD:complex_dev_pwd}"
})
@AutoConfigureMockMvc
@Transactional
class InternalPriceRetro395Tests {

    @Autowired private MockMvc mockMvc;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private BusinessDayResolver businessDays;
    @Autowired private PlatformTransactionManager transactions;
    @Autowired private VoucherSettlementPrice voucherPrices;

    private InternalPriceRetroFixture f;
    private String s;

    @BeforeEach
    void seed() throws Exception {
        f = new InternalPriceRetroFixture(jdbc, mockMvc, businessDays);
        s = f.s;
    }

    @AfterEach
    void clear() {
        SecurityContextHolder.clearContext();
    }

    /** ① 六类各一笔、各自一条价目新价 +500：逐类申请各列 1 笔、影响 500、原价目行＝旧行（营销券为空）。 */
    @Test
    void sixTypesEachListed() throws Exception {
        java.time.LocalDate day = f.today.minusDays(3);
        List<String[]> cases = new ArrayList<>();
        String e1 = f.item(f.bar, "k1_" + s, "莫吉托", 3000);
        cases.add(new String[] {"k1_" + s, "3500", f.drink(f.bar, e1, 3000, at(day, 14)), "pass_gift_drink_verification", e1});
        String e2 = f.item(f.noodle, "k2_" + s, "牛肉面", 5000);
        cases.add(new String[] {"k2_" + s, "5500", f.exclusive(f.noodle, e2, 5000, 5000L, at(day, 12)), "pass_exclusive_verification", e2});
        String e3 = f.item(f.park, "k3_" + s, "碰碰车一次", 2000);
        cases.add(new String[] {"k3_" + s, "2500", f.amusement(f.park, e3, 2000, day), "amusement_domain_settlement_line", e3});
        String e4 = f.item(f.bar, "k4_" + s, "补偿特饮", 1500);
        cases.add(new String[] {"k4_" + s, "2000", f.compensation(f.bar, e4, 1500, f.amusementCo, at(day, 15)), "compensation_fulfillment", e4});
        String e5 = f.item(f.noodle, "k5_" + s, "套餐券", 8000);
        cases.add(new String[] {"k5_" + s, "8500", f.pointsVoucher(f.noodle, "k5_" + s, e5, 8000, day, true), "points_voucher", e5});
        f.item(f.shop, "k6_" + s, "纪念品", 4000);
        cases.add(new String[] {"k6_" + s, "4500", f.giftVoucher(f.shop, "k6_" + s, 4000, day), "gift_voucher_redemption", ""});

        for (String[] c : cases) {
            String version = f.reprice(c[0], Long.parseLong(c[1]));
            JsonNode data = f.read(f.submit(master(), version).andExpect(status().isOk())).path("data");
            assertThat(data.path("items")).as(c[3]).hasSize(1);
            JsonNode item = data.path("items").get(0);
            assertThat(item.path("document_type").asText()).isEqualTo(c[3]);
            assertThat(item.path("document_id").asText()).isEqualTo(c[2]);
            assertThat(item.path("impact_cent").asLong()).isEqualTo(500L);
            assertThat(item.path("original_config_id").asText("")).isEqualTo(c[4]);
        }
    }

    /** ② 别的条目、已冲正的、积分券已过期或作废没核销的都不列；同一条目里同类的照列。 */
    @Test
    void onlySameItemAndLiveDocuments() throws Exception {
        java.time.LocalDate day = f.today.minusDays(3);
        String entry = f.item(f.bar, "k1_" + s, "莫吉托", 3000);
        String other = f.item(f.bar, "kx_" + s, "长岛冰茶", 3000);
        String live = f.drink(f.bar, entry, 3000, at(day, 14));
        f.drink(f.bar, other, 3000, at(day, 14));
        String reversed = f.drink(f.bar, entry, 3000, at(day, 15));
        jdbc.update("UPDATE ticket_verifications SET reversed_at = now() WHERE id = ?", reversed);
        String expired = f.pointsVoucher(f.bar, "k1_" + s, entry, 3000, day, false);
        jdbc.update("UPDATE voucher_instances SET status = 'expired' WHERE id = ?", expired);

        JsonNode data = f.read(f.submit(master(), f.reprice("k1_" + s, 3500)).andExpect(status().isOk())).path("data");
        assertThat(data.path("items").findValuesAsText("document_id")).containsExactly(live);
    }

    /**
     * ③ 营业日按出品店家：酒吧按本店（日切调到 4 点）、其余按综合体（出厂 10 点）。起始日 02:00 属前一营业日不列、起始日 08:00 酒吧列而面馆不列；
     * 截止日次日 02:00 属截止日、列；截止日填生效当天（15:00 启用）只收 15:00 之前的（追-152、追-34）。换自然日红。
     */
    @Test
    void rangeFollowsProviderBusinessDay() throws Exception {
        jdbc.update("""
                INSERT INTO bar_business_day_configs(id,bar_id,project_id,version,cutoff_hour,min_cutoff_hour,max_cutoff_hour,
                  close_hour,min_close_hour,max_close_hour,effective_at,status,reason,created_by,created_at,decided_by,decided_at)
                VALUES(?,?,?,'V0.01',4,0,23,3,0,23,now() - interval '400 days','approved','测试已批准版本','ipr_requester',
                  now() - interval '401 days','usr_master',now() - interval '401 days')""", "bbd_ipr_" + s, f.bar, f.project);
        businessDays.invalidate();
        String drinkEntry = f.item(f.bar, "k1_" + s, "莫吉托", 3000);
        String early = f.drink(f.bar, drinkEntry, 3000, at(f.from, 2));
        String morning = f.drink(f.bar, drinkEntry, 3000, at(f.from, 8));
        String lastNight = f.drink(f.bar, drinkEntry, 3000, at(f.today, 2));
        String noodleEntry = f.item(f.noodle, "k2_" + s, "牛肉面", 5000);
        String noodleMorning = f.exclusive(f.noodle, noodleEntry, 5000, 5000L, at(f.from, 8));
        String noodleNoon = f.exclusive(f.noodle, noodleEntry, 5000, 5000L, at(f.from, 12));

        assertThat(listed(f.reprice("k1_" + s, 3500), null)).containsExactlyInAnyOrder(morning, lastNight).doesNotContain(early);
        assertThat(listed(f.reprice("k2_" + s, 5600), null)).containsExactly(noodleNoon).doesNotContain(noodleMorning);

        java.time.LocalDate t = f.today.minusDays(2);
        String cocktail = f.item(f.bar, "k8_" + s, "长岛冰茶", 3000);
        String beforeActivation = f.drink(f.bar, cocktail, 3000, at(t, 14));
        String afterActivation = f.drink(f.bar, cocktail, 3000, at(t, 15).plusSeconds(1800));
        jdbc.update("UPDATE internal_price_catalog SET status = 'inactive' WHERE id = ?", cocktail);
        String version = f.version(f.bar, "k8_" + s, "长岛冰茶", 3500, t, "active");
        jdbc.update("UPDATE internal_price_catalog SET activated_at = ? WHERE id = ?", Timestamp.from(at(t, 15)), version);
        assertThat(listed(version, t)).containsExactly(beforeActivation).doesNotContain(afterActivation);
    }

    /** ④ 生效中与被替换的都可申请；草案、没填生效日、0 元的不在、提交 400；提交后又被替换，执行仍按申请那一版补（追-1、追-32、追-164）。 */
    @Test
    void versionsAndReplacedWhilePending() throws Exception {
        String old = f.item(f.bar, "k1_" + s, "莫吉托", 3000);
        String drink = f.drink(f.bar, old, 3000, at(f.today.minusDays(3), 14));
        String draft = f.version(f.bar, "kd_" + s, "草案饮品", 3000, f.today, "active");
        jdbc.update("UPDATE internal_price_catalog SET is_draft = TRUE WHERE id = ?", draft);
        String factory = f.version(f.bar, "kf_" + s, "出厂饮品", 3000, null, "active");
        String free = f.version(f.bar, "kz_" + s, "免费饮品", 0, f.today.minusDays(5), "active");
        String version = f.reprice("k1_" + s, 3500);

        JsonNode overview = f.read(mockMvc.perform(get(InternalPriceRetroFixture.BASE + "/retro-applications").with(master()))
                .andExpect(status().isOk())).path("data");
        assertThat(overview.path("versions").findValuesAsText("config_id")).contains(old, version).doesNotContain(draft, factory, free);
        isolated(() -> f.submit(master(), free)).andExpect(status().isBadRequest());

        f.allFinal();
        String id = f.read(f.submit(master(), version).andExpect(status().isOk())).path("data").path("id").asText();
        f.reprice("k1_" + s, 4000);
        f.execute(master(), id).andExpect(status().isOk()).andExpect(jsonPath("$.data.status").value("executed"));
        assertThat(f.ledger(id)).containsExactly("payable|pass_drink_settlement|500|" + f.bar);
        assertThat(jdbc.queryForObject("SELECT settlement_price_cent FROM ticket_verifications WHERE id = ?", Long.class, drink)).isEqualTo(3000L);
    }

    /** ⑤ 3000→3500 执行后，另一版 3200 再申请：现在额 3500、影响 −300；同版再申请影响 0、无影响 1 笔（追-2）。 */
    @Test
    void secondRetroOnlyPostsDifference() throws Exception {
        String entry = f.item(f.bar, "k1_" + s, "莫吉托", 3000);
        String drink = f.drink(f.bar, entry, 3000, at(f.today.minusDays(3), 14));
        f.allFinal();
        f.run(f.reprice("k1_" + s, 3500));
        String second = f.reprice("k1_" + s, 3200);

        JsonNode data = f.read(f.submit(master(), second).andExpect(status().isOk())).path("data");
        JsonNode item = data.path("items").get(0);
        assertThat(item.path("document_id").asText()).isEqualTo(drink);
        assertThat(item.path("original_amount_cent").asLong()).isEqualTo(3500L);
        assertThat(item.path("impact_cent").asLong()).isEqualTo(-300L);
        f.execute(master(), data.path("id").asText()).andExpect(status().isOk());

        JsonNode again = f.read(f.submit(master(), second).andExpect(status().isOk())).path("data");
        assertThat(again.path("items")).isEmpty();
        assertThat(again.path("submitted_unaffected_count").asInt()).isEqualTo(1);
    }

    /** ⑥ 积分券按发券营业日：发在范围里、核销在后的列；发在范围外的不列；没核销的列进还没入场那一块，不挂账（改-3、追-153、追-154）。 */
    @Test
    void pointsVoucherByIssueDate() throws Exception {
        String entry = f.item(f.noodle, "k5_" + s, "套餐券", 8000);
        String inRange = f.pointsVoucher(f.noodle, "k5_" + s, entry, 8000, f.today.minusDays(3), true);
        f.pointsVoucher(f.noodle, "k5_" + s, entry, 8000, f.today.minusDays(20), true);
        String open = f.pointsVoucher(f.noodle, "k5_" + s, entry, 8000, f.today.minusDays(3), false);
        f.allFinal();

        String id = f.run(f.reprice("k5_" + s, 9000));
        JsonNode detail = f.detail(master(), id);
        assertThat(detail.path("items").findValuesAsText("document_id")).containsExactlyInAnyOrder(inRange, open);
        assertThat(f.ledger(id)).containsExactly("payable|partner_voucher|1000|" + f.noodle);
        assertThat(parties(detail)).contains("paid|merchant|" + f.noodle + "|voucher|1000|0", "pending|merchant|" + f.noodle + "|voucher|1000|0");
        assertThat(jdbc.queryForObject("SELECT adjustment_ref IS NULL FROM settlement_config_retro_items WHERE application_id = ? AND document_id = ?"
                + " AND phase = 'executed'", Boolean.class, id, open)).isTrue();
    }

    /** ⑦ 没核销的券执行后按新价锁定价付；再追溯：现在额＝已付的新价，只补差（追-154、追-175）。 */
    @Test
    void voucherRedeemedAfterExecution() throws Exception {
        String entry = f.item(f.noodle, "k5_" + s, "套餐券", 8000);
        String open = f.pointsVoucher(f.noodle, "k5_" + s, entry, 8000, f.today.minusDays(3), false);
        f.allFinal();
        f.run(f.reprice("k5_" + s, 9000));
        assertThat(voucherPrices.price(open)).isEqualTo(9000L);
        assertThat(jdbc.queryForObject("SELECT settlement_price_cent FROM voucher_instances WHERE id = ?", Long.class, open)).isEqualTo(8000L);

        f.redeem(open, 9000, f.today);
        JsonNode data = f.read(f.submit(master(), f.reprice("k5_" + s, 9500)).andExpect(status().isOk())).path("data");
        assertThat(data.path("items").get(0).path("original_amount_cent").asLong()).isEqualTo(9000L);
        assertThat(data.path("items").get(0).path("impact_cent").asLong()).isEqualTo(500L);
    }

    /** ⑧ 范围里只在 −3 日发了券、一张没核销：缺那天的最终标记，执行 409 SETTLEMENT_DATA_NOT_FINAL、台账 0 行；标上后执行成功（追-156、追-74）。 */
    @Test
    void finalGateCoversVoucherIssueDays() throws Exception {
        String entry = f.item(f.noodle, "k5_" + s, "套餐券", 8000);
        f.pointsVoucher(f.noodle, "k5_" + s, entry, 8000, f.today.minusDays(3), false);
        markRangeFinal(jdbc, "project", f.project, f.from, f.today.minusDays(4));
        markRangeFinal(jdbc, "project", f.project, f.today.minusDays(2), f.today);
        String id = f.read(f.submit(master(), f.reprice("k5_" + s, 9000)).andExpect(status().isOk())).path("data").path("id").asText();

        isolated(() -> f.execute(master(), id)).andExpect(status().isConflict())
                .andExpect(jsonPath("$.detail_code").value("SETTLEMENT_DATA_NOT_FINAL"));
        assertThat(jdbc.queryForObject("SELECT status FROM settlement_config_retro_applications WHERE id = ?", String.class, id))
                .isEqualTo("pending_execute");
        markRangeFinal(jdbc, "project", f.project, f.today.minusDays(3), f.today.minusDays(3));
        f.execute(master(), id).andExpect(status().isOk()).andExpect(jsonPath("$.data.status").value("executed"));
    }

    /** ⑨ 不挂商户、不是该条目审批公司的员工：版本列表里没有、提交 403（共用框架范围闸 CROSS_PROJECT_FORBIDDEN）、申请详情 404；最高权限看得到（第 355 条口径）。 */
    @Test
    void onlyHandlingCompanySeesTheItem() throws Exception {
        String entry = f.item(f.noodle, "k2_" + s, "牛肉面", 5000);
        f.exclusive(f.noodle, entry, 5000, 5000L, at(f.today.minusDays(3), 12));
        f.allFinal();
        String version = f.reprice("k2_" + s, 5600);
        String id = f.run(version);
        RequestPostProcessor other = new StaffRequestFixture(jdbc).staff("usr_ipr_other_" + s, "staff", f.project, null,
                "settlement.config.manage", "settlement.config.view");

        JsonNode overview = f.read(mockMvc.perform(get(InternalPriceRetroFixture.BASE + "/retro-applications").with(other))
                .andExpect(status().isOk())).path("data");
        assertThat(overview.path("versions").findValuesAsText("config_id")).doesNotContain(version);
        assertThat(overview.path("applications").findValuesAsText("id")).doesNotContain(id);
        isolated(() -> f.submit(other, version)).andExpect(status().isForbidden())
                .andExpect(jsonPath("$.detail_code").value("CROSS_PROJECT_FORBIDDEN"));
        isolated(() -> mockMvc.perform(get(InternalPriceRetroFixture.BASE + "/retro-applications/" + id).with(other)))
                .andExpect(status().isNotFound());
        assertThat(f.detail(master(), id).path("id").asText()).isEqualTo(id);
    }

    /** ⑩ 已核销 2 张、没核销 3 张、每张 +1000：paid 2000、pending 3000，另列「还有 3 张券没核销，最多再补 30.00 元」；执行后再核销 1 张变 2 张（追-155）。 */
    @Test
    void pendingVouchersNote() throws Exception {
        String entry = f.item(f.noodle, "k5_" + s, "套餐券", 8000);
        for (int i = 0; i < 2; i++) {
            f.pointsVoucher(f.noodle, "k5_" + s, entry, 8000, f.today.minusDays(3), true);
        }
        List<String> open = new ArrayList<>();
        for (int i = 0; i < 3; i++) {
            open.add(f.pointsVoucher(f.noodle, "k5_" + s, entry, 8000, f.today.minusDays(3), false));
        }
        f.allFinal();
        String id = f.run(f.reprice("k5_" + s, 9000));
        JsonNode detail = f.detail(master(), id);
        assertThat(parties(detail)).contains("paid|merchant|" + f.noodle + "|voucher|2000|0", "pending|merchant|" + f.noodle + "|voucher|3000|0");
        assertThat(detail.path("notes").toString()).contains("还有 3 张券没核销，最多再补 30.00 元");

        f.redeem(open.getFirst(), 9000, f.today);
        JsonNode after = f.detail(master(), id);
        assertThat(after.path("notes").toString()).contains("还有 2 张券没核销，最多再补 20.00 元");
        assertThat(after.path("executed_impact_cent").asLong()).isEqualTo(5000L);
    }

    /** 最高权限按该版本提交（retroTo 空＝截止日不填），返回逐笔单据编号。 */
    private List<String> listed(String version, java.time.LocalDate retroTo) throws Exception {
        return f.read(f.submit(master(), version, retroTo).andExpect(status().isOk())).path("data").path("items").findValuesAsText("document_id");
    }

    private static List<String> parties(JsonNode detail) {
        List<String> out = new ArrayList<>();
        detail.path("parties").forEach(p -> out.add(p.path("bucket").asText() + "|" + p.path("party_type").asText() + "|" + p.path("party_id").asText()
                + "|" + p.path("money_kind").asText() + "|" + p.path("pay_cent").asLong() + "|" + p.path("collect_cent").asLong()));
        return out;
    }

    /** 预期失败的请求放在保存点里发（同 SettlementConfigRetroApplication395Tests）。 */
    private ResultActions isolated(Request call) {
        TransactionTemplate nested = new TransactionTemplate(transactions);
        nested.setPropagationBehavior(TransactionDefinition.PROPAGATION_NESTED);
        return nested.execute(tx -> {
            try {
                ResultActions result = call.perform();
                tx.setRollbackOnly();
                return result;
            } catch (Exception error) {
                throw new IllegalStateException(error);
            }
        });
    }

    private interface Request {
        ResultActions perform() throws Exception;
    }
}
