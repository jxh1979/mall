package com.complex.platform.settlement;

// 文件版本：V0.08

import static com.complex.platform.support.DailyCloseFixture.markRangeFinal;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.authentication;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.complex.platform.access.AccessActor;
import com.complex.platform.access.staff.JdbcStaffRepository;
import com.complex.platform.access.staff.StaffApprovalService;
import com.complex.platform.access.staff.StaffService;
import com.complex.platform.amusement.AmusementBusinessDayTestFixture;
import com.complex.platform.analytics.AnalyticsRecords;
import com.complex.platform.analytics.AnalyticsRepository;
import com.complex.platform.auth.SessionIssuer;
import com.complex.platform.common.BusinessDayResolver;
import com.complex.platform.common.Hashing;
import com.complex.platform.common.api.ApiException;
import com.complex.platform.governance.review.SupervisorReviewApprovalRequest;
import com.complex.platform.governance.review.SupervisorReviewService;
import com.complex.platform.support.StaffRequestFixture;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.LocalDate;
import java.time.YearMonth;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.RequestPostProcessor;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * 第十八批 CR 段第 395 条 395-R1、395-R2 与 DH 段共用框架（BSM:521「确需追溯适用到生效日之前的，属于例外，必须单独申请、说明追溯范围与理由，经最高权限审批后
 * 才可执行，追溯的范围与影响金额逐笔留痕。」；BSM:576「持授权 U 盘密钥的最高权限本人发起的操作，不需要经过任何审批。」；第十八批裁决 82「申请时系统按新版本逐笔重算、
 * 列出逐笔影响金额；最高权限批准后（本人提交不需审批）自动补记调整、多退少补；原单锁定版本不改，另记追溯记录」）：卡座提成费率版本的追溯适用申请。结算配置页真实
 * 请求（蛇形键）与真实授权链，夹具随测试事务回滚。
 *
 * <p>DH 段改接共用框架（E1-R1～E1-R8、E1-R12、E1-R15、E1-R16、EC-R4）：提交只预览、最高权限本人提交的待其点执行；附件与原因分类必填；按综合体过范围闸；
 * 起止日到生效当天只收启用那一刻之前的单；退回再交、撤回；批时与执行时两份明细；全中文；日结上挂追溯差额。酒吧 60 天前建档（未最终营业日要查），
 * 账单都带开台会话（开台时刻同下单时刻，开台营业日优先）。</p>
 */
@SpringBootTest(properties = {
        "spring.datasource.url=${SETTLE_TEST_DB_URL:jdbc:postgresql://127.0.0.1:5432/complex_test}",
        "spring.datasource.username=complex",
        "spring.datasource.password=${COMPLEX_DATABASE_PASSWORD:complex_dev_pwd}"
})
@AutoConfigureMockMvc
@Transactional
class SettlementConfigRetroApplication395Tests {

    private static final String BASE = "/api/v1/settlement/config";

    @Autowired private MockMvc mockMvc;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private com.complex.platform.common.crypto.PiiCipher pii;
    @Autowired private BusinessDayResolver businessDays;
    @Autowired private SupervisorReviewService reviews;
    @Autowired private SettlementConfigScheduledActivationService activation;
    @Autowired private PlatformTransactionManager transactions;
    @Autowired private JdbcStaffRepository staffRepository;
    @Autowired private CommissionRateRetroRecalculator commissionRecalculator;
    @Autowired private StaffApprovalService approvals;
    @Autowired private AnalyticsRepository analytics;

    private final ObjectMapper json = new ObjectMapper();
    private final String s = UUID.randomUUID().toString().replace("-", "").substring(0, 10);
    private final String project = "prj_c395_" + s;
    private final String bar = "bar_c395_" + s;
    private final String bar2 = "bar2_c395_" + s;
    private final String sellerA = "usr_c395_a_" + s;
    private final String sellerB = "usr_c395_b_" + s;
    private final String company = "ent_c395_" + s;
    private RequestPostProcessor staff;
    private String evidence;
    /** 酒吧今天的营业日＝已生效版本的生效起始日期；追溯范围 [from, today − 1]。 */
    private LocalDate barToday;
    private LocalDate from;
    private int seq;
    private StaffRequestFixture staffFixture;

    @BeforeEach
    void seed() throws Exception {
        jdbc.update("INSERT INTO projects (id, venue_type, name, status, created_at, updated_at)"
                + " VALUES (?, 'complex', '追溯适用综合体', 'active', now(), now())", project);
        jdbc.update("INSERT INTO merchants (id, merchant_name, merchant_type, status, project_id, created_at, updated_at)"
                + " VALUES (?, '追溯适用酒吧甲', 'bar', 'active', ?, now() - interval '60 days', now())", bar, project);
        jdbc.update("INSERT INTO bar_commission_notice_periods(id,merchant_id,project_id,notice_days,min_days,max_days,effective_from,updated_by)"
                + " VALUES(?,?,?,1,1,5,DATE '2020-01-01','fixture')", "notice_" + bar, bar, project);
        jdbc.update("INSERT INTO merchants (id, merchant_name, merchant_type, status, project_id, created_at, updated_at)"
                + " VALUES (?, '追溯适用酒吧乙', 'bar', 'active', ?, now() - interval '60 days', now())", bar2, project);
        for (String id : List.of(sellerA, sellerB)) {
            jdbc.update("INSERT INTO access_users (id, username, account_type, organization_id, merchant_id, status, created_at)"
                    + " VALUES (?, ?, 'staff', ?, NULL, 'active', now())", id, id, project);
        }
        profile(sellerA, "销售甲");
        profile(sellerB, "销售乙");
        staff = staffFixture().staff("usr_c395_cfg_" + s, "staff", project, null, "settlement.config.manage", "settlement.config.view");
        evidence = upload();
        barToday = businessDays.merchantBusinessDate(project, bar, Instant.now());
        from = barToday.minusDays(10);
        // 范围内：-3 日按 1500 计提 15000（新费率 2000 → 20000，少补 5000）；-2 日按 2500 计提 12500（新费率 → 10000，多退 2500）。
        commission("a", bar, sellerA, "sales", at(barToday.minusDays(3), 14), barToday.minusDays(3), "settled", 100_000, 1500, "calculated");
        commission("b", bar, sellerB, "sales", at(barToday.minusDays(2), 14), barToday.minusDays(2), "settled", 50_001, 2500, "calculated");
        // 范围外或不适用：早于追溯起始日、非销售人员档、已作废、另一家酒吧。
        commission("early", bar, sellerA, "sales", at(barToday.minusDays(20), 14), barToday.minusDays(20), "settled", 100_000, 1500,
                "calculated");
        commission("nonsales", bar, sellerA, "non_sales", at(barToday.minusDays(3), 14), barToday.minusDays(3), "settled", 100_000, 1000,
                "calculated");
        commission("void", bar, sellerA, "sales", at(barToday.minusDays(3), 14), barToday.minusDays(3), "settled", 100_000, 1500, "void");
        commission("other", bar2, sellerB, "sales", at(barToday.minusDays(3), 14), barToday.minusDays(3), "settled", 100_000, 1500,
                "calculated");
    }

    @AfterEach
    void clear() {
        SecurityContextHolder.clearContext();
    }

    private StaffRequestFixture staffFixture() {
        if (staffFixture == null) {
            staffFixture = new StaffRequestFixture(jdbc);
        }
        return staffFixture;
    }

    /**
     * ① 结算配置管理人员按页面真实请求（蛇形键）对该酒吧销售人员档的已生效版本申请追溯：进最高权限审批（不是普通复核），逐笔列出范围内两笔的影响金额
     * （逐笔金额＝提成基数 × 新费率四舍五入 − 原计提），追溯截止到生效起始日期前一日；审批前不入账、原计提不动；申请页列出可申请的版本与该申请。
     */
    @Test
    void staffSubmitsItemizedApplicationIntoTopAuthorityReview() throws Exception {
        String version = activeVersion();
        JsonNode data = read(submit(staff, version, from, "提成比例本月 15 日谈定，约定自当月 1 日起执行")
                .andExpect(status().isOk())).path("data");

        assertThat(data.path("status").asText()).isEqualTo("pending_review");
        assertThat(data.path("retro_from").asText()).isEqualTo(from.toString());
        assertThat(data.path("retro_to").asText()).isEqualTo(barToday.minusDays(1).toString());
        assertThat(data.path("submitted_impact_cent").asLong()).isEqualTo(2500L);
        assertThat(data.path("items")).hasSize(2);
        assertThat(data.path("items").get(0).path("document_id").asText()).isEqualTo("cm_c395_a_" + s);
        assertThat(data.path("items").get(0).path("original_amount_cent").asLong()).isEqualTo(15_000L);
        assertThat(data.path("items").get(0).path("retro_amount_cent").asLong()).isEqualTo(20_000L);
        assertThat(data.path("items").get(0).path("impact_cent").asLong()).isEqualTo(5_000L);
        assertThat(data.path("items").get(1).path("document_id").asText()).isEqualTo("cm_c395_b_" + s);
        assertThat(data.path("items").get(1).path("impact_cent").asLong()).isEqualTo(-2_500L);
        String id = data.path("id").asText();
        String review = data.path("review_id").asText();
        assertThat(jdbc.queryForObject("SELECT approval_level FROM supervisor_review_decisions WHERE review_id = ? AND object_id = ?",
                String.class, review, id)).isEqualTo("top_authority");
        assertThat(ledgerRows(id)).isEmpty();
        assertThat(jdbc.queryForObject("SELECT commission_rate_bp || '|' || commission_amount_cent FROM bar_commission_calculations WHERE id = ?",
                String.class, "cm_c395_a_" + s)).isEqualTo("1500|15000");

        JsonNode overview = read(mockMvc.perform(get(BASE + "/retro-applications").with(staff)).andExpect(status().isOk())).path("data");
        assertThat(overview.path("versions").findValuesAsText("config_id")).contains(version);
        assertThat(overview.path("applications").findValuesAsText("id")).contains(id);
    }

    /** 第 1106 条（BSM:1080「依据各付款客人各自所属的台位分别确定」）：合到别桌收款的，追溯范围按它自己那张原账单的营业日判。 */
    @Test
    void mergedBillIsPickedByTheBusinessDayOfItsOwnTable() throws Exception {
        jdbc.update("UPDATE bar_bills SET payment_status = 'merged', settlement_status = 'merged' WHERE id = ?", "bill_c395_b_" + s);
        // 收款的那桌在追溯范围以外。
        jdbc.update("UPDATE bar_commission_calculations SET bill_id = ? WHERE id = ?", "bill_c395_early_" + s, "cm_c395_b_" + s);
        JsonNode items = read(submit(staff, activeVersion(), from, "合单收款的提成一起追溯").andExpect(status().isOk())).path("data").path("items");
        assertThat(items.findValuesAsText("document_id")).containsExactly("cm_c395_a_" + s, "cm_c395_b_" + s);
    }

    /**
     * ② 起始日填到生效起始日期（缺省截止为前一日，截止早于起始）、指向草案版本、指向待生效版本都 400 VALIDATION_FAILED，不落申请，失败按 OpenAPI 声明留痕。
     */
    @Test
    void retroFromMustBeBeforeEffectiveDateAndVersionMustBeInEffect() throws Exception {
        String version = activeVersion();
        int failuresBefore = failures();
        submit(staff, version, barToday, "起始日不早于生效日")
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.detail_code").value("VALIDATION_FAILED"));
        String scheduled = scheduledVersion(barToday.plusDays(1));
        submit(staff, scheduled, from, "待生效版本的追溯范围还没过完")
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.detail_code").value("VALIDATION_FAILED"));
        String draft = draft(barToday.plusDays(2), 1800);
        submit(staff, draft, from, "草案不能追溯")
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.detail_code").value("VALIDATION_FAILED"));
        assertThat(jdbc.queryForObject("SELECT count(*) FROM settlement_config_retro_applications WHERE config_id IN (?, ?, ?)",
                Integer.class, version, scheduled, draft)).isZero();
        assertThat(failures() - failuresBefore).isEqualTo(3);
        JsonNode overview = read(mockMvc.perform(get(BASE + "/retro-applications").with(staff)).andExpect(status().isOk())).path("data");
        assertThat(overview.path("versions").findValuesAsText("config_id")).contains(version).doesNotContain(scheduled, draft);
    }

    /** ③ 最高权限批准即执行：逐笔差额记各自销售人员的提成台账（少补为正、多退为负），执行时明细记调整记录编号，原计提行不改。 */
    @Test
    void masterApprovalPostsSignedCommissionLedgerRows() throws Exception {
        String version = activeVersion();
        markRangeFinal(jdbc, "bar", bar, from, barToday.minusDays(1));
        String id = read(submit(staff, version, from, "支付合同续签晚于起始日").andExpect(status().isOk()))
                .path("data").path("id").asText();
        String review = jdbc.queryForObject("SELECT review_id FROM settlement_config_retro_applications WHERE id = ?", String.class, id);

        AmusementBusinessDayTestFixture.master();
        reviews.approve(review, decision("approved"));

        assertThat(jdbc.queryForObject("SELECT status FROM settlement_config_retro_applications WHERE id = ?", String.class, id))
                .isEqualTo("executed");
        assertThat(ledgerRows(id)).containsExactlyInAnyOrder(sellerA + "|5000", sellerB + "|-2500");
        assertThat(jdbc.queryForList("SELECT adjustment_ref FROM settlement_config_retro_items WHERE application_id = ? AND phase = 'executed'",
                String.class, id)).hasSize(2).allSatisfy(ref -> assertThat(ref).startsWith("scr_"));
        assertThat(jdbc.queryForObject("SELECT count(*) FROM staff_commission_ledger l JOIN settlement_config_retro_items i"
                + " ON i.adjustment_ref = l.id WHERE i.application_id = ?", Integer.class, id)).isEqualTo(2);
        assertThat(jdbc.queryForObject("SELECT commission_rate_bp || '|' || commission_amount_cent FROM bar_commission_calculations WHERE id = ?",
                String.class, "cm_c395_b_" + s)).isEqualTo("2500|12500");
        // 日结关联（E1-R12、追-27）：两笔的营业日各落一行，范围为该酒吧，补退分列。
        assertThat(jdbc.queryForList("SELECT scope_type || '|' || scope_id || '|' || business_date || '|' || doc_count || '|' || pay_cent"
                + " || '|' || collect_cent FROM settlement_config_retro_days WHERE application_id = ?", String.class, id))
                .containsExactlyInAnyOrder("bar|" + bar + "|" + barToday.minusDays(3) + "|1|5000|0",
                        "bar|" + bar + "|" + barToday.minusDays(2) + "|1|0|2500");
    }

    /**
     * ④ 两步（E1-R1 三 1、2；BSM:576）：最高权限本人提交不进审批、待其点执行；普通员工点执行 403 MASTER_AUTHORITY_REQUIRED；最高权限执行后入账。
     * 同一版本同一范围再提交一次，已补记的单据影响为 0（原金额含此前追溯调整），执行不再补记。
     */
    @Test
    void masterSelfSubmissionWaitsForExecuteAndNeverPostsTwice() throws Exception {
        String version = activeVersion();
        markRangeFinal(jdbc, "bar", bar, from, barToday.minusDays(1));
        JsonNode first = read(submit(master(), version, from, "最高权限本人按合同起始日追溯")
                .andExpect(status().isOk())).path("data");
        String id = first.path("id").asText();
        assertThat(first.path("status").asText()).isEqualTo("pending_execute");
        assertThat(first.path("items")).hasSize(2);
        assertThat(first.path("submitted_impact_cent").asLong()).isEqualTo(2500L);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM supervisor_review_decisions WHERE object_id = ?", Integer.class, id))
                .as("最高权限本人提交不进最高权限复核单").isZero();
        assertThat(ledgerRows(id)).isEmpty();
        isolated(() -> execute(staff, id)).andExpect(status().isForbidden())
                .andExpect(jsonPath("$.detail_code").value("MASTER_AUTHORITY_REQUIRED"));

        JsonNode executed = read(execute(master(), id).andExpect(status().isOk())).path("data");
        assertThat(executed.path("status").asText()).isEqualTo("executed");
        assertThat(ledgerRows(id)).containsExactlyInAnyOrder(sellerA + "|5000", sellerB + "|-2500");

        JsonNode second = read(submit(master(), version, from, "重复提交").andExpect(status().isOk())).path("data");
        assertThat(second.path("items")).isEmpty();
        assertThat(second.path("submitted_unaffected_count").asInt()).isEqualTo(2);
        assertThat(read(execute(master(), second.path("id").asText()).andExpect(status().isOk())).path("data").path("status").asText())
                .isEqualTo("executed");
        assertThat(ledgerRows(second.path("id").asText())).isEmpty();
    }

    /** ⑤ 最高权限驳回：退回申请人（returned），一笔不入账（追-7）。 */
    @Test
    void rejectedApplicationPostsNothing() throws Exception {
        String version = activeVersion();
        String id = read(submit(staff, version, from, "提供方补报价格").andExpect(status().isOk()))
                .path("data").path("id").asText();
        String review = jdbc.queryForObject("SELECT review_id FROM settlement_config_retro_applications WHERE id = ?", String.class, id);

        AmusementBusinessDayTestFixture.master();
        reviews.approve(review, decision("rejected"));

        assertThat(jdbc.queryForObject("SELECT status FROM settlement_config_retro_applications WHERE id = ?", String.class, id))
                .isEqualTo("returned");
        assertThat(ledgerRows(id)).isEmpty();
    }

    /** ⑥ 项目级版本追溯时，该酒吧自己有更具体的生效配置（商户特例）的单据仍按商户特例、不列入；同项目另一家没有特例的酒吧列入。 */
    @Test
    void moreSpecificMerchantConfigKeepsItsDocumentsOut() throws Exception {
        String projectLevel = projectVersion(2000);
        specialConfig("m", 1500, null, "active", null);
        locked("a", "m");
        locked("b", "m");

        JsonNode data = read(submit(staff, projectLevel, from, "项目通用费率自当月 1 日起执行")
                .andExpect(status().isOk())).path("data");
        assertThat(data.path("items").findValuesAsText("document_id")).containsExactly("cm_c395_other_" + s);
        assertThat(data.path("items").get(0).path("impact_cent").asLong()).isEqualTo(5_000L);
    }

    /** ⑥b 商户特例的生效起始日期落在追溯范围中间：特例生效之前的单据当时按项目费率，列入；生效当日及以后的仍按特例，不列入。 */
    @Test
    void specialEffectiveMidRangeSplitsDocuments() throws Exception {
        String projectLevel = projectVersion(2000);
        specialConfig("mid", 1500, barToday.minusDays(2), "active", null);
        locked("b", "mid");

        JsonNode data = read(submit(staff, projectLevel, from, "项目通用费率自当月 1 日起执行").andExpect(status().isOk())).path("data");
        assertThat(data.path("items").findValuesAsText("document_id"))
                .containsExactlyInAnyOrder("cm_c395_a_" + s, "cm_c395_other_" + s);
    }

    /** ⑥c 商户特例在追溯范围内生效、之后被同范围新版本替换：旧特例管的营业日当时仍按旧特例，不列入；新特例生效后的也不列入。 */
    @Test
    void replacedSpecialStillKeepsItsDaysOut() throws Exception {
        String projectLevel = projectVersion(2000);
        specialConfig("old", 1800, from.minusDays(30), "inactive", at(barToday.minusDays(2), 11));
        specialConfig("new", 1900, barToday.minusDays(2), "active", null);
        locked("a", "old");
        locked("b", "new");

        JsonNode data = read(submit(staff, projectLevel, from, "项目通用费率自当月 1 日起执行").andExpect(status().isOk())).path("data");
        assertThat(data.path("items").findValuesAsText("document_id")).containsExactly("cm_c395_other_" + s);
    }

    /** 第 821 条：酒吧专属费率还在通告期时下的单，锁的是项目通用费率，归项目那一版管，不看专属版本申请时填的日期。 */
    @Test
    void ordersPlacedDuringTheStoreNoticePeriodBelongToTheProjectRate() throws Exception {
        String projectLevel = projectVersion(2000);
        noticed("own", bar, 1800, barToday.minusDays(8), java.util.Map.of(bar, barToday.minusDays(1)));

        JsonNode data = read(submit(staff, projectLevel, from, "项目通用费率自当月 1 日起执行").andExpect(status().isOk())).path("data");
        assertThat(data.path("items").findValuesAsText("document_id"))
                .containsExactlyInAnyOrder("cm_c395_a_" + s, "cm_c395_b_" + s, "cm_c395_other_" + s);
    }

    /** 第 821 条：通告期里按旧费率下的单能追溯，截止日最晚到本店通告的实际生效日，不是申请时填的日期。 */
    @Test
    void retroRangeReachesTheDayTheNoticeActuallyEnded() throws Exception {
        LocalDate switched = barToday.minusDays(1);
        String version = noticed("late", bar, 2000, barToday.minusDays(8), java.util.Map.of(bar, switched));

        assertThat(submitBody(staff, body(version, from, switched.minusDays(1), "通告期内的单也按新费率")).andReturn().getResponse().getStatus())
                .isEqualTo(200);
        JsonNode data = read(submit(staff, version, from, "截止缺省").andExpect(status().isOk())).path("data");
        assertThat(data.path("retro_to").asText()).isEqualTo(switched.minusDays(1).toString());
        assertThat(data.path("items").findValuesAsText("document_id")).containsExactlyInAnyOrder("cm_c395_a_" + s, "cm_c395_b_" + s);
        submitBody(staff, body(version, from, switched.plusDays(1), "晚于实际生效日")).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.detail_code").value("VALIDATION_FAILED"));
    }

    /** 第 821 条：项目级版本各店先后换，截止日到最晚一家；先换的店换过之后的单已经是新费率，不再算进来。 */
    @Test
    void projectRetroStopsAtEachStoresOwnSwitch() throws Exception {
        String version = noticed("prj", null, 2000, barToday.minusDays(8),
                java.util.Map.of(bar, barToday.minusDays(5), bar2, barToday.minusDays(1)));
        jdbc.update("UPDATE bar_commission_calculations SET status = 'void' WHERE id IN (?, ?)", "cm_c395_a_" + s, "cm_c395_b_" + s);
        commission("after", bar, sellerA, "sales", at(barToday.minusDays(4), 14), barToday.minusDays(4), "settled", 100_000, 2000, "calculated");
        commission("before", bar, sellerA, "sales", at(barToday.minusDays(6), 14), barToday.minusDays(6), "settled", 100_000, 1500, "calculated");

        ResultActions result = submitBody(staff, body(version, from, barToday.minusDays(2), "两店都从当月 1 日起执行"));
        assertThat(result.andReturn().getResponse().getStatus()).isEqualTo(200);
        JsonNode data = read(result).path("data");
        assertThat(data.path("items").findValuesAsText("document_id")).containsExactlyInAnyOrder("cm_c395_before_" + s, "cm_c395_other_" + s);
        assertThat(data.path("submitted_unaffected_count").asInt()).isZero();
    }

    /** 第 818、821 条：通告期内就被后批准的版本取代、一天没执行过的版本，不在可追溯的版本里。 */
    @Test
    void versionReplacedBeforeItsNoticeEndedCannotBeAppliedRetroactively() throws Exception {
        String never = scheduledVersion(barToday);
        String next = draft(barToday, 1500);
        mockMvc.perform(post(BASE + "/commission_rate/" + next + "/activate").with(master())).andExpect(status().isOk());
        JsonNode overview = read(mockMvc.perform(get(BASE + "/retro-applications").with(staff)).andExpect(status().isOk())).path("data");
        assertThat(overview.path("versions").findValuesAsText("config_id")).contains(next).doesNotContain(never);
        submit(staff, never, from, "没执行过").andExpect(status().isBadRequest());
    }

    /**
     * ⑦（ENUM:187）追溯范围两端按酒吧营业日、开台营业日优先：起始日凌晨 02:00 下单（前一晚开台）、起始日 11:00 下单但前一晚开台、前一营业日 14:00 的
     * 都不列入；起始日 14:00 的列入；生效日当日 02:00 下单（属前一营业日，没有开台会话按下单时点）的列入；范围内还没结算的账单不列入。
     */
    @Test
    void boundaryDocumentsFollowBarBusinessDay() throws Exception {
        String version = activeVersion();
        commission("f02", bar, sellerA, "sales", at(from, 2), from.minusDays(1), "settled", 100_000, 1500, "calculated");
        commission("sess", bar, sellerA, "sales", at(from, 11), from.minusDays(1), "settled", 100_000, 1500, "calculated");
        commission("prev14", bar, sellerA, "sales", at(from.minusDays(1), 14), from.minusDays(1), "settled", 100_000, 1500, "calculated");
        commission("f14", bar, sellerA, "sales", at(from, 14), from, "settled", 100_000, 1500, "calculated");
        commission("e02", bar, sellerA, "sales", at(barToday, 2), null, "settled", 100_000, 1500, "calculated");
        commission("unsettled", bar, sellerA, "sales", at(from.plusDays(1), 14), from.plusDays(1), "unsettled", 100_000, 1500, "calculated");

        JsonNode data = read(submit(staff, version, from, "提成比例自当月 1 日起执行").andExpect(status().isOk())).path("data");
        assertThat(data.path("items").findValuesAsText("document_id")).containsExactlyInAnyOrder(
                "cm_c395_a_" + s, "cm_c395_b_" + s, "cm_c395_f14_" + s, "cm_c395_e02_" + s);
        assertThat(data.path("items").findValuesAsText("business_date")).contains(barToday.minusDays(1).toString(), from.toString());
    }

    /**
     * ⑧（ENUM:190；E1-R4 ①、已-2、追-19）范围内有营业日未标最终：提交照收、提示里写明哪天哪家（全中文日期）；最高权限本人点执行与最高权限批准都
     * 409 SETTLEMENT_DATA_NOT_FINAL、不入账，申请仍待审；标上后再批准即执行。
     */
    @Test
    void notFinalDaysBlockExecutionButOnlyHintOnSubmit() throws Exception {
        String version = activeVersion();
        LocalDate missing = barToday.minusDays(3);
        markRangeFinal(jdbc, "bar", bar, from, missing.minusDays(1));
        markRangeFinal(jdbc, "bar", bar, missing.plusDays(1), barToday.minusDays(1));
        String chineseDay = missing.getYear() + " 年 " + missing.getMonthValue() + " 月 " + missing.getDayOfMonth() + " 日";

        JsonNode own = read(submit(master(), version, from, "最高权限本人按合同起始日追溯").andExpect(status().isOk())).path("data");
        assertThat(own.path("status").asText()).isEqualTo("pending_execute");
        assertThat(own.path("hints").toString()).contains(chineseDay).contains("追溯适用酒吧甲");
        isolated(() -> execute(master(), own.path("id").asText()))
                .andExpect(status().isConflict()).andExpect(jsonPath("$.detail_code").value("SETTLEMENT_DATA_NOT_FINAL"))
                .andExpect(jsonPath("$.message").value(org.hamcrest.Matchers.containsString(chineseDay)));
        assertThat(jdbc.queryForObject("SELECT count(*) FROM staff_commission_ledger WHERE source_type = 'settlement_retro' AND user_id IN (?, ?)",
                Integer.class, sellerA, sellerB)).isZero();

        String id = read(submit(staff, version, from, "提成比例自当月 1 日起执行").andExpect(status().isOk())).path("data").path("id").asText();
        String review = jdbc.queryForObject("SELECT review_id FROM settlement_config_retro_applications WHERE id = ?", String.class, id);
        AmusementBusinessDayTestFixture.master();
        assertThatThrownBy(() -> approveInSavepoint(review))
                .isInstanceOfSatisfying(ApiException.class, error -> assertThat(error.code()).isEqualTo("SETTLEMENT_DATA_NOT_FINAL"));
        assertThat(jdbc.queryForObject("SELECT status FROM settlement_config_retro_applications WHERE id = ?", String.class, id))
                .isEqualTo("pending_review");
        assertThat(ledgerRows(id)).isEmpty();

        markRangeFinal(jdbc, "bar", bar, missing, missing);
        reviews.approve(review, decision("approved"));
        assertThat(ledgerRows(id)).containsExactlyInAnyOrder(sellerA + "|5000", sellerB + "|-2500");
    }

    /**
     * ⑨（BSM:1142、BSM:1143；E1-R12、EC-R4 6、已-10）派驻人员的追溯差额：员工照记提成台账，酒吧与所属主体之间按差额另挂内部应收应付——少补记酒吧应付、
     * 多退记应收，款项中文名「派驻、营销人员提成（卡座提成费率追溯补付／追收）」，到期为下一个付账日，不走付账日规则（不写固化付款时点），登记进追溯台账。
     * 派驻在期按计提营业日判（第十八批裁决 46）。
     */
    @Test
    void dispatchedStaffRetroDifferenceGoesThroughInternalReceivablePayable() throws Exception {
        String version = activeVersion();
        dispatch(sellerA);
        dispatch(sellerB);
        LocalDate day = barToday.minusDays(5);
        String ended = "usr_c395_c_" + s, later = "usr_c395_d_" + s;
        for (String id : List.of(ended, later)) {
            jdbc.update("INSERT INTO access_users (id, username, account_type, organization_id, merchant_id, status, created_at)"
                    + " VALUES (?, ?, 'staff', ?, NULL, 'active', now())", id, id, project);
        }
        dispatch(ended, from.minusDays(30), day);
        dispatch(later, day.plusDays(1), null);
        commission("c02", bar, ended, "sales", at(day.plusDays(1), 2), day, "settled", 100_000, 1500, "calculated");
        commission("c14", bar, ended, "sales", at(day.plusDays(1), 14), day.plusDays(1), "settled", 100_000, 1500, "calculated");
        commission("d14", bar, later, "sales", at(day, 14), day, "settled", 100_000, 1500, "calculated");
        markRangeFinal(jdbc, "bar", bar, from, barToday.minusDays(1));

        String id = masterRun(version, from, "最高权限本人按合同起始日追溯");

        assertThat(transfers(id)).containsExactlyInAnyOrder(
                sellerA + "|payable|" + company + "|5000|pending_payment|" + bar,
                sellerB + "|receivable|" + company + "|2500|pending_collection|" + bar,
                ended + "|payable|" + company + "|5000|pending_payment|" + bar);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM ar_ap_item_sources WHERE source_type = 'settlement_config_retro_application'"
                + " AND source_id = ?", Integer.class, id)).isEqualTo(3);
        LocalDate due = StaffService.nextInternalPayDayAfter(staffRepository.internalSettlementPayDays(), barToday);
        assertThat(jdbc.queryForList("SELECT i.display_label || '|' || i.due_date || '|' || l.entry || '|' || l.money_kind FROM ar_ap_items i"
                + " JOIN settlement_config_retro_ledger l ON l.ar_ap_item_id = i.id WHERE l.application_id = ?", String.class, id))
                .containsExactlyInAnyOrder("派驻、营销人员提成（卡座提成费率追溯补付）|" + due + "|adjust|dispatch",
                        "派驻、营销人员提成（卡座提成费率追溯追收）|" + due + "|adjust|dispatch",
                        "派驻、营销人员提成（卡座提成费率追溯补付）|" + due + "|adjust|dispatch");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM internal_payable_schedules s JOIN settlement_config_retro_ledger l"
                + " ON l.ar_ap_item_id = s.ar_ap_item_id WHERE l.application_id = ?", Integer.class, id)).isZero();
        // 各家汇总（E1-R12）：酒吧出、所属主体收，一进一出。
        assertThat(jdbc.queryForList("SELECT party_type || '|' || party_id || '|' || money_kind || '|' || pay_cent || '|' || collect_cent"
                + " FROM settlement_config_retro_parties WHERE application_id = ? AND phase = 'executed' AND money_kind = 'dispatch'",
                String.class, id)).containsExactlyInAnyOrder("merchant|" + bar + "|dispatch|2500|10000", "entity|" + company + "|dispatch|10000|2500");
    }

    /** 第 1194 条（BSM:1144「平台内部各主体之间」）：所属公司就是这家酒吧自己结算公司的，员工的追溯差额照记，酒吧与公司之间不挂往来，各家汇总也没有这两行。 */
    @Test
    void sameCompanyDispatchRetroBooksNoTransfer() throws Exception {
        String version = activeVersion();
        dispatch(sellerA);
        jdbc.update("INSERT INTO business_entities (id, entity_name, entity_role, status, created_at, updated_at)"
                + " VALUES (?, '追溯适用同公司', 'management_company', 'active', now(), now())", company);
        jdbc.update("UPDATE merchants SET settlement_entity_id = ? WHERE id = ?", company, bar);
        markRangeFinal(jdbc, "bar", bar, from, barToday.minusDays(1));

        String id = masterRun(version, from, "最高权限本人按合同起始日追溯");

        assertThat(ledgerRows(id)).containsExactlyInAnyOrder(sellerA + "|5000", sellerB + "|-2500");
        assertThat(transfers(id)).isEmpty();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM settlement_config_retro_parties WHERE application_id = ? AND money_kind = 'dispatch'",
                Integer.class, id)).isZero();
    }

    /**
     * ⑩（第十七批操作员裁决补充第 1 条「作废时……冲回已发积分、成长值和提成」；E1-R8、EC-R4）追溯执行后账单作废并冲正：该单已执行的追溯调整一并冲回——提成台账
     * 补记反向行（note 不露编号），派驻期内挂的拨付经追溯台账同步追加反向内部应收应付；再冲一次不增行；申请详情该笔标已冲回、净额跟着变。
     */
    @Test
    void voidedBillReversesExecutedRetroAdjustment() throws Exception {
        String version = activeVersion();
        dispatch(sellerA);
        markRangeFinal(jdbc, "bar", bar, from, barToday.minusDays(1));
        String id = masterRun(version, from, "最高权限本人按合同起始日追溯");

        String bill = "/api/v1/bar/bills/bill_c395_a_" + s;
        mockMvc.perform(post(bill + "/anomaly").with(staffFixture().staff("usr_c395_cash_" + s, "merchant_staff", project, bar, "bar.bill.adjust"))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"reason\":\"客人称整单不是本桌消费\",\"idempotency_key\":\"c395-ra-" + s + "\"}"))
                .andExpect(status().isOk());
        mockMvc.perform(post(bill + "/anomaly/resolve")
                        .with(staffFixture().staff("usr_c395_sup_" + s, "merchant_staff", project, bar, "bar.bill.anomaly.resolve"))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"resolution\":\"voided_reversed\",\"reason\":\"核实整单记错\",\"idempotency_key\":\"c395-rv-" + s + "\"}"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.payment_status").value("void"));

        assertThat(ledgerRows(id)).containsExactlyInAnyOrder(sellerA + "|5000", sellerA + "|-5000", sellerB + "|-2500");
        assertThat(jdbc.queryForObject("SELECT note FROM staff_commission_ledger WHERE source_id = ? AND amount_cent = -5000", String.class, id))
                .startsWith("卡座提成追溯冲回（账单 bill_c395_a_").doesNotContain("cm_", "scr", "scra_");
        assertThat(transfers(id)).containsExactlyInAnyOrder(
                sellerA + "|payable|" + company + "|5000|pending_payment|" + bar,
                sellerA + "|receivable|" + company + "|5000|pending_collection|" + bar);
        assertThat(jdbc.queryForList("SELECT entry || '|' || base_side || '|' || (reverses_item_id IS NOT NULL) FROM settlement_config_retro_ledger"
                + " WHERE application_id = ?", String.class, id)).containsExactlyInAnyOrder("adjust|pay|false", "reversal|pay|true");
        assertThat(jdbc.queryForObject("SELECT display_label FROM ar_ap_items i JOIN settlement_config_retro_ledger l ON l.ar_ap_item_id = i.id"
                + " WHERE l.application_id = ? AND l.entry = 'reversal'", String.class, id)).isEqualTo("派驻、营销人员提成（卡座提成费率追溯冲回）");
        // 第十八批 DH 段第 395 条 EC-R5 第 2 步：反向拨付的来源与该明细的冲回行编号都是 scrv_ 那行；再调一次不变。
        String back = reversalOf("a");
        assertThat(jdbc.queryForObject("SELECT i.source_id FROM ar_ap_items i JOIN settlement_config_retro_ledger l ON l.ar_ap_item_id = i.id"
                + " WHERE l.application_id = ? AND l.entry = 'reversal'", String.class, id)).isEqualTo(back);
        assertThat(reversalRef("a")).isEqualTo(back);

        commissionRecalculator.reverseVoided("bill_c395_a_" + s);
        assertThat(ledgerRows(id)).hasSize(3);
        assertThat(transfers(id)).hasSize(2);
        assertThat(reversalRef("a")).isEqualTo(back);

        JsonNode detail = detail(staff, id);
        JsonNode a = item(detail, "cm_c395_a_" + s);
        assertThat(a.path("reversed_cent").asLong()).isEqualTo(5000L);
        assertThat(a.path("reversed_note").asText()).contains("已冲回 50.00 元");
        assertThat(detail.path("executed_impact_cent").asLong()).isEqualTo(2500L);
        assertThat(detail.path("net_impact_cent").asLong()).isEqualTo(-2500L);
    }

    /**
     * 第十八批 DH 段第 395 条 EC-R4 第 7 点、EC-R2 三（已-7「已结算完的记成应收，财务去追」）：sellerB 已离职并办完离职单，再加一笔 −10.00 的单；执行后 sellerB
     * 一条离职员工提成追收应收 35.00（两条来源 25.00、10.00，执行时已结算完、编号前缀都是 arap_src_rx_），在职的 sellerA 没有应收；提成台账三行照记。
     * 旧码执行后不挂应收，红。
     */
    @Test
    void settledLeaverGetsReceivable() throws Exception {
        String version = activeVersion();
        commission("c", bar, sellerB, "sales", at(barToday.minusDays(4), 14), barToday.minusDays(4), "settled", 20_000, 2500, "calculated");
        settledLeaver(sellerB);
        markRangeFinal(jdbc, "bar", bar, from, barToday.minusDays(1));
        String id = masterRun(version, from, "离职已结算");
        assertThat(ledgerRows(id)).containsExactlyInAnyOrder(sellerA + "|5000", sellerB + "|-2500", sellerB + "|-1000");
        assertThat(receivables(sellerA)).isEmpty();
        assertThat(receivables(sellerB)).containsExactly("3500|3500|pending_collection");
        assertThat(jdbc.queryForList("SELECT left(x.id, 12) || '|' || x.amount_cent FROM ar_ap_item_sources x JOIN ar_ap_items i ON i.id = x.ar_ap_item_id"
                + " WHERE i.source_type = 'staff_retro_recovery' AND i.counterparty_id = ? AND x.source_type = 'staff_commission_ledger'", String.class, sellerB))
                .containsExactlyInAnyOrder("arap_src_rx_|2500", "arap_src_rx_|1000");
        // E1-R15：发薪主体没有财务负责人，记应收后只在申请详情与审计里写「没找到财务负责人」，不另找人
        assertThat(detail(master(), id).path("events").findValuesAsText("event_label")).containsOnlyOnce("没找到财务负责人");
        assertThat(jdbc.queryForList("SELECT metadata->>'finance_lead_missing' FROM audit_events WHERE event_name = ? AND business_id = ?",
                String.class, "settlement.config.retro_application.finance_lead_missing", id))
                .singleElement(org.assertj.core.api.InstanceOfAssertFactories.STRING).endsWith("：没找到财务负责人");
    }

    /**
     * EC-R2 三（应收不挂商户）：离职员工应收不算到酒吧头上——逾期欠款榜按员工账号单列一户（35.00），酒吧那一户没有它。旧码没有应收，红。
     */
    @Test
    void leaverReceivableNotChargedToBar() throws Exception {
        String root = leaverReceivable();
        LocalDate due = jdbc.queryForObject("SELECT due_date FROM ar_ap_items WHERE id = ?", LocalDate.class, root);
        List<AnalyticsRecords.ArDebtorRow> rows = analytics.listOverdueDebtors(due.plusDays(1), null, 200, 0, List.of(project));
        assertThat(rows).filteredOn(r -> sellerB.equals(r.merchantId())).singleElement()
                .satisfies(r -> assertThat(r.outstandingCent()).isEqualByComparingTo("3500"));
        assertThat(rows).noneMatch(r -> bar.equals(r.merchantId()));
    }

    /** EC-R4 第 7 点（afterApply 只在执行时记）：最高权限提交（待执行）只预览，不留应收、不记审计；点执行后各一条。旧码执行后也没有，红。 */
    @Test
    void previewBooksNothing() throws Exception {
        String version = activeVersion();
        settledLeaver(sellerB);
        markRangeFinal(jdbc, "bar", bar, from, barToday.minusDays(1));
        String id = read(submit(master(), version, from, "预览不记应收").andExpect(status().isOk())).path("data").path("id").asText();
        assertThat(jdbc.queryForObject("SELECT status FROM settlement_config_retro_applications WHERE id = ?", String.class, id))
                .isEqualTo("pending_execute");
        assertThat(receivables(sellerB)).isEmpty();
        assertThat(booked(sellerB)).isZero();
        execute(master(), id).andExpect(status().isOk());
        assertThat(receivables(sellerB)).hasSize(1);
        assertThat(booked(sellerB)).isEqualTo(1);
    }

    /**
     * EC-R2 五、EC-R5 第 4 步（2026-10-19 第 5 条「只取消未付部分」）：离职员工应收 35.00（两单 25.00、10.00）未收时作废 25.00 那单 → 冲正行 −35.00、重述行
     * 10.00 未收 10.00；冲回的 +25.00 那行已全数从应收取消，补发单不再发。旧码作废不动应收，红。
     */
    @Test
    void voidAfterReceivableCancelsUnpaidPartOnly() throws Exception {
        String root = leaverReceivable();
        voidBill("b");
        String back = reversalOf("b");
        assertThat(chain(root)).containsExactlyInAnyOrder("arap_rtx_|-3500|0|-3500", "arap_rts_|1000|0|1000");
        assertThat(cancelled(back)).isEqualTo(2500L);
    }

    /**
     * EC-R2 五（同上，已收一部分）：先登记收款 30.00 再作废 25.00 那单 → 只取消未收的 5.00：重述行 30.00 已收 30.00 已结清，冲回的 +25.00 那行剩 20.00
     * 由补发单发回；重放作废不再动。旧码作废不动应收，红。
     */
    @Test
    void voidOfCollectedReceivable() throws Exception {
        String root = leaverReceivable();
        collect(root, 3000).andExpect(status().isOk());
        voidBill("b");
        String back = reversalOf("b");
        assertThat(chain(root)).containsExactlyInAnyOrder("arap_rtx_|-3500|-3000|-500", "arap_rts_|3000|3000|0");
        assertThat(jdbc.queryForObject("SELECT status FROM ar_ap_items WHERE origin_item_id = ? AND id LIKE 'arap\\_rts\\_%'", String.class, root))
                .isEqualTo("settled");
        assertThat(cancelled(back)).isEqualTo(500L);
        commissionRecalculator.reverseVoided("bill_c395_b_" + s);
        assertThat(chain(root)).hasSize(2);
        assertThat(reversalRef("b")).isEqualTo(back);
    }

    /** EC-R5（追-2「追溯过再追溯」后作废）：同一笔两份申请各 +50.00、−10.00，作废 → 两行冲回（−50.00、+10.00），净额 −40.00。 */
    @Test
    void twoRetrosThenVoid() throws Exception {
        String first = activeVersion();
        String second = "bcrc_c395_t_" + s;
        jdbc.update("INSERT INTO bar_commission_rate_configs (id, project_id, merchant_id, role_type, rate_bp, effective_from, status, is_draft)"
                + " VALUES (?, ?, ?, 'sales', 1900, ?, 'inactive', FALSE)", second, project, bar, barToday);
        markRangeFinal(jdbc, "bar", bar, from, barToday.minusDays(1));
        masterRun(first, from, "第一份");
        masterRun(second, from, "第二份");
        voidBill("a");
        assertThat(jdbc.queryForList("SELECT amount_cent FROM staff_commission_ledger WHERE user_id = ? AND source_type = 'settlement_retro'"
                + " AND id LIKE 'scrv\\_%'", Long.class, sellerA)).containsExactlyInAnyOrder(-5000L, 1000L);
        assertThat(jdbc.queryForObject("SELECT sum(amount_cent) FROM staff_commission_ledger WHERE user_id = ? AND source_type = 'settlement_retro'"
                + " AND id LIKE 'scrv\\_%'", Long.class, sellerA)).isEqualTo(-4000L);
    }

    /** EC-R5（已-10）：按原来挂没挂过拨付判，不按今天重判——原来挂过、作废时派驻已结束的照冲；原来没挂过、现在在派驻的不挂。 */
    @Test
    void dispatchEndedSince() throws Exception {
        String version = activeVersion();
        dispatch(sellerA);
        markRangeFinal(jdbc, "bar", bar, from, barToday.minusDays(1));
        String id = masterRun(version, from, "派驻后来结束");
        jdbc.update("UPDATE staff_dispatch_records SET end_date = ? WHERE user_id = ?", from.minusDays(1), sellerA);
        dispatch(sellerB);
        voidBill("a");
        voidBill("b");
        assertThat(transfers(id)).containsExactlyInAnyOrder(
                sellerA + "|payable|" + company + "|5000|pending_payment|" + bar,
                sellerA + "|receivable|" + company + "|5000|pending_collection|" + bar);
    }

    /**
     * EC-R4 第 9 点（追-65、已-5）：已执行后那句去向现算——在职两人「（已多退少补，计入 …工资）」；sellerB 当月不够扣 → 「；还有 1 人 25.00 元等以后工资接着扣」；
     * sellerB 离职生效（离职那个月的月薪单已定格）挂了应收 → 「；1 人已离职结算、25.00 元记成应收由财务追」。旧码只有第一句，红。
     */
    @Test
    void settledNoteSaysWhereTheMoneyGoes() throws Exception {
        String version = activeVersion();
        markRangeFinal(jdbc, "bar", bar, from, barToday.minusDays(1));
        String id = masterRun(version, from, "状态文字");
        String month = jdbc.queryForObject("SELECT DISTINCT month FROM staff_commission_ledger WHERE source_id = ?", String.class, id);
        String salary = "已执行（已多退少补，计入 " + RetroText.month(YearMonth.parse(month)) + "工资";
        assertThat(detail(staff, id).path("status_label").asText()).isEqualTo(salary + "）");

        String ledgerB = jdbc.queryForObject("SELECT id FROM staff_commission_ledger WHERE source_id = ? AND user_id = ?", String.class, id, sellerB);
        String statement = "sps_c395_m_" + s;
        jdbc.update("INSERT INTO staff_payroll_statements (id, user_id, month, total_cent, payer_company_id, project_id, statement_kind, closed_at)"
                + " VALUES (?, ?, ?, 0, ?, ?, 'monthly', now() - interval '1 hour')", statement, sellerB, month, company, project);
        jdbc.update("INSERT INTO staff_payroll_pending_sources (id, user_id, project_id, original_statement_id, source_type, source_id, message)"
                + " VALUES (?, ?, ?, ?, 'RETRO_RECOVERY_PENDING', ?, '卡座提成追溯扣回还剩 25.00 元，下个月工资接着扣')", "spps_c395_" + s, sellerB, project,
                statement, ledgerB);
        assertThat(detail(staff, id).path("status_label").asText()).isEqualTo(salary + "；还有 1 人 25.00 元等以后工资接着扣）");

        jdbc.update("UPDATE staff_payroll_pending_sources SET status = 'resolved' WHERE id = ?", "spps_c395_" + s);
        approvals.applyEmploymentStatus(departure(sellerB, false), Instant.now());
        assertThat(detail(staff, id).path("status_label").asText()).isEqualTo(salary + "；1 人已离职结算、25.00 元记成应收由财务追）");
    }

    /**
     * EC-R4 第 10 点（已-14④、已-6、已-7）：通知按钱的去向写——sellerA 补「计入 …工资」、sellerB 在职退「从 …工资里扣，当月不够的下个月接着扣」、sellerC 离职已
     * 结算退「应退 10.00 元，已记成应收，由财务联系您」，逐字比对；重放执行不重发。旧码退的写「计入」，红。
     */
    @Test
    void retroNoticesSayWhereTheMoneyGoes() throws Exception {
        String version = activeVersion();
        String sellerC = "usr_c395_c_" + s;
        jdbc.update("INSERT INTO access_users (id, username, account_type, organization_id, merchant_id, status, created_at)"
                + " VALUES (?, ?, 'staff', ?, NULL, 'active', now())", sellerC, sellerC, project);
        profile(sellerC, "销售丙");
        commission("c", bar, sellerC, "sales", at(barToday.minusDays(4), 14), barToday.minusDays(4), "settled", 20_000, 2500, "calculated");
        settledLeaver(sellerC);
        markRangeFinal(jdbc, "bar", bar, from, barToday.minusDays(1));
        String id = read(submit(master(), version, from, "通知文字").andExpect(status().isOk())).path("data").path("id").asText();
        String executeKey = key();
        executeWith(master(), id, executeKey).andExpect(status().isOk());
        String month = jdbc.queryForObject("SELECT DISTINCT month FROM staff_commission_ledger WHERE source_id = ?", String.class, id);
        String salary = RetroText.month(YearMonth.parse(month)) + "工资";
        assertThat(notices(sellerA)).containsExactly("卡座提成追溯：" + RetroText.month(YearMonth.from(barToday.minusDays(3))) + "提成补 50.00 元，计入 " + salary);
        assertThat(notices(sellerB)).containsExactly("卡座提成追溯：" + RetroText.month(YearMonth.from(barToday.minusDays(2))) + "提成扣回 25.00 元，从 " + salary
                + "里扣，当月不够的下个月接着扣");
        assertThat(notices(sellerC)).containsExactly("卡座提成追溯：" + RetroText.month(YearMonth.from(barToday.minusDays(4)))
                + "提成应退 10.00 元，已记成应收，由财务联系您");
        executeWith(master(), id, executeKey).andExpect(status().isOk());
        assertThat(notices(sellerA)).hasSize(1);
        assertThat(notices(sellerB)).hasSize(1);
        assertThat(notices(sellerC)).hasSize(1);
    }

    /**
     * EC-R10 七（2026-12-03 EC-Q5a-10）：sellerB 离职已结算应收 25.00；转坏账 10.00 → 状态句尾「；1 人已离职结算、15.00 元记成应收由财务追；1 人已离职、10.00 元
     * 已转坏账」，该笔去向「离职员工应收 追溯调整-…（已转坏账）」；再转 15.00 → 只剩「；1 人已离职、25.00 元已转坏账」；两条都撤销 → 回到「；1 人已离职结算、
     * 25.00 元记成应收由财务追」、去向不带后缀。旧码没有转坏账接口，红。
     */
    @Test
    void writeOffShownInSettledNote() throws Exception {
        String version = activeVersion();
        settledLeaver(sellerB);
        markRangeFinal(jdbc, "bar", bar, from, barToday.minusDays(1));
        String id = masterRun(version, from, "转坏账文字");
        List<String> roots = jdbc.queryForList("SELECT id FROM ar_ap_items WHERE source_type = 'staff_retro_recovery' AND counterparty_id = ?"
                + " AND origin_item_id IS NULL", String.class, sellerB);
        assertThat(roots).hasSize(1);
        String root = roots.getFirst();
        String no = jdbc.queryForObject("SELECT item_no FROM ar_ap_items WHERE id = ?", String.class, root);
        String month = jdbc.queryForObject("SELECT DISTINCT month FROM staff_commission_ledger WHERE source_id = ?", String.class, id);
        String salary = "已执行（已多退少补，计入 " + RetroText.month(YearMonth.parse(month)) + "工资";

        badDebt(root, 1000).andExpect(status().isOk());
        JsonNode detail = detail(staff, id);
        assertThat(detail.path("status_label").asText()).isEqualTo(salary + "；1 人已离职结算、15.00 元记成应收由财务追；1 人已离职、10.00 元已转坏账）");
        assertThat(item(detail, "cm_c395_b_" + s).path("destination").asText()).isEqualTo("离职员工应收 " + no + "（已转坏账）");
        badDebt(root, 1500).andExpect(status().isOk());
        assertThat(detail(staff, id).path("status_label").asText()).isEqualTo(salary + "；1 人已离职、25.00 元已转坏账）");
        for (String record : jdbc.queryForList("SELECT id FROM staff_retro_bad_debts WHERE receivable_item_id = ? ORDER BY confirmed_at, id", String.class, root)) {
            revoke(root, record).andExpect(status().isOk());
        }
        detail = detail(staff, id);
        assertThat(detail.path("status_label").asText()).isEqualTo(salary + "；1 人已离职结算、25.00 元记成应收由财务追）");
        assertThat(item(detail, "cm_c395_b_" + s).path("destination").asText()).isEqualTo("离职员工应收 " + no);
    }

    /**
     * ⑪（第十八批裁决 82；追-1、已-3）待审期间所申请的版本被同范围新版本替换：批准后仍按申请的那个版本逐笔重算入账、提交时与执行时两份明细都留；
     * 已被替换的版本照样能再申请（已-1、追-32）。
     */
    @Test
    void approvalStillAppliesVersionReplacedWhilePending() throws Exception {
        String version = activeVersion();
        markRangeFinal(jdbc, "bar", bar, from, barToday.minusDays(1));
        String id = read(submit(staff, version, from, "提成比例自当月 1 日起执行").andExpect(status().isOk())).path("data").path("id").asText();
        String review = jdbc.queryForObject("SELECT review_id FROM settlement_config_retro_applications WHERE id = ?", String.class, id);

        String next = draft(barToday.plusDays(1), 1800);
        mockMvc.perform(post(BASE + "/commission_rate/" + next + "/activate").with(master())).andExpect(status().isOk());
        activation.activateDue(Instant.now().plus(2, ChronoUnit.DAYS));
        assertThat(jdbc.queryForList("SELECT id || '|' || status FROM bar_commission_rate_configs WHERE id IN (?, ?)", String.class, version, next))
                .containsExactlyInAnyOrder(version + "|inactive", next + "|active");

        AmusementBusinessDayTestFixture.master();
        reviews.approve(review, decision("approved"));

        assertThat(jdbc.queryForObject("SELECT status || '|' || submitted_impact_cent || '|' || executed_impact_cent"
                + " FROM settlement_config_retro_applications WHERE id = ?", String.class, id)).isEqualTo("executed|2500|2500");
        assertThat(ledgerRows(id)).containsExactlyInAnyOrder(sellerA + "|5000", sellerB + "|-2500");
        assertThat(jdbc.queryForList("SELECT adjustment_ref FROM settlement_config_retro_items WHERE application_id = ? AND phase = 'executed'",
                String.class, id)).hasSize(2).allSatisfy(ref -> assertThat(ref).startsWith("scr_"));
        assertThat(jdbc.queryForObject("SELECT count(*) FROM settlement_config_retro_items WHERE application_id = ? AND phase = 'submitted'",
                Integer.class, id)).isEqualTo(2);
        JsonNode again = read(submit(staff, version, from, "已被替换的版本仍可再申请").andExpect(status().isOk())).path("data");
        assertThat(again.path("version_replaced").asBoolean()).isTrue();
        assertThat(again.path("items")).isEmpty();
    }

    /**
     * ⑫ 两个接口都核权限码与平台域：挂商户的账号两码都有也 403 PLATFORM_SCOPE_REQUIRED；平台侧只有查看码的不能提交、只有管理码的不能查看，都 403
     * PERMISSION_DENIED；登记对方结清要 finance.ar_ap.manage（E1-R4），只有结算配置管理码的 403。不落申请。
     */
    @Test
    void retroApplicationsRequirePermissionAndPlatformScope() throws Exception {
        String version = activeVersion();
        RequestPostProcessor merchant = staffFixture().staff("usr_c395_mer_" + s, "merchant_staff", project, bar,
                "settlement.config.manage", "settlement.config.view");
        RequestPostProcessor viewOnly = staffFixture().staff("usr_c395_view_" + s, "staff", project, null, "settlement.config.view");
        RequestPostProcessor manageOnly = staffFixture().staff("usr_c395_mng_" + s, "staff", project, null, "settlement.config.manage");
        String id = read(submit(staff, version, from, "登记权限").andExpect(status().isOk())).path("data").path("id").asText();

        submit(merchant, version, from, "商户账号不能申请")
                .andExpect(status().isForbidden()).andExpect(jsonPath("$.detail_code").value("PLATFORM_SCOPE_REQUIRED"));
        mockMvc.perform(get(BASE + "/retro-applications").with(merchant))
                .andExpect(status().isForbidden()).andExpect(jsonPath("$.detail_code").value("PLATFORM_SCOPE_REQUIRED"));
        submit(viewOnly, version, from, "只有查看权限不能申请")
                .andExpect(status().isForbidden()).andExpect(jsonPath("$.detail_code").value("PERMISSION_DENIED"));
        mockMvc.perform(get(BASE + "/retro-applications").with(manageOnly))
                .andExpect(status().isForbidden()).andExpect(jsonPath("$.detail_code").value("PERMISSION_DENIED"));
        assertThat(jdbc.queryForObject("SELECT count(*) FROM settlement_config_retro_applications WHERE config_id = ?", Integer.class, version))
                .as("被拒的都不落申请，只有先交的那一份").isEqualTo(1);
        mockMvc.perform(post(BASE + "/retro-applications/" + id + "/counterparty-settlements").with(manageOnly)
                        .contentType(MediaType.APPLICATION_JSON).content("""
                                {"idempotency_key": "%s", "already_at_rate": true, "refunded_cent": 0, "paid_cent": 0, "settled_on": "%s",
                                 "evidence_attachment_ids": ["%s"]}""".formatted(key(), barToday.minusDays(1), evidence)))
                .andExpect(status().isForbidden()).andExpect(jsonPath("$.detail_code").value("PERMISSION_DENIED"));
    }

    // ================= DH 段共用框架 =================

    /** E1-R2 三（已-12、已-13）：提交只在保存点里预览，取到结果即回滚——不留提成台账、应收应付、追溯台账与日结关联。 */
    @Test
    void previewLeavesNothingBehind() throws Exception {
        String version = activeVersion();
        JsonNode data = read(submit(master(), version, from, "只预览").andExpect(status().isOk())).path("data");
        String id = data.path("id").asText();
        assertThat(data.path("status").asText()).isEqualTo("pending_execute");
        assertThat(data.path("submitted_impact_cent").asLong()).isEqualTo(2500L);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM settlement_config_retro_items WHERE application_id = ? AND phase = 'submitted'",
                Integer.class, id)).isEqualTo(2);
        assertThat(ledgerRows(id)).isEmpty();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM ar_ap_item_sources WHERE source_type = 'settlement_config_retro_application'"
                + " AND source_id = ?", Integer.class, id)).isZero();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM settlement_config_retro_ledger WHERE application_id = ?", Integer.class, id)).isZero();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM settlement_config_retro_days WHERE application_id = ?", Integer.class, id)).isZero();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM settlement_config_retro_parties WHERE application_id = ? AND phase = 'executed'",
                Integer.class, id)).isZero();
    }

    /** E1-R2 三（已-12）：两份申请先后执行同一批单，第二份锁后重取看到第一份的结果——影响 0、执行时明细仍落 0 行、不再记台账。 */
    @Test
    void secondRunSeesFirst() throws Exception {
        String version = activeVersion();
        markRangeFinal(jdbc, "bar", bar, from, barToday.minusDays(1));
        String first = read(submit(master(), version, from, "第一份").andExpect(status().isOk())).path("data").path("id").asText();
        String second = read(submit(master(), version, barToday.minusDays(5), "第二份").andExpect(status().isOk())).path("data").path("id").asText();
        execute(master(), first).andExpect(status().isOk());
        JsonNode done = read(execute(master(), second).andExpect(status().isOk())).path("data");

        assertThat(ledgerRows(first)).containsExactlyInAnyOrder(sellerA + "|5000", sellerB + "|-2500");
        assertThat(ledgerRows(second)).isEmpty();
        assertThat(done.path("executed_impact_cent").asLong()).isZero();
        assertThat(done.path("executed_unaffected_count").asInt()).isEqualTo(2);
        assertThat(jdbc.queryForList("SELECT impact_cent FROM settlement_config_retro_items WHERE application_id = ? AND phase = 'executed'",
                Long.class, second)).containsExactly(0L, 0L);
        assertThat(jdbc.queryForObject("SELECT submitted_impact_cent FROM settlement_config_retro_applications WHERE id = ?", Long.class, second))
                .isEqualTo(2500L);
    }

    /**
     * E1-R3 范围（已-11、追-40）：只管 A 综合体的人对 B 综合体的版本、全平台默认的版本提交都 403 CROSS_PROJECT_FORBIDDEN、不落行；列表里看不到 B 的版本与申请，
     * B 的申请详情 404。
     */
    @Test
    void scopeGateFollowsProjects() throws Exception {
        String projectB = "prj_c395b_" + s, barB = "barb_c395_" + s;
        jdbc.update("INSERT INTO projects (id, venue_type, name, status, created_at, updated_at) VALUES (?, 'complex', '追溯适用另一综合体', 'active', now(), now())",
                projectB);
        jdbc.update("INSERT INTO merchants (id, merchant_name, merchant_type, status, project_id, created_at, updated_at)"
                + " VALUES (?, '追溯适用另一酒吧', 'bar', 'active', ?, now() - interval '60 days', now())", barB, projectB);
        String versionB = "bcrc_c395_vb_" + s;
        jdbc.update("INSERT INTO bar_commission_rate_configs (id, project_id, merchant_id, role_type, rate_bp, effective_from, status, is_draft)"
                + " VALUES (?, NULL, ?, 'sales', 2000, ?, 'active', FALSE)", versionB, barB, barToday);
        String platform = platformVersion();

        isolated(() -> submit(staff, versionB, from, "别的综合体")).andExpect(status().isForbidden())
                .andExpect(jsonPath("$.detail_code").value("CROSS_PROJECT_FORBIDDEN"));
        isolated(() -> submit(staff, platform, from, "全平台默认")).andExpect(status().isForbidden())
                .andExpect(jsonPath("$.detail_code").value("CROSS_PROJECT_FORBIDDEN"));
        assertThat(jdbc.queryForObject("SELECT count(*) FROM settlement_config_retro_applications WHERE config_id IN (?, ?)", Integer.class,
                versionB, platform)).isZero();

        String other = read(submit(master(), versionB, from, "最高权限办 B 的").andExpect(status().isOk())).path("data").path("id").asText();
        assertThat(jdbc.queryForObject("SELECT project_ids[1] || '|' || all_projects FROM settlement_config_retro_applications WHERE id = ?",
                String.class, other)).isEqualTo(projectB + "|false");
        JsonNode overview = read(mockMvc.perform(get(BASE + "/retro-applications").with(staff)).andExpect(status().isOk())).path("data");
        assertThat(overview.path("versions").findValuesAsText("config_id")).doesNotContain(versionB, platform);
        assertThat(overview.path("applications").findValuesAsText("id")).doesNotContain(other);
        mockMvc.perform(get(BASE + "/retro-applications/" + other).with(staff)).andExpect(status().isNotFound())
                .andExpect(jsonPath("$.detail_code").value("RETRO_APPLICATION_NOT_FOUND"));
    }

    /** E1-R3（追-35）：勾了「可以查看全部项目」的人能办全平台默认版本，不传综合体＝全部启用的，传了只落所选；只管 A 的人列表里看不到这份。 */
    @Test
    void platformWideVersionNeedsAllProjectsRoleAndChosenProjects() throws Exception {
        String platform = platformVersion();
        String allUser = "usr_c395_all_" + s;
        RequestPostProcessor all = staffFixture().staff(allUser, "staff", project, null, "settlement.config.manage", "settlement.config.view");
        jdbc.update("UPDATE roles SET view_all_projects = TRUE WHERE id = ?", "role_" + allUser);

        JsonNode chosen = read(submitBody(all, """
                {"idempotency_key": "%s", "config_type": "commission_rate", "config_id": "%s", "retro_from": "%s",
                 "project_ids": ["%s"], "reason_category": "missing_config", "reason": "漏配", "evidence_attachment_ids": ["%s"]}"""
                .formatted(key(), platform, from, project, evidence)).andExpect(status().isOk())).path("data");
        assertThat(chosen.path("all_projects").asBoolean()).isTrue();
        assertThat(chosen.path("project_ids")).hasSize(1);
        assertThat(chosen.path("project_ids").get(0).asText()).isEqualTo(project);
        assertThat(jdbc.queryForObject("SELECT array_to_string(project_ids, ',') FROM settlement_config_retro_applications WHERE id = ?",
                String.class, chosen.path("id").asText())).isEqualTo(project);
        assertThat(chosen.path("items").findValuesAsText("document_id"))
                .containsExactlyInAnyOrder("cm_c395_a_" + s, "cm_c395_b_" + s, "cm_c395_other_" + s);

        JsonNode everyone = read(submit(all, platform, from, "不传综合体").andExpect(status().isOk())).path("data");
        List<String> projects = jdbc.queryForList("SELECT unnest(project_ids) FROM settlement_config_retro_applications WHERE id = ?",
                String.class, everyone.path("id").asText());
        assertThat(projects).contains(project).containsAll(jdbc.queryForList("SELECT id FROM projects WHERE status = 'active'", String.class));

        JsonNode overview = read(mockMvc.perform(get(BASE + "/retro-applications").with(staff)).andExpect(status().isOk())).path("data");
        assertThat(overview.path("applications").findValuesAsText("id")).doesNotContain(chosen.path("id").asText());
        JsonNode allOverview = read(mockMvc.perform(get(BASE + "/retro-applications").with(all)).andExpect(status().isOk())).path("data");
        assertThat(allOverview.path("applications").findValuesAsText("id")).contains(chosen.path("id").asText());
    }

    /**
     * E1-R3 起止日（追-34）：生效起始日期 D、启用时刻 D 15:00。截止填 D 时 D 日 14:00 开台的单列入、15:30 的不列、D−1 的列入；截止缺省（D−1）时 D 的两笔都不列；
     * 截止填 D+1 400。
     */
    @Test
    void retroToEffectiveDayTakesOnlyDocumentsBeforeActivation() throws Exception {
        LocalDate d = barToday.minusDays(1);
        String version = "bcrc_c395_v2_" + s;
        jdbc.update("INSERT INTO bar_commission_rate_configs (id, project_id, merchant_id, role_type, rate_bp, effective_from, status, is_draft)"
                + " VALUES (?, ?, ?, 'sales', 2000, ?, 'active', FALSE)", version, project, bar2, d);
        jdbc.update("UPDATE bar_commission_rate_configs SET activated_at = ?::timestamptz WHERE id = ?", at(d, 15), version);
        commission("d14", bar2, sellerA, "sales", at(d, 14), d, "settled", 100_000, 1500, "calculated");
        commission("d1530", bar2, sellerA, "sales", d + "T15:30:00+08:00", d, "settled", 100_000, 1500, "calculated");
        commission("dm1", bar2, sellerA, "sales", at(d.minusDays(1), 14), d.minusDays(1), "settled", 100_000, 1500, "calculated");

        JsonNode through = read(submitBody(staff, body(version, from, d, "合同晚签")).andExpect(status().isOk())).path("data");
        assertThat(through.path("items").findValuesAsText("document_id")).contains("cm_c395_d14_" + s, "cm_c395_dm1_" + s)
                .doesNotContain("cm_c395_d1530_" + s);
        assertThat(through.path("range_text").asText()).contains("当天只收启用时刻 15:00 之前的单");
        JsonNode before = read(submit(staff, version, from, "截止缺省").andExpect(status().isOk())).path("data");
        assertThat(before.path("items").findValuesAsText("document_id")).contains("cm_c395_dm1_" + s)
                .doesNotContain("cm_c395_d14_" + s, "cm_c395_d1530_" + s);
        submitBody(staff, body(version, from, d.plusDays(1), "截止晚于生效日")).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.detail_code").value("VALIDATION_FAILED"));
    }

    /** E1-R3（已-1、追-32、追-31）：曾经生效过、已被替换的版本在可申请版本里且能提交；生效起始日期为空的出厂行不在。 */
    @Test
    void replacedVersionsAreApplicableButFactoryRowsAreNot() throws Exception {
        String replaced = "bcrc_c395_rp_" + s, factory = "bcrc_c395_fx_" + s;
        jdbc.update("INSERT INTO bar_commission_rate_configs (id, project_id, merchant_id, role_type, rate_bp, effective_from, status, is_draft)"
                + " VALUES (?, ?, ?, 'sales', 2000, ?, 'inactive', FALSE)", replaced, project, bar, barToday);
        jdbc.update("INSERT INTO bar_commission_rate_configs (id, project_id, merchant_id, role_type, rate_bp, effective_from, status, is_draft)"
                + " VALUES (?, ?, ?, 'non_sales', 900, NULL, 'active', FALSE)", factory, project, bar2);
        JsonNode overview = read(mockMvc.perform(get(BASE + "/retro-applications").with(staff)).andExpect(status().isOk())).path("data");
        assertThat(overview.path("versions").findValuesAsText("config_id")).contains(replaced).doesNotContain(factory);
        JsonNode version = null;
        for (JsonNode v : overview.path("versions")) {
            if (replaced.equals(v.path("config_id").asText())) {
                version = v;
            }
        }
        assertThat(version.path("replaced").asBoolean()).isTrue();
        assertThat(version.path("summary").asText()).isEqualTo("卡座提成费率：追溯适用综合体 · 追溯适用酒吧甲 · 销售人员 · 20%");
        assertThat(version.path("value_label").asText()).isEqualTo("20%");
        submit(staff, replaced, from, "已替换的版本").andExpect(status().isOk());
        submit(staff, factory, from, "出厂行").andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.detail_code").value("VALIDATION_FAILED"));
    }

    /** E1-R1 一（已-14③、追-9、追-10、追-43）：附件至少一个且须真实上传；原因分类三选一。 */
    @Test
    void evidenceAndReasonCategoryAreRequired() throws Exception {
        String version = activeVersion();
        submitBody(staff, """
                {"idempotency_key": "%s", "config_type": "commission_rate", "config_id": "%s", "retro_from": "%s",
                 "reason_category": "late_contract", "reason": "没传附件"}""".formatted(key(), version, from))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.message").value("必须上传合同或凭证"));
        submitBody(staff, """
                {"idempotency_key": "%s", "config_type": "commission_rate", "config_id": "%s", "retro_from": "%s",
                 "reason_category": "late_contract", "reason": "附件不存在", "evidence_attachment_ids": ["att_c395_none_%s"]}"""
                .formatted(key(), version, from, s))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.detail_code").value("EVIDENCE_ATTACHMENT_NOT_FOUND"));
        submitBody(staff, """
                {"idempotency_key": "%s", "config_type": "commission_rate", "config_id": "%s", "retro_from": "%s",
                 "reason_category": "other", "reason": "原因不在三项", "evidence_attachment_ids": ["%s"]}"""
                .formatted(key(), version, from, evidence))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.message").value("请选择原因：合同晚签、录错、漏配"));
        assertThat(jdbc.queryForObject("SELECT count(*) FROM settlement_config_retro_applications WHERE config_id = ?", Integer.class, version))
                .isZero();
    }

    /** E1-R1 三 3（追-6、已-14②）：提交人撤回待审的 → withdrawn、复核单作废；再批该复核单不执行；已执行的撤回 409 RETRO_APPLICATION_NOT_WITHDRAWABLE。 */
    @Test
    void submitterWithdrawsPendingButNotExecuted() throws Exception {
        String version = activeVersion();
        markRangeFinal(jdbc, "bar", bar, from, barToday.minusDays(1));
        String id = read(submit(staff, version, from, "先撤回").andExpect(status().isOk())).path("data").path("id").asText();
        String review = jdbc.queryForObject("SELECT review_id FROM settlement_config_retro_applications WHERE id = ?", String.class, id);
        RequestPostProcessor otherStaff = staffFixture().staff("usr_c395_o_" + s, "staff", project, null, "settlement.config.manage",
                "settlement.config.view");
        isolated(() -> action(otherStaff, id, "withdraw")).andExpect(status().isForbidden())
                .andExpect(jsonPath("$.detail_code").value("RETRO_APPLICATION_SUBMITTER_ONLY"));
        JsonNode withdrawn = read(action(staff, id, "withdraw").andExpect(status().isOk())).path("data");
        assertThat(withdrawn.path("status").asText()).isEqualTo("withdrawn");
        // 第十八批 DJ 段控制席判定改动 2（ENUM:282 已驳回与提交人自行撤回分开）：撤回的复核单记已撤回，不记已驳回。
        assertThat(jdbc.queryForObject("SELECT review_status FROM supervisor_review_decisions WHERE review_id = ?", String.class, review))
                .isEqualTo("withdrawn");
        AmusementBusinessDayTestFixture.master();
        try {
            approveInSavepoint(review);
        } catch (RuntimeException alreadyClosed) {
            // 复核单已作废，批不动
        }
        assertThat(ledgerRows(id)).isEmpty();
        assertThat(jdbc.queryForObject("SELECT status FROM settlement_config_retro_applications WHERE id = ?", String.class, id))
                .isEqualTo("withdrawn");

        String executed = masterRun(version, from, "已执行的不能撤");
        action(master(), executed, "withdraw").andExpect(status().isConflict())
                .andExpect(jsonPath("$.detail_code").value("RETRO_APPLICATION_NOT_WITHDRAWABLE"));
    }

    /** E1-R1 三 4、四（追-7、追-8）：驳回写意见 → returned、时间线带意见；只有提交人本人或最高权限能改后再交，同一编号、新复核单、重新待审。 */
    @Test
    void returnedApplicationIsResubmittedUnderSameId() throws Exception {
        String version = activeVersion();
        String id = read(submit(staff, version, from, "先交一版").andExpect(status().isOk())).path("data").path("id").asText();
        String review = jdbc.queryForObject("SELECT review_id FROM settlement_config_retro_applications WHERE id = ?", String.class, id);
        AmusementBusinessDayTestFixture.master();
        reviews.approve(review, new SupervisorReviewApprovalRequest("c395-" + UUID.randomUUID(), "复核", List.of(), null, "rejected", "起始日填错"));
        SecurityContextHolder.clearContext();

        JsonNode returned = detail(staff, id);
        assertThat(returned.path("status").asText()).isEqualTo("returned");
        JsonNode events = returned.path("events");
        assertThat(events.get(events.size() - 1).path("event").asText()).isEqualTo("returned");
        assertThat(events.get(events.size() - 1).path("note").asText()).isEqualTo("起始日填错");

        RequestPostProcessor otherStaff = staffFixture().staff("usr_c395_o_" + s, "staff", project, null, "settlement.config.manage",
                "settlement.config.view");
        isolated(() -> mockMvc.perform(post(BASE + "/retro-applications/" + id + "/resubmit").with(otherStaff)
                        .contentType(MediaType.APPLICATION_JSON).content(body(version, barToday.minusDays(5), null, "别人改交"))))
                .andExpect(status().isForbidden()).andExpect(jsonPath("$.detail_code").value("RETRO_APPLICATION_SUBMITTER_ONLY"));
        JsonNode again = read(mockMvc.perform(post(BASE + "/retro-applications/" + id + "/resubmit").with(staff)
                .contentType(MediaType.APPLICATION_JSON).content(body(version, barToday.minusDays(5), null, "起始日改好了")))
                .andExpect(status().isOk())).path("data");
        assertThat(again.path("id").asText()).isEqualTo(id);
        assertThat(again.path("status").asText()).isEqualTo("pending_review");
        assertThat(again.path("retro_from").asText()).isEqualTo(barToday.minusDays(5).toString());
        assertThat(again.path("review_id").asText()).isNotEqualTo(review);
        assertThat(again.path("events").findValuesAsText("event")).contains("submitted", "returned", "resubmitted");
    }

    /**
     * E1-R5（已-4、追-37、追-38、追-39）：酒吧专属 8% 先追溯两笔并执行；再对项目级 6% 申请同一段，两笔不列（追溯过的细规则不动）、提成台账只有第一次那两行。
     */
    @Test
    void specialRetroedDocumentsStayAfterBroaderRetro() throws Exception {
        String special = merchantVersion("sp", 800);
        markRangeFinal(jdbc, "bar", bar, from, barToday.minusDays(1));
        markRangeFinal(jdbc, "bar", bar2, from, barToday.minusDays(1));
        String first = masterRun(special, from, "酒吧专属先追");
        assertThat(ledgerRows(first)).containsExactlyInAnyOrder(sellerA + "|-7000", sellerB + "|-8500");

        String broader = projectVersion(600);
        JsonNode data = read(submit(staff, broader, from, "项目级再追").andExpect(status().isOk())).path("data");
        assertThat(data.path("items").findValuesAsText("document_id")).containsExactly("cm_c395_other_" + s);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM staff_commission_ledger WHERE source_type = 'settlement_retro' AND user_id IN (?, ?)",
                Integer.class, sellerA, sellerB)).isEqualTo(2);
    }

    /** E1-R5：酒吧专属与原费率恰好相同（影响 0）也落执行时明细一行 0，之后项目级追溯照样不动这笔。 */
    @Test
    void zeroImpactSpecialRetroStillGoverns() throws Exception {
        String special = merchantVersion("z", 1500);
        markRangeFinal(jdbc, "bar", bar, from, barToday.minusDays(1));
        String first = masterRun(special, from, "与原费率相同");
        assertThat(jdbc.queryForObject("SELECT impact_cent FROM settlement_config_retro_items WHERE application_id = ? AND phase = 'executed'"
                + " AND document_id = ?", Long.class, first, "cm_c395_a_" + s)).isZero();

        JsonNode data = read(submit(staff, projectVersion(600), from, "项目级再追").andExpect(status().isOk())).path("data");
        assertThat(data.path("items").findValuesAsText("document_id")).containsExactly("cm_c395_other_" + s);
    }

    /** E1-R5、EC-R4（追-2、追-36）：先宽后细，细的能改到那两笔，影响按两次之差，原来那版写「6%（已追溯）」。 */
    @Test
    void broaderFirstThenSpecial() throws Exception {
        markRangeFinal(jdbc, "bar", bar, from, barToday.minusDays(1));
        markRangeFinal(jdbc, "bar", bar2, from, barToday.minusDays(1));
        String broad = masterRun(projectVersion(600), from, "项目级先追");
        assertThat(ledgerRows(broad)).containsExactlyInAnyOrder(sellerA + "|-9000", sellerB + "|-9500", sellerB + "|-9000");

        JsonNode data = read(submit(staff, merchantVersion("sp", 800), from, "酒吧专属再追").andExpect(status().isOk())).path("data");
        assertThat(item(data, "cm_c395_a_" + s).path("impact_cent").asLong()).isEqualTo(2000L);
        assertThat(item(data, "cm_c395_b_" + s).path("impact_cent").asLong()).isEqualTo(1000L);
        assertThat(item(data, "cm_c395_a_" + s).path("original_label").asText()).isEqualTo("6%（已追溯）");
        assertThat(data.path("by_original").findValuesAsText("original_label")).containsExactly("6%（已追溯）");
    }

    /**
     * E1-R6（已-12、已-13、追-5、追-11）：批时 2 笔合计 2500；批准前 b 那笔提成作废，执行只剩 a 一笔 5000；两个数都留，变动单写 b「不再列入」；
     * 恰好差 0 的单不逐笔列、记笔数。
     */
    @Test
    void submittedAndExecutedFiguresBothStay() throws Exception {
        String version = activeVersion();
        commission("same", bar, sellerA, "sales", at(barToday.minusDays(4), 14), barToday.minusDays(4), "settled", 100_000, 2000, "calculated");
        markRangeFinal(jdbc, "bar", bar, from, barToday.minusDays(1));
        JsonNode submitted = read(submit(staff, version, from, "两个数").andExpect(status().isOk())).path("data");
        assertThat(submitted.path("items")).hasSize(2);
        assertThat(submitted.path("submitted_unaffected_count").asInt()).isEqualTo(1);
        assertThat(submitted.path("unaffected_note").asText()).isEqualTo("另有 1 笔算出来没差，不逐笔列");
        String id = submitted.path("id").asText();
        jdbc.update("UPDATE bar_commission_calculations SET status = 'void' WHERE id = ?", "cm_c395_b_" + s);
        AmusementBusinessDayTestFixture.master();
        reviews.approve(submitted.path("review_id").asText(), decision("approved"));
        SecurityContextHolder.clearContext();

        JsonNode detail = detail(staff, id);
        assertThat(detail.path("submitted_impact_cent").asLong()).isEqualTo(2500L);
        assertThat(detail.path("executed_impact_cent").asLong()).isEqualTo(5000L);
        assertThat(detail.path("executed_item_count").asInt()).isEqualTo(1);
        assertThat(detail.path("changes")).hasSize(1);
        assertThat(detail.path("changes").get(0).path("change").asText()).isEqualTo("removed");
        assertThat(detail.path("changes").get(0).path("text").asText()).contains("不再列入，批时 多退 25.00 元");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM settlement_config_retro_items WHERE application_id = ? AND phase = 'executed'",
                Integer.class, id)).isEqualTo(2);
        assertThat(detail.path("submitted_summary").path("pay_cent").asLong()).isEqualTo(5000L);
        assertThat(detail.path("submitted_summary").path("collect_cent").asLong()).isEqualTo(2500L);
    }

    /** E1-R6（已-15、追-12、追-64）：详情、列表、提成台账说明全中文，不露编号与「万分比」；提交人写姓名；按原来各版分列（追-36）。 */
    @Test
    void everythingShownIsChinese() throws Exception {
        String version = activeVersion();
        markRangeFinal(jdbc, "bar", bar, from, barToday.minusDays(1));
        String id = masterRun(version, from, "全中文");
        JsonNode detail = detail(staff, id);
        List<String> shown = new ArrayList<>();
        shown.add(detail.path("fee_label").asText());
        shown.add(detail.path("version_label").asText());
        shown.add(detail.path("status_label").asText());
        shown.add(detail.path("submitted_by_name").asText());
        detail.path("items").forEach(i -> {
            shown.add(i.path("document_label").asText());
            shown.add(i.path("original_label").asText());
            shown.add(i.path("impact_label").asText());
            shown.add(i.path("destination").asText());
        });
        detail.path("parties").forEach(p -> shown.add(p.path("party_name").asText()));
        detail.path("events").forEach(e -> shown.add(e.path("event_label").asText()));
        shown.addAll(jdbc.queryForList("SELECT note FROM staff_commission_ledger WHERE source_type = 'settlement_retro' AND source_id = ?",
                String.class, id));
        assertThat(shown).allSatisfy(text -> assertThat(text).doesNotContain("cm_", "cfg_", "usr_", "bar_", "bcrc_", "scr_", "scra_", "万分比"));
        assertThat(detail.path("fee_label").asText()).isEqualTo("卡座提成费率");
        assertThat(detail.path("submitted_by_name").asText()).isEqualTo("最高权限");
        assertThat(item(detail, "cm_c395_a_" + s).path("document_label").asText())
                .isEqualTo("追溯适用酒吧甲 · 销售甲 · 账单 bill_c395_a_" + s);
        assertThat(detail.path("by_original").findValuesAsText("original_label")).containsExactlyInAnyOrder("15%", "25%");
        assertThat(detail.path("status_label").asText()).startsWith("已执行（已多退少补，计入 ");
        assertThat(detail.path("parties").findValuesAsText("party_name")).contains("销售甲", "销售乙");
    }

    /** E1-R6（追-22、追-33；BSM:1323）：酒吧有未结投诉工单 → 各家汇总该酒吧标未结异议；范围内封过账的月份标封账；跨年的月份标出来。 */
    @Test
    void openDisputeClosedMonthAndCrossYearAreFlagged() throws Exception {
        String version = activeVersion();
        dispatch(sellerA);
        jdbc.update("""
                INSERT INTO merchant_service_work_orders (id, merchant_id, work_order_type, priority, status, title, description,
                    reported_by_user_id, reported_channel, created_at, updated_at)
                VALUES (?, ?, 'complaint', 'low', 'processing', '追溯投诉', '夹具', ?, 'web', now(), now())""", "mswo_c395_" + s, bar, sellerA);
        jdbc.update("INSERT INTO finance_period_closes (id, project_id, period_month, closed_by, closed_at) VALUES (?, ?, ?, 'fixture', now())",
                "fpc_c395_" + s, project, YearMonth.from(from).atDay(1));
        JsonNode data = read(submit(staff, version, from, "未结异议与封账").andExpect(status().isOk())).path("data");
        JsonNode detail = detail(staff, data.path("id").asText());
        boolean flagged = false;
        for (JsonNode p : detail.path("parties")) {
            if ("merchant".equals(p.path("party_type").asText()) && bar.equals(p.path("party_id").asText())) {
                flagged = p.path("has_open_dispute").asBoolean();
            }
        }
        assertThat(flagged).isTrue();
        JsonNode month = detail.path("months").get(0);
        assertThat(month.path("month").asText()).isEqualTo(YearMonth.from(from).toString());
        assertThat(month.path("closed").asBoolean()).isTrue();

        LocalDate newYear = LocalDate.of(barToday.getYear(), 1, 1);
        String yearVersion = "bcrc_c395_y_" + s;
        jdbc.update("INSERT INTO bar_commission_rate_configs (id, project_id, merchant_id, role_type, rate_bp, effective_from, status, is_draft)"
                + " VALUES (?, ?, ?, 'sales', 2000, ?, 'inactive', FALSE)", yearVersion, project, bar2, newYear);
        JsonNode crossing = read(submitBody(staff, body(yearVersion, newYear.minusDays(10), null, "跨年")).andExpect(status().isOk())).path("data");
        JsonNode months = detail(staff, crossing.path("id").asText()).path("months");
        assertThat(months.get(0).path("month").asText()).isEqualTo(YearMonth.from(newYear.minusDays(10)).toString());
        assertThat(months.get(0).path("cross_year").asBoolean()).isTrue();
    }

    /**
     * E1-R15（已-14④）：执行后每名员工一条系统通知（补写「补」、退写「扣回」，计入执行月工资）；该店现在生效的分红方案主理人没有员工档案的，挂该店商户专区
     * 一条写本店人数；预览不发；重放不重发。
     */
    @Test
    void executionNotifiesEmployeesPrincipalsAndCompanyFinance() throws Exception {
        String version = activeVersion();
        String principal = "usr_c395_pr_" + s;
        jdbc.update("INSERT INTO access_users (id, username, account_type, organization_id, merchant_id, status, created_at)"
                + " VALUES (?, ?, 'staff', ?, NULL, 'active', now())", principal, principal, project);
        jdbc.update("INSERT INTO dividend_plans(id,merchant_id,principal_user_id,principal_name,status,payout_pay_slot,effective_from)"
                + " VALUES(?,?,?,'主理人','active',1,DATE '2000-01-02')", "dp_c395_" + s, bar, principal);
        markRangeFinal(jdbc, "bar", bar, from, barToday.minusDays(1));
        String id = read(submit(master(), version, from, "通知").andExpect(status().isOk())).path("data").path("id").asText();
        assertThat(notices(sellerA)).isEmpty();

        String executeKey = key();
        executeWith(master(), id, executeKey).andExpect(status().isOk());
        String dayMonth = RetroText.month(YearMonth.from(barToday.minusDays(3)));
        assertThat(notices(sellerA)).singleElement().asString().startsWith("卡座提成追溯：" + dayMonth + "提成补 50.00 元，计入 ")
                .endsWith("工资");
        assertThat(notices(sellerB)).singleElement().asString().contains("扣回 25.00 元");
        assertThat(jdbc.queryForList("SELECT content FROM merchant_zone_notices WHERE merchant_id = ? AND source_id = ?", String.class, bar, id))
                .singleElement().asString().contains("本店 2 人");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM audit_events WHERE event_name = 'settlement.config.retro_application.notified'"
                + " AND business_id = ?", Integer.class, id)).isEqualTo(1);

        executeWith(master(), id, executeKey).andExpect(status().isOk());
        assertThat(notices(sellerA)).hasSize(1);
    }

    /** E1-R16（追-27）：原营业日的日结上挂已执行追溯的差额行（只读）；申请详情列受影响的日结、两边编号互指；别的综合体的财务看不到。 */
    @Test
    void dailyClosesShowRetroAdjustmentsBothWays() throws Exception {
        String version = activeVersion();
        markRangeFinal(jdbc, "bar", bar, from, barToday.minusDays(1));
        String id = masterRun(version, from, "日结互查");
        RequestPostProcessor finance = staffFixture().staff("usr_c395_fin_" + s, "staff", project, null, "finance.daily_close.manage");
        String closeA = dailyClose(barToday.minusDays(3)), closeB = dailyClose(barToday.minusDays(2)), closeNone = dailyClose(barToday.minusDays(4));

        JsonNode rowsA = read(mockMvc.perform(get("/api/v1/finance/daily-closes/" + closeA + "/retro-adjustments").with(finance))
                .andExpect(status().isOk())).path("data");
        assertThat(rowsA).hasSize(1);
        assertThat(rowsA.get(0).path("application_id").asText()).isEqualTo(id);
        assertThat(rowsA.get(0).path("text").asText()).isEqualTo("卡座提成追溯 1 笔 补 50.00 元");
        JsonNode rowsB = read(mockMvc.perform(get("/api/v1/finance/daily-closes/" + closeB + "/retro-adjustments").with(finance))
                .andExpect(status().isOk())).path("data");
        assertThat(rowsB.get(0).path("text").asText()).isEqualTo("卡座提成追溯 1 笔 退 25.00 元");
        assertThat(read(mockMvc.perform(get("/api/v1/finance/daily-closes/" + closeNone + "/retro-adjustments").with(finance))
                .andExpect(status().isOk())).path("data")).isEmpty();

        assertThat(detail(staff, id).path("daily_closes").findValuesAsText("daily_close_id")).containsExactlyInAnyOrder(closeA, closeB);

        String projectB = "prj_c395f_" + s;
        jdbc.update("INSERT INTO projects (id, venue_type, name, status, created_at, updated_at) VALUES (?, 'complex', '别的综合体', 'active', now(), now())",
                projectB);
        RequestPostProcessor otherFinance = staffFixture().staff("usr_c395_fin2_" + s, "staff", projectB, null, "finance.daily_close.manage");
        mockMvc.perform(get("/api/v1/finance/daily-closes/" + closeA + "/retro-adjustments").with(otherFinance))
                .andExpect(status().isForbidden()).andExpect(jsonPath("$.detail_code").value("CROSS_PROJECT_FORBIDDEN"));
    }

    // ---------- helpers ----------

    /** 该酒吧销售人员档的已生效版本（20%，生效起始日期＝今天的营业日）。 */
    private String activeVersion() {
        String id = "bcrc_c395_v_" + s;
        jdbc.update("INSERT INTO bar_commission_rate_configs (id, project_id, merchant_id, role_type, rate_bp, effective_from, status, is_draft)"
                + " VALUES (?, ?, ?, 'sales', 2000, ?, 'active', FALSE)", id, project, bar, barToday);
        return id;
    }

    /** 该酒吧销售人员档的已生效酒吧专属版本（只按商户配）。 */
    private String merchantVersion(String tag, int rateBp) {
        String id = "bcrc_c395_mv" + tag + "_" + s;
        jdbc.update("INSERT INTO bar_commission_rate_configs (id, project_id, merchant_id, role_type, rate_bp, effective_from, status, is_draft)"
                + " VALUES (?, ?, ?, 'sales', ?, ?, 'active', FALSE)", id, project, bar, rateBp, barToday);
        return id;
    }

    /** 该项目销售人员档的已生效项目级版本（生效起始日期＝今天的营业日）。 */
    private String projectVersion(int rateBp) {
        String id = "bcrc_c395_p" + rateBp + "_" + s;
        jdbc.update("INSERT INTO bar_commission_rate_configs (id, project_id, merchant_id, role_type, rate_bp, effective_from, status, is_draft)"
                + " VALUES (?, ?, NULL, 'sales', ?, ?, 'active', FALSE)", id, project, rateBp, barToday);
        return id;
    }

    /** 全平台默认的销售人员档版本（已被替换停用，全平台默认现生效行由出厂种子占着）。 */
    private String platformVersion() {
        String id = "bcrc_c395_g_" + s;
        jdbc.update("INSERT INTO bar_commission_rate_configs (id, project_id, merchant_id, role_type, rate_bp, effective_from, status, is_draft)"
                + " VALUES (?, NULL, NULL, 'sales', 2000, ?, 'inactive', FALSE)", id, barToday);
        return id;
    }

    /** 酒吧 bar 的销售人员档商户特例；停用的（被同范围新版本替换或下线）记停用时刻 inactivatedAt。 */
    private void specialConfig(String tag, int rateBp, LocalDate effectiveFrom, String status, String inactivatedAt) {
        jdbc.update("INSERT INTO bar_commission_rate_configs (id, project_id, merchant_id, role_type, rate_bp, effective_from, status, is_draft,"
                + " updated_at) VALUES (?, ?, ?, 'sales', ?, ?, ?, FALSE, COALESCE(?::timestamptz, now()))",
                "bcrc_c395_" + tag + "_" + s, project, bar, rateBp, effectiveFrom, status, inactivatedAt);
    }

    /** 这一单下单时锁的是 specialConfig 建的那一版（夹具的单先于费率插入，锁定值要另写）。 */
    private void locked(String order, String special) {
        jdbc.update("UPDATE bar_orders SET commission_rate_snapshot = jsonb_build_object('sales', jsonb_build_object('id', CAST(? AS text)))"
                + " WHERE id = ?", "bcrc_c395_" + special + "_" + s, "ord_c395_" + order + "_" + s);
    }

    /** 走完通告期的已生效版本：申请时填 requested，各店到 switched 那天 11:00 才换。 */
    private String noticed(String tag, String store, int rateBp, LocalDate requested, java.util.Map<String, LocalDate> switched) {
        String id = "bcrc_c395_" + tag + "_" + s;
        jdbc.update("INSERT INTO bar_commission_rate_configs (id, project_id, merchant_id, role_type, rate_bp, effective_from, status, is_draft,"
                + " activated_at) VALUES (?, ?, ?, 'sales', ?, ?, 'active', FALSE, ?::timestamptz)", id, project, store, rateBp, requested,
                at(switched.values().stream().max(LocalDate::compareTo).orElseThrow(), 11));
        switched.forEach((merchant, day) -> jdbc.update("INSERT INTO bar_commission_rate_notices (config_id, merchant_id, project_id, is_archive,"
                + " period_id, notice_days, notified_on, effective_from, previous_bp, next_bp, approved_by, notified_at, applied_at)"
                + " VALUES (?, ?, ?, FALSE, ?, 1, ?, ?, 1500, ?, 'fixture', ?::timestamptz, ?::timestamptz)", id, merchant, project,
                "notice_" + bar, requested, day, rateBp, at(requested, 11), at(day, 11)));
        return id;
    }

    /** 财务起草、最高权限复核批准的该酒吧销售人员档版本（待生效）。 */
    private String scheduledVersion(LocalDate effectiveFrom) throws Exception {
        String draft = draft(effectiveFrom, 2000);
        mockMvc.perform(post(BASE + "/commission_rate/" + draft + "/activate").with(master())).andExpect(status().isOk());
        assertThat(jdbc.queryForObject("SELECT status || '|' || is_draft FROM bar_commission_rate_configs WHERE id = ?", String.class, draft))
                .isEqualTo("scheduled|false");
        return draft;
    }

    private String draft(LocalDate effectiveFrom, int rateBp) throws Exception {
        mockMvc.perform(post(BASE + "/commission-rate").with(staff).contentType(MediaType.APPLICATION_JSON).content("""
                {"idempotency_key": "%s", "project_id": "%s", "merchant_id": "%s", "role_type": "sales", "rate_bp": %d,
                 "min_rate_bp": 0, "max_rate_bp": 10000, "effective_from": "%s"}""".formatted(key(), project, bar, rateBp, effectiveFrom))).andExpect(status().isOk());
        return jdbc.queryForObject("SELECT id FROM bar_commission_rate_configs WHERE project_id = ? AND merchant_id = ?"
                + " AND is_draft = TRUE AND status = 'active'", String.class, project, bar);
    }

    private ResultActions submit(RequestPostProcessor who, String configId, LocalDate retroFrom, String reason) throws Exception {
        return submitBody(who, body(configId, retroFrom, null, reason));
    }

    private String body(String configId, LocalDate retroFrom, LocalDate retroTo, String reason) {
        return """
                {"idempotency_key": "%s", "config_type": "commission_rate", "config_id": "%s", "retro_from": "%s",%s
                 "reason_category": "late_contract", "reason": "%s", "evidence_attachment_ids": ["%s"]}"""
                .formatted(key(), configId, retroFrom, retroTo == null ? "" : " \"retro_to\": \"" + retroTo + "\",", reason, evidence);
    }

    private ResultActions submitBody(RequestPostProcessor who, String body) throws Exception {
        return mockMvc.perform(post(BASE + "/retro-applications").with(who).contentType(MediaType.APPLICATION_JSON).content(body));
    }

    private ResultActions execute(RequestPostProcessor who, String id) throws Exception {
        return executeWith(who, id, key());
    }

    private ResultActions executeWith(RequestPostProcessor who, String id, String idempotencyKey) throws Exception {
        return mockMvc.perform(post(BASE + "/retro-applications/" + id + "/execute").with(who).contentType(MediaType.APPLICATION_JSON)
                .content("{\"idempotency_key\": \"" + idempotencyKey + "\"}"));
    }

    private ResultActions action(RequestPostProcessor who, String id, String action) throws Exception {
        return mockMvc.perform(post(BASE + "/retro-applications/" + id + "/" + action).with(who).contentType(MediaType.APPLICATION_JSON)
                .content("{\"idempotency_key\": \"" + key() + "\"}"));
    }

    /** 最高权限本人提交并执行，返回申请编号。 */
    private String masterRun(String version, LocalDate retroFrom, String reason) throws Exception {
        String id = read(submit(master(), version, retroFrom, reason).andExpect(status().isOk())).path("data").path("id").asText();
        execute(master(), id).andExpect(status().isOk()).andExpect(jsonPath("$.data.status").value("executed"));
        return id;
    }

    private JsonNode detail(RequestPostProcessor who, String id) throws Exception {
        return read(mockMvc.perform(get(BASE + "/retro-applications/" + id).with(who)).andExpect(status().isOk())).path("data");
    }

    private static JsonNode item(JsonNode application, String documentId) {
        for (JsonNode i : application.path("items")) {
            if (documentId.equals(i.path("document_id").asText())) {
                return i;
            }
        }
        throw new AssertionError("没有这一笔：" + documentId);
    }

    /** 预期失败的请求放在保存点里发：失败让测试事务标了只回滚，后面要开保存点的提交（预览）会建不了；生产里每个请求各自一个事务，不受影响。 */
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

    /** 批准放在保存点里：批准事务抛错时回到保存点，等同生产中整笔批准回滚、复核单仍待审。 */
    private void approveInSavepoint(String review) {
        TransactionTemplate nested = new TransactionTemplate(transactions);
        nested.setPropagationBehavior(TransactionDefinition.PROPAGATION_NESTED);
        nested.executeWithoutResult(tx -> reviews.approve(review, decision("approved")));
    }

    /** 北京时间 day 当日 hour 点。 */
    private static String at(LocalDate day, int hour) {
        return day + "T%02d:00:00+08:00".formatted(hour);
    }

    /**
     * 酒吧账单及其提成计提：orderedAt 下单（计提同刻、开台同刻）；sessionDay 非空时订单落单锁定了该营业日开台的会话；settlement 为账单结算状态；
     * 基数、费率与按费率四舍五入的计提金额。
     */
    private void commission(String tag, String barId, String seller, String role, String orderedAt, LocalDate sessionDay, String settlement,
                            long base, int rateBp, String status) {
        String table = "tbl_c395_" + tag + "_" + s, order = "ord_c395_" + tag + "_" + s, bill = "bill_c395_" + tag + "_" + s;
        boolean settled = "settled".equals(settlement);
        jdbc.update("INSERT INTO bar_tables (id, bar_id, table_code, table_name, table_type, status, created_at, updated_at)"
                + " VALUES (?, ?, ?, '追溯适用卡座', 'booth', 'available', now(), now())", table, barId, table);
        jdbc.update("INSERT INTO bar_orders (id, bar_id, table_id, order_source, status, total_amount_cent, currency, created_at, updated_at,"
                + " order_type) VALUES (?, ?, ?, 'staff', ?, ?, 'CNY', ?::timestamptz, ?::timestamptz, 'standard')",
                order, barId, table, settled ? "settled" : "billed", base, orderedAt, orderedAt);
        jdbc.update("INSERT INTO bar_bills (id, bill_no, order_id, bar_id, table_id, subtotal_amount_cent, payable_amount_cent,"
                + " paid_amount_cent, currency, payment_status, settlement_status, created_at, updated_at, merchant_id, sales_staff_id)"
                + " VALUES (?, ?, ?, ?, ?, ?, ?, ?, 'CNY', ?, ?, ?::timestamptz, ?::timestamptz, ?, ?)",
                bill, bill, order, barId, table, base, base, settled ? base : 0L, settled ? "paid" : "unpaid", settlement, orderedAt, orderedAt,
                barId, seller);
        if (sessionDay != null) {
            String session = "ses_c395_" + tag + "_" + s;
            jdbc.update("INSERT INTO bar_table_sessions (id, bar_id, merchant_id, business_date, table_id, status, opened_at, created_at, updated_at)"
                    + " VALUES (?, ?, ?, ?, ?, 'closed', ?::timestamptz, now(), now())", session, barId, barId, sessionDay, table, orderedAt);
            jdbc.update("INSERT INTO bar_order_service_sources (order_id, session_id, table_id, project_id, merchant_id, business_date)"
                    + " VALUES (?, ?, ?, ?, ?, ?)", order, session, table, project, barId, sessionDay);
        }
        jdbc.update("INSERT INTO bar_commission_calculations (id, bill_id, sales_staff_id, sales_role_type, commission_base_cent,"
                + " commission_rate_bp, commission_amount_cent, status, created_at, source_bill_id) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?::timestamptz, ?)",
                "cm_c395_" + tag + "_" + s, bill, seller, role, base, rateBp,
                com.complex.platform.common.money.MoneyRounding.bpsOf(base, rateBp), status, orderedAt, bill);
    }

    private void profile(String userId, String name) {
        jdbc.update("INSERT INTO staff_profiles (id, project_id, merchant_id, user_id, name, registration_status, status, created_at, updated_at)"
                + " VALUES (?, ?, NULL, ?, ?, 'approved', 'active', now(), now())", "stf_" + userId, project, userId, pii.encrypt(name));
    }

    /** 该员工自追溯起始日前 30 天起派驻到酒吧 bar（所属主体 company，至今在期）。 */
    private void dispatch(String user) {
        dispatch(user, from.minusDays(30), null);
    }

    /** 该员工 start 起派驻到酒吧 bar（所属主体 company），end 为派驻止日（含），空＝至今在期。 */
    private void dispatch(String user, LocalDate start, LocalDate end) {
        jdbc.update("INSERT INTO staff_dispatch_records (id, user_id, company_id, merchant_id, project_id, start_date, end_date, status, created_at)"
                + " VALUES (?, ?, ?, ?, ?, ?, ?, 'active', now())", "dsp_c395_" + user, user, company, bar, project, start, end);
    }

    private String dailyClose(LocalDate day) {
        return jdbc.queryForObject("SELECT id FROM finance_daily_closes WHERE business_date = ? AND scope_type = 'bar' AND scope_id = ?",
                String.class, day, bar);
    }

    /** 该申请记入提成台账的行：员工|金额。 */
    private List<String> ledgerRows(String applicationId) {
        return jdbc.queryForList("SELECT user_id || '|' || amount_cent FROM staff_commission_ledger"
                + " WHERE source_type = 'settlement_retro' AND source_id = ?", String.class, applicationId);
    }

    /** 该申请的提成台账行挂出的派驻拨付内部应收应付：员工|方向|所属主体|金额|状态|酒吧。 */
    private List<String> transfers(String applicationId) {
        return jdbc.queryForList("SELECT l.user_id || '|' || i.direction || '|' || i.counterparty_id || '|' || i.amount_cent || '|' || i.status"
                + " || '|' || i.merchant_id FROM ar_ap_items i JOIN staff_commission_ledger l ON l.id = i.source_id"
                + " WHERE i.source_type = 'dispatch_commission_transfer' AND l.source_type = 'settlement_retro' AND l.source_id = ?",
                String.class, applicationId);
    }

    /** EC-R2 一：已批离职复核；applied 为真时一天前已生效（档案离职），否则一小时前生效、留给 applyEmploymentStatus（档案先置在职）。返回复核编号。 */
    private String departure(String user, boolean applied) {
        String review = "c395_departed_" + user;
        jdbc.update("INSERT INTO supervisor_review_decisions(review_id,policy_code,action_type,object_type,object_id,blocked,review_status,required_level,"
                + "evaluated_at,initiated_by) VALUES(?,'fixture','fixture','fixture',?,false,'approved',1,now(),?)", review, review, "usr_c395_cfg_" + s);
        jdbc.update("INSERT INTO staff_employment_status_revisions(review_id,profile_id,user_id,before_status,after_status,reason,initiated_by,effective_at,"
                + "applied_at) SELECT ?,id,user_id,'employed','departed','已批准离职',?,now() - CASE WHEN ? THEN interval '2 days' ELSE interval '1 hour' END,"
                + "CASE WHEN ? THEN now() - interval '1 day' END FROM staff_profiles WHERE user_id=?", review, "usr_c395_cfg_" + s, applied, applied, user);
        jdbc.update("UPDATE staff_profiles SET employment_status = ?, company_id = ? WHERE user_id = ?", applied ? "departed" : "employed", company, user);
        return review;
    }

    /** EC-R2 一：该员工已离职、离职单一天前已定格（发薪主体 company、本综合体）；之后记的追溯扣回整笔记应收（arap_src_rx_）。 */
    private void settledLeaver(String user) {
        String review = departure(user, true);
        jdbc.update("INSERT INTO staff_payroll_statements (id, user_id, month, total_cent, payer_company_id, project_id, statement_kind, origin_event_id,"
                + " closed_at) VALUES (?, ?, to_char(now() - interval '2 days', 'YYYY-MM'), 0, ?, ?, 'termination', ?, now() - interval '1 day')",
                "sps_c395_" + user, user, company, project, review);
    }

    /** sellerB 离职已结算，另加一笔 −10.00 的单，执行后应收 35.00（两单 25.00、10.00）；返回应收原始行编号。 */
    private String leaverReceivable() throws Exception {
        String version = activeVersion();
        commission("c", bar, sellerB, "sales", at(barToday.minusDays(4), 14), barToday.minusDays(4), "settled", 20_000, 2500, "calculated");
        settledLeaver(sellerB);
        markRangeFinal(jdbc, "bar", bar, from, barToday.minusDays(1));
        masterRun(version, from, "离职应收");
        List<String> roots = jdbc.queryForList("SELECT id FROM ar_ap_items WHERE source_type = 'staff_retro_recovery' AND counterparty_id = ?"
                + " AND origin_item_id IS NULL", String.class, sellerB);
        assertThat(roots).hasSize(1);
        return roots.getFirst();
    }

    /** 该员工的离职员工提成追收应收原始行：金额|未收|状态。 */
    private List<String> receivables(String user) {
        return jdbc.queryForList("SELECT amount_cent || '|' || unpaid_amount_cent || '|' || status FROM ar_ap_items WHERE source_type = 'staff_retro_recovery'"
                + " AND counterparty_id = ? AND origin_item_id IS NULL", String.class, user);
    }

    /** 该员工应收的记应收审计条数。 */
    private int booked(String user) {
        return jdbc.queryForObject("SELECT count(*) FROM audit_events e JOIN ar_ap_items i ON i.id = e.business_id"
                + " WHERE e.event_name = 'staff.commission_retro.receivable_booked' AND i.counterparty_id = ?", Integer.class, user);
    }

    /** 应收原始行后面追加的行：编号前缀|金额|已收|未收。 */
    private List<String> chain(String root) {
        return jdbc.queryForList("SELECT left(id, 9) || '|' || amount_cent || '|' || paid_amount_cent || '|' || unpaid_amount_cent FROM ar_ap_items"
                + " WHERE origin_item_id = ?", String.class, root);
    }

    /** 作废冲回行（scrv_）已从应收取消的额。 */
    private long cancelled(String reversal) {
        return jdbc.queryForObject("SELECT COALESCE(SUM(amount_cent), 0) FROM ar_ap_item_sources WHERE source_id = ? AND starts_with(ar_ap_item_id, 'arap_rtx_')",
                Long.class, reversal);
    }

    /** 该笔（单 tag）已执行明细的作废冲回行编号（scrv_＋调整记录编号摘要）。 */
    private String reversalOf(String tag) {
        return "scrv_" + Hashing.idempotencyCode(jdbc.queryForObject("SELECT adjustment_ref FROM settlement_config_retro_items WHERE phase = 'executed'"
                + " AND document_id = ?", String.class, "cm_c395_" + tag + "_" + s));
    }

    private String reversalRef(String tag) {
        return jdbc.queryForObject("SELECT reversal_ref FROM settlement_config_retro_items WHERE phase = 'executed' AND document_id = ?", String.class,
                "cm_c395_" + tag + "_" + s);
    }

    /** 账单 tag 走真实挂异常、处理为作废并冲正。 */
    private void voidBill(String tag) throws Exception {
        String bill = "/api/v1/bar/bills/bill_c395_" + tag + "_" + s;
        mockMvc.perform(post(bill + "/anomaly").with(staffFixture().staff("usr_c395_cash" + tag + "_" + s, "merchant_staff", project, bar, "bar.bill.adjust"))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"reason\":\"客人称整单不是本桌消费\",\"idempotency_key\":\"" + key() + "\"}"))
                .andExpect(status().isOk());
        mockMvc.perform(post(bill + "/anomaly/resolve")
                        .with(staffFixture().staff("usr_c395_sup" + tag + "_" + s, "merchant_staff", project, bar, "bar.bill.anomaly.resolve"))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"resolution\":\"voided_reversed\",\"reason\":\"核实整单记错\",\"idempotency_key\":\"" + key() + "\"}"))
                .andExpect(status().isOk());
    }

    /** 平台财务登记一笔收款。 */
    private ResultActions collect(String item, long cent) throws Exception {
        return mockMvc.perform(post("/api/v1/finance/ar-ap-items/" + item + "/payments").with(arFinance()).contentType(MediaType.APPLICATION_JSON)
                .content("{\"idempotency_key\":\"" + key() + "\",\"amount_cent\":" + cent + ",\"payment_method\":\"bank_transfer\",\"bank_flow_ref\":\"BF-"
                        + s + "\"}"));
    }

    /** EC-R10 二：平台财务转坏账。 */
    private ResultActions badDebt(String item, long cent) throws Exception {
        return mockMvc.perform(post("/api/v1/finance/ar-ap-items/" + item + "/bad-debts").with(arFinance()).contentType(MediaType.APPLICATION_JSON)
                .content("{\"idempotency_key\":\"" + key() + "\",\"amount_cent\":" + cent + ",\"reason\":\"员工失联\",\"evidence_attachment_ids\":[]}"));
    }

    /** EC-R10 三：最高权限撤销转坏账。 */
    private ResultActions revoke(String item, String record) throws Exception {
        return mockMvc.perform(post("/api/v1/finance/ar-ap-items/" + item + "/bad-debts/" + record + "/revoke").with(master())
                .contentType(MediaType.APPLICATION_JSON).content("{\"idempotency_key\":\"" + key() + "\"}"));
    }

    private RequestPostProcessor arFinance() {
        return staffFixture().staff("usr_c395_ar_" + s, "platform_admin", project, null, "finance.ar_ap.manage", "finance.ar_ap.view",
                "finance.payment.register");
    }

    private List<String> notices(String userId) {
        return jdbc.queryForList("SELECT n.body FROM employee_notices n JOIN staff_profiles p ON p.id = n.staff_profile_id"
                + " WHERE p.user_id = ? AND n.title = '追溯调整通知'", String.class, userId);
    }

    private int failures() {
        return jdbc.queryForObject("SELECT count(*) FROM audit_events WHERE event_name = 'settlement.config.retro_application.submit_failed'",
                Integer.class);
    }

    private String upload() throws Exception {
        String body = mockMvc.perform(multipart("/api/v1/evidence/attachments/upload")
                        .file(new MockMultipartFile("file", "contract.pdf", "application/pdf", "%PDF-1.4 c395".getBytes(StandardCharsets.UTF_8)))
                        .param("business_type", "settlement_config_retro_application").with(master()))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        return json.readTree(body).path("data").path("id").asText();
    }

    private static SupervisorReviewApprovalRequest decision(String decision) {
        return new SupervisorReviewApprovalRequest("c395-" + UUID.randomUUID(), "复核", List.of(), null, decision, "核实追溯范围与理由");
    }

    private JsonNode read(ResultActions result) throws Exception {
        return json.readTree(result.andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8));
    }

    private String key() {
        return "c395-" + (++seq) + "-" + s;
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
}
