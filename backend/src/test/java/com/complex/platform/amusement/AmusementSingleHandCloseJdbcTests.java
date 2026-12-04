package com.complex.platform.amusement;

// 文件版本：V0.01

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.authentication;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.complex.platform.access.AccessActor;
import com.complex.platform.auth.SessionIssuer;
import com.complex.platform.support.StaffRequestFixture;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.jayway.jsonpath.JsonPath;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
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
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.RequestPostProcessor;
import org.springframework.transaction.annotation.Transactional;

/**
 * 第十八批 CV 段第 442 条 442-R1、442-R2（BSM:1300「……检修后必须主管确认才能恢复营业（禁止巡检员单人闭环）。」；BSM:1270「主管确认检修通过后，设施才能恢复营业。」；
 * BSM:940 操作人按登录会话定位）：批准恢复营业的人不能是本单巡检、走点、提交、整改、复检人；检修记录的填写人不能确认恢复营业；巡检人、检修填写人取登录账号，
 * 请求体所填不采信。两个本综合体平台账号 A、B（不挂商户，超空间准入闸对无商户上下文放行）同持巡检、批准恢复、检修提交与确认各码（主管兼做巡检的常见配置）。
 * 2026-12-01 操作员答复安全红线⑥「做过巡检的人不能批自己恢复营业，最高权限除外」：最高权限本人经手的单、填的检修记录可自己批准、确认；
 * 例外只给最高权限，A、B 是平台管理员，照拦。
 * 真库、真实 HTTP、真实授权链、蛇形键。
 */
@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:postgresql://127.0.0.1:5432/complex_test",
        "spring.datasource.username=complex",
        "spring.datasource.password=${COMPLEX_DATABASE_PASSWORD:complex_dev_pwd}"
})
@AutoConfigureMockMvc
@Transactional
class AmusementSingleHandCloseJdbcTests {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String[] PERMISSIONS = {"amusement.safety_inspection.create", "amusement.safety_inspection.submit",
            "amusement.safety_inspection.rectify", "amusement.safety_inspection.recheck", "amusement.safety_inspection.view",
            "amusement.safety_inspection.approve_reopen", "amusement.safety_template.manage", "evidence.attachment.create",
            "amusement.maintenance.submit", "amusement.maintenance.confirm"};

    @Autowired private MockMvc mockMvc;
    @Autowired private JdbcTemplate jdbc;

    private final String s = String.valueOf(System.nanoTime());
    private final String complex = "prj_cv442_" + s;
    private final String merchant = "mch_cv442_" + s;
    private final String project = "amu_cv442_" + s;
    private final String vendor = "sup_cv442_" + s;
    private final String aId = "usr_cv442_a_" + s;
    private final String bId = "usr_cv442_b_" + s;
    private RequestPostProcessor a;
    private RequestPostProcessor b;
    private int keys;

    @BeforeEach
    void seed() {
        jdbc.update("INSERT INTO projects(id,venue_type,name,status,created_at,updated_at) VALUES(?,'complex','单人闭环回归综合体','active',now(),now())",
                complex);
        jdbc.update("INSERT INTO merchants(id,merchant_name,merchant_type,project_id,status,created_at,updated_at)"
                + " VALUES(?,'单人闭环回归游乐商户','amusement',?,'active',now(),now())", merchant, complex);
        jdbc.update("INSERT INTO amusement_projects(id,project_name,capacity,open_status,eligibility_rule_json,merchant_id,created_at,updated_at)"
                + " VALUES(?,'过山车',10,'maintenance','{}'::jsonb,?,now(),now())", project, merchant);
        jdbc.update("INSERT INTO inventory_suppliers(id,supplier_name,supplier_type,status,created_at,updated_at)"
                + " VALUES(?,'游乐检修公司','general','active',now(),now())", vendor);
        StaffRequestFixture staffs = new StaffRequestFixture(jdbc);
        a = staffs.staff(aId, "platform_admin", complex, null, PERMISSIONS);
        b = staffs.staff(bId, "platform_admin", complex, null, PERMISSIONS);
    }

    /**
     * A（平台管理员，不在最高权限例外内）建不合格巡检（请求体巡检人填 B）、提交、整改、复检通过后自己批准：409 SINGLE_HAND_CLOSE_FORBIDDEN，
     * 提示列全经手人并写明须由其他主管或最高权限批准；仍待批准、项目仍检修中，不记批准动作行。
     */
    @Test
    void inspectorWhoRecheckedCannotApproveReopen() throws Exception {
        String inspection = failRectifyRecheck(a, bId);
        approve(a, inspection)
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.detail_code").value("SINGLE_HAND_CLOSE_FORBIDDEN"))
                .andExpect(jsonPath("$.message").value("禁止巡检员单人闭环：本单的巡检、走点、提交、整改或复检人不能批准恢复营业，须由其他主管或最高权限批准"));
        assertThat(column("reopen_status", inspection)).isEqualTo("pending_approval");
        assertThat(openStatus()).isEqualTo("maintenance");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM amusement_safety_actions WHERE inspection_id=? AND action_type='approve_reopen'",
                Integer.class, inspection)).isZero();
    }

    /**
     * 同一单改由另一主管 B 批准：200、项目恢复开放。动作行记操作人：提交、整改、复检为 A，批准恢复营业为 B；巡检人为 A（请求体所填的 B 不采信）。
     * （A 被拒与 B 批准分两例：测试事务里前一笔被拒会把整个测试事务标成只回滚，后一笔的准入闸评估随之按 fail-closed 进复核；生产每个请求各自一事务。）
     */
    @Test
    void anotherSupervisorApprovesReopenAndEachActionRecordsItsOperator() throws Exception {
        String inspection = failRectifyRecheck(a, bId);
        approve(b, inspection)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.reopen_status").value("approved"));
        assertThat(openStatus()).isEqualTo("open");
        assertThat(jdbc.queryForList("SELECT action_type || ':' || operator_id FROM amusement_safety_actions WHERE inspection_id=?",
                String.class, inspection)).containsExactlyInAnyOrder("submit:" + aId, "rectify:" + aId, "recheck:" + aId, "approve_reopen:" + bId);
        assertThat(column("inspector_id", inspection)).isEqualTo(aId);
    }

    /** 项目配了点位：B 扫码走完点位，A 建单、提交、整改、复检后 B 来批——B 是本单走点人，409，仍待批准。 */
    @Test
    void pointWalkerCannotApproveReopen() throws Exception {
        String raw = send(a, put("/api/v1/amusement/projects/" + project + "/inspection-points"),
                Map.of("idempotency_key", key("points"), "points", List.of("入口闸机", "安全压杠")))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        List<String> codes = JsonPath.read(raw, "$.data.points[*].point_code");
        for (int seq = 1; seq <= codes.size(); seq++) {
            send(b, post("/api/v1/amusement/projects/" + project + "/inspection-points/" + seq + "/check"),
                    Map.of("idempotency_key", key("check"), "point_code", codes.get(seq - 1), "result", seq == 2 ? "fail" : "pass"))
                    .andExpect(status().isOk());
        }
        String inspection = failRectifyRecheck(a, null);
        approve(b, inspection)
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.detail_code").value("SINGLE_HAND_CLOSE_FORBIDDEN"));
        assertThat(column("reopen_status", inspection)).isEqualTo("pending_approval");
        assertThat(openStatus()).isEqualTo("maintenance");
    }

    /**
     * 收尾复核修复 CV-2（设计 442-R1 notes「本单经手人包括巡检人、走点人、提交人、整改人、复检人」）：A 建单并提交，B 整改并复检通过后来批——
     * B 不是巡检人、也没走点，只是本单整改、复检的操作人：409，仍待批准。
     */
    @Test
    void rectifierAndRecheckerCannotApproveReopen() throws Exception {
        String inspection = failRectifyRecheck(a, b, null);
        approve(b, inspection)
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.detail_code").value("SINGLE_HAND_CLOSE_FORBIDDEN"));
        assertThat(column("reopen_status", inspection)).isEqualTo("pending_approval");
    }

    /**
     * 442-R2：A（平台管理员，不在最高权限例外内）填检修记录（请求体工程师填 B）后自己确认恢复营业：409 SINGLE_HAND_CLOSE_FORBIDDEN，提示写明须由其他主管或最高权限确认，
     * 记录仍待确认、项目仍检修中。检修记录的工程师（填写人）为 A。
     */
    @Test
    void maintenanceWriterCannotConfirmResume() throws Exception {
        String record = maintenanceByA();
        send(a, post("/api/v1/amusement/maintenance-records/" + record + "/confirm-resume"), Map.of("idempotency_key", key("confirm-self")))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.detail_code").value("SINGLE_HAND_CLOSE_FORBIDDEN"))
                .andExpect(jsonPath("$.message").value("禁止单人闭环：填写本检修记录的人不能确认恢复营业，须由其他主管或最高权限确认"));
        assertThat(jdbc.queryForObject("SELECT status FROM amusement_maintenance_record WHERE id=?", String.class, record)).isEqualTo("pending_confirm");
        assertThat(openStatus()).isEqualTo("maintenance");
    }

    /** 442-R2：A 填的检修记录由另一主管 B 确认：200、确认人为 B、项目恢复开放。 */
    @Test
    void anotherSupervisorConfirmsMaintenanceResume() throws Exception {
        String record = maintenanceByA();
        send(b, post("/api/v1/amusement/maintenance-records/" + record + "/confirm-resume"), Map.of("idempotency_key", key("confirm-other")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value("confirmed"))
                .andExpect(jsonPath("$.data.supervisor_confirmed_by").value(bId));
        assertThat(openStatus()).isEqualTo("open");
    }

    /**
     * 红线⑥最高权限除外：最高权限本人建不合格巡检并提交（本单巡检人），B 整改、复检通过后最高权限自己批准——200、项目恢复开放，
     * 批准动作行照记批准人（最高权限本人）。
     */
    @Test
    void masterAuthorityApprovesReopenOfOwnTicket() throws Exception {
        String inspection = failRectifyRecheck(master(), b, null);
        approve(master(), inspection)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.reopen_status").value("approved"));
        assertThat(openStatus()).isEqualTo("open");
        assertThat(jdbc.queryForObject("SELECT operator_id FROM amusement_safety_actions WHERE inspection_id=? AND action_type='approve_reopen'",
                String.class, inspection)).isEqualTo(SessionIssuer.MASTER_USER_ID);
    }

    /** 红线⑥最高权限除外：最高权限本人在后台填的检修记录，自己确认恢复营业——200、确认人记最高权限本人、项目恢复开放。 */
    @Test
    void masterAuthorityConfirmsOwnMaintenanceResume() throws Exception {
        String record = maintenance(master(), SessionIssuer.MASTER_USER_ID);
        send(master(), post("/api/v1/amusement/maintenance-records/" + record + "/confirm-resume"), Map.of("idempotency_key", key("confirm-master")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value("confirmed"))
                .andExpect(jsonPath("$.data.supervisor_confirmed_by").value(SessionIssuer.MASTER_USER_ID));
        assertThat(openStatus()).isEqualTo("open");
    }

    // ── 夹具 ─────────────────────────────────────────────────────────────────────────────────────

    private String maintenanceByA() throws Exception {
        return maintenance(a, aId);
    }

    /** who 按网页实发形状填一条检修合格记录（请求体工程师填 B），返回记录号；工程师（填写人）为 who 本人 whoId。 */
    private String maintenance(RequestPostProcessor who, String whoId) throws Exception {
        String created = send(who, post("/api/v1/amusement/maintenance-records"), Map.of("idempotency_key", key("maintenance"),
                "project_id", project, "device_id", "RIDE-1", "maintenance_vendor_id", vendor, "engineer_id", bId, "engineer_name", "张工",
                "result", "pass", "source_terminal", "web"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.engineer_id").value(whoId))
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        return JsonPath.read(created, "$.data.id");
    }

    /** 后台安全巡检页实发形状：建不合格巡检 → 提交 → 提交整改 → 复检通过（附证据），全由 who 办理；inspectorClaim 为请求体另填的巡检人。 */
    private String failRectifyRecheck(RequestPostProcessor who, String inspectorClaim) throws Exception {
        return failRectifyRecheck(who, who, inspectorClaim);
    }

    /** 同上，建单、提交由 who 办理，整改、复检（附证据）由 fixer 办理。 */
    private String failRectifyRecheck(RequestPostProcessor who, RequestPostProcessor fixer, String inspectorClaim) throws Exception {
        String evidence = upload(fixer);
        Map<String, Object> body = new HashMap<>(Map.of("idempotency_key", key("create"), "project_id", project, "overall_result", "fail",
                "items", List.of(Map.of("item_code", "guardrail", "item_name", "护栏", "result", "fail", "severity", "high"))));
        if (inspectorClaim != null) body.put("inspector_id", inspectorClaim);
        String created = send(who, post("/api/v1/amusement/safety-inspections"), body)
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        String id = JsonPath.read(created, "$.data.id");
        String base = "/api/v1/amusement/safety-inspections/" + id;
        send(who, post(base + "/submit"), Map.of("idempotency_key", key("submit"), "comment", "护栏松动")).andExpect(status().isOk());
        send(fixer, post(base + "/rectify"), Map.of("idempotency_key", key("rectify"), "comment", "已紧固护栏")).andExpect(status().isOk());
        send(fixer, post(base + "/recheck"), Map.of("idempotency_key", key("recheck"), "action_result", "pass", "comment", "复检通过",
                "attachment_ids", List.of(evidence)))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.reopen_status").value("pending_approval"));
        return id;
    }

    /** 最高权限本人（保留超管账号，组织 platform-company、无商户），经后台 Web 终端。 */
    private RequestPostProcessor master() {
        AccessActor actor = new AccessActor(SessionIssuer.MASTER_USER_ID, SessionIssuer.MASTER_USERNAME,
                SessionIssuer.MASTER_ACCOUNT_TYPE, "platform-company", null, "active");
        return request -> {
            request.addHeader("X-Terminal-Type", "web");
            return authentication(new UsernamePasswordAuthenticationToken(actor, null,
                    List.of(new SimpleGrantedAuthority("ROLE_P0_STAFF")))).postProcessRequest(request);
        };
    }

    private ResultActions approve(RequestPostProcessor who, String inspection) throws Exception {
        return send(who, post("/api/v1/amusement/safety-inspections/" + inspection + "/approve-reopen"),
                Map.of("idempotency_key", key("approve"), "reason", "主管现场确认整改到位"));
    }

    private String upload(RequestPostProcessor who) throws Exception {
        String body = mockMvc.perform(multipart("/api/v1/evidence/attachments/upload")
                        .file(new MockMultipartFile("file", "recheck.jpg", "image/jpeg", new byte[]{1, 2, 3}))
                        .param("business_type", "amusement_safety_inspection").param("attachment_role", "photo").with(who))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        return JsonPath.read(body, "$.data.id");
    }

    private ResultActions send(RequestPostProcessor who, org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder request,
            Map<String, ?> body) throws Exception {
        return mockMvc.perform(request.with(who).contentType(MediaType.APPLICATION_JSON).content(JSON.writeValueAsString(body)));
    }

    private String column(String name, String inspection) {
        return jdbc.queryForObject("SELECT " + name + " FROM amusement_safety_inspections WHERE id=?", String.class, inspection);
    }

    private String openStatus() {
        return jdbc.queryForObject("SELECT open_status FROM amusement_projects WHERE id=?", String.class, project);
    }

    private String key(String tag) {
        return "cv442-" + tag + "-" + s + "-" + (keys++);
    }
}
