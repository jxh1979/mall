package com.complex.platform.bar;

// 文件版本：V0.02

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.everyItem;
import static org.hamcrest.Matchers.hasItem;
import static org.hamcrest.Matchers.not;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.complex.platform.support.CustomerTicketPaymentFixture;
import com.complex.platform.support.StaffRequestFixture;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.RequestPostProcessor;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * 第十八批 R 段第 142 条 142-R1（BSM:1081「出现任何金额的差额一律进复核、定位责任」「短款补足即为处理完毕，不另计处罚扣款。
 * 长款同样必须登记，并由财务调取视频录像查明差额产生的原因；长款当期计入该商户营业外收入并单独留痕可查」；ENUM:115「有差异待复核、已平账」；
 * PGM:664「差异认定……由该酒吧对应的财务 BP 负责」）：财务复核平账。开班、班结、复核都按后台真实请求形状（蛇形键）走真实入口与真实授权链。
 */
@SpringBootTest(properties = {
        "spring.datasource.url=${SETTLE_TEST_DB_URL:jdbc:postgresql://127.0.0.1:5432/complex_test}",
        "spring.datasource.username=complex",
        "spring.datasource.password=${COMPLEX_DATABASE_PASSWORD:complex_dev_pwd}"
})
@AutoConfigureMockMvc
@Transactional
class BarShiftResolveJdbcTests {

    @Autowired private MockMvc mockMvc;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private ObjectMapper json;
    @Autowired private PlatformTransactionManager transactions;

    private String s;
    private String project;
    private String otherProject;
    private String bar;
    private String financeId;
    private RequestPostProcessor cashier;
    private RequestPostProcessor finance;
    private RequestPostProcessor otherProjectFinance;
    private StaffRequestFixture staffs;

    @BeforeEach
    void seed() {
        s = UUID.randomUUID().toString().replace("-", "").substring(0, 10);
        project = "project_bsr_" + s;
        otherProject = "project_bsr_other_" + s;
        bar = "bar_bsr_" + s;
        jdbc.update("INSERT INTO projects (id, venue_type, name, status, created_at, updated_at)"
                + " VALUES (?, 'complex', '交班复核综合体', 'active', now(), now()), (?, 'complex', '交班复核别的综合体', 'active', now(), now())",
                project, otherProject);
        jdbc.update("INSERT INTO merchants (id, merchant_name, merchant_type, status, created_at, updated_at, project_id)"
                + " VALUES (?, '交班复核酒吧', 'bar', 'active', now(), now(), ?)", bar, project);
        // 班结过合同准入闸：本酒吧有一份含酒吧业务的生效合同。
        jdbc.update("INSERT INTO contracts(id,merchant_id,contract_subject_id,settlement_subject_id,effective_date,expiry_date,"
                + "lifecycle_status,allowed_business_scope,created_at,updated_at) VALUES(?,?,?,?,current_date-1,current_date+365,"
                + "'effective','[\"bar\"]'::jsonb,now(),now())", "bsr_ct_" + s, bar, bar, bar);
        staffs = new StaffRequestFixture(jdbc);
        cashier = staffs.staff("usr_bsr_cashier_" + s, "staff", project, bar, "bar.shift.manage", "bar.shift.close");
        financeId = "usr_bsr_fin_" + s;
        finance = staffs.staff(financeId, "staff", project, null, "finance.daily_close.manage", "evidence.attachment.create");
        otherProjectFinance = staffs.staff("usr_bsr_fin_other_" + s, "staff", otherProject, null, "finance.daily_close.manage",
                "evidence.attachment.create");
    }

    /** 短款：收银员与别的综合体的财务都不能复核；本综合体财务录入补款后平账，补款人记开班收银员，不写台账；已平账再办 409。 */
    @Test
    void shortageResolvedBySameProjectFinanceWithoutLedgerRow() throws Exception {
        String shift = closedShift("short", 19_900);
        assertThat(jdbc.queryForObject("SELECT needs_review FROM bar_shifts WHERE id = ?", Boolean.class, shift)).isTrue();

        resolve(cashier, shift, Map.of("idempotency_key", "bsr-r-cashier-" + s)).andExpect(status().isForbidden());
        resolve(otherProjectFinance, shift, Map.of("idempotency_key", "bsr-r-other-" + s))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.detail_code").value("CROSS_PROJECT_FORBIDDEN"));

        Map<String, Object> repayment = repayment(mockMvc, finance, shift, "bsr-r-ok-" + s, 100);
        resolve(finance, shift, repayment).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.needs_review").value(false))
                .andExpect(jsonPath("$.data.cash_diff_cent").value(-100))
                .andExpect(jsonPath("$.data.resolved_by_user_id").value(financeId))
                .andExpect(jsonPath("$.data.resolved_at").isNotEmpty())
                .andExpect(jsonPath("$.data.shortage_repaid_cent").value(100))
                .andExpect(jsonPath("$.data.shortage_repay_method").value("cash"))
                .andExpect(jsonPath("$.data.shortage_evidence_attachment_ids", equalTo(repayment.get("evidence_attachment_ids"))));
        String cashierId = "usr_bsr_cashier_" + s;
        assertThat(jdbc.queryForMap("SELECT shortage_repaid_cent, shortage_repay_method, jsonb_array_length(shortage_evidence_attachment_ids) AS files,"
                + " responsible_user_id FROM bar_shifts WHERE id = ?", shift))
                .isEqualTo(Map.of("shortage_repaid_cent", 100L, "shortage_repay_method", "cash", "files", 1, "responsible_user_id", cashierId));
        assertThat(jdbc.queryForMap("SELECT metadata->>'shortage_repaid_cent' AS cent, metadata->>'shortage_repay_method' AS method,"
                + " metadata->>'responsible_user_id' AS payer, metadata->'evidence_attachment_ids'->>0 AS file"
                + " FROM audit_events WHERE event_name = 'bar.shift_resolved' AND metadata->>'operation_id' = ?", "resolveBarShift:" + shift))
                .isEqualTo(Map.of("cent", "100", "method", "cash", "payer", cashierId,
                        "file", ((List<?>) repayment.get("evidence_attachment_ids")).get(0)));
        assertThat(jdbc.queryForObject("SELECT count(*) FROM ar_ap_items WHERE source_id = ?", Integer.class, shift)).isZero();

        resolve(finance, shift, Map.of("idempotency_key", "bsr-r-again-" + s))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.detail_code").value("BAR_SHIFT_NOT_PENDING_REVIEW"));
    }

    /**
     * 第十八批 ED 段第 640 条（2026-12-01 看-17 操作员原话「要求录入补足实际金额，补款人、补款方式和凭证……金额不足不允许平账」；
     * BSM:1082「不补足不能结账交班」）：金额、方式、凭证缺一不可，凭证须是本班次真实上传的；少补 1 分 409、多补 1 分 400，班次仍待复核、不能签字。
     */
    @Test
    void shortageNeedsFullRepaymentWithEvidence() throws Exception {
        String shift = closedShift("pay", 19_900);
        String another = closedShift("pay2", 19_900);

        Map<String, Object> full = repayment(mockMvc, finance, shift, "bsr-p-ok-" + s, 100);
        for (Map.Entry<String, String> field : Map.of("shortage_repaid_cent", "实际补足金额", "shortage_repay_method", "补款方式",
                "evidence_attachment_ids", "补款凭证").entrySet()) {
            Map<String, Object> missing = changed(full, field.getKey(), null);
            missing.remove(field.getKey());
            resolve(finance, shift, missing).andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.detail_code").value("VALIDATION_FAILED"))
                    .andExpect(jsonPath("$.message").value(containsString(field.getValue())));
        }
        resolve(finance, shift, changed(full, "shortage_repay_method", "stored_value")).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value(containsString("补款方式")));
        resolve(finance, shift, changed(full, "evidence_attachment_ids", List.of("att_bsr_none_" + s))).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.detail_code").value("EVIDENCE_ATTACHMENT_NOT_FOUND"));
        resolve(finance, shift, changed(full, "evidence_attachment_ids", List.of(receipt(mockMvc, finance, another))))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.detail_code").value("EVIDENCE_BINDING_MISMATCH"));

        resolve(finance, shift, changed(full, "shortage_repaid_cent", 99)).andExpect(status().isConflict())
                .andExpect(jsonPath("$.detail_code").value("BAR_SHIFT_SHORTAGE_NOT_COVERED"))
                .andExpect(jsonPath("$.message").value(containsString("差 0.01 元")));
        resolve(finance, shift, changed(full, "shortage_repaid_cent", 101)).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value(containsString("不能超过短款额 1.00 元")));
        assertThat(jdbc.queryForObject("SELECT needs_review FROM bar_shifts WHERE id = ?", Boolean.class, shift)).isTrue();
        mockMvc.perform(post("/api/v1/bar/shifts/" + shift + "/sign").with(cashier).contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsString(Map.of("idempotency_key", "bsr-p-sign-" + s))))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.detail_code").value("BAR_SHIFT_NOT_BALANCED"));

        resolve(finance, shift, full).andExpect(status().isOk()).andExpect(jsonPath("$.data.needs_review").value(false));
    }

    /** 第 640 条：补款凭证按班次酒吧所属综合体定界——不挂商户的综合体财务能传，别的综合体不能；本酒吧财务能回读，别的酒吧不能。 */
    @Test
    void repaymentEvidenceFollowsTheShiftScope() throws Exception {
        String shift = closedShift("scope", 19_900);
        String otherBar = "bar_bsr_nb_" + s;
        jdbc.update("INSERT INTO merchants (id, merchant_name, merchant_type, status, created_at, updated_at, project_id)"
                + " VALUES (?, '交班复核邻店酒吧', 'bar', 'active', now(), now(), ?)", otherBar, project);
        String file = "/api/v1/evidence/attachments/" + receipt(mockMvc, finance, shift) + "/file";

        mockMvc.perform(get(file).with(staffs.staff("usr_bsr_rd_" + s, "staff", project, bar, "finance.daily_close.manage",
                "evidence.timeline.view"))).andExpect(status().isOk());
        mockMvc.perform(get(file).with(staffs.staff("usr_bsr_rn_" + s, "staff", project, otherBar, "finance.daily_close.manage",
                "evidence.timeline.view"))).andExpect(status().isForbidden());
        upload(mockMvc, otherProjectFinance, shift).andExpect(status().isForbidden())
                .andExpect(jsonPath("$.detail_code").value("CROSS_PROJECT_FORBIDDEN"));
    }

    /** 第 640 条：库里补款金额、方式、凭证三列同空同有，金额大于 0、方式在闭集、凭证不能是空数组。 */
    @Test
    void repaymentColumnsAreAllOrNothing() throws Exception {
        String shift = closedShift("columns", 19_900);
        for (String columns : List.of("shortage_repaid_cent = 100",
                "shortage_repaid_cent = 0, shortage_repay_method = 'cash', shortage_evidence_attachment_ids = '[\"att\"]'",
                "shortage_repaid_cent = 100, shortage_repay_method = 'stored_value', shortage_evidence_attachment_ids = '[\"att\"]'",
                "shortage_repaid_cent = 100, shortage_repay_method = 'cash', shortage_evidence_attachment_ids = '[]'")) {
            assertThatThrownBy(() -> update(columns, shift)).as(columns).isInstanceOf(DataIntegrityViolationException.class);
        }
        update("shortage_repaid_cent = 100, shortage_repay_method = 'cash', shortage_evidence_attachment_ids = '[\"att\"]'", shift);
    }

    /** 长款：不填录像查明的原因 400；填了即平账，记该酒吧营业外收入（内部核算、已确认）恰 1 行；实点正好的班次不在待复核 409。 */
    @Test
    void overageNeedsCauseAndPostsNonOperatingIncome() throws Exception {
        // 先把两班都班结：失败的请求会把测试事务标成只回滚，之后班结的准入闸求值（保存点）即按失败关闭进复核。
        String shift = closedShift("over", 20_100);
        String balanced = closedShift("even", 20_000);

        resolve(finance, shift, Map.of("idempotency_key", "bsr-o-nocause-" + s)).andExpect(status().isBadRequest());
        resolve(finance, shift, Map.of("idempotency_key", "bsr-o-ok-" + s, "overage_cause", "录像见客人多付 1 元"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.needs_review").value(false))
                .andExpect(jsonPath("$.data.overage_cause").value("录像见客人多付 1 元"));
        assertThat(jdbc.queryForList("SELECT direction, source_type, counterparty_id, merchant_id, amount_cent, status, project_id"
                + " FROM ar_ap_items WHERE source_id = ?", shift))
                .singleElement()
                .isEqualTo(Map.of("direction", "internal_accounting", "source_type", "bar_shift_overage",
                        "counterparty_id", bar, "merchant_id", bar, "amount_cent", 100L, "status", "settled",
                        "project_id", project));

        resolve(finance, balanced, Map.of("idempotency_key", "bsr-e-" + s))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.detail_code").value("BAR_SHIFT_NOT_PENDING_REVIEW"));
    }

    /**
     * 第十八批 R 段第 142 条 142-R3（BSM:1848「财务看退款、差异、日结和结算依据。」；PGM:664「差异认定……由该酒吧对应的财务 BP 负责」）：
     * 对账页复核区块按后台真实请求读班次列表——只持日结管理码、本人项目为本综合体的财务 200 且只见本综合体酒吧的班次，
     * 别的综合体酒吧的班次不在其中；交班管理码与日结管理码都不持 403。
     */
    @Test
    void financeWithoutShiftManageListsOnlyReachableProjectShifts() throws Exception {
        String own = closedShift("list", 19_900);
        String otherBar = "bar_bsr_ob_" + s;
        jdbc.update("INSERT INTO merchants (id, merchant_name, merchant_type, status, created_at, updated_at, project_id)"
                + " VALUES (?, '交班复核别的综合体酒吧', 'bar', 'active', now(), now(), ?)", otherBar, otherProject);
        RequestPostProcessor otherCashier = staffs.staff("usr_bsr_oc_" + s, "staff", otherProject, otherBar, "bar.shift.manage");
        String foreign = CustomerTicketPaymentFixture.read(mockMvc.perform(post("/api/v1/bar/shifts/open").with(otherCashier)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsString(Map.of("idempotency_key", "bsr-open-foreign-" + s, "bar_id", otherBar,
                                "cashier_user_id", "usr_bsr_oc_" + s, "opening_cash_cent", 10_000))))
                .andExpect(status().isOk()), "$.data.id");

        mockMvc.perform(get("/api/v1/bar/shifts").with(finance))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.items[*].id", hasItem(own)))
                .andExpect(jsonPath("$.data.items[*].id", not(hasItem(foreign))))
                .andExpect(jsonPath("$.data.items[*].bar_id", everyItem(equalTo(bar))));
        mockMvc.perform(get("/api/v1/bar/shifts")
                        .with(staffs.staff("usr_bsr_none_" + s, "staff", project, null, "bar.order.view")))
                .andExpect(status().isForbidden());
    }

    // ---------- helpers ----------

    /** 短款复核请求体（第 640 条）：财务先走真实上传接口传本班次补款凭证，再带金额、方式与凭证。 */
    static Map<String, Object> repayment(MockMvc mvc, RequestPostProcessor who, String shiftId, String key, long cent) throws Exception {
        return new LinkedHashMap<>(Map.of("idempotency_key", key, "shortage_repaid_cent", cent, "shortage_repay_method", "cash",
                "evidence_attachment_ids", List.of(receipt(mvc, who, shiftId))));
    }

    private static String receipt(MockMvc mvc, RequestPostProcessor who, String shiftId) throws Exception {
        return CustomerTicketPaymentFixture.read(upload(mvc, who, shiftId).andExpect(status().isOk()), "$.data.id");
    }

    private static ResultActions upload(MockMvc mvc, RequestPostProcessor who, String shiftId) throws Exception {
        return mvc.perform(multipart("/api/v1/evidence/attachments/upload")
                .file(new MockMultipartFile("file", "receipt.jpg", "image/jpeg", "补款凭证".getBytes(StandardCharsets.UTF_8)))
                .param("business_type", "bar_shift").param("business_id", shiftId).param("attachment_role", "payment_receipt")
                .with(who));
    }

    /** 换掉一个字段、另用一个幂等键。 */
    private Map<String, Object> changed(Map<String, Object> body, String field, Object value) {
        Map<String, Object> copy = new LinkedHashMap<>(body);
        copy.put("idempotency_key", "bsr-p-" + UUID.randomUUID());
        copy.put(field, value);
        return copy;
    }

    /** 在保存点里直改班次行，约束拒绝时不毁掉测试事务。 */
    private void update(String columns, String shiftId) {
        TransactionTemplate savepoint = new TransactionTemplate(transactions);
        savepoint.setPropagationBehavior(TransactionDefinition.PROPAGATION_NESTED);
        savepoint.executeWithoutResult(tx -> jdbc.update("UPDATE bar_shifts SET " + columns + " WHERE id = ?", shiftId));
    }

    /** 商户侧收银员开班（备用金 200 元，无收款）后按实点现金班结，返回班次号。 */
    private String closedShift(String tag, long declaredCashCent) throws Exception {
        String shift = CustomerTicketPaymentFixture.read(mockMvc.perform(post("/api/v1/bar/shifts/open").with(cashier)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsString(Map.of("idempotency_key", "bsr-open-" + tag + "-" + s, "bar_id", bar,
                                "cashier_user_id", "usr_bsr_cashier_" + s, "opening_cash_cent", 20_000))))
                .andExpect(status().isOk()), "$.data.id");
        mockMvc.perform(post("/api/v1/bar/shifts/" + shift + "/close").with(cashier)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsString(Map.of("idempotency_key", "bsr-close-" + tag + "-" + s,
                                "declared_cash_cent", declaredCashCent))))
                .andExpect(status().isOk());
        return shift;
    }

    private ResultActions resolve(RequestPostProcessor who, String shiftId, Map<String, Object> body) throws Exception {
        return mockMvc.perform(post("/api/v1/bar/shifts/" + shiftId + "/resolve").with(who)
                .contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsString(body)));
    }
}
