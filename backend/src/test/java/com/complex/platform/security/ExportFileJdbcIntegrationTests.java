// 文件版本：V0.07
package com.complex.platform.security;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.complex.platform.access.AccessRepository;
import com.complex.platform.access.RoleRecord;
import com.complex.platform.access.TemporaryGrant;
import com.complex.platform.common.crypto.PiiCipher;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.http.Cookie;
import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.Signature;
import java.time.Instant;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Pattern;
import java.util.stream.IntStream;
import org.apache.pdfbox.Loader;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.encryption.InvalidPasswordException;
import org.apache.pdfbox.rendering.PDFRenderer;
import org.apache.pdfbox.text.PDFTextStripper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.dao.DataAccessException;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.transaction.annotation.Transactional;

/**
 * 第 23 条 23-R3 导出文件。PGM:687「所有导出的文件一律带密码，密码不可取消、不可由导出人自行设定。密码由导出人账号、导出时刻、导出所用设备的
 * 唯一识别号……以及接入网络等可查证要素按统一算法生成，长度不超过十位，且可由系统反向推算出对应的导出人、导出时间与导出设备；导出人可以在专门的地方
 * 查到自己导出文件的密码。导出文件中的数据不可复制、不可编辑」；PGM:686「每一次导出……都记录导出人、导出时间、导出所用设备、导出内容范围与筛选条件」；
 * PGM:685「导出须单独授权、逐次留痕」。走真实生产登录链（网页登录拿浏览器设备编号 Cookie，第十八批裁决 6）、真实授权链与单次授权，按前端键名请求。
 */
@AutoConfigureMockMvc
@ActiveProfiles("prod")
@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:postgresql://127.0.0.1:5432/complex_test",
        "spring.datasource.username=complex",
        "spring.datasource.password=${COMPLEX_DATABASE_PASSWORD:complex_dev_pwd}",
        "complex.database.credential-separation.enforced=false",
        "refund.tiered_authorization.enabled=true",
        "complex.auth.production.seed-admin.username=p0_export_admin",
        "complex.auth.production.seed-admin.password=p0_export_password",
        "ticket.credential.signing.secret=prod-test-ticket-signing-secret-32-bytes-minimum",
        "bar.invitation.signing.secret=prod-test-bar-invitation-signing-secret-32-bytes-minimum",
        "compliance.wecom.webhook.signing.secret=prod-test-wecom-webhook-signing-secret-32-bytes-minimum",
        "keyvault.keys.pii=prod-test-pii-keyvault-secret-32-bytes-minimum",
        "keyvault.keys.pii-index=prod-test-pii-index-blind-secret-32-bytes-minimum"
})
@Transactional
class ExportFileJdbcIntegrationTests {

    private static final KeyPair MASTER_KEY_PAIR = generateMasterKeyPair();
    private static final String MASTER_USER_ID = com.complex.platform.auth.SessionIssuer.MASTER_USER_ID;

    static {
        System.setProperty("java.awt.headless", "true");
    }

    @DynamicPropertySource
    static void masterPublicKey(DynamicPropertyRegistry registry) {
        registry.add("complex.auth.master.public-key",
                () -> Base64.getEncoder().encodeToString(MASTER_KEY_PAIR.getPublic().getEncoded()));
    }

    @Autowired private MockMvc mockMvc;
    @Autowired private ObjectMapper objectMapper;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private AccessRepository access;
    @Autowired private PiiCipher piiCipher;

    private final String suffix = UUID.randomUUID().toString().substring(0, 8);
    private final String project = "b28ex_prj_" + suffix;
    private final String otherProject = "b28ex_prj2_" + suffix;
    private final String merchant = "b28ex_mch_" + suffix;

    @BeforeEach
    void seed() {
        for (String id : List.of(project, otherProject)) {
            jdbc.update("INSERT INTO projects(id,venue_type,name,status,created_at,updated_at) VALUES(?,'complex','导出回归项目','active',now(),now())", id);
        }
        // 能看全平台合计（M737）：经勾了「可以查看全部项目」的角色持有查看经营分析看板的权限；导出权限只来自单次授权。
        role("dash", true, "analytics.dashboard.view");
        role("trace", false, WatermarkMarkService.TRACE_PERMISSION);
        role("ledger", false, "audit.operation_log.export", "finance.ar_ap.export");
        account("exporter", project, null, "dash");
        account("viewer", project, null);
        account("tracer", project, null, "trace");
        account("outsider", otherProject, null, "trace");
        account("merchant", project, merchant, "ledger");
    }

    @Test
    void monthlyReportExportIsPasswordProtectedUncopyableWatermarkedPdfAndUsesUpTheGrant() throws Exception {
        singleUseGrant("exporter", "analytics.report.export");
        Session exporter = webLogin("exporter");

        MockHttpServletResponse response = export(exporter, "/api/v1/analytics/reports/monthly-export?month=2026-07");

        assertThat(response.getContentType()).isEqualTo(MediaType.APPLICATION_PDF_VALUE);
        assertThat(response.getHeader(HttpHeaders.CONTENT_DISPOSITION)).startsWith("attachment").contains("filename*=UTF-8''");
        Map<String, Object> row = jdbc.queryForMap("""
                SELECT id, exporter_id, device_no, network, export_type, filters->>'month' AS month, filters->>'scope' AS scope,
                       row_count, mark_code, editable FROM export_files WHERE exporter_id = ?""", user("exporter"));
        assertThat(row.get("device_no")).isEqualTo(exporter.deviceNo());
        assertThat(row.get("network")).isEqualTo("127.0.0.1");
        assertThat(row.get("export_type")).isEqualTo("analytics_monthly_report");
        assertThat(row.get("month")).isEqualTo("2026-07");
        assertThat(row.get("scope")).isEqualTo("全平台");
        assertThat((Integer) row.get("row_count")).isPositive();
        assertThat(row.get("editable")).isEqualTo(false);
        assertThat(consumed("exporter", "analytics.report.export")).isTrue();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM audit_events WHERE event_name = 'analytics.monthly_report.exported' AND business_id = ?",
                Integer.class, row.get("id"))).isEqualTo(1);

        byte[] pdf = response.getContentAsByteArray();
        assertThatThrownBy(() -> Loader.loadPDF(pdf).close()).isInstanceOf(InvalidPasswordException.class);
        String password = myExportPassword(exporter, (String) row.get("id"));
        assertThat(password).matches("[A-HJKMNP-Z2-9]{10}");
        try (PDDocument doc = Loader.loadPDF(pdf, password)) {
            assertThat(doc.isEncrypted()).isTrue();
            assertThat(doc.getCurrentAccessPermission().canExtractContent()).isFalse();
            assertThat(doc.getCurrentAccessPermission().canModify()).isFalse();
            assertThat(doc.getCurrentAccessPermission().canPrint()).isTrue();
            assertThat(text(doc)).contains("月度经营对比", "指标", "同比", "净收入");
            // 每页平铺的暗纹按截屏反查同一规则能解出本文件的暗纹码
            assertThat(WatermarkQr.decode(new PDFRenderer(doc).renderImageWithDPI(0, 72))).contains((String) row.get("mark_code"));
        }
        assertThat(jdbc.queryForObject("SELECT export_file_id FROM watermark_marks WHERE code = ?", String.class, row.get("mark_code")))
                .isEqualTo(row.get("id"));
        // 「专门的地方」只列本人导出
        JsonNode others = data(mockMvc.perform(get("/api/v1/security/my-exports?page=1&size=20").cookie(webLogin("viewer").cookies())
                .header("X-Terminal-Type", "web")).andExpect(status().isOk()));
        assertThat(others.at("/items").findValuesAsText("id")).doesNotContain((String) row.get("id"));
    }

    @Test
    void auditAndLedgerExportsAreProtectedPdfsRecordingFiltersAndScope() throws Exception {
        Session account = webLogin("merchant");

        MockHttpServletResponse audit = export(account, "/api/v1/audit/operation-events/export?business_type=watermark_mark");
        assertThat(audit.getContentType()).isEqualTo(MediaType.APPLICATION_PDF_VALUE);
        Map<String, Object> auditRow = jdbc.queryForMap("""
                SELECT id, filters->>'business_type' AS business_type, filters->>'limit' AS lim, filters->>'merchant_id' AS merchant_id
                  FROM export_files WHERE exporter_id = ? AND export_type = 'audit_operation_events'""", user("merchant"));
        assertThat(auditRow.get("business_type")).isEqualTo("watermark_mark");
        // 第十八批裁决 98②（操作员选「全部导出」）：操作留痕导出不设条数上限、按筛选全部导出，导出记录筛选不再记 limit（「我的导出」不再显示「条数上限」）。
        assertThat(auditRow.get("lim")).isNull();
        assertThat(auditRow.get("merchant_id")).isEqualTo(merchant);
        // 第十八批 N 段第 124 条 124-R6（PGM:683、PGM:685「导出须单独授权、逐次留痕」）：每次导出落 audit.operation_log.exported，business_id 记导出文件编号。
        assertThat(jdbc.queryForObject("SELECT count(*) FROM audit_events WHERE event_name = 'audit.operation_log.exported' AND event_result = 'success'"
                + " AND actor_id = ? AND business_id = ?", Integer.class, user("merchant"), auditRow.get("id"))).isEqualTo(1);
        try (PDDocument doc = Loader.loadPDF(audit.getContentAsByteArray(), myExportPassword(account, (String) auditRow.get("id")))) {
            assertThat(text(doc)).contains("操作留痕", "事件名称");
        }

        // 第 616 条 616-R1：台账来源编号里混进手机号，导出打码。
        jdbc.update("INSERT INTO ar_ap_items (id, item_no, direction, counterparty_id, source_type, source_id, amount_cent, paid_amount_cent,"
                + " unpaid_amount_cent, currency, due_date, accounting_period, status, created_at, updated_at, merchant_id, project_id)"
                + " VALUES (?, ?, 'receivable', ?, 'manual', '13812345678', 10000, 0, 10000, 'CNY', DATE '2026-04-05', '2026-03', 'pending_collection',"
                + " now(), now(), ?, ?)", "arap_b616_" + suffix, "arap_b616_" + suffix, merchant, merchant, project);
        // 第 868 条：内部核算行的来源编号记付款单号，导出与台账页一样写来源明细里的业务单号。
        jdbc.update("INSERT INTO ar_ap_items (id, item_no, direction, counterparty_id, source_type, source_id, amount_cent, paid_amount_cent,"
                + " unpaid_amount_cent, currency, due_date, accounting_period, status, created_at, updated_at, merchant_id, project_id)"
                + " VALUES (?, ?, 'internal_accounting', 'platform_self', 'ticket_order', ?, 30000, 30000, 0, 'CNY', DATE '2026-04-05', '2026-04', 'settled',"
                + " now(), now(), ?, ?)", "arap_b868_" + suffix, "arap_b868_" + suffix, "PI" + suffix, merchant, project);
        jdbc.update("INSERT INTO ar_ap_item_sources (id, ar_ap_item_id, source_type, source_id, amount_cent, created_at)"
                + " VALUES (?, ?, 'ticket_order', ?, 30000, now())", "arap_src_b868_" + suffix, "arap_b868_" + suffix, "TO" + suffix);
        MockHttpServletResponse ledger = export(account, "/api/v1/finance/ar-ap-items/export");
        assertThat(ledger.getContentType()).isEqualTo(MediaType.APPLICATION_PDF_VALUE);
        Map<String, Object> ledgerRow = jdbc.queryForMap("""
                SELECT id, filters->>'merchant_id' AS merchant_id FROM export_files
                 WHERE exporter_id = ? AND export_type = 'finance_ar_ap_ledger'""", user("merchant"));
        assertThat(ledgerRow.get("merchant_id")).isEqualTo(merchant);
        Map<String, Object> exported = jdbc.queryForMap("""
                SELECT metadata->>'format' AS format, metadata->>'export_file_id' AS export_file_id FROM audit_events
                 WHERE event_name = 'finance_ar_ap.exported' AND actor_id = ?""", user("merchant"));
        assertThat(exported.get("format")).isEqualTo("pdf");
        assertThat(exported.get("export_file_id")).isEqualTo(ledgerRow.get("id"));
        try (PDDocument doc = Loader.loadPDF(ledger.getContentAsByteArray(), myExportPassword(account, (String) ledgerRow.get("id")))) {
            String text = text(doc);
            assertThat(text).contains("应收应付台账", "单据编号", "未收付金额(分)");
            assertThat(text.replaceAll("\\s", "")).contains("138****5678").doesNotContain("13812345678")
                    .contains("TO" + suffix).doesNotContain("PI" + suffix);
        }
    }

    /**
     * 第 616 条 616-R1（PGM:686「导出文件是否脱敏，不由导出人判断，也不提供关闭开关：系统按导出内容自动判定并强制执行。」「系统在生成导出文件前先扫描内容并
     * 自动打码，导出人无权取消、无权选择不脱敏……」；改-10「登记并补导出前自动打码，敏感字段按 PGM:686 所列」；稽核、外审依 DEC-R3-2026-08-04-43 未脱敏
     * 原文「其他任何岗位任何权限都不得导出」）：商户、平台管理员、内部稽核、外审（带数据时段）导出操作留痕，手机号打成前 3 后 4、证件号与卡号形态支付账号
     * 整串打成 ******，两头贴着字母的数字串不动；平台管理员导出开票清单的发票号同样打码；都不记未脱敏导出。修复前红：PDF 里有原号码。
     */
    @Test
    void exportMasksPhoneIdAndCardForEveryoneButMaster616() throws Exception {
        jdbc.update("INSERT INTO merchants (id, merchant_name, merchant_type, project_id, status, created_at, updated_at)"
                + " VALUES (?, '打码回归商户', 'bar', ?, 'active', now(), now())", merchant, project);
        String bt = probeRows();
        accountOfType("platadmin", "platform_admin", "platform-company", null);
        accountOfType("auditin", "staff", project, null);
        access.assignUserRole(user("auditin"), "role_auditor_internal");
        accountOfType("auditex", "outsourced_vendor", project, null);
        access.assignUserRole(user("auditex"), "role_auditor_external");
        jdbc.update("INSERT INTO audit_data_windows (user_id, data_from, data_to) VALUES (?, DATE '2026-01-01', DATE '2026-12-31')", user("auditex"));
        for (String tag : List.of("platadmin", "auditin", "auditex")) {
            singleUseGrant(tag, "audit.operation_log.export");
        }
        Map<String, String> texts = new java.util.LinkedHashMap<>();
        for (String tag : List.of("merchant", "platadmin", "auditin", "auditex")) {
            texts.put(tag, auditExportText(webLogin(tag), tag, bt, ""));
            assertThat(jdbc.queryForObject("SELECT row_count FROM export_files WHERE exporter_id = ? AND filters->>'business_type' = ?",
                    Integer.class, user(tag), bt)).as(tag).isEqualTo(2);
        }
        assertThat(jdbc.queryForObject("SELECT filters->>'data_window' FROM export_files WHERE exporter_id = ? AND filters->>'business_type' = ?",
                String.class, user("auditex"), bt)).isEqualTo("2026-01-01～2026-12-31");

        String bill = "sb_b616_" + suffix;
        jdbc.update("INSERT INTO settlement_bills (id, project_id, period_start, period_end, status)"
                + " VALUES (?, ?, DATE '2026-05-01', DATE '2026-05-31', 'confirmed')", bill, project);
        jdbc.update("INSERT INTO settlement_invoice_items (id, bill_id, project_id, period_start, period_end, income_type, invoice_item_name, amount_cent,"
                + " status, invoice_no) VALUES (?, ?, ?, DATE '2026-05-01', DATE '2026-05-31', 'ticket', '综合体验服务费', 10000, 'pending', '13812345678')",
                "sii_b616_" + suffix, bill, project);
        singleUseGrant("platadmin", "settlement.invoice.export");
        Session admin = webLogin("platadmin");
        MockHttpServletResponse invoice = export(admin, "/api/v1/settlement/invoice-items/export?projectId=" + project + "&periodStart=2026-05-01");
        Map<String, Object> invoiceRow = jdbc.queryForMap("SELECT id, row_count FROM export_files WHERE exporter_id = ?"
                + " AND export_type = 'settlement_invoice_items'", user("platadmin"));
        assertThat(invoiceRow.get("row_count")).isEqualTo(1);
        try (PDDocument doc = Loader.loadPDF(invoice.getContentAsByteArray(), myExportPassword(admin, (String) invoiceRow.get("id")))) {
            texts.put("platadmin-invoice", text(doc).replaceAll("\\s", ""));
        }

        texts.forEach((tag, text) -> assertThat(text).as(tag).doesNotContain("13812345678", "11010519491231002x", "4111111111111111")
                .contains("138****5678"));
        texts.forEach((tag, text) -> assertThat(text).as(tag).contains(tag.endsWith("-invoice")
                ? List.of("开票清单", "发票号") : List.of("******", "exp_0a15987654321b", "操作留痕", "业务编号")));
        assertThat(jdbc.queryForObject("SELECT count(*) FROM audit_events WHERE event_name = 'security.export.unmasked' AND actor_id IN (?, ?, ?, ?)",
                Integer.class, user("merchant"), user("platadmin"), user("auditin"), user("auditex"))).isZero();
    }

    /**
     * 第 616 条 616-R2（PGM:686「跨商户、平台侧批量场景的未脱敏原文只允许持授权 U 盘密钥的最高权限本人导出；每一次未脱敏导出都单独留痕……」；规矩 3
     * 「它是可以做所有操作的……他不需要任何人批准，可以直接操作。」；改-12「最高权限不做任何限制」类推，不填用途和接收方）：最高权限本人导出拿原文，文件里确有
     * 会被打码的值时另记一条 security.export.unmasked（business_id 导出文件编号，metadata 只记 unmasked_value_count）；没有可打码值的导出不记。
     * 修复前红：未脱敏导出留痕 0 条。
     */
    @Test
    void masterExportsPlaintextAndRecordsUnmasked616() throws Exception {
        String bt = probeRows();
        String bc = "b616_clean_" + suffix;
        jdbc.update("INSERT INTO audit_events (id, occurred_at, event_name, event_result, business_type, business_id, merchant_id)"
                + " VALUES (gen_random_uuid(), TIMESTAMPTZ '2026-06-15 10:00:00+08', 'ticket_refund.approved', 'success', ?, 'exp_0a15987654321b', ?)",
                bc, merchant);
        Session master = masterLogin();

        MockHttpServletResponse plain = export(master, "/api/v1/audit/operation-events/export?business_type=" + bt);
        Map<String, Object> row = jdbc.queryForMap("SELECT id, row_count FROM export_files WHERE exporter_id = ? AND filters->>'business_type' = ?",
                MASTER_USER_ID, bt);
        assertThat(row.get("row_count")).isEqualTo(2);
        try (PDDocument doc = Loader.loadPDF(plain.getContentAsByteArray(), myExportPassword(master, (String) row.get("id")))) {
            assertThat(text(doc).replaceAll("\\s", "")).contains("13812345678", "11010519491231002x", "4111111111111111");
        }
        assertThat(jdbc.queryForList("SELECT actor_id || '|' || (metadata->>'unmasked_value_count') FROM audit_events"
                + " WHERE event_name = 'security.export.unmasked' AND business_type = 'export_file' AND business_id = ?", String.class, row.get("id")))
                .containsExactly(MASTER_USER_ID + "|3");

        export(master, "/api/v1/audit/operation-events/export?business_type=" + bc);
        Map<String, Object> clean = jdbc.queryForMap("SELECT id, row_count FROM export_files WHERE exporter_id = ? AND filters->>'business_type' = ?",
                MASTER_USER_ID, bc);
        assertThat(clean.get("row_count")).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM audit_events WHERE event_name = 'security.export.unmasked' AND business_id = ?",
                Integer.class, clean.get("id"))).isZero();
    }

    /**
     * 第十八批 CU 段第 428 条 428-R1（PGM:287「……导出文件表头与内容……必须全部为中文……可以不用中文的只有四样，没有第五样：单据号、设备编号、二维码内容、
     * 系统内部标识符。」；PGM:745 终端名）：操作留痕导出的事件名称、结果、操作人类型、终端、权限、业务类型写中文名，表头「权限」。挂商户账号的网页请求由服务端
     * 定为商户网页门户（第 91 条 91-R1）。修复前红：含 success、export_file、audit.operation_log.exported、merchant_portal 与表头「权限码」。
     */
    @Test
    void auditExportWritesChineseNamesNotRawCodes() throws Exception {
        Session account = webLogin("merchant");
        export(account, "/api/v1/audit/operation-events/export?business_type=watermark_mark");
        Map<String, Object> first = jdbc.queryForMap("SELECT terminal, actor_type FROM audit_events WHERE event_name = 'audit.operation_log.exported'"
                + " AND actor_id = ?", user("merchant"));
        assertThat(first.get("terminal")).isEqualTo("merchant_portal");
        assertThat(first.get("actor_type")).isEqualTo("staff");

        MockHttpServletResponse audit = export(account,
                "/api/v1/audit/operation-events/export?business_type=export_file&actor_id=" + user("merchant"));
        String fileId = jdbc.queryForObject("SELECT id FROM export_files WHERE exporter_id = ? AND export_type = 'audit_operation_events'"
                + " AND filters->>'business_type' = 'export_file'", String.class, user("merchant"));
        try (PDDocument doc = Loader.loadPDF(audit.getContentAsByteArray(), myExportPassword(account, fileId))) {
            String text = text(doc).replaceAll("\\s", "");
            // 第十八批 CU 段收尾复核 CU-3：「权限」列正面断言这次导出那一行的权限中文名（V251 定名），并锁住兜底「其他」「其他操作」不出现。
            assertThat(text).contains("导出操作留痕", "成功", "普通员工", "商户网页门户", "导出跨对象操作审计日志(敏感)", "导出文件")
                    .doesNotContain("success", "export_file", "audit.operation_log", "merchant_portal", "权限码", "其他");
        }
    }

    /**
     * 第十八批第 471 条（PGM:287「……展示给用户的一切文字……必须全部为中文」）：「我的导出」与导出密码反查的筛选条件里，业务类型、事件名写操作留痕字典的中文名，
     * 字典没有的写「其他」「其他操作」；库里仍存原码，可编辑版按原码重取。修复前红：显示 watermark_mark。
     */
    @Test
    void exportFiltersShowBusinessTypeAndEventInChinese() throws Exception {
        Session account = webLogin("merchant");
        export(account, "/api/v1/audit/operation-events/export?business_type=watermark_mark&event_name=audit.operation_log.exported");
        export(account, "/api/v1/audit/operation-events/export?business_type=b471_unknown&event_name=b471.unknown");

        JsonNode items = data(mockMvc.perform(get("/api/v1/security/my-exports?page=1&size=20").cookie(account.cookies())
                .header("X-Terminal-Type", "web")).andExpect(status().isOk())).at("/items");
        assertThat(List.of(shownFilters(items.get(0)), shownFilters(items.get(1)))).containsExactlyInAnyOrder("页面暗纹|导出操作留痕", "其他|其他操作");
        // 库里仍存原码；导出时间只记到秒、同一秒的两份先后不定，按原码认出这一份。
        String fileId = jdbc.queryForObject("SELECT id FROM export_files WHERE exporter_id = ? AND filters->>'business_type' = 'watermark_mark'",
                String.class, user("merchant"));
        assertThat(shownFilters(data(lookup(webLogin("tracer"), myExportPassword(account, fileId)).andExpect(status().isOk()))))
                .isEqualTo("页面暗纹|导出操作留痕");
    }

    private static String shownFilters(JsonNode export) {
        return export.at("/filters/business_type").asText() + "|" + export.at("/filters/event_name").asText();
    }

    /**
     * 第十八批 CU 段（第十八批裁决 98 推出项 3；规矩 19「写清楚」）：已停用（retired）权限的留痕，导出「权限」列照写它原来的中文名（只作显示，不加字样），
     * 不写「其他」。verification.manual_override 由 V270 定名「人工放行票务核销」、V429 停用。修复前红：该列写「其他」。
     */
    @Test
    void auditExportWritesRetiredPermissionByItsOriginalName() throws Exception {
        assertThat(jdbc.queryForObject("SELECT status FROM permissions WHERE permission_code = 'verification.manual_override'", String.class))
                .isEqualTo("retired");
        jdbc.update("INSERT INTO audit_events (id, occurred_at, event_name, event_result, actor_type, actor_id, permission_code, business_type,"
                + " business_id, merchant_id) VALUES (gen_random_uuid(), now(), 'ticket.verification_reversed', 'success', 'staff', ?,"
                + " 'verification.manual_override', 'ticket_verification', 'b28ex_retired_1', ?)", user("merchant"), merchant);
        Session account = webLogin("merchant");
        assertThat(auditExportText(account, "merchant", "ticket_verification", "")).contains("人工放行票务核销").doesNotContain("其他");
    }

    /**
     * 第十八批 CU 段（第十八批裁决 98 推出项 4；已-15「改成店名、人名」）：导出「操作人」列，员工账号写「姓名（账号）」，姓名取员工档案、解密后写（档案
     * 姓名照员工档案写口 JdbcStaffRepository.saveProfile 经 PiiCipher 加密落库）。员工本人导出一次后再导本人的导出留痕。修复前红：只写账号编号；
     * 未解密时红：写成「enc:v1:…（账号）」。
     */
    @Test
    void auditExportWritesStaffNameBeforeAccount() throws Exception {
        String name = "导出员工" + System.nanoTime() % 1_000_000;
        jdbc.update("INSERT INTO staff_profiles(id,project_id,user_id,name,registration_status,status,created_at,updated_at)"
                + " VALUES(?,?,?,?,'approved','active',now(),now())", "b28ex_staff_" + suffix, project, user("merchant"),
                piiCipher.encrypt(name));
        Session account = webLogin("merchant");
        export(account, "/api/v1/audit/operation-events/export?business_type=watermark_mark");
        assertThat(auditExportText(account, "merchant", "export_file", "&actor_id=" + user("merchant")))
                .doesNotContain("enc:v1:").contains(name + "（" + user("merchant") + "）");
    }

    /**
     * 第十八批 CU 段（第十八批裁决 98 推出项 5；已-15「改成店名」）：导出「商户」列写商户名称（取法同挂起订单看板导出的酒吧列，查不到照写编号），表头「商户编号」
     * 改为「商户」。商户员工导出一次后再导本人的导出留痕。修复前红：表头「商户编号」、该列写商户编号。
     */
    @Test
    void auditExportWritesStoreNameUnderMerchantHeader() throws Exception {
        String store = "导出商户" + System.nanoTime() % 1_000_000;
        jdbc.update("INSERT INTO merchants (id, merchant_name, merchant_type, project_id, status, created_at, updated_at)"
                + " VALUES (?, ?, 'bar', ?, 'active', now(), now())", merchant, store, project);
        Session account = webLogin("merchant");
        export(account, "/api/v1/audit/operation-events/export?business_type=watermark_mark");
        assertThat(auditExportText(account, "merchant", "export_file", "&actor_id=" + user("merchant")))
                .contains(store).doesNotContain("商户编号", merchant);
    }

    /**
     * 第十八批 EQ 段第 544 条 544-R1（已-15「改成店名、人名、单号、百分比」，原编号括在后面）：导出「业务编号」列，对象是商户的写「店名（编号）」，全局配置写
     * 「全局」；对象是权益会话的照写编号，领取用的会话码不出现。改前红：只写编号与英文 global。
     */
    @Test
    void auditExportWritesReadableBusinessObject() throws Exception {
        String store = "导出对象" + System.nanoTime() % 1_000_000;
        jdbc.update("INSERT INTO merchants (id, merchant_name, merchant_type, project_id, status, created_at, updated_at)"
                + " VALUES (?, ?, 'bar', ?, 'active', now(), now())", merchant, store, project);
        jdbc.update("INSERT INTO entitlement_sessions (id, session_code, entitlement_ref, merchant_id, expires_at)"
                + " VALUES (?, ?, 'b28ex_ref', ?, now())", "b28ex_es_" + suffix, "b28excode" + suffix, merchant);
        for (List<String> object : List.of(List.of("merchant", merchant), List.of("staff_policy", "global"),
                List.of("entitlement_session", "b28ex_es_" + suffix))) {
            jdbc.update("INSERT INTO audit_events (id, occurred_at, event_name, event_result, business_type, business_id, merchant_id)"
                    + " VALUES (gen_random_uuid(), TIMESTAMPTZ '2026-06-15 10:00:00+08', 'ticket_refund.approved', 'success', ?, ?, ?)",
                    object.get(0), object.get(1), merchant);
        }
        Session account = webLogin("merchant");
        assertThat(auditExportText(account, "merchant", "merchant", "")).contains(store + "（" + merchant + "）");
        assertThat(auditExportText(account, "merchant", "staff_policy", "")).contains("全局").doesNotContain("global");
        assertThat(auditExportText(account, "merchant", "entitlement_session", "")).contains("b28ex_es_" + suffix)
                .doesNotContain("b28excode" + suffix);
    }

    /**
     * 第十八批 CU 段（第十八批裁决 98②，操作员选「全部导出」）：操作留痕导出不设 1000 条上限，按筛选全部导出（每批 200 条分批取全，发生时间倒序、同刻按主键
     * 续取，不重不漏）。插 1005 条本商户的门票订单留痕（每 7 条同一发生时刻，批边界落在同刻的几条中间），按 business_type=ticket_order 导出：导出记录行数 1005
     * （导出自身留痕的业务类型是 export_file、取数之后才落，不在筛选内），PDF 里 1～1005 号业务编号各出现一次。修复前红：行数 1000。
     */
    @Test
    void auditExportTakesEveryMatchingRowPastTheOldThousandCap() throws Exception {
        jdbc.update("""
                INSERT INTO audit_events (id, occurred_at, event_name, event_result, actor_type, actor_id, business_type, business_id, merchant_id)
                SELECT gen_random_uuid(), now() - (g / 7) * interval '1 second', 'ticket_refund.approved', 'success', 'staff', ?, 'ticket_order',
                       'b28ex_bulk_' || g, ?
                  FROM generate_series(1, 1005) AS g""", user("merchant"), merchant);
        Session account = webLogin("merchant");
        String text = auditExportText(account, "merchant", "ticket_order", "");
        assertThat(jdbc.queryForObject("SELECT row_count FROM export_files WHERE exporter_id = ? AND export_type = 'audit_operation_events'",
                Integer.class, user("merchant"))).isEqualTo(1005);
        assertThat(Pattern.compile("b28ex_bulk_(\\d+)").matcher(text).results().map(match -> match.group(1)).toList())
                .containsExactlyInAnyOrderElementsOf(IntStream.rangeClosed(1, 1005).mapToObj(String::valueOf).toList());
    }

    @Test
    void invoiceListExportNeedsItsOwnSeparatelyGrantedPermissionAndTakesTheListFilters() throws Exception {
        Session exporter = webLogin("exporter");
        String url = "/api/v1/settlement/invoice-items/export?projectId=" + project + "&periodStart=2026-05-01";

        mockMvc.perform(get(url).cookie(exporter.cookies()).header("X-Terminal-Type", "web"))
                .andExpect(status().isForbidden()).andExpect(jsonPath("$.detail_code").value("PERMISSION_DENIED"));
        // 第十八批 N 段第 124 条 124-R6（PGM:685）：没有导出授权被拒也落 settlement.invoice.export_failed。
        assertThat(jdbc.queryForObject("SELECT count(*) FROM audit_events WHERE event_name = 'settlement.invoice.export_failed' AND event_result = 'failure'"
                + " AND actor_id = ? AND metadata->>'error_code' = 'PERMISSION_DENIED'", Integer.class, user("exporter"))).isEqualTo(1);

        singleUseGrant("exporter", "settlement.invoice.export");
        MockHttpServletResponse response = export(exporter, url);
        assertThat(response.getContentType()).isEqualTo(MediaType.APPLICATION_PDF_VALUE);
        Map<String, Object> row = jdbc.queryForMap("""
                SELECT id, filters->>'project_id' AS project_id, filters->>'period_start' AS period_start, row_count
                  FROM export_files WHERE exporter_id = ? AND export_type = 'settlement_invoice_items'""", user("exporter"));
        assertThat(row.get("project_id")).isEqualTo(project);
        assertThat(row.get("period_start")).isEqualTo("2026-05-01");
        assertThat(row.get("row_count")).isEqualTo(0);
        assertThat(consumed("exporter", "settlement.invoice.export")).isTrue();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM audit_events WHERE event_name = 'settlement.invoice.exported' AND event_result = 'success'"
                + " AND actor_id = ? AND business_id = ?", Integer.class, user("exporter"), row.get("id"))).isEqualTo(1);
        try (PDDocument doc = Loader.loadPDF(response.getContentAsByteArray(), myExportPassword(exporter, (String) row.get("id")))) {
            assertThat(text(doc)).contains("开票清单", "开票主体", "购方");
        }
    }

    /**
     * 第十八批 N 段第 124 条 124-R6（PGM:913「查看企业微信会话原文、查看视频证据和查看财务敏感信息。」）：回读证据文件每次落
     * evidence.attachment_file_viewed（business_id 附件编号），找不到等失败落 evidence.attachment_file_view_failed。走真实登录链，按前端键名上传。
     */
    @Test
    void readingAnEvidenceFileIsRecordedAndAFailedReadIsRecordedToo() throws Exception {
        role("evidence", false, "evidence.attachment.create", "evidence.timeline.view");
        account("reviewer", project, merchant, "evidence");
        Session reviewer = webLogin("reviewer");
        String uploaded = mockMvc.perform(multipart("/api/v1/evidence/attachments/upload")
                        .file(new MockMultipartFile("file", "b34-evidence.png", "image/png", new byte[] {1}))
                        .param("business_type", "inventory_loss").param("attachment_role", "photo")
                        .cookie(reviewer.cookies()).header("X-XSRF-TOKEN", reviewer.csrf().getValue()).header("X-Terminal-Type", "web"))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        String attachmentId = objectMapper.readTree(uploaded).at("/data/id").asText();

        mockMvc.perform(get("/api/v1/evidence/attachments/" + attachmentId + "/file").cookie(reviewer.cookies()).header("X-Terminal-Type", "web"))
                .andExpect(status().isOk());
        assertThat(jdbc.queryForObject("SELECT count(*) FROM audit_events WHERE event_name = 'evidence.attachment_file_viewed' AND event_result = 'success'"
                + " AND actor_id = ? AND business_id = ?", Integer.class, user("reviewer"), attachmentId)).isEqualTo(1);

        mockMvc.perform(get("/api/v1/evidence/attachments/att_missing_" + suffix + "/file").cookie(reviewer.cookies()).header("X-Terminal-Type", "web"))
                .andExpect(status().isNotFound()).andExpect(jsonPath("$.detail_code").value("ATTACHMENT_NOT_FOUND"));
        assertThat(jdbc.queryForObject("SELECT count(*) FROM audit_events WHERE event_name = 'evidence.attachment_file_view_failed' AND event_result = 'failure'"
                + " AND actor_id = ? AND metadata->>'error_code' = 'ATTACHMENT_NOT_FOUND'", Integer.class, user("reviewer"))).isEqualTo(1);
    }

    @Test
    void exportPasswordTracesBackToExporterTimeAndDeviceOnlyWithPermissionAndReach() throws Exception {
        singleUseGrant("exporter", "analytics.report.export");
        Session exporter = webLogin("exporter");
        export(exporter, "/api/v1/analytics/reports/monthly-export?month=2026-07");
        Map<String, Object> row = jdbc.queryForMap("SELECT id, exported_at FROM export_files WHERE exporter_id = ?", user("exporter"));
        String password = myExportPassword(exporter, (String) row.get("id"));

        JsonNode traced = data(lookup(webLogin("tracer"), password.toLowerCase()).andExpect(status().isOk()));
        assertThat(traced.at("/export_file_id").asText()).isEqualTo(row.get("id"));
        assertThat(traced.at("/exporter_id").asText()).isEqualTo(user("exporter"));
        assertThat(traced.at("/username").asText()).isEqualTo(user("exporter"));
        assertThat(traced.at("/device_no").asText()).isEqualTo(exporter.deviceNo());
        assertThat(traced.at("/network").asText()).isEqualTo("127.0.0.1");
        assertThat(traced.at("/export_type").asText()).isEqualTo("analytics_monthly_report");
        assertThat(traced.at("/filters/month").asText()).isEqualTo("2026-07");
        assertThat(Instant.parse(traced.at("/exported_at").asText())).isEqualTo(((java.sql.Timestamp) row.get("exported_at")).toInstant());
        assertThat(jdbc.queryForObject("SELECT count(*) FROM audit_events WHERE event_name = 'security.export_password.traced' AND business_id = ?",
                Integer.class, row.get("id"))).isEqualTo(1);

        lookup(webLogin("viewer"), password).andExpect(status().isForbidden());
        lookup(webLogin("outsider"), password).andExpect(status().isNotFound())
                .andExpect(jsonPath("$.detail_code").value("EXPORT_PASSWORD_NOT_FOUND"));
        lookup(webLogin("tracer"), "ABCDEFGHJK").andExpect(status().isNotFound())
                .andExpect(jsonPath("$.detail_code").value("EXPORT_PASSWORD_NOT_FOUND"));
        // 复核：查不到、范围外被拒的反查同样留痕（每次反查写审计），失败留痕里不记输入的密码。
        for (String tag : List.of("outsider", "tracer")) {
            assertThat(jdbc.queryForObject("""
                    SELECT count(*) FROM audit_events WHERE event_name = 'security.export_password.trace_failed' AND event_result = 'failure'
                       AND actor_id = ? AND metadata->>'error_code' = 'EXPORT_PASSWORD_NOT_FOUND'""", Integer.class, user(tag))).isEqualTo(1);
        }
        assertThat(jdbc.queryForObject("SELECT count(*) FROM audit_events WHERE event_name = 'security.export_password.trace_failed' AND metadata::text LIKE ?",
                Integer.class, "%" + password + "%")).isZero();
    }

    @Test
    void exportWithoutRegisteredBrowserDeviceIsRefused() throws Exception {
        singleUseGrant("exporter", "analytics.report.export");
        Session exporter = webLogin("exporter");
        mockMvc.perform(get("/api/v1/analytics/reports/monthly-export?month=2026-07")
                        .cookie(exporter.access(), exporter.csrf()).header("X-Terminal-Type", "web"))
                .andExpect(status().isConflict()).andExpect(jsonPath("$.detail_code").value("DEVICE_NOT_REGISTERED"));
        assertThat(jdbc.queryForObject("SELECT count(*) FROM export_files WHERE exporter_id = ?", Integer.class, user("exporter"))).isZero();
    }

    // PGM:686「导出记录本身永久保存、不在任何清理范围内」：导出记录改不了、删不掉。
    @Test
    void exportFilesCannotBeUpdated() {
        insertExportFile();
        assertThatThrownBy(() -> jdbc.update("UPDATE export_files SET row_count = 1 WHERE id = ?", "exp_" + suffix))
                .isInstanceOf(DataAccessException.class).hasMessageContaining("COMPLEX_APPEND_ONLY_VIOLATION");
    }

    @Test
    void exportFilesCannotBeDeleted() {
        insertExportFile();
        assertThatThrownBy(() -> jdbc.update("DELETE FROM export_files WHERE id = ?", "exp_" + suffix))
                .isInstanceOf(DataAccessException.class).hasMessageContaining("COMPLEX_APPEND_ONLY_VIOLATION");
    }

    private void insertExportFile() {
        jdbc.update("""
                INSERT INTO export_files (id, exporter_id, exported_at, device_no, export_type, filters, row_count, password_digest, mark_code)
                VALUES (?, 'usr-x', now(), 'WBTEST', 'finance_ar_ap_ledger', '{}'::jsonb, 0, ?, 'ABCDEFGH')""",
                "exp_" + suffix, "0".repeat(56) + suffix);
    }

    // ---- 请求 ----

    private record Session(Cookie access, Cookie csrf, Cookie device) {
        String deviceNo() {
            return device.getValue();
        }

        Cookie[] cookies() {
            return new Cookie[] {access, csrf, device};
        }
    }

    private Session webLogin(String tag) throws Exception {
        MvcResult login = mockMvc.perform(post("/api/v1/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of("login_name", user(tag), "password", password(tag)))))
                .andExpect(status().isOk())
                .andReturn();
        return new Session(login.getResponse().getCookie("admin_access_token"), login.getResponse().getCookie("XSRF-TOKEN"),
                login.getResponse().getCookie(BrowserDeviceRegistry.COOKIE));
    }

    /** 最高权限：USB 签名破窗登录（同 EditableExportJdbcIntegrationTests）。 */
    private Session masterLogin() throws Exception {
        MvcResult challenge = mockMvc.perform(post("/api/v1/auth/master/challenge")).andExpect(status().isOk()).andReturn();
        String text = objectMapper.readTree(challenge.getResponse().getContentAsString()).at("/data/challenge").asText();
        Signature signer = Signature.getInstance("Ed25519");
        signer.initSign(MASTER_KEY_PAIR.getPrivate());
        signer.update(text.getBytes(StandardCharsets.UTF_8));
        MvcResult login = mockMvc.perform(post("/api/v1/auth/master/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of("challenge", text,
                                "signature", Base64.getEncoder().encodeToString(signer.sign())))))
                .andExpect(status().isOk())
                .andReturn();
        return new Session(login.getResponse().getCookie("admin_access_token"), login.getResponse().getCookie("XSRF-TOKEN"),
                login.getResponse().getCookie(BrowserDeviceRegistry.COOKIE));
    }

    private MockHttpServletResponse export(Session session, String url) throws Exception {
        return mockMvc.perform(get(url).cookie(session.cookies()).header("X-Terminal-Type", "web"))
                .andExpect(status().isOk()).andReturn().getResponse();
    }

    /** 导出操作留痕（business_type 加 extra 筛选），按本次业务类型认出这份导出记录，用「我的导出」密码打开，返回去掉空白的 PDF 文字。 */
    private String auditExportText(Session session, String tag, String businessType, String extra) throws Exception {
        MockHttpServletResponse response = export(session, "/api/v1/audit/operation-events/export?business_type=" + businessType + extra);
        String fileId = jdbc.queryForObject("SELECT id FROM export_files WHERE exporter_id = ? AND export_type = 'audit_operation_events'"
                + " AND filters->>'business_type' = ?", String.class, user(tag), businessType);
        try (PDDocument doc = Loader.loadPDF(response.getContentAsByteArray(), myExportPassword(session, fileId))) {
            return text(doc).replaceAll("\\s", "");
        }
    }

    /** 「我的导出」里该文件的打开密码。 */
    private String myExportPassword(Session session, String exportFileId) throws Exception {
        JsonNode page = data(mockMvc.perform(get("/api/v1/security/my-exports?page=1&size=20").cookie(session.cookies())
                .header("X-Terminal-Type", "web")).andExpect(status().isOk()));
        for (JsonNode item : page.at("/items")) {
            if (exportFileId.equals(item.at("/id").asText())) {
                return item.at("/password").asText();
            }
        }
        throw new AssertionError("我的导出里没有 " + exportFileId + "：" + page);
    }

    private ResultActions lookup(Session session, String password) throws Exception {
        return mockMvc.perform(post("/api/v1/security/export-files/lookup")
                .cookie(session.cookies())
                .header("X-XSRF-TOKEN", session.csrf().getValue())
                .header("X-Terminal-Type", "web")
                .contentType(MediaType.APPLICATION_JSON)
                .content(objectMapper.writeValueAsString(Map.of("password", password, "idempotency_key", "b28ex-" + UUID.randomUUID()))));
    }

    private JsonNode data(ResultActions result) throws Exception {
        return objectMapper.readTree(result.andReturn().getResponse().getContentAsString()).at("/data");
    }

    // ---- 夹具 ----

    private void role(String tag, boolean viewAllProjects, String... permissions) {
        access.createRole(new RoleRecord("b28ex_" + tag + "_" + suffix, "b28ex_" + tag + "_" + suffix, "导出回归", "project", "active",
                Instant.now(), List.of(permissions), project, viewAllProjects, List.of()));
    }

    private void account(String tag, String organization, String merchantId, String... roles) {
        accountOfType(tag, "staff", organization, merchantId);
        for (String role : roles) {
            access.assignUserRole(user(tag), "b28ex_" + role + "_" + suffix);
        }
    }

    /** 建账号与登录口令（账号类型：员工、平台管理员、外部人员）。 */
    private void accountOfType(String tag, String accountType, String organization, String merchantId) {
        jdbc.update("INSERT INTO access_users(id,username,account_type,organization_id,merchant_id,status,created_at) VALUES(?,?,?,?,?,'active',now())",
                user(tag), user(tag), accountType, organization, merchantId);
        jdbc.update("""
                INSERT INTO auth_credentials (user_id, password_hash, password_algo, failed_attempt_count, locked_until,
                                              password_changed_at, status, created_at, updated_at)
                VALUES (?, ?, 'bcrypt', 0, NULL, now(), 'active', now(), now())
                """, user(tag), new BCryptPasswordEncoder(10).encode(password(tag)));
    }

    /**
     * 第 616 条探针：本商户两行留痕（固定发生时间）。甲行业务编号是手机号、请求编号是证件号（末位小写 x，校验位正确）；乙行业务编号是卡号（过 Luhn）、
     * 请求编号是两头贴着字母的对照值。返回这两行的业务类型。
     */
    private String probeRows() {
        String bt = "b616_probe_" + suffix;
        for (List<String> ids : List.of(List.of("13812345678", "11010519491231002x"), List.of("4111111111111111", "exp_0a15987654321b"))) {
            jdbc.update("INSERT INTO audit_events (id, occurred_at, event_name, event_result, business_type, business_id, request_id, merchant_id)"
                    + " VALUES (gen_random_uuid(), TIMESTAMPTZ '2026-06-15 10:00:00+08', 'ticket_refund.approved', 'success', ?, ?, ?, ?)",
                    bt, ids.get(0), ids.get(1), merchant);
        }
        return bt;
    }

    private void singleUseGrant(String tag, String permission) {
        Instant now = Instant.now();
        access.createTemporaryGrant(new TemporaryGrant(UUID.randomUUID().toString(), user(tag), List.of(permission), now.minusSeconds(3600), now.plusSeconds(86_400),
                true, false, "active", "第 23 条导出回归单次授权", "seed-admin", now, null, null));
    }

    private boolean consumed(String tag, String permission) {
        return jdbc.queryForObject("SELECT consumed FROM temporary_permission_grants WHERE subject_id = ? AND permission_code = ?",
                Boolean.class, user(tag), permission);
    }

    /** PDF 文本：按原字比对（复核：复制出来的须是原字，不是同形的康熙部首，不做 NFKC 归一）。 */
    private static String text(PDDocument doc) throws Exception {
        return new PDFTextStripper().getText(doc);
    }

    private String user(String tag) {
        return "b28ex_" + tag + "_" + suffix;
    }

    private static String password(String tag) {
        return "b28-export-" + tag + "-password";
    }

    private static KeyPair generateMasterKeyPair() {
        try {
            return KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        } catch (Exception exception) {
            throw new IllegalStateException(exception);
        }
    }
}
