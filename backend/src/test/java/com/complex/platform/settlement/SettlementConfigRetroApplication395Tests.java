package com.complex.platform.settlement;

// 文件版本：V0.01

import static com.complex.platform.support.DailyCloseFixture.markRangeFinal;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.authentication;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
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
import com.complex.platform.support.StaffRequestFixture;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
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
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.RequestPostProcessor;
import org.springframework.transaction.annotation.Transactional;

/**
 * 第十八批 CR 段第 395 条 395-R1、395-R2（BSM:521「确需追溯适用到生效日之前的，属于例外，必须单独申请、说明追溯范围与理由，经最高权限审批后才可执行，
 * 追溯的范围与影响金额逐笔留痕。」；BSM:576「持授权 U 盘密钥的最高权限本人发起的操作，不需要经过任何审批。」；第十八批裁决 82「申请时系统按新版本逐笔重算、
 * 列出逐笔影响金额；最高权限批准后（本人提交不需审批）自动补记调整、多退少补；原单锁定版本不改，另记追溯记录」；设计第 1 题选项①「员工卡座提成记提成台账」，裁决 82 选该项）：
 * 卡座提成费率版本的追溯适用申请。结算配置页真实请求（蛇形键）与真实授权链，夹具随测试事务回滚。
 *
 * <p>收尾复核修复（控制席自定 85；ENUM:190「非最终快照的数据一律不得进入结算、分红、正式提成计算和对账关账」；ENUM:187「销售提成月份，一律以开台或下单时点
 * 所属的营业日为准」；BSM:1142、BSM:1143 派驻与营销人员的提成由该酒吧按月拨付所属主体）：只收已生效版本（追溯范围已整段过完）；执行前范围内营业日须已标最终；
 * 只重算已结算账单；派驻期内的差额另挂酒吧与所属主体之间的内部应收应付；账单作废冲回已执行的追溯调整。酒吧 60 天前建档（未最终营业日要查），
 * 账单都带开台会话（正常业务有提成的账单都有，开台营业日优先）。</p>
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
    @Autowired private BusinessDayResolver businessDays;
    @Autowired private SupervisorReviewService reviews;
    @Autowired private SettlementConfigScheduledActivationService activation;

    private final ObjectMapper json = new ObjectMapper();
    private final String s = UUID.randomUUID().toString().replace("-", "").substring(0, 10);
    private final String project = "prj_c395_" + s;
    private final String bar = "bar_c395_" + s;
    private final String bar2 = "bar2_c395_" + s;
    private final String sellerA = "usr_c395_a_" + s;
    private final String sellerB = "usr_c395_b_" + s;
    private final String company = "ent_c395_" + s;
    private RequestPostProcessor staff;
    /** 酒吧今天的营业日＝已生效版本的生效起始日期；追溯范围 [from, today − 1]。 */
    private LocalDate barToday;
    private LocalDate from;
    private int seq;

    @BeforeEach
    void seed() {
        jdbc.update("INSERT INTO projects (id, venue_type, name, status, created_at, updated_at)"
                + " VALUES (?, 'complex', '追溯适用综合体', 'active', now(), now())", project);
        for (String id : List.of(bar, bar2)) {
            jdbc.update("INSERT INTO merchants (id, merchant_name, merchant_type, status, project_id, created_at, updated_at)"
                    + " VALUES (?, ?, 'bar', 'active', ?, now() - interval '60 days', now())", id, "追溯适用酒吧" + id, project);
        }
        for (String id : List.of(sellerA, sellerB)) {
            jdbc.update("INSERT INTO access_users (id, username, account_type, organization_id, merchant_id, status, created_at)"
                    + " VALUES (?, ?, 'staff', ?, NULL, 'active', now())", id, id, project);
        }
        staff = new StaffRequestFixture(jdbc).staff("usr_c395_cfg_" + s, "staff", project, null,
                "settlement.config.manage", "settlement.config.view");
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

    /**
     * ① 结算配置管理人员按页面真实请求（蛇形键）对该酒吧销售人员档的已生效版本申请追溯：进最高权限审批（不是普通复核），逐笔列出范围内两笔的影响金额
     * （逐笔金额＝提成基数 × 新费率四舍五入 − 原计提），追溯截止到生效起始日期前一日；审批前不入账、原计提不动；申请页列出可申请的版本与该申请。
     * 修复前没有该入口，断言红。
     */
    @Test
    void staffSubmitsItemizedApplicationIntoTopAuthorityReview() throws Exception {
        String version = activeVersion();
        JsonNode data = read(submit(staff, version, from, "提成比例本月 15 日谈定，约定自当月 1 日起执行")
                .andExpect(status().isOk())).path("data");

        assertThat(data.path("status").asText()).isEqualTo("pending_review");
        assertThat(data.path("retro_from").asText()).isEqualTo(from.toString());
        assertThat(data.path("retro_to").asText()).isEqualTo(barToday.minusDays(1).toString());
        assertThat(data.path("impact_total_cent").asLong()).isEqualTo(2500L);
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

    /**
     * ② 追溯起始日期不早于该版本生效起始日期、指向草案版本、指向待生效版本（追溯范围还没过完，控制席自定 85）都 400 VALIDATION_FAILED，不落申请，
     * 失败按 OpenAPI 声明留痕。修复前待生效版本照收，断言红。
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
        String draft = draft(barToday.plusDays(2), 1800, master());
        submit(staff, draft, from, "草案不能追溯")
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.detail_code").value("VALIDATION_FAILED"));
        assertThat(jdbc.queryForObject("SELECT count(*) FROM settlement_config_retro_applications WHERE config_id IN (?, ?, ?)",
                Integer.class, version, scheduled, draft)).isZero();
        assertThat(failures() - failuresBefore).isEqualTo(3);
        JsonNode overview = read(mockMvc.perform(get(BASE + "/retro-applications").with(staff)).andExpect(status().isOk())).path("data");
        assertThat(overview.path("versions").findValuesAsText("config_id")).contains(version).doesNotContain(scheduled, draft);
    }

    /**
     * ③ 最高权限批准即执行：逐笔差额记各自销售人员的提成台账（少补为正、多退为负，关联追溯申请编号），明细记调整记录编号，原计提行不改。
     * 修复前没有该入口，断言红。
     */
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
        assertThat(jdbc.queryForList("SELECT adjustment_ref FROM settlement_config_retro_items WHERE application_id = ?", String.class, id))
                .hasSize(2).allSatisfy(ref -> assertThat(ref).startsWith("scr_"));
        assertThat(jdbc.queryForObject("SELECT count(*) FROM staff_commission_ledger l JOIN settlement_config_retro_items i"
                + " ON i.adjustment_ref = l.id WHERE i.application_id = ?", Integer.class, id)).isEqualTo(2);
        assertThat(jdbc.queryForObject("SELECT commission_rate_bp || '|' || commission_amount_cent FROM bar_commission_calculations WHERE id = ?",
                String.class, "cm_c395_b_" + s)).isEqualTo("2500|12500");
    }

    /**
     * ④ 最高权限本人提交不进审批、当即执行（BSM:576）；同一版本同一范围再提交一次，已补记的单据不再重复补记（原金额含此前追溯调整）。
     * 修复前没有该入口，断言红。
     */
    @Test
    void masterSelfSubmissionExecutesAtOnceAndNeverPostsTwice() throws Exception {
        String version = activeVersion();
        markRangeFinal(jdbc, "bar", bar, from, barToday.minusDays(1));
        JsonNode first = read(submit(master(), version, from, "最高权限本人按合同起始日追溯")
                .andExpect(status().isOk())).path("data");
        String id = first.path("id").asText();
        assertThat(first.path("status").asText()).isEqualTo("executed");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM supervisor_review_decisions WHERE object_id = ?", Integer.class, id))
                .as("最高权限本人提交不进最高权限复核单").isZero();
        assertThat(ledgerRows(id)).containsExactlyInAnyOrder(sellerA + "|5000", sellerB + "|-2500");

        JsonNode second = read(submit(master(), version, from, "重复提交")
                .andExpect(status().isOk())).path("data");
        assertThat(second.path("status").asText()).isEqualTo("executed");
        assertThat(second.path("items")).isEmpty();
        assertThat(ledgerRows(second.path("id").asText())).isEmpty();
    }

    /** ⑤ 最高权限驳回：申请作废，一笔不入账。修复前没有该入口，断言红。 */
    @Test
    void rejectedApplicationPostsNothing() throws Exception {
        String version = activeVersion();
        String id = read(submit(staff, version, from, "提供方补报价格").andExpect(status().isOk()))
                .path("data").path("id").asText();
        String review = jdbc.queryForObject("SELECT review_id FROM settlement_config_retro_applications WHERE id = ?", String.class, id);

        AmusementBusinessDayTestFixture.master();
        reviews.approve(review, decision("rejected"));

        assertThat(jdbc.queryForObject("SELECT status FROM settlement_config_retro_applications WHERE id = ?", String.class, id))
                .isEqualTo("rejected");
        assertThat(ledgerRows(id)).isEmpty();
    }

    /**
     * ⑥ 项目级版本追溯时，该酒吧自己有更具体的生效配置（商户特例）的单据仍按商户特例、不列入；同项目另一家没有特例的酒吧列入。
     * 修复前没有该入口，断言红。
     */
    @Test
    void moreSpecificMerchantConfigKeepsItsDocumentsOut() throws Exception {
        String projectLevel = projectVersion();
        specialConfig("m", 1500, null, "active", null);

        JsonNode data = read(submit(staff, projectLevel, from, "项目通用费率自当月 1 日起执行")
                .andExpect(status().isOk())).path("data");
        assertThat(data.path("items").findValuesAsText("document_id")).containsExactly("cm_c395_other_" + s);
        assertThat(data.path("items").get(0).path("impact_cent").asLong()).isEqualTo(5_000L);
    }

    /**
     * ⑥b（ENUM:187；BSM:521「已发生的业务一律按当时生效的版本计算」）商户特例的生效起始日期落在追溯范围中间：特例生效之前的单据当时按项目费率，列入；
     * 生效当日及以后的仍按特例，不列入。判生效与单据营业日同一口径（开台营业日优先）。修复前后都绿，防判生效的条件被删（变异核对）。
     */
    @Test
    void specialEffectiveMidRangeSplitsDocuments() throws Exception {
        String projectLevel = projectVersion();
        specialConfig("mid", 1500, barToday.minusDays(2), "active", null);

        JsonNode data = read(submit(staff, projectLevel, from, "项目通用费率自当月 1 日起执行").andExpect(status().isOk())).path("data");
        assertThat(data.path("items").findValuesAsText("document_id"))
                .containsExactlyInAnyOrder("cm_c395_a_" + s, "cm_c395_other_" + s);
    }

    /**
     * ⑥c（BSM:521「已发生的业务一律按当时生效的版本计算」）商户特例在追溯范围内生效、之后被同范围新版本替换（旧行转为停用留库）：旧特例管的营业日
     * 当时仍按旧特例，不列入；新特例生效后的也不列入。修复前只认现生效行，旧特例管的单据被按项目费率重算，断言红。
     */
    @Test
    void replacedSpecialStillKeepsItsDaysOut() throws Exception {
        String projectLevel = projectVersion();
        specialConfig("old", 1800, from.minusDays(30), "inactive", at(barToday.minusDays(2), 11));
        specialConfig("new", 1900, barToday.minusDays(2), "active", null);

        JsonNode data = read(submit(staff, projectLevel, from, "项目通用费率自当月 1 日起执行").andExpect(status().isOk())).path("data");
        assertThat(data.path("items").findValuesAsText("document_id")).containsExactly("cm_c395_other_" + s);
    }

    /**
     * ⑦（ENUM:187「营业日从当日上午 10:00 起算，至次日上午 10:00 止」「销售提成月份，一律以开台或下单时点所属的营业日为准，不按自然日切分」；
     * ENUM:190）追溯范围两端按酒吧营业日、开台营业日优先：起始日凌晨 02:00 下单（前一晚开台）、起始日 11:00 下单但前一晚开台、前一营业日 14:00 的
     * 都不列入；起始日 14:00 的列入；生效日当日 02:00 下单（属前一营业日，没有开台会话按下单时点）的列入；范围内还没结算的账单不列入。
     * 修复前未结算账单照列，断言红；营业日换自然日、删范围精筛变异都红。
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
     * ⑧（ENUM:190「非最终快照的数据一律不得进入结算、分红、正式提成计算和对账关账」；控制席自定 85）范围内有营业日的「当日订单与核销记录」「当日退款与冲正记录」
     * 未标最终：最高权限本人提交与最高权限批准都 409 COMMISSION_DATA_NOT_FINAL（列出营业日）、不入账，申请仍待审。修复前当即执行，断言红。
     */
    @Test
    void notFinalDaysBlockExecutionOnSubmitAndApproval() throws Exception {
        String version = activeVersion();
        LocalDate missing = barToday.minusDays(3);
        markRangeFinal(jdbc, "bar", bar, from, missing.minusDays(1));
        markRangeFinal(jdbc, "bar", bar, missing.plusDays(1), barToday.minusDays(1));

        submit(master(), version, from, "最高权限本人按合同起始日追溯")
                .andExpect(status().isConflict()).andExpect(jsonPath("$.detail_code").value("COMMISSION_DATA_NOT_FINAL"))
                .andExpect(jsonPath("$.message").value(org.hamcrest.Matchers.containsString(missing.toString())));
        assertThat(jdbc.queryForObject("SELECT count(*) FROM staff_commission_ledger WHERE source_type = 'settlement_retro' AND user_id IN (?, ?)",
                Integer.class, sellerA, sellerB)).isZero();

        String id = read(submit(staff, version, from, "提成比例自当月 1 日起执行").andExpect(status().isOk())).path("data").path("id").asText();
        String review = jdbc.queryForObject("SELECT review_id FROM settlement_config_retro_applications WHERE id = ?", String.class, id);
        AmusementBusinessDayTestFixture.master();
        assertThatThrownBy(() -> reviews.approve(review, decision("approved")))
                .isInstanceOfSatisfying(ApiException.class, error -> assertThat(error.code()).isEqualTo("COMMISSION_DATA_NOT_FINAL"));
        assertThat(jdbc.queryForObject("SELECT status FROM settlement_config_retro_applications WHERE id = ?", String.class, id))
                .isEqualTo("pending_review");
        assertThat(ledgerRows(id)).isEmpty();
    }

    /**
     * ⑨（BSM:1142、BSM:1143「除此之外的一切费用一律由使用方酒吧承担——包括但不限于该人员在该酒吧促成订单产生的提成」；第十八批裁决 82「多退少补」）
     * 派驻人员的追溯差额：员工照记提成台账（由所属主体随工资发放或扣回），酒吧与所属主体之间按差额另挂内部应收应付——少补记酒吧应付、多退记应收，
     * 金额取绝对值、关联追溯申请编号。修复前只记提成台账，断言红。
     * 派驻在期按计提营业日判（第十八批裁决 46）：派驻止日当晚次日凌晨 02:00 的计提仍挂，止日之后、起日之前的不挂；
     * 删派驻起日、删派驻止日、计提营业日换自然日三种变异都红。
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

        String id = read(submit(master(), version, from, "最高权限本人按合同起始日追溯").andExpect(status().isOk())).path("data").path("id").asText();

        assertThat(transfers(id)).containsExactlyInAnyOrder(
                sellerA + "|payable|" + company + "|5000|pending_payment|" + bar,
                sellerB + "|receivable|" + company + "|2500|pending_collection|" + bar,
                ended + "|payable|" + company + "|5000|pending_payment|" + bar);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM ar_ap_item_sources WHERE source_type = 'settlement_config_retro_application'"
                + " AND source_id = ?", Integer.class, id)).isEqualTo(3);
    }

    /**
     * ⑩（BSM:521「重新月结……一律由实际发生的业务事件触发——如冲账、客人退款……」；第十七批操作员裁决补充第 1 条「作废时……冲回已发积分、成长值和提成」；
     * 第十八批裁决 82）追溯执行后账单作废并冲正：该单已执行的追溯调整一并冲回——提成台账补记反向追溯调整行，派驻期内挂的拨付同步追加反向内部应收应付。
     * 主管按页面真实请求处置异常。修复前追溯差额留在台账照发，断言红。
     */
    @Test
    void voidedBillReversesExecutedRetroAdjustment() throws Exception {
        String version = activeVersion();
        dispatch(sellerA);
        markRangeFinal(jdbc, "bar", bar, from, barToday.minusDays(1));
        String id = read(submit(master(), version, from, "最高权限本人按合同起始日追溯").andExpect(status().isOk())).path("data").path("id").asText();

        StaffRequestFixture fixture = new StaffRequestFixture(jdbc);
        String bill = "/api/v1/bar/bills/bill_c395_a_" + s;
        mockMvc.perform(post(bill + "/anomaly").with(fixture.staff("usr_c395_cash_" + s, "merchant_staff", project, bar, "bar.bill.adjust"))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"reason\":\"客人称整单不是本桌消费\",\"idempotency_key\":\"c395-ra-" + s + "\"}"))
                .andExpect(status().isOk());
        mockMvc.perform(post(bill + "/anomaly/resolve")
                        .with(fixture.staff("usr_c395_sup_" + s, "merchant_staff", project, bar, "bar.bill.anomaly.resolve"))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"resolution\":\"voided_reversed\",\"reason\":\"核实整单记错\",\"idempotency_key\":\"c395-rv-" + s + "\"}"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.payment_status").value("void"));

        assertThat(ledgerRows(id)).containsExactlyInAnyOrder(sellerA + "|5000", sellerA + "|-5000", sellerB + "|-2500");
        assertThat(transfers(id)).containsExactlyInAnyOrder(
                sellerA + "|payable|" + company + "|5000|pending_payment|" + bar,
                sellerA + "|receivable|" + company + "|5000|pending_collection|" + bar);
    }

    /**
     * ⑪（第十八批裁决 82「最高权限批准后……自动补记调整、多退少补」；BSM:521「追溯的范围与影响金额逐笔留痕」）待审期间所申请的版本被同范围新版本替换
     * （新草案复核后到日转正，旧行转停用）：批准后仍按申请的那个版本逐笔重算入账、逐笔明细照留；对已停用的版本新提交照旧 400。
     * 修复前批准以 0 笔执行、显示已执行、提交时的明细被删，断言红。
     */
    @Test
    void approvalStillAppliesVersionReplacedWhilePending() throws Exception {
        String version = activeVersion();
        markRangeFinal(jdbc, "bar", bar, from, barToday.minusDays(1));
        String id = read(submit(staff, version, from, "提成比例自当月 1 日起执行").andExpect(status().isOk())).path("data").path("id").asText();
        String review = jdbc.queryForObject("SELECT review_id FROM settlement_config_retro_applications WHERE id = ?", String.class, id);

        String next = draft(barToday.plusDays(1), 1800, master());
        mockMvc.perform(post(BASE + "/commission_rate/" + next + "/activate").with(master())).andExpect(status().isOk());
        activation.activateDue(Instant.now().plus(2, ChronoUnit.DAYS));
        assertThat(jdbc.queryForList("SELECT id || '|' || status FROM bar_commission_rate_configs WHERE id IN (?, ?)", String.class, version, next))
                .containsExactlyInAnyOrder(version + "|inactive", next + "|active");

        AmusementBusinessDayTestFixture.master();
        reviews.approve(review, decision("approved"));

        assertThat(jdbc.queryForObject("SELECT status || '|' || impact_total_cent FROM settlement_config_retro_applications WHERE id = ?",
                String.class, id)).isEqualTo("executed|2500");
        assertThat(ledgerRows(id)).containsExactlyInAnyOrder(sellerA + "|5000", sellerB + "|-2500");
        assertThat(jdbc.queryForList("SELECT adjustment_ref FROM settlement_config_retro_items WHERE application_id = ?", String.class, id))
                .hasSize(2).allSatisfy(ref -> assertThat(ref).startsWith("scr_"));
        submit(staff, version, from, "已停用的版本不能再申请")
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.detail_code").value("VALIDATION_FAILED"));
    }

    /**
     * ⑫（契约 settlementConfigSubmitRetroApplication「缺 settlement.config.manage 403 PERMISSION_DENIED；商户账号与外包供应商 403 PLATFORM_SCOPE_REQUIRED」，
     * settlementConfigListRetroApplications 同句、权限码为 settlement.config.view）
     * 两个接口都核权限码与平台域：挂商户的账号两码都有也 403 PLATFORM_SCOPE_REQUIRED；平台侧只有查看码的不能提交、只有管理码的不能查看，
     * 都 403 PERMISSION_DENIED，不落申请。删任一处权限闸或平台域闸变异都红。
     */
    @Test
    void retroApplicationsRequirePermissionAndPlatformScope() throws Exception {
        String version = activeVersion();
        StaffRequestFixture fixture = new StaffRequestFixture(jdbc);
        RequestPostProcessor merchant = fixture.staff("usr_c395_mer_" + s, "merchant_staff", project, bar,
                "settlement.config.manage", "settlement.config.view");
        RequestPostProcessor viewOnly = fixture.staff("usr_c395_view_" + s, "staff", project, null, "settlement.config.view");
        RequestPostProcessor manageOnly = fixture.staff("usr_c395_mng_" + s, "staff", project, null, "settlement.config.manage");

        submit(merchant, version, from, "商户账号不能申请")
                .andExpect(status().isForbidden()).andExpect(jsonPath("$.detail_code").value("PLATFORM_SCOPE_REQUIRED"));
        mockMvc.perform(get(BASE + "/retro-applications").with(merchant))
                .andExpect(status().isForbidden()).andExpect(jsonPath("$.detail_code").value("PLATFORM_SCOPE_REQUIRED"));
        submit(viewOnly, version, from, "只有查看权限不能申请")
                .andExpect(status().isForbidden()).andExpect(jsonPath("$.detail_code").value("PERMISSION_DENIED"));
        mockMvc.perform(get(BASE + "/retro-applications").with(manageOnly))
                .andExpect(status().isForbidden()).andExpect(jsonPath("$.detail_code").value("PERMISSION_DENIED"));
        assertThat(jdbc.queryForObject("SELECT count(*) FROM settlement_config_retro_applications WHERE config_id = ?", Integer.class, version))
                .isZero();
    }

    // ---------- helpers ----------

    /** 该酒吧销售人员档的已生效版本（2000 万分比，生效起始日期＝今天的营业日）。 */
    private String activeVersion() {
        String id = "bcrc_c395_v_" + s;
        jdbc.update("INSERT INTO bar_commission_rate_configs (id, project_id, merchant_id, role_type, rate_bp, effective_from, status, is_draft)"
                + " VALUES (?, ?, ?, 'sales', 2000, ?, 'active', FALSE)", id, project, bar, barToday);
        return id;
    }

    /** 该项目销售人员档的已生效项目级版本（2000 万分比，生效起始日期＝今天的营业日）。 */
    private String projectVersion() {
        String id = "bcrc_c395_p_" + s;
        jdbc.update("INSERT INTO bar_commission_rate_configs (id, project_id, merchant_id, role_type, rate_bp, effective_from, status, is_draft)"
                + " VALUES (?, ?, NULL, 'sales', 2000, ?, 'active', FALSE)", id, project, barToday);
        return id;
    }

    /** 酒吧 bar 的销售人员档商户特例；停用的（被同范围新版本替换或下线）记停用时刻 inactivatedAt。 */
    private void specialConfig(String tag, int rateBp, LocalDate effectiveFrom, String status, String inactivatedAt) {
        jdbc.update("INSERT INTO bar_commission_rate_configs (id, project_id, merchant_id, role_type, rate_bp, effective_from, status, is_draft,"
                + " updated_at) VALUES (?, ?, ?, 'sales', ?, ?, ?, FALSE, COALESCE(?::timestamptz, now()))",
                "bcrc_c395_" + tag + "_" + s, project, bar, rateBp, effectiveFrom, status, inactivatedAt);
    }

    /** 最高权限本人起草、本人复核批准的该酒吧销售人员档版本（待生效）。 */
    private String scheduledVersion(LocalDate effectiveFrom) throws Exception {
        String draft = draft(effectiveFrom, 2000, master());
        mockMvc.perform(post(BASE + "/commission_rate/" + draft + "/activate").with(master())).andExpect(status().isOk());
        assertThat(jdbc.queryForObject("SELECT status || '|' || is_draft FROM bar_commission_rate_configs WHERE id = ?", String.class, draft))
                .isEqualTo("scheduled|false");
        return draft;
    }

    private String draft(LocalDate effectiveFrom, int rateBp, RequestPostProcessor who) throws Exception {
        mockMvc.perform(post(BASE + "/commission-rate").with(who).contentType(MediaType.APPLICATION_JSON).content("""
                {"idempotency_key": "%s", "project_id": "%s", "merchant_id": "%s", "role_type": "sales", "rate_bp": %d,
                 "effective_from": "%s"}""".formatted(key(), project, bar, rateBp, effectiveFrom))).andExpect(status().isOk());
        return jdbc.queryForObject("SELECT id FROM bar_commission_rate_configs WHERE project_id = ? AND merchant_id = ?"
                + " AND is_draft = TRUE AND status = 'active'", String.class, project, bar);
    }

    private ResultActions submit(RequestPostProcessor who, String configId, LocalDate retroFrom, String reason) throws Exception {
        return mockMvc.perform(post(BASE + "/retro-applications").with(who).contentType(MediaType.APPLICATION_JSON).content("""
                {"idempotency_key": "%s", "config_type": "commission_rate", "config_id": "%s", "retro_from": "%s", "reason": "%s"}"""
                .formatted(key(), configId, retroFrom, reason)));
    }

    /** 北京时间 day 当日 hour 点。 */
    private static String at(LocalDate day, int hour) {
        return day + "T%02d:00:00+08:00".formatted(hour);
    }

    /**
     * 酒吧账单及其提成计提：orderedAt 下单（计提同刻）；sessionDay 非空时订单落单锁定了该营业日开台的会话；settlement 为账单结算状态；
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
                    + " VALUES (?, ?, ?, ?, ?, 'closed', now(), now(), now())", session, barId, barId, sessionDay, table);
            jdbc.update("INSERT INTO bar_order_service_sources (order_id, session_id, table_id, project_id, merchant_id, business_date)"
                    + " VALUES (?, ?, ?, ?, ?, ?)", order, session, table, project, barId, sessionDay);
        }
        jdbc.update("INSERT INTO bar_commission_calculations (id, bill_id, sales_staff_id, sales_role_type, commission_base_cent,"
                + " commission_rate_bp, commission_amount_cent, status, created_at) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?::timestamptz)",
                "cm_c395_" + tag + "_" + s, bill, seller, role, base, rateBp,
                com.complex.platform.common.money.MoneyRounding.bpsOf(base, rateBp), status, orderedAt);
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

    private int failures() {
        return jdbc.queryForObject("SELECT count(*) FROM audit_events WHERE event_name = 'settlement.config.retro_application.submit_failed'",
                Integer.class);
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
