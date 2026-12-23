package com.complex.platform.settlement;

// 文件版本：V0.03

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.complex.platform.customer.TicketPointsBillingJob;
import com.complex.platform.customer.TicketPointsBillingService;
import com.complex.platform.security.BrowserDeviceRegistry;
import com.complex.platform.support.InternalPayDayFixtures;
import com.complex.platform.support.PassPoolFixtures;
import com.complex.platform.support.PaymentConfirmationFixture;
import com.complex.platform.support.TaxRateFixture;
import com.complex.platform.support.TestSecurityActors;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.http.Cookie;
import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.sql.Timestamp;
import java.time.LocalDate;
import java.time.YearMonth;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.transaction.annotation.Transactional;

/**
 * 第十八批 DN 段第 502 条 502-R1：已过账的撤销追收（exclusive_recovery、pooled_recovery）已开票又要退时，开票清单在原月单列「待红冲」。
 * 依据：BSM:1750「退款后先红冲再重开」；追-63（操作员选 A「清单里列一条「待红冲 1,450 元，对应 11 月单」」，答「撤销追收同样的毛病登记」，JDN-25）；
 * JDN-26「追溯应退和撤销追收两种都有的，分开写各多少」；控制席判定第 7 点（超开说明用这笔钱的实际叫法，执行月按营业月）。口径同过账（追收明细按净额认定，
 * {@link SettlementPostingService} 净额为正挂应付、为负挂追收应收）：净额为负的才回扣原月单，以净额为限、负额原月最大的先扣；净额为正的在追收月按净额开票。
 *
 * <p>核销事实按核销落账的形状、撤销事实按冲正消费者（{@link SettlementReversedConsumer}：原月已过账，冲正行落撤销当月）的形状直造 settlement_transactions
 * （同 SettlementIdLengthJdbcTests、SettlementStateMachineJdbcIntegrationTests），池分账父票补池快照；月结走作业同一入口 settleMonth(项目, 月)。
 * 平台财务走真实网页登录（prod 档，浏览器设备编号 Cookie）、真实授权链，经真实接口过账、生成开票清单、登记已开票与红冲，按前端蛇形键读。
 * 固定在 2008 年 10～12 月，夹具随测试事务回滚。</p>
 *
 * <p>第十八批 DN 段第 503 条 503-R1：同一撤销追收夹具另核结算单审阅明细的经营域份额行列出撤销追收（平台财务另持结算审阅查看码）。</p>
 *
 * <p>第十八批 EH 段第 705、709 条：清单按账面扣待红冲后与已付取小，过账后先经付款确认、真实登记付款再出行；平台财务另持付款登记码。</p>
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
class RecoveryInvoiceItemsJdbcTests {

    private static final YearMonth OCT = YearMonth.of(2008, 10);
    private static final YearMonth NOV = YearMonth.of(2008, 11);
    private static final YearMonth DEC = YearMonth.of(2008, 12);
    private static final String ITEMS = "/api/v1/settlement/invoice-items";
    private static final String CATERING_SHARE = "pass_format_share:catering";
    private static final String PASSWORD = "b138-recovery-invoice-probe-password";
    // 生产档启动须有破窗验签公钥（同 ExportFileJdbcIntegrationTests）；本类不用最高权限登录。
    private static final KeyPair MASTER_KEY_PAIR = generateMasterKeyPair();

    @DynamicPropertySource
    static void masterPublicKey(DynamicPropertyRegistry registry) {
        registry.add("complex.auth.master.public-key",
                () -> Base64.getEncoder().encodeToString(MASTER_KEY_PAIR.getPublic().getEncoded()));
    }

    @Autowired private MockMvc mockMvc;
    @Autowired private ObjectMapper json;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private TicketDistributionSettlementService settlement;
    @Autowired private SettlementInvoiceService invoices;
    @Autowired private LedgerInvoiceService ledgerInvoices;

    private final String s = String.valueOf(System.nanoTime());
    private final String project = "prj_b138rc_" + s;
    private final String finance = "usr_b138rc_fin_" + s;
    private int seq;

    @BeforeEach
    void seed() {
        // 第十八批 DS 段第 698 条 698-R3：V863 停用出厂预填后，平台默认税率版本按真实配置造（TaxRateFixture）。
        TaxRateFixture.platformDefaults(jdbc);
        jdbc.update("INSERT INTO projects (id, venue_type, name, status, created_at, updated_at) VALUES (?, 'complex', ?, 'active', now(), now())",
                project, "撤销追收开票综合体" + s);
        // 平台财务：过账、开票清单查看与管理；不挂商户。网页登录口令只用于本测试。
        String role = "role_" + finance;
        jdbc.update("INSERT INTO roles (id, role_name, description, data_scope, status, created_at)"
                + " VALUES (?, ?, '第502条撤销追收开票回归', 'project', 'active', now())", role, "撤销追收开票回归" + s);
        for (String code : List.of("settlement.bill.post", "settlement.invoice.view", "settlement.invoice.manage", "finance.settlement.view",
                "finance.payment.register")) {
            jdbc.update("INSERT INTO role_permissions (role_id, permission_code) VALUES (?, ?)", role, code);
        }
        jdbc.update("INSERT INTO access_users (id, username, account_type, organization_id, merchant_id, status, created_at)"
                + " VALUES (?, ?, 'platform_admin', 'platform-company', NULL, 'active', now())", finance, finance);
        jdbc.update("""
                INSERT INTO auth_credentials (user_id, password_hash, password_algo, failed_attempt_count, locked_until,
                                              password_changed_at, status, created_at, updated_at)
                VALUES (?, ?, 'bcrypt', 0, NULL, now(), 'active', now(), now())
                """, finance, new BCryptPasswordEncoder(10).encode(PASSWORD));
        jdbc.update("INSERT INTO user_roles (user_id, role_id) VALUES (?, ?)", finance, role);
        InternalPayDayFixtures.seed(jdbc);
    }

    /**
     * ① 纯负额：11 月甲店专属直付两笔 2,000.00、1,000.00 元，乙店两张池快照票 600.00、400.00 元各入场一次；11 月单过账、两行开出票后，
     * 12 月各撤销一笔（甲店 1,000.00 元、乙店 400.00 元那张），12 月单出追收明细并过账。11 月单两行列已超开、须先红冲，说明写
     * 「2008 年 12 月撤销追收 X 元，对应 2008 年 11 月单」；甲店再有一笔追溯追收 500.00 元，两种分开写各多少；两行红冲后重出按扣后额。
     * 修前追收明细不回扣原月单：已超开没有这两行，断言即红。
     */
    @Test
    void postedRecoveryOnOriginalBillListsPendingRedReversalApartFromRetro() throws Exception {
        String barE = bar("甲");
        String barP = bar("乙");
        verify(barE, true, null, NOV.atDay(10), 200_000);
        String exclusiveReversed = verify(barE, true, null, NOV.atDay(12), 100_000);
        String t1 = pool(60_000, barP);
        String t2 = pool(40_000, barP);
        verify(barP, false, t1, NOV.atDay(10), 0);
        String pooledReversed = verify(barP, false, t2, NOV.atDay(12), 0);
        Session fin = webLogin();

        String nov = settle(NOV);
        postBill(fin, nov);
        payBill(fin, nov);
        String itemE = item(nov, barE, "exclusive_full");
        String itemP = pooledItem(nov, barP);
        assertThat(finalCent(itemE)).as("夹具：甲店专属直付").isEqualTo(300_000L);
        assertThat(finalCent(itemP)).as("夹具：乙店池分账").isEqualTo(100_000L);
        assertThat(data(postAs(fin, ITEMS + "/generate?billId=" + nov, "{}").andExpect(status().isOk())).asInt()).isEqualTo(2);
        issue(fin, NOV, itemE);
        issue(fin, NOV, itemP);

        reverse(exclusiveReversed, DEC.atDay(5));
        reverse(pooledReversed, DEC.atDay(5));
        String dec = settle(DEC);
        assertThat(recoveryPart(dec, barE, nov)).as("夹具：甲店撤销追收").isEqualTo(-100_000L);
        assertThat(recoveryPart(dec, barP, nov)).as("夹具：乙店撤销追收").isEqualTo(-40_000L);
        postBill(fin, dec);

        JsonNode over = summary(fin, NOV).path("over_issued");
        JsonNode rowE = only(where(over, "settlement_item_id", itemE));
        assertThat(cent(rowE, "due_amount_cent")).isEqualTo(200_000L);
        assertThat(cent(rowE, "over_issued_cent")).isEqualTo(100_000L);
        assertThat(rowE.path("retro_note").asText()).isEqualTo("2008 年 12 月撤销追收 1,000.00 元，对应 2008 年 11 月单");
        assertThat(rowE.path("red_reversal_required").asBoolean()).as("已开票的超过应开额，须先红冲").isTrue();
        JsonNode rowP = only(where(over, "settlement_item_id", itemP));
        assertThat(cent(rowP, "due_amount_cent")).isEqualTo(60_000L);
        assertThat(cent(rowP, "over_issued_cent")).isEqualTo(40_000L);
        assertThat(rowP.path("retro_note").asText()).isEqualTo("2008 年 12 月撤销追收 400.00 元，对应 2008 年 11 月单");

        // JDN-26：甲店同一原月另有已过账的追溯追收 500.00 元，两种分开写各多少（先追溯后追收）。
        retroLine(dec, "exclusive", barE, null, -50_000, nov);
        rowE = only(where(summary(fin, NOV).path("over_issued"), "settlement_item_id", itemE));
        assertThat(cent(rowE, "due_amount_cent")).isEqualTo(150_000L);
        assertThat(cent(rowE, "over_issued_cent")).isEqualTo(150_000L);
        assertThat(rowE.path("retro_note").asText())
                .isEqualTo("2008 年 12 月追溯应退 500.00 元；2008 年 12 月撤销追收 1,000.00 元，对应 2008 年 11 月单");

        // 红冲后按扣后额重出，已超开清空。
        redReverse(fin, NOV, itemE);
        redReverse(fin, NOV, itemP);
        assertThat(data(postAs(fin, ITEMS + "/generate?billId=" + nov, "{}").andExpect(status().isOk())).asInt()).isEqualTo(2);
        JsonNode items = items(fin, NOV);
        assertThat(cent(only(where(where(items, "settlement_item_id", itemE), "status", "pending")), "amount_cent")).isEqualTo(150_000L);
        assertThat(cent(only(where(where(items, "settlement_item_id", itemP), "status", "pending")), "amount_cent")).isEqualTo(60_000L);
        JsonNode after = summary(fin, NOV).path("over_issued");
        assertThat(where(after, "settlement_item_id", itemE)).isEmpty();
        assertThat(where(after, "settlement_item_id", itemP)).isEmpty();
    }

    /**
     * ② 正负混合、净额为正：池分账丙店 10 月因别店（丁店）一笔核销被撤销而重分得正 +a，11 月自己一笔核销被撤销得负 −b，12 月一并单列一条追收明细，
     * a > b 时净额为正、过账挂应付。11 月单丙店那行可开额不减、不列已超开；12 月单丙店追收明细按净额 a − b 出分账开票行。
     */
    @Test
    void mixedRecoveryNetPositiveIsInvoicedInRecoveryMonthWithoutTouchingOriginal() throws Exception {
        Mixed m = mixed(10_000);
        assertThat(m.positive()).as("10 月重分得正").isPositive();
        assertThat(m.negative()).as("11 月自己撤销得负").isNegative();
        assertThat(m.positive() + m.negative()).as("夹具：净额为正").isPositive();

        assertThat(where(summary(m.fin(), NOV).path("over_issued"), "settlement_item_id", m.novItem())).as("11 月单不回扣").isEmpty();
        assertThat(data(postAs(m.fin(), ITEMS + "/generate?billId=" + m.nov(), "{}").andExpect(status().isOk())).asInt())
                .as("11 月单可开额不减，不另出行").isZero();
        assertThat(data(postAs(m.fin(), ITEMS + "/generate?billId=" + m.dec(), "{}").andExpect(status().isOk())).asInt()).isEqualTo(1);
        JsonNode decRow = only(where(items(m.fin(), DEC), "settlement_item_id", m.decItem()));
        assertThat(cent(decRow, "amount_cent")).as("追收月按净额开").isEqualTo(m.positive() + m.negative());
        assertThat(decRow.path("income_type").asText()).isEqualTo("spv_service");
    }

    /**
     * ③ 正负混合、净额为负：同 ②，b > a。11 月单丙店那行只扣 b − a，说明写「2008 年 12 月撤销追收 {b − a} 元，对应 2008 年 11 月单」；
     * 12 月单丙店追收明细不出开票行。修前不回扣：已超开没有这行，断言即红。
     */
    @Test
    void mixedRecoveryNetNegativeDeductsOnlyTheNetFromOriginalMonth() throws Exception {
        Mixed m = mixed(100_000);
        assertThat(m.positive()).isPositive();
        long net = m.positive() + m.negative();
        assertThat(net).as("夹具：净额为负").isNegative();

        JsonNode row = only(where(summary(m.fin(), NOV).path("over_issued"), "settlement_item_id", m.novItem()));
        assertThat(cent(row, "over_issued_cent")).as("只扣净额").isEqualTo(-net);
        assertThat(cent(row, "due_amount_cent")).isEqualTo(finalCent(m.novItem()) + net);
        assertThat(row.path("retro_note").asText()).isEqualTo("2008 年 12 月撤销追收 " + RetroText.money(net) + "，对应 2008 年 11 月单");
        assertThat(data(postAs(m.fin(), ITEMS + "/generate?billId=" + m.dec(), "{}").andExpect(status().isOk())).asInt()).isZero();
        assertThat(where(items(m.fin(), DEC), "settlement_item_id", m.decItem())).isEmpty();
    }

    /**
     * 第十八批 DN 段第 503 条 503-R1（BSM:1754「通票结算审阅财务侧设置独立审阅台账，按项目、经营域、责任主体和实际提供方列明第三方渠道费用、域间份额、
     * 域内分配……」；追-67 答「撤销追收没列的旧缺口登记」）：11 月餐饮商户核销 300.00 元（餐饮份额归唯一城市项目公司），11 月单过账后 12 月撤销，
     * 12 月单餐饮份额行列撤销追收；平台财务读 12 月单审阅明细，餐饮份额行带 recovery_net_cent＝−30000。修前份额行不带该键：断言红。
     */
    @Test
    void recoveryMonthBillReviewListsRecoveredDomainShare() throws Exception {
        String restaurant = restaurant();
        String dining = verify(restaurant, false, null, NOV.atDay(10), 30_000);
        Session fin = webLogin();
        postBill(fin, settle(NOV));
        reverse(dining, DEC.atDay(5));
        String dec = settle(DEC);
        assertThat(jdbc.queryForObject("SELECT recovery_net_cent FROM settlement_bill_format_shares WHERE bill_id = ? AND business_format = 'catering'",
                Long.class, dec)).as("夹具：12 月单餐饮份额行列追收").isEqualTo(-30_000L);

        JsonNode shares = data(getAs(fin, "/api/v1/settlement/bills/" + dec + "/review").andExpect(status().isOk())).path("domain_shares");
        JsonNode catering = only(where(shares, "business_format", "catering"));
        assertThat(catering.has("recovery_net_cent")).as("审阅明细餐饮份额行带撤销追收").isTrue();
        assertThat(catering.path("recovery_net_cent").asLong()).isEqualTo(-30_000L);
    }

    /**
     * 第十八批 EH 段第 705 条 705-R1（BSM:1751「开票金额≤已收−已退−已开」；规矩 9「收到多少进清单多少」）：甲店专属直付 1,000.00 元过账后一分没付，不出行；
     * 经付款确认、真实登记付 600.00 元后出一行 600.00 元。修前过账即按账面出 1,000.00 元：第一处断言即红。
     */
    @Test
    void postedShareWaitsForPaymentAndListsOnlyThePaidPart() throws Exception {
        String bar = bar("甲");
        verify(bar, true, null, NOV.atDay(10), 100_000);
        Session fin = webLogin();
        String nov = settle(NOV);
        postBill(fin, nov);

        assertThat(generate(fin, nov)).as("过账没付不出行").isZero();
        pay(fin, payable(nov, bar), 60_000);
        assertThat(generate(fin, nov)).isEqualTo(1);
        assertThat(amounts(fin, nov)).containsExactly(60_000L);
    }

    /**
     * 第十八批 EH 段第 705 条 705-R4（BSM:1751；规矩 9；同第 617 条「付多少开多少，余款到账后另出差额行」）：1,000.00 元付了 600.00 元，定时作业出一行 600.00 元；
     * 再付 400.00 元，作业另补一行 400.00 元；作业再跑两次不多出行，也不多写生成审计。修前作业不看结算单：第一处断言即红。
     */
    @Test
    void laterPaymentAddsLineThroughScheduledJobWithoutRepeating() throws Exception {
        String bar = bar("甲");
        verify(bar, true, null, NOV.atDay(10), 100_000);
        Session fin = webLogin();
        String nov = settle(NOV);
        postBill(fin, nov);

        pay(fin, payable(nov, bar), 60_000);
        runJob();
        assertThat(amounts(fin, nov)).containsExactly(60_000L);
        pay(fin, payable(nov, bar), 40_000);
        runJob();
        assertThat(amounts(fin, nov)).containsExactlyInAnyOrder(60_000L, 40_000L);
        runJob();
        runJob();
        assertThat(amounts(fin, nov)).as("已开满不重复出行").hasSize(2);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM audit_events WHERE event_name = 'settlement.invoice.generated' AND business_id = ?",
                Integer.class, nov)).as("没有新增行时不写生成审计").isEqualTo(2);
    }

    /**
     * 第十八批 EH 段第 705 条 705-R2（BSM:1751；追-63「待红冲……对应 11 月单」）：11 月餐饮份额 10,000.00 元过账、付清、开出票；12 月撤销
     * 其中 3,000.00 元、另核销 500.00 元，12 月单过账付清。11 月那行列已超开 3,000.00 元、须先红冲并写明撤销追收与对应原月；12 月餐饮行只按自己的正额 500.00 元；
     * 再有追溯应退 500.00 元时两种分开写；红冲后按扣后额重开。修前追收从 12 月份额里抵减、11 月不列已超开：断言即红。
     */
    @Test
    void recoveredDomainShareFlagsOriginalMonthAndKeepsRecoveryMonthOnItsOwn() throws Exception {
        String restaurant = restaurant();
        verify(restaurant, false, null, NOV.atDay(10), 700_000);
        String reversed = verify(restaurant, false, null, NOV.atDay(12), 300_000);
        Session fin = webLogin();
        String nov = settle(NOV);
        postBill(fin, nov);
        payBill(fin, nov);
        assertThat(generate(fin, nov)).isEqualTo(1);
        JsonNode line = only(where(items(fin, NOV), "source_key", CATERING_SHARE));
        assertThat(cent(line, "amount_cent")).as("夹具：11 月餐饮份额").isEqualTo(1_000_000L);
        issue(fin, line);

        reverse(reversed, DEC.atDay(5));
        verify(restaurant, false, null, DEC.atDay(10), 50_000);
        String dec = settle(DEC);
        postBill(fin, dec);
        payBill(fin, dec);

        JsonNode over = only(where(summary(fin, NOV).path("over_issued"), "bill_id", nov));
        assertThat(cent(over, "due_amount_cent")).isEqualTo(700_000L);
        assertThat(cent(over, "over_issued_cent")).isEqualTo(300_000L);
        assertThat(over.path("retro_note").asText()).isEqualTo("2008 年 12 月撤销追收 3,000.00 元，对应 2008 年 11 月单");
        assertThat(over.path("red_reversal_required").asBoolean()).as("已开票的超过应开额，须先红冲").isTrue();
        assertThat(generate(fin, dec)).isEqualTo(1);
        assertThat(amounts(fin, dec)).as("12 月只按自己的正额").containsExactly(50_000L);

        retroLine(dec, "inter_entity", null, "catering", -50_000, nov);
        over = only(where(summary(fin, NOV).path("over_issued"), "bill_id", nov));
        assertThat(cent(over, "due_amount_cent")).isEqualTo(650_000L);
        assertThat(over.path("retro_note").asText())
                .isEqualTo("2008 年 12 月追溯应退 500.00 元；2008 年 12 月撤销追收 3,000.00 元，对应 2008 年 11 月单");

        redReverse(fin, only(where(items(fin, NOV), "source_key", CATERING_SHARE)));
        assertThat(generate(fin, nov)).isEqualTo(1);
        assertThat(cent(only(where(where(items(fin, NOV), "source_key", CATERING_SHARE), "status", "pending")), "amount_cent")).isEqualTo(650_000L);
        assertThat(where(summary(fin, NOV).path("over_issued"), "bill_id", nov)).isEmpty();
    }

    /**
     * 第十八批 EH 段第 709 条 709-R1（BSM:755「单一酒吧门票由酒吧商户……确认已核销部分的门票收入」；ENUM:201「每个主体 × 每类收入」；BSM:1761「税率、税目……按有效规则配置」）：同一酒吧同月
     * 单店门票直付与通票池分账各出一行——直付行走来源「单店门票与指定店直付（酒吧）」、收入类型门票，池行仍为运营服务费；餐饮店的指定店直付行收入类型餐饮、
     * 项目名同餐饮份额初值；没配收款主体的，主体为空、名称取商户名。修前两行都走可分配池来源：断言即红。
     */
    @Test
    void exclusiveShareListsUnderItsOwnSourceApartFromPool() throws Exception {
        String bar = bar("戊");
        String restaurant = restaurant();
        verify(bar, true, null, NOV.atDay(10), 100_000);
        verify(bar, false, pool(40_000, bar), NOV.atDay(11), 0);
        verify(restaurant, true, null, NOV.atDay(12), 20_000);
        Session fin = webLogin();
        String nov = settle(NOV);
        postBill(fin, nov);
        payBill(fin, nov);
        generate(fin, nov);

        JsonNode items = items(fin, NOV);
        JsonNode exclusive = only(where(items, "settlement_item_id", item(nov, bar, "exclusive_full")));
        assertThat(exclusive.path("source_key").asText()).isEqualTo("exclusive_direct_share:bar");
        assertThat(exclusive.path("source_label").asText()).isEqualTo("单店门票与指定店直付（酒吧）");
        assertThat(exclusive.path("income_type").asText()).isEqualTo("ticket");
        assertThat(exclusive.path("subject_entity_id").isNull()).as("没配收款主体").isTrue();
        assertThat(exclusive.path("subject_name").asText()).isEqualTo("撤销追收戊店" + s);
        JsonNode pooled = only(where(items, "settlement_item_id", pooledItem(nov, bar, "exclusive_full")));
        assertThat(pooled.path("source_key").asText()).isEqualTo("pass_pool_share");
        assertThat(pooled.path("income_type").asText()).isEqualTo("spv_service");
        JsonNode dining = only(where(items, "settlement_item_id", item(nov, restaurant, "exclusive_full")));
        assertThat(dining.path("source_key").asText()).isEqualTo("exclusive_direct_share:catering");
        assertThat(dining.path("income_type").asText()).isEqualTo("catering");
        assertThat(dining.path("invoice_item_name").asText()).isEqualTo(jdbc.queryForObject(
                "SELECT invoice_item_name FROM invoice_subject_rules WHERE id = 'isr_src_pass_format_share_catering'", String.class));
    }

    /**
     * 第十八批 EH 段第 707 条 707-R1（BSM:1804「平台内部各主体之间的往来需要开具发票」；追-63「待红冲……对应原月单」；规矩 9；ENUM:45「只有“成功”的退款才计入“已退金额”」；代付来源已改成对外开票）：
     * 11 月代付餐厅 2,000.00、800.00 元，城市项目公司还清、已开票；12 月撤销 800.00 元那笔、另代付 500.00 元，过账后还清。12 月组等于自己的应收 500.00 元、
     * 一分不减；11 月行只减一次、列已超开 800.00 元须先红冲，写明 12 月撤销追收。12 月那笔收款再退回 100.00 元（北京 2009-01-01 凌晨到账），12 月行列已超开
     * 100.00 元、写退款月。修前代付不进清单：第一处生成条数断言即红。
     */
    @Test
    void reversedAdvanceIsDeductedOnceFromOriginalMonth() throws Exception {
        jdbc.update("UPDATE invoice_subject_rules SET invoiceable = TRUE WHERE source_key = 'pass_domain_direct_settlement'");
        String restaurant = restaurant();
        verify(restaurant, true, null, NOV.atDay(10), 200_000, 300_000L);
        String reversed = verify(restaurant, true, null, NOV.atDay(12), 80_000, 100_000L);
        Session fin = webLogin();
        String nov = settle(NOV);
        postBill(fin, nov);
        pay(fin, advance(nov), 280_000);
        assertThat(generateLedger()).isEqualTo(1);
        JsonNode line = only(where(items(fin, NOV), "ledger_source", "pass_domain_direct_settlement"));
        assertThat(cent(line, "amount_cent")).isEqualTo(280_000L);
        issue(fin, line);

        reverse(reversed, DEC.atDay(5));
        verify(restaurant, true, null, DEC.atDay(10), 50_000, 70_000L);
        String dec = settle(DEC);
        postBill(fin, dec);
        assertThat(jdbc.queryForObject("SELECT amount_cent FROM ar_ap_items WHERE source_type = 'pass_domain_direct_settlement'"
                + " AND direction = 'payable' AND source_id = ?", Long.class, dec + "|catering|rcv")).as("夹具：撤销追收挂应付").isEqualTo(80_000L);
        pay(fin, advance(dec), 50_000);

        assertThat(generateLedger()).isEqualTo(1);
        JsonNode decLine = only(where(items(fin, DEC), "ledger_source", "pass_domain_direct_settlement"));
        assertThat(cent(decLine, "amount_cent")).as("12 月组一分不减").isEqualTo(50_000L);
        JsonNode over = only(where(summary(fin, NOV).path("over_issued"), "income_type", "ticket"));
        assertThat(cent(over, "due_amount_cent")).as("只减一次").isEqualTo(200_000L);
        assertThat(cent(over, "over_issued_cent")).isEqualTo(80_000L);
        assertThat(over.path("retro_note").asText()).isEqualTo("2008 年 12 月撤销追收 800.00 元，对应 2008 年 11 月");
        assertThat(over.path("red_reversal_required").asBoolean()).isTrue();
        assertThat(where(summary(fin, DEC).path("over_issued"), "income_type", "ticket")).isEmpty();

        jdbc.update("INSERT INTO finance_refunds (id, target_id, refund_amount_cent, reason, refund_channel, refund_direction, status, created_at,"
                + " source_type, project_id, requested_by, original_payment_ref, updated_at, succeeded_at)"
                + " SELECT ?, id, 10000, '代付多还退回', 'bank_transfer', 'original', 'success', now(), 'ar_ap_payment', ?, ?, ?, now(),"
                + " TIMESTAMPTZ '2008-12-31 18:00:00+00' FROM ar_ap_payments WHERE ar_ap_item_id = ?", "frf_b158_" + s, project, finance, "orig_b158_" + s,
                advance(dec));
        over = only(where(summary(fin, DEC).path("over_issued"), "income_type", "ticket"));
        assertThat(cent(over, "due_amount_cent")).isEqualTo(40_000L);
        assertThat(over.path("retro_note").asText()).isEqualTo("2009 年 1 月退款 100.00 元，对应 2008 年 12 月");
    }

    // ---- 夹具 ----

    /** 本单对城市项目公司的餐饮代付应收。 */
    private String advance(String bill) {
        return jdbc.queryForObject("SELECT id FROM ar_ap_items WHERE source_type = 'pass_domain_direct_settlement' AND direction = 'receivable'"
                + " AND source_id = ?", String.class, bill + "|catering");
    }

    /** 每分钟的定时作业对台账组的同一入口，只取本综合体的组。 */
    private int generateLedger() {
        int created = 0;
        for (var g : ledgerInvoices.groupsToInvoice()) {
            if (project.equals(g.projectId())) {
                created += ledgerInvoices.generate(g, "tester");
            }
        }
        return created;
    }

    /** 该综合体唯一城市项目公司与一家餐饮商户；返回商户号。 */
    private String restaurant() {
        String company = "be_b138rc_city_" + s;
        jdbc.update("INSERT INTO business_entities (id, entity_name, entity_role, status, created_at, updated_at)"
                + " VALUES (?, ?, 'project_company', 'active', now(), now())", company, "撤销追收城市项目公司" + s);
        jdbc.update("INSERT INTO business_entity_projects (business_entity_id, project_id) VALUES (?, ?)", company, project);
        String restaurant = "mch_b138rc_rest_" + s;
        jdbc.update("INSERT INTO merchants (id, merchant_name, merchant_type, project_id, status, created_at, updated_at)"
                + " VALUES (?, ?, 'catering', ?, 'active', now(), now())", restaurant, "撤销追收餐厅" + s, project);
        return restaurant;
    }

    /** 开票清单页「生成」的真实请求，返回新增行数。 */
    private int generate(Session who, String bill) throws Exception {
        return data(postAs(who, ITEMS + "/generate?billId=" + bill, "{}").andExpect(status().isOk())).asInt();
    }

    /** 每分钟的定时作业同一入口（积分账单与台账组两支不在本用例范围）。 */
    private void runJob() {
        new TicketPointsBillingJob(Mockito.mock(TicketPointsBillingService.class), invoices, Mockito.mock(LedgerInvoiceService.class)).run();
    }

    /** 该单各清单行的金额。 */
    private List<Long> amounts(Session who, String bill) throws Exception {
        YearMonth month = YearMonth.from(jdbc.queryForObject("SELECT period_start FROM settlement_bills WHERE id = ?", LocalDate.class, bill));
        return where(items(who, month), "bill_id", bill).stream().map(row -> cent(row, "amount_cent")).toList();
    }

    /** 该店本单过账形成的应付。 */
    private String payable(String bill, String merchant) {
        return jdbc.queryForObject("SELECT a.id FROM ar_ap_items a JOIN settlement_items i ON i.id = a.source_id"
                + " WHERE a.direction = 'payable' AND i.bill_id = ? AND i.merchant_id = ?", String.class, bill, merchant);
    }

    /** 真实登记付款（出款前置已通过的付款确认，第十八批裁决 55）。 */
    private void pay(Session who, String arApItem, long amountCent) throws Exception {
        PaymentConfirmationFixture.approvedArAp(jdbc, arApItem);
        postAs(who, "/api/v1/finance/ar-ap-items/" + arApItem + "/payments", "{\"idempotency_key\":\"b158rc-pay-" + (++seq) + "-" + s
                + "\",\"amount_cent\":" + amountCent + ",\"payment_method\":\"bank_transfer\",\"bank_flow_ref\":\"FLOW-B158RC-" + seq + "-" + s + "\"}")
                .andExpect(status().isOk());
    }

    /** 本单过账形成的应付（分账明细与业态份额）逐笔付清。 */
    private void payBill(Session who, String bill) throws Exception {
        for (Map<String, Object> row : jdbc.queryForList("SELECT id, unpaid_amount_cent FROM ar_ap_items WHERE direction = 'payable'"
                + " AND unpaid_amount_cent > 0 AND (source_id IN (SELECT id FROM settlement_items WHERE bill_id = ?) OR split_part(source_id, '|', 1) = ?)",
                bill, bill)) {
            pay(who, (String) row.get("id"), ((Number) row.get("unpaid_amount_cent")).longValue());
        }
    }

    /**
     * ②③ 共用（同 SettlementStateMachineJdbcIntegrationTests.pooledRecomputationPaysPositiveDeltaAndRecoversNegativeSeparately 的池）：10 月票 T1 覆盖丙、丁
     * （池 2,000.00 元），T2、T3 只覆盖丁、T4 只覆盖丙（各 1,000.00 元）；丁入场 3 人排第 1。11 月丙两张只覆盖自己的票：T6（池 ownPool）、T7（3,000.00 元）。
     * 10、11 月单各自月结、过账，11 月单丙那行开出票；12 月撤销丁在 T3、丙在 T6 的入场，12 月单月结、过账。
     */
    private Mixed mixed(long ownPool) throws Exception {
        String barC = bar("丙");
        String barD = bar("丁");
        String t1 = pool(200_000, barC, barD);
        String t2 = pool(100_000, barD);
        String t3 = pool(100_000, barD);
        String t4 = pool(100_000, barC);
        verify(barC, false, t1, OCT.atDay(20), 0);
        verify(barD, false, t1, OCT.atDay(20), 0);
        verify(barD, false, t2, OCT.atDay(21), 0);
        String otherReversed = verify(barD, false, t3, OCT.atDay(22), 0);
        verify(barC, false, t4, OCT.atDay(23), 0);
        String t6 = pool(ownPool, barC);
        String t7 = pool(300_000, barC);
        String ownReversed = verify(barC, false, t6, NOV.atDay(10), 0);
        verify(barC, false, t7, NOV.atDay(12), 0);
        Session fin = webLogin();

        String oct = settle(OCT);
        postBill(fin, oct);
        String nov = settle(NOV);
        postBill(fin, nov);
        payBill(fin, nov);
        String novItem = pooledItem(nov, barC);
        assertThat(data(postAs(fin, ITEMS + "/generate?billId=" + nov, "{}").andExpect(status().isOk())).asInt()).isEqualTo(1);
        issue(fin, NOV, novItem);

        reverse(otherReversed, DEC.atDay(5));
        reverse(ownReversed, DEC.atDay(5));
        String dec = settle(DEC);
        postBill(fin, dec);
        payBill(fin, dec);
        return new Mixed(fin, nov, dec, novItem, item(dec, barC, "pooled_recovery"), recoveryPart(dec, barC, oct), recoveryPart(dec, barC, nov));
    }

    private record Mixed(Session fin, String nov, String dec, String novItem, String decItem, long positive, long negative) {
    }

    private String bar(String name) {
        String id = "mch_b138rc_" + (++seq) + "_" + s;
        jdbc.update("INSERT INTO merchants (id, merchant_name, merchant_type, project_id, status, created_at, updated_at)"
                + " VALUES (?, ?, 'bar', ?, 'active', now(), now())", id, "撤销追收" + name + "店" + s, project);
        return id;
    }

    /** 售票时固化的池快照（毛额即池、各扣项为 0），出厂方案，覆盖给定酒吧，一人份一次入场。 */
    private String pool(long poolCent, String... bars) {
        String ticket = "tk_b138rc_" + (++seq) + "_" + s;
        PassPoolFixtures.snapshot(jdbc, ticket, project, poolCent, bars);
        return ticket;
    }

    /**
     * 一笔核销落账（北京当日 21:00，交易号同核销落账 ST-VS-核销号）：exclusive 为专属直付（不进池），ticket 非空为池快照票的入场核销。返回核销号。
     */
    private String verify(String merchant, boolean exclusive, String ticket, LocalDate day, long amountCent) {
        return verify(merchant, exclusive, ticket, day, amountCent, null);
    }

    /** 同上；domainShare 非空＝有价指定店套餐，按内部结算价 amountCent 由娱乐平台公司代付。 */
    private String verify(String merchant, boolean exclusive, String ticket, LocalDate day, long amountCent, Long domainShare) {
        String verification = "vf_b138rc_" + (++seq) + "_" + s;
        Timestamp at = Timestamp.from(day.atTime(13, 0).toInstant(ZoneOffset.UTC));
        jdbc.update("INSERT INTO settlement_transactions (id, transaction_no, transaction_type, entitlement_id, entitlement_type, verified_count,"
                        + " total_times, num_people, allocated_revenue_cent, verified_amount_cent, unverified_amount_cent, beneficiary_type, merchant_id,"
                        + " project_id, settlement_status, entitlement_valid_to, exclusive_merchant_id, verification_id, created_at, updated_at,"
                        + " business_at, comp_service_fee_cent, parent_ticket_id, domain_share_cent)"
                        + " VALUES (?, ?, 'verification_settled', ?, ?, 1, 1, 1, ?, ?, 0, 'merchant', ?, ?, 'draft', ?, ?, ?, ?, ?, ?, 0, ?, ?)",
                "st_vs_" + verification, "ST-VS-" + verification, "ent_" + verification, exclusive ? "bar_drink" : "entry",
                amountCent, amountCent, merchant, project, at, exclusive ? merchant : null, verification, at, at, at, ticket, domainShare);
        return verification;
    }

    /** 撤销那笔核销：原月已过账，冲正行照 {@link SettlementReversedConsumer} 的形状（次数、人数、金额取原行之反）落在撤销当日北京 21:00。 */
    private void reverse(String verification, LocalDate day) {
        Timestamp at = Timestamp.from(day.atTime(13, 0).toInstant(ZoneOffset.UTC));
        jdbc.update("INSERT INTO settlement_transactions (id, transaction_no, transaction_type, entitlement_id, entitlement_type, verified_count,"
                + " total_times, num_people, allocated_revenue_cent, verified_amount_cent, unverified_amount_cent, beneficiary_type, merchant_id,"
                + " project_id, settlement_status, entitlement_valid_to, exclusive_merchant_id, verification_id, created_at, updated_at, business_at,"
                + " comp_service_fee_cent, parent_ticket_id, domain_share_cent)"
                + " SELECT 'st_vr_' || ?, 'ST-VR-' || ?, 'verification_reversed', entitlement_id, entitlement_type, -1, total_times, -num_people,"
                + " -verified_amount_cent, -verified_amount_cent, 0, beneficiary_type, merchant_id, project_id, 'draft', entitlement_valid_to,"
                + " exclusive_merchant_id, verification_id, ?, ?, ?, -comp_service_fee_cent, parent_ticket_id, -domain_share_cent"
                + " FROM settlement_transactions WHERE transaction_no = 'ST-VS-' || ?", verification, verification, at, at, at, verification);
    }

    /** 月结作业同一入口：项目口径 settleMonth(项目, 月)（作业以系统主体调用）。 */
    private String settle(YearMonth month) {
        TestSecurityActors.asPlatformAdmin();
        try {
            return settlement.settleMonth(project, month);
        } finally {
            TestSecurityActors.clear();
        }
    }

    /** 结算单页「过账」的真实请求。 */
    private void postBill(Session who, String bill) throws Exception {
        postAs(who, "/api/v1/settlement/bills/" + bill + "/post", "{}").andExpect(status().isOk());
    }

    private String item(String bill, String merchant, String method) {
        return jdbc.queryForObject("SELECT id FROM settlement_items WHERE bill_id = ? AND merchant_id = ? AND distribution_method = ?",
                String.class, bill, merchant, method);
    }

    /** 该店本单的池分账明细（不是追收明细）。 */
    private String pooledItem(String bill, String merchant) {
        return pooledItem(bill, merchant, "");
    }

    /** 同上，同店本单另有专属直付时排除那种方式。 */
    private String pooledItem(String bill, String merchant, String excludedMethod) {
        return jdbc.queryForObject("SELECT id FROM settlement_items WHERE bill_id = ? AND merchant_id = ? AND distribution_method NOT LIKE '%recovery'"
                + " AND distribution_method <> ?", String.class, bill, merchant, excludedMethod);
    }

    private long finalCent(String item) {
        return jdbc.queryForObject("SELECT final_amount_cent FROM settlement_items WHERE id = ?", Long.class, item);
    }

    /** 追收月单上该店追收明细按原月单拆分的那一份（settlement_item_recoveries，月结实算）。 */
    private long recoveryPart(String bill, String merchant, String originalBill) {
        return jdbc.queryForObject("SELECT r.amount_cent FROM settlement_item_recoveries r JOIN settlement_items i ON i.id = r.item_id"
                + " WHERE i.bill_id = ? AND i.merchant_id = ? AND r.original_bill_id = ?", Long.class, bill, merchant, originalBill);
    }

    /** 执行月单上一条已过账的追溯追收行（kind 为专属直付或业态域间份额，原月单 originalBill），同 RetroInvoiceItemsJdbcTests。 */
    private void retroLine(String bill, String kind, String merchant, String format, long cent, String originalBill) {
        String app = "scra_b138rc_" + (++seq) + "_" + s;
        jdbc.update("INSERT INTO settlement_config_retro_applications (id, config_type, config_id, retro_from, retro_to, reason, status, submitted_by,"
                + " reason_category, fee_label) VALUES (?, 'channel_fee', ?, DATE '2008-11-01', DATE '2008-11-30', '合同晚签', 'executed', 'tester',"
                + " 'late_contract', '支付通路费')", app, "cfc_b138rc_" + s);
        String line = "sbrl_b138rc_" + (++seq) + "_" + s;
        jdbc.update("INSERT INTO settlement_bill_retro_lines (id, bill_id, application_id, line_type, kind, merchant_id, business_format, amount_cent, status)"
                + " VALUES (?, ?, ?, 'adjust', ?, ?, ?, ?, 'posted')", line, bill, app, kind, merchant, format, cent);
        jdbc.update("INSERT INTO settlement_bill_retro_line_months (line_id, original_month, original_bill_id, amount_cent) VALUES (?, ?, ?, ?)",
                line, NOV.atDay(1), originalBill, cent);
    }

    /** 开票清单页「登记已开票」：发票号、实际开票金额、实际税额照开票平台结果原样登记（取清单金额与系统计算税额）。 */
    private void issue(Session who, YearMonth month, String settlementItem) throws Exception {
        issue(who, only(where(items(who, month), "settlement_item_id", settlementItem)));
    }

    private void issue(Session who, JsonNode row) throws Exception {
        postAs(who, ITEMS + "/" + row.path("id").asText() + "/status", "{\"status\":\"issued\",\"invoice_no\":\"FP-B138RC-" + (++seq) + "-" + s
                + "\",\"actual_amount_cent\":" + cent(row, "amount_cent") + ",\"actual_tax_cent\":" + cent(row, "vat_amount_cent") + "}")
                .andExpect(status().isOk());
    }

    /** 开票清单页「红冲」：红字发票号、红冲金额（负）、红冲税额照开票平台结果登记。 */
    private void redReverse(Session who, YearMonth month, String settlementItem) throws Exception {
        redReverse(who, only(where(where(items(who, month), "settlement_item_id", settlementItem), "status", "issued")));
    }

    private void redReverse(Session who, JsonNode row) throws Exception {
        postAs(who, ITEMS + "/" + row.path("id").asText() + "/status", "{\"status\":\"reversed\",\"remark\":\"撤销追收后先红冲再重开\",\"red_invoice_no\":\"HZ-B138RC-"
                + (++seq) + "-" + s + "\",\"reversed_amount_cent\":" + -cent(row, "amount_cent") + ",\"reversed_tax_cent\":" + -cent(row, "actual_tax_cent")
                + "}").andExpect(status().isOk());
    }

    private JsonNode items(Session who, YearMonth month) throws Exception {
        return data(getAs(who, ITEMS + "?projectId=" + project + "&periodStart=" + month.atDay(1) + "&size=200").andExpect(status().isOk()))
                .path("items");
    }

    private JsonNode summary(Session who, YearMonth month) throws Exception {
        return data(getAs(who, ITEMS + "/summary?projectId=" + project + "&periodStart=" + month.atDay(1)).andExpect(status().isOk()));
    }

    private static List<JsonNode> where(JsonNode array, String field, String value) {
        List<JsonNode> hits = new ArrayList<>();
        array.forEach(node -> {
            if (value.equals(node.path(field).asText(null))) {
                hits.add(node);
            }
        });
        return hits;
    }

    private static List<JsonNode> where(List<JsonNode> rows, String field, String value) {
        return rows.stream().filter(node -> value.equals(node.path(field).asText(null))).toList();
    }

    private static JsonNode only(List<JsonNode> rows) {
        assertThat(rows).hasSize(1);
        return rows.getFirst();
    }

    private static long cent(JsonNode node, String key) {
        assertThat(node.path(key).isNumber()).as(key + " 是数").isTrue();
        return node.path(key).asLong();
    }

    private ResultActions getAs(Session who, String url) throws Exception {
        return mockMvc.perform(get(url).cookie(who.cookies()).header("X-Terminal-Type", "web"));
    }

    private ResultActions postAs(Session who, String url, String content) throws Exception {
        return mockMvc.perform(post(url).cookie(who.cookies()).header("X-XSRF-TOKEN", who.csrf().getValue()).header("X-Terminal-Type", "web")
                .contentType(MediaType.APPLICATION_JSON).content(content));
    }

    private JsonNode data(ResultActions result) throws Exception {
        return json.readTree(result.andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8)).path("data");
    }

    private Session webLogin() throws Exception {
        MvcResult login = mockMvc.perform(post("/api/v1/auth/login").contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsString(Map.of("login_name", finance, "password", PASSWORD))))
                .andExpect(status().isOk())
                .andReturn();
        return new Session(login.getResponse().getCookie("admin_access_token"), login.getResponse().getCookie("XSRF-TOKEN"),
                login.getResponse().getCookie(BrowserDeviceRegistry.COOKIE));
    }

    private record Session(Cookie access, Cookie csrf, Cookie device) {
        Cookie[] cookies() {
            return new Cookie[] {access, csrf, device};
        }
    }

    private static KeyPair generateMasterKeyPair() {
        try {
            return KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        } catch (Exception exception) {
            throw new IllegalStateException(exception);
        }
    }
}
