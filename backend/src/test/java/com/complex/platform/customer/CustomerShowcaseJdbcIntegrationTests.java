package com.complex.platform.customer;

// 文件版本：V0.04

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.hasItem;
import static org.hamcrest.Matchers.nullValue;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.authentication;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.complex.platform.access.AccessActor;
import com.complex.platform.auth.SessionIssuer;
import com.complex.platform.bar.BarPayrollRequests;
import com.complex.platform.common.crypto.PiiCipher;
import com.complex.platform.support.CustomerTicketPaymentFixture;
import com.complex.platform.support.StaffRequestFixture;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.jayway.jsonpath.JsonPath;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.util.LinkedHashMap;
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
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.RequestPostProcessor;
import org.springframework.transaction.annotation.Transactional;

/**
 * ROOT-03 clients-R9 客人端只读展示（BSM 第 857 行「查看综合体介绍、营业时间、活动公告、票务入口」；第 858 行「购票前须以门票守则的形式向客人告知
 * 该票的规则，包括能否退款、有效期、年龄限制与可使用范围……订卡时在订卡规则中写明」；第 860 行「订台页面须写明该卡座适用的最低消费金额与服务费比例」；
 * 第 878 行「展示可预定项目和场次」；第 879 行「展示酒吧规则和赠饮权益」）与第十三批裁决第 5 条（首页综合体介绍与活动公告「运营编辑后走审批，批准才对
 * 客人展示」）。客人端与后台请求一律按前端真实形状（蛇形键）。
 */
@SpringBootTest(properties = {
        "spring.datasource.url=${SETTLE_TEST_DB_URL:jdbc:postgresql://127.0.0.1:5432/complex_test}",
        "spring.datasource.username=complex",
        "spring.datasource.password=${COMPLEX_DATABASE_PASSWORD:complex_dev_pwd}"
})
@AutoConfigureMockMvc
@Transactional
class CustomerShowcaseJdbcIntegrationTests {

    @Autowired private MockMvc mockMvc;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private ObjectMapper json;
    @Autowired private CustomerRepository customers;
    @Autowired private PiiCipher piiCipher;

    private CustomerTicketPaymentFixture f;
    private StaffRequestFixture staffs;

    @BeforeEach
    void seed() {
        f = new CustomerTicketPaymentFixture(mockMvc, jdbc, json, customers, 0L);
        staffs = new StaffRequestFixture(jdbc);
    }

    @Test
    void projectsListsVenueBusinessHours() throws Exception {
        String venue = "space_show_" + f.suffix;
        jdbc.update("INSERT INTO spaces (id, project_id, space_name, space_type, status, created_at, updated_at)"
                + " VALUES (?, ?, '主场馆', 'venue', 'active', now(), now())", venue, f.projectId);
        jdbc.update("INSERT INTO venue_business_hours (id, venue_id, day_of_week, open_time, close_time, is_draft) VALUES (?, ?, 5, ?, ?, FALSE)",
                "vbh_show_" + f.suffix, venue, LocalTime.of(20, 0), LocalTime.of(2, 0));
        String project = "$.data[?(@.project_id == '" + f.projectId + "')]";
        anonymous("/api/v1/customer/projects").andExpect(status().isOk())
                .andExpect(jsonPath(project + ".project_name").value(contains("支付组测试综合体")))
                .andExpect(jsonPath(project + ".business_hours[0].venue_name").value(contains("主场馆")))
                .andExpect(jsonPath(project + ".business_hours[0].day_of_week").value(contains(5)))
                .andExpect(jsonPath(project + ".business_hours[0].open_time").value(contains("20:00")))
                .andExpect(jsonPath(project + ".business_hours[0].close_time").value(contains("02:00")))
                .andExpect(jsonPath(project + ".intro").value(contains(nullValue())));
    }

    @Test
    void homeContentShownOnlyAfterApproval() throws Exception {
        String project = "$.data[?(@.project_id == '" + f.projectId + "')]";
        anonymous("/api/v1/customer/projects").andExpect(status().isOk()).andExpect(jsonPath(project + ".intro").value(contains(nullValue())));
        String editorId = "usr_show_ed_" + f.suffix;
        String supervisorId = "usr_show_sup_" + f.suffix;
        RequestPostProcessor editor = staffs.staff(editorId, "staff", f.projectId, null, "customer.home_content.manage");
        RequestPostProcessor supervisor = staffs.staff(supervisorId, "staff", f.projectId, null,
                "governance.supervisor_review.view", "governance.supervisor_review.approve", "governance.supervisor_review.manage");
        // 一级上级＝编辑人的直接上级（组织层级）。
        jdbc.update("INSERT INTO org_hierarchy (user_id, superior_id) VALUES (?, ?)", editorId, supervisorId);
        Map<String, Object> body = Map.of("intro", "城市娱乐综合体，含酒吧与游乐。", "announcement", "本周六晚有乐队演出。");
        String blocked = publish(editor, body).andExpect(status().isConflict())
                .andExpect(jsonPath("$.detail_code").value("ADMISSION_BLOCKED")).andReturn().getResponse().getContentAsString();
        anonymous("/api/v1/customer/projects").andExpect(jsonPath(project + ".intro").value(contains(nullValue())));
        List<String> pending = jdbc.queryForList("SELECT review_id FROM supervisor_review_decisions WHERE action_type = 'customer.home_content.publish'"
                + " AND object_id = ? AND review_status = 'pending_review'", String.class, f.projectId).stream().filter(blocked::contains).toList();
        assertThat(pending).hasSize(1);
        // 第 430 条 430-R1（第十八批裁决 100）：编辑人有员工档案，待审稿带回提交人档案姓名，页面写「姓名（账号）」。
        String editorName = "首页编辑" + System.nanoTime() % 1_000_000;
        jdbc.update("INSERT INTO staff_profiles(id,project_id,user_id,name,registration_status,status,created_at,updated_at)"
                + " VALUES(?,?,?,?,'approved','active',now(),now())", "sp_show_ed_" + f.suffix, f.projectId, editorId, piiCipher.encrypt(editorName));
        // 第 414 条：编辑人在场地营业时间页查询，只有待审原文、从未发布——没有发布时间，后台据此显示「尚未发布」。
        mockMvc.perform(get("/api/v1/home-contents/" + f.projectId).with(editor)).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.published_at").value(nullValue()))
                .andExpect(jsonPath("$.data.intro").value(nullValue()))
                .andExpect(jsonPath("$.data.draft_intro").value("城市娱乐综合体，含酒吧与游乐。"))
                // 第 430 条 430-R1（推出项 §1 第 2、4 处）：写明提交人与这次送审到了哪一步——刚被拦下，待审批。
                .andExpect(jsonPath("$.data.draft_submitted_by_name").value(editorName))
                .andExpect(jsonPath("$.data.draft_review_status").value("pending_review"));
        // 裁决第 5 条「运营编辑后走审批」：审批人审批前能读到这次要发布的原文（不是盲批）。
        mockMvc.perform(get("/api/v1/home-contents/" + f.projectId).with(supervisor)).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.draft_intro").value("城市娱乐综合体，含酒吧与游乐。"))
                .andExpect(jsonPath("$.data.draft_announcement").value("本周六晚有乐队演出。"))
                .andExpect(jsonPath("$.data.intro").value(nullValue()));
        // 复核单在独立事务里建立并提交（AdmissionGuard XM-M002-J），看不到本例事务里才补的组织层级：按「层级补齐后重生成」的真实接口补出审批链，
        // 再由一级上级经真实审批接口批准。
        mockMvc.perform(post("/api/v1/platform/supervisor-review/" + pending.get(0) + "/chain/regenerate").with(supervisor))
                .andExpect(status().isOk());
        mockMvc.perform(post("/api/v1/platform/supervisor-review/" + pending.get(0) + "/approve").with(supervisor)
                        .contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsString(Map.of(
                                "idempotency_key", "show-approve-" + f.suffix, "decision", "approved", "comment", "内容已核"))))
                .andExpect(status().isOk());
        // 第 430 条 430-R1（M724-F16「批准只能被「被拦下的那次提交的同样内容」用掉」）：编辑人回来查询时后台把待审原文填回输入框，
        // 原样提交即用掉批准——这里就用 GET 读回的 draft_intro、draft_announcement 提交。
        String page = mockMvc.perform(get("/api/v1/home-contents/" + f.projectId).with(editor)).andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString(java.nio.charset.StandardCharsets.UTF_8);
        String draftIntro = com.jayway.jsonpath.JsonPath.read(page, "$.data.draft_intro");
        String draftAnnouncement = com.jayway.jsonpath.JsonPath.read(page, "$.data.draft_announcement");
        String reviewStatus = com.jayway.jsonpath.JsonPath.read(page, "$.data.draft_review_status");
        assertThat(reviewStatus).isEqualTo("approved");
        publish(editor, Map.of("intro", draftIntro, "announcement", draftAnnouncement)).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.intro").value("城市娱乐综合体，含酒吧与游乐。"));
        anonymous("/api/v1/customer/projects").andExpect(status().isOk())
                .andExpect(jsonPath(project + ".intro").value(contains("城市娱乐综合体，含酒吧与游乐。")))
                .andExpect(jsonPath(project + ".announcement").value(contains("本周六晚有乐队演出。")));
        // 第 430 条 430-R1：批准已被用掉，原样再交是新的一次送审——已放行的那张批准单不再算，显示待审批。
        publish(editor, body).andExpect(status().isConflict()).andExpect(jsonPath("$.detail_code").value("ADMISSION_BLOCKED"));
        mockMvc.perform(get("/api/v1/home-contents/" + f.projectId).with(editor)).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.draft_review_status").value("pending_review"));
        // 内容改了再提交：仍被拦下送审，客人端仍是已批准的那份。
        publish(editor, Map.of("intro", "城市娱乐综合体（新版介绍）。", "announcement", "")).andExpect(status().isConflict())
                .andExpect(jsonPath("$.detail_code").value("ADMISSION_BLOCKED"));
        anonymous("/api/v1/customer/projects").andExpect(jsonPath(project + ".intro").value(contains("城市娱乐综合体，含酒吧与游乐。")));
        mockMvc.perform(get("/api/v1/home-contents/" + f.projectId).with(editor)).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.draft_intro").value("城市娱乐综合体（新版介绍）。"))
                .andExpect(jsonPath("$.data.draft_review_status").value("pending_review"));
    }

    /**
     * 第十八批 CW 段第 430 条 430-R1（推出项 §1 第 2 处；PGM:528「驳回则整单退回起草人」）：被驳回的送审，编辑人查询时看到「已驳回」与驳回意见；
     * 进度只认与当前待审稿内容对上（同提交人、同内容摘要、尚未放行）的复核单，同一内容重复送审时已批准优先于待审批、待审批优先于已驳回。
     */
    @Test
    void homeContentRejectionShownToEditorWithComment() throws Exception {
        String editorId = "usr_show_ed_" + f.suffix;
        String supervisorId = "usr_show_sup_" + f.suffix;
        RequestPostProcessor editor = staffs.staff(editorId, "staff", f.projectId, null, "customer.home_content.manage");
        RequestPostProcessor supervisor = staffs.staff(supervisorId, "staff", f.projectId, null,
                "governance.supervisor_review.view", "governance.supervisor_review.approve", "governance.supervisor_review.manage");
        jdbc.update("INSERT INTO org_hierarchy (user_id, superior_id) VALUES (?, ?)", editorId, supervisorId);
        Map<String, Object> body = Map.of("intro", "城市娱乐综合体，含酒吧与游乐。", "announcement", "本周六晚有乐队演出。");
        String first = blockedReview(editor, body);
        decide(supervisor, first, "rejected", "公告措辞要改，请重写");
        homeContent(editor).andExpect(jsonPath("$.data.draft_review_status").value("rejected"))
                .andExpect(jsonPath("$.data.draft_review_comment").value("公告措辞要改，请重写"))
                .andExpect(jsonPath("$.data.draft_intro").value("城市娱乐综合体，含酒吧与游乐。"));
        // 待审稿内容与那次送审对不上：不显示那次的进度。
        jdbc.update("UPDATE customer_home_content_drafts SET intro = ? WHERE project_id = ?", "城市娱乐综合体（另一版）。", f.projectId);
        homeContent(editor).andExpect(jsonPath("$.data.draft_intro").value("城市娱乐综合体（另一版）。"))
                .andExpect(jsonPath("$.data.draft_review_status").value(nullValue()));
        // 原文再交：新的一次送审待审批，不带上次的驳回意见。
        String second = blockedReview(editor, body);
        homeContent(editor).andExpect(jsonPath("$.data.draft_review_status").value("pending_review"))
                .andExpect(jsonPath("$.data.draft_review_comment").value(nullValue()));
        // 第 566 条（PGM:303「同一个操作被重复提交，系统只认一次」）：待审期间原样再点「提交发布」，返回同一张待审单，不另建。
        assertThat(blockedReview(editor, body)).isEqualTo(second);
        assertThat(count("SELECT count(*) FROM supervisor_review_decisions WHERE action_type = 'customer.home_content.publish'"
                + " AND object_id = ? AND review_status = 'pending_review'", f.projectId)).isEqualTo(1);
        // 同一内容另有一张较晚的待审单（照第 566 条之前的样子 SQL 复制）；批准前一张：已批准优先于待审批（设计 H-02），有已批准未放行的就能用掉。
        copyReview(second);
        decide(supervisor, second, "approved", "内容已核");
        homeContent(editor).andExpect(jsonPath("$.data.draft_review_status").value("approved"))
                .andExpect(jsonPath("$.data.draft_review_comment").value(nullValue()));
    }

    /**
     * 第 559 条（规矩 3：12-01「它是可以做所有操作的……他不需要任何人批准，可以直接操作」；BSM:576/577）：最高权限本人提交首页内容直接发布，
     * 不建复核单，客人端立即可见、待审稿删掉；同一提交编号再发返回第一次的结果，不再发布。修复前 409 ADMISSION_BLOCKED。
     */
    @Test
    void masterPublishesHomeContentWithoutReview() throws Exception {
        String project = "$.data[?(@.project_id == '" + f.projectId + "')]";
        Map<String, Object> body = Map.of("intro", "最高权限直接发布的介绍。", "announcement", "最高权限直接发布的公告。",
                "idempotency_key", "show-master-" + UUID.randomUUID());
        publish(master(), body).andExpect(status().isOk()).andExpect(jsonPath("$.data.intro").value("最高权限直接发布的介绍。"));
        anonymous("/api/v1/customer/projects").andExpect(jsonPath(project + ".intro").value(contains("最高权限直接发布的介绍。")));
        assertThat(count("SELECT count(*) FROM supervisor_review_decisions WHERE initiated_by = ? AND object_id = ?",
                SessionIssuer.MASTER_USER_ID, f.projectId)).isZero();
        assertThat(count("SELECT count(*) FROM customer_home_content_drafts WHERE project_id = ?", f.projectId)).isZero();
        assertThat(publishedEvents()).isEqualTo(1);
        publish(master(), body).andExpect(status().isOk()).andExpect(jsonPath("$.replayed").value(true));
        assertThat(publishedEvents()).isEqualTo(1);
    }

    /**
     * 第 557 条（rules-decided 第 2 条「所有的审批当然是遵从这个审批版本对应的那个时间的呀」；第十三批裁决第 5 条「运营编辑后走审批，批准才对客人展示」）：
     * 审批人按复核单号看到这张单被拦下时那一版；同综合体之后另交过不同内容的（新稿待审、新稿已发布、最高权限直接发布），旧单写明之后已另交新稿。
     * 单号不是该综合体的首页内容送审的 404。修复前不认单号，显示槽位里的最新稿。
     */
    @Test
    void eachReviewShowsItsOwnBlockedVersion() throws Exception {
        String editorId = "usr_show_ed_" + f.suffix;
        String supervisorId = "usr_show_sup_" + f.suffix;
        RequestPostProcessor editor = staffs.staff(editorId, "staff", f.projectId, null, "customer.home_content.manage");
        RequestPostProcessor colleague = staffs.staff("usr_show_co_" + f.suffix, "staff", f.projectId, null, "customer.home_content.manage");
        RequestPostProcessor supervisor = staffs.staff(supervisorId, "staff", f.projectId, null,
                "governance.supervisor_review.view", "governance.supervisor_review.approve", "governance.supervisor_review.manage");
        jdbc.update("INSERT INTO org_hierarchy (user_id, superior_id) VALUES (?, ?)", editorId, supervisorId);
        // 第二版不传公告：版本行与闸口按同一份原始请求算摘要
        Map<String, Object> second = Map.of("intro", "首页第二版介绍。");
        String r1 = blockedReview(editor, Map.of("intro", "首页第一版介绍。", "announcement", "第一版公告。"));
        String r2 = blockedReview(editor, second);
        reviewVersion(supervisor, r1).andExpect(jsonPath("$.data.draft_intro").value("首页第一版介绍。"))
                .andExpect(jsonPath("$.data.draft_announcement").value("第一版公告。"))
                .andExpect(jsonPath("$.data.draft_submitted_by").value(editorId))
                .andExpect(jsonPath("$.data.draft_review_status").value("pending_review"))
                .andExpect(jsonPath("$.data.draft_superseded").value(true));
        reviewVersion(supervisor, r2).andExpect(jsonPath("$.data.draft_intro").value("首页第二版介绍。"))
                .andExpect(jsonPath("$.data.draft_announcement").value(""))
                .andExpect(jsonPath("$.data.draft_superseded").value(false));
        // 批准第二版、编辑人原样再交发布，待审稿删掉：第一张单仍显示第一版并写明之后已另交新稿。
        decide(supervisor, r2, "approved", "内容已核");
        publish(editor, second).andExpect(status().isOk());
        assertThat(count("SELECT count(*) FROM customer_home_content_drafts WHERE project_id = ?", f.projectId)).isZero();
        reviewVersion(supervisor, r1).andExpect(jsonPath("$.data.draft_intro").value("首页第一版介绍。"))
                .andExpect(jsonPath("$.data.intro").value("首页第二版介绍。"))
                .andExpect(jsonPath("$.data.draft_superseded").value(true));
        // 同事交第三版；最高权限随后直接发布第四版：第三版那张单也写明之后已另交新稿。
        String r3 = blockedReview(colleague, Map.of("intro", "首页第三版介绍。", "announcement", ""));
        reviewVersion(supervisor, r3).andExpect(jsonPath("$.data.draft_superseded").value(false));
        publish(master(), Map.of("intro", "首页第四版介绍。", "announcement", "")).andExpect(status().isOk());
        reviewVersion(supervisor, r3).andExpect(jsonPath("$.data.draft_intro").value("首页第三版介绍。"))
                .andExpect(jsonPath("$.data.draft_superseded").value(true));
        // 单号不是该综合体的首页内容送审：别的动作的单、别的综合体，都报主管复核单不存在。
        String otherAction = copyReview(r1);
        jdbc.update("UPDATE supervisor_review_decisions SET action_type = 'bar.bill_waiver' WHERE review_id = ?", otherAction);
        mockMvc.perform(get("/api/v1/home-contents/" + f.projectId).param("review_id", otherAction).with(supervisor))
                .andExpect(status().isNotFound()).andExpect(jsonPath("$.detail_code").value("SUPERVISOR_REVIEW_NOT_FOUND"));
        String otherProject = "project_show2_" + f.suffix;
        jdbc.update("INSERT INTO projects (id, venue_type, name, status, created_at, updated_at)"
                + " VALUES (?, 'complex', '另一测试综合体', 'active', now(), now())", otherProject);
        mockMvc.perform(get("/api/v1/home-contents/" + otherProject).param("review_id", r1).with(master()))
                .andExpect(status().isNotFound()).andExpect(jsonPath("$.detail_code").value("SUPERVISOR_REVIEW_NOT_FOUND"));
    }

    /**
     * 第 558 条（第十八批裁决 104 第 3 题、规矩 48「没批的能撤回：申请人自己撤回，审批人那边的单子一并撤掉」）：待审稿提交人本人撤回送审，
     * 本人在该综合体的待审单一并撤掉、待审稿删掉，客人端不变；审批人按单号打开是已撤回（控制席判定改动 2，ENUM:282），再批报复核单不存在。
     * 同事撤别人的、什么都没有时撤报「这个综合体没有你的送审或待审稿」；没有编辑码的审批人 403；够不着该综合体的 403。修复前没有撤回接口。
     */
    @Test
    void draftSubmitterWithdrawsPendingReview() throws Exception {
        String project = "$.data[?(@.project_id == '" + f.projectId + "')]";
        String editorId = "usr_show_ed_" + f.suffix;
        String supervisorId = "usr_show_sup_" + f.suffix;
        RequestPostProcessor editor = staffs.staff(editorId, "staff", f.projectId, null, "customer.home_content.manage");
        RequestPostProcessor colleague = staffs.staff("usr_show_co_" + f.suffix, "staff", f.projectId, null, "customer.home_content.manage");
        RequestPostProcessor supervisor = staffs.staff(supervisorId, "staff", f.projectId, null,
                "governance.supervisor_review.view", "governance.supervisor_review.approve", "governance.supervisor_review.manage");
        jdbc.update("INSERT INTO org_hierarchy (user_id, superior_id) VALUES (?, ?)", editorId, supervisorId);
        String otherProject = "project_show2_" + f.suffix;
        jdbc.update("INSERT INTO projects (id, venue_type, name, status, created_at, updated_at)"
                + " VALUES (?, 'complex', '另一测试综合体', 'active', now(), now())", otherProject);
        RequestPostProcessor outsider = staffs.staff("usr_show_out_" + f.suffix, "staff", otherProject, null, "customer.home_content.manage");
        publish(master(), Map.of("intro", "客人现在看到的介绍。", "announcement", "")).andExpect(status().isOk());
        String r1 = blockedReview(editor, Map.of("intro", "撤回前的介绍。", "announcement", "撤回前的公告。"));
        // 改了内容再交（M724-F16「内容不同的另一笔照常拦截送审」，第 566 条只并同内容）：本人在该综合体同时有两张待审单，撤回要全部撤掉。
        String r2 = blockedReview(editor, Map.of("intro", "撤回前改过的介绍。", "announcement", "撤回前的公告。"));
        for (String review : List.of(r1, r2)) {
            mockMvc.perform(post("/api/v1/platform/supervisor-review/" + review + "/chain/regenerate").with(supervisor)).andExpect(status().isOk());
        }
        assertThat(pendingReviews(supervisor)).contains(r1, r2);
        withdraw(colleague).andExpect(status().isNotFound()).andExpect(jsonPath("$.detail_code").value("CUSTOMER_HOME_CONTENT_DRAFT_NOT_FOUND"));
        withdraw(supervisor).andExpect(status().isForbidden()).andExpect(jsonPath("$.detail_code").value("PERMISSION_DENIED"));
        withdraw(outsider).andExpect(status().isForbidden()).andExpect(jsonPath("$.detail_code").value("CROSS_PROJECT_FORBIDDEN"));
        assertThat(List.of(reviewStatus(r1), reviewStatus(r2))).containsOnly("pending_review");
        assertThat(count("SELECT count(*) FROM customer_home_content_drafts WHERE project_id = ?", f.projectId)).isEqualTo(1);
        // 本人撤回：返回与查询同一结构，待审稿没了，输入框回到客人现在看到的内容。
        withdraw(editor).andExpect(status().isOk()).andExpect(jsonPath("$.data.intro").value("客人现在看到的介绍。"))
                .andExpect(jsonPath("$.data.draft_intro").value(nullValue()));
        // 推出项速览第 13、15 条（撤回和驳回分开显示）：编辑人再查，写明最近一次送审已撤回（提交人），不带待审稿正文。
        String withdrawnView = homeContent(editor).andExpect(jsonPath("$.data.draft_review_status").value("withdrawn"))
                .andExpect(jsonPath("$.data.draft_submitted_by").value(editorId))
                .andExpect(jsonPath("$.data.draft_intro").value(nullValue()))
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        // 提交于是最近一次送审（后交的 r2）被拦下那一版的提交时间，不随撤单先后变。
        assertThat(Instant.parse(JsonPath.read(withdrawnView, "$.data.draft_submitted_at"))).isEqualTo(versionSubmittedAt(r2));
        for (String review : List.of(r1, r2)) {
            mockMvc.perform(get("/api/v1/platform/supervisor-review/" + review).with(supervisor)).andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.review_status").value("withdrawn"));
            assertThat(count("SELECT count(*) FROM supervisor_review_nodes WHERE review_id = ? AND status = 'pending'", review)).isZero();
            assertThat(jdbc.queryForObject("SELECT metadata->>'reason' FROM audit_events WHERE event_name = 'governance.supervisor_review.cancelled'"
                    + " AND business_id = ?", String.class, review)).isEqualTo("提交人撤回送审");
        }
        assertThat(pendingReviews(supervisor)).doesNotContain(r1, r2);
        assertThat(jdbc.queryForObject("SELECT metadata->>'cancelled_review_ids' FROM audit_events WHERE event_name = 'customer.home_content_draft_withdrawn'"
                + " AND business_id = ?", String.class, f.projectId).split(",")).containsExactlyInAnyOrder(r1, r2);
        mockMvc.perform(post("/api/v1/platform/supervisor-review/" + r1 + "/approve").with(supervisor)
                        .contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsString(Map.of(
                                "idempotency_key", "show-wd-approve-" + f.suffix, "decision", "approved", "comment", "内容已核"))))
                .andExpect(status().isNotFound()).andExpect(jsonPath("$.detail_code").value("SUPERVISOR_REVIEW_NOT_FOUND"));
        assertThat(count("SELECT count(*) FROM customer_home_content_drafts WHERE project_id = ?", f.projectId)).isZero();
        anonymous("/api/v1/customer/projects").andExpect(jsonPath(project + ".intro").value(contains("客人现在看到的介绍。")));
        assertThat(withdrawnEvents()).isEqualTo(1);
        withdraw(editor).andExpect(status().isNotFound()).andExpect(jsonPath("$.detail_code").value("CUSTOMER_HOME_CONTENT_DRAFT_NOT_FOUND"));
    }

    /**
     * 第 558 条（PGM:528「驳回则整单退回起草人」，由起草人定；规矩 48「已批未执行的不点执行即可、不设期限」）：被驳回的、批了没发布的待审稿，
     * 提交人放弃：只删待审稿，不撤任何单；批准不作废、仍未放行，原样再交照样发布。
     */
    @Test
    void draftSubmitterAbandonsRejectedOrApprovedDraft() throws Exception {
        String editorId = "usr_show_ed_" + f.suffix;
        String supervisorId = "usr_show_sup_" + f.suffix;
        RequestPostProcessor editor = staffs.staff(editorId, "staff", f.projectId, null, "customer.home_content.manage");
        RequestPostProcessor supervisor = staffs.staff(supervisorId, "staff", f.projectId, null,
                "governance.supervisor_review.view", "governance.supervisor_review.approve", "governance.supervisor_review.manage");
        jdbc.update("INSERT INTO org_hierarchy (user_id, superior_id) VALUES (?, ?)", editorId, supervisorId);
        String rejected = blockedReview(editor, Map.of("intro", "被驳回的介绍。", "announcement", ""));
        decide(supervisor, rejected, "rejected", "介绍要重写");
        withdraw(editor).andExpect(status().isOk());
        // 放弃被驳回的待审稿不是撤回：最近一张单仍是已驳回，不写「最近一次送审已撤回」。
        homeContent(editor).andExpect(jsonPath("$.data.draft_review_status").doesNotExist());
        assertThat(count("SELECT count(*) FROM customer_home_content_drafts WHERE project_id = ?", f.projectId)).isZero();
        assertThat(reviewStatus(rejected)).isEqualTo("rejected");
        assertThat(count("SELECT count(*) FROM audit_events WHERE event_name = 'governance.supervisor_review.cancelled' AND business_id = ?",
                rejected)).isZero();
        Map<String, Object> approvedBody = Map.of("intro", "批了没发布的介绍。", "announcement", "");
        String approved = blockedReview(editor, approvedBody);
        decide(supervisor, approved, "approved", "内容已核");
        withdraw(editor).andExpect(status().isOk());
        assertThat(count("SELECT count(*) FROM customer_home_content_drafts WHERE project_id = ?", f.projectId)).isZero();
        assertThat(count("SELECT count(*) FROM supervisor_review_decisions WHERE review_id = ? AND review_status = 'approved'"
                + " AND released_at IS NULL", approved)).isEqualTo(1);
        assertThat(withdrawnEvents()).isEqualTo(2);
        publish(editor, approvedBody).andExpect(status().isOk()).andExpect(jsonPath("$.data.intro").value("批了没发布的介绍。"));
    }

    /**
     * 第 558 条＋第十八批 DJ 段控制席判定改动 1（规矩 3：12-01「它是可以做所有操作的……他不需要任何人批准，可以直接操作」）：最高权限撤的是该综合体
     * 当前待审稿提交人的送审——此人在该综合体的待审单一并撤掉（记已撤回）、待审稿删掉；留痕记最高权限账号。修复前没有撤回接口。
     */
    @Test
    void masterWithdrawsDraftSubmittersPendingReview() throws Exception {
        String editorId = "usr_show_ed_" + f.suffix;
        RequestPostProcessor editor = staffs.staff(editorId, "staff", f.projectId, null, "customer.home_content.manage");
        String r1 = blockedReview(editor, Map.of("intro", "等最高权限撤回的介绍。", "announcement", ""));
        String r2 = blockedReview(editor, Map.of("intro", "等最高权限撤回的第二版介绍。", "announcement", ""));
        withdraw(master()).andExpect(status().isOk());
        for (String review : List.of(r1, r2)) {
            assertThat(reviewStatus(review)).isEqualTo("withdrawn");
            assertThat(jdbc.queryForObject("SELECT metadata->>'operator_id' FROM audit_events WHERE event_name = 'governance.supervisor_review.cancelled'"
                    + " AND business_id = ?", String.class, review)).isEqualTo(SessionIssuer.MASTER_USER_ID);
        }
        assertThat(count("SELECT count(*) FROM customer_home_content_drafts WHERE project_id = ?", f.projectId)).isZero();
        assertThat(jdbc.queryForObject("SELECT actor_id FROM audit_events WHERE event_name = 'customer.home_content_draft_withdrawn'"
                + " AND business_id = ?", String.class, f.projectId)).isEqualTo(SessionIssuer.MASTER_USER_ID);
        withdraw(master()).andExpect(status().isNotFound()).andExpect(jsonPath("$.detail_code").value("CUSTOMER_HOME_CONTENT_DRAFT_NOT_FOUND"));
        // 推出项速览第 13 条「最高权限撤了别人的，申请人那边照样显示「已撤回」，留痕记撤回人」：编辑人再查，写明最近一次送审已撤回、提交人是编辑人，
        // 不带待审稿正文；之后最高权限直接发布，不再写已撤回。
        String withdrawnView = homeContent(editor).andExpect(jsonPath("$.data.draft_review_status").value("withdrawn"))
                .andExpect(jsonPath("$.data.draft_submitted_by").value(editorId))
                .andExpect(jsonPath("$.data.draft_submitted_at").isNotEmpty())
                .andExpect(jsonPath("$.data.draft_intro").value(nullValue()))
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        assertThat(Instant.parse(JsonPath.read(withdrawnView, "$.data.draft_submitted_at"))).isEqualTo(versionSubmittedAt(r2));
        publish(master(), Map.of("intro", "最高权限撤回后直接发布的介绍。", "announcement", "")).andExpect(status().isOk());
        homeContent(editor).andExpect(jsonPath("$.data.intro").value("最高权限撤回后直接发布的介绍。"))
                .andExpect(jsonPath("$.data.draft_review_status").doesNotExist());
    }

    @Test
    void ticketProductsCarryRulesFields() throws Exception {
        String product = "$.data.items[?(@.ticket_type_id == '" + f.ticketTypeId + "')]";
        anonymous("/api/v1/customer/ticket-products").andExpect(status().isOk())
                .andExpect(jsonPath(product + ".refundable").value(contains(false)))
                .andExpect(jsonPath(product + ".validity_days").value(contains(1)))
                .andExpect(jsonPath(product + ".usage_scope").value(contains("综合体通票")))
                .andExpect(jsonPath(product + ".entitlements[*]").value(hasItem("游乐项目")))
                .andExpect(jsonPath(product + ".age_limit_text").value(contains("全场 18 岁以上方可入场")));
    }

    @Test
    void reservationOptionsCarryServiceFeeForCardSeatOnly() throws Exception {
        String bar = "bar_show_" + f.suffix;
        jdbc.update("INSERT INTO merchants (id, merchant_name, merchant_type, status, created_at, updated_at, project_id)"
                + " VALUES (?, '展示酒吧', 'bar', 'active', now(), now(), ?)", bar, f.projectId);
        String cardSeat = barTable(bar, "card", "card_seat", 50000);
        String scatter = barTable(bar, "scatter", "scatter", 0);
        jdbc.update("INSERT INTO bar_deposit_rules (id, bar_id, scope_type, scope_id, mode, ratio_bps, cancel_free_before_minutes,"
                + " enabled, created_at, updated_at) VALUES (?, ?, 'bar', ?, 'min_consumption_ratio', 2000, 0, TRUE, now(), now())",
                "bar_dep_show_" + f.suffix, bar, bar);
        jdbc.update("""
                INSERT INTO bar_payroll_rules(id, rule_kind, project_id, merchant_id, effective_from, version, rule_json, reason, status,
                    platform_company_id, created_by)
                VALUES (?, 'charge', ?, NULL, ?, 'V0.01', ?::jsonb, '服务费 10%', 'approved', 'company_show', 'usr_show')
                """, "bpr_show_" + f.suffix, f.projectId, java.sql.Date.valueOf(LocalDate.now().minusDays(1)),
                json.writeValueAsString(new BarPayrollRequests.RuleValues(1000, 0, 2000, null, null, null, List.of())));
        mockMvc.perform(get("/api/v1/customer/bar-reservation-options").header("X-Terminal-Type", "miniapp")
                        .header("X-Customer-Token", f.token)).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.items[?(@.table_id == '" + cardSeat + "')].service_fee_rate_bps").value(contains(1000)))
                .andExpect(jsonPath("$.data.items[?(@.table_id == '" + cardSeat + "')].min_consumption_cent").value(contains(50000)))
                .andExpect(jsonPath("$.data.items[?(@.table_id == '" + cardSeat + "')].deposit_amount_cent").value(contains(10000)))
                .andExpect(jsonPath("$.data.items[?(@.table_id == '" + scatter + "')].service_fee_rate_bps").value(contains(0)));
    }

    @Test
    void amusementProjectsReadOnlyForCustomer() throws Exception {
        String ride = "ap_show_" + f.suffix;
        jdbc.update("INSERT INTO amusement_projects (id, project_name, capacity, open_status, eligibility_rule_json, merchant_id, created_at, updated_at)"
                + " VALUES (?, '旋转木马', 20, 'open', '{}'::jsonb, ?, now(), now())", ride, f.merchantId);
        jdbc.update("INSERT INTO amusement_sessions (id, project_id, start_time, end_time, capacity, used_capacity, status, created_at, updated_at)"
                + " VALUES (?, ?, now() + interval '1 hour', now() + interval '2 hours', 20, 3, 'scheduled', now(), now())",
                "as_show_" + f.suffix, ride);
        String item = "$.data[?(@.amusement_project_id == '" + ride + "')]";
        mockMvc.perform(get("/api/v1/customer/amusement/projects").param("project_id", f.projectId).header("X-Terminal-Type", "miniapp"))
                .andExpect(status().isOk())
                .andExpect(jsonPath(item + ".project_name").value(contains("旋转木马")))
                .andExpect(jsonPath(item + ".sessions[0].capacity").value(contains(20)))
                .andExpect(jsonPath(item + ".sessions[0].used_capacity").value(contains(3)));
    }

    // ---------- helpers ----------

    private ResultActions anonymous(String path) throws Exception {
        return mockMvc.perform(get(path).header("X-Terminal-Type", "miniapp"));
    }

    private ResultActions publish(RequestPostProcessor who, Map<String, Object> body) throws Exception {
        Map<String, Object> actual = new LinkedHashMap<>(body);
        actual.putIfAbsent("idempotency_key", "show-pub-" + UUID.randomUUID());
        return mockMvc.perform(post("/api/v1/home-contents/" + f.projectId + "/publish").with(who)
                .contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsString(actual)));
    }

    private ResultActions homeContent(RequestPostProcessor who) throws Exception {
        return mockMvc.perform(get("/api/v1/home-contents/" + f.projectId).with(who)).andExpect(status().isOk());
    }

    /** 提交被准入闸拦下送审，返回这次新建的待审批复核单号。 */
    private String blockedReview(RequestPostProcessor who, Map<String, Object> body) throws Exception {
        String blocked = publish(who, body).andExpect(status().isConflict())
                .andExpect(jsonPath("$.detail_code").value("ADMISSION_BLOCKED")).andReturn().getResponse().getContentAsString();
        List<String> ids = jdbc.queryForList("SELECT review_id FROM supervisor_review_decisions WHERE action_type = 'customer.home_content.publish'"
                + " AND object_id = ? AND review_status = 'pending_review'", String.class, f.projectId).stream().filter(blocked::contains).toList();
        assertThat(ids).hasSize(1);
        return ids.get(0);
    }

    /** 复核单在独立事务里建立，看不到本例事务里补的组织层级：先按真实接口重生成审批链，再由一级上级经真实审批接口裁决。 */
    private void decide(RequestPostProcessor supervisor, String reviewId, String decision, String comment) throws Exception {
        mockMvc.perform(post("/api/v1/platform/supervisor-review/" + reviewId + "/chain/regenerate").with(supervisor))
                .andExpect(status().isOk());
        mockMvc.perform(post("/api/v1/platform/supervisor-review/" + reviewId + "/approve").with(supervisor)
                        .contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsString(Map.of(
                                "idempotency_key", "show-decide-" + UUID.randomUUID(), "decision", decision, "comment", comment))))
                .andExpect(status().isOk());
    }

    /** 第 558 条：撤回送审或放弃待审稿（无请求体，前端照发空对象）。 */
    private ResultActions withdraw(RequestPostProcessor who) throws Exception {
        return mockMvc.perform(post("/api/v1/home-contents/" + f.projectId + "/draft/withdraw").with(who)
                .contentType(MediaType.APPLICATION_JSON).content("{}"));
    }

    /** 审批人的待复核清单（真实接口）里的复核单号。 */
    private List<String> pendingReviews(RequestPostProcessor who) throws Exception {
        return JsonPath.read(mockMvc.perform(get("/api/v1/platform/supervisor-review/pending").with(who)).andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8), "$.data.items[*].decision.review_id");
    }

    private String reviewStatus(String reviewId) {
        return jdbc.queryForObject("SELECT review_status FROM supervisor_review_decisions WHERE review_id = ?", String.class, reviewId);
    }

    /** 该复核单被拦下那一版的版本行提交时间（按发起人＋被拦下那次提交的内容摘要对上，同 withdrawnDraft）。 */
    private Instant versionSubmittedAt(String reviewId) {
        return jdbc.queryForObject("SELECT v.submitted_at FROM supervisor_review_decisions r JOIN customer_home_content_draft_versions v"
                + " ON v.project_id = r.object_id AND v.submitted_by = r.initiated_by AND v.content_digest = r.blocked_content_digest"
                + " WHERE r.review_id = ?", java.sql.Timestamp.class, reviewId).toInstant();
    }

    private int withdrawnEvents() {
        return count("SELECT count(*) FROM audit_events WHERE event_name = 'customer.home_content_draft_withdrawn' AND event_result = 'success'"
                + " AND business_id = ?", f.projectId);
    }

    private ResultActions reviewVersion(RequestPostProcessor who, String reviewId) throws Exception {
        return mockMvc.perform(get("/api/v1/home-contents/" + f.projectId).param("review_id", reviewId).with(who)).andExpect(status().isOk());
    }

    /** 照第 566 条之前的样子再造一张同五键的复核单：整行复制，只换单号、建单时间晚 1 秒。 */
    private String copyReview(String reviewId) {
        String copy = "review_" + UUID.randomUUID();
        String columns = String.join(", ", jdbc.queryForList("SELECT column_name FROM information_schema.columns"
                + " WHERE table_schema = current_schema() AND table_name = 'supervisor_review_decisions'"
                + " AND column_name NOT IN ('review_id', 'evaluated_at') ORDER BY ordinal_position", String.class));
        jdbc.update("INSERT INTO supervisor_review_decisions (review_id, evaluated_at, " + columns + ")"
                + " SELECT ?, evaluated_at + interval '1 second', " + columns + " FROM supervisor_review_decisions WHERE review_id = ?",
                copy, reviewId);
        return copy;
    }

    private int count(String sql, Object... args) {
        return jdbc.queryForObject(sql, Integer.class, args);
    }

    private int publishedEvents() {
        return count("SELECT count(*) FROM audit_events WHERE event_name = 'customer.home_content_published' AND business_id = ?", f.projectId);
    }

    /** 持授权 U 盘密钥的最高权限本人（生产会话形状：master_authority，所属公司 platform-company）。 */
    private RequestPostProcessor master() {
        AccessActor actor = new AccessActor(SessionIssuer.MASTER_USER_ID, SessionIssuer.MASTER_USERNAME, SessionIssuer.MASTER_ACCOUNT_TYPE,
                "platform-company", null, "active");
        return request -> {
            request.addHeader("X-Terminal-Type", "web");
            return authentication(new UsernamePasswordAuthenticationToken(actor, null,
                    List.of(new SimpleGrantedAuthority("ROLE_P0_STAFF")))).postProcessRequest(request);
        };
    }

    private String barTable(String bar, String tag, String type, long minConsumption) {
        String id = "table_show_" + tag + "_" + f.suffix;
        jdbc.update("INSERT INTO bar_tables (id, bar_id, table_code, table_name, table_type, capacity, allowed_pass_free_guest_count,"
                + " min_consumption_cent, currency, status, created_at, updated_at) VALUES (?, ?, ?, ?, ?, 6, 0, ?, 'CNY', 'active', now(), now())",
                id, bar, "T-" + tag + "-" + f.suffix, tag, type, minConsumption);
        return id;
    }
}
