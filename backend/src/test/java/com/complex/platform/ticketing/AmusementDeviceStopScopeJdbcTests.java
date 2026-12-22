package com.complex.platform.ticketing;

// 文件版本：V0.04

import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.authentication;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.complex.platform.access.AccessActor;
import com.complex.platform.amusement.AmusementBusinessDayService;
import com.complex.platform.amusement.AmusementDeviceStopEventRecorder;
import com.complex.platform.amusement.AmusementRepository;
import com.complex.platform.amusement.AmusementSessionLifecycleService;
import com.complex.platform.common.crypto.PiiCipher;
import com.complex.platform.governance.review.SupervisorReviewService;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.jayway.jsonpath.JsonPath;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.RequestPostProcessor;

/**
 * 第十八批 CF 段第 407 条 407-R2（BSM:1271「某台设备巡检超期、巡检不合格……按其类别处置：辅助设备只停用该台设备本身，项目是否可以在其余条件下继续运行，
 * 由工程岗位或安全岗位判断……判断结论必须留痕，记下是谁判的、什么时间判的、依据了哪几项条件，没有留痕的一律按停止运行处理；关键安全设备……不存在依赖关系、
 * 且其余关键安全设备均无故障的，只停该台故障设备，项目可继续运行；存在依赖关系的，整个游乐项目停止新增核销并停止运行」「停用的设备完成合格巡检后才放行」；
 * 决策台账 DEC-R3B-2026-08-04-22）：按设备分级判停机范围，辅助设备停用后能否继续运行的判定留痕。夹具项目当日已有合格巡检，三台设备按网页台账建档并经工程岗复核生效
 * （两台关键、不依赖；一台辅助，设备码即核销终端编号，核销时即指定该设备）。真库、真实 HTTP、真实授权链与蛇形键。
 */
@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:postgresql://127.0.0.1:5432/complex_test",
        "spring.datasource.username=complex",
        "spring.datasource.password=${COMPLEX_DATABASE_PASSWORD:complex_dev_pwd}"})
@AutoConfigureMockMvc
class AmusementDeviceStopScopeJdbcTests {
    private static final ObjectMapper JSON = new ObjectMapper();
    @Autowired AmusementRepository repository;
    @Autowired AmusementSessionLifecycleService lifecycle;
    @Autowired AmusementBusinessDayService days;
    @Autowired SupervisorReviewService reviews;
    @Autowired AmusementDeviceStopEventRecorder recorder;
    @Autowired JdbcTemplate jdbc;
    @Autowired PiiCipher piiCipher;
    @Autowired MockMvc mockMvc;
    private AmusementTicketJdbcFixture.Data f;
    private AccessActor gate;
    private AccessActor viewer;
    private AccessActor judge;
    private String crit1;
    private String crit2;
    private String aux;
    private AccessActor manager;
    private AccessActor engineer;
    private AccessActor reporter;
    private AccessActor inspector;
    private AccessActor maintenanceEngineer;
    private AccessActor maintenanceSupervisor;
    private String maintenanceVendor;

    @AfterEach void cleanup() {
        try {
            if (f != null) {
                jdbc.update("DELETE FROM staff_profiles WHERE project_id=?", f.complex());
                AmusementTicketJdbcFixture.cleanupTicket(jdbc, f);
            }
        } finally { SecurityContextHolder.clearContext(); }
    }

    /**
     * 辅助设备超期：项目报 AUXILIARY_DEVICE_STOPPED，停用设备清单列出该台；工程岗判「可继续运行」（依据一项）后项目放行，但指定该台核销仍 409；
     * 判定早于本次停用（之后合格巡检又超期）不再算。判定接口：没停用的辅助设备 409、关键设备 409。
     */
    @Test void auxiliaryStopNeedsARecordedContinueJudgement() throws Exception {
        seed();
        expire(aux, 25);
        eligibility().andExpect(status().isOk())
                .andExpect(jsonPath("$.data.allowed").value(false))
                .andExpect(jsonPath("$.data.blocked_reasons[?(@ == 'AUXILIARY_DEVICE_STOPPED')]").exists());
        mockMvc.perform(get("/api/v1/amusement/projects/" + f.project() + "/devices/stops").with(web(viewer)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.length()").value(1))
                .andExpect(jsonPath("$.data[0].device_id").value(aux))
                .andExpect(jsonPath("$.data[0].reasons[0]").value("expired"));

        String judged = judge(aux, "continue").andExpect(status().isOk())
                .andExpect(jsonPath("$.data.conclusion").value("continue"))
                .andExpect(jsonPath("$.data.judged_by").value(judge.id()))
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        eligibility().andExpect(status().isOk()).andExpect(jsonPath("$.data.allowed").value(true));
        verify("aux").andExpect(status().isConflict()).andExpect(jsonPath("$.detail_code").value("SAFETY_BLOCKED"));

        jdbc.update("UPDATE amusement_device_continue_judgements SET judged_at = now() - interval '30 hours' WHERE id=?",
                JsonPath.<String>read(judged, "$.data.id"));
        expire(aux, 25);
        eligibility().andExpect(status().isOk())
                .andExpect(jsonPath("$.data.blocked_reasons[?(@ == 'AUXILIARY_DEVICE_STOPPED')]").exists());

        refresh(aux);
        judge(aux, "continue").andExpect(status().isConflict()).andExpect(jsonPath("$.detail_code").value("DEVICE_NOT_STOPPED"));
        expire(crit1, 25);
        judge(crit1, "continue").andExpect(status().isConflict()).andExpect(jsonPath("$.detail_code").value("DEVICE_NOT_AUXILIARY"));
    }

    /**
     * 关键设备：一台不依赖的超期、另一台正常，项目照常放行；两台不依赖的都只是超期，各停各台、项目照开（第 642 条、改-13「均无故障」只按有未放行的
     * 故障判，巡检超期、不合格不算）；改为依赖后一台超期即报 CRITICAL_DEVICE_STOPPED。
     */
    @Test void criticalStopScopeFollowsDependency() throws Exception {
        seed();
        expire(crit1, 25);
        eligibility().andExpect(status().isOk()).andExpect(jsonPath("$.data.allowed").value(true));
        expire(crit2, 25);
        eligibility().andExpect(status().isOk()).andExpect(jsonPath("$.data.allowed").value(true));
        refresh(crit2);
        jdbc.update("UPDATE amusement_devices SET dependency='dependent' WHERE id=?", crit1);
        eligibility().andExpect(status().isOk())
                .andExpect(jsonPath("$.data.allowed").value(false))
                .andExpect(jsonPath("$.data.blocked_reasons[?(@ == 'CRITICAL_DEVICE_STOPPED')]").exists());
    }

    /**
     * 第 642 条 642-R1（BSM:1272「不存在依赖关系、且其余关键安全设备均无故障的，只停该台故障设备，项目可继续运行」；改-13；第十八批裁决 97⑧「以设备放行为准」）：
     * 两台不依赖的关键设备，一台超期、另一台有未放行的故障——整项目停；故障单改为已处理照旧停；另一台检修确认加合格巡检放行后项目放开，超期那台仍停用。
     */
    @Test void anotherCriticalFaultStopsProjectUntilReleased() throws Exception {
        seed();
        expire(crit1, 25);
        String incident = fault(code(crit2));
        eligibility().andExpect(status().isOk())
                .andExpect(jsonPath("$.data.allowed").value(false))
                .andExpect(jsonPath("$.data.blocked_reasons[?(@ == 'CRITICAL_DEVICE_STOPPED')]").exists());
        mockMvc.perform(post("/api/v1/amusement/incidents/" + incident + "/actions").with(web(staff("handler", "amusement.incident.process")))
                        .contentType(MediaType.APPLICATION_JSON).content(JSON.writeValueAsString(Map.of(
                                "idempotency_key", "b642-resolve-" + UUID.randomUUID(), "operator_note", "现场已处置", "target_status", "resolved"))))
                .andExpect(status().isOk());
        eligibility().andExpect(status().isOk())
                .andExpect(jsonPath("$.data.blocked_reasons[?(@ == 'CRITICAL_DEVICE_STOPPED')]").exists());

        confirm(maintenance(code(crit2))).andExpect(status().isOk());
        passInspection(code(crit2));
        eligibility().andExpect(status().isOk()).andExpect(jsonPath("$.data.allowed").value(true));
        stops().andExpect(status().isOk())
                .andExpect(jsonPath("$.data.length()").value(1))
                .andExpect(jsonPath("$.data[0].device_id").value(crit1))
                .andExpect(jsonPath("$.data[0]", org.hamcrest.Matchers.not(org.hamcrest.Matchers.hasKey("fault_since"))));
    }

    /** 642-R1：两台不依赖的关键设备，一台设备级巡检不合格、另一台超期，都没有故障——各停各台，项目照开。 */
    @Test void failedAndExpiredCriticalDevicesStopOnlyThemselves() throws Exception {
        seed();
        failedInspection(code(crit1));
        expire(crit2, 25);
        stops().andExpect(status().isOk()).andExpect(jsonPath("$.data.length()").value(2));
        eligibility().andExpect(status().isOk()).andExpect(jsonPath("$.data.allowed").value(true));
    }

    /** 辅助设备的设备级巡检不合格只停该台（项目不报 SAFETY_REOPEN_PENDING，判可继续运行后放行）；分级未生效设备的设备级不合格照旧整项目拦。 */
    @Test void deviceLevelFailureFollowsClassification() throws Exception {
        seed();
        failedInspection(f.device());
        eligibility().andExpect(status().isOk())
                .andExpect(jsonPath("$.data.blocked_reasons[?(@ == 'SAFETY_REOPEN_PENDING')]").doesNotExist())
                .andExpect(jsonPath("$.data.blocked_reasons[?(@ == 'AUXILIARY_DEVICE_STOPPED')]").exists());
        judge(aux, "continue").andExpect(status().isOk());
        eligibility().andExpect(status().isOk()).andExpect(jsonPath("$.data.allowed").value(true));

        String plain = device("plain", "auxiliary", null, false);
        failedInspection(code(plain));
        eligibility().andExpect(status().isOk())
                .andExpect(jsonPath("$.data.allowed").value(false))
                .andExpect(jsonPath("$.data.blocked_reasons[?(@ == 'SAFETY_REOPEN_PENDING')]").exists());
    }

    /**
     * 收尾复核修正（BSM:1271「停用的设备完成合格巡检后才放行」；设计判断第 14 项「合格时点有复检取复检时刻」）：辅助设备的设备级巡检不合格，
     * 复检晚于原巡检一个周期以上、主管批准恢复营业后，最近合格巡检时间取复检时刻，该台不再按巡检超期停用、项目放行；复检早于已记的最近合格巡检时，
     * 批准不把最近合格巡检时间改回更早；项目级巡检（不指定设备）复检早于各设备已记的最近合格巡检时，批准同样不把全部设备改回更早。
     */
    @Test void approvedRecheckReleasesTheDeviceWithoutRollingBackLastPass() throws Exception {
        seed();
        AccessActor supervisor = staff("reopen", "amusement.safety_inspection.approve_reopen", "amusement.safety_inspection.view");
        expire(aux, 40);
        String late = awaitingApproval(f.device(), 30, 0);
        eligibility().andExpect(status().isOk())
                .andExpect(jsonPath("$.data.blocked_reasons[?(@ == 'AUXILIARY_DEVICE_STOPPED')]").exists());
        approveReopen(supervisor, late).andExpect(status().isOk());
        stops().andExpect(status().isOk()).andExpect(jsonPath("$.data.length()").value(0));
        eligibility().andExpect(status().isOk()).andExpect(jsonPath("$.data.allowed").value(true));

        String earlier = awaitingApproval(f.device(), 30, 26);
        approveReopen(supervisor, earlier).andExpect(status().isOk());
        stops().andExpect(status().isOk()).andExpect(jsonPath("$.data.length()").value(0));
        eligibility().andExpect(status().isOk()).andExpect(jsonPath("$.data.allowed").value(true));

        refresh(aux);
        String projectLevel = awaitingApproval(null, 30, 26);
        approveReopen(supervisor, projectLevel).andExpect(status().isOk());
        stops().andExpect(status().isOk()).andExpect(jsonPath("$.data.length()").value(0));
        eligibility().andExpect(status().isOk()).andExpect(jsonPath("$.data.allowed").value(true));
    }

    // ── 第十八批 CV 段第 444 条 444-R2（BSM:1271「某台设备巡检超期、巡检不合格或发生故障时，按其类别处置……停用的设备完成合格巡检后才放行。」；
    //    BSM:1270「主管确认检修通过后，设施才能恢复营业。」；决策台账「关键设备在项目运行中故障时，系统立即阻断新增核销和新增入场」「……检修完成且经主管确认
    //    通过后才能恢复核销和运行」；第十八批裁决 97⑦⑧）：登记的设备故障并入停用来源，故障之后填写并经主管确认的检修、加该检修填写之后的合格巡检（这台的
    //    设备级巡检，或项目配了点位时的项目级巡检）才放行；一体机未结故障数以设备放行为准 ──

    /**
     * 依赖关系的关键设备故障：项目报 CRITICAL_DEVICE_STOPPED；只补合格巡检、或故障前提交故障后才确认的检修都仍拦；故障之后填写并经另一主管确认的检修之前做的
     * 合格巡检不算（修好前，第十八批裁决 97⑦），该检修填写之后再做设备级合格巡检才放行。
     */
    @Test void faultOnCriticalDependentDeviceBlocksUntilMaintenanceConfirmedAndPassInspected() throws Exception {
        seed();
        jdbc.update("UPDATE amusement_devices SET dependency='dependent' WHERE id=?", crit1);
        String early = maintenance(code(crit1));
        fault(code(crit1));
        eligibility().andExpect(status().isOk())
                .andExpect(jsonPath("$.data.allowed").value(false))
                .andExpect(jsonPath("$.data.blocked_reasons[?(@ == 'CRITICAL_DEVICE_STOPPED')]").exists());
        passInspection(code(crit1));
        eligibility().andExpect(status().isOk()).andExpect(jsonPath("$.data.allowed").value(false));
        confirm(early).andExpect(status().isOk());
        eligibility().andExpect(status().isOk())
                .andExpect(jsonPath("$.data.blocked_reasons[?(@ == 'CRITICAL_DEVICE_STOPPED')]").exists());
        confirm(maintenance(code(crit1))).andExpect(status().isOk());
        eligibility().andExpect(status().isOk())
                .andExpect(jsonPath("$.data.blocked_reasons[?(@ == 'CRITICAL_DEVICE_STOPPED')]").exists());
        passInspection(code(crit1));
        eligibility().andExpect(status().isOk()).andExpect(jsonPath("$.data.allowed").value(true));
    }

    /**
     * 收尾复核修复 CV-3（BSM:1271「停用的设备完成合格巡检后才放行」）：依赖关系的关键设备故障，故障之后填写的检修已由另一主管确认、但故障之后还没有合格巡检，
     * 仍报 CRITICAL_DEVICE_STOPPED；补合格巡检后放行。
     */
    @Test void faultStaysStoppedAfterConfirmedMaintenanceUntilPassInspected() throws Exception {
        seed();
        jdbc.update("UPDATE amusement_devices SET dependency='dependent' WHERE id=?", crit1);
        fault(code(crit1));
        confirm(maintenance(code(crit1))).andExpect(status().isOk());
        eligibility().andExpect(status().isOk())
                .andExpect(jsonPath("$.data.allowed").value(false))
                .andExpect(jsonPath("$.data.blocked_reasons[?(@ == 'CRITICAL_DEVICE_STOPPED')]").exists());
        passInspection(code(crit1));
        eligibility().andExpect(status().isOk()).andExpect(jsonPath("$.data.allowed").value(true));
    }

    /** 辅助设备故障：项目报 AUXILIARY_DEVICE_STOPPED、停用设备清单的原因含 fault；判「可继续运行」后项目放行，指定该台核销仍 409。 */
    @Test void faultOnAuxiliaryNeedsContinueJudgement() throws Exception {
        seed();
        fault(code(aux));
        eligibility().andExpect(status().isOk())
                .andExpect(jsonPath("$.data.blocked_reasons[?(@ == 'AUXILIARY_DEVICE_STOPPED')]").exists());
        stops().andExpect(status().isOk())
                .andExpect(jsonPath("$.data[?(@.device_id == '" + aux + "')].reasons[*]", org.hamcrest.Matchers.hasItem("fault")));
        judge(aux, "continue").andExpect(status().isOk());
        eligibility().andExpect(status().isOk()).andExpect(jsonPath("$.data.allowed").value(true));
        verify("aux-fault").andExpect(status().isConflict()).andExpect(jsonPath("$.detail_code").value("SAFETY_BLOCKED"));
    }

    /**
     * 第十八批裁决 97⑦（「修好后，点位齐的项目级也算」）：故障之后填写并经主管确认的检修之后，项目没配点位时项目级合格巡检不放行（要对这台单独做）；
     * 项目配了点位、逐点走完后的项目级合格巡检放行。
     */
    @Test void faultReleaseCountsProjectLevelPassOnlyWhenInspectionPointsConfigured() throws Exception {
        seed();
        jdbc.update("UPDATE amusement_devices SET dependency='dependent' WHERE id=?", crit1);
        fault(code(crit1));
        confirm(maintenance(code(crit1))).andExpect(status().isOk());
        passInspection(null);
        eligibility().andExpect(status().isOk())
                .andExpect(jsonPath("$.data.blocked_reasons[?(@ == 'CRITICAL_DEVICE_STOPPED')]").exists());

        walkPoints(configurePoints());
        passInspection(null);
        eligibility().andExpect(status().isOk()).andExpect(jsonPath("$.data.allowed").value(true));
    }

    /**
     * 第十八批裁决 97⑧（「以设备放行为准」）：一体机游乐设施状态看板的未结故障数，数在役设备上还没放行的设备故障——故障单已处理照数；检修确认加设备级合格巡检
     * 放行后不数；设备不在役不数。
     */
    @Test void statusBoardCountsFaultsUntilDeviceReleasedRegardlessOfIncidentStatus() throws Exception {
        seed();
        AccessActor board = staff("board", "amusement.session.view");
        AccessActor handler = staff("handler", "amusement.incident.process");
        String first = fault(code(crit1));
        mockMvc.perform(post("/api/v1/amusement/incidents/" + first + "/actions").with(web(handler)).contentType(MediaType.APPLICATION_JSON)
                        .content(JSON.writeValueAsString(Map.of("idempotency_key", "cv444-resolve-" + UUID.randomUUID(),
                                "operator_note", "现场已处置", "target_status", "resolved"))))
                .andExpect(status().isOk());
        assertThat(faultCount(board)).isEqualTo(1);

        confirm(maintenance(code(crit1))).andExpect(status().isOk());
        passInspection(code(crit1));
        fault(code(crit2));
        confirm(maintenance(code(crit2))).andExpect(status().isOk());
        passInspection(code(crit2));
        assertThat(faultCount(board)).isZero();

        fault(code(aux));
        assertThat(faultCount(board)).isEqualTo(1);
        jdbc.update("UPDATE amusement_devices SET status='retired' WHERE id=?", aux);
        assertThat(faultCount(board)).isZero();
    }

    // ── 第十八批 CV 段第 443 条 443-R1、443-R2（决策台账「关键设备停运事件与辅助设备停用事件必须分别记录设备、原因、时间、处置和恢复审批」；BSM:1272）：
    //    游乐巡检到期作业补记停运与停用事件，可按项目查 ──

    /** 依赖关系的关键设备巡检超期：一条关键停运事件（原因超期、整项目停、起点＝到期时刻），重复补记不重复；合格巡检后置恢复（时刻＝巡检提交时刻）。 */
    @Test void criticalDependentExpiryOpensOneEventAndClosesOnPassInspection() throws Exception {
        seed();
        jdbc.update("UPDATE amusement_devices SET dependency='dependent' WHERE id=?", crit1);
        expire(crit1, 25);
        fixtureInspectionHoursAgo(2);
        Instant due = jdbc.queryForObject("SELECT last_pass_inspection_at + interval '24 hours' FROM amusement_devices WHERE id=?",
                java.sql.Timestamp.class, crit1).toInstant();
        recorder.sync(Instant.now());
        recorder.sync(Instant.now());
        List<Map<String, Object>> events = events(crit1);
        assertThat(events).hasSize(1);
        assertThat(events.get(0)).containsEntry("stop_kind", "critical").containsEntry("reasons", "[\"expired\"]")
                .containsEntry("project_stopped", true).containsEntry("recovered_at", null);
        assertThat(((java.sql.Timestamp) events.get(0).get("stopped_at")).toInstant()).isEqualTo(due);
        assertThat(events.get(0)).containsEntry("project_stop_started_at", events.get(0).get("stopped_at")).containsEntry("project_stop_ended_at", null);

        String pass = passInspection(code(crit1));
        recorder.sync(Instant.now());
        Map<String, Object> recovered = events(crit1).get(0);
        assertThat(recovered).containsEntry("recovery_inspection_id", pass).containsEntry("recovery_approved_by", null);
        assertThat(recovered.get("recovered_at")).isEqualTo(
                jdbc.queryForObject("SELECT submitted_at FROM amusement_safety_inspections WHERE id=?", java.sql.Timestamp.class, pass));
        assertThat(recovered.get("project_stop_ended_at")).isEqualTo(recovered.get("recovered_at"));
    }

    /** 辅助设备巡检不合格：辅助停用事件、整项目停；判可继续运行后只停该台并记判定；复检通过、另一主管批准恢复营业后置恢复，恢复审批人＝批准人。 */
    @Test void auxiliaryFailureRecordsJudgementAndReopenApprover() throws Exception {
        seed();
        AccessActor supervisor = staff("reopen", "amusement.safety_inspection.approve_reopen", "amusement.safety_inspection.view");
        String failed = failedInspection(f.device());
        recorder.sync(Instant.now());
        assertThat(events(aux)).singleElement().satisfies(row -> assertThat(row).containsEntry("stop_kind", "auxiliary")
                .containsEntry("reasons", "[\"inspection_failed\"]").containsEntry("project_stopped", true).containsEntry("judgement_id", null));

        // 第 537 条 537-R1（规矩 40「姓名（账号）」）：判定人姓名取该账号的员工档案（档案姓名加密落库，出参须是解密后的）。
        String judgeName = "工程岗" + System.nanoTime();
        jdbc.update("INSERT INTO staff_profiles(id,project_id,user_id,name,registration_status,status,created_at,updated_at)"
                + " VALUES(?,?,?,?,'approved','active',now(),now())", "a537_staff_" + judge.id(), f.complex(), judge.id(), piiCipher.encrypt(judgeName));
        String judged = JsonPath.read(judge(aux, "continue").andExpect(status().isOk())
                .andExpect(jsonPath("$.data.judged_by_name").value(judgeName))
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8), "$.data.id");
        stops().andExpect(status().isOk())
                .andExpect(jsonPath("$.data[?(@.device_id=='" + aux + "')].latest_judgement.judged_by_name").value(judgeName));
        recorder.sync(Instant.now());
        assertThat(events(aux)).singleElement().satisfies(row -> assertThat(row)
                .containsEntry("project_stopped", false).containsEntry("judgement_id", judged));

        jdbc.update("UPDATE amusement_safety_inspections SET overall_result='pass', rectification_status='rechecked', reopen_status='pending_approval',"
                + " rechecked_at=now() WHERE id=?", failed);
        approveReopen(supervisor, failed).andExpect(status().isOk());
        recorder.sync(Instant.now());
        assertThat(events(aux)).singleElement().satisfies(row -> assertThat(row)
                .containsEntry("recovery_inspection_id", failed).containsEntry("recovery_approved_by", supervisor.id())
                .containsEntry("recovered_at", jdbc.queryForObject("SELECT approved_at FROM amusement_safety_inspections WHERE id=?",
                        java.sql.Timestamp.class, failed)));

        // J443-26（PGM:272「……涉及的人员与角色，都必须可点击、可追溯」；操作员已-15 选「改成店名、人名、单号、百分比」）：列表另给恢复批准人姓名，
        // 取该账号的员工档案姓名（加密落库，出参须是解密后的）。
        String name = "恢复批准人" + System.nanoTime();
        jdbc.update("INSERT INTO staff_profiles(id,project_id,user_id,name,registration_status,status,created_at,updated_at)"
                + " VALUES(?,?,?,?,'approved','active',now(),now())", "a443_staff_" + supervisor.id(), f.complex(), supervisor.id(), piiCipher.encrypt(name));
        stopEvents(viewer).andExpect(status().isOk())
                .andExpect(jsonPath("$.data[?(@.device_id=='" + aux + "')].recovery_approved_by").value(supervisor.id()))
                .andExpect(jsonPath("$.data[?(@.device_id=='" + aux + "')].recovery_approved_by_name").value(name));

        // 537-R1（BSM:1272「判断结论必须留痕，记下是谁判的、什么时间判的、依据了哪几项条件」；PGM:272 可点击、可追溯）：停运记录带出判定内容。
        String row = "$.data[?(@.device_id=='" + aux + "')].judgement";
        String judgedAt = JsonPath.<List<String>>read(stopEvents(viewer).andExpect(status().isOk())
                .andExpect(jsonPath("$.data[?(@.device_id=='" + aux + "')].judgement_id").value(judged))
                .andExpect(jsonPath(row + ".id").value(judged))
                .andExpect(jsonPath(row + ".device_id").value(aux))
                .andExpect(jsonPath(row + ".conclusion").value("continue"))
                .andExpect(jsonPath(row + ".conditions[*]").value("其余关键安全设备运行正常"))
                .andExpect(jsonPath(row + ".judged_by").value(judge.id()))
                .andExpect(jsonPath(row + ".judged_by_name").value(judgeName))
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8), row + ".judged_at").get(0);
        assertThat(Instant.parse(judgedAt)).isEqualTo(jdbc.queryForObject("SELECT judged_at FROM amusement_device_continue_judgements WHERE id=?",
                java.sql.Timestamp.class, judged).toInstant());
    }

    /**
     * 设备故障停运：事件原因含 fault；故障之后填检修、该检修填写之后做合格巡检、再经主管确认后置恢复——恢复依据＝检修填写之后那条巡检（修好前做的那条不算，
     * 第十八批裁决 97⑦），恢复审批人＝检修确认人，恢复时刻取两者较晚（检修确认）。
     */
    @Test void faultRecoveryRecordsMaintenanceConfirmer() throws Exception {
        seed();
        jdbc.update("UPDATE amusement_devices SET dependency='dependent' WHERE id=?", crit1);
        fault(code(crit1));
        recorder.sync(Instant.now());
        assertThat(events(crit1)).singleElement().satisfies(row -> assertThat(row).containsEntry("reasons", "[\"fault\"]"));

        passInspection(code(crit1));
        String record = maintenance(code(crit1));
        String pass = passInspection(code(crit1));
        confirm(record).andExpect(status().isOk());
        recorder.sync(Instant.now());
        assertThat(events(crit1)).singleElement().satisfies(row -> assertThat(row)
                .containsEntry("recovery_inspection_id", pass).containsEntry("recovery_approved_by", maintenanceSupervisor.id())
                .containsEntry("recovered_at", jdbc.queryForObject("SELECT confirmed_at FROM amusement_maintenance_record WHERE id=?",
                        java.sql.Timestamp.class, record)));
    }

    /** 收尾复核修复 CV-4：故障停运先由另一主管确认故障之后的检修、再完成合格巡检——恢复时刻取较晚的巡检提交时刻，恢复依据＝该巡检，恢复审批人仍＝检修确认人。 */
    @Test void faultRecoveryTakesLaterPassInspectionAfterConfirmedMaintenance() throws Exception {
        seed();
        jdbc.update("UPDATE amusement_devices SET dependency='dependent' WHERE id=?", crit1);
        fault(code(crit1));
        recorder.sync(Instant.now());
        confirm(maintenance(code(crit1))).andExpect(status().isOk());
        String pass = passInspection(code(crit1));
        recorder.sync(Instant.now());
        assertThat(events(crit1)).singleElement().satisfies(row -> assertThat(row)
                .containsEntry("recovery_inspection_id", pass).containsEntry("recovery_approved_by", maintenanceSupervisor.id())
                .containsEntry("recovered_at", jdbc.queryForObject("SELECT submitted_at FROM amusement_safety_inspections WHERE id=?",
                        java.sql.Timestamp.class, pass)));
    }

    /**
     * 第十八批裁决 97⑫（答复 12「……可改早到实际发生时刻（不能晚于登记）；阻断时间另按登记时刻记」）：设备故障填了早于登记的发生时刻——停用设备清单与停运记录的
     * 停用起点取登记时刻；放行的「故障之后」仍按发生时刻，发生到登记之间已填的检修经另一主管确认、其后做合格巡检即放行，停运记录照取该检修确认人为恢复审批人。
     */
    @Test void faultStopStartsAtRegistrationWhileReleaseCountsFromOccurrence() throws Exception {
        seed();
        jdbc.update("UPDATE amusement_devices SET dependency='dependent' WHERE id=?", crit1);
        String record = maintenance(code(crit1));
        Instant filled = jdbc.queryForObject("SELECT created_at FROM amusement_maintenance_record WHERE id=?", java.sql.Timestamp.class, record).toInstant();
        String incident = fault(code(crit1), filled.minusSeconds(600));
        Instant registered = jdbc.queryForObject("SELECT created_at FROM amusement_incidents WHERE id=?", java.sql.Timestamp.class, incident).toInstant();
        String stopped = stops().andExpect(status().isOk()).andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        assertThat(Instant.parse(JsonPath.<List<String>>read(stopped, "$.data[?(@.device_id == '" + crit1 + "')].stopped_at").get(0)))
                .isEqualTo(registered);
        recorder.sync(Instant.now());
        assertThat(events(crit1)).singleElement().satisfies(row ->
                assertThat(((java.sql.Timestamp) row.get("stopped_at")).toInstant()).isEqualTo(registered));

        confirm(record).andExpect(status().isOk());
        passInspection(code(crit1));
        eligibility().andExpect(status().isOk()).andExpect(jsonPath("$.data.allowed").value(true));
        recorder.sync(Instant.now());
        assertThat(events(crit1)).singleElement().satisfies(row -> assertThat(row).containsEntry("recovery_approved_by", maintenanceSupervisor.id()));
    }

    /**
     * 第十八批裁决 97⑮（答复 15 J444-26，操作员更正「主管可以修改登记的设备」）：故障登在 crit1，改设备前已对真正坏的 crit2 填了检修；另一主管把故障改到 crit2——
     * crit1 的停运记录恢复时刻＝改设备时刻、恢复审批人＝改设备的主管、不记依据巡检；crit2 另起一条、停用起点＝改设备时刻；crit2 的检修随后经主管确认、再做设备级合格巡检，
     * 恢复审批人＝检修确认人（改之前填的检修照算）。
     */
    @Test void movedFaultRecoversOldDeviceAtChangeAndOpensNewDeviceFromChange() throws Exception {
        seed();
        jdbc.update("UPDATE amusement_devices SET dependency='dependent' WHERE id=?", crit1);
        String incident = fault(code(crit1));
        recorder.sync(Instant.now());
        String record = maintenance(code(crit2));
        AccessActor changer = staff("changer", "amusement.maintenance.confirm");
        mockMvc.perform(post("/api/v1/amusement/incidents/" + incident + "/device-change").with(web(changer)).contentType(MediaType.APPLICATION_JSON)
                        .content(JSON.writeValueAsString(Map.of("idempotency_key", "cv444-change-" + UUID.randomUUID(), "device_id", code(crit2),
                                "reason", "现场核实是二号转盘故障"))))
                .andExpect(status().isOk());
        java.sql.Timestamp changed = jdbc.queryForObject("SELECT created_at FROM amusement_incident_actions WHERE incident_id=? AND action_type='device_changed'",
                java.sql.Timestamp.class, incident);
        recorder.sync(Instant.now());
        assertThat(events(crit1)).singleElement().satisfies(row -> assertThat(row).containsEntry("recovered_at", changed)
                .containsEntry("recovery_approved_by", changer.id()).containsEntry("recovery_inspection_id", null));
        assertThat(events(crit2)).singleElement().satisfies(row -> assertThat(row).containsEntry("stopped_at", changed)
                .containsEntry("reasons", "[\"fault\"]").containsEntry("recovered_at", null));

        confirm(record).andExpect(status().isOk());
        passInspection(code(crit2));
        recorder.sync(Instant.now());
        assertThat(events(crit2)).singleElement().satisfies(row -> assertThat(row).containsEntry("recovery_approved_by", maintenanceSupervisor.id()));
    }

    /**
     * 收尾复核修复 CV-1、CV-6（决策台账「关键设备停运事件与辅助设备停用事件必须分别记录设备、原因、时间、处置和恢复审批」；设计 443-R1 notes「恢复时刻取放行条件
     * 最后满足的那一刻」「恢复审批人……对巡检不合格取批准恢复人」）：辅助设备巡检不合格，不合格单建立后、批准恢复营业前项目里做过一次项目级合格巡检（营业中抽检），
     * 项目级合格巡检解除不了不合格停用——恢复时刻＝不合格单批准时刻，恢复依据＝不合格单，恢复审批人＝批准人。
     */
    @Test void inspectionFailureRecoversAtReopenApprovalNotAtInterimProjectPass() throws Exception {
        seed();
        AccessActor supervisor = staff("reopen", "amusement.safety_inspection.approve_reopen", "amusement.safety_inspection.view");
        String failed = failedInspection(f.device());
        recorder.sync(Instant.now());
        passInspection(null);
        jdbc.update("UPDATE amusement_safety_inspections SET overall_result='pass', rectification_status='rechecked', reopen_status='pending_approval',"
                + " rechecked_at=now() WHERE id=?", failed);
        approveReopen(supervisor, failed).andExpect(status().isOk());
        recorder.sync(Instant.now());
        assertThat(events(aux)).singleElement().satisfies(row -> assertThat(row)
                .containsEntry("recovery_inspection_id", failed).containsEntry("recovery_approved_by", supervisor.id())
                .containsEntry("recovered_at", jdbc.queryForObject("SELECT approved_at FROM amusement_safety_inspections WHERE id=?",
                        java.sql.Timestamp.class, failed)));
    }

    /**
     * 第十八批裁决 97⑤（答复 5 J443-02、J443-06「投用前不记」：第一次合格巡检之前不记，投用后的超期、不合格、故障照记）：分级已生效、依赖关系的关键设备
     * 从没合格巡检过，不记停运事件；第一次合格巡检后不停用也不记；之后超期照记一条（起点＝到期时刻）。
     */
    @Test void devicesAreNotRecordedBeforeTheirFirstPassInspection() throws Exception {
        seed();
        jdbc.update("UPDATE amusement_devices SET dependency='dependent', last_pass_inspection_at=NULL WHERE id=?", crit1);
        recorder.sync(Instant.now());
        assertThat(events(crit1)).isEmpty();

        passInspection(code(crit1));
        recorder.sync(Instant.now());
        assertThat(events(crit1)).isEmpty();

        expire(crit1, 25);
        java.sql.Timestamp due = jdbc.queryForObject("SELECT last_pass_inspection_at + interval '24 hours' FROM amusement_devices WHERE id=?",
                java.sql.Timestamp.class, crit1);
        recorder.sync(Instant.now());
        assertThat(events(crit1)).singleElement().satisfies(row -> assertThat(row).containsEntry("stop_kind", "critical")
                .containsEntry("reasons", "[\"expired\"]").containsEntry("stopped_at", due));
    }

    /**
     * 第十八批裁决 97⑥（答复 6 J443-11「另记整项目停止起止」：最后的处置照记，来回改判多次的只记第一次开始和最后一次解除）：辅助设备巡检不合格——整项目停止起点
     * ＝停用起点、解除为空；判可继续运行后解除＝该判定时刻，同一台再判一次可继续运行解除不变（重复确认不是又一次解除）；又判停止运行时解除清空、起点不变；再判可继续运行后解除＝第二条判定时刻；复检后另一主管批准恢复营业，
     * 恢复后起止不变、处置照记最后一次（只停该台）。
     */
    @Test void auxiliaryProjectStopKeepsFirstStartAndLastRelease() throws Exception {
        seed();
        AccessActor supervisor = staff("reopen", "amusement.safety_inspection.approve_reopen", "amusement.safety_inspection.view");
        String failed = failedInspection(f.device());
        recorder.sync(Instant.now());
        Object started = events(aux).get(0).get("stopped_at");
        assertThat(events(aux)).singleElement().satisfies(row -> assertThat(row).containsEntry("project_stopped", true)
                .containsEntry("project_stop_started_at", started).containsEntry("project_stop_ended_at", null));

        java.sql.Timestamp firstRelease = judgedAt(judge(aux, "continue"));
        recorder.sync(Instant.now());
        assertThat(events(aux)).singleElement().satisfies(row -> assertThat(row).containsEntry("project_stopped", false)
                .containsEntry("project_stop_started_at", started).containsEntry("project_stop_ended_at", firstRelease));

        judge(aux, "continue").andExpect(status().isOk());
        recorder.sync(Instant.now());
        assertThat(events(aux)).singleElement().satisfies(row -> assertThat(row).containsEntry("project_stopped", false)
                .containsEntry("project_stop_started_at", started).containsEntry("project_stop_ended_at", firstRelease));

        judge(aux, "stop").andExpect(status().isOk());
        recorder.sync(Instant.now());
        assertThat(events(aux)).singleElement().satisfies(row -> assertThat(row).containsEntry("project_stopped", true)
                .containsEntry("project_stop_started_at", started).containsEntry("project_stop_ended_at", null));

        java.sql.Timestamp lastRelease = judgedAt(judge(aux, "continue"));
        recorder.sync(Instant.now());
        assertThat(events(aux)).singleElement().satisfies(row -> assertThat(row).containsEntry("project_stopped", false)
                .containsEntry("project_stop_ended_at", lastRelease));

        jdbc.update("UPDATE amusement_safety_inspections SET overall_result='pass', rectification_status='rechecked', reopen_status='pending_approval',"
                + " rechecked_at=now() WHERE id=?", failed);
        approveReopen(supervisor, failed).andExpect(status().isOk());
        recorder.sync(Instant.now());
        assertThat(events(aux)).singleElement().satisfies(row -> assertThat(row).containsEntry("recovery_inspection_id", failed)
                .containsEntry("project_stopped", false).containsEntry("project_stop_started_at", started)
                .containsEntry("project_stop_ended_at", lastRelease));
    }

    /**
     * 第十八批裁决 97⑥（B443-D5、B443-D6）、第 642 条：不依赖的关键设备超期期间另一台关键设备登记故障——这台整项目停止起点＝那起故障的登记时刻；另一台的检修
     * 经另一主管确认、其后做设备级合格巡检放行后，这台改为只停该台、仍未恢复，整项目停止解除＝那起故障的放行时刻（另一台只因故障停，即它的恢复时刻）。
     */
    @Test void independentCriticalProjectStopRunsWhileAnotherCriticalDeviceIsStopped() throws Exception {
        seed();
        expire(crit1, 30);
        String incident = fault(code(crit2));
        java.sql.Timestamp registered = jdbc.queryForObject("SELECT created_at FROM amusement_incidents WHERE id=?", java.sql.Timestamp.class, incident);
        recorder.sync(Instant.now());
        assertThat(events(crit1)).singleElement().satisfies(row -> assertThat(row).containsEntry("project_stopped", true)
                .containsEntry("project_stop_started_at", registered).containsEntry("project_stop_ended_at", null));

        confirm(maintenance(code(crit2))).andExpect(status().isOk());
        passInspection(code(crit2));
        recorder.sync(Instant.now());
        Object released = events(crit2).get(0).get("recovered_at");
        assertThat(released).isNotNull();
        assertThat(events(crit1)).singleElement().satisfies(row -> assertThat(row).containsEntry("project_stopped", false)
                .containsEntry("recovered_at", null).containsEntry("project_stop_started_at", registered)
                .containsEntry("project_stop_ended_at", released));
    }

    /** 第 642 条 642-R2：两台不依赖的关键设备都只是超期——各记一条停运，都只停该台，没有整项目停止起点。 */
    @Test void expiredCriticalDevicesRecordNoProjectStop() throws Exception {
        seed();
        expire(crit1, 30);
        expire(crit2, 25);
        recorder.sync(Instant.now());
        for (String device : List.of(crit1, crit2)) {
            assertThat(events(device)).singleElement().satisfies(row -> assertThat(row).containsEntry("project_stopped", false)
                    .containsEntry("project_stop_started_at", null).containsEntry("project_stop_ended_at", null));
        }
    }

    /**
     * 642-R2（改-13 补记「解除时刻取那台故障的放行时刻」）：两台不依赖的关键设备都巡检不合格、一直停用，另一台又登记故障——这台整项目停止起点＝故障登记时刻；
     * 另一台检修确认、逐点走完做项目级合格巡检后，两台都仍因不合格停用，这台改为只停该台，解除＝那台故障的放行时刻（检修确认与该巡检提交两者较晚）。
     */
    @Test void projectStopEndsWhenTheOtherDevicesFaultIsReleasedEvenIfItStaysStopped() throws Exception {
        seed();
        List<String> points = configurePoints();
        failedInspection(code(crit1));
        failedInspection(code(crit2));
        String incident = fault(code(crit2));
        recorder.sync(Instant.now());
        java.sql.Timestamp registered = jdbc.queryForObject("SELECT created_at FROM amusement_incidents WHERE id=?", java.sql.Timestamp.class, incident);
        assertThat(events(crit1)).singleElement().satisfies(row -> assertThat(row).containsEntry("project_stopped", true)
                .containsEntry("project_stop_started_at", registered).containsEntry("project_stop_ended_at", null));

        String record = maintenance(code(crit2));
        confirm(record).andExpect(status().isOk());
        walkPoints(points);
        String pass = passInspection(null);
        recorder.sync(Instant.now());
        assertThat(events(crit2)).singleElement().satisfies(row -> assertThat(row).containsEntry("recovered_at", null));
        assertThat(events(crit1)).singleElement().satisfies(row -> assertThat(row).containsEntry("project_stopped", false)
                .containsEntry("recovered_at", null).containsEntry("project_stop_started_at", registered)
                .containsEntry("project_stop_ended_at", released(record, pass)));
    }

    /**
     * 642-R2（改-13 补记点名 recover 一并改）：不依赖的关键设备巡检不合格、另一台故障，整项目停；另一台先放行，这台后经主管批准恢复，两件事落在同一次作业里——
     * 这台的整项目停止解除＝另一台的放行时刻（早于本台恢复时刻）。
     */
    @Test void projectStopEndsAtTheEarlierFaultReleaseWhenBothHappenBeforeOneSync() throws Exception {
        seed();
        String failed = failedInspection(code(crit1));
        fault(code(crit2));
        recorder.sync(Instant.now());
        String record = maintenance(code(crit2));
        confirm(record).andExpect(status().isOk());
        String pass = passInspection(code(crit2));
        approveRecheck(failed);
        recorder.sync(Instant.now());
        java.sql.Timestamp release = released(record, pass);
        assertThat(events(crit1)).singleElement().satisfies(row -> {
            assertThat(row).containsEntry("project_stop_ended_at", release);
            assertThat((java.sql.Timestamp) row.get("recovered_at")).isAfter(release);
        });
    }

    /** 642-R2：存在依赖关系的关键设备整项目停的是它自己，另一台故障先放行不截短——解除＝本台恢复时刻。 */
    @Test void dependentDeviceKeepsProjectStopUntilItsOwnRecovery() throws Exception {
        seed();
        jdbc.update("UPDATE amusement_devices SET dependency='dependent' WHERE id=?", crit1);
        String failed = failedInspection(code(crit1));
        fault(code(crit2));
        recorder.sync(Instant.now());
        confirm(maintenance(code(crit2))).andExpect(status().isOk());
        passInspection(code(crit2));
        approveRecheck(failed);
        recorder.sync(Instant.now());
        Map<String, Object> event = events(crit1).get(0);
        assertThat(event.get("recovered_at")).isNotNull();
        assertThat(event.get("project_stop_ended_at")).isEqualTo(event.get("recovered_at"));
    }

    /** 642-R2：另一台放行后又登记了一起还没放行的故障，这台先恢复——整项目停止没有提前解除，解除＝本台恢复时刻。 */
    @Test void projectStopIsNotReleasedEarlyWhileTheOtherDeviceHasAnotherOpenFault() throws Exception {
        seed();
        String failed = failedInspection(code(crit1));
        fault(code(crit2));
        recorder.sync(Instant.now());
        confirm(maintenance(code(crit2))).andExpect(status().isOk());
        passInspection(code(crit2));
        fault(code(crit2));
        approveRecheck(failed);
        recorder.sync(Instant.now());
        Map<String, Object> event = events(crit1).get(0);
        assertThat(event.get("recovered_at")).isNotNull();
        assertThat(event.get("project_stop_ended_at")).isEqualTo(event.get("recovered_at"));
    }

    /** 642-R2（第十八批裁决 97⑮）：另一台关键设备的故障被主管改登记到辅助设备——这台整项目停止解除＝改登记设备的时刻。 */
    @Test void projectStopEndsWhenTheOtherDevicesFaultIsMovedAway() throws Exception {
        seed();
        failedInspection(code(crit1));
        String incident = fault(code(crit2));
        recorder.sync(Instant.now());
        assertThat(events(crit1)).singleElement().satisfies(row -> assertThat(row).containsEntry("project_stopped", true));
        mockMvc.perform(post("/api/v1/amusement/incidents/" + incident + "/device-change").with(web(staff("changer", "amusement.maintenance.confirm")))
                        .contentType(MediaType.APPLICATION_JSON).content(JSON.writeValueAsString(Map.of("idempotency_key", "b642-change-" + UUID.randomUUID(),
                                "device_id", code(aux), "reason", "现场核实是辅助设备故障"))))
                .andExpect(status().isOk());
        // 改登记之后隔一段时间作业才跑：解除时刻取改的时刻，不取作业时刻。
        recorder.sync(Instant.now().plusSeconds(120));
        assertThat(events(crit1)).singleElement().satisfies(row -> assertThat(row).containsEntry("project_stopped", false)
                .containsEntry("project_stop_ended_at", jdbc.queryForObject(
                        "SELECT created_at FROM amusement_incident_actions WHERE incident_id=? AND action_type='device_changed'",
                        java.sql.Timestamp.class, incident)));
    }

    /** 只记分级已生效的设备：分级未生效的设备超期不记停运停用事件（照旧整项目拦），同时超期的已分级关键设备照记。 */
    @Test void onlyClassifiedDevicesAreRecorded() throws Exception {
        seed();
        String plain = device("plain", "auxiliary", null, false);
        expire(plain, 40);
        expire(crit1, 25);
        recorder.sync(Instant.now());
        assertThat(events(plain)).isEmpty();
        assertThat(events(crit1)).singleElement().satisfies(row -> assertThat(row).containsEntry("stop_kind", "critical")
                .containsEntry("project_stopped", false));
    }

    /**
     * 443-R2：停运与停用记录按项目查（蛇形键、停用起点倒序）；划了数据时段的外审账号只看停用起点落在时段内的记录；没有查看设备权限 403。
     */
    @Test void stopEventsAreListedWithinTheAuditWindowForDeviceViewers() throws Exception {
        seed();
        jdbc.update("UPDATE amusement_devices SET dependency='dependent' WHERE id=?", crit1);
        expire(crit1, 25);
        recorder.sync(Instant.now());
        stopEvents(viewer).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.length()").value(1))
                .andExpect(jsonPath("$.data[0].device_id").value(crit1))
                .andExpect(jsonPath("$.data[0].stop_kind").value("critical"))
                .andExpect(jsonPath("$.data[0].reasons[0]").value("expired"))
                .andExpect(jsonPath("$.data[0].project_stopped").value(true))
                .andExpect(jsonPath("$.data[0].stopped_at").isNotEmpty())
                .andExpect(jsonPath("$.data[0]", org.hamcrest.Matchers.hasKey("recovered_at")))
                .andExpect(jsonPath("$.data[0]", org.hamcrest.Matchers.hasKey("recovery_approved_by")))
                .andExpect(jsonPath("$.data[0].judgement").value(org.hamcrest.Matchers.nullValue()));

        AccessActor auditor = auditor("amusement.device.view");
        jdbc.update("INSERT INTO audit_data_windows(user_id,data_from,data_to) VALUES(?,DATE '2020-01-01',DATE '2020-12-31')", auditor.id());
        stopEvents(auditor).andExpect(status().isOk()).andExpect(jsonPath("$.data.length()").value(0));
        jdbc.update("UPDATE amusement_device_stop_events SET stopped_at=TIMESTAMPTZ '2020-06-01 10:00:00+08' WHERE device_id=?", crit1);
        stopEvents(auditor).andExpect(status().isOk()).andExpect(jsonPath("$.data.length()").value(1));

        stopEvents(auditor("amusement.safety_inspection.view")).andExpect(status().isForbidden());
    }

    // ── 夹具 ─────────────────────────────────────────────────────────────────────────────────────

    private void seed() throws Exception {
        f = AmusementTicketJdbcFixture.seed(jdbc, repository, lifecycle, days, reviews, 10, "per_use", 5);
        gate = (AccessActor) SecurityContextHolder.getContext().getAuthentication().getPrincipal();
        viewer = staff("view", "amusement.safety_inspection.view", "amusement.device.view");
        judge = staff("judge", "amusement.device.continue_judge", "amusement.device.view");
        manager = staff("manager", "amusement.device.manage", "amusement.device.view", "governance.supervisor_review.view");
        engineer = staff("engineer", "amusement.device.class.approve", "governance.supervisor_review.approve",
                "governance.supervisor_review.view");
        jdbc.update("INSERT INTO org_hierarchy(user_id,superior_id) VALUES(?,?)", manager.id(), engineer.id());
        crit1 = device("crit1", "critical", "independent", true);
        crit2 = device("crit2", "critical", "independent", true);
        aux = device(null, "auxiliary", null, true);
    }

    /**
     * 按网页设备台账建档（分级、理由、最终审批人为工程岗），approved 为真时工程岗批准即生效；最近合格巡检置为当前。
     * tag 为空即设备码取核销终端编号。
     */
    private String device(String tag, String safetyClass, String dependency, boolean approved) throws Exception {
        java.util.Map<String, Object> request = new java.util.HashMap<>();
        request.put("idempotency_key", "a407-device-" + UUID.randomUUID());
        request.put("device_code", tag == null ? f.device() : tag + "_" + f.key());
        request.put("name", "设备" + (tag == null ? "辅助" : tag));
        request.put("status", "active");
        request.put("safety_check_interval_hours", 24);
        request.put("safety_class", safetyClass);
        if (dependency != null) request.put("dependency", dependency);
        request.put("operator_note", "按安全评估分级");
        request.put("final_approver_id", engineer.id());
        String created = mockMvc.perform(post("/api/v1/amusement/projects/" + f.project() + "/devices").with(web(manager))
                        .contentType(MediaType.APPLICATION_JSON).content(JSON.writeValueAsString(request)))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        String id = JsonPath.read(created, "$.data.id");
        String history = mockMvc.perform(get("/api/v1/amusement/projects/" + f.project() + "/devices/classification-changes").with(web(manager)))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        if (approved) {
            String review = JsonPath.<List<String>>read(history, "$.data[?(@.device_id == '" + id + "')].review_id").get(0);
            mockMvc.perform(post("/api/v1/platform/supervisor-review/" + review + "/approve").with(web(engineer))
                            .contentType(MediaType.APPLICATION_JSON).content(JSON.writeValueAsString(Map.of("decision", "approved",
                                    "comment", "工程岗复核同意", "idempotency_key", "a407-approve-" + UUID.randomUUID()))))
                    .andExpect(status().isOk());
        }
        refresh(id);
        return id;
    }

    private String code(String device) {
        return jdbc.queryForObject("SELECT device_code FROM amusement_devices WHERE id=?", String.class, device);
    }

    private void expire(String device, int hoursAgo) {
        jdbc.update("UPDATE amusement_devices SET last_pass_inspection_at = now() - make_interval(hours => ?) WHERE id=?", hoursAgo, device);
    }

    private void refresh(String device) {
        jdbc.update("UPDATE amusement_devices SET last_pass_inspection_at = now() WHERE id=?", device);
    }

    private String failedInspection(String deviceCode) {
        String id = "a407_fail_" + UUID.randomUUID();
        jdbc.update("""
            INSERT INTO amusement_safety_inspections(id,project_id,device_id,template_id,items_json,overall_result,inspection_status,
              rectification_status,reopen_status,inspected_at,submitted_at,created_at,updated_at)
            VALUES(?,?,?,?,'[{"name":"restraint","result":"fail"}]'::jsonb,'fail','submitted','pending','pending',now(),now(),now(),now())
            """, id, f.project(), deviceCode, f.safety());
        return id;
    }

    private ResultActions judge(String device, String conclusion) throws Exception {
        String body = JSON.writeValueAsString(Map.of("idempotency_key", "a407-judge-" + UUID.randomUUID(), "conclusion", conclusion,
                "conditions", List.of("其余关键安全设备运行正常", "")));
        return mockMvc.perform(post("/api/v1/amusement/projects/" + f.project() + "/devices/" + device + "/continue-judgements")
                .with(web(judge)).contentType(MediaType.APPLICATION_JSON).content(body));
    }

    private ResultActions eligibility() throws Exception {
        return mockMvc.perform(get("/api/v1/amusement/projects/" + f.project() + "/open-eligibility").with(web(viewer)));
    }

    private ResultActions stops() throws Exception {
        return mockMvc.perform(get("/api/v1/amusement/projects/" + f.project() + "/devices/stops").with(web(viewer)));
    }

    /** 游乐设施状态看板（listAmusementProjectStatusBoard）本项目那一行的未结故障数。 */
    private int faultCount(AccessActor who) throws Exception {
        String body = mockMvc.perform(get("/api/v1/amusement/projects/status-board").with(web(who)))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        return JsonPath.<List<Integer>>read(body, "$.data.items[?(@.project_id == '" + f.project() + "')].fault_count").get(0);
    }

    /**
     * 一条复检通过、待主管批准恢复营业的巡检：deviceCode 为设备码即设备级、为空即项目级；巡检于 inspectedHoursAgo 小时前，复检于 recheckedHoursAgo 小时前。
     */
    private String awaitingApproval(String deviceCode, int inspectedHoursAgo, int recheckedHoursAgo) {
        String id = "a407_recheck_" + UUID.randomUUID();
        jdbc.update("""
            INSERT INTO amusement_safety_inspections(id,project_id,device_id,template_id,items_json,overall_result,inspection_status,
              rectification_status,reopen_status,inspected_at,submitted_at,rechecked_at,created_at,updated_at)
            VALUES(?,?,?,?,'[{"name":"restraint","result":"fail"}]'::jsonb,'pass','submitted','rechecked','pending_approval',
              now() - make_interval(hours => ?),now() - make_interval(hours => ?),now() - make_interval(hours => ?),
              now() - make_interval(hours => ?),now())
            """, id, f.project(), deviceCode, f.safety(), inspectedHoursAgo, inspectedHoursAgo, recheckedHoursAgo, inspectedHoursAgo);
        return id;
    }

    /** 后台安全巡检页「批准恢复营业」实发形状。 */
    private ResultActions approveReopen(AccessActor who, String inspection) throws Exception {
        return mockMvc.perform(post("/api/v1/amusement/safety-inspections/" + inspection + "/approve-reopen").with(web(who))
                .contentType(MediaType.APPLICATION_JSON).content(JSON.writeValueAsString(Map.of(
                        "idempotency_key", "a407-reopen-" + UUID.randomUUID(), "reason", "主管现场确认整改到位"))));
    }

    /** 员工端门票核销屏实发形状（蛇形键、credential_type=qr）：设备号即本台辅助设备码。 */
    private ResultActions verify(String tag) throws Exception {
        String body = JSON.writeValueAsString(Map.of("idempotency_key", "a407_" + tag + "_" + f.code(), "credential_type", "qr",
                "credential_payload", TicketCodeFixture.dynamic(jdbc, f.code()), "device_id", f.device(), "point_id", f.point(),
                "business_context", Map.of("scenario", "ticket_checkin", "staff_id", "gate")));
        return mockMvc.perform(post("/api/v1/ticketing/verifications").with(web(gate))
                .contentType(MediaType.APPLICATION_JSON).content(body));
    }

    // ── 第十八批 CV 段夹具：故障登记、检修、合格巡检、停运停用事件 ───────────────────────────────────────

    /** 工作手机「游乐事故 / 故障登记」实发形状：设备故障、高危、带设备码。 */
    private String fault(String deviceCode) throws Exception {
        return fault(deviceCode, null);
    }

    /** 同上；occurredAt 非空即填了早于登记的发生时刻（第十八批裁决 97⑫），为空即不传、服务端取登记当时。 */
    private String fault(String deviceCode, Instant occurredAt) throws Exception {
        if (reporter == null) reporter = staff("reporter", "amusement.incident.create");
        Map<String, Object> request = new java.util.HashMap<>(Map.of("idempotency_key", "cv444-fault-" + UUID.randomUUID(), "project_id", f.project(),
                "incident_type", "fault", "device_id", deviceCode, "severity", "high", "title", "设备故障", "description", "现场停机",
                "reported_channel", "staff_work_phone"));
        if (occurredAt != null) request.put("occurred_at", occurredAt.toString());
        String body = JSON.writeValueAsString(request);
        String created = mockMvc.perform(post("/api/v1/amusement/incidents").with(web(reporter)).contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        return JsonPath.read(created, "$.data.id");
    }

    /** 工程师填一条检修合格记录（待主管确认），返回记录号。 */
    private String maintenance(String deviceCode) throws Exception {
        if (maintenanceEngineer == null) {
            maintenanceEngineer = staff("maint_eng", "amusement.maintenance.submit");
            maintenanceSupervisor = staff("maint_sup", "amusement.maintenance.confirm");
            maintenanceVendor = "sup_cv444_" + f.key();
            jdbc.update("INSERT INTO inventory_suppliers(id,supplier_name,supplier_type,status,created_at,updated_at)"
                    + " VALUES(?,'游乐检修公司','general','active',now(),now())", maintenanceVendor);
        }
        String body = JSON.writeValueAsString(Map.of("idempotency_key", "cv444-maint-" + UUID.randomUUID(), "project_id", f.project(),
                "device_id", deviceCode, "maintenance_vendor_id", maintenanceVendor, "engineer_name", "张工", "result", "pass",
                "source_terminal", "staff_work_phone"));
        String created = mockMvc.perform(post("/api/v1/amusement/maintenance-records").with(web(maintenanceEngineer))
                        .contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        return JsonPath.read(created, "$.data.id");
    }

    /** 另一主管确认检修恢复营业。 */
    private ResultActions confirm(String record) throws Exception {
        return mockMvc.perform(post("/api/v1/amusement/maintenance-records/" + record + "/confirm-resume").with(web(maintenanceSupervisor))
                .contentType(MediaType.APPLICATION_JSON).content(JSON.writeValueAsString(Map.of("idempotency_key", "cv444-confirm-" + UUID.randomUUID()))));
    }

    /** 后台安全巡检页：合格巡检（附证据）建单并提交，返回巡检编号；deviceCode 为设备码即设备级、为空即项目级（不传 device_id）。 */
    private String passInspection(String deviceCode) throws Exception {
        inspector();
        String evidence = JsonPath.read(mockMvc.perform(multipart("/api/v1/evidence/attachments/upload")
                        .file(new MockMultipartFile("file", "pass.jpg", "image/jpeg", new byte[]{1, 2, 3}))
                        .param("business_type", "amusement_safety_inspection").param("attachment_role", "photo").with(web(inspector)))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8), "$.data.id");
        Map<String, Object> request = new java.util.HashMap<>(Map.of("idempotency_key", "cv443-pass-" + UUID.randomUUID(), "project_id", f.project(),
                "overall_result", "pass", "evidence_attachment_ids", List.of(evidence),
                "items", List.of(Map.of("item_code", "restraint", "item_name", "安全压杠", "result", "pass"))));
        if (deviceCode != null) request.put("device_id", deviceCode);
        String created = mockMvc.perform(post("/api/v1/amusement/safety-inspections").with(web(inspector)).contentType(MediaType.APPLICATION_JSON)
                        .content(JSON.writeValueAsString(request)))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        String id = JsonPath.read(created, "$.data.id");
        mockMvc.perform(post("/api/v1/amusement/safety-inspections/" + id + "/submit").with(web(inspector)).contentType(MediaType.APPLICATION_JSON)
                        .content(JSON.writeValueAsString(Map.of("idempotency_key", "cv443-submit-" + UUID.randomUUID(), "comment", "巡检合格"))))
                .andExpect(status().isOk());
        return id;
    }

    /** 后台安检模板管理配点位（AmusementInspectionPointJdbcIntegrationTests 的 replace 实发形状），返回各点位码。 */
    private List<String> configurePoints() throws Exception {
        AccessActor planner = staff("points", "amusement.safety_template.manage", "amusement.safety_inspection.view");
        String points = mockMvc.perform(put("/api/v1/amusement/projects/" + f.project() + "/inspection-points").with(web(planner))
                        .contentType(MediaType.APPLICATION_JSON).content(JSON.writeValueAsString(Map.of(
                                "idempotency_key", "cv444-points-" + UUID.randomUUID(), "points", List.of("入口闸机", "安全压杠")))))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        return JsonPath.read(points, "$.data.points[*].point_code");
    }

    /** 工作手机按序逐点扫码走点（同上测试类的 check 实发形状）。 */
    private void walkPoints(List<String> codes) throws Exception {
        for (int i = 0; i < codes.size(); i++) {
            mockMvc.perform(post("/api/v1/amusement/projects/" + f.project() + "/inspection-points/" + (i + 1) + "/check").with(web(inspector()))
                            .contentType(MediaType.APPLICATION_JSON).content(JSON.writeValueAsString(Map.of(
                                    "idempotency_key", "cv444-check-" + UUID.randomUUID(), "point_code", codes.get(i), "result", "pass"))))
                    .andExpect(status().isOk());
        }
    }

    private AccessActor inspector() {
        if (inspector == null) {
            inspector = staff("inspector", "amusement.safety_inspection.create", "amusement.safety_inspection.submit",
                    "amusement.safety_inspection.view", "evidence.attachment.create");
        }
        return inspector;
    }

    /** 夹具项目级合格巡检挪到 hours 小时前（早于本用例的超期到期时刻），免得被当作停用之后的合格巡检。 */
    private void fixtureInspectionHoursAgo(int hours) {
        jdbc.update("UPDATE amusement_safety_inspections SET inspected_at=now()-make_interval(hours => ?), submitted_at=now()-make_interval(hours => ?),"
                + " created_at=now()-make_interval(hours => ?) WHERE id=?", hours, hours, hours, "ajf_inspect_" + f.key());
    }

    private List<Map<String, Object>> events(String device) {
        return jdbc.queryForList("SELECT stop_kind, reasons::text AS reasons, stopped_at, project_stopped, project_stop_started_at, project_stop_ended_at,"
                + " judgement_id, recovered_at,"
                + " recovery_inspection_id, recovery_approved_by FROM amusement_device_stop_events WHERE device_id=? ORDER BY stopped_at", device);
    }

    /** 故障的放行时刻：检修确认与合格巡检提交两者较晚。 */
    private java.sql.Timestamp released(String record, String inspection) {
        return jdbc.queryForObject("SELECT greatest(m.confirmed_at, s.submitted_at) FROM amusement_maintenance_record m, amusement_safety_inspections s"
                + " WHERE m.id=? AND s.id=?", java.sql.Timestamp.class, record, inspection);
    }

    /** 不合格单复检通过、另一主管批准恢复营业。 */
    private void approveRecheck(String inspection) throws Exception {
        jdbc.update("UPDATE amusement_safety_inspections SET overall_result='pass', rectification_status='rechecked', reopen_status='pending_approval',"
                + " rechecked_at=now() WHERE id=?", inspection);
        approveReopen(staff("reopen", "amusement.safety_inspection.approve_reopen", "amusement.safety_inspection.view"), inspection)
                .andExpect(status().isOk());
    }

    /** 判定接口成功返回的那条判定的判定时刻（服务端时刻）。 */
    private java.sql.Timestamp judgedAt(ResultActions judged) throws Exception {
        String id = JsonPath.read(judged.andExpect(status().isOk()).andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8), "$.data.id");
        return jdbc.queryForObject("SELECT judged_at FROM amusement_device_continue_judgements WHERE id=?", java.sql.Timestamp.class, id);
    }

    private ResultActions stopEvents(AccessActor who) throws Exception {
        return mockMvc.perform(get("/api/v1/amusement/projects/" + f.project() + "/devices/stop-events").with(web(who)));
    }

    /** 外部人员账号（属本综合体，不是平台账号、按权限码判）：只授所给权限码；外审时段由用例写入。 */
    private AccessActor auditor(String permission) {
        String digits = String.valueOf(System.nanoTime());
        String user = "a443_auditor_" + digits;
        String role = "a443_role_auditor_" + digits;
        jdbc.update("INSERT INTO access_users(id,username,account_type,organization_id,status,created_at) VALUES(?,?,'outsourced_vendor',?,'active',now())",
                user, user, f.complex());
        jdbc.update("INSERT INTO roles(id,role_name,created_at) VALUES(?,?,now())", role, "游乐停运记录外审回归角色" + digits);
        jdbc.update("INSERT INTO role_permissions(role_id,permission_code) VALUES(?,?)", role, permission);
        jdbc.update("INSERT INTO user_roles(user_id,role_id) VALUES(?,?)", user, role);
        return new AccessActor(user, user, "outsourced_vendor", f.complex(), null, "active");
    }

    private static RequestPostProcessor web(AccessActor who) {
        return request -> {
            request.addHeader("X-Terminal-Type", "web");
            return authentication(new UsernamePasswordAuthenticationToken(who, null,
                    List.of(new SimpleGrantedAuthority("ROLE_P0_STAFF")))).postProcessRequest(request);
        };
    }

    /** 本综合体公司员工（不挂商户，账号类型同夹具核销操作人）：中文角色名、后缀纯数字；只授权限表里已有的码（新码随迁移落库）。 */
    private AccessActor staff(String tag, String... permissions) {
        String digits = String.valueOf(System.nanoTime());
        String user = "a407_user_" + tag + "_" + digits;
        String role = "a407_role_" + tag + "_" + digits;
        jdbc.update("INSERT INTO access_users(id,username,account_type,organization_id,status,created_at) VALUES(?,?,'platform_admin',?,'active',now())",
                user, user, f.complex());
        jdbc.update("INSERT INTO roles(id,role_name,created_at) VALUES(?,?,now())", role, "游乐设备停用回归角色" + digits);
        for (String permission : permissions) {
            jdbc.update("INSERT INTO role_permissions(role_id,permission_code) SELECT ?,permission_code FROM permissions WHERE permission_code=?",
                    role, permission);
        }
        jdbc.update("INSERT INTO user_roles(user_id,role_id) VALUES(?,?)", user, role);
        jdbc.update("INSERT INTO staff_level_assignments(user_id,staff_level_id,organization_id) VALUES(?,'lvl_m3_upper',?)", user, f.complex());
        return new AccessActor(user, user, "platform_admin", f.complex(), null, "active");
    }
}
