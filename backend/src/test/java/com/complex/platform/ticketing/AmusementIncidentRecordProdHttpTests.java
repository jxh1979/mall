package com.complex.platform.ticketing;

// 文件版本：V0.01

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.complex.platform.amusement.AmusementBusinessDayService;
import com.complex.platform.amusement.AmusementRepository;
import com.complex.platform.amusement.AmusementSessionLifecycleService;
import com.complex.platform.governance.review.SupervisorReviewService;
import com.complex.platform.support.WebLoginFixture;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.RequestPostProcessor;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * 第 474 条（BSM:1273「记录巡检、暂停、关闭、故障、超容和游客争议。」）：游客争议可登记、处理、关闭，不分级、不停项目、不计故障数、不进统一异常表。
 * 第 475 条（BSM:1264「发生需要组织退场的设备或项目故障时，须留存故障与阻断时刻、当时场内人数、应急处置经过、全部人员实际退出时刻、检修结论与恢复审批；
 * 场次或营业日结束的系统自动清零不替代人员实际退出记录。」；BSM:1265「在玩人数不允许人工调整」）：场内人数按故障发生时刻由系统算，
 * 需要组织退场的故障没登记全部人员实际退出时刻不能关单，检修放行不受影响。
 *
 * <p>prod 档：账号走真实网页登录，登记、处理、关闭、核销入场出场走真实接口。时刻一律按当前往前推。不开测试事务、逐项清理。</p>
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
class AmusementIncidentRecordProdHttpTests {

    @DynamicPropertySource
    static void masterPublicKey(DynamicPropertyRegistry registry) {
        WebLoginFixture.masterPublicKey(registry);
    }

    @Autowired private AmusementRepository repository;
    @Autowired private AmusementSessionLifecycleService lifecycle;
    @Autowired private AmusementBusinessDayService days;
    @Autowired private SupervisorReviewService reviews;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private MockMvc mockMvc;
    @Autowired private PlatformTransactionManager transactions;

    private AmusementTicketJdbcFixture.Data f;
    private AmusementTicketJdbcFixture.Data second;
    private AmusementIncidentHttpSupport http;

    @BeforeEach
    void seed() {
        f = AmusementTicketJdbcFixture.seed(jdbc, repository, lifecycle, days, reviews, 3, "per_use", 10);
        SecurityContextHolder.clearContext();
        http = new AmusementIncidentHttpSupport(mockMvc, jdbc, f.complex());
    }

    @AfterEach
    void cleanup() {
        try {
            if (second != null) {
                AmusementTicketJdbcFixture.cleanupTicket(jdbc, second);
            }
            AmusementTicketJdbcFixture.cleanupTicket(jdbc, f);
        } finally {
            SecurityContextHolder.clearContext();
        }
    }

    // ── 第 474 条：游客争议 ──

    /** 工作手机与网页各登记一条游客争议，都不带严重度：只记录，项目照开、不计故障、不进统一异常表；登记的事故照旧进统一异常表（对照）。 */
    @Test
    void complaintIsRecordedWithoutSeverityAndLeavesTheProjectRunning() throws Exception {
        for (String channel : List.of("staff_work_phone", "web")) {
            String id = AmusementIncidentHttpSupport.read(http.register(Map.of("project_id", f.project(), "incident_type", "complaint",
                    "title", "排队争执", "description", "两位游客因插队争执", "reported_channel", channel)).andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.incident_type").value("complaint"))
                    .andExpect(jsonPath("$.data.evacuation_required").value(false)), "$.data.id");
            assertThat(alerts(id)).isZero();
        }
        assertThat(http.board(f.project())).containsEntry("open_status", "open").containsEntry("fault_count", 0).containsEntry("stopped", false);
        String accident = AmusementIncidentHttpSupport.read(http.register(Map.of("project_id", f.project(), "incident_type", "accident", "severity", "low",
                "title", "游客滑倒", "description", "排队区地面湿滑", "reported_channel", "web")).andExpect(status().isOk()), "$.data.id");
        assertThat(alerts(accident)).isEqualTo(1);
    }

    /** 判-5：登记争议的人不能自己结案。 */
    @Test
    void complaintRegistrarCannotCloseIt() throws Exception {
        String id = complaint(http.staff("both", "amusement.incident.create", "amusement.incident.close"));
        http.close(http.staff("both"), id).andExpect(status().isConflict()).andExpect(jsonPath("$.detail_code").value("SINGLE_HAND_CLOSE_FORBIDDEN"));
    }

    /** 争议走同一套处理、关闭：另一人处理后由第三人关闭。 */
    @Test
    void complaintIsHandledThenClosedByAThirdPerson() throws Exception {
        String id = complaint(http.staff("reporter", "amusement.incident.create"));
        http.process(id, Map.of()).andExpect(status().isOk()).andExpect(jsonPath("$.data.status").value("processing"));
        http.close(http.closer(), id).andExpect(status().isOk()).andExpect(jsonPath("$.data.status").value("closed"));
    }

    /** 别的商户账号登记不了本项目的争议。 */
    @Test
    void otherMerchantCannotRegisterComplaint() throws Exception {
        String merchant = "mch_ef_" + System.nanoTime();
        jdbc.update("INSERT INTO merchants (id, merchant_name, merchant_type, project_id, status, created_at, updated_at)"
                + " VALUES (?, ?, 'amusement', ?, 'active', now(), now())", merchant, "他家游乐商户" + System.nanoTime(), f.complex());
        http.send(http.merchantStaff("outsider", merchant, "amusement.incident.create"), "/api/v1/amusement/incidents",
                        Map.of("project_id", f.project(), "incident_type", "complaint", "title", "排队争执", "description", "插队争执", "reported_channel", "web"))
                .andExpect(status().isForbidden()).andExpect(jsonPath("$.detail_code").value("CROSS_MERCHANT_FORBIDDEN"));
    }

    // ── 第 475 条 475-R1：当时场内人数 ──

    /**
     * 两人真实核销入场（40 分钟前）、一人真实出场（20 分钟前）：30 分钟前发生的故障场内 2 人，10 分钟前发生的 1 人；请求体自带人数不采信；
     * 改登记设备后人数不变。
     */
    @Test
    void onsitePeopleAreCountedAtTheMomentOfTheFault() throws Exception {
        second = AmusementTicketJdbcFixture.anotherTicket(jdbc, f, 3, "per_use");
        RequestPostProcessor gate = http.staff("gate", "amusement.verification.execute", "verification.execute");
        for (AmusementTicketJdbcFixture.Data ticket : List.of(f, second)) {
            http.send(gate, "/api/v1/ticketing/verifications", Map.of("credential_type", "qr", "credential_payload", TicketCodeFixture.dynamic(jdbc, ticket.code(), TicketCodeFixture.PROD_SECRET), "device_id", f.device(),
                            "point_id", f.point(), "business_context", Map.of("scenario", "ticket_checkin", "staff_id", "gate")))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.data.status").value("success"));
        }
        http.send(gate, "/api/v1/amusement/verifications/exit", Map.of("credential_payload", TicketCodeFixture.dynamic(jdbc, second.code(), TicketCodeFixture.PROD_SECRET), "point_id", f.point(), "device_id", f.device()))
                .andExpect(status().isOk());
        jdbc.update("UPDATE amusement_verifications SET created_at=now()-interval '40 minutes' WHERE project_id=? AND direction='entry'", f.project());
        jdbc.update("UPDATE amusement_verifications SET released_at=now()-interval '20 minutes' WHERE entitlement_id=? AND direction='entry'", second.entitlement());

        String spare = http.device(f.project(), "spare", "备用转盘", "critical", "independent");
        String early = AmusementIncidentHttpSupport.read(http.register(fault(30, true, Map.of("onsite_people_count", 99))).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.evacuation_required").value(true))
                .andExpect(jsonPath("$.data.onsite_people_count").value(2)), "$.data.id");
        http.register(fault(10, false, Map.of())).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.evacuation_required").value(false))
                .andExpect(jsonPath("$.data.onsite_people_count").value(1));

        http.changeDevice(early, spare).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.device_id").value(spare))
                .andExpect(jsonPath("$.data.evacuation_required").value(true))
                .andExpect(jsonPath("$.data.onsite_people_count").value(2));
    }

    /** 安全事故不带「需要组织退场」（BSM:1264 只说设备或项目故障）。 */
    @Test
    void accidentCannotRequireEvacuation() throws Exception {
        http.register(Map.of("project_id", f.project(), "incident_type", "accident", "severity", "low", "title", "游客滑倒", "description", "地面湿滑",
                        "reported_channel", "web", "evacuation_required", true))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.detail_code").value("VALIDATION_FAILED"));
    }

    /** 游客争议同样不带。 */
    @Test
    void complaintCannotRequireEvacuation() throws Exception {
        http.register(Map.of("project_id", f.project(), "incident_type", "complaint", "title", "排队争执", "description", "插队争执",
                        "reported_channel", "web", "evacuation_required", true))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.detail_code").value("VALIDATION_FAILED"));
    }

    // ── 475-R2：全部人员实际退出时刻 ──

    /** 需要组织退场的故障没登记退出时刻：不能关单。 */
    @Test
    void evacuationFaultCannotCloseWithoutExitTime() throws Exception {
        String id = evacuation();
        http.close(http.closer(), id).andExpect(status().isConflict()).andExpect(jsonPath("$.detail_code").value("EVACUATION_NOT_RECORDED"));
        assertThat(jdbc.queryForObject("SELECT status FROM amusement_incidents WHERE id=?", String.class, id)).isEqualTo("created");
    }

    /** 最高权限同样先补登记（缺的是记录，不是别人的批准）。破窗登录会建最高权限保留账号，整段回滚不留库。 */
    @Test
    void masterAlsoNeedsTheExitTimeBeforeClosing() {
        new TransactionTemplate(transactions).executeWithoutResult(tx -> {
            tx.setRollbackOnly();
            try {
                http.close(http.master(), evacuation()).andExpect(status().isConflict())
                        .andExpect(jsonPath("$.detail_code").value("EVACUATION_NOT_RECORDED"));
            } catch (Exception failure) {
                throw new IllegalStateException(failure);
            }
        });
    }

    /** 营业日结束系统清零不替代人员实际退出记录：清零后退出时刻仍为空、仍不能关单。 */
    @Test
    void businessDayResetDoesNotFillTheExitTime() throws Exception {
        http.send(http.staff("gate", "amusement.verification.execute", "verification.execute"), "/api/v1/ticketing/verifications", Map.of("credential_type", "qr",
                        "credential_payload", TicketCodeFixture.dynamic(jdbc, f.code(), TicketCodeFixture.PROD_SECRET), "device_id", f.device(), "point_id", f.point(),
                        "business_context", Map.of("scenario", "ticket_checkin", "staff_id", "gate")))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.status").value("success"));
        String id = evacuation();
        jdbc.update("UPDATE amusement_verifications SET business_end_at=now()-interval '1 minute' WHERE entitlement_id=? AND direction='entry'", f.entitlement());
        lifecycle.resetExpiredBusinessDays(Instant.now());
        assertThat(jdbc.queryForObject("SELECT count(*) FROM amusement_verifications WHERE entitlement_id=? AND direction='entry' AND released_at IS NULL",
                Integer.class, f.entitlement())).isZero();
        assertThat(incident(id)).containsEntry("evacuated_at", null).containsEntry("evacuation_required", true);
        http.close(http.closer(), id).andExpect(status().isConflict()).andExpect(jsonPath("$.detail_code").value("EVACUATION_NOT_RECORDED"));
    }

    /** 处理时登记退出时刻，说明即应急处置经过；报错了再登记一次，以最近一次为准，两条处置记录都在；另一人关闭成功。 */
    @Test
    void latestReportedExitTimeWinsAndUnlocksClosing() throws Exception {
        String id = evacuation();
        Instant first = ago(8);
        Instant corrected = ago(5);
        http.process(id, Map.of("evacuated_at", first.toString(), "operator_note", "停机后逐座引导离场")).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.evacuation_note").value("停机后逐座引导离场"));
        assertThat(exitTime(id)).isEqualTo(first);
        http.process(id, Map.of("operator_note", "补拍现场照片")).andExpect(status().isOk());
        assertThat(exitTime(id)).as("没带退出时刻的处理不影响已登记的").isEqualTo(first);
        http.process(id, Map.of("evacuated_at", corrected.toString(), "operator_note", "更正：最后一位 5 分钟前离场")).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.evacuation_note").value("更正：最后一位 5 分钟前离场"));
        assertThat(exitTime(id)).isEqualTo(corrected);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM amusement_incident_actions WHERE incident_id=? AND evacuated_at IS NOT NULL",
                Integer.class, id)).isEqualTo(2);
        http.close(http.closer(), id).andExpect(status().isOk()).andExpect(jsonPath("$.data.status").value("closed"));
    }

    /** 登记退出时刻的人算经手，不能自己结案。 */
    @Test
    void personWhoRecordedTheExitTimeCannotClose() throws Exception {
        String id = evacuation();
        http.process(id, Map.of("evacuated_at", ago(5).toString())).andExpect(status().isOk());
        http.close(http.staff("handler"), id).andExpect(status().isConflict()).andExpect(jsonPath("$.detail_code").value("SINGLE_HAND_CLOSE_FORBIDDEN"));
    }

    /** 登记时选了不需要，处理时直接填退出时刻：即视为需要组织退场。 */
    @Test
    void reportingTheExitTimeMarksEvacuationAsRequired() throws Exception {
        String id = AmusementIncidentHttpSupport.read(http.register(fault(30, false, Map.of())).andExpect(status().isOk()), "$.data.id");
        http.process(id, Map.of("evacuated_at", ago(5).toString())).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.evacuation_required").value(true));
    }

    /** 故障在 30 分钟前；按整分钟比，只差一分钟时跨整分会落进同一分钟，所以差两分钟。 */
    @Test
    void exitTimeBeforeTheFaultIsRejected() throws Exception {
        rejected(evacuation(), Map.of("evacuated_at", ago(32).toString()));
    }

    /** 退出时刻按分钟填：故障当分钟内全部退出的收。 */
    @Test
    void exitTimeWithinTheMinuteOfTheFaultIsAccepted() throws Exception {
        String id = AmusementIncidentHttpSupport.read(http.register(fault(0, true, Map.of())).andExpect(status().isOk()), "$.data.id");
        Instant minute = Instant.parse((String) incident(id).get("occurred_at")).truncatedTo(ChronoUnit.MINUTES);
        http.process(id, Map.of("evacuated_at", minute.toString())).andExpect(status().isOk());
        assertThat(exitTime(id)).isEqualTo(minute);
    }

    @Test
    void exitTimeInTheFutureIsRejected() throws Exception {
        rejected(evacuation(), Map.of("evacuated_at", Instant.now().plusSeconds(600).toString()));
    }

    @Test
    void exitTimeWithEvacuationNotRequiredIsRejected() throws Exception {
        rejected(evacuation(), Map.of("evacuated_at", ago(5).toString(), "evacuation_required", false));
    }

    @Test
    void accidentCannotCarryExitTime() throws Exception {
        String id = AmusementIncidentHttpSupport.read(http.register(Map.of("project_id", f.project(), "incident_type", "accident", "severity", "low",
                "title", "游客滑倒", "description", "地面湿滑", "reported_channel", "web")).andExpect(status().isOk()), "$.data.id");
        rejected(id, Map.of("evacuated_at", Instant.now().minusSeconds(1).toString()));
    }

    @Test
    void complaintCannotCarryExitTime() throws Exception {
        rejected(complaint(http.staff("reporter", "amusement.incident.create")), Map.of("evacuated_at", Instant.now().minusSeconds(1).toString()));
    }

    /** 登记时选错：处理时改为不需要即可关单，审计留改前、改后值与改的人。 */
    @Test
    void evacuationCanBeCorrectedToNotRequiredWithAuditTrail() throws Exception {
        String id = evacuation();
        http.process(id, Map.of("evacuation_required", false, "operator_note", "现场核实无人在玩")).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.evacuation_required").value(false));
        assertThat(jdbc.queryForMap("SELECT actor_id, metadata->>'evacuation_required_from' AS before, metadata->>'evacuation_required_to' AS after"
                + " FROM audit_events WHERE event_name='amusement.incident.action' AND business_id=?", id))
                .containsEntry("actor_id", http.userId("handler")).containsEntry("before", "true").containsEntry("after", "false");
        http.close(http.closer(), id).andExpect(status().isOk());
    }

    /** 裁决 97⑦⑧：没登记退出时刻，设备检修确认加合格巡检后照常放行。 */
    @Test
    void releaseDoesNotWaitForTheExitTime() throws Exception {
        String wheel = http.device(f.project(), "wheel", "转盘", "critical", "dependent");
        http.register(fault(30, true, Map.of("device_id", wheel))).andExpect(status().isOk());
        assertThat(allowed()).isFalse();
        http.release(f.project(), wheel);
        assertThat(allowed()).isTrue();
    }

    // ---------- 夹具与请求 ----------

    private static Instant ago(int minutes) {
        return Instant.now().minus(minutes, ChronoUnit.MINUTES).truncatedTo(ChronoUnit.SECONDS);
    }

    /** 网页登记设备故障（不带设备码即整个项目）。 */
    private Map<String, Object> fault(int minutesAgo, boolean evacuation, Map<String, ?> extra) {
        Map<String, Object> request = new HashMap<>(Map.of("project_id", f.project(), "incident_type", "fault", "title", "设备故障", "description", "现场停机",
                "reported_channel", "web", "occurred_at", ago(minutesAgo).toString(), "evacuation_required", evacuation));
        request.putAll(extra);
        return request;
    }

    /** 30 分钟前发生、需要组织退场的整个项目故障。 */
    private String evacuation() throws Exception {
        return AmusementIncidentHttpSupport.read(http.register(fault(30, true, Map.of())).andExpect(status().isOk()), "$.data.id");
    }

    private String complaint(RequestPostProcessor who) throws Exception {
        return AmusementIncidentHttpSupport.read(http.send(who, "/api/v1/amusement/incidents", Map.of("project_id", f.project(), "incident_type", "complaint",
                "title", "排队争执", "description", "两位游客因插队争执", "reported_channel", "web")).andExpect(status().isOk()), "$.data.id");
    }

    private void rejected(String id, Map<String, ?> extra) throws Exception {
        http.process(id, extra).andExpect(status().isBadRequest()).andExpect(jsonPath("$.detail_code").value("VALIDATION_FAILED"));
        assertThat(jdbc.queryForObject("SELECT count(*) FROM amusement_incident_actions WHERE incident_id=?", Integer.class, id)).isEqualTo(1);
    }

    private Map<String, Object> incident(String id) throws Exception {
        List<Map<String, Object>> rows = AmusementIncidentHttpSupport.read(mockMvc.perform(get("/api/v1/amusement/incidents")
                .with(http.staff("viewer", "amusement.incident.view"))).andExpect(status().isOk()), "$.data.items[?(@.id == '" + id + "')]");
        return rows.get(0);
    }

    private Instant exitTime(String id) throws Exception {
        return Instant.parse((String) incident(id).get("evacuated_at"));
    }

    private boolean allowed() throws Exception {
        return AmusementIncidentHttpSupport.read(mockMvc.perform(get("/api/v1/amusement/projects/" + f.project() + "/open-eligibility")
                .with(http.staff("inspection_viewer", "amusement.safety_inspection.view"))).andExpect(status().isOk()), "$.data.allowed");
    }

    private int alerts(String incident) {
        return jdbc.queryForObject("SELECT count(*) FROM risk_alerts WHERE source_ref=?", Integer.class, incident);
    }
}
