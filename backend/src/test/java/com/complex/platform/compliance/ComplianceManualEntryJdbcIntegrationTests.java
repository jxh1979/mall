// 文件版本：V0.03
package com.complex.platform.compliance;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.complex.platform.amusement.AmusementBusinessDayTestFixture;
import com.complex.platform.common.LocalZone;
import com.complex.platform.support.StaffRequestFixture;
import com.jayway.jsonpath.JsonPath;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.util.UUID;
import org.hamcrest.Matchers;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.RequestPostProcessor;
import org.springframework.transaction.annotation.Transactional;

/**
 * 第十八批 AN 段第 258 条（PGM:531「管理证照、资质、保险和合同关键日期的到期预警与到期阻断……」）：合规提醒页扫描、补录合同关键日期、
 * 补录证照三处按页面实发的请求体落库。扫描基准日留空按当天、操作人取登录人（BSM:940）；合同关键日期的商户由合同带出。
 * 真库、真实授权链，请求体按前端蛇形键。
 */
@SpringBootTest(properties = {
        "spring.datasource.url=${SETTLE_TEST_DB_URL:jdbc:postgresql://127.0.0.1:5432/complex_test}",
        "spring.datasource.username=complex",
        "spring.datasource.password=${COMPLEX_DATABASE_PASSWORD:complex_dev_pwd}"
})
@AutoConfigureMockMvc
@Transactional
class ComplianceManualEntryJdbcIntegrationTests {

    private static final String BASE = "/api/v1/compliance";

    @Autowired private MockMvc mockMvc;
    @Autowired private JdbcTemplate jdbc;

    private final String suffix = UUID.randomUUID().toString().replace("-", "").substring(0, 12);
    private final LocalDate today = LocalDate.now(LocalZone.ID);
    private String project;
    private String merchant;
    private StaffRequestFixture staffs;
    private RequestPostProcessor platform;

    @BeforeEach
    void seed() {
        project = AmusementBusinessDayTestFixture.complex(jdbc);
        merchant = merchant("a");
        staffs = new StaffRequestFixture(jdbc);
        platform = staffs.staff("cme_p_" + suffix, "platform_admin", project, null, "compliance.reminder.scan",
                "compliance.contract_key_date.manage", "compliance.expiry_item.manage");
    }

    /** 258-R1①③ 页面基准日留空、不带操作人：按当天生成提醒，扫描留痕的操作人是登录账号。 */
    @Test
    void scanWithoutDateOrOperatorUsesTodayAndRecordsLoggedInOperator() throws Exception {
        String keyDate = keyDate(contract(merchant), today.plusDays(10));
        String key = key();
        send(platform, "/reminders/scan", "{\"idempotency_key\":\"" + key + "\",\"default_lookahead_days\":30}")
                .andExpect(status().isOk());
        assertThat(jdbc.queryForObject("SELECT reminder_type || '@' || reminder_at FROM compliance_reminders WHERE source_id = ?",
                String.class, keyDate)).isEqualTo("upcoming@" + today);
        assertThat(jdbc.queryForObject("SELECT actor_id FROM audit_events WHERE event_name = 'compliance.reminder.scan'"
                + " AND idempotency_key = ?", String.class, key)).isEqualTo("cme_p_" + suffix);
        // 326-R1（PGM:287 提示与通知全部中文）：合同关键日期提醒的说明照证照提醒写「将于……到期」，后台列表返回同一句。
        String expected = "续约通知将于" + today.plusDays(10) + "到期";
        assertThat(jdbc.queryForObject("SELECT message FROM compliance_reminders WHERE source_id = ?", String.class, keyDate))
                .isEqualTo(expected).doesNotContain("is ");
        RequestPostProcessor viewer = staffs.staff("cme_v_" + suffix, "staff", project, merchant, "compliance.reminder.view");
        mockMvc.perform(get(BASE + "/reminders").with(viewer))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.items[?(@.source_id == '" + keyDate + "')].message", Matchers.contains(expected)));
    }

    /** 258-R1② 选了基准日仍按所给日期生成。 */
    @Test
    void scanWithDateUsesGivenDate() throws Exception {
        String keyDate = keyDate(contract(merchant), today.plusDays(10));
        send(platform, "/reminders/scan", "{\"idempotency_key\":\"" + key() + "\",\"scan_date\":\"" + today.plusDays(11)
                + "\",\"default_lookahead_days\":30}")
                .andExpect(status().isOk());
        assertThat(jdbc.queryForObject("SELECT reminder_type || '@' || reminder_at FROM compliance_reminders WHERE source_id = ?",
                String.class, keyDate)).isEqualTo("expired@" + today.plusDays(11));
        // 326-R1：已过期一类写「已于……到期」。
        assertThat(jdbc.queryForObject("SELECT message FROM compliance_reminders WHERE source_id = ?", String.class, keyDate))
                .isEqualTo("续约通知已于" + today.plusDays(10) + "到期");
    }

    /** 258-R2① 页面请求体不带商户：商户由合同带出，责任人照请求体入库。 */
    @Test
    void contractKeyDateTakesMerchantFromContract() throws Exception {
        String contract = contract(merchant);
        createKeyDate(platform, contract, "renewal_notice")
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.merchant_id").value(merchant));
        assertThat(jdbc.queryForObject("SELECT merchant_id || '|' || owner_user_id || '|' || date_type FROM contract_key_dates"
                + " WHERE contract_id = ?", String.class, contract))
                .isEqualTo(merchant + "|cme_p_" + suffix + "|renewal_notice");
    }

    /** 258-R2②③④ 合同编号填错 400「关联合同不存在」；商户账号用别家商户的合同 403；旧页面的日期类型 renewal 仍 400（防回流）。 */
    @Test
    void contractKeyDateRejections() throws Exception {
        createKeyDate(platform, "ct_missing_" + suffix, "renewal_notice")
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message", Matchers.containsString("关联合同不存在")));
        RequestPostProcessor merchantB = staffs.staff("cme_m_" + suffix, "staff", project, merchant("b"),
                "compliance.contract_key_date.manage");
        createKeyDate(merchantB, contract(merchant), "renewal_notice")
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.detail_code").value("CROSS_MERCHANT_FORBIDDEN"));
        createKeyDate(platform, contract(merchant), "renewal")
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.detail_code").value("VALIDATION_FAILED"));
    }

    /** 258-R3 页面补录证照的新请求体（主体即所选商户、责任人为登录人）能落库。 */
    @Test
    void expiryItemFromPageShapePersistsMerchantAsSubject() throws Exception {
        send(platform, "/expiry-items", "{\"idempotency_key\":\"" + key() + "\",\"subject_type\":\"merchant\",\"subject_id\":\""
                + merchant + "\",\"merchant_id\":\"" + merchant + "\",\"item_type\":\"business_license\",\"item_name\":\"营业执照\","
                + "\"document_no\":\"LIC-9\",\"valid_to\":\"" + today.plusYears(1) + "\",\"source_type\":\"manual\","
                + "\"human_confirmed\":true,\"owner_user_id\":\"cme_p_" + suffix + "\"}")
                .andExpect(status().isOk());
        assertThat(jdbc.queryForObject("SELECT subject_id || '|' || owner_user_id FROM compliance_expiry_items WHERE merchant_id = ?",
                String.class, merchant)).isEqualTo(merchant + "|cme_p_" + suffix);
    }

    /**
     * 第十八批 DB 段 440-R3（第十八批裁决 103 问 2「只提醒不阻断，提前量按类型单独配」；规矩 45）：补录的装修截止日按「装修截止日」类型的预警提前月数
     * （出厂 3 个月）出提醒、不看扫描的提前天数；改配 1 个月后 50 天后到期的不提醒；过期只出不阻断的已到期提醒。
     */
    @Test
    void fitoutDeadlineRemindsByTypeWarningMonthsAndNeverBlocks() throws Exception {
        String a = fitout(contract(merchant), today.plusDays(80));
        scan();
        assertThat(reminderFacts(a)).containsExactly("upcoming|false");
        mockMvc.perform(put(BASE + "/item-type-configs/fitout_deadline").with(platform).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"idempotency_key\":\"" + key() + "\",\"warning_months\":1,\"warning_min_months\":1,\"warning_max_months\":6}"))
                .andExpect(status().isOk());
        String b = fitout(contract(merchant), today.plusDays(50));
        scan();
        assertThat(reminderFacts(b)).isEmpty();
        String c = fitout(contract(merchant), today.minusDays(1));
        scan();
        assertThat(reminderFacts(c)).containsExactly("expired|false");
    }

    /**
     * 第十八批 DB 段 440-R3（第十八批裁决 103 问 2「合同生效后装修延期在合规提醒页改那条提醒」）：同一合同再补录装修截止日即替换——原条存档、原提醒关闭，
     * 留痕记存档条数；变更链（rent_terms.parentContractId，同商户）上前序合同的有效条一并存档。
     */
    @Test
    void fitoutDeadlineEntryReplacesActiveOneAlongChain() throws Exception {
        String a = contract(merchant);
        String first = fitout(a, today.plusDays(30));
        scan();
        assertThat(jdbc.queryForList("SELECT status FROM compliance_reminders WHERE source_id = ?", String.class, first)).containsExactly("open");
        String second = fitout(a, today.plusDays(60));
        assertThat(jdbc.queryForList("SELECT status FROM compliance_reminders WHERE source_id = ?", String.class, first)).containsExactly("closed");
        assertThat(jdbc.queryForList("SELECT id || '|' || status FROM contract_key_dates WHERE contract_id = ? ORDER BY due_date", String.class, a))
                .containsExactly(first + "|archived", second + "|active");
        assertThat(jdbc.queryForObject("SELECT metadata->>'archived_count' FROM audit_events WHERE event_name = 'compliance.contract_key_date.create'"
                + " AND business_id = ?", String.class, second)).isEqualTo("1");

        String b = "cme_ct_" + UUID.randomUUID().toString().replace("-", "").substring(0, 16);
        jdbc.update("""
                INSERT INTO contracts (id, merchant_id, contract_subject_id, settlement_subject_id, effective_date, expiry_date,
                    rent_terms, lifecycle_status, project_id, created_at, updated_at)
                VALUES (?, ?, ?, ?, DATE '2026-01-01', DATE '2028-12-31', jsonb_build_object('parentContractId', CAST(? AS text)),
                    'effective', ?, now(), now())""", b, merchant, merchant, merchant, a, project);
        String third = fitout(b, today.plusDays(90));
        assertThat(jdbc.queryForList("SELECT id FROM contract_key_dates WHERE contract_id IN (?, ?) AND status = 'active'", String.class, a, b))
                .containsExactly(third);
    }

    private String fitout(String contract, LocalDate due) throws Exception {
        String body = send(platform, "/contract-key-dates", "{\"idempotency_key\":\"" + key() + "\",\"contract_id\":\"" + contract
                + "\",\"title\":\"装修截止日\",\"date_type\":\"fitout_deadline\",\"due_date\":\"" + due
                + "\",\"source_type\":\"manual\",\"human_confirmed\":true,\"owner_user_id\":\"cme_p_" + suffix + "\"}")
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        return JsonPath.read(body, "$.data.id");
    }

    private void scan() throws Exception {
        send(platform, "/reminders/scan", "{\"idempotency_key\":\"" + key() + "\",\"default_lookahead_days\":30}").andExpect(status().isOk());
    }

    private java.util.List<String> reminderFacts(String keyDate) {
        return jdbc.queryForList("SELECT reminder_type || '|' || blocking_suggested FROM compliance_reminders"
                + " WHERE source_type = 'contract_key_date' AND source_id = ? ORDER BY reminder_type", String.class, keyDate);
    }

    private ResultActions createKeyDate(RequestPostProcessor who, String contract, String dateType) throws Exception {
        return send(who, "/contract-key-dates", "{\"idempotency_key\":\"" + key() + "\",\"contract_id\":\"" + contract
                + "\",\"title\":\"续约通知\",\"date_type\":\"" + dateType + "\",\"due_date\":\"" + today.plusDays(60)
                + "\",\"source_type\":\"manual\",\"human_confirmed\":true,\"owner_user_id\":\"cme_p_" + suffix + "\"}");
    }

    private ResultActions send(RequestPostProcessor who, String path, String body) throws Exception {
        return mockMvc.perform(post(BASE + path).with(who)
                .contentType(MediaType.APPLICATION_JSON).content(body));
    }

    private String merchant(String tag) {
        String id = "cme_mer_" + tag + "_" + suffix;
        jdbc.update("INSERT INTO merchants(id,merchant_name,merchant_type,project_id,status,created_at,updated_at)"
                + " VALUES(?,?,'bar',?,'active',now(),now())", id, "合规回归商户" + tag, project);
        return id;
    }

    private String contract(String merchantId) {
        String id = "cme_ct_" + UUID.randomUUID().toString().replace("-", "").substring(0, 16);
        jdbc.update("""
                INSERT INTO contracts (id, merchant_id, contract_subject_id, settlement_subject_id, effective_date, expiry_date,
                    lifecycle_status, project_id, created_at, updated_at)
                VALUES (?, ?, ?, ?, DATE '2026-01-01', DATE '2028-12-31', 'effective', ?, now(), now())""",
                id, merchantId, merchantId, merchantId, project);
        return id;
    }

    private String keyDate(String contract, LocalDate due) {
        String id = "ckd_cme_" + UUID.randomUUID().toString().replace("-", "").substring(0, 16);
        jdbc.update("""
                INSERT INTO contract_key_dates (id, contract_id, merchant_id, date_type, title, due_date, reminder_days, status,
                    owner_user_id, source_type, human_confirmed, evidence_attachment_ids, created_at, updated_at)
                VALUES (?, ?, ?, 'renewal_notice', '续约通知', ?, '[]'::jsonb, 'active', 'owner', 'manual', TRUE, '[]'::jsonb, now(), now())
                """, id, contract, merchant, due);
        return id;
    }

    private String key() {
        return "cme-" + UUID.randomUUID();
    }
}
