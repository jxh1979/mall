package com.complex.platform.settlement;

// 文件版本：V0.06

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;

import com.complex.platform.common.BusinessDayResolver;
import com.complex.platform.common.LocalZone;
import com.complex.platform.finance.WorkingDayCalendar;
import com.complex.platform.governance.PlatformRepository;
import com.complex.platform.inventory.HighValueDecisionService;
import com.complex.platform.inventory.InventoryRepository;
import com.complex.platform.inventory.StockMovementRecord;
import com.complex.platform.support.InternalPayDayFixtures;
import com.complex.platform.support.TestSecurityActors;
import com.complex.platform.support.TicketSalesContractTestFixtures;
import com.complex.platform.support.WebLoginFixture;
import com.complex.platform.ticketing.IssuedEntitlementRecord;
import com.complex.platform.ticketing.TicketCodeFixture;
import com.complex.platform.ticketing.TicketOrderRecord;
import com.complex.platform.ticketing.TicketingRepository;
import com.complex.platform.ticketing.TicketingService;
import com.complex.platform.ticketing.dto.VerificationRequest;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.charset.StandardCharsets;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.core.env.Environment;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.scheduling.support.CronExpression;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.RequestPostProcessor;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * 第十八批 DR 段第 622、623 条（看-1、看-2 操作员原话「如果设置的日期是当天啊，那么当天就可以生效；如果不是当天，那么就是第二天生效」；看-3「以设置的时间
 * 作为生效时间。就这种凡是要关联时间的都可以设置」；控制席自定「生效日填当天的，自批准那一刻起对之后发生的单生效，当天批准前已发生的单不回算」；
 * BSM:521「新版本只对生效日之后发生的业务适用，已发生的业务一律按当时生效的版本计算」；BSM:1671「核销或结算时把当时价格固化到流水」；ENUM:187 营业日）：
 * 涉钱配置生效起始日期可填当天（按该范围营业日），批准当场生效，批准前已发生的单仍按旧版本、批准后的单取新版本；填以后日期的照旧到日生效。
 *
 * <p>prod 档真实网页登录（WebLoginFixture），最高权限走 USB 签名破窗登录；真实 HTTP、蛇形键；售票走后台下单 → 登记现金收款 → 确认收款 → 出票的真实路由。
 * 「今天」按营业日：本例项目与酒吧各插一条已批准、昨天起生效的营业日版本，起点取（当前北京小时＋12）% 24，离运行时刻至少 11 小时，插完再取今天；
 * 全平台行（高价值阈值、通告期）保存前一刻取平台默认营业日，保存与批准紧接着做。夹具随测试事务回滚，预期失败的请求放进保存点发。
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
class SameDayEffectiveConfigWebTests {

    private static final String BASE = "/api/v1/settlement/config";
    private static final String ORDERS = "/api/v1/ticketing/orders";

    @DynamicPropertySource
    static void masterPublicKey(DynamicPropertyRegistry registry) {
        WebLoginFixture.masterPublicKey(registry);
    }

    @Autowired private MockMvc mockMvc;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private PlatformTransactionManager transactions;
    @Autowired private BusinessDayResolver businessDays;
    @Autowired private SettlementConfigScheduledActivationService activation;
    @Autowired private InternalPayDayService payDays;
    @Autowired private WorkingDayCalendar calendar;
    @Autowired private HighValueDecisionService decisions;
    @Autowired private InventoryRepository inventory;
    @Autowired private TicketingRepository ticketing;
    @Autowired private TicketingService ticketingService;
    @Autowired private PlatformRepository platform;
    @Autowired private Environment environment;

    private final ObjectMapper json = new ObjectMapper();
    private final String s = UUID.randomUUID().toString().replace("-", "").substring(0, 10);
    /** 商户、模板显示名用的纯数字后缀（取自 s）。 */
    private final String no = String.valueOf(Long.parseLong(s, 16));
    private final String project = "sde_prj_" + s;
    private final String bar = "sde_bar_" + s;
    private WebLoginFixture web;
    private RequestPostProcessor drafter;
    private RequestPostProcessor reviewer;
    private RequestPostProcessor seller;
    private LocalDate today;
    private int seq;

    @BeforeEach
    void seed() throws Exception {
        web = new WebLoginFixture(mockMvc, jdbc);
        jdbc.update("INSERT INTO projects (id, venue_type, name, status, created_at, updated_at) VALUES (?, 'complex', '当天生效综合体', 'active', now(), now())",
                project);
        jdbc.update("INSERT INTO merchants (id, merchant_name, merchant_type, status, project_id, created_at, updated_at)"
                + " VALUES (?, ?, 'bar', 'active', ?, now(), now())", bar, "当天生效酒吧" + no, project);
        businessDay(project, bar);
        today = businessDays.businessDate(project, null, Instant.now());
        assertThat(businessDays.merchantBusinessDate(project, bar, Instant.now())).isEqualTo(today);
        drafter = web.staff("usr_sde_d_" + s, "platform_admin", "org", null, "settlement.config.view", "settlement.config.manage");
        reviewer = web.staff("usr_sde_r_" + s, "platform_admin", "org", null, "settlement.config.view", "settlement.config.manage");
    }

    /**
     * T1（622-R1）：本项目美团销售渠道费 8% 已生效，先卖单 A；起草人存 12%、生效起始日期今天（修前 400，红），复核人批准：新行当场生效（启用时刻已记、
     * 旧行下线、落一条按日生效留痕）；再卖单 B。付款时固化的销售渠道费：A 仍是旧行 8%、第 1 版，B 为新行 12%、第 2 版；出票时固化的通票池佣金
     * A 100.00×8%＝8.00 元、B 100.00×12%＝12.00 元（现金付款不收通路费）。
     */
    @Test
    void channelFeeEffectiveTodayAppliesToOrdersPaidAfterApproval() throws Exception {
        String v1 = salesRow("meituan", 800);
        String pass = pass();
        String a = sell(pass, "meituan", null);
        Map<String, Object> aFee = salesFee(a);

        data(save("channel-fee", sales("meituan", 1200), today));
        String v2 = channelDraft("sales", "meituan");
        data(activate(reviewer, "channel_fee", v2));

        assertThat(jdbc.queryForObject("SELECT status || '|' || is_draft || '|' || (activated_at IS NOT NULL) FROM channel_fee_configs WHERE id = ?",
                String.class, v2)).isEqualTo("active|false|true");
        assertThat(statusOf("channel_fee_configs", v1)).isEqualTo("inactive");
        assertThat(effectiveAudits(v2)).isEqualTo(1);
        String b = sell(pass, "meituan", null);
        assertThat(salesFee(a)).as("批准前已付款的单不回算").isEqualTo(aFee)
                .containsEntry("sales_fee_config_id", v1).containsEntry("sales_fee_bps", 800).containsEntry("sales_fee_config_version", 1);
        assertThat(salesFee(b)).containsEntry("sales_fee_config_id", v2).containsEntry("sales_fee_bps", 1200)
                .containsEntry("sales_fee_config_version", 2);
        assertThat(poolFees(a)).isEqualTo("0|800");
        assertThat(poolFees(b)).isEqualTo("0|1200");
    }

    /** T2（622-R1）：填明天的照旧批准后待生效，卖单 C 仍取旧版；到明天营业日起点后由系统转正，卖单 D 取新版。 */
    @Test
    void tomorrowStillWaitsForItsDay() throws Exception {
        String v1 = salesRow("meituan", 800);
        String pass = pass();
        data(save("channel-fee", sales("meituan", 1200), today.plusDays(1)));
        String v2 = channelDraft("sales", "meituan");
        data(activate(reviewer, "channel_fee", v2));
        assertThat(statusOf("channel_fee_configs", v2)).isEqualTo("scheduled");

        String c = sell(pass, "meituan", null);
        assertThat(salesFee(c)).containsEntry("sales_fee_config_id", v1).containsEntry("sales_fee_bps", 800);
        activation.activateDue(Instant.now());
        assertThat(statusOf("channel_fee_configs", v2)).as("未到明天，作业不转正").isEqualTo("scheduled");

        activation.activateDue(businessDays.start(project, null, today.plusDays(1)).plusSeconds(1));
        assertThat(statusOf("channel_fee_configs", v2)).isEqualTo("active");
        String d = sell(pass, "meituan", null);
        assertThat(salesFee(d)).containsEntry("sales_fee_config_id", v2).containsEntry("sales_fee_bps", 1200);
    }

    /**
     * 第十八批 DU 段第 728 条 728-R1（BSM:521「新版本只对生效日之后发生的业务适用，已发生的业务一律按当时生效的版本计算」；ENUM:187「全系统的钱账统一按
     * 「营业日」归集」；JDR-15 准点切换、JDR-16 按范围营业日起点）：到日转正作业对齐营业日起点触发。prod 档开关为开、作业的 cron 可解析（修前只有固定间隔、
     * cron 为空，红）；项目、酒吧与平台默认的明天营业日起点前 1 毫秒起算，下一次触发恰为起点后 1 秒（JVM 默认时区，与不写 zone 的 @Scheduled 同口径）。
     * 起草人存美团销售渠道费 12%、生效起始日期明天，复核人批准后待生效；作业在起点前 1 毫秒跑不转正，在该触发时刻跑即转正、旧行下线，之后付款的单固化新行
     * 12%、第 2 版。
     */
    @Test
    void scheduledActivationFiresAtBusinessDayStart() throws Exception {
        assertThat(environment.getProperty("settlement.internal-price-activation.scheduled.enabled", Boolean.class)).isTrue();
        String cron = environment.resolvePlaceholders(InternalPriceScheduledActivationJob.class.getMethod("scheduledActivate")
                .getAnnotation(Scheduled.class).cron());
        assertThat(cron).as("作业按营业日起点对齐触发（cron）").isNotBlank();
        CronExpression schedule = CronExpression.parse(cron);
        LocalDate tomorrow = today.plusDays(1);
        Instant start = businessDays.start(project, null, tomorrow);
        LocalDate platformTomorrow = businessDays.businessDate(null, null, Instant.now()).plusDays(1);
        for (Instant dayStart : List.of(start, businessDays.start(project, bar, tomorrow), businessDays.start(null, null, platformTomorrow))) {
            assertThat(schedule.next(dayStart.minusMillis(1).atZone(ZoneId.systemDefault())).toInstant()).as("起点 %s", dayStart)
                    .isEqualTo(dayStart.plusSeconds(1));
        }
        Instant fire = schedule.next(start.minusMillis(1).atZone(ZoneId.systemDefault())).toInstant();

        String v1 = salesRow("meituan", 800);
        String pass = pass();
        data(save("channel-fee", sales("meituan", 1200), tomorrow));
        String v2 = channelDraft("sales", "meituan");
        data(activate(reviewer, "channel_fee", v2));
        assertThat(statusOf("channel_fee_configs", v2)).isEqualTo("scheduled");

        activation.activateDue(start.minusMillis(1));
        assertThat(statusOf("channel_fee_configs", v2)).as("起点前不转正").isEqualTo("scheduled");
        activation.activateDue(fire);
        assertThat(statusOf("channel_fee_configs", v2)).isEqualTo("active");
        assertThat(statusOf("channel_fee_configs", v1)).isEqualTo("inactive");
        String order = sell(pass, "meituan", null);
        assertThat(salesFee(order)).containsEntry("sales_fee_config_id", v2).containsEntry("sales_fee_bps", 1200)
                .containsEntry("sales_fee_config_version", 2);
    }

    /**
     * T4（622-R1、622-R2；看-1、看-2 落实栏「新酒吧配好当天可卖票」）：新酒吧单店门票含本店入场与本店赠饮。本酒吧综合服务费 5%、赠饮内部结算价 30.00 元
     * 都当天起草（修前 400，红）：两项都没批时上架 409 TICKET_TYPE_SERVICE_FEE_REQUIRED；只批服务费时 409 TICKET_ENTITLEMENT_PRICE_NOT_APPROVED；
     * 两项都由他人当天批准后上架 200；当天售出出票，每张锁定服务费 99.00×5%＝4.95 元、配置为当天批准的那一行。
     */
    @Test
    void newBarFirstConfigsSellSameDay() throws Exception {
        RequestPostProcessor admin = web.staff("usr_sde_adm_" + s, "platform_admin", "org_1", null, "ticket.product.manage",
                "ticket.product.view", "ticket.entitlement.manage");
        String code = "sku_sde_t4_" + s;
        String product = barProduct(code);
        String ticket = data(mockMvc.perform(post("/api/v1/ticketing/ticket-types").with(admin).contentType(MediaType.APPLICATION_JSON).content("""
                {"idempotency_key": "sde-tt-%s", "ticket_name": "当天开卖单店票%s", "base_calendar_price_mode": "weekday_weekend_holiday",
                 "weekday_price_cent": 9900, "weekend_price_cent": 9900, "holiday_price_cent": 9900, "stock_required": false, "bar_id": "%s"}
                """.formatted(s, s, bar)))).path("id").asText();
        bind(admin, ticket, template(admin, "单店入场", "entry", null), 9900L, null);
        bind(admin, ticket, template(admin, "本店赠饮", "gift_drink", product), 0L, "platform_funded");
        data(save("comprehensive-service-fee", "\"project_id\": \"%s\", \"merchant_id\": \"%s\", \"fee_bps\": 500, \"fixed_amount_cent\": null, \"min_fee_value\": 1, \"max_fee_value\": 10000"
                .formatted(project, bar), today));
        String fee = jdbc.queryForObject("SELECT id FROM comprehensive_service_fee_configs WHERE project_id = ? AND merchant_id = ? AND is_draft"
                + " AND status = 'active'", String.class, project, bar);
        data(submitPrice(code, 3000L, today));
        String price = priceDraft(code);

        assertRefused(isolated(() -> publish(admin, ticket)), 409, "TICKET_TYPE_SERVICE_FEE_REQUIRED");
        data(activate(reviewer, "comprehensive_service_fee", fee));
        assertRefused(isolated(() -> publish(admin, ticket)), 409, "TICKET_ENTITLEMENT_PRICE_NOT_APPROVED");
        data(activate(barApprover(), "internal_price_item", price));
        assertThat(data(publish(admin, ticket)).path("status").asText()).isEqualTo("published");

        TicketSalesContractTestFixtures.approvedPublished(jdbc, json, ticket, project, bar);
        String order = sell(ticket, "admin", bar);
        assertThat(jdbc.queryForObject("SELECT base_cent || '|' || fee_cent || '|' || config_id FROM single_bar_service_fee_tickets WHERE order_id = ?",
                String.class, order)).isEqualTo("9900|495|" + fee);
    }

    /**
     * T5（622-R1；规矩 3、控制席判定第 10 点）：某物品最近一次采购到货价 3000 元，出厂阈值 5000 元时判非高价值；最高权限本人提交阈值 2000 元、
     * 生效起始日期今天（修前 400，红）当场生效，同一物品判高价值；再由起草人提交 4000 元、今天，进最高权限审批、待审期间仍按 2000 元判，
     * 最高权限当天经审批接口批准即生效，又判非高价值。
     */
    @Test
    void highValueThresholdSameDayDecidesItems() throws Exception {
        String item = item(300_000L);
        assertThat(decide(item).basis()).isEqualTo(HighValueDecisionService.BASIS_BELOW_THRESHOLD);
        RequestPostProcessor master = web.master();

        data(postJson(master, BASE + "/high-value-threshold", threshold(200_000L, businessDays.businessDate(null, null, Instant.now()))));
        HighValueDecisionService.HighValueDecision byMaster = decide(item);
        assertThat(byMaster.basis()).isEqualTo(HighValueDecisionService.BASIS_ABOVE_THRESHOLD);
        assertThat(byMaster.thresholdCent()).isEqualTo(200_000L);

        data(postJson(drafter, BASE + "/high-value-threshold", threshold(400_000L, businessDays.businessDate(null, null, Instant.now()))));
        String draft = jdbc.queryForObject("SELECT id FROM high_value_thresholds WHERE updated_by = ? AND is_draft", String.class, "usr_sde_d_" + s);
        String review = jdbc.queryForObject("SELECT review_id FROM supervisor_review_decisions WHERE object_type = 'high_value_threshold'"
                + " AND object_id = ?", String.class, draft);
        assertThat(decide(item).basis()).as("待最高权限审批期间仍按现行阈值").isEqualTo(HighValueDecisionService.BASIS_ABOVE_THRESHOLD);
        data(approveReview(master, review));

        assertThat(jdbc.queryForObject("SELECT status || '|' || is_draft FROM high_value_thresholds WHERE id = ?", String.class, draft))
                .isEqualTo("active|false");
        HighValueDecisionService.HighValueDecision approved = decide(item);
        assertThat(approved.basis()).isEqualTo(HighValueDecisionService.BASIS_BELOW_THRESHOLD);
        assertThat(approved.thresholdCent()).isEqualTo(400_000L);
    }

    /**
     * T6（622-R1；看-3「凡是要关联时间的都可以设置」）：通票分账通告期填今天、他人复核批准后现行即为 2 个月；本项目非积分商户账单异议期填今天、他人批准后，
     * 过账时推算的异议日数与截止日即按 12 个工作日（批准前按原日数）。修前保存 400，红。
     */
    @Test
    void noticeAndObjectionSameDay() throws Exception {
        data(postJson(drafter, BASE + "/distribution-scheme/notice-period", """
                {"idempotency_key": "%s", "period_value": 2, "period_unit": "month", "min_value": 1, "max_value": 3, "effective_from": "%s"}"""
                .formatted(key(), businessDays.businessDate(null, null, Instant.now()))));
        String notice = jdbc.queryForObject("SELECT id FROM ticket_distribution_notice_period WHERE is_draft AND status = 'active'", String.class);
        data(activate(reviewer, "distribution_notice_period", notice));
        assertThat(statusOf("ticket_distribution_notice_period", notice)).isEqualTo("active");
        JsonNode current = data(mockMvc.perform(get(BASE + "/distribution-scheme").with(reviewer))).path("notice_period");
        assertThat(current.path("period_value").asInt()).isEqualTo(2);
        assertThat(current.path("period_unit").asText()).isEqualTo("month");

        InternalPayDayFixtures.seed(jdbc);
        assertThat(objectionSchedule().objectionWorkingDays()).as("批准前按原异议期").isNotEqualTo(12);
        data(postJson(drafter, "/api/v1/settlement/internal-pay-days/objection-period", """
                {"idempotency_key": "%s", "project_id": "%s", "working_days": 12, "min_days": 5, "max_days": 15, "effective_from": "%s"}"""
                .formatted(key(), project, today)));
        String objection = jdbc.queryForObject("SELECT id FROM settlement_objection_period_policy WHERE project_id = ? AND is_draft"
                + " AND status = 'active'", String.class, project);
        data(activate(reviewer, "objection_period", objection));

        InternalPayDayService.Schedule after = objectionSchedule();
        assertThat(after.objectionWorkingDays()).isEqualTo(12);
        assertThat(after.objectionDeadline())
                .isEqualTo(calendar.objectionDeadline(after.visibleAt().atZone(LocalZone.ID).toLocalDate(), 12, project));
    }

    /**
     * T7（622-R1 ⑦；规矩 62，18DP）：数同 PassPoolOverflowCommitJdbcTests（美团每张固定 13.00 元，池 29.43 元，每份超出 0.57 元）。起草人当天起草照存、
     * 响应带回超池明细（修前 400，红）；复核人批准 409 PASS_POOL_OVERFLOW、草案不动；最高权限本人批准当场生效并自动记一份已批准的超池申请。
     */
    @Test
    void sameDayOverflowStillGuardedAtApproval() throws Exception {
        PoolTrialFixture fx = new PoolTrialFixture(jdbc, s);
        String poolBar = fx.bar("sde7");
        fx.singlePass(poolBar);
        businessDay(fx.project, poolBar);
        String version = "tdsv_sde7_" + s;
        jdbc.update("INSERT INTO ticket_distribution_scheme_versions (id, project_id, status, drafted_by, approved_by, notified_at, effective_at)"
                + " VALUES (?, ?, 'notified', 'usr_sde7_seed', 'usr_sde7_head', TIMESTAMPTZ '2000-01-01 00:00:00+08', TIMESTAMPTZ '2000-01-01 00:00:00+08')",
                version, fx.project);
        jdbc.update("INSERT INTO ticket_distribution_first_segment_rows (version_id, merchant_id, rule_type, fixed_amount_cent) VALUES (?, ?, 'fixed', 3000)",
                version, poolBar);

        JsonNode saved = data(save("channel-fee", "\"project_id\": \"%s\", \"fee_layer\": \"sales\", \"channel\": \"meituan\", \"fee_bps\": 0,"
                .formatted(fx.project) + " \"fixed_amount_cent\": 1300, \"min_fee_value\": 1, \"max_fee_value\": 10000", businessDays.businessDate(fx.project, null, Instant.now())));
        assertThat(saved.path("pool_overflow").size()).isEqualTo(1);
        assertThat(saved.path("pool_overflow").path(0).path("excess_cent").asLong()).isEqualTo(57L);
        String draft = jdbc.queryForObject("SELECT id FROM channel_fee_configs WHERE project_id = ? AND channel = 'meituan' AND is_draft"
                + " AND status = 'active'", String.class, fx.project);

        assertRefused(isolated(() -> activate(reviewer, "channel_fee", draft)), 409, "PASS_POOL_OVERFLOW");
        assertThat(jdbc.queryForObject("SELECT is_draft FROM channel_fee_configs WHERE id = ?", Boolean.class, draft)).isTrue();
        data(activate(web.master(), "channel_fee", draft));

        assertThat(jdbc.queryForObject("SELECT status || '|' || is_draft FROM channel_fee_configs WHERE id = ?", String.class, draft))
                .isEqualTo("active|false");
        assertThat(jdbc.queryForList("SELECT status FROM pass_pool_overflow_applications WHERE change_id = ?", String.class, draft))
                .containsExactly("approved");
    }

    /**
     * T8（622-R1 ⑧；追-34「追溯截止可以填到当天启用那一刻之前；要申请审批，不自动回算」）：美团 8% 已生效，卖单 A；起草人存 12%、今天，复核人批准；卖单 B。
     * 两单的客人付款时刻分别放在新版启用时刻前后各 1 分钟（测试事务里固化时刻同为事务开始，见 TicketCustomerPaidAt.SQL）。追溯申请截止日填今天 200，
     * 追溯范围只含 A。修前保存 400，红。
     */
    @Test
    void retroToTodayOnlyCoversOrdersBeforeActivation() throws Exception {
        salesRow("meituan", 800);
        String pass = pass();
        String a = sell(pass, "meituan", null);
        data(save("channel-fee", sales("meituan", 1200), today));
        String v2 = channelDraft("sales", "meituan");
        data(activate(reviewer, "channel_fee", v2));
        String b = sell(pass, "meituan", null);
        Instant activatedAt = jdbc.queryForObject("SELECT activated_at FROM channel_fee_configs WHERE id = ?", Timestamp.class, v2).toInstant();
        jdbc.update("UPDATE ticket_orders SET customer_paid_at = ? WHERE id = ?", Timestamp.from(activatedAt.minusSeconds(60)), a);
        jdbc.update("UPDATE ticket_orders SET customer_paid_at = ? WHERE id = ?", Timestamp.from(activatedAt.plusSeconds(60)), b);

        JsonNode app = data(postJson(drafter, BASE + "/retro-applications", """
                {"idempotency_key": "%s", "config_type": "channel_fee", "config_id": "%s", "retro_from": "%s", "retro_to": "%s",
                 "reason_category": "entry_error", "reason": "录错", "evidence_attachment_ids": ["%s"]}"""
                .formatted(key(), v2, today.minusDays(3), today, evidence())));
        JsonNode detail = data(mockMvc.perform(get(BASE + "/retro-applications/" + app.path("id").asText()).with(web.master())));
        List<String> orders = new ArrayList<>();
        detail.path("items").forEach(i -> orders.add(orderOf(i.path("document_id").asText())));
        assertThat(orders).isNotEmpty().containsOnly(a);
    }

    /**
     * T-a（623-R1）：现金这条付款通路此前没有任何通路费行，卖单 D 记 0；起草人存现金通路费 0.6%、今天，复核人批准即生效（第 1 版）；卖单 E 记
     * 100.00×0.6%＝0.60 元、第 1 版；出票时池快照的通路费 E 为 0.60 元、D 为 0，D 的固化行不变。修前保存 400，红。
     */
    @Test
    void newPaymentRouteFirstVersionEffectiveSameDay() throws Exception {
        String pass = pass();
        String d = sell(pass, "admin", null);
        Map<String, Object> dRoute = routeFee(d);
        assertThat(dRoute).containsEntry("payment_channel", "cash").containsEntry("fee_bps", 0).containsEntry("fee_cent", 0L)
                .containsEntry("config_id", null);

        data(save("channel-fee", "\"project_id\": \"%s\", \"fee_layer\": \"route\", \"channel\": \"cash\", \"fee_bps\": 60, \"min_fee_value\": 1, \"max_fee_value\": 10000".formatted(project), today));
        String route = channelDraft("route", "cash");
        data(activate(reviewer, "channel_fee", route));
        assertThat(jdbc.queryForObject("SELECT status || '|' || version_no FROM channel_fee_configs WHERE id = ?", String.class, route))
                .isEqualTo("active|1");
        String e = sell(pass, "admin", null);

        assertThat(routeFee(e)).containsEntry("config_id", route).containsEntry("config_version", 1).containsEntry("fee_bps", 60)
                .containsEntry("fee_cent", 60L);
        assertThat(routeFee(d)).as("批准前已付款的单不回算").isEqualTo(dRoute);
        assertThat(poolFees(e)).isEqualTo("60|0");
        assertThat(poolFees(d)).isEqualTo("0|0");
    }

    /**
     * T-b（623-R1）：抖音没有专属行，本项目第三方通用 5% 已生效，卖单 F 取通用行；起草人存抖音专属 9%、今天，复核人批准即生效（第 1 版）；卖单 G 取抖音行
     * 9%、第 1 版，F 不变；出票时池快照佣金 F 100.00×5%＝5.00 元、G 100.00×9%＝9.00 元。修前保存 400，红。
     */
    @Test
    void newSalesChannelFirstVersionEffectiveSameDay() throws Exception {
        String generic = salesRow(null, 500);
        String pass = pass();
        String f = sell(pass, "douyin", null);
        Map<String, Object> fFee = salesFee(f);
        assertThat(fFee).containsEntry("sales_fee_config_id", generic).containsEntry("sales_fee_bps", 500);

        data(save("channel-fee", sales("douyin", 900), today));
        String douyin = channelDraft("sales", "douyin");
        data(activate(reviewer, "channel_fee", douyin));
        String g = sell(pass, "douyin", null);

        assertThat(salesFee(g)).containsEntry("sales_fee_config_id", douyin).containsEntry("sales_fee_bps", 900)
                .containsEntry("sales_fee_config_version", 1);
        assertThat(salesFee(f)).isEqualTo(fFee);
        assertThat(poolFees(f)).isEqualTo("0|500");
        assertThat(poolFees(g)).isEqualTo("0|900");
    }

    /**
     * 622-R2（BSM:1671）：本酒吧赠酒内部结算价 80.00 元已生效，两份实物权益 A、B 已发放，A 先核销固化 80.00 元；本酒吧商户账号提交 30.00 元、
     * 生效起始日期今天（修前 400，红），娱乐平台公司的人批准：新价当场生效、旧价下线，商品快照即为 30.00 元，落一条按日生效留痕；此后核销 B 固化 30.00 元，A 不动。
     */
    @Test
    void internalPriceEffectiveTodayAppliesToRedemptionAfterApproval() throws Exception {
        String code = "sku_sde_ip_" + s;
        String product = barProduct(code);
        jdbc.update("INSERT INTO internal_price_catalog (id, item_code, merchant_id, category, item_name, price_cent, status, is_draft, updated_by,"
                + " created_at, updated_at) VALUES (?, ?, ?, 'spirit', '当天赠酒', 8000, 'active', FALSE, 'seed_sde', now(), now())",
                "ipc_sde_old_" + s, code, bar);
        jdbc.update("UPDATE bar_products SET internal_settlement_price_cent = 8000 WHERE id = ?", product);
        String device = device();
        String entA = entitlement("a", product);
        String entB = entitlement("b", product);
        redeem(device, entA);
        assertThat(settlementPrice(entA)).isEqualTo(8000L);

        data(submitPrice(code, 3000L, today));
        String draft = priceDraft(code);
        data(activate(barApprover(), "internal_price_item", draft));

        assertThat(jdbc.queryForObject("SELECT status || '|' || is_draft FROM internal_price_catalog WHERE id = ?", String.class, draft))
                .isEqualTo("active|false");
        assertThat(jdbc.queryForObject("SELECT status FROM internal_price_catalog WHERE id = ?", String.class, "ipc_sde_old_" + s)).isEqualTo("inactive");
        assertThat(jdbc.queryForObject("SELECT internal_settlement_price_cent FROM bar_products WHERE id = ?", Long.class, product)).isEqualTo(3000L);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM audit_events WHERE event_name = 'settlement.config.internal_price_catalog.effective'"
                + " AND business_id = ?", Integer.class, code)).isEqualTo(1);
        redeem(device, entB);
        assertThat(settlementPrice(entB)).isEqualTo(3000L);
        assertThat(settlementPrice(entA)).as("批准前已核销的流水不动").isEqualTo(8000L);
    }

    /**
     * T-R5a（622-R5；JDR-10、JDR-12，规矩 19、36；18DR 控制席判定第 6 点）：起草人落三条草案——卡座提成费率（本项目×本酒吧，今天）、非积分商户账单异议期
     * （本项目，今天，再用 SQL 挪到昨天模拟跨了营业日，保存口本来就拒昨天）、通票分账通告期（全平台，平台默认今天＋1，保存前一刻取）。起草人自己读概览
     * （证明起草人在同一队列看得到），按编号逐条：生效起始日期与生效时机为今天／today、昨天／passed（已过的写明起草人账号与姓名）、明天／future。
     * 复核人批准已过的异议期 409 SETTLEMENT_CONFIG_EFFECTIVE_DATE_PASSED（622-R8 新句），批准今天的提成 200。修前概览不带生效时机，红。
     */
    @Test
    void draftQueueMarksEffectiveTiming() throws Exception {
        InternalPayDayFixtures.seed(jdbc);
        jdbc.update("INSERT INTO bar_commission_notice_periods(id,merchant_id,project_id,notice_days,min_days,max_days,effective_from,updated_by)"
                + " VALUES(?,?,?,1,1,5,DATE '2020-01-01','fixture')", "notice_" + bar, bar, project);
        data(save("commission-rate", commissionRate(), today));
        String commission = jdbc.queryForObject("SELECT id FROM bar_commission_rate_configs WHERE project_id = ? AND merchant_id = ? AND is_draft"
                + " AND status = 'active'", String.class, project, bar);
        data(postJson(drafter, "/api/v1/settlement/internal-pay-days/objection-period", """
                {"idempotency_key": "%s", "project_id": "%s", "working_days": 12, "min_days": 5, "max_days": 15, "effective_from": "%s"}"""
                .formatted(key(), project, today)));
        String objection = jdbc.queryForObject("SELECT id FROM settlement_objection_period_policy WHERE project_id = ? AND is_draft"
                + " AND status = 'active'", String.class, project);
        jdbc.update("UPDATE settlement_objection_period_policy SET effective_from = ? WHERE id = ?", today.minusDays(1), objection);
        LocalDate platformTomorrow = businessDays.businessDate(null, null, Instant.now()).plusDays(1);
        data(postJson(drafter, BASE + "/distribution-scheme/notice-period", """
                {"idempotency_key": "%s", "period_value": 2, "period_unit": "month", "min_value": 1, "max_value": 3, "effective_from": "%s"}"""
                .formatted(key(), platformTomorrow)));
        String notice = jdbc.queryForObject("SELECT id FROM ticket_distribution_notice_period WHERE is_draft AND status = 'active'", String.class);

        JsonNode c = draftOf(drafter, commission);
        assertThat(c.path("effective_from").asText()).isEqualTo(today.toString());
        assertThat(c.path("effective_timing").asText()).isEqualTo("today");
        assertThat(c.path("drafted_by").isNull()).as("未过的不写起草人").isTrue();
        JsonNode o = draftOf(drafter, objection);
        assertThat(o.path("effective_from").asText()).isEqualTo(today.minusDays(1).toString());
        assertThat(o.path("effective_timing").asText()).isEqualTo("passed");
        assertThat(o.path("drafted_by").asText()).isEqualTo("usr_sde_d_" + s);
        assertThat(o.path("drafted_by_name").asText()).isEqualTo("未登记姓名");
        JsonNode n = draftOf(drafter, notice);
        assertThat(n.path("effective_from").asText()).isEqualTo(platformTomorrow.toString());
        assertThat(n.path("effective_timing").asText()).isEqualTo("future");

        MvcResult refused = isolated(() -> activate(reviewer, "objection_period", objection));
        assertRefused(refused, 409, "SETTLEMENT_CONFIG_EFFECTIVE_DATE_PASSED");
        assertThat(body(refused).path("message").asText()).isEqualTo(PASSED_409);
        data(activate(reviewer, "commission_rate", commission));
        assertThat(statusOf("bar_commission_rate_configs", commission)).as("提成费率须等通告期满").isEqualTo("scheduled");
    }

    /**
     * T-R5b（622-R5；JDR-10）：提供方是本例酒吧，起草人是本酒吧商户账号（另授 bar.internal_settlement_price.view），提交一条新编码草案、生效起始日期今天。
     * 起草人读目录列表：草案行 today、本酒吧已生效行为 null；复核人（娱乐平台公司的人）读概览按编号取该草案也是 today。SQL 把生效起始日期挪到昨天后两处都是
     * passed，概览写明起草人账号；复核人批准 409 INTERNAL_PRICE_EFFECTIVE_DATE_PASSED（622-R8 新句）。修前两处都不带生效时机，红。
     */
    @Test
    void internalPriceDraftMarksEffectiveTiming() throws Exception {
        String pricerId = "usr_sde_ip_" + s;
        RequestPostProcessor pricer = web.staff(pricerId, "staff", project, bar, InternalPriceScope.SUBMIT, "bar.internal_settlement_price.view");
        jdbc.update("INSERT INTO internal_price_catalog (id, item_code, merchant_id, category, item_name, price_cent, status, is_draft, updated_by,"
                + " created_at, updated_at) VALUES (?, ?, ?, 'spirit', '已生效酒水', 5000, 'active', FALSE, 'seed_sde', now(), now())",
                "ipc_sde_live_" + s, "sku_sde_live_" + s, bar);
        String code = "sku_sde_r5b_" + s;
        data(submitPrice(code, 3000L, today));
        String draft = priceDraft(code);
        RequestPostProcessor approver = barApprover();

        assertThat(catalogRow(pricer, draft).path("effective_timing").asText()).isEqualTo("today");
        assertThat(catalogRow(pricer, "ipc_sde_live_" + s).path("effective_timing").isNull()).as("生效行不带生效时机").isTrue();
        assertThat(draftOf(approver, draft).path("effective_timing").asText()).isEqualTo("today");

        jdbc.update("UPDATE internal_price_catalog SET effective_from = ? WHERE id = ?", today.minusDays(1), draft);
        assertThat(catalogRow(pricer, draft).path("effective_timing").asText()).isEqualTo("passed");
        JsonNode queued = draftOf(approver, draft);
        assertThat(queued.path("effective_timing").asText()).isEqualTo("passed");
        assertThat(queued.path("drafted_by").asText()).isEqualTo(pricerId);

        MvcResult refused = isolated(() -> activate(approver, "internal_price_item", draft));
        assertRefused(refused, 409, "INTERNAL_PRICE_EFFECTIVE_DATE_PASSED");
        assertThat(body(refused).path("message").asText()).isEqualTo(PASSED_409);
    }

    /**
     * T-R7（622-R7；JDR-11，规矩 36）：起草人按本项目×本酒吧读当前营业日，等于保存口所用的营业日 D；用 D 保存卡座提成费率 200，用 D−1 保存 400「生效起始日期不得早于
     * 今天（按营业日）」。只带商户为该商户营业日（内部结算价、分红口径），不带参数为平台默认营业日；本酒吧商户账号读本商户也是 200。修前 404，红。
     */
    @Test
    void scopeBusinessDateMatchesSaveCheck() throws Exception {
        LocalDate d = LocalDate.parse(businessDate(drafter, "?project_id=" + project + "&merchant_id=" + bar));
        assertThat(d).isEqualTo(businessDays.merchantBusinessDate(project, bar, Instant.now())).isEqualTo(today);
        MvcResult early = isolated(() -> save("commission-rate", commissionRate(), d.minusDays(1)));
        assertRefused(early, 400, "VALIDATION_FAILED");
        assertThat(body(early).path("message").asText()).isEqualTo("生效起始日期不得早于今天（按营业日）");
        jdbc.update("INSERT INTO bar_commission_notice_periods(id,merchant_id,project_id,notice_days,min_days,max_days,effective_from,updated_by)"
                + " VALUES(?,?,?,1,1,5,DATE '2020-01-01','fixture')", "notice_" + bar, bar, project);
        data(save("commission-rate", commissionRate(), d));

        assertThat(LocalDate.parse(businessDate(drafter, "?merchant_id=" + bar))).isEqualTo(businessDays.merchantBusinessDate(null, bar, Instant.now()));
        assertThat(LocalDate.parse(businessDate(drafter, ""))).isEqualTo(businessDays.businessDate(null, null, Instant.now()));
        RequestPostProcessor pricer = web.staff("usr_sde_ip_" + s, "staff", project, bar, InternalPriceScope.SUBMIT);
        assertThat(LocalDate.parse(businessDate(pricer, "?merchant_id=" + bar))).isEqualTo(today);
    }

    /**
     * T-R7 越界（622-R7；18DR 控制席判定第 4 点，PGM:528 红线④）：营业日读口按保存口同一范围核——本酒吧商户账号查别家商户 403 CROSS_MERCHANT_FORBIDDEN；
     * 另一综合体的平台人员查本人项目 200，查本例项目或其下酒吧 403 CROSS_PROJECT_FORBIDDEN；最高权限查任一商户 200。修前 404，红。
     */
    @Test
    void scopeBusinessDateRefusesOutOfScope() throws Exception {
        String otherProject = "sde_prj2_" + s;
        String otherBar = "sde_bar2_" + s;
        jdbc.update("INSERT INTO projects (id, venue_type, name, status, created_at, updated_at) VALUES (?, 'complex', '别的综合体', 'active', now(), now())",
                otherProject);
        jdbc.update("INSERT INTO merchants (id, merchant_name, merchant_type, status, project_id, created_at, updated_at)"
                + " VALUES (?, ?, 'bar', 'active', ?, now(), now())", otherBar, "别家酒吧" + no, otherProject);
        RequestPostProcessor pricer = web.staff("usr_sde_ip_" + s, "staff", project, bar, InternalPriceScope.SUBMIT);
        assertRefused(isolated(() -> mockMvc.perform(get(BASE + "/business-date?merchant_id=" + otherBar).with(pricer))), 403,
                "CROSS_MERCHANT_FORBIDDEN");

        RequestPostProcessor elsewhere = web.staff("usr_sde_ps_" + s, "staff", otherProject, null, "settlement.config.view", "settlement.config.manage");
        assertThat(businessDate(elsewhere, "?project_id=" + otherProject)).isNotBlank();
        assertRefused(isolated(() -> mockMvc.perform(get(BASE + "/business-date?project_id=" + project).with(elsewhere))), 403,
                "CROSS_PROJECT_FORBIDDEN");
        assertRefused(isolated(() -> mockMvc.perform(get(BASE + "/business-date?merchant_id=" + bar).with(elsewhere))), 403,
                "CROSS_PROJECT_FORBIDDEN");
        assertThat(businessDate(web.master(), "?merchant_id=" + otherBar)).isNotBlank();
    }

    /**
     * T-R7 本商户·经营项目（18DR 收尾复核意见 2；JDR2-06 question_fix「商户账号只能查本商户」，同 InternalPriceScope.requireSubmitter 只核本商户）：
     * 商户主项目为本例综合体、另有已批准的经营项目，员工挂在经营项目上（81-R1、fresh-M474「只有商户的主项目或已批准的经营项目里，才能挂这个商户的员工」），
     * 查本商户 200、日期为该商户营业日；查别家商户仍 403 CROSS_MERCHANT_FORBIDDEN。修前多核一道主项目可触及，403 CROSS_PROJECT_FORBIDDEN，红。
     */
    @Test
    void scopeBusinessDateOwnMerchantForStaffOnOperatingProject() throws Exception {
        String operating = "sde_prj3_" + s;
        String merchant = "sde_cat_" + s;
        jdbc.update("INSERT INTO projects (id, venue_type, name, status, created_at, updated_at) VALUES (?, 'complex', '经营项目综合体', 'active', now(), now())",
                operating);
        jdbc.update("INSERT INTO merchants (id, merchant_name, merchant_type, status, project_id, created_at, updated_at)"
                + " VALUES (?, ?, 'catering', 'active', ?, now(), now())", merchant, "跨项目经营餐饮" + no, project);
        jdbc.update("INSERT INTO merchant_projects (merchant_id, project_id) VALUES (?, ?)", merchant, operating);
        assertThat(platform.merchantStaffMayAttach(merchant, operating)).isTrue();
        ownMerchantOnly(web.staff("usr_sde_op_" + s, "staff", operating, merchant, InternalPriceScope.SUBMIT), merchant);
    }

    /**
     * T-R7 本商户·自营（18DR 收尾复核意见 2；PGM:580「在商户档案上标注为自营的商户视同公司自有，其员工按公司自有员工路径办理」）：自营商户的员工挂在
     * 经营主体公司，查本商户 200、日期为该商户营业日；查别家商户仍 403 CROSS_MERCHANT_FORBIDDEN。修前 403 CROSS_PROJECT_FORBIDDEN，红。
     */
    @Test
    void scopeBusinessDateOwnMerchantForSelfOperatedStaffUnderCompany() throws Exception {
        String company = "sde_ent_" + s;
        String merchant = "sde_self_" + s;
        jdbc.update("INSERT INTO business_entities (id, entity_name, entity_role, status, created_at, updated_at)"
                + " VALUES (?, ?, 'management_company', 'active', now(), now())", company, "自营经营主体" + no);
        jdbc.update("INSERT INTO merchants (id, merchant_name, merchant_type, project_id, cooperation_form, business_entity_id, status, created_at, updated_at)"
                + " VALUES (?, ?, 'amusement', ?, 'self_operated', ?, 'active', now(), now())", merchant, "自营游乐" + no, project, company);
        assertThat(platform.merchantStaffMayAttach(merchant, company)).isTrue();
        ownMerchantOnly(web.staff("usr_sde_so_" + s, "staff", company, merchant, InternalPriceScope.SUBMIT), merchant);
    }

    /**
     * T-R6（622-R6；2026-12-15 18DR 控制席判定第 1、2、5 点，规矩 19、36）：高价值阈值待审单的审批原件与待复核清单带生效起始日期与生效时机（按平台默认营业日判，
     * 与批准时草案下线同一判断）。起草人（有直接上级）填今天提交，先到上级、再到最高权限：原件为今天／today。把生效起始日期挪到昨天后，当前节点的上级读原件与清单
     * 都是 passed，清单写明当前节点不是最高权限；上级批准后仍待审，原件仍 passed，清单当前节点为最高权限；最高权限照常批准（不拒），草案下线写明已过，原件两键为空。
     * 修前原件与清单都不带这两个键，红。
     */
    @Test
    void highValueThresholdReviewOriginalCarriesTiming() throws Exception {
        String superiorId = "usr_sde_sup_" + s;
        RequestPostProcessor superior = web.staff(superiorId, "staff", project, null, "governance.supervisor_review.view",
                "governance.supervisor_review.approve");
        RequestPostProcessor viewer = web.staff("usr_sde_v_" + s, "platform_admin", "org", null, "governance.supervisor_review.view");
        jdbc.update("INSERT INTO org_hierarchy (user_id, superior_id) VALUES (?, ?)", "usr_sde_d_" + s, superiorId);
        RequestPostProcessor master = web.master();
        LocalDate platformToday = businessDays.businessDate(null, null, Instant.now());
        data(postJson(drafter, BASE + "/high-value-threshold", threshold(400_000L, platformToday)));
        String draft = jdbc.queryForObject("SELECT id FROM high_value_thresholds WHERE updated_by = ? AND is_draft", String.class, "usr_sde_d_" + s);
        String review = jdbc.queryForObject("SELECT review_id FROM high_value_thresholds WHERE id = ?", String.class, draft);

        JsonNode submitted = original(master, review);
        assertThat(submitted.path("effective_from").asText()).isEqualTo(platformToday.toString());
        assertThat(submitted.path("effective_timing").asText()).isEqualTo("today");

        jdbc.update("UPDATE high_value_thresholds SET effective_from = ? WHERE id = ?", platformToday.minusDays(1), draft);
        assertThat(original(superior, review).path("effective_timing").asText()).as("上级节点同样写明已过").isEqualTo("passed");
        JsonNode atSuperior = pendingRow(superior, review);
        assertThat(atSuperior.at("/decision/effective_from").asText()).isEqualTo(platformToday.minusDays(1).toString());
        assertThat(atSuperior.at("/decision/effective_timing").asText()).isEqualTo("passed");
        assertThat(atSuperior.path("master_node_current").isBoolean()).isTrue();
        assertThat(atSuperior.path("master_node_current").asBoolean()).as("当前节点是上级").isFalse();

        assertThat(data(approveReview(superior, review)).path("review_status").asText()).isEqualTo("pending_review");
        assertThat(original(master, review).path("effective_timing").asText()).isEqualTo("passed");
        JsonNode atMaster = pendingRow(viewer, review);
        assertThat(atMaster.at("/decision/effective_timing").asText()).isEqualTo("passed");
        assertThat(atMaster.path("master_node_current").asBoolean()).as("上级批准后当前节点是最高权限").isTrue();

        assertThat(data(approveReview(master, review)).path("review_status").asText()).as("已过照常批准，不拒").isEqualTo("approved");
        JsonNode closed = original(master, review);
        assertThat(closed.path("review_status").asText()).isEqualTo("approved");
        assertThat(closed.has("effective_from") && closed.get("effective_from").isNull()).as("不在待审，两键为空").isTrue();
        assertThat(closed.has("effective_timing") && closed.get("effective_timing").isNull()).isTrue();
        assertThat(jdbc.queryForObject("SELECT status || '|' || archive_reason FROM high_value_thresholds WHERE id = ?", String.class, draft))
                .isEqualTo("inactive|审批通过时生效起始日期已过，未生效（" + review + "）");
    }

    /**
     * T-R3（622-R3；看-1、看-2「如果设置的日期是当天啊，那么当天就可以生效」）：本酒吧分红方案 V1 自 2000-01-01 生效。财务（有直接上级）在 V1 上提交新版本、
     * 生效起始日期今天（修前 400，红），上级、最高权限依次经审批接口批准后当场生效：新版本已批准（active）、版本状态生效中，V1 已被新版本取代。分红每期按期末日取版本，
     * 没有「批准前已发生的单」。
     */
    @Test
    void sameDayApprovalTakesEffectImmediately() throws Exception {
        String v1 = dividendPlan();
        DividendDesk desk = dividendDesk();
        JsonNode submitted = data(submitDividend(desk.finance(), v1, today));
        assertThat(submitted.path("status").asText()).isEqualTo("pending_review");
        String id = submitted.path("id").asText();
        String review = jdbc.queryForObject("SELECT review_id FROM dividend_plans WHERE id = ?", String.class, id);

        data(approveReview(desk.superior(), review));
        assertThat(jdbc.queryForObject("SELECT status FROM dividend_plans WHERE id = ?", String.class, id)).as("上级批了不生效").isEqualTo("pending_review");
        data(approveReview(web.master(), review));
        assertThat(jdbc.queryForObject("SELECT status FROM dividend_plans WHERE id = ?", String.class, id)).isEqualTo("active");
        assertThat(dividendVersion(desk.finance(), id).path("version_state").asText()).isEqualTo("in_force");
        assertThat(dividendVersion(desk.finance(), v1).path("version_state").asText()).isEqualTo("superseded");
    }

    /**
     * T-R3b（622-R3④；规矩 3「最高权限不需要任何人批准」、2026-12-15 18DR 控制席判定第 10 点）：最高权限本人在 V1 上提交新版本、生效起始日期今天（修前 400，红），
     * 不建复核单、当场生效：版本状态生效中，V1 已被新版本取代。
     */
    @Test
    void masterDividendSubmissionTodayTakesEffectAtOnce() throws Exception {
        String v1 = dividendPlan();
        RequestPostProcessor master = web.master();
        JsonNode saved = data(submitDividend(master, v1, today));
        assertThat(saved.path("status").asText()).isEqualTo("active");
        assertThat(saved.path("review_id").isNull()).as("不建复核单").isTrue();
        assertThat(dividendVersion(master, saved.path("id").asText()).path("version_state").asText()).isEqualTo("in_force");
        assertThat(dividendVersion(master, v1).path("version_state").asText()).isEqualTo("superseded");
    }

    /**
     * T-R9（622-R9；2026-12-15 18DR 控制席判定第 1、2、7 点，JDR2-01～03；规矩 19、36）：分红方案待审版本的审批原件、待复核清单与分红版本列表按该商户当前营业日
     * 写明生效时机，与批准时记已过期是同一判断。财务在 V1 上提交新版本、生效起始日期今天：最高权限读原件为今天／today，版本列表该行 today。把生效起始日期挪到昨天后，
     * 当前节点的上级读原件与清单都是 passed（清单写明当前节点不是最高权限），财务读版本列表该行仍「待审批」、生效时机 passed；上级批准后原件仍 passed；最高权限照常批准
     * （不拒），版本记已过期，原件两键为空，版本列表该行生效时机为空，V1 仍生效中。修前提交即 400（不得填今天），原件与版本列表也都不带分红的生效时机，红。
     */
    @Test
    void dividendReviewOriginalCarriesTiming() throws Exception {
        String v1 = dividendPlan();
        DividendDesk desk = dividendDesk();
        RequestPostProcessor master = web.master();
        String id = data(submitDividend(desk.finance(), v1, today)).path("id").asText();
        String review = jdbc.queryForObject("SELECT review_id FROM dividend_plans WHERE id = ?", String.class, id);

        JsonNode submitted = original(master, review);
        assertThat(submitted.path("effective_from").asText()).isEqualTo(today.toString());
        assertThat(submitted.path("effective_timing").asText()).isEqualTo("today");
        assertThat(dividendVersion(desk.finance(), id).path("effective_timing").asText()).isEqualTo("today");

        jdbc.update("UPDATE dividend_plans SET effective_from = ? WHERE id = ?", today.minusDays(1), id);
        assertThat(original(desk.superior(), review).path("effective_timing").asText()).as("上级节点同样写明已过").isEqualTo("passed");
        JsonNode atSuperior = pendingRow(desk.superior(), review);
        assertThat(atSuperior.at("/decision/effective_from").asText()).isEqualTo(today.minusDays(1).toString());
        assertThat(atSuperior.at("/decision/effective_timing").asText()).isEqualTo("passed");
        assertThat(atSuperior.path("master_node_current").asBoolean()).as("当前节点是上级").isFalse();
        JsonNode pending = dividendVersion(desk.finance(), id);
        assertThat(pending.path("version_state").asText()).isEqualTo("pending");
        assertThat(pending.path("effective_timing").asText()).as("分红版本表待审批行写明已过").isEqualTo("passed");

        assertThat(data(approveReview(desk.superior(), review)).path("review_status").asText()).isEqualTo("pending_review");
        assertThat(original(master, review).path("effective_timing").asText()).isEqualTo("passed");

        assertThat(data(approveReview(master, review)).path("review_status").asText()).as("已过照常批准，不拒").isEqualTo("approved");
        JsonNode closed = original(master, review);
        assertThat(closed.has("effective_from") && closed.get("effective_from").isNull()).as("不在待审，两键为空").isTrue();
        assertThat(closed.has("effective_timing") && closed.get("effective_timing").isNull()).isTrue();
        JsonNode expired = dividendVersion(desk.finance(), id);
        assertThat(expired.path("version_state").asText()).isEqualTo("expired");
        assertThat(expired.has("effective_timing") && expired.get("effective_timing").isNull()).as("不在待审，生效时机为空").isTrue();
        assertThat(dividendVersion(desk.finance(), v1).path("version_state").asText()).isEqualTo("in_force");
    }

    // ───────── helpers ─────────

    /** 本例项目（与酒吧）营业日版本：已批准、昨天起生效，起点取（当前北京小时＋12）% 24。插法照 SettlementConfigEffectiveDateJdbcIntegrationTests。 */
    private void businessDay(String projectId, String barId) {
        int cutoff = (Instant.now().atZone(LocalZone.ID).getHour() + 12) % 24;
        Instant effective = Instant.now().minusSeconds(86_400);
        jdbc.update("""
                INSERT INTO amusement_business_day_configs(id,project_id,version,zone_id,cutoff_hour,min_cutoff_hour,max_cutoff_hour,
                  close_hour,min_close_hour,max_close_hour,effective_at,status,reason,created_by,created_at,decided_by,decided_at)
                VALUES(?,?,'V0.01',?,?,0,23,7,0,23,?,'approved','测试已批准版本','sde_requester',?,'usr_master',?)
                """, "abd_sde_" + projectId, projectId, LocalZone.ID.getId(), cutoff, Timestamp.from(effective),
                Timestamp.from(effective.minusSeconds(7200)), Timestamp.from(effective.minusSeconds(3600)));
        jdbc.update("""
                INSERT INTO bar_business_day_configs(id,bar_id,project_id,version,cutoff_hour,min_cutoff_hour,max_cutoff_hour,
                  close_hour,min_close_hour,max_close_hour,effective_at,status,reason,created_by,created_at,decided_by,decided_at)
                VALUES(?,?,?,'V0.01',?,0,23,7,0,23,?,'approved','测试已批准版本','sde_requester',?,'usr_master',?)
                """, "bbd_sde_" + barId, barId, projectId, cutoff, Timestamp.from(effective),
                Timestamp.from(effective.minusSeconds(7200)), Timestamp.from(effective.minusSeconds(3600)));
    }

    /** 本项目已生效的销售渠道费一行（channel 为空＝第三方通用），版本号取默认第 1 版。 */
    private String salesRow(String channel, int bps) {
        String id = "cfc_sde_" + (++seq) + "_" + s;
        jdbc.update("INSERT INTO channel_fee_configs (id, project_id, fee_layer, channel, fee_bps, status, is_draft)"
                + " VALUES (?, ?, 'sales', ?, ?, 'active', FALSE)", id, project, channel, bps);
        return id;
    }

    /**
     * 本项目一张已发布的酒吧通票：只含本酒吧入场一项，每张 100.00 元；本票不收综合服务费、不预扣赠送成本（池快照只看渠道费）；已有批准的销售合同。
     */
    private String pass() {
        String type = "sde_tt_" + (++seq) + "_" + s;
        jdbc.update("""
                INSERT INTO ticket_types (id, ticket_name, base_calendar_price_mode, weekday_price_cent, weekend_price_cent, holiday_price_cent,
                    stock_required, status, validity_days, created_at, updated_at)
                VALUES (?, ?, 'flat', 10000, 10000, 10000, FALSE, 'published', 1, now(), now())""", type, "当天生效通票" + seq);
        String template = "sde_et_" + seq + "_" + s;
        jdbc.update("INSERT INTO entitlement_templates(id,name,entitlement_type,default_total_times,default_value_cent,status,merchant_id,"
                + "entitlement_kind,consumption_window,created_at,updated_at) VALUES(?,?,'entry',1,10000,'active',?,'virtual','per_use',now(),now())",
                template, "当天生效入场" + seq, bar);
        jdbc.update("INSERT INTO ticket_type_entitlements(id,ticket_type_id,entitlement_template_id,quantity,total_times,num_people,"
                + "value_amount_cent,component_price_cent,created_at,updated_at) VALUES(?,?,?,1,1,1,10000,10000,now(),now())",
                "sde_b_" + template, type, template);
        jdbc.update("INSERT INTO comprehensive_service_fee_configs (id, project_id, merchant_id, ticket_type_id, fee_bps, monthly_cap_amount_cent,"
                + " status, is_draft) VALUES (?, ?, NULL, ?, 0, NULL, 'active', FALSE)", "csfc_sde_" + type, project, type);
        jdbc.update("INSERT INTO pass_gift_cost_configs (id, project_id, ticket_type_id, prededuct_mode, ticket_gift_amount_cent,"
                + " monthly_cap_amount_cent, status, is_draft, updated_by) VALUES (?, ?, ?, 'by_ticket_amount', 0, NULL, 'active', FALSE, 'tester')",
                "pgc_sde_" + type, project, type);
        TicketSalesContractTestFixtures.approvedPublished(jdbc, json, type, project, bar);
        return type;
    }

    /** 售票员按后台网页请求体（蛇形键）下单、登记现金收款、确认收款后出票；barId 非空＝单店门票。返回订单号。 */
    private String sell(String type, String salesChannel, String barId) throws Exception {
        if (seller == null) {
            seller = web.staff("usr_sde_s_" + s, "staff", project, null, "ticket.order.create", "ticket.order.read",
                    "finance.payment_intent.create", "finance.payment.register", "ticket.ticket.issue");
        }
        String key = "sde-sell-" + s + "-" + (++seq);
        JsonNode order = data(postJson(seller, ORDERS, """
                {"idempotency_key": "%s-order", "ticket_type_id": "%s", "quantity": 1, "sales_channel": "%s", "bar_id": %s}"""
                .formatted(key, type, salesChannel, barId == null ? "null" : "\"" + barId + "\"")));
        String id = order.path("id").asText();
        String intent = data(postJson(seller, ORDERS + "/" + id + "/pay-intents", """
                {"idempotency_key": "%s-intent", "business_order_type": "ticket_order", "business_order_id": "%s", "amount_cent": %d,
                 "currency": "CNY", "channel": "cash"}""".formatted(key, id, order.path("amount_cent").asLong()))).path("id").asText();
        data(postJson(seller, ORDERS + "/" + id + "/confirm-payment", """
                {"idempotency_key": "%s-confirm", "payment_intent_id": "%s"}""".formatted(key, intent)));
        data(postJson(seller, ORDERS + "/" + id + "/issue", """
                {"idempotency_key": "%s-issue", "reason": "客人在前台购票"}""".formatted(key)));
        return id;
    }

    private Map<String, Object> salesFee(String order) {
        return jdbc.queryForMap("SELECT sales_fee_config_id, sales_fee_bps, sales_fee_config_version FROM ticket_order_channel_fees WHERE order_id = ?",
                order);
    }

    private Map<String, Object> routeFee(String order) {
        return jdbc.queryForMap("SELECT payment_channel, fee_bps, fee_cent, config_id, config_version FROM ticket_payment_route_fees WHERE order_id = ?",
                order);
    }

    /** 出票时池快照的「通路费|销售渠道费」（分）。 */
    private String poolFees(String order) {
        return jdbc.queryForObject("SELECT route_fee_cent || '|' || sales_channel_fee_cent FROM pass_pool_snapshots WHERE order_id = ?",
                String.class, order);
    }

    private String sales(String channel, int bps) {
        return "\"project_id\": \"%s\", \"fee_layer\": \"sales\", \"channel\": \"%s\", \"fee_bps\": %d, \"min_fee_value\": 1, \"max_fee_value\": 10000".formatted(project, channel, bps);
    }

    private String channelDraft(String layer, String channel) {
        return jdbc.queryForObject("SELECT id FROM channel_fee_configs WHERE project_id = ? AND fee_layer = ? AND channel = ? AND is_draft"
                + " AND status = 'active'", String.class, project, layer, channel);
    }

    private int effectiveAudits(String id) {
        return jdbc.queryForObject("SELECT count(*) FROM audit_events WHERE event_name = 'settlement.config.version.effective' AND business_id = ?",
                Integer.class, id);
    }

    private String statusOf(String table, String id) {
        return jdbc.queryForObject("SELECT status FROM " + table + " WHERE id = ?", String.class, id);
    }

    /** 结算配置页「改」→ 保存草案（起草人）。 */
    private ResultActions save(String endpoint, String fields, LocalDate effectiveFrom) throws Exception {
        return postJson(drafter, BASE + "/" + endpoint, "{\"idempotency_key\": \"%s\", %s, \"effective_from\": \"%s\"}"
                .formatted(key(), fields, effectiveFrom));
    }

    private ResultActions activate(RequestPostProcessor who, String configType, String id) throws Exception {
        return mockMvc.perform(post(BASE + "/" + configType + "/" + id + "/activate").with(who));
    }

    /** 本酒吧商户账号（内部结算价提交人，InternalPriceScope 实际提供方）提交目录价。 */
    private ResultActions submitPrice(String code, long priceCent, LocalDate effectiveFrom) throws Exception {
        RequestPostProcessor pricer = web.staff("usr_sde_ip_" + s, "staff", project, bar, InternalPriceScope.SUBMIT);
        return postJson(pricer, BASE + "/internal-price-item", """
                {"idempotency_key": "%s", "item_code": "%s", "merchant_id": "%s", "category": "spirit", "item_name": "当天赠酒",
                 "price_cent": %d, "effective_from": "%s"}""".formatted(key(), code, bar, priceCent, effectiveFrom));
    }

    private String priceDraft(String code) {
        return jdbc.queryForObject("SELECT id FROM internal_price_catalog WHERE item_code = ? AND is_draft AND status = 'active'", String.class, code);
    }

    /** 酒吧的内部结算价由娱乐平台公司审批（ENUM:54；InternalPriceScope 按通票收入归属取 be_ent_platform）。 */
    private RequestPostProcessor barApprover() throws Exception {
        return web.staff("usr_sde_ent_" + s, "staff", "be_ent_platform", null, "settlement.config.view", "settlement.config.manage");
    }

    /** 本酒吧一款酒水商品，引用内部结算价目录条目 code。 */
    private String barProduct(String code) {
        String id = "bp_sde_" + (++seq) + "_" + s;
        jdbc.update("""
                INSERT INTO bar_products (id, bar_id, product_name, product_type, price_cent, currency, stock_deduction_required, status,
                    catalog_item_code, created_at, updated_at)
                VALUES (?, ?, '当天赠酒', 'drink', 12000, 'CNY', FALSE, 'active', ?, now(), now())""", id, bar, code);
        return id;
    }

    private String template(RequestPostProcessor admin, String name, String type, String barItemRef) throws Exception {
        return data(postJson(admin, "/api/v1/ticketing/entitlement-templates", """
                {"idempotency_key": "%s", "name": "%s%s", "entitlement_type": "%s", "default_total_times": 1, "default_value_cent": 0,
                 "status": "active", "merchant_id": "%s", "bar_item_ref": %s}"""
                .formatted(key(), name, no, type, bar, barItemRef == null ? "null" : "\"" + barItemRef + "\""))).path("id").asText();
    }

    private void bind(RequestPostProcessor admin, String ticket, String template, long componentPriceCent, String costBearer) throws Exception {
        data(postJson(admin, "/api/v1/ticketing/ticket-types/" + ticket + "/entitlements", """
                {"idempotency_key": "%s", "entitlement_template_id": "%s", "quantity": 1, "total_times": 1, "num_people": 1,
                 "component_price_cent": %d, "cost_bearer": %s}"""
                .formatted(key(), template, componentPriceCent, costBearer == null ? "null" : "\"" + costBearer + "\"")));
    }

    private ResultActions publish(RequestPostProcessor admin, String ticket) throws Exception {
        return postJson(admin, "/api/v1/ticketing/ticket-types/" + ticket + "/publish", """
                {"idempotency_key": "%s", "action": "publish", "reason": "新酒吧当天开卖"}""".formatted(key()));
    }

    private String threshold(long cent, LocalDate effectiveFrom) {
        return """
                {"idempotency_key": "%s", "high_value_threshold_cent": %d, "high_value_threshold_min_cent": 100000,
                 "high_value_threshold_max_cent": 1000000, "reason": "按近一年到货价复核", "effective_from": "%s"}"""
                .formatted(key(), cent, effectiveFrom);
    }

    private ResultActions approveReview(RequestPostProcessor who, String review) throws Exception {
        return postJson(who, "/api/v1/platform/supervisor-review/" + review + "/approve", """
                {"decision": "approved", "comment": "已核对", "idempotency_key": "%s"}""".formatted(key()));
    }

    /** 本酒吧一个物品，最近一次采购入库到货价 unitCostCent（造法照 HighValueUnificationJdbcIntegrationTests）。 */
    private String item(long unitCostCent) {
        String id = "item_sde_" + s;
        jdbc.update("INSERT INTO inventory_items (id, item_name, item_type, unit, min_quantity, status, created_at, updated_at, merchant_id)"
                + " VALUES (?, '当天阈值判定物料', 'beverage', '瓶', 0, 'active', now(), now(), ?)", id, bar);
        TestSecurityActors.asPlatformAdmin();
        try {
            inventory.saveStockMovement(new StockMovementRecord("mv_sde_" + id, "inbound", id, null, "loc_sde", 1, unitCostCent, null,
                    "purchase_request", "pr_" + id, null, null, List.of(), "completed", Instant.now().minusSeconds(60), bar), null);
        } finally {
            TestSecurityActors.clear();
        }
        return id;
    }

    private HighValueDecisionService.HighValueDecision decide(String item) {
        TestSecurityActors.asPlatformAdmin();
        try {
            return decisions.decide(item, bar);
        } finally {
            TestSecurityActors.clear();
        }
    }

    /** 本项目通票分账应付（本月账期、此刻过账）的付款时点推算（同 SettlementNoticeObjectionVersioning398Tests）。 */
    private InternalPayDayService.Schedule objectionSchedule() {
        return payDays.schedule("ticket_distribution", project, LocalDate.now(LocalZone.ID).withDayOfMonth(1), Instant.now());
    }

    /** 追溯申请凭证（同 RouteFeeRetroFixture.upload，由最高权限按页面上传）。 */
    private String evidence() throws Exception {
        return data(mockMvc.perform(multipart("/api/v1/evidence/attachments/upload")
                .file(new MockMultipartFile("file", "statement.pdf", "application/pdf", "%PDF-1.4 sde".getBytes(StandardCharsets.UTF_8)))
                .param("business_type", "settlement_config_retro_application").with(web.master()))).path("id").asText();
    }

    /** 追溯明细的单据（订单或通票票张）所属订单。 */
    private String orderOf(String document) {
        return jdbc.queryForObject("SELECT COALESCE((SELECT id FROM ticket_orders WHERE id = ?),"
                + " (SELECT order_id FROM pass_pool_snapshots WHERE ticket_instance_id = ?))", String.class, document, document);
    }

    /** 本酒吧核销终端（造法照 SettlementPriceResolutionJdbcIntegrationTests）。 */
    private String device() {
        String id = "device_sde_" + s;
        jdbc.update("""
                INSERT INTO terminal_devices (id, device_id, device_code, terminal_type, binding_scope, status, merchant_id, created_at, updated_at)
                VALUES (?, ?, ?, 'kiosk', 'venue', 'bound', ?, now(), now())""", id, "dev-" + id, "DC-" + id, bar);
        return id;
    }

    /** 本酒吧提供的一份实物权益（引用商品 product），已发放；造法照 SettlementPriceResolutionJdbcIntegrationTests。返回权益编号。 */
    private String entitlement(String tag, String product) {
        String code = "sde-code-" + tag + "-" + s;
        String type = "tt_" + code;
        String template = "et_" + code;
        Instant now = Instant.now();
        jdbc.update("INSERT INTO ticket_types (id, ticket_name, base_calendar_price_mode, stock_required, status, created_at, updated_at)"
                + " VALUES (?, '当天赠酒票', 'fixed', FALSE, 'active', now(), now())", type);
        jdbc.update("INSERT INTO entitlement_templates (id, name, entitlement_type, default_total_times, default_value_cent, status, bar_item_ref,"
                + " entitlement_kind, agreement_price_cent, created_at, updated_at) VALUES (?, 'Entry', 'entry', 1, 0, 'active', ?, 'physical', NULL,"
                + " now(), now())", template, product);
        ticketing.saveTicketOrder(new TicketOrderRecord(
                "order_" + code, "ON-" + code, "cust_" + code, type, null, 1,
                LocalDate.parse("2026-06-18"), "web", null, 0L, null, 0L, 0L, "CNY", "paid", "issued", "created", now, now, null, null, null));
        ticketing.saveIssuedEntitlement(new IssuedEntitlementRecord(
                "ent_" + code, code, type, "order_" + code, template, "entry",
                bar, null, "point_" + code, 1, 0, 9999L, "active",
                now.minusSeconds(60), now.plusSeconds(3600), now, now, 1, null,
                "physical", null, null, null, null, 0, null, null));
        return code;
    }

    private void redeem(String device, String code) {
        TestSecurityActors.asPlatformAdmin();
        try {
            assertThat(ticketingService.createVerification(new VerificationRequest("idem-" + code, "qr",
                    TicketCodeFixture.dynamic(jdbc, code, TicketCodeFixture.PROD_SECRET), device, "point_" + code, Map.of()))
                    .status()).isEqualTo("success");
        } finally {
            TestSecurityActors.clear();
        }
    }

    private Long settlementPrice(String code) {
        return jdbc.queryForObject("SELECT settlement_price_cent FROM ticket_verifications WHERE entitlement_id = ? AND status = 'success'",
                Long.class, "ent_" + code);
    }

    /** 622-R8：批准时生效起始日期已过的 409 说明（结算配置与内部结算价同文）。 */
    private static final String PASSED_409 = "生效起始日期已过（早于今天，按营业日），须由起草人改期后重新提交草案";

    /** 本项目×本酒吧销售人员卡座提成费率 18%（不碰通票池）。 */
    private String commissionRate() {
        return "\"project_id\": \"%s\", \"merchant_id\": \"%s\", \"role_type\": \"sales\", \"rate_bp\": 1800, \"min_rate_bp\": 0, \"max_rate_bp\": 10000".formatted(project, bar);
    }

    /** 概览待复核草案里按编号取一条（同一事务里 updated_at 相同、库里也可能有别的草案，不按位置取）。 */
    private JsonNode draftOf(RequestPostProcessor who, String id) throws Exception {
        JsonNode found = null;
        for (JsonNode draft : data(mockMvc.perform(get(BASE + "/overview").with(who))).path("pending_drafts")) {
            if (id.equals(draft.path("id").asText())) {
                found = draft;
            }
        }
        assertThat(found).as("待复核草案里没有 " + id).isNotNull();
        return found;
    }

    /** 内部结算价目录列表（含草案）里按编号取一行。 */
    private JsonNode catalogRow(RequestPostProcessor who, String id) throws Exception {
        JsonNode found = null;
        for (JsonNode row : data(mockMvc.perform(get(BASE + "/internal-price-items?include_drafts=true").with(who)))) {
            if (id.equals(row.path("id").asText())) {
                found = row;
            }
        }
        assertThat(found).as("目录列表里没有 " + id).isNotNull();
        return found;
    }

    /** 本酒吧已批准的分红方案 V1（自 2000-01-01、月度、平台八成，上下限照 DividendPlanVersionJdbcIntegrationTests.version）。 */
    private String dividendPlan() {
        String id = "divp_sde_v1_" + s;
        jdbc.update("INSERT INTO dividend_plans (id, merchant_id, principal_user_id, platform_share_bps, period_type, revenue_domains,"
                + " include_inventory_cost, status, payout_pay_slot, effective_from, reason, period_min_months, period_max_months,"
                + " platform_share_min_bps, platform_share_max_bps)"
                + " VALUES (?, ?, 'usr_sde_principal', 8000, 'monthly', 'bar', TRUE, 'active', 1, DATE '2000-01-01', '工商登记持股比例', 1, 12, 5000, 9000)",
                id, bar);
        assertThat(businessDays.merchantBusinessDate(null, bar, Instant.now())).as("分红按商户营业日").isEqualTo(today);
        return id;
    }

    record DividendDesk(RequestPostProcessor finance, RequestPostProcessor superior) {
    }

    /** 分红页财务（本项目，持 finance.dividend.manage、finance.dividend.view）与其直接上级（分红方案调整先上级、后最高权限）。 */
    private DividendDesk dividendDesk() throws Exception {
        String financeId = "usr_sde_fin_" + s;
        String superiorId = "usr_sde_dsup_" + s;
        RequestPostProcessor finance = web.staff(financeId, "platform_admin", project, null, "finance.dividend.manage", "finance.dividend.view");
        RequestPostProcessor superior = web.staff(superiorId, "staff", project, null, "governance.supervisor_review.view",
                "governance.supervisor_review.approve");
        jdbc.update("INSERT INTO org_hierarchy (user_id, superior_id) VALUES (?, ?)", financeId, superiorId);
        return new DividendDesk(finance, superior);
    }

    /** 分红页版本行「修改」→ 在已批准版本上提交新版本（蛇形键，同 DividendPlanVersionJdbcIntegrationTests.body）。 */
    private ResultActions submitDividend(RequestPostProcessor who, String planId, LocalDate effectiveFrom) throws Exception {
        return mockMvc.perform(put("/api/v1/finance/dividends/plans/" + planId).with(who).contentType(MediaType.APPLICATION_JSON).content("""
                {"idempotency_key": "%s", "platform_share_bps": 7000, "payout_pay_slot": 1, "status": "active", "effective_from": "%s",
                 "reason": "主理人增资，平台比例调为七成"}""".formatted(key(), effectiveFrom)));
    }

    /** 分红版本列表（GET /api/v1/finance/dividends/plans?merchant_id=本酒吧）里该版本那一行。 */
    private JsonNode dividendVersion(RequestPostProcessor who, String id) throws Exception {
        for (JsonNode row : data(mockMvc.perform(get("/api/v1/finance/dividends/plans?merchant_id=" + bar).with(who)))) {
            if (id.equals(row.path("id").asText())) {
                return row;
            }
        }
        throw new AssertionError("分红版本列表里没有 " + id);
    }

    /** 商户员工查本商户得该商户营业日，查别家商户（本例酒吧）403 CROSS_MERCHANT_FORBIDDEN。 */
    private void ownMerchantOnly(RequestPostProcessor staff, String merchant) throws Exception {
        assertThat(LocalDate.parse(businessDate(staff, "?merchant_id=" + merchant)))
                .isEqualTo(businessDays.merchantBusinessDate(null, merchant, Instant.now()));
        assertRefused(isolated(() -> mockMvc.perform(get(BASE + "/business-date?merchant_id=" + bar).with(staff))), 403,
                "CROSS_MERCHANT_FORBIDDEN");
    }

    /** 622-R7 营业日读口。 */
    private String businessDate(RequestPostProcessor who, String query) throws Exception {
        return data(mockMvc.perform(get(BASE + "/business-date" + query).with(who))).path("business_date").asText();
    }

    private String key() {
        return "sde-" + (++seq) + "-" + s;
    }

    private ResultActions postJson(RequestPostProcessor who, String path, String body) throws Exception {
        return mockMvc.perform(post(path).with(who).contentType(MediaType.APPLICATION_JSON).content(body));
    }

    /** 审批原件（GET /api/v1/platform/supervisor-review/{review_id}）。 */
    private JsonNode original(RequestPostProcessor who, String review) throws Exception {
        return data(mockMvc.perform(get("/api/v1/platform/supervisor-review/" + review).with(who)));
    }

    /** 待复核清单里该复核单那一行。 */
    private JsonNode pendingRow(RequestPostProcessor who, String review) throws Exception {
        for (JsonNode item : data(mockMvc.perform(get("/api/v1/platform/supervisor-review/pending").with(who))).path("items")) {
            if (review.equals(item.at("/decision/review_id").asText())) {
                return item;
            }
        }
        throw new AssertionError("待复核清单里没有 " + review);
    }

    private void assertRefused(MvcResult result, int status, String code) throws Exception {
        assertThat(result.getResponse().getStatus()).as(result.getResponse().getContentAsString(StandardCharsets.UTF_8)).isEqualTo(status);
        assertThat(body(result).path("detail_code").asText()).isEqualTo(code);
    }

    /** 预期失败的请求放在保存点里发（同 PassPoolOverflowProdTests.isolated）。 */
    private MvcResult isolated(Request call) {
        TransactionTemplate savepoint = new TransactionTemplate(transactions);
        savepoint.setPropagationBehavior(TransactionDefinition.PROPAGATION_NESTED);
        return savepoint.execute(tx -> {
            try {
                MvcResult result = call.perform().andReturn();
                tx.setRollbackOnly();
                return result;
            } catch (Exception error) {
                throw new IllegalStateException(error);
            }
        });
    }

    interface Request {
        ResultActions perform() throws Exception;
    }

    private JsonNode body(MvcResult result) throws Exception {
        return json.readTree(result.getResponse().getContentAsString(StandardCharsets.UTF_8));
    }

    private JsonNode data(ResultActions call) throws Exception {
        MvcResult result = call.andReturn();
        assertThat(result.getResponse().getStatus()).as(result.getResponse().getContentAsString(StandardCharsets.UTF_8)).isEqualTo(200);
        return body(result).path("data");
    }
}
