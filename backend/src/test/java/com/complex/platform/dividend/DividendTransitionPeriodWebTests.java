package com.complex.platform.dividend;

// 文件版本：V0.01

import static com.complex.platform.support.DailyCloseFixture.markRangeFinal;
import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.complex.platform.common.BusinessDayResolver;
import com.complex.platform.support.EntityTaxFixture;
import com.complex.platform.support.WebLoginFixture;
import com.jayway.jsonpath.JsonPath;
import java.nio.charset.StandardCharsets;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.time.YearMonth;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.RequestPostProcessor;
import org.springframework.transaction.annotation.Transactional;

/**
 * 第十八批 DS 段第 624 条 624-R1（看-14 操作员原话「允许任意日期改，系统需要出一张过渡期单补期。」；BSM:1778「分红周期一律取月及月的整数倍粒度（如月、季、半年、年），
 * 不使用周粒度；分红按所配周期一期一分配」；BSM:521「已发生的业务一律按当时生效的版本计算」；BSM:1776「修改不能追溯已经确认或发放的分红」；第十八批裁决 44「只加
 * 「发放付账日」配置，期间切分与出单方式不变」）：改分红周期可在任意日生效，留下的过渡期由财务用过渡期标签照常手动出一张过渡期单，整期按期末日当时生效的版本算；
 * 与过渡期重叠的常规标签出单或登记暂不分红时，原因直接给出过渡期标签。
 *
 * <p>prod 档真实网页登录（浏览器设备编号 Cookie），最高权限走 USB 签名破窗登录，都经真实授权链与真实接口（蛇形键）。夹具随测试事务回滚：酒吧 2025-12-01 建档，经营主体
 * 各月有已生效税费登记（EntityTaxFixture，出厂代扣税率版本舍入填直接舍去）；方案版本由 SQL 直插（平台 80%、个人主理人 20%、周期上下限月～年）。</p>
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
class DividendTransitionPeriodWebTests {

    private static final String DIVIDENDS = "/api/v1/finance/dividends";

    @DynamicPropertySource
    static void masterPublicKey(DynamicPropertyRegistry registry) {
        WebLoginFixture.masterPublicKey(registry);
    }

    @Autowired private MockMvc mockMvc;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private BusinessDayResolver businessDays;

    private final String s = String.valueOf(System.nanoTime());
    private final String project = "dtp_p_" + s;
    private final String bar = "dtp_bar_" + s;
    private final String v1 = "divp_dtp_v1_" + s;
    private final String v2 = "divp_dtp_v2_" + s;
    private RequestPostProcessor finance;
    private WebLoginFixture web;

    @BeforeEach
    void seed() throws Exception {
        jdbc.update("INSERT INTO projects(id,venue_type,name,status,created_at,updated_at)"
                + " VALUES(?,'complex','分红过渡期综合体','active',TIMESTAMPTZ '2025-11-01 00:00:00+08',now())", project);
        jdbc.update("INSERT INTO merchants(id,merchant_name,merchant_type,status,project_id,created_at,updated_at)"
                + " VALUES(?,?,'bar','active',?,?,now())", bar, "分红过渡期酒吧" + s, project, Timestamp.from(Instant.parse("2025-11-30T16:00:00Z")));
        EntityTaxFixture.taxDeclaredForAllMonths(jdbc, bar);
        web = new WebLoginFixture(mockMvc, jdbc);
        finance = web.staff("usr_dtp_fin_" + s, "platform_admin", project, null, "finance.dividend.manage", "finance.dividend.view");
    }

    /**
     * ① 最高权限本人在季度方案上提交月度新版本，生效起始日取商户营业日次日起第一个落在季度第 2 或第 3 个月的 15 日：200，方案列表里该版本写明过渡期标签——落在季度
     * 第 2 个月为该季首月一个月，落在第 3 个月为该季首两个月。修复前改周期须为共同期初（400「共同的期初」）：断言红。
     */
    @Test
    void periodTypeChangeOnAnyDayIsAcceptedAndListsTransitionLabel() throws Exception {
        version(v1, "2000-01-01", "quarterly", "ticket");
        LocalDate from = day15OnOrAfter(businessDays.merchantBusinessDate(null, bar, Instant.now()).plusDays(1));
        String expected = YearMonth.of(from.getYear(), (from.getMonthValue() - 1) / 3 * 3 + 1) + "~" + YearMonth.from(from).minusMonths(1);

        String id = JsonPath.read(mockMvc.perform(put(DIVIDENDS + "/plans/" + v1).with(web.master()).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"idempotency_key\":\"dtp-1-" + s + "\",\"period_type\":\"monthly\",\"payout_pay_slot\":1,\"status\":\"active\","
                                + "\"effective_from\":\"" + from + "\",\"reason\":\"改为按月分红\"}"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.period_type").value("monthly"))
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8), "$.data.id");
        List<Object> labels = JsonPath.read(mockMvc.perform(get(DIVIDENDS + "/plans").param("merchant_id", bar).with(finance))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8),
                "$.data[?(@.id == '" + id + "')].transition_period_label");
        assertThat(labels).containsExactly(expected);
    }

    /**
     * ② 季度方案 V1（自 2000-01-01）改月度 V2（自 2026-02-15），1、2、3 月各有一张已确认分账单的单店门票直付 1,000.01、2,000.02、3,000.03 元：
     * 「2026-Q1」「2026-01」都跳过，原因给出过渡期标签 2026-01~2026-01；按「2026-01~2026-01」出一张过渡期单（V1，1 月 1 日～31 日，收入 100,001 分），2 月、3 月
     * 各按月出单（V2）；三张收入合计 600,006 分不重不漏。登记「2026-01」暂不分红 400，原因同样给出过渡期标签。修复前「2026-Q1」原因是「月度方案…按月份标签」：断言红。
     */
    @Test
    void quarterlyToMonthlyTransitionStatementCoversJanuaryOnce() throws Exception {
        version(v1, "2000-01-01", "quarterly", "ticket");
        version(v2, "2026-02-15", "monthly", "ticket");
        long[] cents = {100_001L, 200_002L, 300_003L};
        for (int i = 0; i < cents.length; i++) {
            LocalDate start = LocalDate.of(2026, i + 1, 1);
            String bill = "sb_dtp_" + i + "_" + s;
            jdbc.update("INSERT INTO settlement_bills (id, project_id, period_start, period_end, status, created_at, updated_at)"
                    + " VALUES (?, ?, ?, ?, 'confirmed', now(), now())", bill, project, start, start.withDayOfMonth(start.lengthOfMonth()));
            jdbc.update("INSERT INTO settlement_items (id, bill_id, merchant_id, distribution_method, calculated_amount_cent, final_amount_cent,"
                    + " status) VALUES (?, ?, ?, 'exclusive_full', ?, ?, 'draft')", "si_dtp_" + i + "_" + s, bill, bar, cents[i], cents[i]);
        }
        markRangeFinal(jdbc, "bar", bar, LocalDate.of(2026, 1, 1), LocalDate.of(2026, 3, 31));

        skippedWithTransition("2026-Q1", "q1", "2026-01~2026-01");
        skippedWithTransition("2026-01", "m1", "2026-01~2026-01");
        long jan = issued("2026-01~2026-01", "t1", v1, "2026-01-01", "2026-01-31", 100_001L, 20_000L, 4_000L);
        long feb = issued("2026-02", "m2", v2, "2026-02-01", "2026-02-28", 200_002L, 40_000L, 8_000L);
        long mar = issued("2026-03", "m3", v2, "2026-03-01", "2026-03-31", 300_003L, 60_001L, 12_000L);
        assertThat(jan + feb + mar).isEqualTo(600_006L);

        mockMvc.perform(post(DIVIDENDS + "/holds").with(finance).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"idempotency_key\":\"dtp-h-" + s + "\",\"merchant_id\":\"" + bar + "\",\"period_label\":\"2026-01\","
                                + "\"hold_type\":\"skip\",\"reason\":\"主理人申请本期暂不分红\",\"negotiation_result\":\"双方协商一致\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.detail_code").value("VALIDATION_FAILED"))
                .andExpect(jsonPath("$.message").value(containsString("2026-01~2026-01")));
    }

    /**
     * ③ 季度方案 V1 改年度 V2（自 2026-07-01）：「2026」「2026-Q3」都跳过，原因给出过渡期标签 2026-07~2026-12；按「2026-07~2026-12」出单用 V2（期末日当时生效的版本），
     * 「2026-Q2」照常按 V1 出单。修复前「2026」按年度方案往下判闸门，跳过原因不含过渡期标签：断言红。
     */
    @Test
    void quarterlyToAnnualTransitionCoversJulyToDecember() throws Exception {
        version(v1, "2000-01-01", "quarterly", "bar");
        version(v2, "2026-07-01", "annual", "bar");
        markRangeFinal(jdbc, "bar", bar, LocalDate.of(2026, 4, 1), LocalDate.of(2026, 12, 31));

        skippedWithTransition("2026", "y", "2026-07~2026-12");
        skippedWithTransition("2026-Q3", "q3", "2026-07~2026-12");
        compute("2026-07~2026-12", "t").andExpect(status().isOk())
                .andExpect(jsonPath("$.data.skipped.length()").value(0))
                .andExpect(jsonPath("$.data.computed[0].plan_id").value(v2))
                .andExpect(jsonPath("$.data.computed[0].period_start").value("2026-07-01"))
                .andExpect(jsonPath("$.data.computed[0].period_end").value("2026-12-31"));
        compute("2026-Q2", "q2").andExpect(status().isOk())
                .andExpect(jsonPath("$.data.skipped.length()").value(0))
                .andExpect(jsonPath("$.data.computed[0].plan_id").value(v1));
    }

    // ---------- helpers ----------

    /** 已批准版本夹具（平台 80%、上下限 50%～90%、周期上下限月～年、个人主理人、第一个付账日）。 */
    private void version(String id, String effectiveFrom, String periodType, String revenueDomains) {
        jdbc.update("INSERT INTO dividend_plans (id, merchant_id, principal_user_id, platform_share_bps, period_type, revenue_domains,"
                + " include_inventory_cost, status, payout_pay_slot, effective_from, reason, period_min_months, period_max_months,"
                + " platform_share_min_bps, platform_share_max_bps, principal_type)"
                + " VALUES (?, ?, 'usr_dtp_principal', 8000, ?, ?, TRUE, 'active', 1, ?::date, '工商登记持股比例', 1, 12, 5000, 9000, 'individual')",
                id, bar, periodType, revenueDomains, effectiveFrom);
    }

    /** from 当天或之后第一个落在季度第 2 或第 3 个月的 15 日。 */
    private static LocalDate day15OnOrAfter(LocalDate from) {
        LocalDate day = from.getDayOfMonth() <= 15 ? from.withDayOfMonth(15) : from.withDayOfMonth(15).plusMonths(1);
        while (day.getMonthValue() % 3 == 1) {
            day = day.plusMonths(1);
        }
        return day;
    }

    private void skippedWithTransition(String label, String tag, String transition) throws Exception {
        compute(label, tag).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.computed.length()").value(0))
                .andExpect(jsonPath("$.data.skipped[0].merchant_id").value(bar))
                .andExpect(jsonPath("$.data.skipped[0].reason").value(containsString(transition)));
    }

    /** 出一张正式单并逐项断言，返回收入（分）。 */
    private long issued(String label, String tag, String planId, String start, String end, long revenue, long principalGross, long tax)
            throws Exception {
        compute(label, tag).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.skipped.length()").value(0))
                .andExpect(jsonPath("$.data.computed[0].plan_id").value(planId))
                .andExpect(jsonPath("$.data.computed[0].period_label").value(label))
                .andExpect(jsonPath("$.data.computed[0].period_start").value(start))
                .andExpect(jsonPath("$.data.computed[0].period_end").value(end))
                .andExpect(jsonPath("$.data.computed[0].revenue_cent").value(revenue))
                .andExpect(jsonPath("$.data.computed[0].distributable_cent").value(revenue))
                .andExpect(jsonPath("$.data.computed[0].principal_gross_cent").value(principalGross))
                .andExpect(jsonPath("$.data.computed[0].tax_cent").value(tax));
        return revenue;
    }

    /** 分红页期间作业「正式单」的真实请求形状（蛇形键）。 */
    private ResultActions compute(String label, String tag) throws Exception {
        return mockMvc.perform(post(DIVIDENDS + "/statements/compute").with(finance).contentType(MediaType.APPLICATION_JSON)
                .content("{\"idempotency_key\":\"dtp-c-" + tag + "-" + s + "\",\"period_label\":\"" + label + "\",\"kind\":\"official\","
                        + "\"merchant_id\":\"" + bar + "\"}"));
    }
}
