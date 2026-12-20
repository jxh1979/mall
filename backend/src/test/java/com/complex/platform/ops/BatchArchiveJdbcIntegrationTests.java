package com.complex.platform.ops;

// 文件版本：V0.04

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.hasItem;
import static org.hamcrest.Matchers.not;
import static org.hamcrest.Matchers.nullValue;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.authentication;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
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
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicInteger;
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
 * 第 454 条（BSM:569「逐条存档属日常操作，不用审批；但一次性存档超过后台配置条数的，或整店、整类存档的，须经审批后执行（业务参数，按综合体可配，
 * 须同时配置上下限）。」；BSM:576「持授权 U 盘密钥的最高权限本人发起的操作，不需要经过任何审批。」；BSM:521「超出该区间的配置一律拒绝生效」；
 * PGM:528「发起单据时只需指定该事项的最终审批人，系统按组织层级自动补全从发起人到该最终审批人之间的全部直接上级节点，逐级审批」）：
 * 454-R1 一次性存档条数上限按综合体配置（值与上下限同配）；454-R2 批量存档申请——不超上限直接存档，超上限、整店、整类走审批，批准后由申请人执行，
 * 单条与最高权限本人直接执行。真实 HTTP、真实授权链、蛇形键；综合体 A 酒吧甲 6 个商品、综合体 B 酒吧乙 2 个、综合体 C 酒吧丙 3 个；
 * 店员 k、k2（甲）、kb（乙）、kc（丙），组织层级 k→boss→bigboss、kb→bossb、kc→bossc。夹具随测试事务回滚，角色中文名、编号后缀纯数字。
 * 第十八批裁决 104 ②③、J454-14、J454-23、J454-28 推出项与收尾复核 F1、F3～F5、F7 的用例见「第十八批裁决 104 与收尾复核」一节及 ②、⑩ 的补充断言。
 */
@SpringBootTest(properties = {
        "spring.datasource.url=${SETTLE_TEST_DB_URL:jdbc:postgresql://127.0.0.1:5432/complex_test}",
        "spring.datasource.username=complex",
        "spring.datasource.password=${COMPLEX_DATABASE_PASSWORD:complex_dev_pwd}"
})
@AutoConfigureMockMvc
@Transactional
class BatchArchiveJdbcIntegrationTests {

    private static final String LIMITS = "/api/v1/ops/batch-archive-limits/";
    private static final String BATCHES = "/api/v1/ops/batch-archives";
    private static final String[] APPROVER = {"governance.supervisor_review.view", "governance.supervisor_review.approve"};

    @Autowired private MockMvc mockMvc;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private ObjectMapper json;

    private final String s = Long.toString(ThreadLocalRandom.current().nextLong(1_000_000_000L, 10_000_000_000L));
    private final String projectA = "r454_pa_" + s;
    private final String projectB = "r454_pb_" + s;
    private final String projectC = "r454_pc_" + s;
    private final String barA = "r454_bara_" + s;
    private final String barB = "r454_barb_" + s;
    private final String barC = "r454_barc_" + s;
    private final AtomicInteger seq = new AtomicInteger();
    private StaffRequestFixture staffs;
    private RequestPostProcessor k;
    private RequestPostProcessor k2;
    private RequestPostProcessor kb;
    private RequestPostProcessor kc;
    private RequestPostProcessor boss;
    private RequestPostProcessor bossb;

    @BeforeEach
    void seed() {
        for (String[] p : new String[][] {{projectA, barA, "6"}, {projectB, barB, "2"}, {projectC, barC, "3"}}) {
            jdbc.update("INSERT INTO projects(id,venue_type,name,status,created_at,updated_at) VALUES(?,'complex','批量存档回归综合体','active',now(),now())", p[0]);
            jdbc.update("INSERT INTO merchants(id,merchant_name,merchant_type,project_id,status,created_at,updated_at)"
                    + " VALUES(?,'批量存档回归酒吧','bar',?,'active',now(),now())", p[1], p[0]);
            for (int n = 1; n <= Integer.parseInt(p[2]); n++) {
                jdbc.update("INSERT INTO bar_products(id,bar_id,merchant_id,product_name,product_type,price_cent,status,created_at,updated_at)"
                        + " VALUES(?,?,?,'换季酒水','liquor',1000,'active',now(),now())", product(p[1], n), p[1], p[1]);
            }
        }
        staffs = new StaffRequestFixture(jdbc);
        k = staffs.staff(user("k"), "staff", projectA, barA, "bar.product.manage");
        k2 = staffs.staff(user("k2"), "staff", projectA, barA, "bar.product.manage");
        kb = staffs.staff(user("kb"), "staff", projectB, barB, "bar.product.manage");
        kc = staffs.staff(user("kc"), "staff", projectC, barC, "bar.product.manage");
        boss = staffs.staff(user("boss"), "staff", projectA, null, APPROVER);
        staffs.staff(user("bigboss"), "staff", projectA, null, APPROVER);
        bossb = staffs.staff(user("bossb"), "staff", projectB, null, APPROVER);
        staffs.staff(user("bossc"), "staff", projectC, null, APPROVER);
        hierarchy("k", "boss");
        hierarchy("k2", "boss");
        hierarchy("boss", "bigboss");
        hierarchy("kb", "bossb");
        hierarchy("kc", "bossc");
    }

    // ── 454-R1 一次性存档条数上限 ──────────────────────────────────────────────────────────────

    /** 值与上下限同填即生效，读回已配置与三值；未配置的综合体读回未配置。修复前红：没有该接口。 */
    @Test
    void limitConfiguredWithBoundsReadsBack() throws Exception {
        RequestPostProcessor admin = limitAdmin(projectA);
        putLimit(admin, projectA, 2, 1, 50, "r454-lim-" + s).andExpect(status().isOk());
        mockMvc.perform(get(LIMITS + projectA).with(admin)).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.configured").value(true))
                .andExpect(jsonPath("$.data.limit_count").value(2))
                .andExpect(jsonPath("$.data.limit_min").value(1))
                .andExpect(jsonPath("$.data.limit_max").value(50));
        mockMvc.perform(get(LIMITS + projectC).with(limitAdmin(projectC))).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.configured").value(false));
    }

    /** 下限为 0、下限大于上限值、缺上限一律 400；够不着该综合体的设、读都 403（读：收尾复核 F4）；同一请求编号重放只留一条设置留痕。 */
    @Test
    void limitRejectsBadBoundsOutOfReachAndReplaysOnce() throws Exception {
        RequestPostProcessor admin = limitAdmin(projectA);
        putLimit(admin, projectA, 2, 0, 50, "r454-bad1-" + s).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.detail_code").value("VALIDATION_FAILED"));
        putLimit(admin, projectA, 2, 3, 50, "r454-bad2-" + s).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.detail_code").value("VALIDATION_FAILED"));
        putLimit(admin, projectA, 2, 1, null, "r454-bad3-" + s).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.detail_code").value("VALIDATION_FAILED"));
        putLimit(limitAdmin(projectB), projectA, 2, 1, 50, "r454-far-" + s).andExpect(status().isForbidden());
        mockMvc.perform(get(LIMITS + projectA).with(limitAdmin(projectB))).andExpect(status().isForbidden())
                .andExpect(jsonPath("$.detail_code").value("CROSS_PROJECT_FORBIDDEN"));

        String key = "r454-once-" + s;
        putLimit(admin, projectA, 3, 1, 20, key).andExpect(status().isOk());
        putLimit(admin, projectA, 3, 1, 20, key).andExpect(status().isOk());
        assertThat(jdbc.queryForObject("SELECT count(*) FROM audit_events WHERE event_name = 'data.batch_archive_limit.configured'"
                + " AND event_result = 'success' AND idempotency_key = ?", Integer.class, key)).isEqualTo(1);
    }

    // ── 454-R2 批量存档申请 ────────────────────────────────────────────────────────────────────

    /** ① 上限 2：一次存档 2 条不审批，当场存档、记存档理由。 */
    @Test
    void withinLimitArchivesAtOnce() throws Exception {
        putLimit(limitAdmin(projectA), projectA, 2, 1, 50, "r454-l1-" + s).andExpect(status().isOk());
        submit(k, List.of(product(barA, 1), product(barA, 2)), null, key("w")).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value("executed"));
        assertThat(archivedWithReason(barA, 1, 2)).isEqualTo(2);
    }

    /** ② 上限 2：一次 3 条走审批、对象不动；直接上级批准后别人执行 403，申请人执行才存档；执行前已被别人逐条存档的跳过（收尾复核 F5）。 */
    @Test
    void overLimitWaitsForApprovalThenRequesterExecutes() throws Exception {
        putLimit(limitAdmin(projectA), projectA, 2, 1, 50, "r454-l2-" + s).andExpect(status().isOk());
        String body = body(submit(k, List.of(product(barA, 3), product(barA, 4), product(barA, 5)), null, key("o")).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value("pending_approval")));
        String id = JsonPath.read(body, "$.data.id");
        String review = JsonPath.read(body, "$.data.review_id");
        assertThat(review).isNotBlank();
        assertThat(archived(barA, 3, 5)).isZero();

        decide(boss, review, "approved").andExpect(status().isOk());
        execute(k2, id).andExpect(status().isForbidden()).andExpect(jsonPath("$.detail_code").value("BATCH_ARCHIVE_NOT_REQUESTER"));
        assertThat(archived(barA, 3, 5)).isZero();
        mockMvc.perform(post("/api/v1/bar/catalog/products/" + product(barA, 3) + "/archive").with(k2).contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(Map.of("reason", "临时缺货")))).andExpect(status().isOk());
        execute(k, id).andExpect(status().isOk()).andExpect(jsonPath("$.data.status").value("executed"));
        assertThat(jdbc.queryForMap("SELECT archived_by, archive_reason FROM bar_products WHERE id = ?", product(barA, 3)))
                .containsEntry("archived_by", user("k2")).containsEntry("archive_reason", "临时缺货");
        assertThat(archivedWithReason(barA, 4, 5)).isEqualTo(2);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM bar_products WHERE id IN (?,?) AND archived_by = ?", Integer.class,
                product(barA, 4), product(barA, 5), user("k"))).isEqualTo(2);
    }

    /** ③ 店里只剩 1 个未存档商品，存档这 1 条按逐条直接执行，不算整店。 */
    @Test
    void singleItemArchivesDirectlyEvenAsLastOfStore() throws Exception {
        jdbc.update("UPDATE bar_products SET archived_at = now(), archived_by = 'usr_seed' WHERE bar_id = ? AND id <> ?", barA, product(barA, 6));
        submit(k, List.of(product(barA, 6)), null, key("one")).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value("executed"));
        assertThat(archived(barA, 6, 6)).isEqualTo(1);
    }

    /** ④ 上限 5，酒吧乙全部 2 个未存档商品＝整店：走审批并记整店；驳回后执行 409。 */
    @Test
    void wholeStoreNeedsApprovalAndRejectedCannotExecute() throws Exception {
        putLimit(limitAdmin(projectB), projectB, 5, 1, 50, "r454-l4-" + s).andExpect(status().isOk());
        String body = body(submit(kb, List.of(product(barB, 1), product(barB, 2)), null, key("ws")).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value("pending_approval"))
                .andExpect(jsonPath("$.data.whole_store_id").value(barB)));
        decide(bossb, JsonPath.read(body, "$.data.review_id"), "rejected").andExpect(status().isOk());
        execute(kb, JsonPath.read(body, "$.data.id")).andExpect(status().isConflict())
                .andExpect(jsonPath("$.detail_code").value("BATCH_ARCHIVE_NOT_APPROVED"));
        assertThat(archived(barB, 1, 2)).isZero();
    }

    /** ⑤ 未配置上限的综合体：一次 2 条即走审批。 */
    @Test
    void unconfiguredProjectNeedsApprovalForMoreThanOne() throws Exception {
        submit(kc, List.of(product(barC, 1), product(barC, 2)), null, key("nc")).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value("pending_approval"));
        assertThat(archived(barC, 1, 2)).isZero();
    }

    /** ⑥ 发起时指定最终审批人（上级的上级）：主线为直接上级、最终审批人两个节点。 */
    @Test
    void finalApproverExtendsChainThroughDirectSuperior() throws Exception {
        putLimit(limitAdmin(projectA), projectA, 2, 1, 50, "r454-l6-" + s).andExpect(status().isOk());
        String body = body(submit(k, List.of(product(barA, 1), product(barA, 2), product(barA, 3)), user("bigboss"), key("fa"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.status").value("pending_approval")));
        assertThat(jdbc.queryForList("SELECT approver_id FROM supervisor_review_nodes WHERE review_id = ? AND line_code = 'main' ORDER BY seq",
                String.class, JsonPath.<String>read(body, "$.data.review_id"))).containsExactly(user("boss"), user("bigboss"));
    }

    /**
     * ⑦ 最高权限本人一次 3 台设施设备（综合体 C 未配置上限）：直接存档，不生成复核单。用设施设备：酒吧商品逐条存档要商户范围
     * （BarPosCatalogService 写入口 currentMerchantScope），最高权限不挂商户，逐条也存不了，属既有逐条口径。
     */
    @Test
    void masterAuthorityArchivesWithoutReview() throws Exception {
        List<String> equipment = List.of("r454_feq1_" + s, "r454_feq2_" + s, "r454_feq3_" + s);
        for (String id : equipment) {
            jdbc.update("INSERT INTO facility_equipment(id,name,equipment_type,status,project_id,created_at,updated_at)"
                    + " VALUES(?,'冷却塔','hvac','normal',?,now(),now())", id, projectC);
        }
        String body = body(submit(master(), "facility_equipment", equipment, null, key("m"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.status").value("executed")));
        assertThat(jdbc.queryForObject("SELECT count(*) FROM facility_equipment WHERE id IN (?,?,?) AND archived_at IS NOT NULL"
                + " AND archive_reason = '换季下架'", Integer.class, equipment.toArray())).isEqualTo(3);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM supervisor_review_decisions WHERE object_type = 'archive_batch_request' AND object_id = ?",
                Integer.class, JsonPath.<String>read(body, "$.data.id"))).isZero();
    }

    /** ⑧ 可触及 A、C 两综合体的平台员工把两边商品混在一笔：400。 */
    @Test
    void mixedProjectsRejected() throws Exception {
        String platform = user("pf");
        RequestPostProcessor pf = staffs.staff(platform, "staff", projectA, null, "bar.product.manage");
        for (String project : List.of(projectA, projectC)) {
            jdbc.update("INSERT INTO role_viewable_projects(role_id,viewable_id) VALUES(?,?)", "role_" + platform, project);
        }
        submit(pf, List.of(product(barA, 1), product(barC, 1)), null, key("mx")).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.detail_code").value("BATCH_ARCHIVE_MIXED_PROJECTS"));
        assertThat(archived(barA, 1, 1) + archived(barC, 1, 1)).isZero();
    }

    /** ⑨ 没有该类存档权限码：403。 */
    @Test
    void withoutArchivePermissionForbidden() throws Exception {
        RequestPostProcessor viewer = staffs.staff(user("kv"), "staff", projectA, barA, "bar.product.view");
        submit(viewer, List.of(product(barA, 1), product(barA, 2)), null, key("np")).andExpect(status().isForbidden())
                .andExpect(jsonPath("$.detail_code").value("PERMISSION_DENIED"));
    }

    /** ⑩ 同一请求编号重放返回首次结果，申请只一行；本人申请列表能看到这一行，看不到别人的（收尾复核 F4）。 */
    @Test
    void replayReturnsFirstResultAndListsMine() throws Exception {
        putLimit(limitAdmin(projectA), projectA, 2, 1, 50, "r454-l10-" + s).andExpect(status().isOk());
        String key = key("rp");
        String first = JsonPath.read(body(submit(k, List.of(product(barA, 1), product(barA, 2)), null, key).andExpect(status().isOk())), "$.data.id");
        submit(k, List.of(product(barA, 1), product(barA, 2)), null, key).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.id").value(first)).andExpect(jsonPath("$.data.status").value("executed"));
        assertThat(jdbc.queryForObject("SELECT count(*) FROM archive_batch_requests WHERE requested_by = ?", Integer.class, user("k"))).isEqualTo(1);
        mockMvc.perform(get(BATCHES).with(k)).andExpect(status().isOk())
                .andExpect(jsonPath("$.data[0].id").value(first)).andExpect(jsonPath("$.data[0].kind").value("bar_product"));
        String other = JsonPath.read(body(submit(kb, List.of(product(barB, 1)), null, key("rpb")).andExpect(status().isOk())), "$.data.id");
        mockMvc.perform(get(BATCHES).with(k)).andExpect(status().isOk()).andExpect(jsonPath("$.data[*].id", not(hasItem(other))));
        mockMvc.perform(get(BATCHES).with(kb)).andExpect(status().isOk()).andExpect(jsonPath("$.data[*].id", hasItem(other)))
                .andExpect(jsonPath("$.data[*].id", not(hasItem(first))));
    }

    // ── 第十八批裁决 104 与收尾复核 ──────────────────────────────────────────────────────────────

    /** B1（第十八批裁决 104 ②、规矩 47）：所选正好是某商品分类剩下的全部商品＝整类，未超上限也走审批；夹了未分类商品的不算（同 J454-16）。修复前红：当场存档。 */
    @Test
    void productCategoryWholeNeedsApproval() throws Exception {
        String category = "r454_cat_" + s;
        jdbc.update("INSERT INTO bar_product_categories (id, bar_id, merchant_id, category_name, sort_order, status, created_at, updated_at)"
                + " VALUES (?, ?, ?, '鸡尾酒', 0, 'active', now(), now())", category, barA, barA);
        jdbc.update("UPDATE bar_products SET category_id = ? WHERE id IN (?,?)", category, product(barA, 1), product(barA, 2));
        putLimit(limitAdmin(projectA), projectA, 50, 1, 100, "r454-lc-" + s).andExpect(status().isOk());
        submit(k, List.of(product(barA, 1), product(barA, 2)), null, key("cat")).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value("pending_approval"))
                .andExpect(jsonPath("$.data.whole_kind").value(true))
                .andExpect(jsonPath("$.data.whole_store_id").value(nullValue()))
                .andExpect(jsonPath("$.data.summary", containsString("整类存档（商品分类「鸡尾酒」）")));
        assertThat(archived(barA, 1, 2)).isZero();
        submit(k, List.of(product(barA, 1), product(barA, 2), product(barA, 3)), null, key("cat3")).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value("executed"));
    }

    /** B2（第十八批裁决 104 ③、规矩 48）：待审批的由申请人本人撤回，审批单一并撤掉（原审批人再批被拒），对象不动；别人撤 403，撤后再撤、执行 409。修复前红：没有撤回接口。 */
    @Test
    void withdrawPendingCancelsReviewAndNothingArchives() throws Exception {
        putLimit(limitAdmin(projectA), projectA, 2, 1, 50, "r454-wd-" + s).andExpect(status().isOk());
        String body = body(submit(k, List.of(product(barA, 3), product(barA, 4), product(barA, 5)), null, key("wd")).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value("pending_approval")));
        String id = JsonPath.read(body, "$.data.id");
        String review = JsonPath.read(body, "$.data.review_id");
        withdraw(k2, id).andExpect(status().isForbidden()).andExpect(jsonPath("$.detail_code").value("BATCH_ARCHIVE_NOT_REQUESTER"));
        withdraw(k, id).andExpect(status().isOk()).andExpect(jsonPath("$.data.status").value("withdrawn"));
        // 第十八批 DJ 段控制席判定改动 2（ENUM:282 已驳回与提交人自行撤回分开）：撤回的复核单记已撤回，不记已驳回。
        assertThat(jdbc.queryForObject("SELECT review_status FROM supervisor_review_decisions WHERE review_id = ?", String.class, review))
                .isEqualTo("withdrawn");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM supervisor_review_nodes WHERE review_id = ? AND status = 'pending'", Integer.class,
                review)).isZero();
        // 撤掉后 boss 已不是当前审批人，按编号读复核单即被可见范围拒（发起人带商户号），批不了。
        decide(boss, review, "approved").andExpect(status().isForbidden())
                .andExpect(jsonPath("$.detail_code").value("SUPERVISOR_REVIEW_SCOPE_FORBIDDEN"));
        withdraw(k, id).andExpect(status().isConflict()).andExpect(jsonPath("$.detail_code").value("BATCH_ARCHIVE_NOT_WITHDRAWABLE"));
        execute(k, id).andExpect(status().isConflict()).andExpect(jsonPath("$.detail_code").value("BATCH_ARCHIVE_NOT_APPROVED"));
        assertThat(archived(barA, 3, 5)).isZero();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM audit_events WHERE event_name = 'data.batch_archive.withdrawn' AND event_result = 'success'"
                + " AND business_id = ?", Integer.class, id)).isEqualTo(1);
    }

    /** B2：已批准未执行的不能撤回（不点执行即不生效），之后照样能执行。修复前红：没有撤回接口。 */
    @Test
    void approvedRequestCannotBeWithdrawnButStillExecutes() throws Exception {
        putLimit(limitAdmin(projectA), projectA, 2, 1, 50, "r454-wa-" + s).andExpect(status().isOk());
        String body = body(submit(k, List.of(product(barA, 1), product(barA, 2), product(barA, 3)), null, key("wa")).andExpect(status().isOk()));
        String id = JsonPath.read(body, "$.data.id");
        decide(boss, JsonPath.read(body, "$.data.review_id"), "approved").andExpect(status().isOk());
        withdraw(k, id).andExpect(status().isConflict()).andExpect(jsonPath("$.detail_code").value("BATCH_ARCHIVE_NOT_WITHDRAWABLE"));
        assertThat(jdbc.queryForObject("SELECT status FROM archive_batch_requests WHERE id = ?", String.class, id)).isEqualTo("approved");
        execute(k, id).andExpect(status().isOk()).andExpect(jsonPath("$.data.status").value("executed"));
    }

    /** B3（J454-14）：票种按所属综合体、票价规则按所属票种判上限与整类。修复前红：两类综合体写死为空，一律按未配置（按 1 条）。 */
    @Test
    void ticketTypesAndPriceRulesFollowTheirComplex() throws Exception {
        RequestPostProcessor kt = ticketStaff();
        List<String> types = List.of(ticketType("a1", barA), ticketType("a2", barA), ticketType("a3", barA));
        putLimit(limitAdmin(projectA), projectA, 5, 1, 50, "r454-lt-" + s).andExpect(status().isOk());
        submit(kt, "ticket_type", types, null, key("tt3")).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value("pending_approval"))
                .andExpect(jsonPath("$.data.project_id").value(projectA))
                .andExpect(jsonPath("$.data.limit_count").value(5))
                .andExpect(jsonPath("$.data.whole_kind").value(true));
        submit(kt, "ticket_type", types.subList(0, 2), null, key("tt2")).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value("executed"));
        assertThat(jdbc.queryForObject("SELECT count(*) FROM ticket_types WHERE id IN (?,?) AND archived_at IS NOT NULL", Integer.class,
                types.get(0), types.get(1))).isEqualTo(2);
        List<String> rules = List.of(priceRule(types.get(2), "member"), priceRule(types.get(2), "student"), priceRule(types.get(2), "group"));
        submit(kt, "price_rule", rules.subList(0, 2), null, key("pr2")).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value("executed"))
                .andExpect(jsonPath("$.data.project_id").value(projectA));
    }

    /** B3 混选（变异红）：取得到综合体的票种和取不到的混在一笔，整笔按未配置走审批，不回 400。 */
    @Test
    void ticketMixedWithUnresolvableComplexCountsAsUnconfigured() throws Exception {
        RequestPostProcessor pa = staffs.staff(user("pa"), "platform_admin", projectA, null, "ticket.product.manage");
        hierarchy("pa", "boss");
        submit(pa, "ticket_type", List.of(ticketType("x1", barA), ticketType("x2", null)), null, key("tx")).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value("pending_approval"))
                .andExpect(jsonPath("$.data.project_id").value(nullValue()))
                .andExpect(jsonPath("$.data.limit_count").value(1));
    }

    /** B4（J454-23、规矩 19、40）：审批摘要与申请记录写店名与对象名称，整店、整类照写。修复前红：没有 summary，复核摘要不带名称。 */
    @Test
    void summaryWritesStoreAndObjectNames() throws Exception {
        jdbc.update("UPDATE merchants SET merchant_name = '酒吧甲' WHERE id = ?", barA);
        String[] names = {"莫吉托", "长岛冰茶", "玛格丽特"};
        for (int n = 0; n < names.length; n++) {
            jdbc.update("UPDATE bar_products SET product_name = ? WHERE id = ?", names[n], product(barA, n + 3));
        }
        putLimit(limitAdmin(projectA), projectA, 2, 1, 50, "r454-ls-" + s).andExpect(status().isOk());
        String expected = "酒吧商品 3 条（酒吧甲：莫吉托、长岛冰茶、玛格丽特），本综合体一次性存档上限 2 条，理由：换季下架";
        String body = body(submit(k, List.of(product(barA, 3), product(barA, 4), product(barA, 5)), null, key("sm")).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.summary").value(expected)));
        assertThat(jdbc.queryForObject("SELECT reason FROM supervisor_review_decisions WHERE review_id = ?", String.class,
                JsonPath.<String>read(body, "$.data.review_id"))).isEqualTo(expected);
        mockMvc.perform(get(BATCHES).with(k)).andExpect(status().isOk()).andExpect(jsonPath("$.data[0].summary").value(expected));

        jdbc.update("UPDATE merchants SET merchant_name = '酒吧乙' WHERE id = ?", barB);
        putLimit(limitAdmin(projectB), projectB, 5, 1, 50, "r454-lsb-" + s).andExpect(status().isOk());
        submit(kb, List.of(product(barB, 1), product(barB, 2)), null, key("smb")).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.summary").value("酒吧商品 2 条（酒吧乙：换季酒水、换季酒水），本综合体一次性存档上限 5 条，整店存档，整类存档，理由：换季下架"));
    }

    /** B5（J454-28、规矩 19）：本人申请列表带审批单号、进度与驳回意见。修复前红：记录里没有驳回意见。 */
    @Test
    void myListShowsProgressAndRejectComment() throws Exception {
        putLimit(limitAdmin(projectA), projectA, 2, 1, 50, "r454-lp-" + s).andExpect(status().isOk());
        String review = JsonPath.read(body(submit(k, List.of(product(barA, 1), product(barA, 2), product(barA, 3)), user("bigboss"), key("pg"))
                .andExpect(status().isOk())), "$.data.review_id");
        mockMvc.perform(get(BATCHES).with(k)).andExpect(status().isOk())
                .andExpect(jsonPath("$.data[0].status").value("pending_approval"))
                .andExpect(jsonPath("$.data[0].review_id").value(review))
                .andExpect(jsonPath("$.data[0].reject_comment").value(nullValue()));
        decide(boss, review, "approved").andExpect(status().isOk());
        mockMvc.perform(get(BATCHES).with(k)).andExpect(status().isOk())
                .andExpect(jsonPath("$.data[0].status").value("pending_approval"));
        decide(staffs.staff(user("bigboss"), "staff", projectA, null, APPROVER), review, "rejected").andExpect(status().isOk());
        mockMvc.perform(get(BATCHES).with(k)).andExpect(status().isOk())
                .andExpect(jsonPath("$.data[0].status").value("rejected"))
                .andExpect(jsonPath("$.data[0].reject_comment").value("已核对换季清单"));
    }

    /** B6（第 354 条、收尾复核 F1）：票种、票价规则提交时（幂等之前）先过逐条存档的范围闸，越界的不建申请、不送审。修复前红：当场存档或送审。 */
    @Test
    void ticketScopeGateBeforeIdempotency() throws Exception {
        RequestPostProcessor kt = ticketStaff();
        String b1 = ticketType("b1", barB);
        String b2 = ticketType("b2", barB);
        submit(kt, "ticket_type", List.of(b1), null, key("tg1")).andExpect(status().isForbidden())
                .andExpect(jsonPath("$.detail_code").value("TICKET_TYPE_SCOPE_FORBIDDEN"));
        assertThat(jdbc.queryForObject("SELECT archived_at IS NULL FROM ticket_types WHERE id = ?", Boolean.class, b1)).isTrue();
        submit(kt, "ticket_type", List.of(b1, b2), null, key("tg2")).andExpect(status().isForbidden())
                .andExpect(jsonPath("$.detail_code").value("TICKET_TYPE_SCOPE_FORBIDDEN"));
        assertThat(jdbc.queryForObject("SELECT count(*) FROM archive_batch_requests WHERE requested_by = ?", Integer.class, user("kt"))).isZero();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM supervisor_review_decisions WHERE object_type = 'archive_batch_request'"
                + " AND initiated_by = ?", Integer.class, user("kt"))).isZero();
        submit(kt, "price_rule", List.of(priceRule(b1, "member")), null, key("tg3")).andExpect(status().isForbidden())
                .andExpect(jsonPath("$.detail_code").value("TICKET_TYPE_SCOPE_FORBIDDEN"));
    }

    /** B6 执行时再判（收尾复核 F1「execute 时再判一次」）：批准后票改挂别家，执行 403、整笔不存、申请仍是已通过。修复前红：执行时不判范围。 */
    @Test
    void ticketScopeRecheckedAtExecute() throws Exception {
        RequestPostProcessor kt = ticketStaff();
        List<String> types = List.of(ticketType("e1", barA), ticketType("e2", barA), ticketType("e3", barA));
        putLimit(limitAdmin(projectA), projectA, 2, 1, 50, "r454-le-" + s).andExpect(status().isOk());
        String body = body(submit(kt, "ticket_type", types, null, key("te")).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value("pending_approval")));
        String id = JsonPath.read(body, "$.data.id");
        String review = JsonPath.read(body, "$.data.review_id");
        var company = companyReviewer("ent", "be_ent_platform", projectA);
        var wrongCompany = companyReviewer("other", "be_amusement", projectA);
        var wrongProject = companyReviewer("otherp", "be_ent_platform", projectB);
        decide(boss, review, "approved").andExpect(status().isForbidden());
        decide(wrongCompany, review, "approved").andExpect(status().isForbidden());
        decide(wrongProject, review, "approved").andExpect(status().isForbidden());
        mockMvc.perform(get("/api/v1/platform/supervisor-review/" + review + "/chain").with(company))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data[0].approver_kind").value("role"));
        mockMvc.perform(post("/api/v1/platform/supervisor-review/" + review + "/forward").with(company)
                .contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(Map.of("idempotency_key", key("fwd"), "forwarded_to", user("other"), "comment", "核实"))))
                .andExpect(status().isForbidden());
        decide(company, review, "approved").andExpect(status().isOk());
        jdbc.update("UPDATE ticket_types SET bar_id = ? WHERE id = ?", barB, types.get(2));
        execute(kt, id).andExpect(status().isForbidden()).andExpect(jsonPath("$.detail_code").value("TICKET_TYPE_SCOPE_FORBIDDEN"));
        assertThat(jdbc.queryForObject("SELECT count(*) FROM ticket_types WHERE id IN (?,?,?) AND archived_at IS NOT NULL", Integer.class,
                types.toArray())).isZero();
        assertThat(jdbc.queryForObject("SELECT status FROM archive_batch_requests WHERE id = ?", String.class, id)).isEqualTo("approved");
    }

    /**
     * B7（18F 操作员裁决补充第 17 条、收尾复核 F7）＋F3：综合体 B 全部 3 台设备（无商户）＝整类，不超上限也走审批；复核单的普通查看人按所选对象的综合体判，
     * B 的看得到、发起人所在 A 的看不到。修复前红：B 的查看人 403。
     */
    @Test
    void wholeKindReviewVisibleByObjectsComplex() throws Exception {
        String platform = user("pfx");
        RequestPostProcessor pfx = staffs.staff(platform, "staff", projectA, null, "facility.equipment.manage");
        for (String project : List.of(projectA, projectB)) {
            jdbc.update("INSERT INTO role_viewable_projects(role_id,viewable_id) VALUES(?,?)", "role_" + platform, project);
        }
        hierarchy("pfx", "boss");
        List<String> equipment = List.of("r454_feb1_" + s, "r454_feb2_" + s, "r454_feb3_" + s);
        for (String id : equipment) {
            jdbc.update("INSERT INTO facility_equipment(id,name,equipment_type,status,project_id,created_at,updated_at)"
                    + " VALUES(?,'冷却塔','hvac','normal',?,now(),now())", id, projectB);
        }
        putLimit(limitAdmin(projectB), projectB, 50, 1, 100, "r454-lv-" + s).andExpect(status().isOk());
        String review = JsonPath.read(body(submit(pfx, "facility_equipment", equipment, null, key("fv")).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value("pending_approval"))
                .andExpect(jsonPath("$.data.whole_kind").value(true))
                .andExpect(jsonPath("$.data.whole_store_id").value(nullValue()))), "$.data.review_id");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM facility_equipment WHERE id IN (?,?,?) AND archived_at IS NOT NULL", Integer.class,
                equipment.toArray())).isZero();
        String view = "governance.supervisor_review.view";
        mockMvc.perform(get("/api/v1/platform/supervisor-review/" + review).with(staffs.staff(user("vb"), "staff", projectB, null, view)))
                .andExpect(status().isOk());
        mockMvc.perform(get("/api/v1/platform/supervisor-review/" + review).with(staffs.staff(user("va"), "staff", projectA, null, view)))
                .andExpect(status().isForbidden()).andExpect(jsonPath("$.detail_code").value("SUPERVISOR_REVIEW_SCOPE_FORBIDDEN"));
    }

    // ── 夹具 ─────────────────────────────────────────────────────────────────────────────────────

    private ResultActions submit(RequestPostProcessor who, List<String> items, String finalApprover, String key) throws Exception {
        return submit(who, "bar_product", items, finalApprover, key);
    }

    private ResultActions submit(RequestPostProcessor who, String kind, List<String> items, String finalApprover, String key) throws Exception {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("kind", kind);
        body.put("item_ids", items);
        body.put("reason", "换季下架");
        body.put("final_approver_id", finalApprover);
        body.put("idempotency_key", key);
        return mockMvc.perform(post(BATCHES).with(who).contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsString(body)));
    }

    private ResultActions execute(RequestPostProcessor who, String id) throws Exception {
        return mockMvc.perform(post(BATCHES + "/" + id + "/execute").with(who).contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(Map.of("idempotency_key", key("ex")))));
    }

    private ResultActions withdraw(RequestPostProcessor who, String id) throws Exception {
        return mockMvc.perform(post(BATCHES + "/" + id + "/withdraw").with(who).contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(Map.of("idempotency_key", key("wd")))));
    }

    private ResultActions putLimit(RequestPostProcessor who, String project, Integer count, Integer min, Integer max, String key) throws Exception {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("limit_count", count);
        body.put("limit_min", min);
        body.put("limit_max", max);
        body.put("idempotency_key", key);
        return mockMvc.perform(put(LIMITS + project).with(who).contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsString(body)));
    }

    /** 直接上级在后台审批页批准或驳回（审批意见必填）。 */
    private ResultActions decide(RequestPostProcessor who, String review, String decision) throws Exception {
        return mockMvc.perform(post("/api/v1/platform/supervisor-review/" + review + "/approve").with(who).contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(Map.of("idempotency_key", key("dc"), "decision", decision, "comment", "已核对换季清单"))));
    }

    private RequestPostProcessor limitAdmin(String project) {
        String id = user("adm") + "_" + project.substring(5, 7);
        return staffs.staff(id, "staff", project, null, "governance.project.manage", "governance.project.view");
    }

    /** 持授权 U 盘密钥的最高权限本人（生产会话形状）。 */
    private static RequestPostProcessor master() {
        AccessActor actor = new AccessActor(SessionIssuer.MASTER_USER_ID, SessionIssuer.MASTER_USERNAME,
                SessionIssuer.MASTER_ACCOUNT_TYPE, "platform-company", null, "active");
        return request -> {
            request.addHeader("X-Terminal-Type", "web");
            return authentication(new UsernamePasswordAuthenticationToken(actor, null,
                    List.of(new SimpleGrantedAuthority("ROLE_P0_STAFF")))).postProcessRequest(request);
        };
    }

    /** 酒吧甲的票务店员 kt（持票种、票价规则维护码），组织层级 kt→boss。 */
    private RequestPostProcessor companyReviewer(String name, String company, String project) {
        var actor = staffs.staff(user(name), "staff", company, null, APPROVER);
        jdbc.update("INSERT INTO role_viewable_projects(role_id,viewable_id) VALUES(?,?)", "role_" + user(name), project);
        jdbc.update("INSERT INTO staff_level_assignments(user_id,staff_level_id,organization_id) VALUES(?,'lvl_m3_upper',?)", user(name), company);
        return actor;
    }

    private RequestPostProcessor ticketStaff() {
        RequestPostProcessor kt = staffs.staff(user("kt"), "staff", projectA, barA, "ticket.product.manage", "ticket.price_variant.manage");
        hierarchy("kt", "boss");
        // 第 615 条、规矩 57：单一酒吧门票的派生价存档店侧只许本店主理人（第十批裁决 10「主理人取该酒吧分红方案里的主理人」），kt 是酒吧甲的主理人。
        jdbc.update("INSERT INTO dividend_plans (id, merchant_id, principal_user_id, principal_name, status, payout_pay_slot, effective_from)"
                + " VALUES (?, ?, ?, '主理人', 'active', 1, DATE '2000-01-01')", "divp_r454_" + s, barA, user("kt"));
        return kt;
    }

    /** 已上架票种；bar 为空＝不挂酒吧、也没绑权益（取不到综合体）。 */
    private String ticketType(String tag, String bar) {
        String id = "r454_tt_" + tag + "_" + s;
        jdbc.update("INSERT INTO ticket_types (id, ticket_name, base_calendar_price_mode, stock_required, status, bar_id, created_at, updated_at)"
                + " VALUES (?, ?, 'weekday_weekend_holiday', FALSE, 'published', ?, now(), now())", id, "批量存档回归票种" + tag, bar);
        return id;
    }

    private String priceRule(String ticketType, String variant) {
        String id = "r454_tpr_" + seq.incrementAndGet() + "_" + s;
        jdbc.update("INSERT INTO ticket_price_rules (id, ticket_type_id, variant_type, price_mode, weekday_price_cent, status, created_at, updated_at)"
                + " VALUES (?, ?, ?, 'fixed_price', 9000, 'active', now(), now())", id, ticketType, variant);
        return id;
    }

    private void hierarchy(String who, String superior) {
        jdbc.update("INSERT INTO org_hierarchy(user_id,superior_id) VALUES(?,?)", user(who), user(superior));
    }

    private int archived(String bar, int from, int to) {
        return count(bar, from, to, "archived_at IS NOT NULL");
    }

    private int archivedWithReason(String bar, int from, int to) {
        return count(bar, from, to, "archived_at IS NOT NULL AND archive_reason = '换季下架'");
    }

    private int count(String bar, int from, int to, String condition) {
        int total = 0;
        for (int n = from; n <= to; n++) {
            total += jdbc.queryForObject("SELECT count(*) FROM bar_products WHERE id = ? AND " + condition, Integer.class, product(bar, n));
        }
        return total;
    }

    private String body(ResultActions result) throws Exception {
        return result.andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
    }

    private String product(String bar, int n) {
        return bar + "_p" + n;
    }

    private String key(String tag) {
        return "r454-" + tag + "-" + seq.incrementAndGet() + "-" + s;
    }

    private String user(String tag) {
        return "usr_r454_" + tag + "_" + s;
    }
}
