package com.complex.platform.settlement;

// 文件版本：V0.01

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.authentication;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.complex.platform.access.AccessActor;
import com.complex.platform.amusement.AmusementBusinessDayTestFixture;
import com.complex.platform.auth.SessionIssuer;
import com.complex.platform.common.BusinessDayResolver;
import com.complex.platform.common.api.ApiException;
import com.complex.platform.governance.review.SupervisorReviewApprovalRequest;
import com.complex.platform.governance.review.SupervisorReviewService;
import com.complex.platform.merchantbilling.MerchantAmountChangeNotifier;
import com.complex.platform.support.AppendOnlyTestBypass;
import com.complex.platform.support.InternalPayDayFixtures;
import com.complex.platform.support.StaffRequestFixture;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.charset.StandardCharsets;
import java.sql.Date;
import java.time.Instant;
import java.time.LocalDate;
import java.time.YearMonth;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Bean;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.context.transaction.TestTransaction;
import org.springframework.test.util.AopTestUtils;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.RequestPostProcessor;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * 第十八批 DH 段第 395 条共用框架（E1-R2 四、E1-R4 ③④⑤、E1-R15、E1-R21）：用假重算器测框架本身——同配置类型按配置行认领、对方结清登记与按登记金额
 * 等比例分、补分、「不执行了」、付账日闸、锁后再核的闸、执行后的通知。假重算器差额经 {@link RetroLedger} 挂单店门票结付（商户为对方），各家汇总记商户；
 * 商户短信替身核对（提交后才发，测试事务不提交）。
 * <p>依据：2026-12-02 E1-Q1「能，按登记的金额等比例分：各方按登记数（例 6500）分，差的（例 100 元）等对方补来再补」；E1-Q2「不执行了」只有最高权限；
 * E1-Q2a「已由最高权限关闭」；E1-Q3「最多按系统算的分……多出来的留在收款公司」；RF-Q1/E1C-Q1「对方已按此费率结过」登记 0 元；追-26、追-54 付账日另给
 * 一条可配的规则；追-94 只有通路费层、佣金层要等对方结清。</p>
 */
@SpringBootTest(properties = {
        "spring.datasource.url=${SETTLE_TEST_DB_URL:jdbc:postgresql://127.0.0.1:5432/complex_test}",
        "spring.datasource.username=complex",
        "spring.datasource.password=${COMPLEX_DATABASE_PASSWORD:complex_dev_pwd}"
})
@AutoConfigureMockMvc
@Transactional
class RetroCounterparty395Tests {

    private static final String BASE = "/api/v1/settlement/config/retro-applications";

    @Autowired private MockMvc mockMvc;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private BusinessDayResolver businessDays;
    @Autowired private SupervisorReviewService reviews;
    @Autowired private PlatformTransactionManager transactions;
    @Autowired private RetroScopes scopes;
    @Autowired private SettlementConfigRetroService service;
    @MockitoBean private MerchantAmountChangeNotifier merchantNotifier;

    private final ObjectMapper json = new ObjectMapper();
    private final String s = UUID.randomUUID().toString().replace("-", "").substring(0, 10);
    private final String project = "prj_k1cp_" + s;
    private final String m1 = "bar_k1cp_1_" + s;
    private final String m2 = "bar_k1cp_2_" + s;
    private StaffRequestFixture fixture;
    private RequestPostProcessor staff;
    private RequestPostProcessor finance;
    private String evidence;
    private LocalDate today;
    private int seq;

    @BeforeEach
    void seed() throws Exception {
        FakeRetro.reset();
        if (!TestTransaction.isActive()) {
            return; // 并发例要提交数据，自己建自己清
        }
        jdbc.update("INSERT INTO projects (id, venue_type, name, status, created_at, updated_at)"
                + " VALUES (?, 'complex', '追溯框架综合体', 'active', now(), now())", project);
        jdbc.update("INSERT INTO merchants (id, merchant_name, merchant_type, status, project_id, created_at, updated_at)"
                + " VALUES (?, '追溯框架酒吧甲', 'bar', 'active', ?, now() - interval '60 days', now())", m1, project);
        jdbc.update("INSERT INTO merchants (id, merchant_name, merchant_type, status, project_id, created_at, updated_at)"
                + " VALUES (?, '追溯框架酒吧乙', 'bar', 'active', ?, now() - interval '60 days', now())", m2, project);
        fixture = new StaffRequestFixture(jdbc);
        staff = fixture.staff("usr_k1cp_cfg_" + s, "staff", project, null, "settlement.config.manage", "settlement.config.view");
        finance = fixture.staff("usr_k1cp_fin_" + s, "staff", project, null, "finance.ar_ap.manage");
        evidence = upload();
        today = businessDays.businessDate(project, null, Instant.now());
    }

    @AfterEach
    void clear() {
        SecurityContextHolder.clearContext();
        FakeRetro.reset();
    }

    // ================= 同配置类型按配置行认领（E1-R2 四） =================

    /** channel_fee 一行 fee_layer=route：两个假重算器各认领一层，提交落到通路费层；该行待审期间停用，批准仍由通路费层执行。 */
    @Test
    void sameConfigTypeIsDispatchedByOwnedRow() throws Exception {
        String row = "cfc_k1o_" + s;
        jdbc.update("INSERT INTO channel_fee_configs (id, project_id, channel, fee_bps, effective_from, status, is_draft, fee_layer)"
                + " VALUES (?, ?, ?, 50, ?, 'active', FALSE, 'route')", row, project, "k1o_" + s, today);
        version(row);
        docs(row, doc("a", m1, 22));

        JsonNode submitted = read(submit(staff, row).andExpect(status().isOk())).path("data");
        assertThat(submitted.path("fee_label").asText()).isEqualTo("支付通路费");
        jdbc.update("UPDATE channel_fee_configs SET status = 'inactive' WHERE id = ?", row);

        approve(submitted.path("review_id").asText());
        assertThat(appStatus(submitted.path("id").asText())).isEqualTo("executed");
        assertThat(labels(submitted.path("id").asText())).containsExactly("单店门票结付（支付通路费追溯补付）");
    }

    // ================= 对方结清（E1-R4 ④、E1-R21） =================

    /** 要等对方结清的：最高权限批准后停在 approved、差额 0 行；不登记直接执行 409 RETRO_COUNTERPARTY_SETTLEMENT_REQUIRED。 */
    @Test
    void approvedWaitsForCounterpartySettlement() throws Exception {
        String app = approvedCounterpartyApplication(22, 22);
        assertThat(appStatus(app)).isEqualTo("approved");
        assertThat(retroRows(app)).isZero();
        isolated(() -> execute(master(), app)).andExpect(status().isConflict())
                .andExpect(jsonPath("$.detail_code").value("RETRO_COUNTERPARTY_SETTLEMENT_REQUIRED"));
    }

    /**
     * 0 元登记（RF-Q1/E1C-Q1）：「对方已按此费率结过」、两数 0、凭证 1 → 同请求执行，两笔全额、状态 executed；不勾「已按此费率结过」而两数都 0 → 400；
     * 勾了而退回填 1 → 400。
     */
    @Test
    void zeroRegistrationAlreadyAtRateExecutesFullImpact() throws Exception {
        String app = approvedCounterpartyApplication(1000, 1000);
        isolated(() -> register(finance, app, false, 0, 0)).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.detail_code").value("VALIDATION_FAILED"));
        isolated(() -> register(finance, app, true, 1, 0)).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.detail_code").value("VALIDATION_FAILED"));

        JsonNode done = read(register(finance, app, true, 0, 0).andExpect(status().isOk())).path("data");
        assertThat(done.path("status").asText()).isEqualTo("executed");
        assertThat(amounts(app)).containsExactlyInAnyOrder(1000L, 1000L);
    }

    /**
     * 等比例与补分（E1-Q1）：两笔各 22（U＝44），登记退回 33 → 17、16、详情写「还差 11.00 元，等对方补来再补」；再登 11 → 第 2 轮增量 5、6，各合计 22，
     * 各家汇总累计、事件 topped_up 一条；每家每轮各一条短信（去重键带轮次）；同一幂等键重放不增行。
     */
    @Test
    void registeredAmountIsSplitProportionallyAndToppedUpLater() throws Exception {
        String app = approvedCounterpartyApplication(22, 22);
        JsonNode first = read(register(finance, app, false, 33, 0).andExpect(status().isOk())).path("data");
        assertThat(first.path("status").asText()).isEqualTo("executed");
        assertThat(amounts(app)).containsExactlyInAnyOrder(17L, 16L);
        JsonNode direction = first.path("counterparty").path("directions").get(0);
        assertThat(direction.path("remaining_cent").asLong()).isEqualTo(11L);
        assertThat(direction.path("text").asText()).contains("还差 0.11 元，等对方补来再补");

        String key = key();
        JsonNode second = read(registerWith(finance, app, false, 11, 0, key).andExpect(status().isOk())).path("data");
        assertThat(amounts(app)).containsExactlyInAnyOrder(17L, 16L, 5L, 6L);
        assertThat(second.path("events").findValuesAsText("event")).containsOnlyOnce("topped_up");
        assertThat(jdbc.queryForList("SELECT party_id || '|' || pay_cent FROM settlement_config_retro_parties WHERE application_id = ?"
                + " AND phase = 'executed'", String.class, app)).containsExactlyInAnyOrder(m1 + "|22", m2 + "|22");
        verify(merchantNotifier).notifyAfterCommit(eq(m1), eq("adjustment"), eq(17L), anyString(), any(), isNull(), isNull(),
                eq("retro:" + app + ":1:" + m1));
        verify(merchantNotifier).notifyAfterCommit(eq(m1), eq("adjustment"), eq(5L), anyString(), any(), isNull(), isNull(),
                eq("retro:" + app + ":2:" + m1));

        registerWith(finance, app, false, 11, 0, key).andExpect(status().isOk());
        assertThat(amounts(app)).hasSize(4);
    }

    /** 登记多于系统数（E1-Q3）：系统 66.00、登记 70.00 → 照收、按 66.00 分，详情写「登记多 4.00 元，留在收款公司」；再按「已按此费率结过」登记 409。 */
    @Test
    void overRegistrationIsCappedAndCannotMixWithAlreadyAtRate() throws Exception {
        String app = approvedCounterpartyApplication(3300, 3300);
        JsonNode done = read(register(finance, app, false, 7000, 0).andExpect(status().isOk())).path("data");
        assertThat(amounts(app)).containsExactlyInAnyOrder(3300L, 3300L);
        JsonNode direction = done.path("counterparty").path("directions").get(0);
        assertThat(direction.path("over_cent").asLong()).isEqualTo(400L);
        assertThat(direction.path("text").asText()).contains("登记多 4.00 元，留在收款公司");
        isolated(() -> register(finance, app, true, 0, 0)).andExpect(status().isConflict())
                .andExpect(jsonPath("$.detail_code").value("RETRO_COUNTERPARTY_AMOUNT_MISMATCH"));
    }

    /**
     * 「不执行了」（E1-Q2）：approved 时提交人撤回 409 RETRO_APPLICATION_NOT_WITHDRAWABLE、点不执行了 403 MASTER_AUTHORITY_REQUIRED；最高权限点了 → abandoned、
     * 差额 0 行，再登记、再执行都 409。待审的点不执行了 409 RETRO_APPLICATION_NOT_ABANDONABLE。
     */
    @Test
    void masterAbandonsApprovedApplication() throws Exception {
        String app = approvedCounterpartyApplication(22, 22);
        isolated(() -> action(staff, app, "withdraw")).andExpect(status().isConflict())
                .andExpect(jsonPath("$.detail_code").value("RETRO_APPLICATION_NOT_WITHDRAWABLE"));
        isolated(() -> action(staff, app, "abandon")).andExpect(status().isForbidden())
                .andExpect(jsonPath("$.detail_code").value("MASTER_AUTHORITY_REQUIRED"));

        assertThat(read(action(master(), app, "abandon").andExpect(status().isOk())).path("data").path("status").asText())
                .isEqualTo("abandoned");
        assertThat(retroRows(app)).isZero();
        isolated(() -> register(finance, app, false, 33, 0)).andExpect(status().isConflict())
                .andExpect(jsonPath("$.detail_code").value("RETRO_APPLICATION_NOT_EXECUTABLE"));
        isolated(() -> execute(master(), app)).andExpect(status().isConflict())
                .andExpect(jsonPath("$.detail_code").value("RETRO_APPLICATION_NOT_EXECUTABLE"));

        String pending = id(submit(staff, counterpartyVersion("p", 22, 22)).andExpect(status().isOk()));
        isolated(() -> action(master(), pending, "abandon")).andExpect(status().isConflict())
                .andExpect(jsonPath("$.detail_code").value("RETRO_APPLICATION_NOT_ABANDONABLE"));
    }

    /** 已执行还差 1.00 元时最高权限点不执行了：关掉还差的部分（remainder_closed_at 有值、状态仍 executed、详情写已由最高权限关闭），再登记 409。 */
    @Test
    void masterClosesRemainderOfExecutedApplication() throws Exception {
        String app = approvedCounterpartyApplication(3300, 3300);
        register(finance, app, false, 6500, 0).andExpect(status().isOk());

        JsonNode closed = read(action(master(), app, "abandon").andExpect(status().isOk())).path("data");
        assertThat(closed.path("status").asText()).isEqualTo("executed");
        JsonNode closedAt = closed.path("remainder_closed_at");
        assertThat(closedAt.isNull() || closedAt.isMissingNode()).isFalse();
        assertThat(closed.path("counterparty").path("directions").get(0).path("text").asText()).contains("还差 1.00 元，已由最高权限关闭");
        isolated(() -> register(finance, app, false, 100, 0)).andExpect(status().isConflict())
                .andExpect(jsonPath("$.detail_code").value("RETRO_APPLICATION_NOT_EXECUTABLE"));
    }

    /**
     * 别家自收的单不进系统应结数（E1-R21 二「别家自收的单据（collectedByOthers…）不进 U、D，按系统数全额改」；2026-12-02 RF-Q3「游乐公司等自收那部分
     * 不等登记，执行时按系统数改」）：酒吧单对方该退 33.00、纯游乐票 6.00；登记对方退回 33.00 → 两单全额执行，详情「对方该退」系统应结 33.00、还差 0；
     * 最高权限点不执行了 409 RETRO_APPLICATION_NOT_ABANDONABLE。把自收单算进系统数（还差 6.00、可关掉），红。
     */
    @Test
    void collectedByOthersStaysOutOfCounterpartyTotals() throws Exception {
        String version = "k1cp_own_" + s;
        version(version);
        docs(version, doc("aown", m1, 3300), own("bown", m2, 600));
        JsonNode submitted = read(submit(staff, version).andExpect(status().isOk())).path("data");
        approve(submitted.path("review_id").asText());
        String app = submitted.path("id").asText();

        JsonNode done = read(register(finance, app, false, 3300, 0).andExpect(status().isOk())).path("data");
        assertThat(done.path("status").asText()).isEqualTo("executed");
        assertThat(amounts(app)).containsExactlyInAnyOrder(3300L, 600L);
        JsonNode direction = done.path("counterparty").path("directions").get(0);
        assertThat(direction.path("system_cent").asLong()).isEqualTo(3300L);
        assertThat(direction.path("remaining_cent").asLong()).isZero();
        assertThat(direction.path("text").asText()).doesNotContain("还差");
        isolated(() -> action(master(), app, "abandon")).andExpect(status().isConflict())
                .andExpect(jsonPath("$.detail_code").value("RETRO_APPLICATION_NOT_ABANDONABLE"));
    }

    // ================= 付账日闸（E1-R4 ③） =================

    /**
     * 走付账日规则的：没配「追溯补退」钱路，批准 409 PAY_DAY_NOT_CONFIGURED（文案含「追溯补退」）、申请仍待审、没有差额行；配上后批准即执行，到期日与固化的
     * 付款时点一致、钱路 retro_adjustment。
     */
    @Test
    void payDayRuleMustBeConfiguredBeforeApproval() throws Exception {
        String version = "k1pd_v_" + s;
        version(version);
        docs(version, doc("a", m1, 22));
        JsonNode submitted = read(submit(staff, version).andExpect(status().isOk())).path("data");
        assertThat(submitted.path("hints").toString()).contains("追溯补退");
        String app = submitted.path("id").asText();

        AmusementBusinessDayTestFixture.master();
        assertThatThrownBy(() -> approveInSavepoint(submitted.path("review_id").asText()))
                .isInstanceOfSatisfying(ApiException.class, error -> {
                    assertThat(error.code()).isEqualTo("PAY_DAY_NOT_CONFIGURED");
                    assertThat(error.getMessage()).contains("追溯补退");
                });
        assertThat(appStatus(app)).isEqualTo("pending_review");
        assertThat(retroRows(app)).isZero();

        jdbc.update("INSERT INTO internal_pay_day_rules (id, kind, route, statement_day, pay_slot, effective_from, status, reason, submitted_by,"
                + " decided_by, decided_at) VALUES (?, 'route', 'retro_adjustment', 1, 1, DATE '2000-01-01', 'approved', '测试夹具',"
                + " 'fixture-finance', 'fixture-approver', now())", "ipdr_k1pd_" + s);
        InternalPayDayFixtures.allWorking(jdbc, today.minusDays(10), today.plusDays(150));
        approve(submitted.path("review_id").asText());
        assertThat(appStatus(app)).isEqualTo("executed");
        assertThat(jdbc.queryForList("SELECT s.route || '|' || (s.scheduled_due_date = i.due_date) FROM internal_payable_schedules s"
                + " JOIN ar_ap_items i ON i.id = s.ar_ap_item_id JOIN settlement_config_retro_ledger l ON l.ar_ap_item_id = i.id"
                + " WHERE l.application_id = ?", String.class, app)).containsExactly("retro_adjustment|true");
    }

    // ================= 锁后再核的闸（E1-R4 ⑤、E1-R2 三） =================

    /** 批准时重算器的执行闸返回一句 → 409 RETRO_NOT_ALLOWED、申请仍待审、没有差额行；闸放行后批准即执行。 */
    @Test
    void executeBlockersStopApproval() throws Exception {
        String version = "k1pl_v_" + s;
        version(version);
        docs(version, doc("a", m1, 22));
        JsonNode submitted = read(submit(staff, version).andExpect(status().isOk())).path("data");
        FakeRetro.BLOCKERS.add("须先提追溯激励申请");

        AmusementBusinessDayTestFixture.master();
        assertThatThrownBy(() -> approveInSavepoint(submitted.path("review_id").asText()))
                .isInstanceOfSatisfying(ApiException.class, error -> {
                    assertThat(error.code()).isEqualTo("RETRO_NOT_ALLOWED");
                    assertThat(error.getMessage()).contains("须先提追溯激励申请");
                });
        assertThat(appStatus(submitted.path("id").asText())).isEqualTo("pending_review");
        assertThat(retroRows(submitted.path("id").asText())).isZero();

        FakeRetro.BLOCKERS.clear();
        approve(submitted.path("review_id").asText());
        assertThat(appStatus(submitted.path("id").asText())).isEqualTo("executed");
    }

    /**
     * 闸在锁后（gatesRunInsideLock；E1-R2 三第 4 步「锁前跑闸会让同一秒批准的两份互相看不见对方的差额」）：两线程，不开测试事务。池上限 30；线程甲执行 A、
     * 写了 22 后持全局执行锁不提交；线程乙执行 B 在 500 毫秒内不返回（等锁），甲提交后乙的闸读到含 A 差额的池、22＋22 超上限 → 409 RETRO_NOT_ALLOWED。
     * 把 requireExecutable 挪到 lockExecution 之前，乙在甲提交前就过了闸、两份都执行，红。要提交数据，自己建自己清（乙的申请在乙的事务里、随回滚）。
     */
    @Test
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    void gatesRunInsideLock() throws Exception {
        String a = "scra_k1lk_a_" + s;
        String b = "scra_k1lk_b_" + s;
        ExecutorService pool = Executors.newFixedThreadPool(2);
        CountDownLatch locked = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        try {
            jdbc.update("INSERT INTO projects (id, venue_type, name, status, created_at, updated_at)"
                    + " VALUES (?, 'complex', '追溯框架综合体', 'active', now(), now())", project);
            jdbc.update("INSERT INTO merchants (id, merchant_name, merchant_type, status, project_id, created_at, updated_at)"
                    + " VALUES (?, '追溯框架酒吧甲', 'bar', 'active', ?, now() - interval '60 days', now())", m1, project);
            today = businessDays.businessDate(project, null, Instant.now());
            version("k1pl_va_" + s);
            version("k1pl_vb_" + s);
            docs("k1pl_va_" + s, doc("a", m1, 22));
            docs("k1pl_vb_" + s, doc("b", m1, 22));
            FakeRetro.POOL_CAP.put(m1, 30L);
            SettlementConfigRetroService target = AopTestUtils.getUltimateTargetObject(service);
            Future<?> first = pool.submit(() -> new TransactionTemplate(transactions).executeWithoutResult(tx -> {
                runPendingExecute(target, a, "k1pl_va_" + s);
                locked.countDown();
                try {
                    release.await(10, TimeUnit.SECONDS);
                } catch (InterruptedException error) {
                    Thread.currentThread().interrupt();
                }
            }));
            assertThat(locked.await(10, TimeUnit.SECONDS)).isTrue();
            Future<String> second = pool.submit(() -> new TransactionTemplate(transactions).execute(tx -> {
                tx.setRollbackOnly();
                try {
                    runPendingExecute(target, b, "k1pl_vb_" + s);
                    return "executed";
                } catch (ApiException error) {
                    return error.code();
                }
            }));
            assertThatThrownBy(() -> second.get(500, TimeUnit.MILLISECONDS)).isInstanceOf(TimeoutException.class);
            release.countDown();
            first.get(10, TimeUnit.SECONDS);
            assertThat(second.get(60, TimeUnit.SECONDS)).isEqualTo("RETRO_NOT_ALLOWED");
        } finally {
            release.countDown(); // 先等甲提交再清
            pool.shutdown();
            pool.awaitTermination(30, TimeUnit.SECONDS);
            List<String> items = jdbc.queryForList("SELECT ar_ap_item_id FROM settlement_config_retro_ledger WHERE application_id = ?", String.class, a);
            jdbc.update("DELETE FROM settlement_config_retro_ledger WHERE application_id = ?", a);
            for (String item : items) {
                AppendOnlyTestBypass.updateOnTable(jdbc, "ar_ap_item_sources", "trg_append_only_d",
                        "DELETE FROM ar_ap_item_sources WHERE ar_ap_item_id = ?", item);
                AppendOnlyTestBypass.updateOnTable(jdbc, "ar_ap_items", "trg_append_only_d", "DELETE FROM ar_ap_items WHERE id = ?", item);
            }
            jdbc.update("DELETE FROM settlement_config_retro_applications WHERE id = ?", a);
            jdbc.update("DELETE FROM merchants WHERE id = ?", m1);
            jdbc.update("DELETE FROM projects WHERE id = ?", project);
        }
    }

    /** 并发例：最高权限本人提交、待执行的申请直插，在本线程事务里直调 run 执行（全局执行锁、取单据、闸、写差额）。 */
    private void runPendingExecute(SettlementConfigRetroService target, String id, String configId) {
        jdbc.update("INSERT INTO settlement_config_retro_applications (id, config_type, config_id, retro_from, retro_to, project_ids, reason_category,"
                + " reason, status, fee_label, submitted_by) VALUES (?, 'channel_fee', ?, ?, ?, ARRAY[?]::text[], 'entry_error', '并发', 'pending_execute',"
                + " '赠送权益预估成本', ?)", id, configId, Date.valueOf(today.minusDays(10)), Date.valueOf(today), project, SessionIssuer.MASTER_USER_ID);
        target.run(new SettlementConfigRetroRecalculator.RetroScope(id, FakeRetro.VERSIONS.get(configId), today.minusDays(10), today, null,
                        Set.of(project)), scopes.recalculator("channel_fee", configId), SettlementConfigRetroService.Mode.EXECUTE, false, 1, null, 0L,
                false);
    }

    // ================= 池闸接线（E1-R20 三、四、五） =================

    /**
     * 第一段超池要多贴 9.00 元（追-79；2026-12-02「给追溯开一种激励审批……有平台审批权限的人批了，这份追溯才能提」）：没有激励 409、不落申请；
     * 批 8.99、或 retro_to 不同的 409；五项全同、该票批 9.00 的才收下。
     */
    @Test
    void poolGuardNeedsAMatchingRetroIncentive() throws Exception {
        String version = "k1pl_vp_" + s;
        version(version);
        docs(version, doc("a", m1, 22));
        String ticket = poolTicket();
        FakeRetro.POOL.put(ticket, 900L);

        isolated(() -> submit(staff, version)).andExpect(status().isConflict())
                .andExpect(jsonPath("$.detail_code").value("RETRO_NOT_ALLOWED"))
                .andExpect(jsonPath("$.message").value(org.hamcrest.Matchers.containsString("追溯激励")));
        assertThat(jdbc.queryForObject("SELECT count(*) FROM settlement_config_retro_applications WHERE config_id = ?", Integer.class, version))
                .isZero();
        retroIncentive(version, today.minusDays(1), ticket, 899L);
        retroIncentive(version, today.minusDays(2), ticket, 900L);
        isolated(() -> submit(staff, version)).andExpect(status().isConflict())
                .andExpect(jsonPath("$.detail_code").value("RETRO_NOT_ALLOWED"));
        retroIncentive(version, today.minusDays(1), ticket, 900L);
        submit(staff, version).andExpect(status().isOk());
    }

    /** 提交时对得上，批准前要多贴变 12.00 元（批后别的追溯先执行）→ 批准 409 RETRO_NOT_ALLOWED、申请仍待审、没有差额行。 */
    @Test
    void poolGuardRejudgesOnApproval() throws Exception {
        String version = "k1pl_vq_" + s;
        version(version);
        docs(version, doc("a", m1, 22));
        String ticket = poolTicket();
        FakeRetro.POOL.put(ticket, 900L);
        retroIncentive(version, today.minusDays(1), ticket, 900L);
        JsonNode submitted = read(submit(staff, version).andExpect(status().isOk())).path("data");
        FakeRetro.POOL.put(ticket, 1_200L);

        AmusementBusinessDayTestFixture.master();
        assertThatThrownBy(() -> approveInSavepoint(submitted.path("review_id").asText()))
                .isInstanceOfSatisfying(ApiException.class, error -> assertThat(error.code()).isEqualTo("RETRO_NOT_ALLOWED"));
        assertThat(appStatus(submitted.path("id").asText())).isEqualTo("pending_review");
        assertThat(retroRows(submitted.path("id").asText())).isZero();
    }

    /** 详情 incentives 一节（E1-R6）列出五项全同的已批追溯激励：张数、合计、批准人。 */
    @Test
    void detailListsTheMatchingRetroIncentive() throws Exception {
        String version = "k1pl_vr_" + s;
        version(version);
        docs(version, doc("a", m1, 22));
        String ticket = poolTicket();
        FakeRetro.POOL.put(ticket, 900L);
        retroIncentive(version, today.minusDays(1), ticket, 900L);

        String app = id(submit(staff, version).andExpect(status().isOk()));
        JsonNode incentives = read(mockMvc.perform(get(BASE + "/" + app).with(master())).andExpect(status().isOk())).path("data").path("incentives");
        assertThat(incentives).hasSize(1);
        assertThat(incentives.get(0).path("ticket_count").asInt()).isEqualTo(1);
        assertThat(incentives.get(0).path("subsidy_cent").asLong()).isEqualTo(900L);
        assertThat(incentives.get(0).path("decided_by").asText()).isEqualTo(SessionIssuer.MASTER_USER_ID);
        assertThat(incentives.get(0).path("decided_by_name").asText()).isNotBlank();
    }

    // ================= 通知（E1-R15） =================

    /** 商户短信：执行后每家恰一条，正文含「补给您」「年」「月」，不含「负」「−」「万分比」；提交（预览）与撤回都不发。 */
    @Test
    void merchantsGetOneMessageEachOnlyAfterExecution() throws Exception {
        String version = "k1pl_vm_" + s;
        version(version);
        docs(version, doc("a", m1, 2200), doc("b", m2, 1100));
        String withdrawn = id(submit(staff, version).andExpect(status().isOk()));
        action(staff, withdrawn, "withdraw").andExpect(status().isOk());
        verify(merchantNotifier, never()).notifyAfterCommit(anyString(), anyString(), anyLong(), anyString(), any(), any(), any(), anyString());

        String app = id(submit(master(), version).andExpect(status().isOk()));
        verify(merchantNotifier, never()).notifyAfterCommit(anyString(), anyString(), anyLong(), anyString(), any(), any(), any(), anyString());
        execute(master(), app).andExpect(status().isOk());

        org.mockito.ArgumentCaptor<String> body = org.mockito.ArgumentCaptor.forClass(String.class);
        verify(merchantNotifier).notifyAfterCommit(eq(m1), eq("adjustment"), eq(2200L), body.capture(), any(), isNull(), isNull(),
                eq("retro:" + app + ":1:" + m1));
        verify(merchantNotifier).notifyAfterCommit(eq(m2), eq("adjustment"), eq(1100L), anyString(), any(), isNull(), isNull(),
                eq("retro:" + app + ":1:" + m2));
        assertThat(body.getValue()).contains("补给您 22.00 元", "年", "月").doesNotContain("负", "−", "万分比");
    }

    /** 公司通知：该公司两个持日结锁定权限、公司归属为该公司的人各一条系统通知；没有这种人的公司不发、不报错。 */
    @Test
    void companyFinanceLeadsAreNotified() throws Exception {
        String company = "ent_k1cp_" + s;
        String lonely = "ent_k1cp_none_" + s;
        for (String user : List.of("usr_k1cp_l1_" + s, "usr_k1cp_l2_" + s)) {
            fixture.staff(user, "staff", project, null, "finance.daily_close.lock");
            jdbc.update("INSERT INTO staff_profiles (id, project_id, merchant_id, user_id, name, registration_status, status, company_id,"
                    + " created_at, updated_at) VALUES (?, ?, NULL, ?, '财务负责人', 'approved', 'active', ?, now(), now())",
                    "stf_" + user, project, user, company);
        }
        jdbc.update("INSERT INTO business_entities (id, entity_name, entity_role, status, created_at, updated_at)"
                + " VALUES (?, '追溯框架孤公司', 'platform', 'active', now(), now())", lonely);
        FakeRetro.ENTITIES.put("a", company);
        FakeRetro.ENTITIES.put("b", lonely);
        String version = "k1pl_ve_" + s;
        version(version);
        docs(version, doc("a", m1, 2200), doc("b", m2, -1100));

        String app = id(submit(master(), version).andExpect(status().isOk()));
        execute(master(), app).andExpect(status().isOk());

        assertThat(jdbc.queryForList("SELECT p.user_id FROM employee_notices n JOIN staff_profiles p ON p.id = n.staff_profile_id"
                + " WHERE n.title = '追溯调整通知' AND n.body LIKE ?", String.class, "%追溯%"))
                .containsExactlyInAnyOrder("usr_k1cp_l1_" + s, "usr_k1cp_l2_" + s);
        // E1-R15「一个人都没有时只在申请详情与审计里写「没找到财务负责人」，不另找人」
        List<String> missing = new ArrayList<>();
        read(mockMvc.perform(get(BASE + "/" + app).with(master())).andExpect(status().isOk())).path("data").path("events").forEach(e -> {
            if ("finance_lead_missing".equals(e.path("event").asText())) {
                missing.add(e.path("actor_name").asText() + " " + e.path("event_label").asText() + "：" + e.path("note").asText());
            }
        });
        assertThat(missing).containsExactly("系统 没找到财务负责人：追溯框架孤公司");
        assertThat(jdbc.queryForList("SELECT metadata->>'finance_lead_missing' FROM audit_events WHERE event_name = ? AND business_id = ?",
                String.class, "settlement.config.retro_application.finance_lead_missing", app))
                .containsExactly("追溯框架孤公司：没找到财务负责人");
    }

    // ---------- 夹具 ----------

    /** 要等对方结清的假版本，两笔影响 up1、up2（酒吧甲、乙各一笔）；提交后最高权限批准，返回申请编号。 */
    private String approvedCounterpartyApplication(long up1, long up2) throws Exception {
        JsonNode submitted = read(submit(staff, counterpartyVersion("v", up1, up2)).andExpect(status().isOk())).path("data");
        approve(submitted.path("review_id").asText());
        return submitted.path("id").asText();
    }

    private String counterpartyVersion(String tag, long up1, long up2) {
        String version = "k1cp_" + tag + "_" + s;
        version(version);
        docs(version, doc("a" + tag, m1, up1), doc("b" + tag, m2, up2));
        return version;
    }

    /** 一张池快照通票（直插，出厂方案）：酒吧甲毛额 10000、各扣项 0，第一段酒吧甲固定 10000（池恰好够）。返回票号。 */
    private String poolTicket() {
        String type = "tt_k1cp_" + s;
        String order = "o_k1cp_pool_" + s;
        String ticket = "tk_k1cp_pool_" + s;
        jdbc.update("INSERT INTO ticket_types (id, ticket_name, base_calendar_price_mode, stock_required, status, created_at, updated_at)"
                + " VALUES (?, '追溯框架通票', 'fixed_price', FALSE, 'published', now(), now())", type);
        jdbc.update("INSERT INTO ticket_orders (id, order_no, ticket_type_id, quantity, sales_channel, amount_cent, currency, pay_status,"
                + " issue_status, status, created_at, updated_at, project_id, paid_at) VALUES (?, ?, ?, 1, 'app', 10000, 'CNY', 'paid', 'issued',"
                + " 'created', now(), now(), ?, now())", order, order, type, project);
        jdbc.update("INSERT INTO ticket_instances (id, ticket_no, order_id, ticket_type_id, seq_in_order, status, created_at, updated_at)"
                + " VALUES (?, ?, ?, ?, 1, 'active', now(), now())", ticket, ticket, order, type);
        jdbc.update("INSERT INTO pass_pool_snapshots (ticket_instance_id, order_id, project_id, ticket_type_id, slots, visits, bar_gross_cent,"
                + " route_fee_cent, sales_channel_fee_cent, gift_cost_cent, service_fee_cent, pool_cent, scheme_version_id, covered_bar_ids)"
                + " VALUES (?, ?, ?, ?, 1, 1, 10000, 0, 0, 0, 0, 10000, 'tdsv_factory', CAST(? AS text[]))", ticket, order, project, type,
                "{" + m1 + "}");
        jdbc.update("INSERT INTO pass_pool_snapshot_first_segment (ticket_instance_id, merchant_id, rule_type, amount_cent)"
                + " VALUES (?, ?, 'fixed', 10000)", ticket, m1);
        return ticket;
    }

    /** 已批追溯激励（夹具直插）：费种、版本、起止日（起＝提交用的今天前 10 天）、本综合体，该票批 subsidy。 */
    private void retroIncentive(String configId, LocalDate to, String ticket, long subsidy) {
        String id = "pri_k1cp_" + (++seq) + "_" + s;
        jdbc.update("INSERT INTO pass_retro_incentive_applications (id, config_type, config_id, retro_from, retro_to, project_ids, reason,"
                + " ticket_count, subsidy_cent, status, submitted_by, decided_by, decided_at) VALUES (?, 'channel_fee', ?, ?, ?, ARRAY[?], '合同晚签',"
                + " 1, ?, 'approved', 'usr_k1cp_x', ?, now())", id, configId, today.minusDays(10), to, project, subsidy, SessionIssuer.MASTER_USER_ID);
        jdbc.update("INSERT INTO pass_retro_incentive_tickets (application_id, ticket_instance_id, subsidy_cent) VALUES (?, ?, ?)", id, ticket, subsidy);
    }

    private void version(String configId) {
        FakeRetro.VERSIONS.put(configId, new SettlementConfigRetroRecalculator.RetroVersion("channel_fee", configId, "支付通路费：追溯框架综合体 · 0.5%",
                today, null, project, null, false, "0.5%"));
    }

    private void docs(String configId, SettlementConfigRetroRecalculator.RetroDocument... docs) {
        FakeRetro.DOCS.put(configId, List.of(docs));
    }

    private SettlementConfigRetroRecalculator.RetroDocument doc(String tag, String merchant, long impact) {
        return new SettlementConfigRetroRecalculator.RetroDocument("ticket", "tk_k1cp_" + tag + "_" + s, "门票 " + tag, today.minusDays(3),
                project, merchant, null, "bar", merchant, "cfc_old", "0.3%", 0L, impact, null, null, false, false, List.of());
    }

    /** 别家自收的单（纯游乐票：页面写「自收，不产生补退」、collectedByOthers）。 */
    private SettlementConfigRetroRecalculator.RetroDocument own(String tag, String merchant, long impact) {
        return new SettlementConfigRetroRecalculator.RetroDocument("ticket", "tk_k1cp_" + tag + "_" + s, "门票 " + tag, today.minusDays(3),
                project, merchant, null, "bar", merchant, "cfc_old", "0.3%", 0L, impact, null, null, true, true, List.of());
    }

    private ResultActions submit(RequestPostProcessor who, String configId) throws Exception {
        return mockMvc.perform(post(BASE).with(who).contentType(MediaType.APPLICATION_JSON).content("""
                {"idempotency_key": "%s", "config_type": "channel_fee", "config_id": "%s", "retro_from": "%s",
                 "reason_category": "entry_error", "reason": "录错", "evidence_attachment_ids": ["%s"]}"""
                .formatted(key(), configId, today.minusDays(10), evidence)));
    }

    private ResultActions register(RequestPostProcessor who, String app, boolean atRate, long refunded, long paid) throws Exception {
        return registerWith(who, app, atRate, refunded, paid, key());
    }

    private ResultActions registerWith(RequestPostProcessor who, String app, boolean atRate, long refunded, long paid, String idem)
            throws Exception {
        return mockMvc.perform(post(BASE + "/" + app + "/counterparty-settlements").with(who).contentType(MediaType.APPLICATION_JSON)
                .content("""
                        {"idempotency_key": "%s", "already_at_rate": %s, "refunded_cent": %d, "paid_cent": %d, "settled_on": "%s",
                         "evidence_attachment_ids": ["%s"]}""".formatted(idem, atRate, refunded, paid, today.minusDays(1), evidence)));
    }

    private ResultActions execute(RequestPostProcessor who, String app) throws Exception {
        return action(who, app, "execute");
    }

    private ResultActions action(RequestPostProcessor who, String app, String action) throws Exception {
        return mockMvc.perform(post(BASE + "/" + app + "/" + action).with(who).contentType(MediaType.APPLICATION_JSON)
                .content("{\"idempotency_key\": \"" + key() + "\"}"));
    }

    private void approve(String review) {
        AmusementBusinessDayTestFixture.master();
        reviews.approve(review, new SupervisorReviewApprovalRequest("k1cp-" + UUID.randomUUID(), "复核", List.of(), null, "approved", "核实"));
        SecurityContextHolder.clearContext();
    }

    private void approveInSavepoint(String review) {
        TransactionTemplate nested = new TransactionTemplate(transactions);
        nested.setPropagationBehavior(TransactionDefinition.PROPAGATION_NESTED);
        nested.executeWithoutResult(tx -> reviews.approve(review,
                new SupervisorReviewApprovalRequest("k1cp-" + UUID.randomUUID(), "复核", List.of(), null, "approved", "核实")));
    }

    /** 预期失败的请求放在保存点里发（失败会让测试事务标只回滚，后面要开保存点的预览就建不了；生产每个请求各自一个事务）。 */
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

    private String appStatus(String app) {
        return jdbc.queryForObject("SELECT status FROM settlement_config_retro_applications WHERE id = ?", String.class, app);
    }

    private int retroRows(String app) {
        return jdbc.queryForObject("SELECT count(*) FROM settlement_config_retro_ledger WHERE application_id = ?", Integer.class, app);
    }

    private List<Long> amounts(String app) {
        return jdbc.queryForList("SELECT i.amount_cent FROM ar_ap_items i JOIN settlement_config_retro_ledger l ON l.ar_ap_item_id = i.id"
                + " WHERE l.application_id = ?", Long.class, app);
    }

    private List<String> labels(String app) {
        return jdbc.queryForList("SELECT i.display_label FROM ar_ap_items i JOIN settlement_config_retro_ledger l ON l.ar_ap_item_id = i.id"
                + " WHERE l.application_id = ?", String.class, app);
    }

    private String id(ResultActions result) throws Exception {
        return read(result).path("data").path("id").asText();
    }

    private JsonNode read(ResultActions result) throws Exception {
        return json.readTree(result.andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8));
    }

    private String key() {
        return "k1cp-" + (++seq) + "-" + s;
    }

    private String upload() throws Exception {
        String body = mockMvc.perform(multipart("/api/v1/evidence/attachments/upload")
                        .file(new MockMultipartFile("file", "statement.pdf", "application/pdf", "%PDF-1.4 k1".getBytes(StandardCharsets.UTF_8)))
                        .param("business_type", "settlement_config_retro_application").with(master()))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        return json.readTree(body).path("data").path("id").asText();
    }

    private static RequestPostProcessor master() {
        AccessActor actor = new AccessActor(SessionIssuer.MASTER_USER_ID, SessionIssuer.MASTER_USERNAME, SessionIssuer.MASTER_ACCOUNT_TYPE,
                "platform-company", null, "active");
        return request -> {
            request.addHeader("X-Terminal-Type", "web");
            return authentication(new UsernamePasswordAuthenticationToken(actor, null,
                    List.of(new SimpleGrantedAuthority("ROLE_P0_STAFF")))).postProcessRequest(request);
        };
    }

    /** 假重算器：k1cp_ 要等对方结清、k1pd_ 走付账日规则、k1pl_ 不等不走；route、sales 两个按 channel_fee_configs.fee_layer 认领。 */
    @TestConfiguration
    static class Fakes {
        @Bean
        FakeRetro k1CounterpartyFake(RetroLedger ledger, JdbcTemplate jdbc) {
            return new FakeRetro("k1cp_", null, "支付通路费", true, false, ledger, jdbc);
        }

        @Bean
        FakeRetro k1PayDayFake(RetroLedger ledger, JdbcTemplate jdbc) {
            return new FakeRetro("k1pd_", null, "门票综合服务费", false, true, ledger, jdbc);
        }

        @Bean
        FakeRetro k1PlainFake(RetroLedger ledger, JdbcTemplate jdbc) {
            return new FakeRetro("k1pl_", null, "赠送权益预估成本", false, false, ledger, jdbc);
        }

        @Bean
        FakeRetro k1RouteFake(RetroLedger ledger, JdbcTemplate jdbc) {
            return new FakeRetro(null, "route", "支付通路费", false, false, ledger, jdbc);
        }

        @Bean
        FakeRetro k1SalesFake(RetroLedger ledger, JdbcTemplate jdbc) {
            return new FakeRetro(null, "sales", "第三方平台佣金", false, false, ledger, jdbc);
        }
    }

    /**
     * 差额经 RetroLedger 挂单店门票结付（对方＝商户），本轮增量＝本轮目标 − 此前各轮已挂；预览不记已挂。排在真实重算器之前（真实的通路费层也按
     * fee_layer＝route 认领）；POOL 非空时按通路费层的池增量过池闸。
     */
    static final class FakeRetro implements SettlementConfigRetroRecalculator, org.springframework.core.Ordered {
        static final Map<String, RetroVersion> VERSIONS = new ConcurrentHashMap<>();
        static final Map<String, List<RetroDocument>> DOCS = new ConcurrentHashMap<>();
        static final Map<String, Long> APPLIED = new ConcurrentHashMap<>();
        static final List<String> BLOCKERS = new CopyOnWriteArrayList<>();
        static final Map<String, Long> POOL_CAP = new ConcurrentHashMap<>();
        static final Map<String, String> ENTITIES = new ConcurrentHashMap<>();
        static final Map<String, Long> POOL = new ConcurrentHashMap<>();

        private final String prefix;
        private final String layer;
        private final String label;
        private final boolean counterparty;
        private final boolean payDay;
        private final RetroLedger ledger;
        private final JdbcTemplate jdbc;

        FakeRetro(String prefix, String layer, String label, boolean counterparty, boolean payDay, RetroLedger ledger, JdbcTemplate jdbc) {
            this.prefix = prefix;
            this.layer = layer;
            this.label = label;
            this.counterparty = counterparty;
            this.payDay = payDay;
            this.ledger = ledger;
            this.jdbc = jdbc;
        }

        static void reset() {
            VERSIONS.clear();
            DOCS.clear();
            BLOCKERS.clear();
            POOL_CAP.clear();
            ENTITIES.clear();
            POOL.clear();
        }

        @Override
        public int getOrder() {
            return HIGHEST_PRECEDENCE;
        }

        @Override
        public Map<String, Long> poolIncreases(RetroScope scope, List<RetroDocument> docs) {
            return Map.copyOf(POOL);
        }

        @Override
        public String poolComponent() {
            return POOL.isEmpty() ? null : "route_fee";
        }

        @Override
        public String configType() {
            return "channel_fee";
        }

        @Override
        public boolean owns(String configId) {
            if (layer == null) {
                return configId.startsWith(prefix);
            }
            return jdbc.queryForList("SELECT fee_layer FROM channel_fee_configs WHERE id = ?", String.class, configId).contains(layer);
        }

        @Override
        public String feeLabel() {
            return label;
        }

        @Override
        public List<RetroVersion> versions() {
            return VERSIONS.values().stream().filter(v -> owns(v.configId())).toList();
        }

        @Override
        public RetroVersion version(String configId) {
            return owns(configId) ? VERSIONS.get(configId) : null;
        }

        @Override
        public List<RetroDocument> documents(RetroScope scope) {
            return DOCS.getOrDefault(scope.version().configId(), List.of());
        }

        @Override
        public List<String> nonFinalDays(RetroScope scope, List<RetroDocument> docs) {
            return List.of();
        }

        @Override
        public List<String> executeBlockers(RetroScope scope, List<RetroDocument> docs, YearMonth executionMonth) {
            List<String> blockers = new ArrayList<>(BLOCKERS);
            for (Map.Entry<String, Long> cap : POOL_CAP.entrySet()) {
                long posted = jdbc.queryForObject("SELECT COALESCE(sum(i.amount_cent), 0) FROM ar_ap_items i JOIN settlement_config_retro_ledger l"
                        + " ON l.ar_ap_item_id = i.id WHERE i.merchant_id = ?", Long.class, cap.getKey());
                long adding = docs.stream().filter(d -> cap.getKey().equals(d.merchantId())).mapToLong(RetroDocument::impactCent).sum();
                if (posted + adding > cap.getValue()) {
                    blockers.add("池上限不够：已挂 " + posted + "，本次要加 " + adding);
                }
            }
            return blockers;
        }

        @Override
        public boolean needsCounterpartySettlement() {
            return counterparty;
        }

        @Override
        public boolean usesPayDayRules() {
            return payDay;
        }

        @Override
        public String apply(RetroExecution exec, RetroDocument doc) {
            String key = exec.applicationId() + "|" + doc.documentId();
            long target = exec.targets().getOrDefault(doc.documentId(), doc.impactCent());
            long increment = target - APPLIED.getOrDefault(key, 0L);
            String id = ledger.post(exec, new RetroLedger.Entry(exec.applicationId(), "exclusive", increment, "merchant", doc.merchantId(),
                    doc.merchantId(), doc.projectId(), doc.projectId(), "ticket_distribution", doc.documentId() + "#" + exec.round(),
                    List.of(YearMonth.from(doc.businessDate()).toString()), exec.executionMonth(), payDay ? null : exec.executionDay(),
                    "单店门票结付", null, null, null));
            exec.parties().add("paid", "merchant", doc.merchantId(), "exclusive", increment);
            String entity = ENTITIES.get(doc.documentId().substring("tk_k1cp_".length(), doc.documentId().lastIndexOf('_')));
            if (entity != null) {
                exec.parties().add("paid", "entity", entity, "inter_entity", increment);
            }
            if (!exec.preview()) {
                APPLIED.put(key, target);
            }
            return id;
        }
    }
}
