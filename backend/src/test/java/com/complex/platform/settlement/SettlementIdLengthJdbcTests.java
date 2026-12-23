package com.complex.platform.settlement;

// 文件版本：V0.02

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.complex.platform.security.BrowserDeviceRegistry;
import com.complex.platform.support.PostedPayableFixture;
import com.complex.platform.support.TestSecurityActors;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.http.Cookie;
import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.YearMonth;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.UUID;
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
 * 第十八批 DN 段第 535 条 535-R1、第 618 条 618-R1：生产格式的单号与商户号下，月结出得了单、开票清单生成得出来（编号不超 VARCHAR(64)）。
 * 依据：改-6（全表 334 号，操作员选「收到多少钱开多少票」，开票清单要能生成）；BSM:1750「开票由税务／电子发票第三方平台对接完成，本系统不自建开票引擎，
 * 只做状态对接与留痕」。
 *
 * <p>生产口径：月结只由 SettlementMonthlyJob 以空项目调 settleMonth（单号 sb_default_年-月 共 18 位）；商户号为 mch_＋UUID 共 40 位（PlatformService 建商户）。
 * 535：开票清单编号原拼「sii_」＋收入类型＋结算项编号＋8 位，池分账结算项 62 位时整串 87 位，生成报 500。
 * 618：结算项编号原拼「si_」＋单号＋商户号＋方式后缀，专属直付 _excl 67 位、续算 _rs 65 位，整月月结失败。
 *
 * <p>核销事实按核销落账的形状直造 settlement_transactions（同 SettlementBatch34ExclusiveE2ETests），月结走作业同一入口 settleMonth(null, 月)；
 * 平台财务走真实网页登录（prod 档，浏览器设备编号 Cookie）、真实授权链，按前端蛇形键读。固定在 2008 年各月，夹具随测试事务回滚。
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
class SettlementIdLengthJdbcTests {

    private static final YearMonth FEB = YearMonth.of(2008, 2);
    private static final YearMonth MAR = YearMonth.of(2008, 3);
    private static final YearMonth APR = YearMonth.of(2008, 4);
    private static final String PASSWORD = "b138-settlement-id-probe-password";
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

    private final String s = String.valueOf(System.nanoTime());
    private final String project = "prj_b138id_" + s;
    /** 甲店（专属直付）、乙店（池分账、续算），商户号按生产格式 mch_＋UUID。 */
    private final String barA = "mch_" + UUID.randomUUID();
    private final String barB = "mch_" + UUID.randomUUID();
    private final String finance = "usr_b138id_fin_" + s;
    private int seq;

    @BeforeEach
    void seed() {
        jdbc.update("INSERT INTO projects (id, venue_type, name, status, created_at, updated_at) VALUES (?, 'complex', ?, 'active', now(), now())",
                project, "编号长度综合体" + s);
        for (String bar : List.of(barA, barB)) {
            jdbc.update("INSERT INTO merchants (id, merchant_name, merchant_type, project_id, status, created_at, updated_at)"
                    + " VALUES (?, ?, 'bar', ?, 'active', now(), now())", bar, "编号长度酒吧" + (++seq) + s, project);
        }
        // 平台财务：平台范围（不挂商户），持开票清单管理与查看、结算审阅查看码；网页登录口令只用于本测试。
        String role = "role_b138id_" + s;
        jdbc.update("INSERT INTO roles (id, role_name, description, data_scope, status, created_at)"
                + " VALUES (?, ?, '第535、618条编号长度回归', 'project', 'active', now())", role, "编号长度平台财务" + s);
        for (String code : List.of("settlement.invoice.manage", "settlement.invoice.view", "finance.settlement.view")) {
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
    }

    /**
     * 535-R1：乙店按出厂方案池分账（无后缀，结算项 62 位）；平台财务按结算单生成开票清单 200、至少一行，
     * 本单各行编号都是定长 sii_bl_＋32 位（39 位）。修前分账开票编号 87 位，生成报 500。
     */
    @Test
    void invoiceListGeneratesForPooledShareOfProductionFormatMerchant() throws Exception {
        String ticket = "tk_b138id_feb_" + s;
        snapshot(ticket, 10_000L, "tdsv_factory", barB);
        verification(barB, null, ticket, "entry", FEB, 12, 10_000L);
        String bill = settle(FEB);
        assertThat(bill).as("平台单单号即生产格式").isEqualTo("sb_default_2008-02");
        PostedPayableFixture.paidBill(jdbc, bill);   // 第十八批 EH 段第 705 条 705-R1：清单按台账账面与已付取小
        Session session = webLogin();

        JsonNode created = data(mockMvc.perform(post("/api/v1/settlement/invoice-items/generate").param("billId", bill)
                        .cookie(session.cookies()).header("X-XSRF-TOKEN", session.csrf().getValue()).header("X-Terminal-Type", "web")
                        .contentType(MediaType.APPLICATION_JSON).content("{}"))
                .andExpect(status().isOk()));
        assertThat(created.asInt()).isGreaterThanOrEqualTo(1);

        JsonNode items = data(mockMvc.perform(get("/api/v1/settlement/invoice-items").param("periodStart", FEB.atDay(1).toString())
                        .param("size", "200").cookie(session.cookies()).header("X-Terminal-Type", "web"))
                .andExpect(status().isOk())).path("items");
        List<String> ids = new ArrayList<>();
        List<String> incomes = new ArrayList<>();
        for (JsonNode item : items) {
            if (bill.equals(item.path("bill_id").asText())) {
                ids.add(item.path("id").asText());
                incomes.add(item.path("income_type").asText());
            }
        }
        assertThat(incomes).as("乙店分账行进了清单").contains("spv_service");
        assertThat(ids).isNotEmpty().allSatisfy(id -> assertThat(id).startsWith("sii_bl_").hasSize(39));
    }

    /**
     * 618-R1：3 月乙店那一份因售票所用方案缺「参与 1 家」行暂挂，补配行 4 月 15 日生效；4 月甲店另有专属核销 80000。
     * 4 月月结出单（修前甲店专属直付编号 67 位、乙店续算 65 位，月结抛 value too long）；结算单审阅明细里甲店专属直付、乙店续算两行都在，
     * 两家编号定长 si_＋32 位（35 位）；同月再结一次，明细行数与编号都不变。
     */
    @Test
    void monthlySettlementWithExclusiveAndResumedProductionFormatMerchantsSettles() throws Exception {
        String saleVersion = version(Instant.parse("2008-01-01T00:00:00Z"), 2);
        String ticket = "tk_b138id_mar_" + s;
        snapshot(ticket, 9_000L, saleVersion, barB);
        verification(barB, null, ticket, "entry", MAR, 12, 9_000L);
        settle(MAR);
        version(Instant.parse("2008-04-15T00:00:00Z"), 1);
        verification(barA, barA, null, "bar_drink", APR, 15, 80_000L);

        assertThatCode(() -> settle(APR)).as("4 月月结出单").doesNotThrowAnyException();

        String bill = "sb_default_2008-04";
        Session session = webLogin();
        JsonNode allocations = data(mockMvc.perform(get("/api/v1/settlement/bills/" + bill + "/review")
                        .cookie(session.cookies()).header("X-Terminal-Type", "web"))
                .andExpect(status().isOk())).path("allocations");
        List<String> rows = new ArrayList<>();
        allocations.forEach(a -> rows.add(a.path("merchant_id").asText() + "|" + a.path("distribution_method").asText()));
        assertThat(rows).contains(barA + "|exclusive_full", barB + "|pooled_resume");

        List<String> before = itemIds(bill);
        assertThat(before).hasSize(2).allSatisfy(id -> assertThat(id).startsWith("si_").hasSize(35));
        settle(APR);
        assertThat(itemIds(bill)).as("重跑月结编号确定、不增行").isEqualTo(before);
    }

    // ---- 夹具 ----

    /** 月结作业同一入口：平台口径 settleMonth(null, 月)（作业以系统主体调用）。 */
    private String settle(YearMonth month) {
        TestSecurityActors.asPlatformAdmin();
        try {
            return settlement.settleMonth(null, month);
        } finally {
            TestSecurityActors.clear();
        }
    }

    /** 售票时固化的池快照（毛额即池、各扣项为 0），只覆盖一家酒吧、一人份一次入场。 */
    private void snapshot(String ticket, long pool, String schemeVersion, String bar) {
        jdbc.update("""
                INSERT INTO pass_pool_snapshots (ticket_instance_id, order_id, project_id, slots, visits, bar_gross_cent,
                    route_fee_cent, sales_channel_fee_cent, gift_cost_cent, service_fee_cent, pool_cent, scheme_version_id,
                    covered_bar_ids)
                VALUES (?, ?, ?, 1, 1, ?, 0, 0, 0, 0, ?, ?, CAST(? AS text[]))""",
                ticket, "o_" + ticket, project, pool, pool, schemeVersion, "{" + bar + "}");
    }

    /** 本项目一版已通告的分账方案，档位行照出厂表抄所列家数行。 */
    private String version(Instant effectiveAt, int... participantCounts) {
        String id = "tdsv_b138id_" + (++seq) + "_" + s;
        jdbc.update("INSERT INTO ticket_distribution_scheme_versions (id, project_id, status, notified_at, effective_at)"
                + " VALUES (?, ?, 'notified', ?, ?)", id, project, Timestamp.from(effectiveAt.minusSeconds(86_400L * 31)),
                Timestamp.from(effectiveAt));
        for (int n : participantCounts) {
            jdbc.update("""
                    INSERT INTO ticket_distribution_participant_tiers (version_id, participant_count, rank_no, share_bps)
                    SELECT ?, participant_count, rank_no, share_bps FROM ticket_distribution_participant_tiers
                     WHERE version_id = 'tdsv_factory' AND participant_count = ?""", id, n);
        }
        return id;
    }

    /** 一笔核销落账（北京当日 21:00）：exclusive 非空为专属核销（直付、不进池），parentTicket 非空为池快照票的入场核销。 */
    private void verification(String merchant, String exclusive, String parentTicket, String entitlementType, YearMonth month, int day,
            long amountCent) {
        Timestamp at = Timestamp.from(month.atDay(day).atTime(13, 0).toInstant(ZoneOffset.UTC));
        String id = "st_b138id_" + (++seq) + "_" + s;
        jdbc.update("INSERT INTO settlement_transactions (id, transaction_no, transaction_type, entitlement_id,"
                        + " entitlement_type, verified_count, total_times, num_people, allocated_revenue_cent,"
                        + " verified_amount_cent, unverified_amount_cent, beneficiary_type, merchant_id, project_id,"
                        + " settlement_status, entitlement_valid_to, exclusive_merchant_id, verification_id, created_at, updated_at,"
                        + " comp_service_fee_cent, parent_ticket_id)"
                        + " VALUES (?, ?, 'verification_settled', ?, ?, 1, 1, 1, ?, ?, 0, 'merchant', ?, ?,"
                        + " 'draft', ?, ?, ?, ?, ?, 0, ?)",
                id, "TN-" + id, "ent_" + id, entitlementType, amountCent, amountCent, merchant, project,
                at, exclusive, "vf_" + id, at, at, parentTicket);
    }

    private List<String> itemIds(String bill) {
        return jdbc.queryForList("SELECT id FROM settlement_items WHERE bill_id = ? AND merchant_id IN (?, ?) ORDER BY id",
                String.class, bill, barA, barB);
    }

    private Session webLogin() throws Exception {
        MvcResult login = mockMvc.perform(post("/api/v1/auth/login").contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsString(Map.of("login_name", finance, "password", PASSWORD))))
                .andExpect(status().isOk())
                .andReturn();
        return new Session(login.getResponse().getCookie("admin_access_token"), login.getResponse().getCookie("XSRF-TOKEN"),
                login.getResponse().getCookie(BrowserDeviceRegistry.COOKIE));
    }

    private JsonNode data(ResultActions result) throws Exception {
        return json.readTree(result.andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8)).path("data");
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
