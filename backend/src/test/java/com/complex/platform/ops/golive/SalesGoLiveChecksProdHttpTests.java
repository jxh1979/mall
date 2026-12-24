package com.complex.platform.ops.golive;

// 文件版本：V0.04

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import com.complex.platform.common.BusinessDayResolver;
import com.complex.platform.common.crypto.PiiCipher;
import com.complex.platform.customer.CustomerTerms;
import com.complex.platform.support.AppendOnlyTestBypass;
import com.complex.platform.support.TicketSalesContractTestFixtures;
import com.complex.platform.support.WebLoginFixture;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.charset.StandardCharsets;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.RequestPostProcessor;
import org.springframework.transaction.annotation.Transactional;

/** 第 1058 条 1058-R2（BSM:1970「系统查得到的，由系统核对是否已配好」）：卖票与会员、收款与退款两类的自动核对，没配时写出缺哪张票哪家店，配好后变完成。 */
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
class SalesGoLiveChecksProdHttpTests {

    @DynamicPropertySource
    static void masterPublicKey(DynamicPropertyRegistry registry) {
        WebLoginFixture.masterPublicKey(registry);
    }

    @Autowired private MockMvc mvc;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private ObjectMapper json;
    @Autowired private SalesGoLiveChecks checks;
    @Autowired private PiiCipher pii;
    @Autowired private BusinessDayResolver businessDays;

    private final String s = String.valueOf(System.nanoTime());
    private final String project = "b200_sp_" + s;
    private int seq;

    @BeforeEach
    void seed() {
        jdbc.update("INSERT INTO projects(id,venue_type,name,status,created_at,updated_at) VALUES(?,'complex',?,'active',now(),now())",
                project, "卖票核对综合体" + s);
    }

    /** 与业务报错一致：没有合同销售主体时下单报 409 TICKET_REWARD_CONFIG_REQUIRED，配好后能下单、本项也变完成。 */
    @Test
    void ticketSellersMatchWhatPlacingAnOrderRequires() throws Exception {
        for (String item : List.of("ticket_sellers", "ticket_rewards", "entitlement_prices")) {
            assertThat(missing(item)).as("一张票都没上架，不能算已配好：" + item).containsExactly("还没有上架的票");
        }
        String day = ticket("甲日场票", null);
        jdbc.update("UPDATE ticket_types SET status = 'draft' WHERE id = ?", ticket("草稿票", null));
        jdbc.update("UPDATE ticket_types SET sale_ends_at = now() - interval '1 day' WHERE id = ?", ticket("已停售票", null));
        RequestPostProcessor clerk = new WebLoginFixture(mvc, jdbc).staff("b200_sell_" + s, "staff", project, null, "ticket.order.create");
        assertThat(missing("ticket_sellers")).containsExactly("「甲日场票" + s + "」没有已生效的合同销售主体");
        MockHttpServletResponse refused = order(clerk, day);
        assertThat(refused.getStatus()).isEqualTo(409);
        assertThat(json.readTree(refused.getContentAsByteArray()).path("detail_code").asText()).isEqualTo("TICKET_REWARD_CONFIG_REQUIRED");

        TicketSalesContractTestFixtures.approvedPublished(jdbc, json, day, project, null);
        assertThat(missing("ticket_sellers")).isEmpty();
        assertThat(order(clerk, day).getStatus()).isEqualTo(200);
    }

    @Test
    void everyTicketOnSaleNeedsPointsAndGrowth() {
        String day = ticket("甲日场票", null);
        config("points", day, project, null, "{}", "approved", Instant.now().plusSeconds(86400));
        config("growth", day, project, null, "{}", "pending_review", Instant.now().minusSeconds(60));
        assertThat(missing("ticket_rewards")).containsExactly("「甲日场票" + s + "」没有已生效的积分数", "「甲日场票" + s + "」没有已生效的成长值");

        config("points", day, project, null, "{}", "approved", Instant.now().minusSeconds(60));
        config("growth", day, project, null, "{}", "approved", Instant.now().minusSeconds(30));
        assertThat(missing("ticket_rewards")).isEmpty();
    }

    @Test
    void nationalPointsNeedTheMerchantWaitingHours() {
        withdraw("national");
        assertThat(missing("national_points")).containsExactly("还没有已生效的全国积分参数");
        config("national", null, null, null, "{\"merchantWaitingHours\": null}", "approved", Instant.now().minusSeconds(120));
        assertThat(missing("national_points")).containsExactly("已生效的全国积分参数没填商户等待时长");
        config("national", null, null, null, "{\"merchantWaitingHours\": 48}", "approved", Instant.now().minusSeconds(60));
        assertThat(missing("national_points")).isEmpty();
    }

    @Test
    void everyActiveShopFormatNeedsItsPointsAndGrowthRates() {
        withdraw("merchant_points");
        withdraw("merchant_growth");
        assertThat(missing("industry_rates")).as("还没有在营商户").isEmpty();
        shop("bar", "甲酒吧");
        shop("bar", "乙酒吧");
        String elsewhere = shop("retail", "丙商店");
        jdbc.update("UPDATE merchants SET project_id = NULL WHERE id = ?", elsewhere);
        jdbc.update("INSERT INTO merchant_projects(merchant_id, project_id) VALUES(?,?)", elsewhere, project);
        jdbc.update("UPDATE merchants SET delete_status = 'approved' WHERE id = ?", shop("catering", "已删除的小吃店"));
        assertThat(missing("industry_rates")).containsExactlyInAnyOrder("「酒吧」业态没有已生效的积分获取率", "「零售」业态没有已生效的积分获取率",
                "「酒吧」业态没有已生效的成长值规则", "「零售」业态没有已生效的成长值规则");

        for (String format : List.of("bar", "retail")) {
            config("merchant_points", null, null, format, "{}", "approved", Instant.now().minusSeconds(60));
            config("merchant_growth", null, null, format, "{}", "approved", Instant.now().minusSeconds(60));
        }
        assertThat(missing("industry_rates")).isEmpty();
    }

    @Test
    void sixMemberLevelsWithThresholdsAndABirthdayRule() {
        jdbc.update("UPDATE customer_check_in_tiers SET status = 'inactive'");
        checkInTier(null);
        jdbc.update("UPDATE customer_member_levels SET status = 'inactive' WHERE status = 'active'");
        jdbc.update("UPDATE customer_birthday_rules SET status = 'inactive'");
        for (int rank = 1; rank <= 5; rank++) {
            level(rank, rank == 3 ? 0 : (rank - 1) * 1000);
        }
        // 待审草案没有生效，不算在用（1136-R4）。
        level(6, 9000);
        jdbc.update("UPDATE customer_member_levels SET is_draft = TRUE WHERE level_code = ?", "L6_" + s);
        jdbc.update("INSERT INTO customer_birthday_rules(id,rule_name,window_type,multiplier_basis_points,status,is_draft)"
                + " VALUES(?,'生日草案','birthday_day',20000,'active',TRUE)", "b200_bd_" + s);
        assertThat(missing("member_levels")).containsExactly("会员等级要配满六个，现在在用的有 5 个", "「等级3」没填升级门槛", "没有在用的生日倍率");

        jdbc.update("UPDATE customer_member_levels SET is_draft = FALSE WHERE level_code = ?", "L6_" + s);
        jdbc.update("UPDATE customer_member_levels SET upgrade_threshold = 2000 WHERE level_name = '等级3' AND level_code LIKE ?", "%" + s);
        jdbc.update("INSERT INTO customer_birthday_rules(id,rule_name,window_type,multiplier_basis_points,min_multiplier_basis_points,max_multiplier_basis_points,"
                + "status) VALUES(?,?,'birthday_day',20000,10001,30000,'active')", "b200_br_" + s, "生日双倍" + s);
        assertThat(missing("member_levels")).isEmpty();

        // 1100-R7（BSM:521「未填写上下限的参数不得上线」）：门槛、倍率、生日倍率、连续签到奖励都要有上下限，补一样少一样。
        jdbc.update("UPDATE customer_member_levels SET min_upgrade_threshold = NULL, max_upgrade_threshold = NULL WHERE level_name IN ('等级1', '等级2')"
                + " AND level_code LIKE ?", "%" + s);
        jdbc.update("UPDATE customer_member_levels SET min_point_multiplier_basis_points = NULL, max_point_multiplier_basis_points = NULL"
                + " WHERE level_name IN ('等级2', '等级3') AND level_code LIKE ?", "%" + s);
        jdbc.update("UPDATE customer_birthday_rules SET min_multiplier_basis_points = NULL, max_multiplier_basis_points = NULL");
        jdbc.update("UPDATE customer_check_in_tiers SET min_award_points = NULL, max_award_points = NULL");
        checkInTier(project);
        List<String> expected = new ArrayList<>(List.of("「等级1」还没定上限和下限：升级门槛", "「等级2」还没定上限和下限：升级门槛、积分倍率", "「等级3」还没定上限和下限：积分倍率",
                "生日倍率还没定上限和下限", "连续签到奖励还没定上限和下限"));
        String level = "UPDATE customer_member_levels SET min_upgrade_threshold = 0, max_upgrade_threshold = 100000, min_point_multiplier_basis_points = 1,"
                + " max_point_multiplier_basis_points = 100000 WHERE level_name = '";
        for (String fill : List.of(level + "等级1'", level + "等级2'", level + "等级3'",
                "UPDATE customer_birthday_rules SET min_multiplier_basis_points = 10001, max_multiplier_basis_points = 30000 WHERE status = 'active'",
                "UPDATE customer_check_in_tiers SET min_award_points = 0, max_award_points = 100 WHERE status = 'active'")) {
            assertThat(missing("member_levels")).containsExactlyElementsOf(expected);
            jdbc.update(fill);
            expected.removeFirst();
        }
        assertThat(missing("member_levels")).isEmpty();
    }

    /** 1091-R5（BSM:830「按连续天数阶梯奖励积分」）：发奖固定取全平台的档位，只按综合体建的取不到。 */
    @Test
    void checkInRewardsNeedANationwideTier() throws Exception {
        String none = "没有在用的连续签到奖励档位，不送就建一档填 0 分";
        jdbc.update("UPDATE customer_check_in_tiers SET status = 'inactive'");
        assertThat(missing("member_levels")).contains(none);
        checkInTier(project);
        assertThat(missing("member_levels")).contains(none);
        // 全国会员运营负责人自己也有所属综合体；只到本人综合体的账号不填编号照旧写进本人综合体。
        WebLoginFixture web = new WebLoginFixture(mvc, jdbc);
        RequestPostProcessor local = web.staff("b200_local_" + s, "staff", project, null, "customer.loyalty.manage");
        MockHttpServletResponse own = saveTier(local, 9);
        assertThat(own.getStatus()).isEqualTo(200);
        assertThat(json.readTree(own.getContentAsByteArray()).path("data").path("project_id").asText()).isEqualTo(project);
        assertThat(missing("member_levels")).contains(none);
        MockHttpServletResponse saved = saveTier(nationwide("nation", "customer.loyalty.manage"), 7);
        assertThat(saved.getStatus()).isEqualTo(200);
        String id = json.readTree(saved.getContentAsByteArray()).path("data").path("id").asText();
        assertThat(jdbc.queryForObject("SELECT project_id IS NULL FROM customer_check_in_tiers WHERE id = ?", Boolean.class, id)).isTrue();
        assertThat(missing("member_levels")).as("待审草案没有生效").contains(none);
        activate(nationwide("review", "settlement.config.manage"), "check_in_tier", id);
        assertThat(missing("member_levels")).doesNotContain(none);
    }

    /** 1136-R7（BSM:521「先存为草案、经高敏权限“转正”审批通过后按指定日期生效」）：六级都提交了还不算配好，另一人逐级转正后才算。 */
    @Test
    void memberLevelsCountOnlyOnceSomeoneElseApprovedThem() throws Exception {
        jdbc.update("DELETE FROM customer_member_levels");
        RequestPostProcessor drafter = nationwide("nation", "customer.loyalty.manage");
        List<String> drafts = new ArrayList<>();
        for (int rank = 0; rank < 6; rank++) {
            MockHttpServletResponse saved = mvc.perform(post("/api/v1/loyalty/config/member-levels").with(drafter).contentType(MediaType.APPLICATION_JSON)
                    .content(json.writeValueAsString(Map.of("level_code", "L" + rank + "_" + s, "level_name", "等级" + rank, "level_rank", rank,
                            "upgrade_threshold", rank * 1000, "min_upgrade_threshold", 0, "max_upgrade_threshold", 100000,
                            "point_multiplier_basis_points", 10000 + rank * 1000, "min_point_multiplier_basis_points", 10000,
                            "max_point_multiplier_basis_points", 30000, "effective_from", businessDays.businessDate(null, null, Instant.now()).toString()))))
                    .andReturn().getResponse();
            assertThat(saved.getStatus()).as(saved.getContentAsString(StandardCharsets.UTF_8)).isEqualTo(200);
            drafts.add(json.readTree(saved.getContentAsByteArray()).path("data").path("id").asText());
        }
        assertThat(missing("member_levels")).contains("会员等级要配满六个，现在在用的有 0 个");
        RequestPostProcessor reviewer = nationwide("review", "settlement.config.manage");
        for (String draft : drafts) {
            activate(reviewer, "member_level", draft);
        }
        assertThat(missing("member_levels")).noneMatch(line -> line.contains("等级"));
    }

    @Test
    void singleShopTicketsNeedAServiceFeeRate() {
        assertThat(missing("ticket_service_fee")).as("没有单店门票").isEmpty();
        String bar = shop("bar", "甲酒吧");
        String draft = ticket("甲吧草稿票", bar);
        jdbc.update("UPDATE ticket_types SET status = 'draft', project_id = NULL WHERE id = ?", draft);
        String ladies = ticket("甲吧女士票", bar);
        assertThat(missing("ticket_service_fee")).containsExactlyInAnyOrder("「甲酒吧" + s + "」的「甲吧草稿票" + s + "」没有已生效的综合服务费",
                "「甲酒吧" + s + "」的「甲吧女士票" + s + "」没有已生效的综合服务费");

        serviceFee(bar, ladies);
        assertThat(missing("ticket_service_fee")).as("只给一张票单独配的").containsExactly("「甲酒吧" + s + "」的「甲吧草稿票" + s + "」没有已生效的综合服务费");
        serviceFee(bar, null);
        assertThat(missing("ticket_service_fee")).isEmpty();
    }

    /** 1100-R5（BSM:755「纯游乐票、纯游乐通票和演出票不收取娱乐平台公司的门票综合服务费」；BSM:521）：每张票按结算实际会用的那一行看有没有上下限，几张票用同一行只列一次。 */
    @Test
    void serviceFeesInUseNeedTheirBounds() {
        jdbc.update("UPDATE comprehensive_service_fee_configs SET min_fee_value = NULL, max_fee_value = NULL");
        benefit(ticket("游乐通票", null), "碰碰车", "virtual", shop("amusement", "游乐场"), null, null, null);
        assertThat(missing("ticket_service_fee")).as("只有纯游乐通票").isEmpty();

        String bar = shop("bar", "甲酒吧");
        benefit(ticket("畅玩票", null), "酒吧入场", "virtual", bar, null, null, null);
        assertThat(missing("ticket_service_fee")).containsExactly("通票「畅玩票" + s + "」的综合服务费还没定上限和下限");
        benefit(ticket("狂欢票", null), "酒吧入场", "virtual", bar, null, null, null);
        assertThat(missing("ticket_service_fee")).as("两张通票用平台同一行").singleElement().asString()
                .contains("通票「畅玩票" + s + "」", "通票「狂欢票" + s + "」", "、").endsWith("的综合服务费还没定上限和下限");
        serviceFee(null, null);
        assertThat(missing("ticket_service_fee")).as("本综合体带上下限的新版盖过平台那行").isEmpty();

        String ladies = ticket("甲吧女士票", bar);
        ticket("甲吧男士票", bar);
        serviceFee(bar, null);
        serviceFee(bar, ladies);
        assertThat(missing("ticket_service_fee")).isEmpty();
        jdbc.update("UPDATE comprehensive_service_fee_configs SET min_fee_value = NULL, max_fee_value = NULL WHERE ticket_type_id = ?", ladies);
        assertThat(missing("ticket_service_fee")).as("女士票用自己那条").containsExactly("「甲酒吧" + s + "」的「甲吧女士票" + s + "」的综合服务费还没定上限和下限");
    }

    @Test
    void shopRedeemedBenefitsNeedAnApprovedInternalPrice() {
        String bar = shop("bar", "甲酒吧");
        String type = ticket("畅玩票", null);
        giftCost(false);
        benefit(type, "欢迎酒", "physical", bar, null, "b200_wine_" + s, null);
        benefit(type, "入场", "virtual", null, null, null, null);
        benefit(type, "专属小食", "physical", null, bar, "b200_snack_" + s, "merchant_concession");
        assertThat(missing("entitlement_prices")).containsExactly("「畅玩票" + s + "」里的「欢迎酒" + s + "」没有获批生效的内部结算价");

        String draft = "b200_ipc_" + s;
        jdbc.update("INSERT INTO internal_price_catalog(id,item_code,merchant_id,category,item_name,price_cent,status,is_draft)"
                + " VALUES(?,?,?,'酒水','欢迎酒',800,'active',TRUE)", draft, "b200_wine_" + s, bar);
        assertThat(missing("entitlement_prices")).as("还没批准").hasSize(1);
        jdbc.update("UPDATE internal_price_catalog SET is_draft = FALSE WHERE id = ?", draft);
        assertThat(missing("entitlement_prices")).isEmpty();
    }

    /** 1091-R2（BSM:752「再扣掉赠送权益预估成本」）：含酒吧权益的通票没人配过时取到的是出厂那行（按票计 0 元）；有人定过的，填 0 也算。 */
    @Test
    void passTicketsWithBarBenefitsNeedAGiftCost() {
        String bar = shop("bar", "甲酒吧");
        benefit(ticket("畅玩票", null), "酒吧入场", "virtual", bar, null, null, null);
        benefit(ticket("游乐通票", null), "碰碰车", "virtual", shop("amusement", "游乐场"), null, null, null);
        benefit(ticket("甲吧票", bar), "入场", "virtual", bar, null, null, null);
        String unset = "通票「畅玩票" + s + "」还没定赠送权益预估成本";
        assertThat(missing("entitlement_prices")).as("纯游乐通票、单店票不扣这笔").containsExactly(unset);
        giftCost(true);
        assertThat(missing("entitlement_prices")).as("还是待审草案").containsExactly(unset);
        jdbc.update("UPDATE pass_gift_cost_configs SET is_draft = FALSE WHERE project_id = ?", project);
        assertThat(missing("entitlement_prices")).isEmpty();
    }

    @Test
    void customerTermsMustNoLongerBePlaceholders() {
        assertThat(missing("customer_terms")).as("发布包里现在还是占位").containsExactly("会员条款和隐私条款还是占位内容，没有换成法务定稿的正文");
        SalesGoLiveChecks published = new SalesGoLiveChecks(jdbc, null, null, new CustomerTerms(new MockEnvironment()), null, null, null, null);
        assertThat(published.byKey().get("customer_terms").apply(project)).isEmpty();
    }

    /** 511-R9（规矩 111「手续费是不能减免的」、规矩 112）：五种收款方式的通路费；已接的第三方售卖渠道，通路费和销售渠道费两样都要。填 0 等于没配。 */
    @Test
    void everyPaymentChannelInUseNeedsARouteFee() {
        jdbc.update("UPDATE channel_fee_configs SET fee_bps = 0, fixed_amount_cent = NULL WHERE fee_layer = 'sales' AND project_id IS NULL");
        String type = ticket("畅玩票", null);
        soldOn("meituan", type);
        String commission = "「美团」没有已生效的销售渠道费";
        assertThat(missing("route_fees")).containsExactly("「微信」没有已生效的通路费", "「支付宝」没有已生效的通路费", "「银联」没有已生效的通路费",
                "「聚合支付」没有已生效的通路费", "「刷卡」没有已生效的通路费", "「美团」没有已生效的通路费", commission);

        for (String channel : List.of("wechat", "alipay", "unionpay", "pos")) {
            routeFee(channel, false);
        }
        routeFee("aggregate_pay", false);
        jdbc.update("UPDATE channel_fee_configs SET status = 'scheduled' WHERE project_id = ? AND channel = 'aggregate_pay'", project);
        routeFee("meituan", true);
        assertThat(missing("route_fees")).as("聚合支付还没到生效日；美团那行还是待审草案")
                .containsExactly("「聚合支付」没有已生效的通路费", "「美团」没有已生效的通路费", commission);
        jdbc.update("UPDATE channel_fee_configs SET is_draft = FALSE, status = 'active' WHERE project_id = ?", project);
        assertThat(missing("route_fees")).as("只配了美团的通路费").containsExactly(commission);
        jdbc.update("UPDATE channel_fee_configs SET fee_bps = 0 WHERE project_id = ? AND channel = 'wechat'", project);
        assertThat(missing("route_fees")).as("通路费填 0 等于没配").containsExactly("「微信」没有已生效的通路费", commission);
        jdbc.update("UPDATE channel_fee_configs SET fee_bps = 60 WHERE project_id = ? AND channel = 'wechat'", project);

        String general = "UPDATE channel_fee_configs SET fee_bps = ?, fixed_amount_cent = ?, min_fee_value = 0, max_fee_value = 1000"
                + " WHERE fee_layer = 'sales' AND project_id IS NULL AND channel IS NULL";
        jdbc.update(general, 500, null);
        assertThat(missing("route_fees")).as("通用佣金 5%").isEmpty();
        jdbc.update(general, 0, 200);
        assertThat(missing("route_fees")).as("每张固定 2 元").isEmpty();
    }

    /** 1100-R4（BSM:521「未填写上下限的参数不得上线」）：在用的每条通路费、销售渠道费都要有上下限，补一条少一条；几个渠道用同一条通用行只列一次，没在卖的渠道不查。 */
    @Test
    void channelFeesInUseNeedTheirBounds() {
        jdbc.update("UPDATE channel_fee_configs SET status = 'inactive' WHERE project_id IS NULL AND channel IS NOT NULL");
        jdbc.update("UPDATE channel_fee_configs SET fee_bps = 500, fixed_amount_cent = NULL WHERE fee_layer = 'sales' AND project_id IS NULL AND channel IS NULL");
        String type = ticket("畅玩票", null);
        soldOn("meituan", type);
        soldOn("douyin", type);
        List<String> channels = List.of("wechat", "alipay", "unionpay", "aggregate_pay", "pos", "douyin", "meituan");
        channels.forEach(channel -> routeFee(channel, false));
        routeFee("koubei", false);
        jdbc.update("UPDATE channel_fee_configs SET min_fee_value = NULL, max_fee_value = NULL");
        List<String> expected = new ArrayList<>(List.of("微信", "支付宝", "银联", "聚合支付", "刷卡", "抖音", "美团").stream()
                .map(name -> "「" + name + "」的通路费还没定上限和下限").toList());
        String shared = "「抖音」、「美团」的销售渠道费还没定上限和下限";
        expected.add(shared);
        for (String channel : channels) {
            assertThat(missing("route_fees")).containsExactlyElementsOf(expected);
            jdbc.update("UPDATE channel_fee_configs SET min_fee_value = 1, max_fee_value = 1000 WHERE project_id = ? AND channel = ?", project, channel);
            expected.removeFirst();
        }
        assertThat(missing("route_fees")).containsExactly(shared);
        jdbc.update("UPDATE channel_fee_configs SET min_fee_value = 0, max_fee_value = 1000 WHERE fee_layer = 'sales' AND project_id IS NULL AND channel IS NULL");
        assertThat(missing("route_fees")).isEmpty();
    }

    @Test
    void refundsNeedSomeoneWithinReachWhoHasALimit() throws Exception {
        String bar = "酒吧退款：本综合体还没有哪个能办酒吧退款的在用账号填了退款额度";
        String finance = "财务退款：本综合体还没有哪个能办财务退款的在用账号填了退款额度";
        // 别的用例留下的人可能也管得到本综合体、也有额度，先在本事务里停掉
        jdbc.update("UPDATE access_users SET status = 'inactive'");
        assertThat(missing("refund_limits")).as("没有在营酒吧就不查酒吧退款").containsExactly(finance);
        shop("bar", "甲酒吧");
        assertThat(missing("refund_limits")).containsExactly(bar, finance);

        WebLoginFixture web = new WebLoginFixture(mvc, jdbc);
        String cashier = "b200_cas_" + s;
        String accountant = "b200_acc_" + s;
        web.staff(cashier, "staff", project, null, "bar.bill.refund");
        web.staff(accountant, "staff", project, null, "finance.refund.create");
        refundLimit("b200_nobody_" + s, "finance", 100000);
        refundLimit(cashier, "finance", 100000);
        refundLimit(accountant, "finance", 0);
        assertThat(missing("refund_limits")).as("额度给了办不了的人，或额度是 0").containsExactly(bar, finance);

        refundLimit(cashier, "bar", 100000);
        jdbc.update("UPDATE refund_authority_limits SET limit_amount_cent = 100000, is_draft = TRUE WHERE subject_id = ?", accountant);
        assertThat(missing("refund_limits")).as("只有在审草案的不算有额度（1136-R7）").containsExactly(finance);
        jdbc.update("UPDATE refund_authority_limits SET is_draft = FALSE WHERE subject_id = ?", accountant);
        assertThat(missing("refund_limits")).isEmpty();
        jdbc.update("UPDATE access_users SET status = 'disabled' WHERE id = ?", accountant);
        assertThat(missing("refund_limits")).containsExactly(finance);
    }

    /** 1100-R6（BSM:521「退款与授权的额度上限」「未填写上下限的参数不得上线」）：只看能办退款的人实际会用到的那条在用额度。 */
    @Test
    void refundLimitsInUseNeedTheirBounds() throws Exception {
        jdbc.update("UPDATE access_users SET status = 'inactive'");
        WebLoginFixture web = new WebLoginFixture(mvc, jdbc);
        String zhang = "b200_zha_" + s;
        String li = "b200_li_" + s;
        web.staff(zhang, "staff", project, null, "finance.refund.create");
        web.staff(li, "staff", project, null, "finance.refund.create");
        for (String[] who : new String[][] {{zhang, "张三"}, {li, "李四"}}) {
            jdbc.update("INSERT INTO staff_profiles(id,project_id,user_id,name,registration_status,status,employment_status) VALUES(?,?,?,?,'approved','active','employed')",
                    "p" + who[0], project, who[0], pii.encrypt(who[1]));
        }
        for (String user : List.of(zhang, li, "b200_nobody_" + s)) {
            refundLimit(user, "finance", 100000);
        }
        assertThat(missing("refund_limits")).isEmpty();
        jdbc.update("UPDATE refund_authority_limits SET min_limit_amount_cent = NULL, max_limit_amount_cent = NULL");
        assertThat(missing("refund_limits")).containsExactly("退款额度还没定上限和下限：「张三」、「李四」");

        jdbc.update("UPDATE refund_authority_limits SET min_limit_amount_cent = 0, max_limit_amount_cent = 1000000 WHERE subject_id = ?", li);
        assertThat(missing("refund_limits")).containsExactly("退款额度还没定上限和下限：「张三」");
        jdbc.update("INSERT INTO refund_authority_limits(id,subject_type,subject_id,refund_domain,limit_amount_cent,min_limit_amount_cent,max_limit_amount_cent,"
                + "project_id,is_draft) VALUES(?,'staff',?,'finance',50000,0,1000000,?,TRUE)", "b200_rld_" + s, zhang, project);
        assertThat(missing("refund_limits")).as("在审的草案不算（1136-R3）").containsExactly("退款额度还没定上限和下限：「张三」");
        refundLimit(zhang, "finance", 50000, project);
        assertThat(missing("refund_limits")).as("本综合体单独定的那条先用").isEmpty();
    }

    @Test
    void servicePayCodeMustBeFilled() {
        String jia = shop("bar", "甲酒吧");
        String yi = shop("bar", "乙酒吧");
        shop("catering", "面馆");
        String elsewhere = "b200_prj_x_" + s;
        jdbc.update("INSERT INTO projects(id,venue_type,name,status,created_at,updated_at) VALUES(?,'complex',?,'active',now(),now())", elsewhere, "别的综合体" + s);
        jdbc.update("UPDATE merchants SET project_id = ? WHERE id = ?", elsewhere, shop("bar", "别处酒吧"));
        assertThat(missing("service_pay_code")).containsExactlyInAnyOrder("「甲酒吧" + s + "」还没有填公司收款码", "「乙酒吧" + s + "」还没有填公司收款码");

        jdbc.update("INSERT INTO service_pay_config(bar_id, qr_content) VALUES (?, '甲店收款码'), (?, '')", jia, yi);
        assertThat(missing("service_pay_code")).containsExactly("「乙酒吧" + s + "」还没有填公司收款码");
        jdbc.update("UPDATE merchants SET status = 'inactive' WHERE id = ?", yi);
        assertThat(missing("service_pay_code")).isEmpty();
    }

    private List<String> missing(String key) {
        List<String> missing = new ArrayList<>();
        assertThatCode(() -> missing.addAll(checks.byKey().get(key).apply(project))).as(key).doesNotThrowAnyException();
        return missing;
    }

    private MockHttpServletResponse order(RequestPostProcessor clerk, String type) throws Exception {
        return mvc.perform(post("/api/v1/ticketing/orders").with(clerk).contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(Map.of("idempotency_key", "b200-order-" + (++seq) + "-" + s, "ticket_type_id", type, "quantity", 1,
                        "sales_channel", "admin")).getBytes(StandardCharsets.UTF_8))).andReturn().getResponse();
    }

    private String shop(String type, String name) {
        String id = "b200_m" + (++seq) + "_" + s;
        jdbc.update("INSERT INTO merchants(id,merchant_name,merchant_type,project_id,status,created_at,updated_at) VALUES(?,?,?,?,'active',now(),now())",
                id, name + s, type, project);
        return id;
    }

    private String ticket(String name, String bar) {
        String id = "b200_t" + (++seq) + "_" + s;
        jdbc.update("INSERT INTO ticket_types(id,ticket_name,project_id,bar_id,base_calendar_price_mode,weekday_price_cent,weekend_price_cent,holiday_price_cent,"
                + " stock_required,status,validity_days,refundable,created_at,updated_at) VALUES(?,?,?,?,'flat',10000,10000,10000,FALSE,'published',7,TRUE,now(),now())",
                id, name + s, project, bar);
        return id;
    }

    private void benefit(String type, String name, String kind, String merchant, String exclusive, String itemCode, String costBearer) {
        String id = "b200_e" + (++seq) + "_" + s;
        jdbc.update("INSERT INTO entitlement_templates(id,name,entitlement_type,default_total_times,default_value_cent,status,entitlement_kind,consumption_window,"
                + " merchant_id,exclusive_merchant_id,catalog_item_code,created_at,updated_at) VALUES(?,?,'ticket',1,1000,'active',?,'per_use',?,?,?,now(),now())",
                id, name + s, kind, merchant, exclusive, itemCode);
        jdbc.update("INSERT INTO ticket_type_entitlements(id,ticket_type_id,entitlement_template_id,quantity,total_times,num_people,cost_bearer,created_at,updated_at)"
                + " VALUES(?,?,?,1,1,1,?,now(),now())", "b" + id, type, id, costBearer == null ? "platform_funded" : costBearer);
    }

    private void config(String kind, String type, String projectId, String format, String payload, String status, Instant effective) {
        jdbc.update("INSERT INTO ticket_reward_config_versions(id,kind,ticket_type_id,project_id,business_format,version,payload,effective_at,published_at,status,"
                + " created_by,created_at,approved_at) VALUES(?,?,?,?,?,?,?::jsonb,?,?,?,'上线核对夹具',now(),now())", "b200_c" + (++seq) + "_" + s, kind, type,
                projectId, format, "V" + (System.nanoTime() % 1_000_000) + ".01", payload, Timestamp.from(effective),
                Timestamp.from(effective.minusSeconds(60)), status);
    }

    /** 别的用例留在库里的全国级规则也算已生效，先在本事务里撤下。 */
    private void withdraw(String kind) {
        AppendOnlyTestBypass.updateOnTable(jdbc, "ticket_reward_config_versions", "ticket_reward_config_immutable",
                "UPDATE ticket_reward_config_versions SET status = 'rejected' WHERE kind = ?", kind);
    }

    private void level(int rank, long threshold) {
        jdbc.update("INSERT INTO customer_member_levels(id,level_code,level_name,level_rank,upgrade_threshold,min_upgrade_threshold,max_upgrade_threshold,"
                + "min_point_multiplier_basis_points,max_point_multiplier_basis_points,status) VALUES(?,?,?,?,?,0,100000,1,100000,'active')",
                "b200_l" + rank + "_" + s, "L" + rank + "_" + s, "等级" + rank, rank, threshold);
    }

    /** 岗位勾了「可以查看全部项目」的员工，持有一个权限。 */
    private RequestPostProcessor nationwide(String tag, String code) throws Exception {
        RequestPostProcessor login = new WebLoginFixture(mvc, jdbc).staff("b200_" + tag + "_" + s, "staff", project, null, code);
        jdbc.update("UPDATE roles SET view_all_projects = TRUE WHERE id = ?", "role_b200_" + tag + "_" + s);
        return login;
    }

    private void activate(RequestPostProcessor who, String type, String id) throws Exception {
        MockHttpServletResponse response = mvc.perform(post("/api/v1/settlement/config/" + type + "/" + id + "/activate").with(who)
                .contentType(MediaType.APPLICATION_JSON).content("{\"idempotency_key\":\"b200-act-" + (++seq) + "-" + s + "\"}")).andReturn().getResponse();
        assertThat(response.getStatus()).as(response.getContentAsString(StandardCharsets.UTF_8)).isEqualTo(200);
    }

    /** 页面「连续签到阶梯奖励」保存：综合体编号留空，不送的填 0 分。 */
    private MockHttpServletResponse saveTier(RequestPostProcessor who, int days) throws Exception {
        Map<String, Object> body = new HashMap<>();
        body.put("effective_from", businessDays.businessDate(null, null, Instant.now()).toString());
        body.put("project_id", "");
        body.put("streak_days", days);
        body.put("award_points", 0);
        body.put("min_award_points", 0);
        body.put("max_award_points", 0);
        return mvc.perform(post("/api/v1/loyalty/config/check-in-tiers").with(who).contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(body))).andReturn().getResponse();
    }

    /** projectId 为空＝全平台档位；不送的填 0 分。 */
    private void checkInTier(String projectId) {
        jdbc.update("INSERT INTO customer_check_in_tiers(id,project_id,streak_days,award_points,min_award_points,max_award_points) VALUES(?,?,7,0,0,100)",
                "b200_ci" + (++seq) + "_" + s, projectId);
    }

    private void giftCost(boolean draft) {
        jdbc.update("INSERT INTO pass_gift_cost_configs(id,project_id,prededuct_mode,ticket_gift_amount_cent,is_draft) VALUES(?,?,'by_ticket_amount',0,?)",
                "b200_g" + (++seq) + "_" + s, project, draft);
    }

    private void serviceFee(String bar, String type) {
        jdbc.update("INSERT INTO comprehensive_service_fee_configs(id,project_id,merchant_id,ticket_type_id,fee_bps,min_fee_value,max_fee_value,status,is_draft)"
                + " VALUES(?,?,?,?,500,0,1000,'active',FALSE)",
                "b200_f" + (++seq) + "_" + s, project, bar, type);
    }

    private void routeFee(String channel, boolean draft) {
        jdbc.update("INSERT INTO channel_fee_configs(id,project_id,fee_layer,channel,fee_bps,min_fee_value,max_fee_value,status,is_draft)"
                + " VALUES(?,?,'route',?,60,0,1000,'active',?)",
                "b200_r" + (++seq) + "_" + s, project, channel, draft);
    }

    private void refundLimit(String user, String domain, long cents) {
        refundLimit(user, domain, cents, null);
    }

    /** projectId 为空＝全平台通用的额度。 */
    private void refundLimit(String user, String domain, long cents, String projectId) {
        jdbc.update("INSERT INTO refund_authority_limits(id,subject_type,subject_id,refund_domain,limit_amount_cent,min_limit_amount_cent,max_limit_amount_cent,"
                + "project_id,status) VALUES(?,'staff',?,?,?,0,1000000,?,'active')", "b200_rl" + (++seq) + "_" + s, user, domain, cents, projectId);
    }

    /** 票已和第三方售卖渠道的商品对应上。 */
    private void soldOn(String channel, String type) {
        jdbc.update("INSERT INTO integration_channel_ticket_type_map(id,provider_code,channel,external_product_id,ticket_type_id,status,created_at,updated_at)"
                + " VALUES(?,'b200',?,?,?,'active',now(),now())", "b200_map" + (++seq) + "_" + s, channel, "b200_ext" + seq + "_" + s, type);
    }
}
