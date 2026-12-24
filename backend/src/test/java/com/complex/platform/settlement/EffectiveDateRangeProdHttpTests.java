package com.complex.platform.settlement;

// 文件版本：V0.01

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import com.complex.platform.support.InternalPayDayFixtures;
import com.complex.platform.support.WebLoginFixture;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.util.ArrayList;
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
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.RequestPostProcessor;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * 第 1139 条（PGM:743「切换日期由后台配置（业务参数，按综合体统一可配，须同时配置上下限）」；BSM:521）：
 * 结算规则生效日期范围的维护（1139-R1），与各填生效起始日期的口按它核（1139-R2、1139-R3）。
 *
 * <p>prod 档真实网页登录、真实授权链、蛇形键。「今天」一律从营业日接口取。夹具与范围随测试事务回滚，不影响别的类；预期失败的请求放进保存点发。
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
class EffectiveDateRangeProdHttpTests {

    private static final String BASE = "/api/v1/settlement/config";
    private static final String PAY_DAYS = "/api/v1/settlement/internal-pay-days/rules";
    private static final String TYPE = "effective_date_range";
    private static final String MANAGE = "settlement.config.manage";

    @DynamicPropertySource
    static void masterPublicKey(DynamicPropertyRegistry registry) {
        WebLoginFixture.masterPublicKey(registry);
    }

    @Autowired private MockMvc mockMvc;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private PlatformTransactionManager transactions;

    private final ObjectMapper json = new ObjectMapper();
    private final String s = String.valueOf(System.nanoTime());
    private final String a = "edr_a_" + s;
    private final String b = "edr_b_" + s;
    private final String bar = "edr_bar_" + s;
    private WebLoginFixture web;
    private RequestPostProcessor financeA;
    private RequestPostProcessor secondA;
    private RequestPostProcessor financeB;
    private RequestPostProcessor wide;
    private LocalDate today;
    private int seq;

    @BeforeEach
    void seed() throws Exception {
        web = new WebLoginFixture(mockMvc, jdbc);
        for (String id : List.of(a, b)) {
            jdbc.update("INSERT INTO projects (id, venue_type, name, status, created_at, updated_at) VALUES (?, 'complex', ?, 'active', now(), now())",
                    id, (id.equals(a) ? "生效日期甲综合体" : "生效日期乙综合体") + s);
        }
        jdbc.update("INSERT INTO merchants (id, merchant_name, merchant_type, status, project_id, created_at, updated_at)"
                + " VALUES (?, ?, 'bar', 'active', ?, now(), now())", bar, "生效日期酒吧" + s, a);
        financeA = finance("a1", a, false);
        secondA = finance("a2", a, false);
        financeB = finance("b1", b, false);
        wide = finance("w1", a, true);
        today = businessDay(financeA, "?project_id=" + a);
    }

    // ───────── 1139-R1 维护 ─────────

    /**
     * 甲给本综合体起草最早 0 天、最晚 60 天：没批准前总览没有；自己不能转正，换乙转正后总览可见；改成 0～30 天，旧版本下线留库；
     * 填明天起用的批准后今天仍按 0～30 天。修前没有这个接口：第一次保存即红。
     */
    @Test
    void rangeIsVersionedAndApprovedByAnotherPerson() throws Exception {
        data(saveRange(financeA, a, 0, 60, today));
        JsonNode draft = rangeDraft(financeA, "a1");
        assertThat(draft.path("summary").asText()).contains("生效日期甲综合体" + s, "最早今天后 0 天", "最晚今天后 60 天");
        assertThat(ranges(financeA)).isEmpty();
        assertRefused(isolated(() -> activate(financeA, TYPE, draft.path("id").asText())), 403, "SELF_ACTIVATION_FORBIDDEN");
        data(activate(secondA, TYPE, draft.path("id").asText()));
        assertThat(ranges(financeA)).containsExactly(a + "|生效日期甲综合体" + s + "|0|60|" + today);

        data(saveRange(financeA, a, 0, 30, today));
        data(activate(secondA, TYPE, rangeDraft(financeA, "a1").path("id").asText()));
        assertThat(ranges(financeA)).containsExactly(a + "|生效日期甲综合体" + s + "|0|30|" + today);
        assertThat(versions(a)).containsExactlyInAnyOrder("60|inactive", "30|active");

        data(saveRange(financeA, a, 0, 10, today.plusDays(1)));
        data(activate(secondA, TYPE, rangeDraft(financeA, "a1").path("id").asText()));
        assertThat(ranges(financeA)).containsExactly(a + "|生效日期甲综合体" + s + "|0|30|" + today);
        assertThat(versions(a)).containsExactlyInAnyOrder("60|inactive", "30|active", "10|scheduled");
    }

    /** 最早大于最晚、负数、缺一个、不带综合体、起用日早于今天，都 400；最高权限替不存在的综合体存 400。 */
    @Test
    void invalidRangesAreRefused() throws Exception {
        assertRefused(isolated(() -> saveRange(financeA, a, 31, 30, today)), 400, "VALIDATION_FAILED");
        assertRefused(isolated(() -> saveRange(financeA, a, -1, 30, today)), 400, "VALIDATION_FAILED");
        assertRefused(isolated(() -> saveRange(financeA, a, null, 30, today)), 400, "VALIDATION_FAILED");
        assertRefused(isolated(() -> saveRange(financeA, a, 0, null, today)), 400, "VALIDATION_FAILED");
        assertRefused(isolated(() -> saveRange(financeA, a, 0, 30, today.minusDays(1))), 400, "VALIDATION_FAILED");
        assertRefused(isolated(() -> saveRange(financeA, null, 0, 30, today)), 400, "VALIDATION_FAILED");
        RequestPostProcessor master = web.master();
        assertRefused(isolated(() -> saveRange(master, "edr_none_" + s, 0, 30, today)), 400, "VALIDATION_FAILED");
        assertThat(versions(a)).isEmpty();
    }

    /**
     * 只管甲综合体的替乙综合体存 403 且留失败痕、转正 403；总览里也看不到乙的范围。起草人能撤自己的草案；最高权限提交当场生效，
     * 他的总览两家都有。
     */
    @Test
    void onlyPeopleWhoReachTheProjectMaintainItsRange() throws Exception {
        assertRefused(isolated(() -> saveRange(financeA, b, 0, 60, today)), 403, "CROSS_PROJECT_FORBIDDEN");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM audit_events WHERE event_name = 'settlement.config.effective_date_range.update_failed'"
                + " AND actor_id = ?", Integer.class, user("a1"))).isEqualTo(1);
        data(saveRange(financeB, b, 0, 60, today));
        String draft = rangeDraft(financeB, "b1").path("id").asText();
        assertRefused(isolated(() -> activate(secondA, TYPE, draft)), 403, "CROSS_PROJECT_FORBIDDEN");
        data(postJson(financeB, BASE + "/" + TYPE + "/" + draft + "/withdraw", "{\"idempotency_key\": \"%s\"}".formatted(key())));
        assertThat(versions(b)).containsExactly("60|inactive");

        RequestPostProcessor master = web.master();
        data(saveRange(master, b, 5, 45, today));
        data(saveRange(master, a, 0, 60, today));
        assertThat(ranges(financeA)).containsExactly(a + "|生效日期甲综合体" + s + "|0|60|" + today);
        assertThat(ranges(master)).contains(a + "|生效日期甲综合体" + s + "|0|60|" + today, b + "|生效日期乙综合体" + s + "|5|45|" + today);
    }

    // ───────── 1139-R2 共用核对处 ─────────

    /** 没配范围的综合体不限：填两千天以后照旧能存。 */
    @Test
    void withoutARangeAnyLaterDateIsStillAccepted() throws Exception {
        data(channelFee(financeA, a, today.plusDays(2000)));
    }

    /**
     * 甲配 0～30 天：今天、第 30 天成功，第 31 天 400、提示写出两头日期；改成 3～30 天后今天与第 2 天 400、第 3 天成功；最高权限也核；
     * 没配范围的乙不受影响。修前第 31 天能存：断言红。
     */
    @Test
    void startDateMustFallInsideTheRangeOfTheProject() throws Exception {
        RequestPostProcessor master = web.master();
        data(saveRange(master, a, 0, 30, today));
        data(channelFee(financeA, a, today));
        data(channelFee(financeA, a, today.plusDays(30)));
        assertOutside(isolated(() -> channelFee(financeA, a, today.plusDays(31))), today, today.plusDays(30));
        assertOutside(isolated(() -> channelFee(master, a, today.plusDays(31))), today, today.plusDays(30));
        data(channelFee(financeB, b, today.plusDays(31)));

        data(saveRange(master, a, 3, 30, today));
        assertOutside(isolated(() -> channelFee(financeA, a, today)), today.plusDays(3), today.plusDays(30));
        assertOutside(isolated(() -> channelFee(financeA, a, today.plusDays(2))), today.plusDays(3), today.plusDays(30));
        data(channelFee(financeA, a, today.plusDays(3)));
    }

    /** 全国通用的规则取各综合体范围的共同部分：甲 0～60、乙 5～30，凑整参数只收第 5～30 天；两家没有共同部分时存不了，写明要先调范围。 */
    @Test
    void nationwideRuleUsesTheCommonPartOfEveryProject() throws Exception {
        LocalDate platform = businessDay(wide, "");
        RequestPostProcessor master = web.master();
        data(saveRange(master, a, 0, 60, today));
        data(saveRange(master, b, 5, 30, today));
        assertOutside(isolated(() -> comboDiscount(wide, platform.plusDays(4))), platform.plusDays(5), platform.plusDays(30));
        assertOutside(isolated(() -> comboDiscount(wide, platform.plusDays(31))), platform.plusDays(5), platform.plusDays(30));
        data(comboDiscount(wide, platform.plusDays(5)));
        data(comboDiscount(wide, platform.plusDays(30)));

        data(saveRange(master, a, 0, 4, today));
        MvcResult none = isolated(() -> comboDiscount(wide, platform.plusDays(5)));
        assertRefused(none, 400, "VALIDATION_FAILED");
        assertThat(body(none).path("message").asText()).contains("没有共同部分", "先调整");
    }

    /** 只带商户的（酒吧提成通告期）按商户所属综合体的范围核。 */
    @Test
    void merchantRuleUsesTheRangeOfItsProject() throws Exception {
        data(saveRange(web.master(), a, 0, 30, today));
        LocalDate barDay = businessDay(financeA, "?merchant_id=" + bar);
        assertOutside(isolated(() -> commissionNotice(financeA, barDay.plusDays(31))), barDay, barDay.plusDays(30));
        data(commissionNotice(financeA, barDay.plusDays(30)));
    }

    /** 提交时核一次、批准不重核：第 30 天的草案提交后范围收紧到 0～10 天，换人批准照常待生效。 */
    @Test
    void approvalDoesNotCheckTheRangeAgain() throws Exception {
        RequestPostProcessor master = web.master();
        data(saveRange(master, a, 0, 30, today));
        data(channelFee(financeA, a, today.plusDays(30)));
        String draft = jdbc.queryForObject("SELECT id FROM channel_fee_configs WHERE project_id = ? AND is_draft AND status = 'active'", String.class, a);
        data(saveRange(master, a, 0, 10, today));

        data(activate(secondA, "channel_fee", draft));

        assertThat(jdbc.queryForObject("SELECT status || '|' || is_draft FROM channel_fee_configs WHERE id = ?", String.class, draft))
                .isEqualTo("scheduled|false");
    }

    /** 在业务页维护的钱数（第 1136 条）不是结算规则，不用这个范围：甲配 0～30 天，物业费单价、退款额度填第 31 天照旧能存。 */
    @Test
    void amountsKeptOnBusinessPagesAreNotLimitedByTheRange() throws Exception {
        data(saveRange(web.master(), a, 0, 30, today));
        RequestPostProcessor clerk = web.staff(user("biz"), "staff", a, null, "finance.property_fee.manage", "refund.authority.manage");
        LocalDate day31 = today.plusDays(31);
        assertThat(data(postJson(clerk, "/api/v1/finance/property-fee/rates", """
                {"idempotency_key": "%s", "project_id": "%s", "rate_per_square_meter_cent": 1000, "min_rate_per_square_meter_cent": 0,
                 "max_rate_per_square_meter_cent": 2000, "effective_from": "%s"}""".formatted(key(), a, day31))).path("effective_from").asText())
                .isEqualTo(day31.toString());
        assertThat(data(postJson(clerk, "/api/v1/finance/refund-authority/limits", """
                {"idempotency_key": "%s", "subject_type": "staff", "subject_id": "%s", "refund_domain": "all", "limit_amount_cent": 1000,
                 "min_limit_amount_cent": 0, "max_limit_amount_cent": 2000, "project_id": "%s", "effective_from": "%s"}"""
                .formatted(key(), user("a1"), a, day31))).path("effective_from").asText()).isEqualTo(day31.toString());
    }

    /**
     * 1139-R4：营业日接口连同能填的两头日期一起给，日期框两头照它限，与保存口的拒绝是同一判断。没配范围两头都空；只带酒吧的按所属综合体；
     * 不带参数的（全国通用的配置）取各综合体的共同部分。修前没有这两个字段：断言红。
     */
    @Test
    void businessDateCarriesBothEndsOfTheRange() throws Exception {
        assertThat(ends(financeA, "?project_id=" + a)).as("没配范围").isEqualTo("null|null");
        RequestPostProcessor master = web.master();
        data(saveRange(master, a, 3, 30, today));
        assertThat(ends(financeA, "?project_id=" + a)).isEqualTo(today.plusDays(3) + "|" + today.plusDays(30));
        assertOutside(isolated(() -> channelFee(financeA, a, today.plusDays(2))), today.plusDays(3), today.plusDays(30));
        data(channelFee(financeA, a, today.plusDays(30)));
        LocalDate barDay = businessDay(financeA, "?merchant_id=" + bar);
        assertThat(ends(financeA, "?merchant_id=" + bar)).isEqualTo(barDay.plusDays(3) + "|" + barDay.plusDays(30));

        data(saveRange(master, b, 5, 60, today));
        LocalDate platform = businessDay(wide, "");
        assertThat(ends(wide, "")).isEqualTo(platform.plusDays(5) + "|" + platform.plusDays(30));
    }

    // ───────── 1139-R3 内部结算价、发薪日与钱路 ─────────

    /**
     * 酒吧提交内部结算价按本综合体的范围核；娱乐平台公司批准后范围收紧，同一请求编号重放仍返回第一次的结果，不再按新范围拒。
     */
    @Test
    void internalPriceFollowsTheRangeOfTheProvider() throws Exception {
        RequestPostProcessor master = web.master();
        data(saveRange(master, a, 0, 30, today));
        LocalDate barDay = businessDay(financeA, "?merchant_id=" + bar);
        RequestPostProcessor pricer = web.staff(user("ip"), "staff", a, bar, InternalPriceScope.SUBMIT);
        assertOutside(isolated(() -> postJson(pricer, BASE + "/internal-price-item", internalPrice(key(), barDay.plusDays(31)))),
                barDay, barDay.plusDays(30));

        String first = internalPrice(key(), barDay.plusDays(30));
        String draft = data(postJson(pricer, BASE + "/internal-price-item", first)).path("draft_id").asText();
        data(activate(web.staff(user("ent"), "staff", "be_ent_platform", null, MANAGE), "internal_price_item", draft));
        data(saveRange(master, a, 0, 10, today));
        assertThat(data(postJson(pricer, BASE + "/internal-price-item", first)).path("draft_id").asText()).isEqualTo(draft);
    }

    /** 发薪日、商户费用出账日按本综合体的范围，通票分账钱路按各综合体的共同部分；三个付账日批准即生效、不填起用日，不受限。 */
    @Test
    void salaryDayAndPayRoutesFollowTheRange() throws Exception {
        InternalPayDayFixtures.seed(jdbc);
        RequestPostProcessor master = web.master();
        data(saveRange(master, a, 0, 60, today));
        data(saveRange(master, b, 5, 30, today));
        assertOutside(isolated(() -> salary(financeA, a, today.plusDays(61))), today, today.plusDays(60));
        data(salary(financeA, a, today.plusDays(60)));
        assertOutside(isolated(() -> merchantFeeRoute(financeA, a, today.plusDays(61))), today, today.plusDays(60));
        data(merchantFeeRoute(financeA, a, today.plusDays(60)));

        LocalDate platform = businessDay(wide, "");
        assertOutside(isolated(() -> passRoute(wide, platform.plusDays(4))), platform.plusDays(5), platform.plusDays(30));
        assertOutside(isolated(() -> passRoute(wide, platform.plusDays(31))), platform.plusDays(5), platform.plusDays(30));
        data(passRoute(wide, platform.plusDays(5)));
        data(postJson(wide, PAY_DAYS, """
                {"idempotency_key": "%s", "kind": "pay_days", "first_pay_day": 6, "second_pay_day": 16, "third_pay_day": 26,
                 "reason": "调整三个付账日"}""".formatted(key())));
    }

    // ───────── 夹具 ─────────

    private String user(String tag) {
        return "usr_edr_" + tag + "_" + s;
    }

    private RequestPostProcessor finance(String tag, String project, boolean allProjects) throws Exception {
        RequestPostProcessor session = web.staff(user(tag), "staff", project, null, "settlement.config.view", MANAGE);
        if (allProjects) {
            jdbc.update("UPDATE roles SET view_all_projects = TRUE WHERE id = ?", "role_" + user(tag));
        }
        return session;
    }

    private LocalDate businessDay(RequestPostProcessor who, String query) throws Exception {
        return LocalDate.parse(data(mockMvc.perform(get(BASE + "/business-date" + query).with(who))).path("business_date").asText());
    }

    /** 营业日接口回的能填的两头日期：最早|最晚，没有该字段的那头是空白。 */
    private String ends(RequestPostProcessor who, String query) throws Exception {
        JsonNode day = data(mockMvc.perform(get(BASE + "/business-date" + query).with(who)));
        return day.path("earliest_effective_date").asText() + "|" + day.path("latest_effective_date").asText();
    }

    private ResultActions saveRange(RequestPostProcessor who, String project, Integer earliest, Integer latest, LocalDate from) throws Exception {
        return postJson(who, BASE + "/effective-date-range", """
                {"idempotency_key": "%s", "project_id": %s, "earliest_days": %s, "latest_days": %s, "effective_from": "%s"}"""
                .formatted(key(), project == null ? "null" : "\"" + project + "\"", earliest, latest, from));
    }

    private ResultActions channelFee(RequestPostProcessor who, String project, LocalDate from) throws Exception {
        return postJson(who, BASE + "/channel-fee", """
                {"idempotency_key": "%s", "project_id": "%s", "fee_layer": "route", "channel": "wechat", "fee_bps": 60,
                 "min_fee_value": 1, "max_fee_value": 10000, "effective_from": "%s"}""".formatted(key(), project, from));
    }

    private ResultActions comboDiscount(RequestPostProcessor who, LocalDate from) throws Exception {
        return postJson(who, BASE + "/combo-discount", """
                {"idempotency_key": "%s", "rounding_tolerance_cent": 500, "rounding_tolerance_min_cent": 0,
                 "rounding_tolerance_max_cent": 1000, "effective_from": "%s"}""".formatted(key(), from));
    }

    private ResultActions commissionNotice(RequestPostProcessor who, LocalDate from) throws Exception {
        return postJson(who, BASE + "/commission-notice-period", """
                {"idempotency_key": "%s", "merchant_id": "%s", "notice_days": 3, "min_days": 1, "max_days": 5, "effective_from": "%s"}"""
                .formatted(key(), bar, from));
    }

    private String internalPrice(String key, LocalDate from) {
        return """
                {"idempotency_key": "%s", "item_code": "sku_edr_%s", "merchant_id": "%s", "provider_entity_id": null, "category": "spirit",
                 "item_name": "本店威士忌", "price_cent": 5000, "effective_from": "%s"}""".formatted(key, s, bar, from);
    }

    private ResultActions salary(RequestPostProcessor who, String project, LocalDate from) throws Exception {
        return postJson(who, PAY_DAYS, """
                {"idempotency_key": "%s", "kind": "salary", "project_id": "%s", "statement_day": 10, "min_statement_day": 5,
                 "max_statement_day": 15, "effective_from": "%s", "reason": "按综合体定发薪日"}""".formatted(key(), project, from));
    }

    private ResultActions merchantFeeRoute(RequestPostProcessor who, String project, LocalDate from) throws Exception {
        return postJson(who, PAY_DAYS, """
                {"idempotency_key": "%s", "kind": "route", "route": "merchant_fee", "project_id": "%s", "statement_day": 1, "pay_slot": 3,
                 "min_statement_day": 1, "max_statement_day": 5, "effective_from": "%s", "reason": "按综合体定出账日"}""".formatted(key(), project, from));
    }

    private ResultActions passRoute(RequestPostProcessor who, LocalDate from) throws Exception {
        return postJson(who, PAY_DAYS, """
                {"idempotency_key": "%s", "kind": "route", "route": "ticket_distribution", "statement_day": 1, "pay_slot": 3,
                 "effective_from": "%s", "reason": "通票分账选第三个付账日"}""".formatted(key(), from));
    }

    private ResultActions activate(RequestPostProcessor who, String type, String id) throws Exception {
        return mockMvc.perform(post(BASE + "/" + type + "/" + id + "/activate").with(who));
    }

    /** 本人起草、还没批准的那份范围草案（总览待复核队列里那一行）。 */
    private JsonNode rangeDraft(RequestPostProcessor who, String tag) throws Exception {
        for (JsonNode row : overview(who).path("pending_drafts")) {
            if (TYPE.equals(row.path("config_group").asText()) && user(tag).equals(row.path("updated_by").asText())) {
                return row;
            }
        }
        throw new AssertionError("待复核队列里没有范围草案");
    }

    /** 总览里这两个综合体在用的范围：综合体编号|名称|最早|最晚|起用日。 */
    private List<String> ranges(RequestPostProcessor who) throws Exception {
        List<String> rows = new ArrayList<>();
        overview(who).path("effective_date_ranges").forEach(row -> rows.add(String.join("|", row.path("project_id").asText(),
                row.path("project_name").asText(), row.path("earliest_days").asText(), row.path("latest_days").asText(),
                row.path("effective_from").asText())));
        return rows;
    }

    private JsonNode overview(RequestPostProcessor who) throws Exception {
        return data(mockMvc.perform(get(BASE + "/overview").with(who)));
    }

    private List<String> versions(String project) {
        return jdbc.queryForList("SELECT latest_days || '|' || status FROM settlement_effective_date_ranges WHERE project_id = ?", String.class, project);
    }

    private String key() {
        return "edr-" + (++seq) + "-" + s;
    }

    private ResultActions postJson(RequestPostProcessor who, String path, String body) throws Exception {
        return mockMvc.perform(post(path).with(who).contentType(MediaType.APPLICATION_JSON).content(body));
    }

    private void assertOutside(MvcResult result, LocalDate earliest, LocalDate latest) throws Exception {
        assertRefused(result, 400, "VALIDATION_FAILED");
        assertThat(body(result).path("message").asText()).contains(earliest + " 至 " + latest);
    }

    private void assertRefused(MvcResult result, int status, String code) throws Exception {
        assertThat(result.getResponse().getStatus()).as(result.getResponse().getContentAsString(StandardCharsets.UTF_8)).isEqualTo(status);
        assertThat(body(result).path("detail_code").asText()).isEqualTo(code);
    }

    /** 预期失败的请求放在保存点里发，不把测试事务标成只能回滚；失败留痕走独立连接，不受保存点回滚影响。 */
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
