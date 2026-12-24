package com.complex.platform.settlement;

// 文件版本：V0.02

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.authentication;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.complex.platform.access.AccessActor;
import com.complex.platform.auth.SessionIssuer;
import com.complex.platform.common.BusinessDayResolver;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.jayway.jsonpath.JsonPath;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.request.RequestPostProcessor;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * 第十八批 DH 段第 395 条 E1-GC-R5（追-136「补上下限」「配置时就拦」；2026-12-02 GC-Q1「这次都拦」；ENUM:52「试算不通过的配置无效、不得生效」）：
 * 改预估成本、渠道费两层、门票综合服务费、内部结算价、上架票种与改票价、恢复在售，一律先试算（连同已批待生效的配置按生效日逐日试），
 * 会让可售通票最不利的一张票可分配池变负的 409 PASS_POOL_NEGATIVE；赠送权益预估成本按票计须同时填整额、下限、上限。
 *
 * <p>结算配置页、内部结算价目录页、票务后台与主管复核页的真实请求（蛇形键）与真实授权链；夹具 {@link PoolTrialFixture#singlePass}（最低实付 7500、
 * 酒吧份 4500、通路费 27、销售渠道费 600、赠送 300、服务费 450 → 最低份池 3123），随测试事务回滚；预期失败的请求放在保存点里发，失败回滚到请求前。
 */
@SpringBootTest(properties = {
        "spring.datasource.url=${SETTLE_TEST_DB_URL:jdbc:postgresql://127.0.0.1:5432/complex_test}",
        "spring.datasource.username=complex",
        "spring.datasource.password=${COMPLEX_DATABASE_PASSWORD:complex_dev_pwd}"
})
@AutoConfigureMockMvc
@Transactional
class PassPoolFloorGuardJdbcTests {

    private static final String CFG = "/api/v1/settlement/config";
    private static final String NEGATIVE = "按这个改动，以下通票最不利的一张票可分配池会变成负数，不能改：";

    @Autowired private MockMvc mockMvc;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private ObjectMapper json;
    @Autowired private BusinessDayResolver businessDays;
    @Autowired private PlatformTransactionManager transactions;

    private final String suffix = UUID.randomUUID().toString().replace("-", "").substring(0, 10);
    private final String drafterId = "pfg_dr_" + suffix;
    private final String operator = "pfg_op_" + suffix;
    private final String ticketApprover = "pfg_ta_" + suffix;
    private PoolTrialFixture fx;
    private RequestPostProcessor drafter;
    private RequestPostProcessor approver;
    private String bar;
    private String pass;
    private LocalDate tomorrow;
    private LocalDate far;
    private int seq;

    @BeforeEach
    void seed() {
        fx = new PoolTrialFixture(jdbc, suffix);
        drafter = fx.actor(drafterId, "settlement.config.view", "settlement.config.manage");
        approver = fx.actor("pfg_ap_" + suffix, "settlement.config.view", "settlement.config.manage");
        bar = fx.bar("a");
        pass = fx.singlePass(bar);
        LocalDate today = businessDays.businessDate(fx.project, null, Instant.now());
        tomorrow = today.plusDays(1);
        far = today.plusDays(10);
    }

    @AfterEach
    void clear() {
        SecurityContextHolder.clearContext();
    }

    /** a) 项目×票种按票计 3424（池 −1 分）409、草案不落；3423（池 0）落草案，待复核摘要带上下限。 */
    @Test
    void giftCostThatTurnsTheLowestPoolNegativeIsRejected() throws Exception {
        MvcResult rejected = isolated(() -> save("pass-gift-cost", giftCost(pass, 3424L, 0L, 5000L, tomorrow)));
        assertNegative(rejected, "试算通票", "最低实付 75.00 元", "池差 0.01 元", "自 " + RetroText.date(tomorrow) + "起");
        assertThat(giftDrafts()).as("草案不落").isZero();

        save("pass-gift-cost", giftCost(pass, 3423L, 0L, 5000L, tomorrow)).andExpect(status().isOk());
        String draft = jdbc.queryForObject("SELECT id FROM pass_gift_cost_configs WHERE updated_by = ? AND is_draft", String.class, drafterId);
        assertThat(pendingSummaries(draft)).singleElement().asString().contains("整额3423分 下限 0.00 元 上限 50.00 元");
    }

    /** b) 项目级 5000 批准为待生效时票种特例 300 遮着（200）；下线特例会回落到 5000 → 409、特例仍生效。 */
    @Test
    void archivingTheTicketSpecialFallsBackToTheCoarserVersionAndIsTried() throws Exception {
        save("pass-gift-cost", giftCost(null, 5000L, 0L, 5000L, tomorrow)).andExpect(status().isOk());
        String projectRow = jdbc.queryForObject("SELECT id FROM pass_gift_cost_configs WHERE updated_by = ? AND is_draft", String.class,
                drafterId);
        approve("pass_gift_cost", projectRow).andExpect(status().isOk());

        MvcResult rejected = isolated(() -> mockMvc.perform(post(CFG + "/pass_gift_cost/pgc_ptr_" + pass + "/archive").with(drafter)
                .contentType(MediaType.APPLICATION_JSON).content("{\"idempotency_key\": \"" + key() + "\", \"archive_reason\": \"特例下线\"}")));
        assertNegative(rejected, "池差 15.77 元", "自 " + RetroText.date(tomorrow) + "起");
        assertThat(statusOf("pass_gift_cost_configs", "pgc_ptr_" + pass)).as("特例仍生效").isEqualTo("active");
    }

    /** c) 渠道费两层：销售渠道费 meituan 固定 6000（池 123）200、7000（池 −477）409；通路费 alipay 7000 万分比（池 0）200、7100（池 −45）409。 */
    @Test
    void bothChannelFeeLayersAreTried() throws Exception {
        save("channel-fee", channelFee("sales", "meituan", 0, 6000L)).andExpect(status().isOk());
        assertNegative(isolated(() -> save("channel-fee", channelFee("sales", "meituan", 0, 7000L))), "池差 4.77 元");
        save("channel-fee", channelFee("route", "alipay", 7000, null)).andExpect(status().isOk());
        assertNegative(isolated(() -> save("channel-fee", channelFee("route", "alipay", 7100, null))), "池差 0.45 元");
    }

    /** d) 门票综合服务费项目×票种 7900 万分比（池 18）200、8000（池 −27）409；带商户的 9000 200（通票取服务费时商户为空）。 */
    @Test
    void serviceFeeIsTriedExceptMerchantScopedRows() throws Exception {
        save("comprehensive-service-fee", serviceFee(null, pass, 7900, tomorrow)).andExpect(status().isOk());
        assertNegative(isolated(() -> save("comprehensive-service-fee", serviceFee(null, pass, 8000, tomorrow))), "池差 0.27 元");
        save("comprehensive-service-fee", serviceFee(bar, pass, 9000, tomorrow)).andExpect(status().isOk());
    }

    /** e) 按件计票种（平台出资赠饮 1 杯、目录价 300）：最高权限本人与商户各报 3424 都 409、目录不变；3423 落草案。 */
    @Test
    void internalPriceOfAByItemGiftIsTried() throws Exception {
        String code = giftDrink(pass);
        jdbc.update("UPDATE pass_gift_cost_configs SET prededuct_mode = 'by_item', ticket_gift_amount_cent = NULL WHERE id = ?", "pgc_ptr_" + pass);
        RequestPostProcessor clerk = merchantUser(bar, InternalPriceScope.SUBMIT);

        assertNegative(isolated(() -> submitPrice(master(), code, 3424L)), "试算通票", "池差 0.01 元");
        assertThat(activeCatalogPrice(code)).as("最高权限本人提交不过，目录不变").isEqualTo(300L);
        assertNegative(isolated(() -> submitPrice(clerk, code, 3424L)), "池差 0.01 元");
        assertThat(catalogDrafts(code)).as("草案不落").isZero();
        submitPrice(clerk, code, 3423L).andExpect(status().isOk());
        assertThat(catalogDrafts(code)).isEqualTo(1);
        assertThat(activeCatalogPrice(code)).isEqualTo(300L);
    }

    /** f) 已批待生效叠加：服务费 20%（十天后）批准后（池 2673），预估成本 2300（那天起池 673）200、3000（那天起池 −27）409；服务费仍 10% 时 3000 可存。 */
    @Test
    void scheduledVersionsAreStackedByEffectiveDate() throws Exception {
        save("pass-gift-cost", giftCost(pass, 3000L, 0L, 5000L, tomorrow)).andExpect(status().isOk());
        save("comprehensive-service-fee", serviceFee(null, pass, 2000, far)).andExpect(status().isOk());
        approve("comprehensive_service_fee", serviceFeeDraft(pass)).andExpect(status().isOk());

        save("pass-gift-cost", giftCost(pass, 2300L, 0L, 5000L, tomorrow)).andExpect(status().isOk());
        assertNegative(isolated(() -> save("pass-gift-cost", giftCost(pass, 3000L, 0L, 5000L, tomorrow))),
                "池差 0.27 元", "自 " + RetroText.date(far) + "起");
    }

    /** g) 预估成本 3000 草案存下后，服务费 20% 批准为待生效；再批准该草案以批准那一刻为准 409，草案仍待复核、没有待生效行。 */
    @Test
    void approvalOfAGiftCostDraftIsTriedAgain() throws Exception {
        save("pass-gift-cost", giftCost(pass, 3000L, 0L, 5000L, tomorrow)).andExpect(status().isOk());
        String draft = jdbc.queryForObject("SELECT id FROM pass_gift_cost_configs WHERE updated_by = ? AND is_draft", String.class, drafterId);
        save("comprehensive-service-fee", serviceFee(null, pass, 2000, far)).andExpect(status().isOk());
        approve("comprehensive_service_fee", serviceFeeDraft(pass)).andExpect(status().isOk());

        assertNegative(isolated(() -> approve("pass_gift_cost", draft)), "池差 0.27 元", "自 " + RetroText.date(far) + "起");
        assertThat(jdbc.queryForObject("SELECT status || '|' || is_draft FROM pass_gift_cost_configs WHERE id = ?", String.class, draft))
                .as("草案仍待复核").isEqualTo("active|true");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM pass_gift_cost_configs WHERE ticket_type_id = ? AND status = 'scheduled'",
                Integer.class, pass)).isZero();
    }

    /**
     * h) 未上架的通票加会员价 1000 后提交上架 409（酒吧份 600、通路费 4、销售渠道费 600、赠送 300、服务费 60，池 −364），票仍草稿、没有版本；
     * 会员价 2000（池 173）能提交审批。已上架通票新建会员价 1000 进草稿版后提交 409、版本仍草稿；最高权限本人提交同样 409、现表不变。
     */
    @Test
    void publishingAndRepricingAPassAreTried() throws Exception {
        ticketPeople();
        giftDrink(pass);
        jdbc.update("UPDATE ticket_types SET status = 'draft' WHERE id = ?", pass);
        String member = "tpr_pfg_" + suffix;
        jdbc.update("""
                INSERT INTO ticket_price_rules (id, ticket_type_id, variant_type, price_mode, weekday_price_cent, status, created_at, updated_at)
                VALUES (?, ?, 'member', 'fixed_price', 1000, 'active', now(), now())""", member, pass);

        assertNegative(isolated(() -> publish(pass, session(operator, "platform_admin", "org_1"))), "试算通票", "最低实付 10.00 元", "池差 3.64 元");
        assertThat(ticketStatus(pass)).as("票仍草稿").isEqualTo("draft");
        assertThat(versionCount(pass)).as("没有版本").isZero();
        jdbc.update("UPDATE ticket_price_rules SET weekday_price_cent = 2000 WHERE id = ?", member);
        publish(pass, session(operator, "platform_admin", "org_1")).andExpect(status().isOk());
        assertThat(versionStatus(pass)).isEqualTo("pending_review");

        String published = fx.singlePass(bar);
        giftDrink(published);
        ticketWrite(post("/api/v1/ticketing/price-rules"), """
                {"idempotency_key": "%s", "ticket_type_id": "%s", "variant_type": "member", "price_mode": "fixed_price",
                 "weekday_price_cent": 1000}""".formatted(key(), published))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.status").value("draft"));
        assertNegative(isolated(() -> publish(published, session(operator, "platform_admin", "org_1"))), "池差 3.64 元");
        assertThat(versionStatus(published)).as("版本仍草稿").isEqualTo("draft");
        assertNegative(isolated(() -> publish(published, master())), "池差 3.64 元");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM ticket_price_rules WHERE ticket_type_id = ? AND weekday_price_cent = 1000",
                Integer.class, published)).as("现表不变").isZero();
    }

    /** i) 已上架通票会员价 2000 的版本（池 173）待审；服务费 25% 批准为待生效（现表最低 7500 时池 2448）；再批该版本 409，复核单仍待审、现表不变。 */
    @Test
    void approvalOfARuleVersionIsTriedAgain() throws Exception {
        ticketPeople();
        giftDrink(pass);
        ticketWrite(post("/api/v1/ticketing/price-rules"), """
                {"idempotency_key": "%s", "ticket_type_id": "%s", "variant_type": "member", "price_mode": "fixed_price",
                 "weekday_price_cent": 2000}""".formatted(key(), pass)).andExpect(status().isOk());
        publish(pass, session(operator, "platform_admin", "org_1")).andExpect(status().isOk());
        String review = jdbc.queryForObject("SELECT review_id FROM ticket_type_rule_versions WHERE ticket_type_id = ? AND status = 'pending_review'",
                String.class, pass);
        save("comprehensive-service-fee", serviceFee(null, pass, 2500, far)).andExpect(status().isOk());
        approve("comprehensive_service_fee", serviceFeeDraft(pass)).andExpect(status().isOk());

        assertNegative(isolated(() -> mockMvc.perform(post("/api/v1/platform/supervisor-review/" + review + "/approve")
                .with(session(ticketApprover, "staff", fx.project)).contentType(MediaType.APPLICATION_JSON)
                .content("{\"decision\": \"approved\", \"comment\": \"已核对\", \"idempotency_key\": \"" + key() + "\"}"))),
                "最低实付 20.00 元", "池差 0.07 元", "自 " + RetroText.date(far) + "起");
        assertThat(versionStatus(pass)).as("版本仍待审").isEqualTo("pending_review");
        assertThat(jdbc.queryForObject("SELECT review_status FROM supervisor_review_decisions WHERE review_id = ?", String.class, review))
                .isEqualTo("pending_review");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM ticket_price_rules WHERE ticket_type_id = ? AND weekday_price_cent = 2000",
                Integer.class, pass)).as("现表不变").isZero();
    }

    /** j) 已存档的会员价 1000 恢复在售 409、仍存档；通票存档期间预估成本改 4000（试算不含存档的票，存与批准都过），恢复在售 409（池 −577）、仍存档。 */
    @Test
    void restoringAPriceRuleOrAPassToSaleIsTried() throws Exception {
        ticketPeople();
        String member = "tpr_pfg_" + suffix;
        jdbc.update("""
                INSERT INTO ticket_price_rules (id, ticket_type_id, variant_type, price_mode, weekday_price_cent, status, created_at, updated_at)
                VALUES (?, ?, 'member', 'fixed_price', 1000, 'active', now(), now())""", member, pass);
        ticketWrite(post("/api/v1/ticketing/price-rules/" + member + "/archive"),
                "{\"idempotency_key\": \"" + key() + "\", \"reason\": \"这档价先不卖\"}").andExpect(status().isOk());
        assertNegative(isolated(() -> ticketWrite(post("/api/v1/ticketing/price-rules/" + member + "/unarchive"),
                "{\"idempotency_key\": \"" + key() + "\"}")), "池差 3.64 元");
        assertThat(jdbc.queryForObject("SELECT archived_at IS NOT NULL FROM ticket_price_rules WHERE id = ?", Boolean.class, member))
                .as("仍存档").isTrue();

        ticketWrite(post("/api/v1/ticketing/ticket-types/" + pass + "/archive"),
                "{\"idempotency_key\": \"" + key() + "\", \"reason\": \"先下线\"}").andExpect(status().isOk());
        save("pass-gift-cost", giftCost(pass, 4000L, 0L, 5000L, tomorrow)).andExpect(status().isOk());
        String draft = jdbc.queryForObject("SELECT id FROM pass_gift_cost_configs WHERE updated_by = ? AND is_draft", String.class, drafterId);
        approve("pass_gift_cost", draft).andExpect(status().isOk());
        assertNegative(isolated(() -> ticketWrite(post("/api/v1/ticketing/ticket-types/" + pass + "/unarchive"),
                "{\"idempotency_key\": \"" + key() + "\"}")), "池差 5.77 元", "自 " + RetroText.date(tomorrow) + "起");
        assertThat(jdbc.queryForObject("SELECT archived_at IS NOT NULL FROM ticket_types WHERE id = ?", Boolean.class, pass))
                .as("仍存档").isTrue();
    }

    /** 上下限：按票计缺下限、缺上限、下限 100 整额 5900 上限 5000 都 400；按件计带下限 400。 */
    @Test
    void ticketAmountModeNeedsBothBoundsAroundTheAmount() throws Exception {
        String byTicket = "按票计须同时填写赠送整额、下限、上限，满足 0 ≤ 下限 ≤ 整额 ≤ 上限";
        rejectedWith(giftCost(pass, 300L, null, 5000L, tomorrow), byTicket);
        rejectedWith(giftCost(pass, 300L, 0L, null, tomorrow), byTicket);
        rejectedWith(giftCost(pass, 5900L, 100L, 5000L, tomorrow), byTicket);
        rejectedWith(body("\"project_id\": \"%s\", \"ticket_type_id\": \"%s\", \"prededuct_mode\": \"by_item\", \"ticket_gift_amount_min_cent\": 0"
                .formatted(fx.project, pass), tomorrow), "按件计由票面推导，不填整额与上下限");
        assertThat(giftDrafts()).isZero();
    }

    /** 库约束 chk_pgc_bounds：只填上限、按件计带上下限都违反；出厂行 pgc_default 两列为空仍合法。 */
    @Test
    void databaseKeepsBoundsPairedAndOnlyForTicketAmountMode() {
        assertThatThrownBy(() -> nested(() -> jdbc.update("""
                INSERT INTO pass_gift_cost_configs (id, project_id, prededuct_mode, ticket_gift_amount_cent, ticket_gift_amount_min_cent,
                    ticket_gift_amount_max_cent, status, is_draft, updated_by)
                VALUES (?, ?, 'by_ticket_amount', 300, NULL, 500, 'active', TRUE, 'tester')""", "pgc_pfg_a_" + suffix, fx.project)))
                .isInstanceOf(DataIntegrityViolationException.class).hasMessageContaining("chk_pgc_bounds");
        assertThatThrownBy(() -> nested(() -> jdbc.update("""
                INSERT INTO pass_gift_cost_configs (id, project_id, prededuct_mode, ticket_gift_amount_cent, ticket_gift_amount_min_cent,
                    ticket_gift_amount_max_cent, status, is_draft, updated_by)
                VALUES (?, ?, 'by_item', NULL, 0, 500, 'active', TRUE, 'tester')""", "pgc_pfg_b_" + suffix, fx.project)))
                .isInstanceOf(DataIntegrityViolationException.class).hasMessageContaining("chk_pgc_bounds");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM pass_gift_cost_configs WHERE id = 'pgc_default'"
                + " AND ticket_gift_amount_min_cent IS NULL AND ticket_gift_amount_max_cent IS NULL", Integer.class)).isEqualTo(1);
    }

    // ---------- 夹具 ----------

    private void assertNegative(MvcResult result, String... parts) throws Exception {
        assertThat(result.getResponse().getStatus()).isEqualTo(409);
        JsonNode body = json.readTree(result.getResponse().getContentAsString(StandardCharsets.UTF_8));
        assertThat(body.path("detail_code").asText()).isEqualTo("PASS_POOL_NEGATIVE");
        assertThat(body.path("message").asText()).startsWith(NEGATIVE).contains(parts);
    }

    private void rejectedWith(String request, String message) throws Exception {
        MvcResult result = isolated(() -> save("pass-gift-cost", request));
        assertThat(result.getResponse().getStatus()).isEqualTo(400);
        JsonNode body = json.readTree(result.getResponse().getContentAsString(StandardCharsets.UTF_8));
        assertThat(body.path("detail_code").asText()).isEqualTo("VALIDATION_FAILED");
        assertThat(body.path("message").asText()).contains(message);
    }

    /** 预期失败的请求放在保存点里发：失败会让测试事务标只回滚，回滚到保存点后照常往下断言（同 RouteFeeRetroFixture.isolated）。 */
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

    private void nested(Runnable statement) {
        TransactionTemplate savepoint = new TransactionTemplate(transactions);
        savepoint.setPropagationBehavior(TransactionDefinition.PROPAGATION_NESTED);
        savepoint.executeWithoutResult(tx -> statement.run());
    }

    interface Request {
        ResultActions perform() throws Exception;
    }

    private String giftCost(String ticketType, Long amount, Long min, Long max, LocalDate from) {
        return body("\"project_id\": \"%s\", \"ticket_type_id\": %s, \"prededuct_mode\": \"by_ticket_amount\", \"ticket_gift_amount_cent\": %s,"
                .formatted(fx.project, quoted(ticketType), amount) + " \"ticket_gift_amount_min_cent\": %s, \"ticket_gift_amount_max_cent\": %s"
                .formatted(min, max), from);
    }

    private String channelFee(String layer, String channel, int bps, Long fixed) {
        return body("\"project_id\": \"%s\", \"fee_layer\": \"%s\", \"channel\": \"%s\", \"fee_bps\": %d, \"fixed_amount_cent\": %s, \"min_fee_value\": 1, \"max_fee_value\": 10000"
                .formatted(fx.project, layer, channel, bps, fixed), tomorrow);
    }

    private String serviceFee(String merchant, String ticketType, int bps, LocalDate from) {
        return body("\"project_id\": \"%s\", \"merchant_id\": %s, \"ticket_type_id\": \"%s\", \"fee_bps\": %d, \"min_fee_value\": 1, \"max_fee_value\": 10000"
                .formatted(fx.project, quoted(merchant), ticketType, bps), from);
    }

    /** 结算配置页「改」→ 保存草案的请求体（蛇形键）。 */
    private String body(String fields, LocalDate effectiveFrom) {
        return "{\"idempotency_key\": \"%s\", %s, \"effective_from\": \"%s\"}".formatted(key(), fields, effectiveFrom);
    }

    private static String quoted(String value) {
        return value == null ? "null" : "\"" + value + "\"";
    }

    private String key() {
        return "pfg-" + (++seq) + "-" + suffix;
    }

    private ResultActions save(String endpoint, String request) throws Exception {
        return mockMvc.perform(post(CFG + "/" + endpoint).with(drafter).contentType(MediaType.APPLICATION_JSON).content(request));
    }

    private ResultActions approve(String configType, String id) throws Exception {
        return mockMvc.perform(post(CFG + "/" + configType + "/" + id + "/activate").with(approver));
    }

    private String serviceFeeDraft(String ticketType) {
        return jdbc.queryForObject("SELECT id FROM comprehensive_service_fee_configs WHERE ticket_type_id = ? AND merchant_id IS NULL AND is_draft"
                + " AND status = 'active'", String.class, ticketType);
    }

    private int giftDrafts() {
        return jdbc.queryForObject("SELECT count(*) FROM pass_gift_cost_configs WHERE project_id = ? AND is_draft", Integer.class, fx.project);
    }

    private String statusOf(String table, String id) {
        return jdbc.queryForObject("SELECT status FROM " + table + " WHERE id = ?", String.class, id);
    }

    private List<String> pendingSummaries(String draft) throws Exception {
        String overview = mockMvc.perform(get(CFG + "/overview").with(approver)).andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        return JsonPath.read(overview, "$.data.pending_drafts[?(@.id == '" + draft + "')].summary");
    }

    /** 给通票加一杯平台出资赠饮（票面价 0，提供方本酒吧，目录生效价 300），返回目录条目码（同一酒吧共用）。 */
    private String giftDrink(String ticketType) {
        String code = "sku_pfg_" + suffix;
        String product = "bp_pfg_" + suffix;
        if (jdbc.queryForObject("SELECT count(*) FROM internal_price_catalog WHERE item_code = ?", Integer.class, code) == 0) {
            jdbc.update("INSERT INTO internal_price_catalog (id, item_code, merchant_id, category, item_name, price_cent, status, is_draft,"
                    + " updated_by, created_at, updated_at) VALUES (?, ?, ?, 'beverage', '赠酒一杯', 300, 'active', FALSE, 'seed_pfg', now(), now())",
                    code, code, bar);
            jdbc.update("INSERT INTO bar_products (id, bar_id, product_name, product_type, price_cent, currency, inventory_item_id,"
                    + " stock_location_id, stock_deduction_required, status, internal_settlement_price_cent, catalog_item_code, created_at, updated_at)"
                    + " VALUES (?, ?, '赠酒一杯', 'beverage', 3800, 'CNY', NULL, 'default', FALSE, 'active', 300, ?, now(), now())", product, bar, code);
        }
        String template = "et_pfg_" + (++seq) + "_" + suffix;
        jdbc.update("""
                INSERT INTO entitlement_templates (id, name, entitlement_type, default_total_times, default_value_cent, status, merchant_id,
                    bar_item_ref, created_at, updated_at) VALUES (?, ?, 'gift_drink', 1, 0, 'active', ?, ?, now(), now())""",
                template, "平台赠酒" + seq, bar, product);
        jdbc.update("""
                INSERT INTO ticket_type_entitlements (id, ticket_type_id, entitlement_template_id, quantity, total_times, num_people,
                    value_amount_cent, component_price_cent, cost_bearer, created_at, updated_at)
                VALUES (?, ?, ?, 1, 1, 1, 0, 0, 'platform_funded', now(), now())""", "b_" + template, ticketType, template);
        return code;
    }

    private Long activeCatalogPrice(String code) {
        return jdbc.queryForObject("SELECT price_cent FROM internal_price_catalog WHERE item_code = ? AND is_draft = FALSE AND status = 'active'",
                Long.class, code);
    }

    private int catalogDrafts(String code) {
        return jdbc.queryForObject("SELECT count(*) FROM internal_price_catalog WHERE item_code = ? AND is_draft", Integer.class, code);
    }

    /** 内部结算价目录页提交（蛇形键），提供方为本酒吧，次日生效。 */
    private ResultActions submitPrice(RequestPostProcessor who, String code, long price) throws Exception {
        return mockMvc.perform(post(CFG + "/internal-price-item").with(who).contentType(MediaType.APPLICATION_JSON).content("""
                {"idempotency_key": "%s", "item_code": "%s", "merchant_id": "%s", "provider_entity_id": null, "category": "beverage",
                 "item_name": "赠酒一杯", "price_cent": %d, "effective_from": "%s"}""".formatted(key(), code, bar, price, tomorrow)));
    }

    /** 本酒吧商户账号，带给定权限码。 */
    private RequestPostProcessor merchantUser(String merchant, String... permissions) {
        String user = "pfg_mu_" + suffix;
        String role = "pfg_role_mu_" + suffix;
        jdbc.update("INSERT INTO access_users (id, username, account_type, organization_id, merchant_id, status, created_at)"
                + " VALUES (?, ?, 'staff', ?, ?, 'active', now())", user, user, fx.project, merchant);
        jdbc.update("INSERT INTO roles (id, role_name, created_at) VALUES (?, ?, now())", role, role);
        for (String code : permissions) {
            jdbc.update("INSERT INTO role_permissions (role_id, permission_code) VALUES (?, ?)", role, code);
        }
        jdbc.update("INSERT INTO user_roles (user_id, role_id) VALUES (?, ?)", user, role);
        return session(user, "staff", fx.project, merchant);
    }

    /** 票务运营（平台账号、提交人）与其直接上级（持票种规则审批权限、能看全部项目），照 TicketTypePriceRuleVersionJdbcIntegrationTests。 */
    private void ticketPeople() {
        String operatorRole = role(List.of("ticket.product.manage", "ticket.product.view", "ticket.entitlement.manage",
                "ticket.price_variant.manage", "ticket.price_variant.view", "ticket.dynamic_pricing.manage", "ticket.dynamic_pricing.publish",
                "governance.supervisor_review.view", "governance.supervisor_review.approve"), false);
        jdbc.update("INSERT INTO access_users (id, username, account_type, organization_id, merchant_id, status, created_at)"
                + " VALUES (?, ?, 'platform_admin', 'org_1', NULL, 'active', now())", operator, operator);
        jdbc.update("INSERT INTO user_roles (user_id, role_id) VALUES (?, ?)", operator, operatorRole);
        String approverRole = role(List.of("ticket.product.publish.approve", "governance.supervisor_review.view",
                "governance.supervisor_review.approve"), true);
        jdbc.update("INSERT INTO access_users (id, username, account_type, organization_id, merchant_id, status, created_at)"
                + " VALUES (?, ?, 'staff', ?, NULL, 'active', now())", ticketApprover, ticketApprover, fx.project);
        jdbc.update("INSERT INTO user_roles (user_id, role_id) VALUES (?, ?)", ticketApprover, approverRole);
        jdbc.update("INSERT INTO staff_level_assignments (user_id, staff_level_id, organization_id) VALUES (?, 'lvl_m3_upper', ?)",
                ticketApprover, fx.project);
        jdbc.update("INSERT INTO org_hierarchy (user_id, superior_id) VALUES (?, ?)", operator, ticketApprover);
    }

    private String role(List<String> permissions, boolean allProjects) {
        String roleId = "pfg_role_" + (++seq) + "_" + suffix;
        jdbc.update("INSERT INTO roles (id, role_name, description, data_scope, status, view_all_projects, created_at)"
                + " VALUES (?, ?, '池不变负闸回归', 'platform', 'active', ?, now())", roleId, roleId, allProjects);
        for (String code : permissions) {
            jdbc.update("INSERT INTO role_permissions (role_id, permission_code) VALUES (?, ?)", roleId, code);
        }
        return roleId;
    }

    /** 后台提交上架或改动（带最终审批人）。 */
    private ResultActions publish(String ticketType, RequestPostProcessor who) throws Exception {
        return mockMvc.perform(post("/api/v1/ticketing/ticket-types/" + ticketType + "/publish").with(who)
                .contentType(MediaType.APPLICATION_JSON).content("""
                        {"idempotency_key": "%s", "action": "publish", "reason": "通票配好上架", "final_approver_id": "%s"}"""
                        .formatted(key(), ticketApprover)));
    }

    private ResultActions ticketWrite(MockHttpServletRequestBuilder request, String body) throws Exception {
        return mockMvc.perform(request.with(session(operator, "platform_admin", "org_1")).contentType(MediaType.APPLICATION_JSON).content(body));
    }

    private String ticketStatus(String ticketType) {
        return jdbc.queryForObject("SELECT status FROM ticket_types WHERE id = ?", String.class, ticketType);
    }

    private int versionCount(String ticketType) {
        return jdbc.queryForObject("SELECT count(*) FROM ticket_type_rule_versions WHERE ticket_type_id = ?", Integer.class, ticketType);
    }

    private String versionStatus(String ticketType) {
        return jdbc.queryForObject("SELECT status FROM ticket_type_rule_versions WHERE ticket_type_id = ? AND status IN ('draft', 'pending_review')",
                String.class, ticketType);
    }

    private RequestPostProcessor session(String userId, String accountType, String organization) {
        return session(userId, accountType, organization, null);
    }

    private static RequestPostProcessor session(String userId, String accountType, String organization, String merchant) {
        return actor(new AccessActor(userId, userId, accountType, organization, merchant, "active"));
    }

    /** 最高权限本人（保留超管账号，组织 platform-company、无商户）。 */
    private static RequestPostProcessor master() {
        return actor(new AccessActor(SessionIssuer.MASTER_USER_ID, SessionIssuer.MASTER_USERNAME, SessionIssuer.MASTER_ACCOUNT_TYPE,
                "platform-company", null, "active"));
    }

    private static RequestPostProcessor actor(AccessActor actor) {
        return request -> {
            request.addHeader("X-Terminal-Type", "web");
            return authentication(new UsernamePasswordAuthenticationToken(actor, null,
                    List.of(new SimpleGrantedAuthority("ROLE_P0_STAFF")))).postProcessRequest(request);
        };
    }
}
