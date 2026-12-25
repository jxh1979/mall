package com.complex.platform.ticketing;

// 文件版本：V0.07

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.authentication;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.complex.platform.access.AccessActor;
import com.complex.platform.auth.SessionIssuer;
import com.complex.platform.common.api.ApiException;
import com.complex.platform.support.PaymentConfirmationFixture;
import com.complex.platform.support.StaffRequestFixture;
import com.complex.platform.support.TestSecurityActors;
import com.complex.platform.ticketing.dto.StatusChangeRequest;
import com.complex.platform.ticketing.dto.TicketRefundRequest;
import java.time.Instant;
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
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.RequestPostProcessor;
import org.springframework.transaction.annotation.Transactional;

/**
 * TK-05-R1 普通退款理由五类闭集（BSM:804「只有票种规则明确允许、活动或场次取消、平台或履约方无法提供服务、重复扣款、法律法规要求这五种情形
 * 才允许退款……确需在五种情形之外退款的，只能由持授权 U 盘密钥的最高权限逐笔放行」「最高权限逐笔放行不解除已开始核销后的退款禁止」；
 * BSM:785「票种规则明确允许退款」出厂默认关闭、逐票种开启；BSM:806 记录退款原因、责任主体、适用规则版本）。
 * 第十八批 AH 段第 256 条 256-R1：确认拨付填的原路退回结果落退款单、进成功留痕（BSM:806「原路退回结果」；PGM:899「结果是什么，都要能查到」）。
 */
@SpringBootTest(properties = {
        "spring.datasource.url=${SETTLE_TEST_DB_URL:jdbc:postgresql://127.0.0.1:5432/complex_test}",
        "spring.datasource.username=complex",
        "spring.datasource.password=${COMPLEX_DATABASE_PASSWORD:complex_dev_pwd}"
})
@AutoConfigureMockMvc
@Transactional
class TicketRefundReasonJdbcIntegrationTests {

    @Autowired private JdbcTicketingRepository repository;
    @Autowired private TicketRefundService refundService;
    @Autowired private JdbcTemplate jdbcTemplate;
    @Autowired private MockMvc mockMvc;

    private final Instant now = Instant.now();
    private String suffix;
    private String orderId;
    private String instA;
    private String instB;
    private String entityId;

    @BeforeEach
    void seed() {
        suffix = UUID.randomUUID().toString().replace("-", "").substring(0, 10);
        orderId = "o_tk05r1_" + suffix;
        instA = "inst_tk05r1_a_" + suffix;
        instB = "inst_tk05r1_b_" + suffix;
        entityId = "be_tk05r1_" + suffix;
        jdbcTemplate.update("""
                INSERT INTO business_entities (id, entity_name, entity_role, status, created_at, updated_at)
                VALUES (?, '活动主办公司', 'project_company', 'active', now(), now())""", entityId);
        String ticketTypeId = "tt_tk05r1_" + suffix;
        // 票种出厂默认不可退（refundable=false）。
        repository.saveTicketType(new TicketTypeRecord(
                ticketTypeId, "不可退票种", "weekday_weekend_holiday",
                9900L, 11900L, 12900L, false, "published", null, null, now, now, null, 0, null, false, null,
                TicketTypeRecord.NO_COMBO_DISCOUNT));
        repository.saveTicketOrder(new TicketOrderRecord(
                orderId, "TO-" + suffix, null, ticketTypeId, null,
                2, java.time.LocalDate.now().plusDays(3), "miniapp", "13900000000",
                19800L, null, 19800L, 0L, "CNY", "paid", "issued", "created", now, now, null, now, null, null));
        String templateId = "tpl_tk05r1_" + suffix;
        repository.saveEntitlementTemplate(new EntitlementTemplateRecord(
                templateId, "Entry", "entry", 1, 9900L, "active", null, null, null, null, now, now,
                null, null, null, null));
        repository.saveTicketInstance(new TicketInstanceRecord(
                instA, "TN-A-" + suffix, orderId, ticketTypeId, 1, 1, 1, null, null, "active", null, null, now, now));
        repository.saveTicketInstance(new TicketInstanceRecord(
                instB, "TN-B-" + suffix, orderId, ticketTypeId, 2, 1, 1, null, null, "active", null, null, now, now));
        repository.saveIssuedEntitlement(new IssuedEntitlementRecord(
                "ent_tk05r1_a_" + suffix, "EA-" + suffix, ticketTypeId, orderId, templateId, "entry",
                null, null, null, 1, 0, 9900L, "active", now, now.plusSeconds(86400), now, now, 1, 9900L,
                null, null, null, null, instA, 1, null, null));
        // 实例 B 已核销（used_times=1）。
        repository.saveIssuedEntitlement(new IssuedEntitlementRecord(
                "ent_tk05r1_b_" + suffix, "EB-" + suffix, ticketTypeId, orderId, templateId, "entry",
                null, null, null, 1, 1, 9900L, "active", now, now.plusSeconds(86400), now, now, 1, 9900L,
                null, null, null, null, instB, 1, null, null));
        TestSecurityActors.asPlatformAdmin("usr_tk05r1_requester");
    }

    @AfterEach
    void tearDown() {
        TestSecurityActors.clear();
    }

    /** 活动或场次取消：不看票种开关，不可退票种也可申请；记录理由码、责任主体与申请时票种开关快照。 */
    @Test
    void eventCancelledRefundAllowedOnNonRefundableType() {
        TicketRefundRecord refund = refundService.requestRefund(request("r1-ec", "event_cancelled", entityId, instA));

        Map<String, Object> row = jdbcTemplate.queryForMap(
                "SELECT status, reason_code, responsible_entity_id, ticket_type_refundable_snapshot FROM ticket_refunds WHERE id = ?",
                refund.id());
        assertThat(row).containsEntry("status", "requested")
                .containsEntry("reason_code", "event_cancelled")
                .containsEntry("responsible_entity_id", entityId)
                .containsEntry("ticket_type_refundable_snapshot", false);
    }

    /** 票种规则明确允许：仍须票种开关为允许（出厂默认关闭）。 */
    @Test
    void ticketTypeRuleReasonStillRequiresRefundableFlag() {
        assertThatThrownBy(() -> refundService.requestRefund(request("r1-ttr", "ticket_type_rule", null, instA)))
                .isInstanceOf(ApiException.class)
                .extracting(e -> ((ApiException) e).code()).isEqualTo("TICKET_TYPE_NOT_REFUNDABLE");
    }

    /** 缺理由码、闭集外理由、或从普通入口提交通票安全例外：一律拒。 */
    @Test
    void refundWithoutReasonCodeRejected() {
        for (String code : new String[] {null, "special_approval", "safety_exception"}) {
            assertThatThrownBy(() -> refundService.requestRefund(request("r1-none-" + code, code, entityId, instA)))
                    .isInstanceOf(ApiException.class)
                    .extracting(e -> ((ApiException) e).code()).isEqualTo("REFUND_REASON_CODE_REQUIRED");
        }
    }

    /** BSM:806「系统完整记录退款原因、责任主体……」：每笔退款（含票种规则明确允许）都须写明责任主体（主体主数据中的法律主体）。 */
    @Test
    void everyReasonRequiresResponsibleEntity() {
        jdbcTemplate.update("UPDATE ticket_types SET refundable = TRUE WHERE id = ?", "tt_tk05r1_" + suffix);
        assertThatThrownBy(() -> refundService.requestRefund(request("r1-ttr-noent", "ticket_type_rule", null, instA)))
                .isInstanceOf(ApiException.class)
                .extracting(e -> ((ApiException) e).code()).isEqualTo("REFUND_RESPONSIBLE_ENTITY_REQUIRED");
        assertThatThrownBy(() -> refundService.requestRefund(request("r1-noent", "duplicate_charge", null, instA)))
                .isInstanceOf(ApiException.class)
                .extracting(e -> ((ApiException) e).code()).isEqualTo("REFUND_RESPONSIBLE_ENTITY_REQUIRED");
        assertThatThrownBy(() -> refundService.requestRefund(request("r1-badent", "duplicate_charge", "be_missing_" + suffix, instA)))
                .isInstanceOf(ApiException.class)
                .extracting(e -> ((ApiException) e).code()).isEqualTo("REFUND_RESPONSIBLE_ENTITY_REQUIRED");
    }

    /** 第十八批 EV 段 775-R3（BSM:806「系统完整记录退款原因、责任主体……」）：公司暂停后店照常营业，客人退票仍记它为责任主体。 */
    @Test
    void suspendedCompanyIsStillRecordedAsResponsibleEntity() {
        jdbcTemplate.update("UPDATE business_entities SET status = 'suspended' WHERE id = ?", entityId);
        assertThatCode(() -> refundService.requestRefund(request("r775", "event_cancelled", entityId, instA))).doesNotThrowAnyException();
        assertThat(jdbcTemplate.queryForList("SELECT responsible_entity_id FROM ticket_refunds WHERE target_id = ?", String.class, orderId))
                .containsExactly(entityId);
    }

    /** 普通员工提的，五种情形之外只能由最高权限逐笔放行——停在待审批，非最高权限审批人拒，最高权限批准生效。 */
    @Test
    void masterOverrideRequiresMasterApprover() {
        TicketRefundRecord refund = refundService.requestRefund(request("r1-mo", "master_override", entityId, instA));
        assertThat(refund.status()).isEqualTo("requested");

        TestSecurityActors.asPlatformAdmin("usr_tk05r1_approver");
        assertThatThrownBy(() -> refundService.approveRefund(refund.id(),
                new StatusChangeRequest("r1-mo-a1-" + suffix, "approve", "批准", List.of())))
                .isInstanceOf(ApiException.class)
                .extracting(e -> ((ApiException) e).code()).isEqualTo("MASTER_AUTHORITY_REQUIRED");

        asMaster();
        TicketRefundRecord approved = refundService.approveRefund(refund.id(),
                new StatusChangeRequest("r1-mo-a2-" + suffix, "approve", "逐笔放行", List.of()));
        assertThat(approved.status()).isEqualTo("approved");
        assertThat(approved.approvedBy()).isEqualTo(SessionIssuer.MASTER_USER_ID);
        assertThat(approved.reasonCode()).isEqualTo("master_override");
    }

    /** 第 1223 条 1223-R1（BSM:576「持授权 U 盘密钥的最高权限本人发起的操作，不需要经过任何审批」）：最高权限本人提的当场批准，审批人记本人。 */
    @Test
    void masterOwnRequestIsApprovedOnTheSpot() {
        asMaster();
        TicketRefundRecord refund = refundService.requestRefund(request("r1223-mo", "master_override", entityId, instA));
        assertThat(refund.status()).isEqualTo("approved");
        assertThat(refund.approvedBy()).isEqualTo(SessionIssuer.MASTER_USER_ID);
        assertThat(refund.approvedAt()).isNotNull();
    }

    private static void asMaster() {
        SecurityContextHolder.getContext().setAuthentication(new UsernamePasswordAuthenticationToken(
                new AccessActor(SessionIssuer.MASTER_USER_ID, SessionIssuer.MASTER_USERNAME, SessionIssuer.MASTER_ACCOUNT_TYPE,
                        null, null, "active"), "token", List.of()));
    }

    /** 最高权限逐笔放行不解除已开始核销后的退款禁止。 */
    @Test
    void masterOverrideCannotRefundVerifiedTicket() {
        assertThatThrownBy(() -> refundService.requestRefund(request("r1-mov", "master_override", entityId, instB)))
                .isInstanceOf(ApiException.class)
                .extracting(e -> ((ApiException) e).code()).isEqualTo("TICKET_INSTANCE_VERIFIED_NO_REFUND");
    }

    /**
     * 第 1138 条 1138-R5（操作员 2026-12-25「场次结束没来的作废、不退」；BSM:804「未到场、忘记使用或主动放弃均不构成退款理由」）：同单按多人票价买的两张，甲张只有
     * 首场次键（同伴已开场、自己没来）且场次已结束——指定退它 409，不指定时只选另一张没用过的；场次还没结束时照旧可退。修前甲张也能申请，断言即红。
     */
    @Test
    void noShowTicketOfEndedSharedSessionCannotBeRefunded() {
        java.time.LocalDate today = java.time.LocalDate.now(com.complex.platform.common.LocalZone.ID);
        jdbcTemplate.update("UPDATE ticket_instances SET first_session_key = ? WHERE id = ?", today.minusDays(3).toString(), instA);
        jdbcTemplate.update("UPDATE issued_entitlements SET used_times = 0 WHERE parent_ticket_id = ?", instB);
        assertThatThrownBy(() -> refundService.requestRefund(request("gi1138-ended", "event_cancelled", entityId, instA)))
                .isInstanceOf(ApiException.class).hasMessageContaining("所在场次已结束")
                .extracting(e -> ((ApiException) e).code()).isEqualTo("TICKET_INSTANCE_VERIFIED_NO_REFUND");
        assertThat(refundService.requestRefund(new TicketRefundRequest("gi1138-any-" + suffix, "refund", List.of(), orderId, null, "活动取消退票",
                "original", null, List.of(), "event_cancelled", entityId)).refundAmountCent()).isEqualTo(9900L);
        assertThat(jdbcTemplate.queryForList("SELECT id || '/' || status FROM ticket_instances WHERE order_id = ? ORDER BY seq_in_order", String.class, orderId))
                .containsExactly(instA + "/active", instB + "/refund_pending");
        jdbcTemplate.update("UPDATE ticket_instances SET first_session_key = ? WHERE id = ?", today.toString(), instA);
        assertThat(refundService.requestRefund(request("gi1138-open", "event_cancelled", entityId, instA)).refundAmountCent()).isEqualTo(9900L);
    }

    /**
     * 256-R1（BSM:806「系统完整记录……原路退回结果」；PGM:899「结果是什么，都要能查到」）：另一审批人批准后，财务按前端同键
     * POST confirm-payout {idempotency_key, reason} 填的原路退回结果写进退款单 payout_result、记入成功留痕，退款台账接口返回。
     */
    @Test
    void confirmPayoutRecordsPayoutResultOnRefundAuditAndList() throws Exception {
        TicketRefundRecord refund = refundService.requestRefund(request("r256-req", "event_cancelled", entityId, instA));
        TestSecurityActors.asPlatformAdmin("usr_r256_approver");
        assertThat(refundService.approveRefund(refund.id(),
                new StatusChangeRequest("r256-a-" + suffix, "approve", "审批通过", List.of())).status()).isEqualTo("approved");
        RequestPostProcessor finance = financeActor();
        String result = "微信原路退回成功，交易单号 W123";
        // 第十八批 AM 段第 241 条 241-R5：确认拨付前须有已通过的付款确认（发起与逐级审批见 payoutWaitsForConfirmationOfPendingPayoutAmount）。
        PaymentConfirmationFixture.approved(jdbcTemplate, "ticket_refund", refund.id(), refund.refundAmountCent(), "ticket_refund");

        mockMvc.perform(post("/api/v1/ticketing/refunds/" + refund.id() + "/confirm-payout").with(finance)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"idempotency_key\":\"r256-payout-" + suffix + "\",\"reason\":\"" + result + "\"}"))
                .andExpect(status().isOk());

        assertThat(jdbcTemplate.queryForMap("SELECT status, payout_result FROM ticket_refunds WHERE id = ?", refund.id()))
                .containsEntry("status", "success")
                .containsEntry("payout_result", result);
        assertThat(jdbcTemplate.queryForList("SELECT metadata->>'payout_result' FROM audit_events"
                + " WHERE event_name = 'ticket_refund.payout_confirmed' AND business_id = ?", String.class, refund.id()))
                .containsExactly(result);
        mockMvc.perform(get("/api/v1/ticketing/refunds").with(finance))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.items[?(@.id == '" + refund.id() + "')].payout_result")
                        .value(org.hamcrest.Matchers.contains(result)));
    }

    /**
     * 第十八批 AM 段第 241 条 241-R5 (b)（BSM:1803「付款确认按全平台统一的审批模型执行……主线与各条平行线都通过才完成付款确认」；第十八批裁决 55
     * 「退款……要设流程」、65（门票退款打款一个支付类型 ticket_refund）、66、68「退款……按单发起」）：未批准的退款发起付款确认 409；批准后待原路打款的
     * 退款确认拨付 409；他商户账号发起 403 且幂等表无该键；按待打款合计发起（审批类型 finance.payment_confirm.ticket_refund），主线、财务线、法务线
     * 通过后确认拨付 200、退款成功。
     */
    @Test
    void payoutWaitsForConfirmationOfPendingPayoutAmount() throws Exception {
        StaffRequestFixture staffs = new StaffRequestFixture(jdbcTemplate);
        String payerId = "usr_r241_f_" + suffix;
        String mainId = "usr_r241_m_" + suffix;
        // 确认拨付由平台财务办理（同本类 financeActor）；不挂商户的项目财务按可触及订单所属项目办理，见 projectFinanceWithoutMerchantHandlesRefundsOfReachableProject。
        RequestPostProcessor payer = staffs.staff(payerId, "platform_admin", "org", null, "ticket.refund.approve", "ticket.refund.view");
        RequestPostProcessor main = staffs.staff(mainId, "staff", "org", null, "governance.supervisor_review.view",
                "governance.supervisor_review.approve");
        RequestPostProcessor finLine = staffs.staff("usr_r241_fl_" + suffix, "staff", "org", null, "governance.supervisor_review.view",
                "governance.supervisor_review.approve");
        RequestPostProcessor legalLine = staffs.staff("usr_r241_ll_" + suffix, "staff", "org", null, "governance.supervisor_review.view",
                "governance.supervisor_review.approve");
        RequestPostProcessor otherMerchant = staffs.staff("usr_r241_om_" + suffix, "staff", "org", "m_r241_" + suffix, "ticket.refund.approve");
        jdbcTemplate.update("INSERT INTO org_hierarchy(user_id,superior_id) VALUES(?,?)", payerId, mainId);

        TicketRefundRecord refund = refundService.requestRefund(request("r241-req", "event_cancelled", entityId, instA));
        paymentConfirmation(payer, refund.id(), "early", mainId).andExpect(status().isConflict())
                .andExpect(jsonPath("$.detail_code").value("TICKET_REFUND_NOT_PAYOUT_CONFIRMABLE"));
        TestSecurityActors.asPlatformAdmin("usr_r241_approver");
        TicketRefundRecord approved = refundService.approveRefund(refund.id(),
                new StatusChangeRequest("r241-a-" + suffix, "approve", "审批通过", List.of()));
        long payout = approved.payoutItems().stream().mapToLong(TicketRefundRecord.PayoutItem::amountCent).sum();
        assertThat(payout).isPositive();

        payoutConfirm(payer, refund.id(), "early").andExpect(status().isConflict())
                .andExpect(jsonPath("$.detail_code").value("PAYMENT_CONFIRMATION_REQUIRED"));
        paymentConfirmation(otherMerchant, refund.id(), "om", mainId).andExpect(status().isForbidden());
        assertThat(jdbcTemplate.queryForObject("SELECT count(*) FROM idempotency_records WHERE idempotency_key = ?", Integer.class,
                "r241-pc-om-" + suffix)).isZero();
        String reviewId = com.jayway.jsonpath.JsonPath.read(paymentConfirmation(payer, refund.id(), "ok", mainId).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.payment_type").value("ticket_refund"))
                .andExpect(jsonPath("$.data.amount_cent").value(payout))
                .andReturn().getResponse().getContentAsString(java.nio.charset.StandardCharsets.UTF_8), "$.data.review_id");
        assertThat(jdbcTemplate.queryForObject("SELECT action_type FROM supervisor_review_decisions WHERE review_id = ?", String.class, reviewId))
                .isEqualTo("finance.payment_confirm.ticket_refund");
        // 复核摘要的待打款渠道写中文名（PGM:287 界面全中文，枚举取值须为中文）。
        assertThat(jdbcTemplate.queryForObject("SELECT reason FROM supervisor_review_decisions WHERE review_id = ?", String.class, reviewId))
                .contains("待原路打款 原支付路径 ").doesNotContain("original");
        for (RequestPostProcessor approver : List.of(main, finLine, legalLine)) {
            mockMvc.perform(post("/api/v1/platform/supervisor-review/" + reviewId + "/approve").with(approver)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{\"idempotency_key\":\"r241-apv-" + UUID.randomUUID() + "\",\"decision\":\"approved\",\"comment\":\"已核对待打款\"}"))
                    .andExpect(status().isOk());
        }

        payoutConfirm(payer, refund.id(), "ok").andExpect(status().isOk()).andExpect(jsonPath("$.data.status").value("success"));
    }

    /**
     * 第十八批 AV 段第 316 条 316-R2（BSM:1673「所有数据默认按项目隔离，只有项目之上的获授权岗位可以跨项目汇总」；PGM:664「跨主体与平台层面的财务工作
     * ——……付款执行……——由财务中心负责」）：项目 P 的门票订单（商户 M），不挂商户的 P 项目财务批准待审退款、确认拨付、对另一笔已批准退款发起付款确认
     * 都 200；Q 项目财务确认拨付 403 CROSS_PROJECT_FORBIDDEN；别家商户员工 403 CROSS_MERCHANT_FORBIDDEN。
     */
    @Test
    void projectFinanceWithoutMerchantHandlesRefundsOfReachableProject() throws Exception {
        String projectP = "prj_r316_p_" + suffix;
        String projectQ = "prj_r316_q_" + suffix;
        String merchantM = "mch_r316_" + suffix;
        for (String p : List.of(projectP, projectQ)) {
            jdbcTemplate.update("INSERT INTO projects(id,venue_type,name,status,created_at,updated_at) VALUES(?,'complex','门票退款范围项目','active',now(),now())", p);
        }
        jdbcTemplate.update("INSERT INTO merchants(id,merchant_name,merchant_type,status,created_at,updated_at) VALUES(?,'门票退款范围商户','bar','active',now(),now())",
                merchantM);
        jdbcTemplate.update("UPDATE ticket_orders SET project_id = ?, merchant_id = ? WHERE id = ?", projectP, merchantM, orderId);
        String secondOrder = paidOrder("2", projectP, merchantM);
        StaffRequestFixture staffs = new StaffRequestFixture(jdbcTemplate);
        String financeId = "usr_r316_pf_" + suffix;
        String mainId = "usr_r241_m_" + suffix;
        RequestPostProcessor financeP = staffs.staff(financeId, "staff", projectP, null, "ticket.refund.approve", "ticket.refund.view");
        RequestPostProcessor financeQ = staffs.staff("usr_r316_qf_" + suffix, "staff", projectQ, null, "ticket.refund.approve");
        RequestPostProcessor otherMerchant = staffs.staff("usr_r316_om_" + suffix, "staff", projectP, "m_r316_o_" + suffix, "ticket.refund.approve");
        for (String approver : List.of(mainId, "usr_r241_fl_" + suffix, "usr_r241_ll_" + suffix)) {
            staffs.staff(approver, "staff", projectP, null, "governance.supervisor_review.view", "governance.supervisor_review.approve");
        }
        jdbcTemplate.update("INSERT INTO org_hierarchy(user_id,superior_id) VALUES(?,?)", financeId, mainId);

        TicketRefundRecord refund = refundService.requestRefund(request("r316-req", "event_cancelled", entityId, instA));
        mockMvc.perform(post("/api/v1/ticketing/refunds/" + refund.id() + "/approve").with(financeP)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"idempotency_key\":\"r316-approve-" + suffix + "\",\"reason\":\"核对活动取消公告后批准\"}"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.status").value("approved"));
        PaymentConfirmationFixture.approved(jdbcTemplate, "ticket_refund", refund.id(), refund.refundAmountCent(), "ticket_refund");
        payoutConfirm(financeQ, refund.id(), "q").andExpect(status().isForbidden())
                .andExpect(jsonPath("$.detail_code").value("CROSS_PROJECT_FORBIDDEN"));
        payoutConfirm(otherMerchant, refund.id(), "om").andExpect(status().isForbidden())
                .andExpect(jsonPath("$.detail_code").value("CROSS_MERCHANT_FORBIDDEN"));
        payoutConfirm(financeP, refund.id(), "p").andExpect(status().isOk()).andExpect(jsonPath("$.data.status").value("success"));

        TestSecurityActors.asPlatformAdmin("usr_tk05r1_requester");
        TicketRefundRecord another = refundService.requestRefund(new TicketRefundRequest("r316-req2-" + suffix, "refund", List.of(), secondOrder,
                null, "活动取消退票", "original", null, null, "event_cancelled", entityId));
        TestSecurityActors.asPlatformAdmin("usr_r316_approver");
        refundService.approveRefund(another.id(), new StatusChangeRequest("r316-a2-" + suffix, "approve", "审批通过", List.of()));
        paymentConfirmation(financeP, another.id(), "p316", mainId).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.payment_type").value("ticket_refund"));
    }

    /** 316-R2：另一张已付款、已出票的门票订单（一张未核销的票），挂给定项目与商户；返回订单编号。 */
    private String paidOrder(String tag, String projectId, String merchantId) {
        String order = "o_r316_" + tag + "_" + suffix;
        String instance = "inst_r316_" + tag + "_" + suffix;
        String ticketTypeId = "tt_tk05r1_" + suffix;
        repository.saveTicketOrder(new TicketOrderRecord(
                order, "TO-" + tag + "-" + suffix, null, ticketTypeId, null,
                1, java.time.LocalDate.now().plusDays(3), "miniapp", "13900000000",
                9900L, null, 9900L, 0L, "CNY", "paid", "issued", "created", now, now, merchantId, now, null, projectId));
        repository.saveTicketInstance(new TicketInstanceRecord(
                instance, "TN-" + tag + "-" + suffix, order, ticketTypeId, 1, 1, 1, null, null, "active", null, null, now, now));
        repository.saveIssuedEntitlement(new IssuedEntitlementRecord(
                "ent_r316_" + tag + "_" + suffix, "E" + tag + "-" + suffix, ticketTypeId, order, "tpl_tk05r1_" + suffix, "entry",
                null, null, null, 1, 0, 9900L, "active", now, now.plusSeconds(86400), now, now, 1, 9900L,
                null, null, null, null, instance, 1, null, null));
        return order;
    }

    /** 门票退款打款面板发起付款确认的真实请求：主线最终审批人与财务线、法务线各自的最终审批人。 */
    private ResultActions paymentConfirmation(RequestPostProcessor who, String refundId, String tag, String mainId) throws Exception {
        return mockMvc.perform(post("/api/v1/ticketing/refunds/" + refundId + "/payment-confirmations").with(who)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"idempotency_key\":\"r241-pc-" + tag + "-" + suffix + "\",\"reason\":\"门票原路退回客人\",\"final_approver_id\":\""
                        + mainId + "\",\"parallel_lines\":[{\"line_code\":\"finance_review\",\"final_approver_id\":\"usr_r241_fl_" + suffix
                        + "\"},{\"line_code\":\"legal_review\",\"final_approver_id\":\"usr_r241_ll_" + suffix + "\"}]}"));
    }

    private ResultActions payoutConfirm(RequestPostProcessor who, String refundId, String tag) throws Exception {
        return mockMvc.perform(post("/api/v1/ticketing/refunds/" + refundId + "/confirm-payout").with(who)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"idempotency_key\":\"r241-payout-" + tag + "-" + suffix + "\",\"reason\":\"微信原路退回成功\"}"));
    }

    /** 财务人员：角色带确认拨付与查看退款台账两个权限码，走真实授权链。 */
    private RequestPostProcessor financeActor() {
        String role = "role_r256_" + suffix;
        jdbcTemplate.update("INSERT INTO roles(id,role_name,description,data_scope,status,created_at) VALUES(?,?,'退款确认拨付回归','project','active',now())",
                role, "退款确认拨付回归" + suffix);
        jdbcTemplate.update("INSERT INTO role_permissions(role_id,permission_code) SELECT ?,permission_code FROM permissions WHERE permission_code IN('ticket.refund.approve','ticket.refund.view')", role);
        String user = "usr_r256_fin_" + suffix;
        jdbcTemplate.update("INSERT INTO access_users(id,username,account_type,organization_id,status,created_at) VALUES(?,?,'platform_admin','org','active',now())", user, user);
        jdbcTemplate.update("INSERT INTO user_roles(user_id,role_id) VALUES(?,?)", user, role);
        AccessActor actor = new AccessActor(user, user, "platform_admin", "org", null, "active");
        return request -> {
            request.addHeader("X-Terminal-Type", "web");
            return authentication(new UsernamePasswordAuthenticationToken(actor, null,
                    List.of(new SimpleGrantedAuthority("ROLE_P0_STAFF")))).postProcessRequest(request);
        };
    }

    private TicketRefundRequest request(String key, String reasonCode, String responsibleEntityId, String instanceId) {
        return new TicketRefundRequest(key + "-" + suffix, "refund", List.of(), orderId, null, "活动取消退票", "original",
                null, List.of(instanceId), reasonCode, responsibleEntityId);
    }
}
