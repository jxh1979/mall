package com.complex.platform.settlement;

// 文件版本：V0.02

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.authentication;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.complex.platform.access.AccessActor;
import com.complex.platform.auth.SessionIssuer;
import com.complex.platform.common.Hashing;
import com.complex.platform.support.StaffRequestFixture;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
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
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * 第十八批 DH 段第 395 条 EC-R10（2026-12-03 EC-Q5a「收不回时酒吧也退回」；EC-Q5a-1「只有卡座提成追溯扣回转成的员工应收出这个按钮」；EC-Q5a-2「随时能点」；
 * EC-Q5a-3「不审批，点了就生效；已被日结锁住的也照样直接确认」；EC-Q5a-4「理由必填，附件可选」；EC-Q5a-5「可以填金额……其余继续追」；EC-Q5a-6「最高权限能撤」；
 * EC-Q5a-10「款项名后加（已转坏账 200.00 元）」）：离职员工提成追收转坏账、撤销与记录，经真实接口（蛇形键）与真实授权链，夹具随测试事务回滚。
 *
 * <p>应收链原始行直接落库（形状同 CommissionRetroRecovery#bookReceivables：source_type staff_retro_recovery、往来对方＝员工账号、不挂商户、来源逐台账行
 * arap_src_rr_）；两行台账 L1 15000（先）、L2 5000（后），合计应收 20000。</p>
 */
@SpringBootTest(properties = {
        "spring.datasource.url=${COMPLEX_DATABASE_URL:jdbc:postgresql://127.0.0.1:5432/complex_test}",
        "spring.datasource.username=${COMPLEX_DATABASE_USERNAME:complex}",
        "spring.datasource.password=${COMPLEX_DATABASE_PASSWORD:complex_dev_pwd}"
})
@AutoConfigureMockMvc
@Transactional
class FinanceArApRetroBadDebtTests {

    private static final String LABEL = "离职员工坏账员工的提成（卡座提成费率追溯追收）";

    @Autowired private MockMvc mockMvc;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private PlatformTransactionManager transactions;
    @Autowired private com.complex.platform.common.crypto.PiiCipher pii;

    private final ObjectMapper json = new ObjectMapper();
    private final String s = UUID.randomUUID().toString().replace("-", "").substring(0, 10);
    private final String projectA = "prj_bd_a_" + s;
    private final String projectB = "prj_bd_b_" + s;
    private final String user = "usr_bd_emp_" + s;
    private final String app = "scra_bd_" + s;
    private final String root = "arap_rta_bd_" + s;
    private final String l1 = "scr_bd_1_" + s;
    private final String l2 = "scr_bd_2_" + s;
    private RequestPostProcessor financeA;
    private RequestPostProcessor financeB;
    private int seq;

    @BeforeEach
    void seed() {
        for (String project : List.of(projectA, projectB)) {
            jdbc.update("INSERT INTO projects (id, venue_type, name, status, created_at, updated_at) VALUES (?, 'complex', ?, 'active', now(), now())",
                    project, "坏账综合体" + project);
        }
        jdbc.update("INSERT INTO access_users (id, username, account_type, organization_id, merchant_id, status, created_at)"
                + " VALUES (?, ?, 'staff', ?, NULL, 'disabled', now())", user, user, projectA);
        jdbc.update("INSERT INTO staff_profiles (id, project_id, user_id, name, registration_status, status, employment_status, created_at, updated_at)"
                + " VALUES (?, ?, ?, '坏账员工', 'approved', 'active', 'departed', now(), now())", "stf_bd_" + s, projectA, user);
        jdbc.update("INSERT INTO settlement_config_retro_applications (id, config_type, config_id, retro_from, retro_to, reason, status, submitted_by,"
                + " reason_category) VALUES (?, 'commission_rate', 'bcrc_bd', DATE '2026-10-01', DATE '2026-10-31', '坏账夹具', 'executed', ?,"
                + " 'late_contract')", app, user);
        ledger(l1, -15000, "2026-11-01T10:00:00+08:00");
        ledger(l2, -5000, "2026-11-02T10:00:00+08:00");
        item(root, "追溯调整-BD" + s, "staff_retro_recovery", 20000, projectA);
        source(root, "arap_src_rr_bd1_" + s, l1, 15000);
        source(root, "arap_src_rr_bd2_" + s, l2, 5000);
        StaffRequestFixture fixture = new StaffRequestFixture(jdbc);
        financeA = fixture.staff("usr_bd_fa_" + s, "staff", projectA, null, "finance.ar_ap.manage", "finance.ar_ap.view",
                "finance.payment.register");
        financeB = fixture.staff("usr_bd_fb_" + s, "staff", projectB, null, "finance.ar_ap.manage", "finance.ar_ap.view");
    }

    @AfterEach
    void clear() {
        SecurityContextHolder.clearContext();
    }

    // EC-Q5a-3：原行已被日结锁定也照转；原行不动，新行不继承锁、会计期间＝转坏账当月。转坏账里加回 requireNotLocked 即 409 DAY_CLOSE_LOCKED。
    @Test
    void lockedItemStillWrittenOff() throws Exception {
        String close = "fdc_bd_" + s;
        jdbc.update("INSERT INTO finance_daily_closes(id,business_date,scope_type,scope_id,status,locked_at,created_at)"
                + " VALUES (?, DATE '2026-11-05', 'project', ?, 'locked', now(), now())", close, projectA);
        jdbc.update("UPDATE ar_ap_items SET locked_day_close_id = ? WHERE id = ?", close, root);
        Map<String, Object> before = jdbc.queryForMap("SELECT amount_cent, paid_amount_cent, unpaid_amount_cent, status, locked_day_close_id"
                + " FROM ar_ap_items WHERE id = ?", root);
        writeOff(financeA, key(), 20000, "员工失联，确认收不回").andExpect(status().isOk());
        assertThat(jdbc.queryForMap("SELECT amount_cent, paid_amount_cent, unpaid_amount_cent, status, locked_day_close_id FROM ar_ap_items"
                + " WHERE id = ?", root)).isEqualTo(before);
        assertThat(jdbc.queryForList("SELECT locked_day_close_id FROM ar_ap_items WHERE origin_item_id = ?", root)).hasSize(1)
                .allSatisfy(row -> assertThat(row.get("locked_day_close_id")).isNull());
        assertThat(jdbc.queryForObject("SELECT accounting_period FROM ar_ap_items WHERE origin_item_id = ?", String.class, root))
                .isEqualTo(java.time.YearMonth.now(java.time.ZoneId.of("Asia/Shanghai")).toString());
    }

    // E1-R17（应收应付台账页来源类型列与详情显示 displayLabel）、EC-R6：台账列表接口 listArApItems 每行带款项中文名 display_label；
    //   ArApItemRecord.displayLabel 挡在 JSON 外即红。
    @Test
    void ledgerListCarriesDisplayLabel() throws Exception {
        mockMvc.perform(get("/api/v1/finance/ar-ap-items").with(financeA)).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.items[?(@.id == '" + root + "')].display_label").value(LABEL));
    }

    // EC-Q5a-4：理由空白 400 且不落行、记一条失败留痕；不带附件成功；带不存在的附件 400。
    @Test
    void reasonRequiredAttachmentOptional() throws Exception {
        writeOff(financeA, key(), 1000, "   ").andExpect(status().isBadRequest()).andExpect(jsonPath("$.detail_code").value("VALIDATION_FAILED"));
        assertThat(records()).isZero();
        assertThat(failures()).isEqualTo(1);
        mockMvc.perform(post(url()).with(financeA).contentType(MediaType.APPLICATION_JSON).content("{\"idempotency_key\":\"" + key()
                + "\",\"amount_cent\":1000,\"reason\":\"收不回\",\"evidence_attachment_ids\":[\"att_missing_" + s + "\"]}"))
                .andExpect(status().isBadRequest());
        assertThat(records()).isZero();
        writeOff(financeA, key(), 1000, "收不回").andExpect(status().isOk()).andExpect(jsonPath("$.data.evidence_attachment_ids").isEmpty());
        String attachment = upload();
        mockMvc.perform(post(url()).with(financeA).contentType(MediaType.APPLICATION_JSON).content("{\"idempotency_key\":\"" + key()
                + "\",\"amount_cent\":1000,\"reason\":\"收不回\",\"evidence_attachment_ids\":[\"" + attachment + "\"]}"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.evidence_attachment_ids[0]").value(attachment));
        assertThat(records()).isEqualTo(2);
    }

    // EC-Q5a-5：金额 0 或超过现行未收 400、不落行。
    @Test
    void amountValidated() throws Exception {
        writeOff(financeA, key(), 0, "收不回").andExpect(status().isBadRequest());
        writeOff(financeA, key(), 20001, "收不回").andExpect(status().isBadRequest()).andExpect(jsonPath("$.detail_code").value("VALIDATION_FAILED"));
        assertThat(records()).isZero();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM ar_ap_items WHERE origin_item_id = ?", Integer.class, root)).isZero();
    }

    // V344 红冲：已收 5000 后转 15000——冲正行三列取反，重述行 5000 已收 5000 结清；逐行来源合计 15000（先摊 L1）。
    @Test
    void partialCollectedThenWrittenOff() throws Exception {
        pay(root, 5000).andExpect(status().isOk());
        writeOff(financeA, key(), 15000, "收不回").andExpect(status().isOk());
        assertThat(rows()).containsExactlyInAnyOrder("arap_rux|-20000|-5000|-15000|reversed|" + LABEL + "（已转坏账 150.00 元）",
                "arap_rus|5000|5000|0|settled|" + LABEL + "（已转坏账 150.00 元）");
        assertThat(allocations()).containsExactly(l1 + "|15000");
    }

    // EC-Q5a-5「其余继续追」：转 8000 → 重述行 12000 待收；对原始行再转 → 沿链取重述行；原始行登记收款 409 AR_AP_ITEM_REVERSED 由现有闸负责。
    @Test
    void partialThenRestCollected() throws Exception {
        writeOff(financeA, key(), 8000, "收不回").andExpect(status().isOk());
        assertThat(rows()).contains("arap_rus|12000|0|12000|pending_collection|" + LABEL + "（已转坏账 80.00 元）");
        assertThat(allocations()).containsExactly(l1 + "|8000");
        String rest = jdbc.queryForObject("SELECT id FROM ar_ap_items WHERE origin_item_id = ? AND id LIKE 'arap\\_rus\\_%'", String.class, root);
        pay(rest, 12000).andExpect(status().isOk());
        assertThat(jdbc.queryForObject("SELECT status FROM ar_ap_items WHERE id = ?", String.class, rest)).isEqualTo("settled");
        pay(root, 100).andExpect(status().isConflict()).andExpect(jsonPath("$.detail_code").value("AR_AP_ITEM_REVERSED"));
    }

    // EC-Q5a-7：整笔转完后对原应收登记收款 → 409 AR_AP_ITEM_REVERSED。
    @Test
    void paymentAfterFullWriteOffRejected() throws Exception {
        writeOff(financeA, key(), 20000, "收不回").andExpect(status().isOk());
        pay(root, 100).andExpect(status().isConflict()).andExpect(jsonPath("$.detail_code").value("AR_AP_ITEM_REVERSED"));
    }

    /**
     * 作废与转坏账同一把员工锁串行（应收 3500：A 行 2500、B 行 1000）：模拟作废 A 的事务持员工锁、锁住原行并已写冲正行与重述行（未收 1000）但未提交，
     * 此时发起转坏账 1000；作废提交后转坏账按重述行记账——arap_rux_ 只有一条且回指作废的 arap_rts_ 行，不追加 arap_rus_；换幂等键再转 409 AR_AP_ITEM_REVERSED。
     * 本例要真实并发，夹具提交入库（ar_ap_items 禁删、留在库里，编号带随机后缀不撞）。
     */
    @Test
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    void voidAndWriteOffSerialized() throws Exception {
        String root2 = "arap_rta_bd2_" + s;
        String la = "scr_bd_a_" + s;
        String lb = "scr_bd_b_" + s;
        ledger(la, -2500, "2026-11-03T10:00:00+08:00");
        ledger(lb, -1000, "2026-11-04T10:00:00+08:00");
        item(root2, "追溯调整-BD2" + s, "staff_retro_recovery", 3500, projectA);
        source(root2, "arap_src_rr_bda_" + s, la, 2500);
        source(root2, "arap_src_rr_bdb_" + s, lb, 1000);
        String code = Hashing.idempotencyCode("scrv_" + Hashing.idempotencyCode(la));
        String rts = "arap_rts_" + code;
        java.util.concurrent.CountDownLatch locked = new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.CountDownLatch release = new java.util.concurrent.CountDownLatch(1);
        Thread voiding = new Thread(() -> new TransactionTemplate(transactions).executeWithoutResult(tx -> {
            jdbc.query("SELECT pg_advisory_xact_lock(hashtextextended('staff-payroll:' || ?, 0))", rs -> { }, user);
            jdbc.queryForList("SELECT id FROM ar_ap_items WHERE id = ? FOR UPDATE", root2);
            jdbc.update("INSERT INTO ar_ap_items (id, item_no, direction, counterparty_id, source_type, source_id, amount_cent, paid_amount_cent,"
                    + " unpaid_amount_cent, currency, due_date, accounting_period, status, created_at, updated_at, merchant_id, project_id, display_label,"
                    + " origin_item_id) VALUES (?, ?, 'receivable', ?, 'staff_retro_recovery', ?, -3500, 0, -3500, 'CNY', DATE '2026-12-05', '2026-12',"
                    + " 'reversed', now(), now(), NULL, ?, ?, ?)", "arap_rtx_" + code, "追溯冲回-" + code, user, "pay_bd_" + root2, projectA, LABEL, root2);
            jdbc.update("INSERT INTO ar_ap_items (id, item_no, direction, counterparty_id, source_type, source_id, amount_cent, paid_amount_cent,"
                    + " unpaid_amount_cent, currency, due_date, accounting_period, status, created_at, updated_at, merchant_id, project_id, display_label,"
                    + " origin_item_id) VALUES (?, ?, 'receivable', ?, 'staff_retro_recovery', ?, 1000, 0, 1000, 'CNY', DATE '2026-12-05', '2026-12',"
                    + " 'pending_collection', now(), now(), NULL, ?, ?, ?)", rts, "追溯调整-" + code, user, "pay_bd_" + root2, projectA, LABEL, root2);
            jdbc.update("INSERT INTO ar_ap_item_sources (id, ar_ap_item_id, source_type, source_id, amount_cent, created_at)"
                    + " VALUES (?, ?, 'staff_commission_ledger', ?, 2500, now())", "arap_src_arap_rtx_" + code, "arap_rtx_" + code,
                    "scrv_" + Hashing.idempotencyCode(la));
            locked.countDown();
            try {
                release.await(20, java.util.concurrent.TimeUnit.SECONDS);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            }
        }));
        voiding.start();
        assertThat(locked.await(20, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
        java.util.concurrent.atomic.AtomicReference<org.springframework.test.web.servlet.MvcResult> result = new java.util.concurrent.atomic.AtomicReference<>();
        Thread writing = new Thread(() -> {
            try {
                result.set(mockMvc.perform(post("/api/v1/finance/ar-ap-items/" + root2 + "/bad-debts").with(financeA)
                        .contentType(MediaType.APPLICATION_JSON).content(body("bd-serial-" + s, 1000, "收不回"))).andReturn());
            } catch (Exception error) {
                throw new IllegalStateException(error);
            }
        });
        writing.start();
        for (int i = 0; i < 50 && jdbc.queryForObject("SELECT count(*) FROM pg_locks WHERE locktype = 'advisory' AND NOT granted", Integer.class) == 0; i++) {
            Thread.sleep(100);
        }
        release.countDown();
        voiding.join(20000);
        writing.join(20000);
        assertThat(result.get().getResponse().getStatus()).isEqualTo(200);
        assertThat(jdbc.queryForList("SELECT origin_item_id FROM ar_ap_items WHERE id LIKE 'arap\\_rux\\_%' AND origin_item_id IN (?, ?)",
                String.class, root2, rts)).containsExactly(rts);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM ar_ap_items WHERE id LIKE 'arap\\_rus\\_%' AND origin_item_id IN (?, ?)",
                Integer.class, root2, rts)).isZero();
        mockMvc.perform(post("/api/v1/finance/ar-ap-items/" + root2 + "/bad-debts").with(financeA).contentType(MediaType.APPLICATION_JSON)
                .content(body("bd-serial-2-" + s, 100, "收不回"))).andExpect(status().isConflict())
                .andExpect(jsonPath("$.detail_code").value("AR_AP_ITEM_REVERSED"));
    }

    // EC-Q5a-1：别的来源（合同应收、手录员工提成应收）409 AR_AP_ITEM_BAD_DEBT_NOT_ALLOWED、不落行、失败留痕一条。
    @Test
    void nonRetroItemRejected() throws Exception {
        for (String type : List.of("contract", "employee_commission")) {
            String other = "arap_bd_" + type + "_" + s;
            item(other, "BD-" + type + "-" + s, type, 3000, projectA);
            mockMvc.perform(post("/api/v1/finance/ar-ap-items/" + other + "/bad-debts").with(financeA).contentType(MediaType.APPLICATION_JSON)
                            .content(body(key(), 1000, "收不回")))
                    .andExpect(status().isConflict()).andExpect(jsonPath("$.detail_code").value("AR_AP_ITEM_BAD_DEBT_NOT_ALLOWED"));
        }
        assertThat(records()).isZero();
        assertThat(failures()).isEqualTo(2);
    }

    @Test
    void settledItemRejected() throws Exception {
        jdbc.update("UPDATE ar_ap_items SET paid_amount_cent = 20000, unpaid_amount_cent = 0, status = 'settled' WHERE id = ?", root);
        writeOff(financeA, key(), 1000, "收不回").andExpect(status().isConflict()).andExpect(jsonPath("$.detail_code").value("AR_AP_ITEM_SETTLED"));
        assertThat(records()).isZero();
    }

    // 已收 0 时整笔转完，链上没有现行行：换幂等键再提 409 AR_AP_ITEM_REVERSED、不落行。
    @Test
    void noCurrentRowRejected() throws Exception {
        writeOff(financeA, key(), 20000, "收不回").andExpect(status().isOk());
        assertThat(rows()).containsExactly("arap_rux|-20000|0|-20000|reversed|" + LABEL + "（已转坏账 200.00 元）");
        writeOff(financeA, key(), 1000, "收不回").andExpect(status().isConflict()).andExpect(jsonPath("$.detail_code").value("AR_AP_ITEM_REVERSED"));
        assertThat(records()).isEqualTo(1);
    }

    // 范围闸在幂等之前：B 综合体财务 403 后，A 的财务用同一幂等键照常成功；商户账号即使有 finance.ar_ap.manage 也 403 CROSS_MERCHANT_FORBIDDEN；最高权限可转。
    @Test
    void otherProjectForbiddenBeforeIdempotency() throws Exception {
        String shared = key();
        writeOff(financeB, shared, 1000, "收不回").andExpect(status().isForbidden()).andExpect(jsonPath("$.detail_code").value("CROSS_PROJECT_FORBIDDEN"));
        writeOff(financeA, shared, 1000, "收不回").andExpect(status().isOk());
        String merchant = "mer_bd_" + s;
        jdbc.update("INSERT INTO merchants (id, merchant_name, merchant_type, project_id, status, created_at, updated_at)"
                + " VALUES (?, '坏账酒吧', 'bar', ?, 'active', now(), now())", merchant, projectA);
        RequestPostProcessor merchantFinance = new StaffRequestFixture(jdbc).staff("usr_bd_mer_" + s, "merchant", projectA, merchant,
                "finance.ar_ap.manage");
        writeOff(merchantFinance, key(), 1000, "收不回").andExpect(status().isForbidden())
                .andExpect(jsonPath("$.detail_code").value("CROSS_MERCHANT_FORBIDDEN"));
        writeOff(master(), key(), 1000, "收不回").andExpect(status().isOk());
        assertThat(records()).isEqualTo(2);
    }

    // 同幂等键重放不增行、不再写来源与记录。
    @Test
    void replayDoesNotDoubleBook() throws Exception {
        String same = key();
        String first = read(writeOff(financeA, same, 3000, "收不回").andExpect(status().isOk())).path("data").path("id").asText();
        String again = read(writeOff(financeA, same, 3000, "收不回").andExpect(status().isOk())).path("data").path("id").asText();
        assertThat(again).isEqualTo(first);
        assertThat(records()).isEqualTo(1);
        assertThat(rows()).hasSize(2);
        assertThat(allocations()).containsExactly(l1 + "|3000");
    }

    // EC-Q5a-6：有 finance.ar_ap.manage 的财务撤销 403 MASTER_AUTHORITY_REQUIRED；最高权限撤销后记撤销人、时间与重述行，现行未收加回、款项名去掉后缀。
    @Test
    void revokeOnlyByMaster() throws Exception {
        String id = read(writeOff(financeA, key(), 8000, "收不回").andExpect(status().isOk())).path("data").path("id").asText();
        revoke(financeA, id, key()).andExpect(status().isForbidden()).andExpect(jsonPath("$.detail_code").value("MASTER_AUTHORITY_REQUIRED"));
        assertThat(jdbc.queryForObject("SELECT revoked_at IS NULL FROM staff_retro_bad_debts WHERE id = ?", Boolean.class, id)).isTrue();
        revoke(master(), id, key()).andExpect(status().isOk()).andExpect(jsonPath("$.data.revoked_at").isNotEmpty());
        Map<String, Object> record = jdbc.queryForMap("SELECT revoked_by, revoke_item_id FROM staff_retro_bad_debts WHERE id = ?", id);
        assertThat(record.get("revoked_by")).isEqualTo(SessionIssuer.MASTER_USER_ID);
        assertThat((String) record.get("revoke_item_id")).startsWith("arap_rvs_");
        assertThat(currentUnpaid()).isEqualTo(20000L);
        assertThat(jdbc.queryForObject("SELECT display_label FROM ar_ap_items WHERE id = ?", String.class, record.get("revoke_item_id")))
                .isEqualTo(LABEL);
    }

    @Test
    void revokeTwiceRejected() throws Exception {
        String id = read(writeOff(financeA, key(), 8000, "收不回").andExpect(status().isOk())).path("data").path("id").asText();
        revoke(master(), id, key()).andExpect(status().isOk());
        revoke(master(), id, key()).andExpect(status().isConflict()).andExpect(jsonPath("$.detail_code").value("AR_AP_BAD_DEBT_REVOKED"));
        String other = "arap_bd_other_" + s;
        item(other, "BD-OTHER-" + s, "staff_retro_recovery", 3000, projectA);
        mockMvc.perform(post("/api/v1/finance/ar-ap-items/" + other + "/bad-debts/" + id + "/revoke").with(master())
                        .contentType(MediaType.APPLICATION_JSON).content("{\"idempotency_key\":\"" + key() + "\"}"))
                .andExpect(status().isNotFound()).andExpect(jsonPath("$.detail_code").value("AR_AP_BAD_DEBT_NOT_FOUND"));
    }

    // 已收 0 整笔转完（无现行行）后撤销：只追加重述行，回指该记录冲正行；之后还能再转。撤销重述行单号若沿用转坏账重述行同码即撞 item_no 唯一键。
    @Test
    void revokeAfterFullWriteOffRestoresItem() throws Exception {
        String id = read(writeOff(financeA, key(), 20000, "收不回").andExpect(status().isOk())).path("data").path("id").asText();
        revoke(master(), id, key()).andExpect(status().isOk());
        String reversal = jdbc.queryForObject("SELECT reversal_item_id FROM staff_retro_bad_debts WHERE id = ?", String.class, id);
        assertThat(jdbc.queryForMap("SELECT amount_cent, paid_amount_cent, unpaid_amount_cent, status, origin_item_id FROM ar_ap_items"
                + " WHERE id = (SELECT revoke_item_id FROM staff_retro_bad_debts WHERE id = ?)", id))
                .containsAllEntriesOf(Map.of("amount_cent", 20000L, "paid_amount_cent", 0L, "unpaid_amount_cent", 20000L,
                        "status", "pending_collection", "origin_item_id", reversal));
        writeOff(financeA, key(), 2000, "再次确认").andExpect(status().isOk());
        assertThat(currentUnpaid()).isEqualTo(18000L);
    }

    // 转 8000、其余 12000 收齐后撤销：冲正行取反已结清行，重述行 20000 已收 12000 未收 8000 部分收款。
    @Test
    void revokeAfterRestCollected() throws Exception {
        String id = read(writeOff(financeA, key(), 8000, "收不回").andExpect(status().isOk())).path("data").path("id").asText();
        jdbc.update("UPDATE ar_ap_items SET paid_amount_cent = 12000, unpaid_amount_cent = 0, status = 'settled' WHERE origin_item_id = ?"
                + " AND id LIKE 'arap\\_rus\\_%'", root);
        revoke(master(), id, key()).andExpect(status().isOk());
        assertThat(jdbc.queryForMap("SELECT amount_cent, paid_amount_cent, unpaid_amount_cent, status FROM ar_ap_items"
                + " WHERE id = (SELECT revoke_item_id FROM staff_retro_bad_debts WHERE id = ?)", id))
                .containsAllEntriesOf(Map.of("amount_cent", 20000L, "paid_amount_cent", 12000L, "unpaid_amount_cent", 8000L, "status", "partial_paid"));
    }

    @Test
    void revokeOneOfTwo() throws Exception {
        String first = read(writeOff(financeA, key(), 8000, "收不回").andExpect(status().isOk())).path("data").path("id").asText();
        writeOff(financeA, key(), 5000, "又收不回").andExpect(status().isOk());
        revoke(master(), first, key()).andExpect(status().isOk());
        assertThat(jdbc.queryForObject("SELECT display_label FROM ar_ap_items WHERE id = (SELECT revoke_item_id FROM staff_retro_bad_debts"
                + " WHERE id = ?)", String.class, first)).isEqualTo(LABEL + "（已转坏账 50.00 元）");
        assertThat(currentUnpaid()).isEqualTo(15000L);
    }

    // 记录按时间列出，带理由、附件、转坏账人与撤销人中文姓名与时间；无查看权限 403；B 综合体账号 403 CROSS_PROJECT_FORBIDDEN。
    @Test
    void listRecords() throws Exception {
        jdbc.update("INSERT INTO staff_profiles (id, project_id, user_id, name, registration_status, status, employment_status, created_at, updated_at)"
                + " VALUES (?, ?, ?, ?, 'approved', 'active', 'employed', now(), now())", "stf_bd_fa_" + s, projectA, "usr_bd_fa_" + s, pii.encrypt("财务甲"));
        String first = read(writeOff(financeA, key(), 8000, "员工失联").andExpect(status().isOk())).path("data").path("id").asText();
        writeOff(financeA, key(), 2000, "诉讼无果").andExpect(status().isOk());
        revoke(master(), first, key()).andExpect(status().isOk());
        JsonNode list = read(mockMvc.perform(get(url()).with(financeA)).andExpect(status().isOk())).path("data");
        assertThat(list).hasSize(2);
        assertThat(list.get(0).path("reason").asText()).isEqualTo("员工失联");
        assertThat(list.get(0).path("confirmed_by_name").asText()).isEqualTo("财务甲");
        assertThat(list.get(0).path("revoked_by_name").asText()).isEqualTo("未登记姓名");
        assertThat(list.get(0).path("revoked_at").isNull()).isFalse();
        assertThat(list.get(1).path("revoked_at").isNull()).isTrue();
        mockMvc.perform(get(url()).with(new StaffRequestFixture(jdbc).staff("usr_bd_nv_" + s, "staff", projectA, null, "finance.ar_ap.manage")))
                .andExpect(status().isForbidden());
        mockMvc.perform(get(url()).with(financeB)).andExpect(status().isForbidden())
                .andExpect(jsonPath("$.detail_code").value("CROSS_PROJECT_FORBIDDEN"));
    }

    private void ledger(String id, long amount, String createdAt) {
        jdbc.update("INSERT INTO staff_commission_ledger (id, user_id, month, source_type, source_id, amount_cent, note, created_at, project_id)"
                + " VALUES (?, ?, '2026-11', 'settlement_retro', ?, ?, '卡座提成追溯追收（账单 BB-BD，营业日 2026 年 10 月 20 日）', ?::timestamptz, ?)",
                id, user, app, amount, createdAt, projectA);
    }

    private void item(String id, String itemNo, String sourceType, long amount, String project) {
        jdbc.update("INSERT INTO ar_ap_items (id, item_no, direction, counterparty_id, source_type, source_id, amount_cent, paid_amount_cent,"
                + " unpaid_amount_cent, currency, due_date, accounting_period, status, created_at, updated_at, merchant_id, project_id, display_label)"
                + " VALUES (?, ?, 'receivable', ?, ?, ?, ?, 0, ?, 'CNY', DATE '2026-12-05', '2026-11', 'pending_collection', now(), now(), NULL, ?, ?)",
                id, itemNo, user, sourceType, "pay_bd_" + id, amount, amount, project, LABEL);
    }

    private void source(String item, String id, String ledgerId, long amount) {
        jdbc.update("INSERT INTO ar_ap_item_sources (id, ar_ap_item_id, source_type, source_id, amount_cent, created_at)"
                + " VALUES (?, ?, 'staff_commission_ledger', ?, ?, now())", id, item, ledgerId, amount);
    }

    private ResultActions pay(String item, long amount) throws Exception {
        return mockMvc.perform(post("/api/v1/finance/ar-ap-items/" + item + "/payments").with(financeA).contentType(MediaType.APPLICATION_JSON)
                .content("{\"idempotency_key\":\"" + key() + "\",\"amount_cent\":" + amount + ",\"payment_method\":\"bank_transfer\","
                        + "\"bank_flow_ref\":\"BD-" + seq + "-" + s + "\"}"));
    }

    private ResultActions writeOff(RequestPostProcessor who, String idempotencyKey, long amount, String reason) throws Exception {
        return mockMvc.perform(post(url()).with(who).contentType(MediaType.APPLICATION_JSON).content(body(idempotencyKey, amount, reason)));
    }

    private ResultActions revoke(RequestPostProcessor who, String id, String idempotencyKey) throws Exception {
        return mockMvc.perform(post(url() + "/" + id + "/revoke").with(who).contentType(MediaType.APPLICATION_JSON)
                .content("{\"idempotency_key\":\"" + idempotencyKey + "\"}"));
    }

    private static String body(String idempotencyKey, long amount, String reason) {
        return "{\"idempotency_key\":\"" + idempotencyKey + "\",\"amount_cent\":" + amount + ",\"reason\":\"" + reason
                + "\",\"evidence_attachment_ids\":[]}";
    }

    private String url() {
        return "/api/v1/finance/ar-ap-items/" + root + "/bad-debts";
    }

    private int records() {
        return jdbc.queryForObject("SELECT count(*) FROM staff_retro_bad_debts WHERE receivable_item_id = ?", Integer.class, root);
    }

    private int failures() {
        return jdbc.queryForObject("SELECT count(*) FROM audit_events WHERE event_name = 'staff.commission_retro.receivable_bad_debt_failed'"
                + " AND business_id LIKE ?", Integer.class, "%" + s);
    }

    /** 本链派生行：编号前缀|额|已收|未收|状态|款项名。 */
    private List<String> rows() {
        return jdbc.queryForList("WITH RECURSIVE chain AS (SELECT id FROM ar_ap_items WHERE id = ? UNION SELECT i.id FROM ar_ap_items i"
                + " JOIN chain c ON i.origin_item_id = c.id) SELECT substr(i.id, 1, 8) || '|' || i.amount_cent || '|' || i.paid_amount_cent || '|'"
                + " || i.unpaid_amount_cent || '|' || i.status || '|' || i.display_label FROM ar_ap_items i JOIN chain c ON c.id = i.id"
                + " WHERE i.id <> ? ORDER BY i.created_at, i.id", String.class, root, root);
    }

    private List<String> allocations() {
        return jdbc.queryForList("SELECT u.source_id || '|' || u.amount_cent FROM ar_ap_item_sources u JOIN staff_retro_bad_debts b"
                + " ON b.reversal_item_id = u.ar_ap_item_id WHERE b.receivable_item_id = ? AND u.source_type = 'staff_retro_uncollectible'"
                + " ORDER BY b.confirmed_at, u.source_id", String.class, root);
    }

    private long currentUnpaid() {
        return jdbc.queryForObject("WITH RECURSIVE chain AS (SELECT id FROM ar_ap_items WHERE id = ? UNION SELECT i.id FROM ar_ap_items i"
                + " JOIN chain c ON i.origin_item_id = c.id) SELECT COALESCE(SUM(i.unpaid_amount_cent), 0) FROM ar_ap_items i JOIN chain c ON c.id = i.id"
                + " WHERE i.status <> 'reversed' AND NOT EXISTS (SELECT 1 FROM ar_ap_items d WHERE d.origin_item_id = i.id)", Long.class, root);
    }

    private String upload() throws Exception {
        String body = mockMvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart("/api/v1/evidence/attachments/upload")
                        .file(new MockMultipartFile("file", "proof.pdf", "application/pdf", "%PDF-1.4 bd".getBytes(StandardCharsets.UTF_8)))
                        .param("business_type", "settlement_config_retro_application").with(master()))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        return json.readTree(body).path("data").path("id").asText();
    }

    private JsonNode read(ResultActions result) throws Exception {
        return json.readTree(result.andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8));
    }

    private String key() {
        return "bd-" + (++seq) + "-" + s;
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
