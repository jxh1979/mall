package com.complex.platform.access;

// 文件版本：V0.01

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.authentication;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.complex.platform.auth.SessionIssuer;
import com.complex.platform.support.StaffRequestFixture;
import com.jayway.jsonpath.JsonPath;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;
import java.util.stream.Collectors;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.request.RequestPostProcessor;
import org.springframework.transaction.annotation.Transactional;

/**
 * 第十八批 EK 段第 481 条 481-R1～R6（BSM:576「持授权 U 盘密钥的最高权限本人发起的操作，不需要经过任何审批。」；BSM:588 最高权限「其权限由密钥的物理保管来把关，
 * 不再另设审批环节。」；2026-12-01 判-2「最高权限本人授出须审批的权限即生效」；J447-02～05、J447-M01、J447-M02）：最高权限本人定岗、改职级、改岗位模板、
 * 存岗位映射、解除须审批码的显式拒绝、改所属范围、发起授权申请、给可跨项目角色加减项目，都当场生效、不建复核单；平台管理员照旧要审批；
 * 员工显式拒绝照旧优先（PGM:661）。真库＋真实接口＋真实授权链，夹具随测试事务回滚。
 */
@SpringBootTest(properties = {
        "spring.datasource.url=${SETTLE_TEST_DB_URL:jdbc:postgresql://127.0.0.1:5432/complex_test}",
        "spring.datasource.username=complex",
        "spring.datasource.password=${COMPLEX_DATABASE_PASSWORD:complex_dev_pwd}"
})
@AutoConfigureMockMvc
@Transactional
class MasterDirectGrant481JdbcIntegrationTests {

    private static final String LEVEL = "lvl_m1_lower";
    private static final String DAILY = "finance.ar_ap.view";

    @Autowired private MockMvc mockMvc;
    @Autowired private JdbcTemplate jdbc;

    private final String s = String.valueOf(System.nanoTime());
    private final String p1 = "mdg_p1_" + s;
    private final String p2 = "mdg_p2_" + s;
    private final String p3 = "mdg_p3_" + s;
    private final String admin = "usr_mdg_admin_" + s;
    private final String boss = "usr_mdg_boss_" + s;
    private final String jia = "usr_mdg_jia_" + s;
    private final String yi = "usr_mdg_yi_" + s;
    private final String x = "mdg.refund.approve_" + s;
    private final String y = "mdg.price.approve_" + s;
    private final String role = "role_mdg_post_" + s;
    private final String template = "tpl_mdg_post_" + s;
    private final String mapping = "prt_mdg_" + s;
    private final String post = "mdg_post_" + s;
    private StaffRequestFixture staffs;
    private RequestPostProcessor adminRequest;
    private RequestPostProcessor bossRequest;

    @BeforeEach
    void setUp() {
        for (String project : List.of(p1, p2, p3)) {
            jdbc.update("INSERT INTO projects(id,venue_type,name,status,created_at,updated_at) VALUES(?,'complex',?,'active',now(),now())",
                    project, "最高权限直授综合体" + project.substring(4));
        }
        for (String code : List.of(x, y)) {
            jdbc.update("INSERT INTO permissions (permission_code, permission_name, domain, risk_level, requires_approval, status)"
                    + " VALUES (?, '最高权限直授须审批权限', 'ops', 'high', TRUE, 'active')", code);
        }
        staffs = new StaffRequestFixture(jdbc);
        adminRequest = staffs.staff(admin, "platform_admin", null, null);
        jdbc.update("INSERT INTO user_roles (user_id, role_id) VALUES (?, 'role_platform_admin')", admin);
        bossRequest = staffs.staff(boss, "staff", p1, null, "access.grant_request.review", "governance.supervisor_review.approve");
        superior(admin);
        staffs.staff(jia, "staff", p1, null);
        staffs.staff(yi, "staff", p1, null);
        role(role, null, DAILY);
        template(template, x);
        mapping(mapping, post, LEVEL, role, template);
    }

    // ---------- 481-R1 定岗、改职级、改岗位模板 ----------

    /** 最高权限定岗：须审批码当场生效、不挂起、不建复核单，留一条已生效的释放记录；之后平台管理员原样重存映射，码不重新挂起。改前挂起待审：第一处有效权限断言红。 */
    @Test
    void masterPositionAssignmentTakesEffectAtOnceAndLaterAdminResaveKeepsIt() throws Exception {
        position(master(), jia).andExpect(status().isOk());

        assertThat(grants(jia)).contains(x, DAILY);
        assertThat(holds(jia)).isZero();
        assertThat(requests(jia)).containsExactly("position_high_risk_release|applied|无单号|" + x + "|" + SessionIssuer.MASTER_USER_ID);
        assertThat(reviews(jia)).isZero();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM audit_events WHERE event_name = 'access.user_position.high_risk_granted'"
                + " AND permission_code = 'access.role.assign' AND business_id = ? AND metadata->>'permission_codes' = ?",
                Integer.class, jia, x)).isEqualTo(1);

        saveMapping(adminRequest, template).andExpect(status().isOk());
        assertThat(grants(jia)).contains(x);
        assertThat(requests(jia)).hasSize(1);
    }

    /** 平台管理员定岗照旧挂起待审（反向）；最高权限同岗重定后，待审的甲、已驳回的乙都当场生效，旧单作废并关闭复核单。改前仍挂起：有效权限断言红。 */
    @Test
    void masterReassignmentReleasesPendingAndRejectedHolds() throws Exception {
        heldJiaRejectedYi();

        position(master(), jia).andExpect(status().isOk());
        position(master(), yi).andExpect(status().isOk());

        for (String user : List.of(jia, yi)) {
            assertThat(grants(user)).as(user).contains(x, DAILY);
            assertThat(holds(user)).as(user).isZero();
            assertThat(openReviews(user)).as(user).isZero();
        }
    }

    /** 最高权限改职级到另一张含须审批码的映射：当场生效。改前挂起：有效权限断言红。 */
    @Test
    void masterStaffLevelChangeTakesEffectAtOnce() throws Exception {
        String upper = "tpl_mdg_upper_" + s;
        template(upper, x, y);
        mapping("prt_mdg_upper_" + s, post, "lvl_m1_upper", role, upper);
        position(adminRequest, jia).andExpect(status().isOk());

        send(master(), put("/api/v1/access/users/" + jia + "/staff-level"), "\"user_id\":\"" + jia + "\",\"staff_level_id\":\"lvl_m1_upper\"")
                .andExpect(status().isOk());

        assertThat(grants(jia)).contains(x, y);
        assertThat(holds(jia)).isZero();
        assertThat(openReviews(jia)).isZero();
    }

    /** 最高权限给模板加须审批码 Y：同岗待审的甲、被驳回的乙，X 与 Y 都随这次改动当场生效，甲的旧单关闭。改前重新挂起开单：有效权限断言红。 */
    @Test
    void masterTemplateEditReleasesPendingAndRejectedHoldsOfThePost() throws Exception {
        heldJiaRejectedYi();

        editTemplate(master(), "最高权限直授岗位模板", x, y).andExpect(status().isOk());

        for (String user : List.of(jia, yi)) {
            assertThat(grants(user)).as(user).contains(x, y);
            assertThat(holds(user)).as(user).isZero();
            assertThat(openReviews(user)).as(user).isZero();
        }
    }

    /** 最高权限只改模板名称：甲仍待审、乙仍被驳回，两人都没有 X（J481-03 对照，改前改后都绿）。 */
    @Test
    void masterRenamingTheTemplateLeavesPendingAndRejectedHoldsAlone() throws Exception {
        heldJiaRejectedYi();

        editTemplate(master(), "最高权限直授岗位模板改名", x).andExpect(status().isOk());

        assertThat(grants(jia)).doesNotContain(x);
        assertThat(grants(yi)).doesNotContain(x);
        assertThat(openReviews(jia)).isEqualTo(1L);
        assertThat(openReviews(yi)).isZero();
    }

    /** 员工对 X 有显式拒绝：最高权限定岗后仍没有 X，拒绝行还在（PGM:661，J481-10，改前改后都绿）；没被拒绝的 Y 当场生效：改前红。 */
    @Test
    void explicitDenyStillWinsOverMasterPositionAssignment() throws Exception {
        jdbc.update("INSERT INTO permission_template_items (template_id, permission_code, effect, data_scope, sensitive) VALUES (?, ?, 'grant', 'project', FALSE)",
                template, y);
        deny(jia, x);

        position(master(), jia).andExpect(status().isOk());

        assertThat(grants(jia)).contains(y).doesNotContain(x);
        assertThat(explicitDenies(jia)).isEqualTo(1L);
    }

    // ---------- 481-R2 存岗位映射 ----------

    /** 最高权限新建岗位映射、再把映射改到含须审批码的模板：都 200，在岗员工当场按新模板生效；普通员工仍 403。改前最高权限 403 PLATFORM_ADMIN_REQUIRED：第一处状态断言红。 */
    @Test
    void masterSavesPositionMappingsAndHoldersFollowAtOnce() throws Exception {
        String plain = "tpl_mdg_plain_" + s;
        template(plain, "finance.reconciliation.view");
        String newPost = "mdg_new_post_" + s;
        String body = "\"position_code\":\"" + newPost + "\",\"staff_level_id\":\"" + LEVEL + "\",\"role_id\":\"" + role + "\",\"template_id\":\"";
        String id = JsonPath.read(send(master(), post("/api/v1/access/position-role-templates"), body + plain + "\"")
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString(), "$.data.id");
        send(adminRequest, put("/api/v1/access/users/" + jia + "/position"),
                "\"position_code\":\"" + newPost + "\",\"staff_level_id\":\"" + LEVEL + "\"").andExpect(status().isOk());
        assertThat(grants(jia)).doesNotContain(x);

        send(master(), put("/api/v1/access/position-role-templates/" + id), body + template + "\"").andExpect(status().isOk());

        assertThat(grants(jia)).contains(x);
        assertThat(holds(jia)).isZero();
        send(staffs.staff("usr_mdg_assigner_" + s, "staff", p1, null, "access.role.assign", DAILY),
                put("/api/v1/access/position-role-templates/" + id), body + plain + "\"")
                .andExpect(status().isForbidden()).andExpect(jsonPath("$.detail_code").value("PLATFORM_ADMIN_REQUIRED"));
    }

    // ---------- 481-R3 解除须审批码的显式拒绝 ----------

    /** 平台管理员解除照旧 403；最高权限解除当场生效、留一条已生效的解除记录、无复核单；之后平台管理员重存映射不重新挂起。改前最高权限 403：状态断言红。 */
    @Test
    void masterRemovesApprovalCodeDenyAtOnceAndLaterAdminResaveKeepsIt() throws Exception {
        deny(jia, x);
        position(adminRequest, jia).andExpect(status().isOk());
        assertThat(requests(jia)).as("有显式拒绝的码不挂起、不开单").isEmpty();
        removeDeny(adminRequest, jia, x).andExpect(status().isForbidden()).andExpect(jsonPath("$.detail_code").value("GRANT_REQUIRES_APPROVAL"));

        removeDeny(master(), jia, x).andExpect(status().isOk());

        assertThat(grants(jia)).contains(x);
        assertThat(explicitDenies(jia)).isZero();
        assertThat(requests(jia)).containsExactly("user_permission_deny_removal|applied|无单号|" + x + "|" + SessionIssuer.MASTER_USER_ID);
        assertThat(reviews(jia)).isZero();

        saveMapping(adminRequest, template).andExpect(status().isOk());
        assertThat(grants(jia)).contains(x);
        assertThat(requests(jia)).hasSize(1);
    }

    // ---------- 481-R4 改所属范围 ----------

    /** 最高权限把员工从甲项目调到乙项目：单子直接已生效、没有复核单；旧的直接装配角色失效，新岗位的须审批码当场生效，显式拒绝保留。平台管理员照旧待审。改前待审：status 断言红。 */
    @Test
    void masterScopeChangeTakesEffectAtOnceWhileAdminStillWaits() throws Exception {
        String extra = "role_mdg_extra_" + s;
        role(extra, null, "finance.reconciliation.view");
        jdbc.update("INSERT INTO user_roles (user_id, role_id) VALUES (?, ?)", jia, extra);
        deny(jia, y);
        String scope = "\"organization_id\":\"" + p2 + "\",\"position_code\":\"" + post + "\",\"staff_level_id\":\"" + LEVEL + "\",\"reason\":\"调到乙综合体\"";

        send(master(), put("/api/v1/access/users/" + jia + "/scope"), scope).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value("applied"));

        assertThat(grants(jia)).contains(x, DAILY).doesNotContain("finance.reconciliation.view");
        assertThat(jdbc.queryForObject("SELECT organization_id FROM access_users WHERE id = ?", String.class, jia)).isEqualTo(p2);
        assertThat(explicitDenies(jia)).isEqualTo(1L);
        assertThat(requests(jia)).hasSize(1).allMatch(line -> line.startsWith("user_scope_change|applied|无单号|"));
        assertThat(reviews(jia)).isZero();

        send(adminRequest, put("/api/v1/access/users/" + yi + "/scope"), scope).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value("pending"));
        assertThat(openReviews(yi)).isEqualTo(1L);
        assertThat(grants(yi)).doesNotContain(x);
    }

    // ---------- 481-R5 发起授权申请 ----------

    /** 最高权限发起七类授权申请：提交即已生效、没有复核单，授予当场可用。改前都是待审：status 断言红。 */
    @ParameterizedTest
    @ValueSource(strings = {"user_role", "user_position", "temporary_permission", "user_permission_grant", "user_permission_deny_removal",
            "position_high_risk_release", "role_project_reapproval"})
    void masterGrantRequestTakesEffectOnSubmit(String type) throws Exception {
        String high = "role_mdg_high_" + s;
        role(high, null, x);
        String viewer = viewerRole(null, p1, p2);
        String fields = switch (type) {
            case "user_role" -> "\"role_id\":\"" + high + "\"";
            case "user_position" -> "\"position_code\":\"" + post + "\",\"staff_level_id\":\"" + LEVEL + "\"";
            case "temporary_permission" -> codes(x) + ",\"expires_at\":\"2099-01-01T00:00:00Z\"";
            case "role_project_reapproval" -> "\"role_id\":\"" + viewer + "\"";
            default -> codes(x);
        };
        switch (type) {
            case "user_permission_deny_removal" -> {
                jdbc.update("INSERT INTO user_roles (user_id, role_id) VALUES (?, ?)", yi, high);
                deny(yi, x);
            }
            case "position_high_risk_release" -> {
                position(adminRequest, yi).andExpect(status().isOk());
                rejectPending(yi);
            }
            case "role_project_reapproval" -> {
                jdbc.update("INSERT INTO user_roles (user_id, role_id) VALUES (?, ?)", yi, viewer);
                hold(yi, viewer, p2);
            }
            default -> { }
        }
        String key = key();

        String id = JsonPath.read(mockMvc.perform(post("/api/v1/access/grant-requests").with(master()).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"idempotency_key\":\"" + key + "\",\"request_type\":\"" + type + "\",\"target_user_id\":\"" + yi + "\"," + fields
                                + ",\"reason\":\"最高权限本人直接授出\"}"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.status").value("applied"))
                .andReturn().getResponse().getContentAsString(), "$.data.id");

        assertThat(jdbc.queryForMap("SELECT status, review_id, decided_by FROM access_grant_requests WHERE id = ?", id))
                .containsEntry("status", "applied").containsEntry("review_id", null).containsEntry("decided_by", SessionIssuer.MASTER_USER_ID);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM supervisor_review_decisions WHERE object_id = ?", Integer.class, id)).isZero();
        assertThat(jdbc.queryForObject("SELECT metadata->>'review_id' FROM audit_events WHERE event_name = 'access.grant_request.applied'"
                + " AND idempotency_key = ?", String.class, key)).isEmpty();
        if ("role_project_reapproval".equals(type)) {
            String target = resident(p2);
            canSee(yi, target, true);
        } else {
            assertThat(grants(yi)).contains(x);
        }
    }

    /**
     * 平台管理员定岗后释放单还在待审（挂起的常态）：平台管理员照旧不能重复提，最高权限本人提交即生效，旧单留着；审批人随后驳回旧单、平台管理员原样重存映射，
     * 都不重新挂起。改前最高权限 400「已有待审的释放申请」：第二处状态断言红。
     */
    @Test
    void masterReleasesAHoldWhoseReviewIsStillPendingAndRejectingTheOldReviewKeepsIt() throws Exception {
        position(adminRequest, yi).andExpect(status().isOk());
        assertThat(grants(yi)).doesNotContain(x);
        String release = "\"request_type\":\"position_high_risk_release\",\"target_user_id\":\"" + yi + "\"," + codes(x) + ",\"reason\":\"马上放行\"";
        send(adminRequest, post("/api/v1/access/grant-requests"), release).andExpect(status().isBadRequest());

        send(master(), post("/api/v1/access/grant-requests"), release).andExpect(status().isOk()).andExpect(jsonPath("$.data.status").value("applied"));

        assertThat(grants(yi)).contains(x);
        assertThat(openReviews(yi)).isEqualTo(1L);
        rejectPending(yi);
        assertThat(grants(yi)).contains(x);
        saveMapping(adminRequest, template).andExpect(status().isOk());
        assertThat(grants(yi)).contains(x);
        assertThat(holds(yi)).isZero();
    }

    /** 反向：平台管理员发起照旧待审、有复核单（改前改后都绿）。 */
    @Test
    void adminGrantRequestStillWaitsForApproval() throws Exception {
        String high = "role_mdg_high_" + s;
        role(high, null, x);

        send(adminRequest, post("/api/v1/access/grant-requests"), "\"request_type\":\"user_role\",\"target_user_id\":\"" + yi + "\",\"role_id\":\"" + high
                + "\",\"reason\":\"平台管理员发起\"").andExpect(status().isOk()).andExpect(jsonPath("$.data.status").value("pending"));

        assertThat(openReviews(yi)).isEqualTo(1L);
        assertThat(grants(yi)).doesNotContain(x);
    }

    // ---------- 481-R6 可跨项目角色加减项目 ----------

    /** 最高权限加乙项目：两名持有人当场能看乙项目账号，不写待重新审批；再减乙项目：当场看不到，无复核单、无待审标记，留痕单号写空。改前加项目后仍 403：可见断言红。 */
    @Test
    void masterProjectTicksApplyToEveryHolderAtOnce() throws Exception {
        String viewer = viewerRole(null, p1);
        holder(jia, viewer);
        holder(yi, viewer);
        String resident = resident(p2);

        ticks(master(), viewer, "\"add_viewable_project_ids\":[\"" + p2 + "\"]").andExpect(status().isOk());
        canSee(jia, resident, true);
        canSee(yi, resident, true);
        assertThat(projectHolds(viewer)).isZero();

        String key = key();
        mockMvc.perform(put("/api/v1/access/roles/" + viewer + "/viewable-projects").with(master()).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"idempotency_key\":\"" + key + "\",\"remove_viewable_project_ids\":[\"" + p2 + "\"]}"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.pending_removal_ids").isEmpty());
        canSee(jia, resident, false);
        canSee(yi, resident, false);
        assertThat(tickedProjects(viewer)).containsExactly(p1);
        assertThat(roleReviews(viewer)).isZero();
        assertThat(jdbc.queryForObject("SELECT metadata->>'removal_review_id' FROM audit_events WHERE event_name = 'role.viewable_projects.changed'"
                + " AND idempotency_key = ?", String.class, key)).isEmpty();
        assertThat(jdbc.queryForMap("SELECT permission_code, metadata->>'review_id' AS review_id, metadata->'removed_viewable_ids'->>0 AS removed"
                + " FROM audit_events WHERE event_name = 'role.viewable_projects.reduced' AND business_id = ?", viewer))
                .containsEntry("permission_code", "access.role.manage").containsEntry("review_id", "").containsEntry("removed", p2);
    }

    /** 最高权限勾上、去掉「全部项目」：都当场生效。改前加上后持有人仍看不到丙项目：可见断言红。 */
    @Test
    void masterTogglesAllProjectsAtOnce() throws Exception {
        String viewer = viewerRole(null, p1);
        holder(jia, viewer);
        String resident = resident(p3);

        ticks(master(), viewer, "\"add_view_all_projects\":true").andExpect(status().isOk());
        canSee(jia, resident, true);
        ticks(master(), viewer, "\"remove_view_all_projects\":true").andExpect(status().isOk());
        canSee(jia, resident, false);
        assertThat(roleReviews(viewer)).isZero();
        assertThat(jdbc.queryForMap("SELECT view_all_projects, view_all_removal_review_id FROM roles WHERE id = ?", viewer))
                .containsEntry("view_all_projects", false).containsEntry("view_all_removal_review_id", null);
    }

    /** 项目管理员先提交「减乙、减丙」待审，最高权限再减乙：乙当场减掉；审批人随后批准旧单只减丙、不报错。改前最高权限 409 INVALID_STATE：状态断言红。 */
    @Test
    void masterRemovesAProjectAlreadyPendingInSomeoneElsesReview() throws Exception {
        String viewer = viewerRole(p1, p1, p2, p3);
        holder(jia, viewer);
        String manager = "usr_mdg_manager_" + s;
        RequestPostProcessor managerRequest = staffs.staff(manager, "staff", p1, null, "access.role.manage");
        superior(manager);
        ticks(managerRequest, viewer, "\"remove_viewable_project_ids\":[\"" + p2 + "\",\"" + p3 + "\"]").andExpect(status().isOk());
        String review = jdbc.queryForObject("SELECT removal_review_id FROM role_viewable_projects WHERE role_id = ? AND viewable_id = ?",
                String.class, viewer, p2);
        ticks(managerRequest, viewer, "\"remove_viewable_project_ids\":[\"" + p2 + "\"]")
                .andExpect(status().isConflict()).andExpect(jsonPath("$.detail_code").value("INVALID_STATE"));

        ticks(master(), viewer, "\"remove_viewable_project_ids\":[\"" + p2 + "\"]").andExpect(status().isOk());
        assertThat(tickedProjects(viewer)).containsExactly(p1, p3);

        send(bossRequest, post("/api/v1/platform/supervisor-review/" + review + "/approve"),
                "\"evidence_attachment_ids\":[],\"decision\":\"approved\",\"comment\":\"同意减少\"").andExpect(status().isOk());
        assertThat(tickedProjects(viewer)).containsExactly(p1);
    }

    /** 角色原来一条没勾，最高权限第一次勾上乙：持有人从此只看得到乙、看不到本人所在项目（PGM:659）；再勾上本人项目后两个都看得到。改前乙仍待重新审批：可见断言红。 */
    @Test
    void masterFirstTickSwitchesHoldersToTheTickedProjectsOnly() throws Exception {
        String viewer = viewerRole(null);
        holder(jia, viewer);
        String own = resident(p1);
        String other = resident(p2);
        canSee(jia, own, true);

        ticks(master(), viewer, "\"add_viewable_project_ids\":[\"" + p2 + "\"]").andExpect(status().isOk());
        canSee(jia, other, true);
        canSee(jia, own, false);
        ticks(master(), viewer, "\"add_viewable_project_ids\":[\"" + p1 + "\"]").andExpect(status().isOk());
        canSee(jia, other, true);
        canSee(jia, own, true);
    }

    /** 平台管理员先加的丙还没重新审批完（反向：照旧写待重新审批），最高权限再加乙：持有人看得到乙、丙仍看不到。改前乙也要重新审批：可见断言红。 */
    @Test
    void masterTickDoesNotClearOthersUnfinishedReapproval() throws Exception {
        String viewer = viewerRole(null, p1);
        holder(jia, viewer);
        ticks(adminRequest, viewer, "\"add_viewable_project_ids\":[\"" + p3 + "\"]").andExpect(status().isOk());
        assertThat(projectHolds(viewer)).isEqualTo(1L);

        ticks(master(), viewer, "\"add_viewable_project_ids\":[\"" + p2 + "\"]").andExpect(status().isOk());
        canSee(jia, resident(p2), true);
        canSee(jia, resident(p3), false);
        assertThat(projectHolds(viewer)).isEqualTo(1L);
    }

    // ---------- 夹具 ----------

    /** 平台管理员给甲、乙定岗（须审批码照旧挂起待审），审批人驳回乙的那张。 */
    private void heldJiaRejectedYi() throws Exception {
        position(adminRequest, jia).andExpect(status().isOk());
        position(adminRequest, yi).andExpect(status().isOk());
        for (String user : List.of(jia, yi)) {
            assertThat(grants(user)).as("平台管理员定岗照旧挂起").contains(DAILY).doesNotContain(x);
            assertThat(openReviews(user)).isEqualTo(1L);
        }
        rejectPending(yi);
    }

    private void rejectPending(String user) throws Exception {
        String id = jdbc.queryForObject("SELECT id FROM access_grant_requests WHERE target_user_id = ? AND status = 'pending'", String.class, user);
        send(bossRequest, post("/api/v1/access/grant-requests/" + id + "/review"),
                "\"evidence_attachment_ids\":[],\"decision\":\"reject\",\"comment\":\"不同意\"")
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.status").value("rejected"));
    }

    private void superior(String user) {
        jdbc.update("INSERT INTO org_hierarchy (user_id, superior_id, line_code, updated_by) VALUES (?, ?, 'main', ?)", user, boss, admin);
    }

    private void role(String id, String organization, String code) {
        jdbc.update("INSERT INTO roles (id, role_name, description, data_scope, status, created_at, organization_id)"
                + " VALUES (?, ?, '最高权限直授回归', 'project', 'active', now(), ?)", id, "最高权限直授角色" + System.nanoTime(), organization);
        jdbc.update("INSERT INTO role_permissions (role_id, permission_code) VALUES (?, ?)", id, code);
    }

    /** 只含「查看员工账号」的角色，勾上所列项目（一个不列＝一条没勾）。 */
    private String viewerRole(String organization, String... projects) {
        String id = "role_mdg_viewer_" + s;
        role(id, organization, "access.user.view");
        for (String project : projects) {
            jdbc.update("INSERT INTO role_viewable_projects (role_id, viewable_id) VALUES (?, ?)", id, project);
        }
        return id;
    }

    private void template(String id, String... codes) {
        jdbc.update("INSERT INTO permission_templates(id,template_name,template_code,updated_at) VALUES(?,?,?,now())", id, "最高权限直授岗位模板" + System.nanoTime(), id);
        for (String code : codes) {
            jdbc.update("INSERT INTO permission_template_items (template_id, permission_code, effect, data_scope, sensitive)"
                    + " VALUES (?, ?, 'grant', 'project', FALSE)", id, code);
        }
    }

    private void mapping(String id, String positionCode, String level, String roleId, String templateId) {
        jdbc.update("INSERT INTO position_role_templates (id, position_code, staff_level_id, role_id, template_id, organization_id,"
                + " status, created_by, created_at, updated_at) VALUES (?, ?, ?, ?, ?, NULL, 'active', 'seed', now(), now())",
                id, positionCode, level, roleId, templateId);
    }

    private void deny(String user, String code) {
        jdbc.update("INSERT INTO user_permission_overrides (user_id, permission_code, effect, reason, created_by, created_at)"
                + " VALUES (?, ?, 'deny', '停用该权限', ?, now())", user, code, admin);
    }

    private void hold(String user, String roleId, String project) {
        jdbc.update("INSERT INTO role_viewable_project_holds (user_id, role_id, viewable_id) VALUES (?, ?, ?)", user, roleId, project);
    }

    private void holder(String user, String roleId) {
        jdbc.update("INSERT INTO user_roles (user_id, role_id) VALUES (?, ?)", user, roleId);
    }

    /** 某项目里的一个普通账号，用来看持有人够不够得着这个项目。 */
    private String resident(String project) {
        String id = "usr_mdg_res_" + System.nanoTime();
        staffs.staff(id, "staff", project, null);
        return id;
    }

    private void canSee(String user, String target, boolean visible) throws Exception {
        mockMvc.perform(get("/api/v1/access/users/" + target + "/effective-permissions").with(staffs.staff(user, "staff", p1, null)))
                .andExpect(visible ? status().isOk() : status().isForbidden());
    }

    private List<String> grants(String user) throws Exception {
        return JsonPath.read(mockMvc.perform(get("/api/v1/access/users/" + user + "/effective-permissions").with(master()))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString(), "$.data.grants");
    }

    private long holds(String user) {
        return jdbc.queryForObject("SELECT count(*) FROM user_permission_overrides WHERE user_id = ? AND origin = 'position_hold'", Long.class, user);
    }

    private long explicitDenies(String user) {
        return jdbc.queryForObject("SELECT count(*) FROM user_permission_overrides WHERE user_id = ? AND effect = 'deny' AND origin = 'explicit'",
                Long.class, user);
    }

    private List<String> requests(String user) {
        return jdbc.queryForList("SELECT request_type || '|' || status || '|' || coalesce(review_id, '无单号') || '|' || permission_codes || '|'"
                + " || coalesce(decided_by, '') FROM access_grant_requests WHERE target_user_id = ? ORDER BY created_at", String.class, user);
    }

    private long reviews(String user) {
        return jdbc.queryForObject("SELECT count(*) FROM supervisor_review_decisions WHERE object_id IN"
                + " (SELECT id FROM access_grant_requests WHERE target_user_id = ?)", Long.class, user);
    }

    private long openReviews(String user) {
        return jdbc.queryForObject("SELECT count(*) FROM supervisor_review_decisions WHERE review_status = 'pending_review' AND object_id IN"
                + " (SELECT id FROM access_grant_requests WHERE target_user_id = ?)", Long.class, user);
    }

    private long roleReviews(String roleId) {
        return jdbc.queryForObject("SELECT count(*) FROM supervisor_review_decisions WHERE object_id = ?", Long.class, roleId);
    }

    private long projectHolds(String roleId) {
        return jdbc.queryForObject("SELECT count(*) FROM role_viewable_project_holds WHERE role_id = ?", Long.class, roleId);
    }

    private List<String> tickedProjects(String roleId) {
        return jdbc.queryForList("SELECT viewable_id FROM role_viewable_projects WHERE role_id = ? ORDER BY viewable_id", String.class, roleId);
    }

    private ResultActions position(RequestPostProcessor who, String user) throws Exception {
        return send(who, put("/api/v1/access/users/" + user + "/position"), "\"position_code\":\"" + post + "\",\"staff_level_id\":\"" + LEVEL + "\"");
    }

    private ResultActions saveMapping(RequestPostProcessor who, String templateId) throws Exception {
        return send(who, put("/api/v1/access/position-role-templates/" + mapping), "\"position_code\":\"" + post + "\",\"staff_level_id\":\"" + LEVEL
                + "\",\"role_id\":\"" + role + "\",\"template_id\":\"" + templateId + "\"");
    }

    private ResultActions editTemplate(RequestPostProcessor who, String name, String... codes) throws Exception {
        return send(who, put("/api/v1/access/permission-templates/" + template), "\"template_name\":\"" + name + "\",\"template_type\":\"base\"," + codes(codes));
    }

    private ResultActions removeDeny(RequestPostProcessor who, String user, String code) throws Exception {
        return send(who, post("/api/v1/access/users/" + user + "/permission-overrides/remove"), "\"effect\":\"deny\"," + codes(code) + ",\"reason\":\"恢复该权限\"");
    }

    private ResultActions ticks(RequestPostProcessor who, String roleId, String fields) throws Exception {
        return send(who, put("/api/v1/access/roles/" + roleId + "/viewable-projects"), fields);
    }

    private ResultActions send(RequestPostProcessor who, MockHttpServletRequestBuilder request, String fields) throws Exception {
        return mockMvc.perform(request.with(who).contentType(MediaType.APPLICATION_JSON)
                .content("{\"idempotency_key\":\"" + key() + "\"," + fields + "}"));
    }

    private static String codes(String... codes) {
        return Arrays.stream(codes).map(code -> "\"" + code + "\"").collect(Collectors.joining(",", "\"permission_codes\":[", "]"));
    }

    private static String key() {
        return "mdg-" + UUID.randomUUID();
    }

    /** 最高权限本人（保留超管账号，组织 platform-company、无商户），经后台 Web 终端。 */
    private static RequestPostProcessor master() {
        AccessActor actor = new AccessActor(SessionIssuer.MASTER_USER_ID, SessionIssuer.MASTER_USERNAME,
                SessionIssuer.MASTER_ACCOUNT_TYPE, "platform-company", null, "active");
        return request -> {
            request.addHeader("X-Terminal-Type", "web");
            return authentication(new UsernamePasswordAuthenticationToken(actor, null,
                    List.of(new SimpleGrantedAuthority("ROLE_P0_STAFF")))).postProcessRequest(request);
        };
    }
}
