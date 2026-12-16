package com.complex.platform.settlement;

// 文件版本：V0.02

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.complex.platform.security.BrowserDeviceRegistry;
import com.complex.platform.support.TaxRateFixture;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.http.Cookie;
import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.Signature;
import java.time.LocalDate;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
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
 * 第十八批 DN 段第 696 条 696-R1 与控制席判定第 2、3、4 点：登记已开票、已红冲时原样存开票平台的结果，登记录错的经直接上级批准后改正。
 * 依据：PGM:302「涉税金额，包括……发票金额和红冲金额……平台必须原样保存依法形成的涉税结果」；BSM:1760「专业财税或开票系统依法形成的结果，作为平台对接、
 * 核对和留痕的依据」「保留凭证关联」；BSM:1750「本系统不自建开票引擎，只做状态对接与留痕」；JDN2-27（登记已开票发票号、实际开票金额、实际税额必填）、
 * JDN2-35（红冲时红字发票号、红冲金额、红冲税额原样登记）、JDN2-36（规矩 32、53、14：填理由、直接上级批准后改正并留痕；规矩 3 最高权限本人直接改）；
 * 规矩 48（没批的改正申请人能撤回，复核单一并撤掉）。
 *
 * <p>财务、直接上级走真实网页登录（prod 档，浏览器设备编号 Cookie），最高权限走 USB 签名破窗登录，都经真实授权链与真实复核接口；按前端蛇形键读。
 * 开票行由真实生成接口按一张已确认的月度结算单（门票综合服务费 100.00 元）出。固定在 2026 年 6 月，夹具随测试事务回滚。</p>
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
class SettlementInvoiceRegistrationJdbcTests {

    private static final LocalDate JUNE = LocalDate.of(2026, 6, 1);
    private static final String ITEMS = "/api/v1/settlement/invoice-items";
    private static final String PASSWORD = "b138-invoice-registration-probe-password";
    private static final KeyPair MASTER_KEY_PAIR = generateMasterKeyPair();

    @DynamicPropertySource
    static void masterPublicKey(DynamicPropertyRegistry registry) {
        registry.add("complex.auth.master.public-key",
                () -> Base64.getEncoder().encodeToString(MASTER_KEY_PAIR.getPublic().getEncoded()));
    }

    @Autowired private MockMvc mockMvc;
    @Autowired private ObjectMapper json;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private JdbcSettlementInvoiceRepository invoiceRepository;

    private final String s = String.valueOf(System.nanoTime());
    private final String project = "prj_b138sir_" + s;
    private final String finance = "usr_b138sir_fin_" + s;
    private final String boss = "usr_b138sir_boss_" + s;
    private final String other = "usr_b138sir_oth_" + s;
    private int seq;

    @BeforeEach
    void seed() {
        // 第十八批 DS 段第 698 条 698-R3：V863 停用出厂预填后，平台默认税率版本按真实配置造（TaxRateFixture）。
        TaxRateFixture.platformDefaults(jdbc);
        jdbc.update("INSERT INTO projects (id, venue_type, name, status, created_at, updated_at) VALUES (?, 'complex', ?, 'active', now(), now())",
                project, "开票登记综合体" + s);
        // 平台财务（登记开票结果、提交改正）与其直接上级（审批改正）；另一名财务没有直接上级。
        user(finance, "settlement.invoice.view", "settlement.invoice.manage");
        user(boss, "governance.supervisor_review.approve", "governance.supervisor_review.view");
        user(other, "settlement.invoice.view", "settlement.invoice.manage");
        jdbc.update("INSERT INTO org_hierarchy (user_id, superior_id) VALUES (?, ?)", finance, boss);
    }

    /**
     * 696-R1 ①（JDN2-27、JDN2-35）：登记已开票时发票号、实际开票金额、实际税额原样存，清单给出与系统计算数之差；红冲时红字发票号、红冲金额、红冲税额
     * 原样存（红字票金额为负），已开票那三项不动；导出同一取行方法带上这些数。修前清单没有这些键：断言即红。
     */
    @Test
    void issuedAndReversedKeepPlatformResultsAsIs() throws Exception {
        Session fin = webLogin(finance);
        String id = generateOne(fin);
        long systemTax = cent(row(fin, id), "vat_amount_cent");

        changeStatus(fin, id, issued("FP-696-" + s, 10_000, systemTax + 1)).andExpect(status().isOk());
        JsonNode row = row(fin, id);
        assertThat(row.path("invoice_no").asText()).isEqualTo("FP-696-" + s);
        assertThat(cent(row, "actual_amount_cent")).isEqualTo(10_000L);
        assertThat(cent(row, "actual_tax_cent")).isEqualTo(systemTax + 1);
        assertThat(cent(row, "amount_difference_cent")).as("实际开票金额−清单金额").isZero();
        assertThat(cent(row, "tax_difference_cent")).as("实际税额−系统计算税额").isEqualTo(1L);

        changeStatus(fin, id, reversed("FP-696-R-" + s, -10_000, -(systemTax + 1))).andExpect(status().isOk());
        row = row(fin, id);
        assertThat(row.path("status").asText()).isEqualTo("reversed");
        assertThat(row.path("red_invoice_no").asText()).isEqualTo("FP-696-R-" + s);
        assertThat(cent(row, "reversed_amount_cent")).isEqualTo(-10_000L);
        assertThat(cent(row, "reversed_tax_cent")).isEqualTo(-(systemTax + 1));
        assertThat(row.path("invoice_no").asText()).as("原蓝字发票号不动").isEqualTo("FP-696-" + s);
        assertThat(cent(row, "actual_tax_cent")).as("红冲不动已开票登记").isEqualTo(systemTax + 1);

        List<String> exported = SettlementInvoiceController.exportRow(invoiceRepository.list(project, JUNE, null, null, null, 50, 0).getFirst());
        assertThat(exported).contains("FP-696-R-" + s, "-100.00", "0.01");
    }

    /** 696-R1 ②（JDN2-27、JDN2-35）：已开票缺发票号、实际开票金额、实际税额任一或数不合理 400；已红冲缺红字发票号或红字金额不是负数 400；状态都不动。 */
    @Test
    void issuedAndReversedRequireAllThreeResults() throws Exception {
        Session fin = webLogin(finance);
        String id = generateOne(fin);

        expectInvalid(changeStatus(fin, id, "{\"status\":\"issued\",\"invoice_no\":\"FP-1\",\"actual_amount_cent\":10000}"));
        expectInvalid(changeStatus(fin, id, "{\"status\":\"issued\",\"actual_amount_cent\":10000,\"actual_tax_cent\":566}"));
        expectInvalid(changeStatus(fin, id, "{\"status\":\"issued\",\"invoice_no\":\"FP-1\",\"actual_tax_cent\":566}"));
        expectInvalid(changeStatus(fin, id, issued("FP-1", 10_000, -1)));
        assertThat(row(fin, id).path("status").asText()).isEqualTo("pending");

        changeStatus(fin, id, issued("FP-1", 10_000, 566)).andExpect(status().isOk());
        expectInvalid(changeStatus(fin, id, "{\"status\":\"reversed\",\"remark\":\"购方开错\",\"reversed_amount_cent\":-10000,\"reversed_tax_cent\":-566}"));
        expectInvalid(changeStatus(fin, id, reversed("FP-1-R", 10_000, -566)));
        assertThat(row(fin, id).path("status").asText()).isEqualTo("issued");
    }

    /**
     * 696-R1 ③（JDN2-36，规矩 32、53、14）：已开票登记的实际税额录错，财务填理由提交改正，进直接上级复核，批准前不动、同一行不能再提；直接上级批准后改正，
     * 改前改后都记在改正申请里并留痕。修前没有改正入口：提交断言即红。
     */
    @Test
    void correctionApprovedByDirectSuperiorKeepsBeforeAndAfter() throws Exception {
        Session fin = webLogin(finance);
        String id = generateOne(fin);
        changeStatus(fin, id, issued("FP-696C-" + s, 10_000, 656)).andExpect(status().isOk());

        JsonNode correction = data(correct(fin, id, "sic-a-" + s, "实际税额 566 元误填成 656 元", "FP-696C-" + s, 10_000, 566)
                .andExpect(status().isOk()));
        assertThat(correction.path("status").asText()).isEqualTo("pending_approval");
        assertThat(correction.path("registration").asText()).isEqualTo("issued");
        assertThat(cent(correction, "before_invoice_tax_cent")).isEqualTo(656L);
        assertThat(cent(correction, "after_invoice_tax_cent")).isEqualTo(566L);
        assertThat(correction.path("requested_by").asText()).isEqualTo(finance);
        String review = correction.path("review_id").asText();
        assertThat(review).isNotBlank();
        assertThat(cent(row(fin, id), "actual_tax_cent")).as("批准前不动").isEqualTo(656L);
        assertThat(row(fin, id).path("pending_correction_by").asText()).isEqualTo(finance);
        assertThat(body(correct(fin, id, "sic-b-" + s, "再提一次", "FP-696C-" + s, 10_000, 566).andExpect(status().isConflict()))
                .path("detail_code").asText()).isEqualTo("INVOICE_CORRECTION_PENDING");

        approve(webLogin(boss), review).andExpect(status().isOk());

        JsonNode row = row(fin, id);
        assertThat(cent(row, "actual_tax_cent")).isEqualTo(566L);
        assertThat(row.path("pending_correction_by").isNull()).isTrue();
        Map<String, Object> saved = jdbc.queryForMap("SELECT status, decided_by, before_invoice_tax_cent, after_invoice_tax_cent FROM settlement_invoice_corrections"
                + " WHERE id = ?", correction.path("id").asText());
        assertThat(saved).containsEntry("status", "approved").containsEntry("decided_by", boss)
                .containsEntry("before_invoice_tax_cent", 656L).containsEntry("after_invoice_tax_cent", 566L);
        assertThat(jdbc.queryForObject("SELECT metadata->>'before_invoice_tax_cent' || '→' || (metadata->>'after_invoice_tax_cent') FROM audit_events"
                + " WHERE event_name = 'settlement.invoice.corrected' AND business_id = ?", String.class, id)).isEqualTo("656→566");
    }

    /** 696-R1 ④（规矩 3；JDN2-36）：最高权限本人改正已红冲登记直接生效、不建复核单；没有直接上级的财务提交改正 409（无人可批）。 */
    @Test
    void masterCorrectsDirectlyAndNoSuperiorCannotRequest() throws Exception {
        Session fin = webLogin(finance);
        String id = generateOne(fin);
        changeStatus(fin, id, issued("FP-696M-" + s, 10_000, 566)).andExpect(status().isOk());
        changeStatus(fin, id, reversed("FP-696M-R1-" + s, -10_000, -566)).andExpect(status().isOk());

        assertThat(body(correct(webLogin(other), id, "sic-o-" + s, "红字票号录错", "FP-696M-R2-" + s, -10_000, -566)
                .andExpect(status().isConflict())).path("detail_code").asText()).isEqualTo("INVOICE_CORRECTION_NO_APPROVER");

        JsonNode correction = data(correct(masterLogin(), id, "sic-m-" + s, "红字票号录错", "FP-696M-R2-" + s, -10_000, -566)
                .andExpect(status().isOk()));
        assertThat(correction.path("status").asText()).isEqualTo("approved");
        assertThat(correction.path("registration").asText()).isEqualTo("reversed");
        assertThat(correction.path("review_id").isNull()).isTrue();
        assertThat(correction.path("before_invoice_no").asText()).isEqualTo("FP-696M-R1-" + s);
        JsonNode row = row(fin, id);
        assertThat(row.path("red_invoice_no").asText()).isEqualTo("FP-696M-R2-" + s);
        assertThat(row.path("invoice_no").asText()).as("蓝字票号不动").isEqualTo("FP-696M-" + s);
    }

    /** 696-R1 ⑤（规矩 48）：改正没批之前申请人能撤回，复核单一并撤掉；别人撤回 403；撤回后登记不动、可以重新提交。 */
    @Test
    void requesterWithdrawsPendingCorrection() throws Exception {
        Session fin = webLogin(finance);
        String id = generateOne(fin);
        changeStatus(fin, id, issued("FP-696W-" + s, 10_000, 656)).andExpect(status().isOk());
        JsonNode correction = data(correct(fin, id, "sic-w-" + s, "实际税额录错", "FP-696W-" + s, 10_000, 566).andExpect(status().isOk()));

        assertThat(body(postAs(webLogin(other), ITEMS + "/" + id + "/corrections/withdraw", "{\"idempotency_key\":\"sic-wo-" + s + "\"}")
                .andExpect(status().isForbidden())).path("detail_code").asText()).isEqualTo("INVOICE_CORRECTION_NOT_REQUESTER");
        JsonNode withdrawn = data(postAs(fin, ITEMS + "/" + id + "/corrections/withdraw", "{\"idempotency_key\":\"sic-ww-" + s + "\"}")
                .andExpect(status().isOk()));
        assertThat(withdrawn.path("status").asText()).isEqualTo("withdrawn");
        assertThat(jdbc.queryForObject("SELECT review_status FROM supervisor_review_decisions WHERE review_id = ?", String.class,
                correction.path("review_id").asText())).isEqualTo("withdrawn");
        JsonNode row = row(fin, id);
        assertThat(cent(row, "actual_tax_cent")).isEqualTo(656L);
        assertThat(row.path("pending_correction_by").isNull()).isTrue();
        correct(fin, id, "sic-w2-" + s, "实际税额录错", "FP-696W-" + s, 10_000, 566).andExpect(status().isOk());
    }

    /**
     * R1 意见 4（JDN2-36，规矩 32、53）：已开票登记录错、随后又登记了红冲的行，改正时选蓝字票登记（registration=issued），直接上级批准后只改发票号、
     * 实际开票金额、实际税额，红字三项不动，改前改后记在改正申请里。修前随行状态只能改红字票登记：断言即红。
     */
    @Test
    void reversedRowCorrectsIssuedRegistrationWhenChosen() throws Exception {
        Session fin = webLogin(finance);
        String id = generateOne(fin);
        changeStatus(fin, id, issued("FP-R1B-" + s, 10_000, 656)).andExpect(status().isOk());
        changeStatus(fin, id, reversed("FP-R1B-R-" + s, -10_000, -656)).andExpect(status().isOk());

        JsonNode correction = data(correct(fin, id, "sic-rb-" + s, "蓝字票发票号与税额录错", "issued", "FP-R1B2-" + s, 9_900, 566)
                .andExpect(status().isOk()));
        assertThat(correction.path("registration").asText()).isEqualTo("issued");
        assertThat(correction.path("before_invoice_no").asText()).isEqualTo("FP-R1B-" + s);
        assertThat(cent(correction, "before_invoice_amount_cent")).isEqualTo(10_000L);
        assertThat(cent(correction, "before_invoice_tax_cent")).isEqualTo(656L);

        approve(webLogin(boss), correction.path("review_id").asText()).andExpect(status().isOk());

        JsonNode row = row(fin, id);
        assertThat(row.path("status").asText()).isEqualTo("reversed");
        assertThat(row.path("invoice_no").asText()).isEqualTo("FP-R1B2-" + s);
        assertThat(cent(row, "actual_amount_cent")).isEqualTo(9_900L);
        assertThat(cent(row, "actual_tax_cent")).isEqualTo(566L);
        assertThat(row.path("red_invoice_no").asText()).as("红字三项不动").isEqualTo("FP-R1B-R-" + s);
        assertThat(cent(row, "reversed_amount_cent")).isEqualTo(-10_000L);
        assertThat(cent(row, "reversed_tax_cent")).isEqualTo(-656L);
        assertThat(jdbc.queryForMap("SELECT registration, status, before_invoice_no, after_invoice_no, before_invoice_amount_cent,"
                + " after_invoice_amount_cent, before_invoice_tax_cent, after_invoice_tax_cent FROM settlement_invoice_corrections WHERE id = ?",
                correction.path("id").asText()))
                .containsEntry("registration", "issued").containsEntry("status", "approved")
                .containsEntry("before_invoice_no", "FP-R1B-" + s).containsEntry("after_invoice_no", "FP-R1B2-" + s)
                .containsEntry("before_invoice_amount_cent", 10_000L).containsEntry("after_invoice_amount_cent", 9_900L)
                .containsEntry("before_invoice_tax_cent", 656L).containsEntry("after_invoice_tax_cent", 566L);
    }

    /** R1 意见 4：已开票的行还没有红字票登记，选 registration=reversed 400 VALIDATION_FAILED（中文提示），不建改正申请、登记不动。 */
    @Test
    void issuedRowCannotChooseReversedRegistration() throws Exception {
        Session fin = webLogin(finance);
        String id = generateOne(fin);
        changeStatus(fin, id, issued("FP-R1I-" + s, 10_000, 656)).andExpect(status().isOk());

        JsonNode error = body(correct(fin, id, "sic-ri-" + s, "税额录错", "reversed", "FP-R1I-" + s, 10_000, 566)
                .andExpect(status().isBadRequest()));
        assertThat(error.path("detail_code").asText()).isEqualTo("VALIDATION_FAILED");
        assertThat(error.path("message").asText()).isEqualTo("已开票的行还没有红字票登记，只能改正蓝字票登记");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM settlement_invoice_corrections WHERE item_id = ?", Integer.class, id)).isZero();
        JsonNode row = row(fin, id);
        assertThat(row.path("invoice_no").asText()).isEqualTo("FP-R1I-" + s);
        assertThat(cent(row, "actual_tax_cent")).isEqualTo(656L);
    }

    // ---------------------------------------------------------------- 夹具

    /** 一张已确认的 2026 年 6 月结算单（门票综合服务费 100.00 元），经真实生成接口出一行开票清单；返回该行编号。 */
    private String generateOne(Session who) throws Exception {
        String bill = "sb_b138sir_" + (++seq) + "_" + s;
        jdbc.update("INSERT INTO settlement_bills (id, project_id, period_start, period_end, comp_service_fee_exclusive_cent, distribution_method, status)"
                + " VALUES (?, ?, ?, ?, 10000, 'by_rank_tier', 'confirmed')", bill, project, JUNE, JUNE.withDayOfMonth(30));
        assertThat(data(postAs(who, ITEMS + "/generate?billId=" + bill, "{}").andExpect(status().isOk())).asInt()).isEqualTo(1);
        return jdbc.queryForObject("SELECT id FROM settlement_invoice_items WHERE bill_id = ?", String.class, bill);
    }

    private static String issued(String invoiceNo, long amount, long tax) {
        return "{\"status\":\"issued\",\"invoice_no\":\"" + invoiceNo + "\",\"actual_amount_cent\":" + amount + ",\"actual_tax_cent\":" + tax + "}";
    }

    private static String reversed(String redInvoiceNo, long amount, long tax) {
        return "{\"status\":\"reversed\",\"remark\":\"购方开错\",\"red_invoice_no\":\"" + redInvoiceNo + "\",\"reversed_amount_cent\":" + amount
                + ",\"reversed_tax_cent\":" + tax + "}";
    }

    private ResultActions changeStatus(Session who, String id, String content) throws Exception {
        return postAs(who, ITEMS + "/" + id + "/status", content);
    }

    /** 开票清单页「改正登记」的真实请求形状（蛇形键）。 */
    private ResultActions correct(Session who, String id, String key, String reason, String invoiceNo, long amount, long tax) throws Exception {
        return postAs(who, ITEMS + "/" + id + "/corrections", "{\"idempotency_key\":\"" + key + "\",\"reason\":\"" + reason + "\",\"invoice_no\":\""
                + invoiceNo + "\",\"invoice_amount_cent\":" + amount + ",\"invoice_tax_cent\":" + tax + "}");
    }

    /** 已红冲行先选改哪一次登记（registration）的真实请求形状。 */
    private ResultActions correct(Session who, String id, String key, String reason, String registration, String invoiceNo, long amount, long tax)
            throws Exception {
        return postAs(who, ITEMS + "/" + id + "/corrections", "{\"idempotency_key\":\"" + key + "\",\"reason\":\"" + reason
                + "\",\"registration\":\"" + registration + "\",\"invoice_no\":\"" + invoiceNo + "\",\"invoice_amount_cent\":" + amount
                + ",\"invoice_tax_cent\":" + tax + "}");
    }

    private ResultActions approve(Session who, String review) throws Exception {
        return postAs(who, "/api/v1/platform/supervisor-review/" + review + "/approve",
                "{\"decision\":\"approved\",\"comment\":\"已核对开票平台结果\",\"idempotency_key\":\"sic-ap-" + System.nanoTime() + "\"}");
    }

    /** 该行在开票清单列表里的样子（前端蛇形键）。 */
    private JsonNode row(Session who, String id) throws Exception {
        JsonNode items = data(getAs(who, ITEMS + "?projectId=" + project + "&periodStart=" + JUNE + "&size=200").andExpect(status().isOk()))
                .path("items");
        for (JsonNode item : items) {
            if (id.equals(item.path("id").asText())) {
                return item;
            }
        }
        throw new AssertionError("清单里没有 " + id);
    }

    private static long cent(JsonNode node, String key) {
        assertThat(node.path(key).isNumber()).as(key + " 是数").isTrue();
        return node.path(key).asLong();
    }

    private void expectInvalid(ResultActions result) throws Exception {
        assertThat(body(result.andExpect(status().isBadRequest())).path("detail_code").asText()).isEqualTo("VALIDATION_FAILED");
    }

    /** 建平台账号（角色名中文加纯数字后缀）；网页登录口令只用于本测试。 */
    private void user(String id, String... permissions) {
        String role = "role_" + id;
        jdbc.update("INSERT INTO roles (id, role_name, description, data_scope, status, created_at)"
                + " VALUES (?, ?, '第696条开票登记回归', 'project', 'active', now())", role, "开票登记回归" + (++seq) + s);
        for (String code : permissions) {
            jdbc.update("INSERT INTO role_permissions (role_id, permission_code) VALUES (?, ?)", role, code);
        }
        jdbc.update("INSERT INTO access_users (id, username, account_type, organization_id, merchant_id, status, created_at)"
                + " VALUES (?, ?, 'platform_admin', 'platform-company', NULL, 'active', now())", id, id);
        jdbc.update("""
                INSERT INTO auth_credentials (user_id, password_hash, password_algo, failed_attempt_count, locked_until,
                                              password_changed_at, status, created_at, updated_at)
                VALUES (?, ?, 'bcrypt', 0, NULL, now(), 'active', now(), now())
                """, id, new BCryptPasswordEncoder(10).encode(PASSWORD));
        jdbc.update("INSERT INTO user_roles (user_id, role_id) VALUES (?, ?)", id, role);
    }

    private ResultActions getAs(Session who, String url) throws Exception {
        return mockMvc.perform(get(url).cookie(who.cookies()).header("X-Terminal-Type", "web"));
    }

    private ResultActions postAs(Session who, String url, String content) throws Exception {
        return mockMvc.perform(post(url).cookie(who.cookies()).header("X-XSRF-TOKEN", who.csrf().getValue()).header("X-Terminal-Type", "web")
                .contentType(MediaType.APPLICATION_JSON).content(content));
    }

    private JsonNode body(ResultActions result) throws Exception {
        return json.readTree(result.andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8));
    }

    private JsonNode data(ResultActions result) throws Exception {
        return body(result).path("data");
    }

    private Session webLogin(String loginName) throws Exception {
        MvcResult login = mockMvc.perform(post("/api/v1/auth/login").contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsString(Map.of("login_name", loginName, "password", PASSWORD))))
                .andExpect(status().isOk())
                .andReturn();
        return new Session(login.getResponse().getCookie("admin_access_token"), login.getResponse().getCookie("XSRF-TOKEN"),
                login.getResponse().getCookie(BrowserDeviceRegistry.COOKIE));
    }

    /** 最高权限：USB 签名破窗登录（同 InvoiceSubjectRuleJdbcTests）。 */
    private Session masterLogin() throws Exception {
        MvcResult challenge = mockMvc.perform(post("/api/v1/auth/master/challenge")).andExpect(status().isOk()).andReturn();
        String text = json.readTree(challenge.getResponse().getContentAsString()).at("/data/challenge").asText();
        Signature signer = Signature.getInstance("Ed25519");
        signer.initSign(MASTER_KEY_PAIR.getPrivate());
        signer.update(text.getBytes(StandardCharsets.UTF_8));
        MvcResult login = mockMvc.perform(post("/api/v1/auth/master/login").contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsString(Map.of("challenge", text, "signature", Base64.getEncoder().encodeToString(signer.sign())))))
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
