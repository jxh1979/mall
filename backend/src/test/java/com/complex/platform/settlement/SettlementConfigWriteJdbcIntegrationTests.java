package com.complex.platform.settlement;

// 文件版本：V0.13

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.complex.platform.analytics.AnalyticsRepository;
import com.complex.platform.analytics.OperatingParamsService;
import com.complex.platform.analytics.RevenueAttributionRuleRequest;
import com.complex.platform.common.api.ApiException;
import com.complex.platform.settlement.SettlementConfigWriteRequests.ArchiveRequest;
import com.complex.platform.settlement.SettlementConfigWriteRequests.ChannelFeeRequest;
import com.complex.platform.settlement.SettlementConfigWriteRequests.ComboDiscountRequest;
import com.complex.platform.settlement.SettlementConfigWriteRequests.ComprehensiveServiceFeeRequest;
import com.complex.platform.settlement.SettlementConfigWriteRequests.DistributionMethodRequest;
import com.complex.platform.settlement.SettlementConfigWriteRequests.MerchantRateRequest;
import com.complex.platform.settlement.SettlementConfigWriteRequests.PassGiftCostRequest;
import com.complex.platform.settlement.SettlementConfigWriteRequests.RankTierInput;
import com.complex.platform.settlement.SettlementConfigWriteRequests.RankTiersRequest;
import com.complex.platform.settlement.SettlementConfigWriteRequests.RevenueStreamAttributionRequest;
import com.complex.platform.support.TestSecurityActors;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Transactional;

/**
 * 结算配置中心批1 写入面验收(V329):Path 2 草案/生效并存保值、排名区间覆盖守卫、fail-loud finder 收敛、
 * 软删(软替换留档)、差人转正(SELF_ACTIVATION_FORBIDDEN)、归因规则 Path 2。
 *
 * <p>⚠️ 走真实 Flyway 迁移库(complex_test);<b>本类须在 B1-8 临时库串行跑</b>,勿与其它 Flyway 集成测试并发。
 * {@code @Transactional} = 每用例结束自动回滚:含删全表的 fail-loud 用例不污染库/不影响用例次序。本轮仅 test-compile,不执行。
 * <p>差人转正:起草用 {@code DRAFTER}、复核转正用 {@code APPROVER}(二者不同,否则 403)。
 * <p>第十八批 BQ 段第 371 条 371-R1:六类单行涉钱配置落草案带次日生效起始日期({@link #next}),批准后待生效,
 * 用例经 {@link #activate} 批准后按次日调到日转正再读新值(断言意图不变)。
 */
@SpringBootTest(properties = {
        "spring.datasource.url=${SETTLE_TEST_DB_URL:jdbc:postgresql://127.0.0.1:5432/complex_test}",
        "spring.datasource.username=complex",
        "spring.datasource.password=${COMPLEX_DATABASE_PASSWORD:complex_dev_pwd}"
})
@Transactional
class SettlementConfigWriteJdbcIntegrationTests {

    private static final String DRAFTER = "drafter_scw";
    private static final String APPROVER = "approver_scw";
    private static final String PROJECT = "proj_scw_it";
    private static final String MERCHANT = "merch_scw_it";
    // S2:综合服务费第三维=票种(V365)。费率规则有 FK → ticket_types,故用例里得有一个真票种。
    private static final String TICKET_TYPE = "tt_scw_it";

    @Autowired
    private SettlementConfigWriteService writeService;

    @Autowired
    private JdbcSettlementBillRepository billRepository;

    @Autowired
    private RevenueStreamAttributionRepository attributionRepository;

    @Autowired
    private OperatingParamsService operatingParamsService;

    @Autowired
    private AnalyticsRepository analyticsRepository;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired
    private SettlementConfigScheduledActivationService activation;

    @Autowired
    private com.complex.platform.common.BusinessDayResolver businessDays;

    /** 371-R1:次日(按平台默认营业日;本类项目、商户未设营业日,与之相同)。 */
    private String next;

    @BeforeEach
    void setUp() {
        TestSecurityActors.asPlatformAdmin();
        next = businessDays.businessDate(null, null, java.time.Instant.now()).plusDays(1).toString();
        cleanupProjectRows();
        // @Transactional 用例结束回滚,无需清理。
        jdbcTemplate.update(
                "INSERT INTO ticket_types (id, ticket_name, base_calendar_price_mode, stock_required, status,"
                        + " created_at, updated_at) VALUES (?, '结算配置写入面测试票种', 'fixed_price', FALSE, 'active',"
                        + " now(), now()) ON CONFLICT (id) DO NOTHING",
                TICKET_TYPE);
    }

    @AfterEach
    void tearDown() {
        cleanupProjectRows();
        TestSecurityActors.clear();
    }

    private void cleanupProjectRows() {
        // S4:platform_retention_rules 已停用,写入面不再产生该表行,清理表清单同步删除。
        for (String table : List.of("ticket_distribution_rank_tiers",
                "ticket_distribution_configs", "ticket_distribution_merchant_rates",
                "comprehensive_service_fee_configs", "ticket_combo_discount_configs",
                "channel_fee_configs", "revenue_stream_attribution", "pass_gift_cost_configs")) {
            jdbcTemplate.update("DELETE FROM " + table + " WHERE project_id = ?", PROJECT);
        }
    }

    private String draftRowId(String table) {
        return jdbcTemplate.queryForObject(
                "SELECT id FROM " + table + " WHERE project_id = ? AND is_draft = TRUE AND status = 'active' LIMIT 1",
                String.class, PROJECT);
    }

    /** Path 2 保值核心(S4 起以综合服务费为样本,原留存表已停用):草案期读侧仍读旧生效值;转正后才切换(差人)。 */
    @Test
    void serviceFeeDraftDoesNotAffectEffectiveUntilActivated() {
        writeService.saveComprehensiveServiceFee(
                new ComprehensiveServiceFeeRequest("k1", PROJECT, null, null, 3000, null, null, next, 1L, 10000L), DRAFTER);
        // 草案不被读,回退全局默认(2000 = V370 等价保值种子:原池内 20% 留存平移为费率)
        assertThat(billRepository.findComprehensiveServiceFee(PROJECT, null, null).feeBps()).isEqualTo(2000);

        activate("comprehensive_service_fee",
                draftRowId("comprehensive_service_fee_configs"), APPROVER);
        assertThat(billRepository.findComprehensiveServiceFee(PROJECT, null, null).feeBps()).isEqualTo(3000);

        writeService.saveComprehensiveServiceFee(
                new ComprehensiveServiceFeeRequest("k2", PROJECT, null, null, 5000, null, null, next, 1L, 10000L), DRAFTER);
        // 保值:草案期读侧仍旧生效
        assertThat(billRepository.findComprehensiveServiceFee(PROJECT, null, null).feeBps()).isEqualTo(3000);

        activate("comprehensive_service_fee",
                draftRowId("comprehensive_service_fee_configs"), APPROVER);
        assertThat(billRepository.findComprehensiveServiceFee(PROJECT, null, null).feeBps()).isEqualTo(5000);
    }

    /**
     * 第十八批第 3 条（BSM L749「渠道费用分两层、性质不同不可混用」）：按前端真实请求形状（蛇形键）提交，同项目同渠道码 wechat 的
     * 通路费与销售渠道费各落一行草案、互不覆盖；转正后两层各自生效。通路费只按比例、必须指明支付通路。
     */
    @Test
    void routeAndSalesLayersOfSameChannelAreKeptApart() throws Exception {
        var json = new com.fasterxml.jackson.databind.ObjectMapper()
                .setPropertyNamingStrategy(com.fasterxml.jackson.databind.PropertyNamingStrategies.SNAKE_CASE)
                .configure(com.fasterxml.jackson.databind.DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false);
        writeService.saveChannelFee(json.readValue("""
                {"idempotency_key":"lr1","project_id":"%s","fee_layer":"route","channel":"wechat","fee_bps":60,"min_fee_value":1,"max_fee_value":100,"effective_from":"%s"}
                """.formatted(PROJECT, next), ChannelFeeRequest.class), DRAFTER);
        writeService.saveChannelFee(json.readValue("""
                {"idempotency_key":"ls1","project_id":"%s","fee_layer":"sales","channel":"wechat","fee_bps":500,"min_fee_value":1,"max_fee_value":1000,"effective_from":"%s"}
                """.formatted(PROJECT, next), ChannelFeeRequest.class), DRAFTER);

        assertThat(jdbcTemplate.queryForObject("""
                SELECT count(*) FROM channel_fee_configs
                 WHERE project_id = ? AND channel = 'wechat' AND is_draft = TRUE AND status = 'active'""",
                Integer.class, PROJECT)).as("同渠道码两层各一行草案、互不覆盖").isEqualTo(2);
        for (String id : jdbcTemplate.queryForList(
                "SELECT id FROM channel_fee_configs WHERE project_id = ? AND is_draft = TRUE AND status = 'active'",
                String.class, PROJECT)) {
            activate("channel_fee", id, APPROVER);
        }
        assertThat(jdbcTemplate.queryForObject("""
                SELECT fee_bps FROM channel_fee_configs
                 WHERE project_id = ? AND channel = 'wechat' AND fee_layer = 'route' AND is_draft = FALSE AND status = 'active'""",
                Integer.class, PROJECT)).isEqualTo(60);
        assertThat(billRepository.findChannelFee(PROJECT, "wechat").feeBps()).as("销售渠道费读口只读销售层").isEqualTo(500);

        assertThatThrownBy(() -> writeService.saveChannelFee(json.readValue("""
                {"idempotency_key":"lr2","project_id":"%s","fee_layer":"route","channel":"alipay","fee_bps":0,"fixed_amount_cent":100}
                """.formatted(PROJECT), ChannelFeeRequest.class), DRAFTER))
                .as("通路费不配每张票固定金额").isInstanceOf(ApiException.class);
        assertThatThrownBy(() -> writeService.saveChannelFee(json.readValue("""
                {"idempotency_key":"lr3","project_id":"%s","fee_layer":"route","fee_bps":60}
                """.formatted(PROJECT), ChannelFeeRequest.class), DRAFTER))
                .as("通路费必须指明支付通路").isInstanceOf(ApiException.class);
        assertThatThrownBy(() -> writeService.saveChannelFee(json.readValue("""
                {"idempotency_key":"lx1","project_id":"%s","channel":"meituan","fee_bps":60}
                """.formatted(PROJECT), ChannelFeeRequest.class), DRAFTER))
                .as("费用层必填").isInstanceOf(ApiException.class);
    }

    /** 分配方式/渠道费/综合服务费/套票折扣:草案期读侧不变,转正后切换(逐类型证伪 Path 2)。 */
    @Test
    void otherSingleRowTypesDraftThenActivate() {
        // S9:超池特批有效期与分配方式同表同草案闸——草案期读侧仍是全局默认 3 个月,转正后才切 6 天。
        //   V368:单位可配到「天」,这里顺带证伪「配 3 天不会被下限顶成 1 个月」。
        //   S8 语义收窄(V374):method_type 仅指第二段方式,只剩 by_rank_tier 合法——Path 2 的
        //   草案/转正切换观测点改由同表的特批有效期承担(3 个月 → 6 天)。
        writeService.saveDistributionMethod(
                new DistributionMethodRequest("d1", PROJECT, "by_rank_tier", 6, "day", 1, 90, next), DRAFTER);
        assertThat(billRepository.findDistributionMethod(PROJECT)).isEqualTo("by_rank_tier");
        assertThat(billRepository.findSpecialApprovalTerm(PROJECT).label()).isEqualTo("3 个月");
        activate("distribution_method", draftRowId("ticket_distribution_configs"), APPROVER);
        assertThat(billRepository.findDistributionMethod(PROJECT)).isEqualTo("by_rank_tier");
        assertThat(billRepository.findSpecialApprovalTerm(PROJECT).label()).isEqualTo("6 天");

        writeService.saveChannelFee(new ChannelFeeRequest("c1", PROJECT, "sales", null, 500, null, next, 1L, 10000L), DRAFTER);
        assertThat(billRepository.findChannelFee(PROJECT).feeBps()).isZero();
        activate("channel_fee", draftRowId("channel_fee_configs"), APPROVER);
        assertThat(billRepository.findChannelFee(PROJECT).feeBps()).isEqualTo(500);

        // V381:渠道专属「每张票固定金额」草案期不生效(该渠道仍落回刚转正的通用 500bps),转正后切固定额。
        writeService.saveChannelFee(new ChannelFeeRequest("c2", PROJECT, "sales", "meituan", 0, 700L, next, 1L, 10000L), DRAFTER);
        assertThat(billRepository.findChannelFee(PROJECT, "meituan").feeBps()).isEqualTo(500);
        assertThat(billRepository.findChannelFee(PROJECT, "meituan").fixedAmountCent()).isNull();
        activate("channel_fee", draftRowId("channel_fee_configs"), APPROVER);
        assertThat(billRepository.findChannelFee(PROJECT, "meituan").fixedAmountCent()).isEqualTo(700L);
        assertThat(billRepository.findChannelFee(PROJECT, "meituan").feeBps()).isZero();

        writeService.saveComprehensiveServiceFee(
                new ComprehensiveServiceFeeRequest("s1", PROJECT, null, null, 250, null, null, next, 1L, 10000L), DRAFTER);
        // 草案不被读 → 回落全局默认 2000(V370 等价保值种子)
        assertThat(billRepository.findComprehensiveServiceFee(PROJECT, null, null).feeBps()).isEqualTo(2000);
        activate("comprehensive_service_fee",
                draftRowId("comprehensive_service_fee_configs"), APPROVER);
        assertThat(billRepository.findComprehensiveServiceFee(PROJECT, null, null).feeBps()).isEqualTo(250);

        // 第十八批 AW 段 339-R1：通票凑整参数只配全平台一行，误差与上下限同填。
        writeService.saveComboDiscount(new ComboDiscountRequest("b1", null, 300L, 100L, 800L, null, next), DRAFTER);
        assertThat(billRepository.findComboDiscountConfig().roundingToleranceCent()).isEqualTo(500L);
        activate("combo_discount", jdbcTemplate.queryForObject("SELECT id FROM ticket_combo_discount_configs"
                + " WHERE project_id IS NULL AND is_draft = TRUE AND status = 'active'", String.class), APPROVER);
        assertThat(billRepository.findComboDiscountConfig().roundingToleranceCent()).isEqualTo(300L);
        assertThat(billRepository.findComboDiscountConfig().roundingToleranceMaxCent()).isEqualTo(800L);
    }

    /** V336 综合服务费月度封顶写侧往返:写(含封顶)→ 转正 → 读侧 monthlyCapAmountCent 落库(草案期不生效)。 */
    @Test
    void comprehensiveServiceFeeMonthlyCapDraftThenActivate() {
        writeService.saveComprehensiveServiceFee(
                new ComprehensiveServiceFeeRequest("cap1", PROJECT, MERCHANT, TICKET_TYPE, 1000, null, 5000L, next, 1L, 10000L), DRAFTER);
        // 草案期读侧仍回退全局默认(无封顶、费 0),保值
        assertThat(billRepository.findComprehensiveServiceFee(PROJECT, MERCHANT, TICKET_TYPE).monthlyCapAmountCent())
                .isNull();
        activate("comprehensive_service_fee",
                draftRowId("comprehensive_service_fee_configs"), APPROVER);
        var cfg = billRepository.findComprehensiveServiceFee(PROJECT, MERCHANT, TICKET_TYPE);
        assertThat(cfg.feeBps()).isEqualTo(1000);
        assertThat(cfg.monthlyCapAmountCent()).isEqualTo(5000L); // 封顶值落库并生效
    }

    /**
     * S2(V365)换维往返:按「项目 × 商户 × 票种」写草案 → 转正 → 读侧按票种精确命中;
     * 换个票种查同一商户 → 落不到这条规则(回落全局默认 0),证明第三维真的是票种而不是「配了就全都收」。
     */
    @Test
    void comprehensiveServiceFeeScopedByTicketType_roundTrip() {
        String otherTicketType = "tt_scw_it_other";
        jdbcTemplate.update(
                "INSERT INTO ticket_types (id, ticket_name, base_calendar_price_mode, stock_required, status,"
                        + " created_at, updated_at) VALUES (?, '另一个票种', 'fixed_price', FALSE, 'active', now(), now())"
                        + " ON CONFLICT (id) DO NOTHING",
                otherTicketType);

        writeService.saveComprehensiveServiceFee(
                new ComprehensiveServiceFeeRequest("tt1", PROJECT, MERCHANT, TICKET_TYPE, 1500, null, null, next, 1L, 10000L), DRAFTER);
        activate("comprehensive_service_fee",
                draftRowId("comprehensive_service_fee_configs"), APPROVER);

        assertThat(billRepository.findComprehensiveServiceFee(PROJECT, MERCHANT, TICKET_TYPE).feeBps()).isEqualTo(1500);
        // 同项目同商户、换个票种 → 命中不到该规则,回落全局默认(2000,V370 等价保值种子)。
        assertThat(billRepository.findComprehensiveServiceFee(PROJECT, MERCHANT, otherTicketType).feeBps())
                .isEqualTo(2000);
    }

    /** V381:渠道费比例与每张票固定金额同请求双配 → 中文 400(写入面先拦,不让它撞 chk_cfc_fee_mode 变成 500)。 */
    @Test
    void channelFeeRejectsBothRateAndFixedAmount() {
        assertThatThrownBy(() -> writeService.saveChannelFee(
                new ChannelFeeRequest("cboth", PROJECT, "sales", null, 100, 100L, next, 1L, 10000L), DRAFTER))
                .isInstanceOf(ApiException.class)
                .hasMessageContaining("二选一");
    }

    /**
     * 511-R8（BSM:749「都要计通路费，不得减免」）：通路费比例填 0、具体渠道的销售渠道费比例与固定额都为 0，等于免收，一律 400；
     * 不写渠道的销售渠道费通用行照旧可为 0（出厂行就是 0，缺配由上线检查拦）。
     */
    @Test
    void channelFeeOfZeroIsRejectedExceptOnTheFallbackRow() {
        writeService.saveChannelFee(new ChannelFeeRequest("z1", PROJECT, "route", "wechat", 1, null, next, 1L, 10000L), DRAFTER);
        writeService.saveChannelFee(new ChannelFeeRequest("z2", PROJECT, "sales", "meituan", 0, 200L, next, 1L, 10000L), DRAFTER);
        writeService.saveChannelFee(new ChannelFeeRequest("z3", PROJECT, "sales", null, 0, null, next, 0L, 0L), DRAFTER);
        assertThat(jdbcTemplate.queryForObject("SELECT count(*) FROM channel_fee_configs WHERE project_id = ? AND is_draft = TRUE AND status = 'active'",
                Integer.class, PROJECT)).isEqualTo(3);

        for (ChannelFeeRequest zero : List.of(new ChannelFeeRequest("z4", PROJECT, "route", "alipay", 0, null, next, 1L, 10000L),
                new ChannelFeeRequest("z5", PROJECT, "sales", "douyin", 0, null, next, 1L, 10000L),
                new ChannelFeeRequest("z6", PROJECT, "sales", "douyin", 0, 0L, next, 1L, 10000L))) {
            assertThatThrownBy(() -> writeService.saveChannelFee(zero, DRAFTER)).as(zero.toString())
                    .isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.code()).isEqualTo("VALIDATION_FAILED"))
                    .hasMessageContaining("大于 0");
        }
    }

    /** S2:票种填了个不存在的 id → 中文 400(不让它撞 FK 变成 500,业务人员看得懂哪里填错了)。 */
    @Test
    void comprehensiveServiceFeeRejectsUnknownTicketType() {
        assertThatThrownBy(() -> writeService.saveComprehensiveServiceFee(
                new ComprehensiveServiceFeeRequest("bad1", PROJECT, MERCHANT, "tt_not_exist", 1000, null, null, next, 1L, 10000L),
                DRAFTER))
                .isInstanceOf(ApiException.class)
                .hasMessageContaining("票种不存在");
    }

    /**
     * merchant-rate:草案期无生效行;转正后生效行带 rule_type(S8/V374)。第十八批第 2 条起第一段名单随分账方案版本固化进池快照,
     * 本表引擎已停读(见 SettlementDistributionSchemeJdbcIntegrationTests),这里只核写入口本身。
     */
    @Test
    void merchantRateDraftThenActivate() {
        writeService.saveMerchantRate(new MerchantRateRequest("m1", PROJECT, MERCHANT, 500L, null), DRAFTER);
        assertThat(activeMerchantRates()).isEmpty();
        writeService.activateDraft("merchant_rate", draftRowId("ticket_distribution_merchant_rates"), APPROVER);
        var rule = activeMerchantRates().getFirst();
        assertThat(((Number) rule.get("per_guest_cent")).longValue()).isEqualTo(500L);
        // 写入口按「填了哪列」推导 rule_type(每客单价)——第一段固定规则显式二选一。
        assertThat(rule.get("rule_type")).isEqualTo(JdbcSettlementBillRepository.RULE_PER_GUEST);
        assertThat(rule.get("fixed_amount_cent")).isNull();
    }

    private List<java.util.Map<String, Object>> activeMerchantRates() {
        return jdbcTemplate.queryForList("""
                SELECT rule_type, per_guest_cent, fixed_amount_cent FROM ticket_distribution_merchant_rates
                 WHERE project_id = ? AND merchant_id = ? AND status = 'active' AND is_draft = FALSE""", PROJECT, MERCHANT);
    }

    /**
     * FS-024（ENUM L195「未指定的不得开通任何结算与分账」）：业态为「其他」且档案未指定主管公司的商户，
     * 商户分账固定规则与内部结算价目录两个写入口一律 409 MERCHANT_SUPERVISING_COMPANY_MISSING；指定后放行。
     */
    @Test
    void otherFormatMerchantWithoutSupervisingCompanyCannotOpenSettlementOrDistribution() {
        String merchant = "merch_scw_other_" + System.nanoTime();
        jdbcTemplate.update("INSERT INTO merchants (id, merchant_name, merchant_type, status, created_at, updated_at)"
                + " VALUES (?, '其他业态商户', 'other', 'active', now(), now())", merchant);
        assertThatThrownBy(() -> writeService.saveMerchantRate(
                new MerchantRateRequest("mo1", PROJECT, merchant, 500L, null), DRAFTER))
                .isInstanceOfSatisfying(ApiException.class,
                        e -> assertThat(e.code()).isEqualTo("MERCHANT_SUPERVISING_COMPANY_MISSING"));
        assertThatThrownBy(() -> writeService.saveInternalPriceItem(
                new SettlementConfigWriteRequests.InternalPriceItemRequest("mo2", null, merchant, "spirit", "FS024 商品", 1000L),
                DRAFTER))
                .isInstanceOfSatisfying(ApiException.class,
                        e -> assertThat(e.code()).isEqualTo("MERCHANT_SUPERVISING_COMPANY_MISSING"));
        assertThat(jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM ticket_distribution_merchant_rates WHERE merchant_id = ?", Integer.class, merchant))
                .isZero();

        jdbcTemplate.update("INSERT INTO business_entities (id, entity_name, entity_role, status, created_at, updated_at)"
                + " VALUES ('be_scw_city', '城市项目公司', 'project_company', 'active', now(), now()) ON CONFLICT (id) DO NOTHING");
        jdbcTemplate.update("UPDATE merchants SET supervising_company_id = 'be_scw_city',"
                + " supervising_company_reason = '无对应经营域' WHERE id = ?", merchant);
        writeService.saveMerchantRate(new MerchantRateRequest("mo3", PROJECT, merchant, 500L, null), DRAFTER);
        assertThat(writeService.saveInternalPriceItem(
                new SettlementConfigWriteRequests.InternalPriceItemRequest("mo4", null, merchant, "spirit", "FS024 商品", 1000L,
                        null, java.time.LocalDate.now(com.complex.platform.common.LocalZone.ID).plusDays(1).toString()),
                DRAFTER)).startsWith("sku_");
    }

    /**
     * 第 75 条 75-R4(ENUM L52「初始有效期不超过后台配置的上限（业务参数，按项目可配，出厂默认三个月，须同时配置上下限）」):
     * 短期经营激励单次有效期上限按前端真实请求形状(蛇形键)提交——缺下限、或数值不在上下限内 400;四项齐全落草案,
     * 转正后本项目取项目值(带上下限),他项目仍取全局出厂 3 个月。
     */
    @Test
    void incentiveTermLimitNeedsBothBoundsPerProject() throws Exception {
        var json = new com.fasterxml.jackson.databind.ObjectMapper()
                .setPropertyNamingStrategy(com.fasterxml.jackson.databind.PropertyNamingStrategies.SNAKE_CASE)
                .configure(com.fasterxml.jackson.databind.DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false);
        assertValidationFailed(() -> writeService.saveDistributionMethod(json.readValue("""
                {"idempotency_key":"it1","project_id":"%s","method_type":"by_rank_tier","special_approval_term_value":2,
                 "special_approval_term_unit":"month","special_approval_term_max_value":6}
                """.formatted(PROJECT), DistributionMethodRequest.class), DRAFTER));
        assertValidationFailed(() -> writeService.saveDistributionMethod(json.readValue("""
                {"idempotency_key":"it2","project_id":"%s","method_type":"by_rank_tier","special_approval_term_value":7,
                 "special_approval_term_unit":"month","special_approval_term_min_value":1,"special_approval_term_max_value":6}
                """.formatted(PROJECT), DistributionMethodRequest.class), DRAFTER));

        writeService.saveDistributionMethod(json.readValue("""
                {"idempotency_key":"it3","project_id":"%s","method_type":"by_rank_tier","special_approval_term_value":2,
                 "special_approval_term_unit":"month","special_approval_term_min_value":1,"special_approval_term_max_value":6,
                 "effective_from":"%s"}
                """.formatted(PROJECT, next), DistributionMethodRequest.class), DRAFTER);
        activate("distribution_method", draftRowId("ticket_distribution_configs"), APPROVER);

        assertThat(billRepository.findSpecialApprovalTerm(PROJECT).label()).isEqualTo("2 个月");
        assertThat(jdbcTemplate.queryForObject("""
                SELECT special_approval_term_min_value || '-' || special_approval_term_max_value FROM ticket_distribution_configs
                 WHERE project_id = ? AND is_draft = FALSE AND status = 'active'""", String.class, PROJECT)).isEqualTo("1-6");
        assertThat(billRepository.findSpecialApprovalTerm("proj_scw_other").label()).as("他项目取全局出厂值").isEqualTo("3 个月");
    }

    /** S8 写入口收窄:①方式只剩 by_rank_tier(第二段);②每客单价/固定额严格二选一,双填双空均拒。 */
    @Test
    void s8NarrowedWriteGatesRejectLegacyMethodAndAmbiguousRate() {
        // 旧项目级方式已由商户级固定规则取代 → 写入口 400。
        assertValidationFailed(() -> writeService.saveDistributionMethod(
                new DistributionMethodRequest("dx", PROJECT, "by_fixed_amount", 3, "month", 1, 6, next), DRAFTER));
        assertValidationFailed(() -> writeService.saveDistributionMethod(
                new DistributionMethodRequest("dy", PROJECT, "by_venue_per_guest", 3, "month", 1, 6, next), DRAFTER));
        // 同行双值 = 无从消歧(两段化后无项目级 method 兜底)→ 拒;双空同拒。
        assertValidationFailed(() -> writeService.saveMerchantRate(
                new MerchantRateRequest("mx", PROJECT, MERCHANT, 500L, 6000L), DRAFTER));
        assertValidationFailed(() -> writeService.saveMerchantRate(
                new MerchantRateRequest("my", PROJECT, MERCHANT, null, null), DRAFTER));
    }

    /** 排名档位覆盖守卫:Σ≠10000 / 重叠 / 缺口 一律 400;连续无重叠无缺口且 Σ=10000 放行。 */
    @Test
    void rankTiersCoverageGuardRejectsGapOverlapAndBadSum() {
        // Σ=5000≠10000
        assertValidationFailed(() -> writeService.saveRankTiers(
                new RankTiersRequest("r1", PROJECT, List.of(new RankTierInput(1, 1, 5000))), DRAFTER));
        // 重叠:[1,2]@2500 + [2,3]@2500(名次2 被两档覆盖)
        assertValidationFailed(() -> writeService.saveRankTiers(new RankTiersRequest("r2", PROJECT,
                List.of(new RankTierInput(1, 2, 2500), new RankTierInput(2, 3, 2500))), DRAFTER));
        // 缺口:[1,1]@5000 + [3,3]@5000(名次2 无档)
        assertValidationFailed(() -> writeService.saveRankTiers(new RankTiersRequest("r3", PROJECT,
                List.of(new RankTierInput(1, 1, 5000), new RankTierInput(3, 3, 5000))), DRAFTER));
        // 首档不从 1 起
        assertValidationFailed(() -> writeService.saveRankTiers(new RankTiersRequest("r4", PROJECT,
                List.of(new RankTierInput(2, 3, 5000), new RankTierInput(4, 5, 5000))), DRAFTER));

        // 合法:第1名6000 + 2~3名各2000 = 10000
        writeService.saveRankTiers(new RankTiersRequest("r5", PROJECT,
                List.of(new RankTierInput(1, 1, 6000), new RankTierInput(2, 3, 2000))), DRAFTER);
        writeService.activateRankTiers(PROJECT, APPROVER);
        assertThat(jdbcTemplate.queryForObject("""
                SELECT count(*) FROM ticket_distribution_rank_tiers WHERE project_id = ? AND status = 'active' AND is_draft = FALSE""",
                Integer.class, PROJECT)).isEqualTo(2);
    }

    /** 4 个收敛 finder(S4 起留存 finder 已删):有种子→值不变(保值);删光该表→抛 SETTLEMENT_CONFIG_MISSING(fail-loud)。 */
    @Test
    void convergedFindersFailLoudWhenSeedMissing() {
        assertThat(billRepository.findChannelFee(null).feeBps()).isZero();
        assertThat(billRepository.findDistributionMethod(null)).isEqualTo("by_rank_tier");
        // V370 等价保值种子:全局默认综合服务费率 = 原留存率 2000。
        assertThat(billRepository.findComprehensiveServiceFee(null, null, null).feeBps()).isEqualTo(2000);
        assertThat(billRepository.findComboDiscountConfig().roundingToleranceCent()).isEqualTo(500L);

        jdbcTemplate.update("DELETE FROM channel_fee_configs");
        assertMissing(() -> billRepository.findChannelFee(null));
        jdbcTemplate.update("DELETE FROM ticket_distribution_configs");
        assertMissing(() -> billRepository.findDistributionMethod(null));
        jdbcTemplate.update("DELETE FROM comprehensive_service_fee_configs");
        assertMissing(() -> billRepository.findComprehensiveServiceFee(null, null, null));
        jdbcTemplate.update("DELETE FROM ticket_combo_discount_configs");
        assertMissing(() -> billRepository.findComboDiscountConfig());
    }

    /** 转正软替换留档:旧生效行不是物理删,而是 status→inactive,转正后仍可查回(项6;S4 起样本=综合服务费)。 */
    @Test
    void activateSoftReplacesOldEffectiveRowKeepingItInactive() {
        writeService.saveComprehensiveServiceFee(
                new ComprehensiveServiceFeeRequest("k1", PROJECT, null, null, 3000, null, null, next, 1L, 10000L), DRAFTER);
        activate("comprehensive_service_fee",
                draftRowId("comprehensive_service_fee_configs"), APPROVER);
        String oldEffectiveId = jdbcTemplate.queryForObject(
                "SELECT id FROM comprehensive_service_fee_configs WHERE project_id = ? AND fee_bps = 3000 AND status = 'active'",
                String.class, PROJECT);

        writeService.saveComprehensiveServiceFee(
                new ComprehensiveServiceFeeRequest("k2", PROJECT, null, null, 5000, null, null, next, 1L, 10000L), DRAFTER);
        activate("comprehensive_service_fee",
                draftRowId("comprehensive_service_fee_configs"), APPROVER);

        // 旧生效行仍在库(未物理删),status=inactive。
        assertThat(statusOf("comprehensive_service_fee_configs", oldEffectiveId)).isEqualTo("inactive");
        assertThat(billRepository.findComprehensiveServiceFee(PROJECT, null, null).feeBps()).isEqualTo(5000);
    }

    /** revenue_stream Path 2 保值:编辑草案期间,resolveManagementEntity 仍返旧生效归属;转正后才切换。 */
    @Test
    void revenueStreamPath2PreservesEffectiveUntilActivated() {
        for (String company : List.of("ent_A", "ent_B")) {
            jdbcTemplate.update("INSERT INTO business_entities (id, entity_name, entity_role, status, created_at, updated_at)"
                    + " VALUES (?, ?, 'project_company', 'active', now(), now())", company, "归属写入面城市项目公司" + company);
        }
        // 建生效归属 ent_A
        writeService.saveRevenueStreamAttribution(
                new RevenueStreamAttributionRequest("r1", PROJECT, "venue_rent", "ent_A", null, next), DRAFTER);
        activate("revenue_stream_attribution", rsDraftId(), APPROVER);
        assertThat(attributionRepository.resolveManagementEntity(PROJECT, "venue_rent")).isEqualTo("ent_A");

        // 编辑为 ent_B(草案);生效仍 ent_A(保值:Path 2 不动生效行)
        writeService.saveRevenueStreamAttribution(
                new RevenueStreamAttributionRequest("r2", PROJECT, "venue_rent", "ent_B", null, next), DRAFTER);
        assertThat(attributionRepository.resolveManagementEntity(PROJECT, "venue_rent")).isEqualTo("ent_A");

        // 转正 → ent_B;旧生效行软替换 inactive
        activate("revenue_stream_attribution", rsDraftId(), APPROVER);
        assertThat(attributionRepository.resolveManagementEntity(PROJECT, "venue_rent")).isEqualTo("ent_B");
    }

    /** merchant-rate / revenue-stream 软删 = status→inactive(不物理删)。 */
    @Test
    void softDeleteSetsInactive() {
        writeService.saveMerchantRate(new MerchantRateRequest("m1", PROJECT, MERCHANT, 500L, null), DRAFTER);
        String mrId = draftRowId("ticket_distribution_merchant_rates");
        writeService.activateDraft("merchant_rate", mrId, APPROVER);
        // 差人:下线人须 ≠ 该行上次生效人(activate 后 updated_by=APPROVER),故用 DRAFTER 下线。
        writeService.archive("merchant_rate", mrId, new ArchiveRequest("a1", "口径调整下线"), DRAFTER);
        assertThat(statusOf("ticket_distribution_merchant_rates", mrId)).isEqualTo("inactive");

        writeService.saveRevenueStreamAttribution(
                new RevenueStreamAttributionRequest("rs1", PROJECT, "all_pass_ticket", "be_ent_platform", null, next), DRAFTER);
        String rsId = rsDraftId();
        activate("revenue_stream_attribution", rsId, APPROVER);
        writeService.archive("revenue_stream_attribution", rsId, new ArchiveRequest("a2", "归属下线"), DRAFTER);
        assertThat(statusOf("revenue_stream_attribution", rsId)).isEqualTo("inactive");
    }

    /** 差人转正(项5):执行人 = 起草人 → 403 SELF_ACTIVATION_FORBIDDEN(覆盖单行/归属/软删/attribution_rule)。 */
    @Test
    void selfActivationForbidden() {
        writeService.saveComprehensiveServiceFee(
                new ComprehensiveServiceFeeRequest("k1", PROJECT, null, null, 3000, null, null, next, 1L, 10000L), DRAFTER);
        String csfcId = draftRowId("comprehensive_service_fee_configs");
        assertForbidden(() -> activate("comprehensive_service_fee", csfcId, DRAFTER)); // 同人 → 403
        activate("comprehensive_service_fee", csfcId, APPROVER); // 换人可转

        // 软删同样差人
        writeService.saveMerchantRate(new MerchantRateRequest("m1", PROJECT, MERCHANT, 500L, null), DRAFTER);
        String mrId = draftRowId("ticket_distribution_merchant_rates");
        writeService.activateDraft("merchant_rate", mrId, APPROVER);
        assertForbidden(() -> writeService.archive("merchant_rate", mrId, new ArchiveRequest("a", "x"), APPROVER));
    }

    /** 归因规则(merchant_revenue_attribution_rules)Path 2:落草案(DRAFTER)→ 差人转正(APPROVER)换行生效;同人转正→403。 */
    @Test
    void attributionRulePath2DraftThenActivate() {
        var saved = operatingParamsService.upsertRevenueAttributionRule(
                new RevenueAttributionRuleRequest("k1", "ignored", "default", null, "ticket",
                        "gross", 10000, "net_deduct", "active", true),
                DRAFTER, false);
        String rowId = saved.id();
        // 草案态:读侧(is_draft=FALSE)仍取种子生效口径(不被草案影响,保值)。
        assertThat(analyticsRepository.findDefaultAttributionRule("ticket").isDraft()).isFalse();

        // 同人转正 → 403
        assertForbidden(() -> writeService.activateDraft("attribution_rule", rowId, DRAFTER));
        // 换人转正 → 生效为 gross(旧种子生效行软替换 inactive)
        writeService.activateDraft("attribution_rule", rowId, APPROVER);
        assertThat(analyticsRepository.findDefaultAttributionRule("ticket").attributionMode()).isEqualTo("gross");
    }

    /** S6(V373)赠送权益预扣规则:Path 2 保值(草案期读侧仍回落种子 by_ticket_amount+0)→ 差人转正 → 软删回落。 */
    @Test
    void passGiftCostPath2DraftThenActivateThenArchive() {
        writeService.savePassGiftCost(
                new PassGiftCostRequest("g1", PROJECT, null, "by_ticket_amount", 5900L, null, next, 0L, 10000L), DRAFTER);
        // 草案不被读 → 回落全局种子(by_ticket_amount + 0 = 上线逐分不变保值)。
        var effective = billRepository.findPassGiftCostConfig(PROJECT, null);
        assertThat(effective.predeductMode()).isEqualTo("by_ticket_amount");
        assertThat(effective.ticketGiftAmountCent()).isZero();

        // 同人转正 → 403;换人转正 → 生效切 5900。
        String rowId = draftRowId("pass_gift_cost_configs");
        assertForbidden(() -> activate("pass_gift_cost", rowId, DRAFTER));
        activate("pass_gift_cost", rowId, APPROVER);
        var activated = billRepository.findPassGiftCostConfig(PROJECT, null);
        assertThat(activated.ticketGiftAmountCent()).isEqualTo(5900L);

        // 软删项目特例(差人)→ 回落全局种子;行留库 inactive + 理由。
        writeService.archive("pass_gift_cost", rowId,
                new ArchiveRequest("g1-arch", "项目特例下线,回落平台默认"), DRAFTER);
        assertThat(billRepository.findPassGiftCostConfig(PROJECT, null).ticketGiftAmountCent()).isZero();
        assertThat(jdbcTemplate.queryForObject(
                "SELECT archive_reason FROM pass_gift_cost_configs WHERE id = ?", String.class, rowId))
                .isNotBlank();
    }

    /** S6 两模式二选一写面校验:按件计禁手填整额;按票计整额必填;全局默认种子 pgc_default 禁软删。 */
    @Test
    void passGiftCostModeGuardsAndSeedProtection() {
        assertValidationFailed(() -> writeService.savePassGiftCost(
                new PassGiftCostRequest("g2", PROJECT, null, "by_item", 5900L, null, next), DRAFTER));
        assertValidationFailed(() -> writeService.savePassGiftCost(
                new PassGiftCostRequest("g3", PROJECT, null, "by_ticket_amount", null, null, next), DRAFTER));
        assertValidationFailed(() -> writeService.savePassGiftCost(
                new PassGiftCostRequest("g4", PROJECT, "tt_missing_s6", "by_item", null, null, next), DRAFTER));
        assertThatThrownBy(() -> writeService.archive("pass_gift_cost", "pgc_default",
                new ArchiveRequest("g5", "试删种子"), DRAFTER))
                .isInstanceOf(ApiException.class)
                .hasMessageContaining("全局默认配置不可下线");
        // 按件计合法落草案(票种维度用真实票种,整额留空)。
        writeService.savePassGiftCost(
                new PassGiftCostRequest("g6", PROJECT, TICKET_TYPE, "by_item", null, null, next), DRAFTER);
        assertThat(draftRowId("pass_gift_cost_configs")).isNotNull();
    }

    /**
     * 18B 复核后裁决第 11 条「对，下线两个选项（推荐）」（ENUM L52「预扣数与日后实付数的差额也留在娱乐平台公司」）：
     * 按前端真实请求形状（蛇形键）提交，差额处理规则只收 platform_absorb（留空同义），结转下期 / 回补当期可分配池一律 400。
     */
    @Test
    void passGiftCostVarianceHandlingOnlyPlatformAbsorb() throws Exception {
        var json = new com.fasterxml.jackson.databind.ObjectMapper()
                .setPropertyNamingStrategy(com.fasterxml.jackson.databind.PropertyNamingStrategies.SNAKE_CASE)
                .configure(com.fasterxml.jackson.databind.DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false);
        for (String offline : List.of("carry_forward", "true_up_pool")) {
            PassGiftCostRequest req = json.readValue("""
                    {"idempotency_key":"gv_%s","project_id":"%s","prededuct_mode":"by_ticket_amount",
                     "ticket_gift_amount_cent":5900,"ticket_gift_amount_min_cent":0,"ticket_gift_amount_max_cent":10000,
                     "variance_handling":"%s"}
                    """.formatted(offline, PROJECT, offline), PassGiftCostRequest.class);
            assertValidationFailed(() -> writeService.savePassGiftCost(req, DRAFTER));
        }
        writeService.savePassGiftCost(json.readValue("""
                {"idempotency_key":"gv_ok","project_id":"%s","prededuct_mode":"by_ticket_amount",
                 "ticket_gift_amount_cent":5900,"ticket_gift_amount_min_cent":0,"ticket_gift_amount_max_cent":10000,
                 "variance_handling":"platform_absorb","effective_from":"%s"}
                """.formatted(PROJECT, next), PassGiftCostRequest.class), DRAFTER);
        assertThat(jdbcTemplate.queryForObject("SELECT variance_handling FROM pass_gift_cost_configs WHERE id = ?",
                String.class, draftRowId("pass_gift_cost_configs"))).isEqualTo("platform_absorb");
    }

    /** §8:写面拒绝哨兵字面量 projectId → 400。 */
    @Test
    void rejectsSentinelProjectId() {
        assertValidationFailed(() -> writeService.saveComprehensiveServiceFee(
                new ComprehensiveServiceFeeRequest("k1", "__DEFAULT__", null, null, 3000, null, null, next, 1L, 10000L), DRAFTER));
    }

    /** 转正泛化:不存在/非草案 id → 400 DRAFT_NOT_ACTIVATABLE;已下线的 retention 类型 → 400 UNKNOWN_CONFIG_TYPE。 */
    @Test
    void activateNonexistentDraftFails() {
        assertThatThrownBy(() -> activate("comprehensive_service_fee", "csfc_d_nonexistent", APPROVER))
                .isInstanceOfSatisfying(ApiException.class,
                        e -> assertThat(e.code()).isEqualTo("DRAFT_NOT_ACTIVATABLE"));
        // S4:retention 配置类型随留存合并下线,泛化端点不再认识它。
        assertThatThrownBy(() -> writeService.activateDraft("retention", "prr_d_any", APPROVER))
                .isInstanceOfSatisfying(ApiException.class,
                        e -> assertThat(e.code()).isEqualTo("UNKNOWN_CONFIG_TYPE"));
    }

    /**
     * 必修1(负路·资金级数据完整性):无待转正草案时调排名档转正 → 抛 DRAFT_NOT_ACTIVATABLE,
     * 且生效梯<b>不被破坏性停用</b>(status=active 行数不变)。锁死空草案守卫 + @Transactional + 仓储 EXISTS 三重纵深:
     * 修前该路径会第①步停用生效梯、第②步翻0行抛错但停用已提交 → by_rank_tier 给全体 0 分账。
     */
    @Test
    void activateRankTiersWithoutDraftRejectsAndKeepsActiveTiers() {
        // 先建一套生效梯(草案→转正):第1名6000 + 2~3名各2000 = 10000
        writeService.saveRankTiers(new RankTiersRequest("r1", PROJECT,
                List.of(new RankTierInput(1, 1, 6000), new RankTierInput(2, 3, 2000))), DRAFTER);
        writeService.activateRankTiers(PROJECT, APPROVER);
        int activeBefore = activeRankTierCount(PROJECT);
        assertThat(activeBefore).isEqualTo(2);

        // 无待转正草案时再调转正 → 抛 DRAFT_NOT_ACTIVATABLE(空草案守卫;差人守卫因起草人 null 放行)
        assertThatThrownBy(() -> writeService.activateRankTiers(PROJECT, APPROVER))
                .isInstanceOfSatisfying(ApiException.class,
                        e -> assertThat(e.code()).isEqualTo("DRAFT_NOT_ACTIVATABLE"));
        // 生效梯行数不变 = 未被破坏性停用(资金完整性)
        assertThat(activeRankTierCount(PROJECT)).isEqualTo(activeBefore);
    }

    // ---- helpers ----

    /** 371-R1:他人复核批准(六类批准后待生效),随即按次日调到日转正;不是六类的配置批准即生效,到日转正对其无作用。 */
    private void activate(String configType, String id, String actor) {
        writeService.activateDraft(configType, id, actor);
        activation.activateDue(java.time.Instant.now().plus(java.time.Duration.ofDays(1)));
    }

    private int activeRankTierCount(String projectId) {
        return jdbcTemplate.queryForObject("""
                SELECT COUNT(*) FROM ticket_distribution_rank_tiers
                 WHERE is_draft = FALSE AND status = 'active'
                   AND COALESCE(project_id, '__DEFAULT__') = COALESCE(?, '__DEFAULT__')
                """, Integer.class, projectId);
    }

    private String rsDraftId() {
        return jdbcTemplate.queryForObject(
                "SELECT id FROM revenue_stream_attribution WHERE project_id = ? AND is_draft = TRUE AND status = 'active' LIMIT 1",
                String.class, PROJECT);
    }

    private void assertMissing(org.assertj.core.api.ThrowableAssert.ThrowingCallable call) {
        assertThatThrownBy(call).isInstanceOfSatisfying(ApiException.class,
                e -> assertThat(e.code()).isEqualTo("SETTLEMENT_CONFIG_MISSING"));
    }

    private void assertValidationFailed(org.assertj.core.api.ThrowableAssert.ThrowingCallable call) {
        assertThatThrownBy(call).isInstanceOfSatisfying(ApiException.class,
                e -> assertThat(e.code()).isEqualTo("VALIDATION_FAILED"));
    }

    private void assertForbidden(org.assertj.core.api.ThrowableAssert.ThrowingCallable call) {
        assertThatThrownBy(call).isInstanceOfSatisfying(ApiException.class,
                e -> assertThat(e.code()).isEqualTo("SELF_ACTIVATION_FORBIDDEN"));
    }

    private String statusOf(String table, String id) {
        return jdbcTemplate.queryForObject("SELECT status FROM " + table + " WHERE id = ?", String.class, id);
    }
}
