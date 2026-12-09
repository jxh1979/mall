package com.complex.platform.amusement;

// 文件版本：V0.02

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.contains;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.authentication;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.complex.platform.access.AccessActor;
import com.complex.platform.auth.SessionIssuer;
import com.complex.platform.common.crypto.PiiCipher;
import com.jayway.jsonpath.JsonPath;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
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
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.request.RequestPostProcessor;
import org.springframework.transaction.annotation.Transactional;

/**
 * 第十八批 DA 段第 435 条（第十八批裁决 99②「能改，须审批」：只有游乐公司一侧能办，填理由，经提交人的直接上级批准后生效（最高权限本人直接生效）；
 * 只管改了以后新发生的核销和结算，之前的不动；原引用的内部结算价清掉，要按新商户重新引用）真库＋真实接口＋真实授权链回归，请求体一律按前端蛇形键。
 *
 * <p>夹具随测试事务回滚：综合体 A、B；游乐商户甲（项目原所属，项目已引用甲的内部结算价条目）、游乐商户乙与酒吧商户丙都在 A；A 项目平台员工「申请人」
 * （直接上级「上级」）、「上级」、B 项目平台员工「外项目员工」、甲的商户账号，角色都持普通项目范围。被拒请求的失败留痕是独立事务，按随机后缀隔离留在库里。
 * 修复前没有该接口：状态断言红。</p>
 */
@SpringBootTest(properties = {
        "spring.datasource.url=${SETTLE_TEST_DB_URL:jdbc:postgresql://127.0.0.1:5432/complex_test}",
        "spring.datasource.username=complex",
        "spring.datasource.password=${COMPLEX_DATABASE_PASSWORD:complex_dev_pwd}"
})
@AutoConfigureMockMvc
@Transactional
class AmusementProjectMerchantChangeJdbcIntegrationTests {

    @Autowired private MockMvc mockMvc;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private AmusementRepository amusements;
    @Autowired private PiiCipher piiCipher;

    private final String s = UUID.randomUUID().toString().replace("-", "").substring(0, 10);
    private final String complexA = "c435r2a_" + s;
    private final String complexB = "c435r2b_" + s;
    private final String shopA = "ma435r2_" + s;
    private final String shopB = "mb435r2_" + s;
    private final String bar = "mc435r2_" + s;
    private final String project = "ap435r2_" + s;
    private final String item = "sku_a435r2_" + s;
    private RequestPostProcessor requester;
    private RequestPostProcessor superior;
    private RequestPostProcessor far;
    private RequestPostProcessor merchantA;

    @BeforeEach
    void seed() {
        for (String complex : List.of(complexA, complexB)) {
            jdbc.update("INSERT INTO projects (id, venue_type, name, status, created_at, updated_at) VALUES (?, 'complex', ?, 'active', now(), now())",
                    complex, "改正所属商户综合体" + complex);
        }
        merchant(shopA, "游乐商户甲", "amusement");
        merchant(shopB, "游乐商户乙", "amusement");
        merchant(bar, "酒吧商户丙", "bar");
        jdbc.update("INSERT INTO amusement_projects (id, project_name, capacity, open_status, eligibility_rule_json, created_at, updated_at,"
                + " merchant_id, catalog_item_code) VALUES (?, ?, 20, 'open', '{}'::jsonb, now(), now(), ?, ?)", project, "旋转木马" + s, shopA, item);
        String role = role();
        requester = account("req", complexA, null, role);
        superior = account("sup", complexA, null, role);
        far = account("far", complexB, null, role);
        merchantA = account("ma", complexA, shopA, role);
        jdbc.update("INSERT INTO org_hierarchy(user_id,superior_id) VALUES(?,?)", user("req"), user("sup"));
    }

    /**
     * ①：平台员工提交进直接上级复核，提交时项目所属商户与内部结算价引用都不变；本人不能批；上级批准后项目改挂新商户、原引用的内部结算价条目清掉，
     * 申请记审批人，提交与批准各留痕一条；查看口列出该申请，带申请人员工档案姓名 requested_by_name（已-15「改成人名」；档案姓名照员工档案写口
     * 经 PiiCipher 加密落库，读出解密）。
     */
    @Test
    void submitGoesToDirectSuperiorAndOnlyApprovalChangesProject() throws Exception {
        String id = idOf(change(requester, "r1", shopB, "建时选错了所属商户").andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value("pending_approval"))
                .andExpect(jsonPath("$.data.review_id").isNotEmpty())
                .andExpect(jsonPath("$.data.amusement_project_id").value(project))
                .andExpect(jsonPath("$.data.project_id").value(complexA))
                .andExpect(jsonPath("$.data.from_merchant_id").value(shopA))
                .andExpect(jsonPath("$.data.to_merchant_id").value(shopB))
                .andExpect(jsonPath("$.data.requested_by").value(user("req"))));
        assertThat(owner()).isEqualTo(shopA);
        assertThat(item()).isEqualTo(item);

        String review = reviewOf(id);
        approve(requester, review, "approved").andExpect(status().isForbidden())
                .andExpect(jsonPath("$.detail_code").value("SUPERVISOR_SELF_REVIEW_FORBIDDEN"));
        assertThat(owner()).isEqualTo(shopA);
        approve(superior, review, "approved").andExpect(status().isOk());

        assertThat(owner()).isEqualTo(shopB);
        assertThat(item()).isNull();
        assertThat(column("status", id)).isEqualTo("approved");
        assertThat(column("decided_by", id)).isEqualTo(user("sup"));
        assertThat(events("requested", id)).isEqualTo(1);
        assertThat(events("approved", id)).isEqualTo(1);
        String name = "申请员工" + System.nanoTime() % 1_000_000;
        jdbc.update("INSERT INTO staff_profiles(id,project_id,user_id,name,registration_status,status,created_at,updated_at)"
                + " VALUES(?,?,?,?,'approved','active',now(),now())", "sp435r2_" + s, complexA, user("req"), piiCipher.encrypt(name));
        mockMvc.perform(get(url()).with(requester)).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.items[*].id", contains(id)))
                .andExpect(jsonPath("$.data.items[0].requested_by_name").value(name));
    }

    /** ②：待批期间再提 409；驳回后项目不变、申请记驳回，可以重新提交。 */
    @Test
    void rejectLeavesProjectAndPendingBlocksResubmit() throws Exception {
        String first = idOf(change(requester, "j1", shopB, "原商户退场换乙接手").andExpect(status().isOk()));
        change(requester, "j2", shopB, "原商户退场换乙接手").andExpect(status().isConflict())
                .andExpect(jsonPath("$.detail_code").value("AMUSEMENT_PROJECT_MERCHANT_CHANGE_PENDING"));

        approve(superior, reviewOf(first), "rejected").andExpect(status().isOk());
        assertThat(column("status", first)).isEqualTo("rejected");
        assertThat(owner()).isEqualTo(shopA);
        assertThat(item()).isEqualTo(item);

        change(requester, "j3", shopB, "原商户退场换乙接手").andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value("pending_approval"));
    }

    /** ③：最高权限本人提交即生效，不建复核单，留痕标明本人发起；理由为空照样 400。 */
    @Test
    void masterSelfSubmitTakesEffectImmediately() throws Exception {
        String id = idOf(change(master(), "m1", shopB, "原商户退场换乙接手").andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value("approved")));
        assertThat(owner()).isEqualTo(shopB);
        assertThat(item()).isNull();
        assertThat(column("review_id", id)).isNull();
        assertThat(column("decided_by", id)).isEqualTo(SessionIssuer.MASTER_USER_ID);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM supervisor_review_decisions WHERE object_type = ? AND object_id = ?", Integer.class,
                "amusement_project_merchant_change_request", id)).isZero();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM audit_events WHERE event_name = 'amusement.project.merchant_change.approved'"
                + " AND business_id = ? AND metadata->>'master_self_initiated' = 'true'", Integer.class, id)).isEqualTo(1);

        change(master(), "m2", shopA, "  ").andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.detail_code").value("VALIDATION_FAILED"));
        assertThat(owner()).isEqualTo(shopB);
    }

    /** ④：商户账号 403；新商户不是游乐业态 400；缺新商户、理由为空 400；都不落申请、项目不变。 */
    @Test
    void rejectsMerchantAccountAndInvalidTargets() throws Exception {
        change(merchantA, "x1", shopB, "理由").andExpect(status().isForbidden())
                .andExpect(jsonPath("$.detail_code").value("PLATFORM_SCOPE_REQUIRED"));
        change(requester, "x2", bar, "理由").andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.detail_code").value("AMUSEMENT_PROJECT_MERCHANT_INVALID"));
        change(requester, "x3", null, "理由").andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.detail_code").value("VALIDATION_FAILED"))
                .andExpect(jsonPath("$.message").value("商户未填写"));
        change(requester, "x4", shopB, "  ").andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.detail_code").value("VALIDATION_FAILED"));
        assertThat(requests()).isZero();
        assertThat(owner()).isEqualTo(shopA);
    }

    /**
     * ⑤：够不到项目所在综合体的平台员工 403，同一请求编号重放仍 403；已成功的请求编号在项目移出本人范围后重放同样 403（范围闸在幂等之前，
     * 挪到幂等之后会直接返回第一次的结果）。
     */
    @Test
    void outOfReachStaffForbiddenBeforeIdempotency() throws Exception {
        change(far, "f1", shopB, "理由").andExpect(status().isForbidden())
                .andExpect(jsonPath("$.detail_code").value("PROJECT_SCOPE_MISMATCH"));
        change(far, "f1", shopB, "理由").andExpect(status().isForbidden())
                .andExpect(jsonPath("$.detail_code").value("PROJECT_SCOPE_MISMATCH"));
        assertThat(requests()).isZero();

        change(requester, "f2", shopB, "理由").andExpect(status().isOk());
        jdbc.update("UPDATE merchants SET project_id = ? WHERE id = ?", complexB, shopA);
        change(requester, "f2", shopB, "理由").andExpect(status().isForbidden())
                .andExpect(jsonPath("$.detail_code").value("PROJECT_SCOPE_MISMATCH"));
    }

    /**
     * ⑥：核销记录按核销当时的项目所属商户归属（第十八批裁决 99②「只管改了以后新发生的核销和结算，之前的不动」）：改正生效前的核销仍在原商户账号的
     * 核销记录里、新商户看不到；生效后的核销相反。核销经正路落库方法 saveVerification 写入，查看走真实接口。
     * 原商户已查不到该项目（项目列表跟项目现商户走），改前那笔核销自带项目名 project_name，页面据此写名称不写编号（已定原则 19、已-15）。
     */
    @Test
    void verificationVisibilityFollowsMerchantAtVerification() throws Exception {
        jdbc.update("INSERT INTO role_permissions(role_id,permission_code) VALUES(?, 'amusement.verification.view')", "role_435r2_" + s);
        RequestPostProcessor merchantB = account("mb", complexA, shopB, "role_435r2_" + s);
        Instant now = Instant.now();
        String session = "as435r2_" + s;
        amusements.saveSession(new AmusementSessionRecord(session, project, now, now.plusSeconds(3600), 20, 0, 0, "open", List.of(), now, now));
        String before = verification("vb", session);
        change(master(), "v1", shopB, "原商户退场换乙接手").andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value("approved"));
        String after = verification("va", session);

        for (String query : List.of("", "?projectId=" + project)) {
            mockMvc.perform(get("/api/v1/amusement/verifications" + query).with(merchantA)).andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.items[*].id", contains(before)))
                    .andExpect(jsonPath("$.data.items[0].project_name").value("旋转木马" + s));
            mockMvc.perform(get("/api/v1/amusement/verifications" + query).with(merchantB)).andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.items[*].id", contains(after)));
        }
    }

    /**
     * ⑦：改正生效时，指定本项目、提供方为原商户的游乐权益模板一并改为新商户、模板上的内部结算价目录条目清掉，被改模板与原条目记进生效留痕
     * （规矩 39「挂在旧归属上的引用（如内部结算价）清掉、按新归属重配」）；已售出的权益不动，之后经真实出票接口新出的权益记新商户（规矩 39「只对
     * 生效之后新发生的业务有效」）。修复前模板不变：断言红。
     */
    @Test
    void templatesOfProjectFollowNewMerchantOnEffect() throws Exception {
        jdbc.update("INSERT INTO role_permissions(role_id,permission_code) VALUES(?, 'ticket.ticket.issue')", "role_435r2_" + s);
        String template = "et435r2_" + s;
        String templateItem = "sku_et435r2_" + s;
        jdbc.update("INSERT INTO entitlement_templates(id,name,entitlement_type,default_total_times,default_value_cent,status,merchant_id,"
                + "amusement_project_id,catalog_item_code,created_at,updated_at) VALUES(?,?,'amusement',1,0,'active',?,?,?,now(),now())",
                template, "旋转木马游乐权益" + s, shopA, project, templateItem);
        String type = "tt435r2_" + s;
        jdbc.update("INSERT INTO ticket_types(id,ticket_name,base_calendar_price_mode,status,created_at,updated_at) VALUES(?,?,'fixed','active',now(),now())",
                type, "旋转木马游乐票" + s);
        jdbc.update("INSERT INTO ticket_type_entitlements(id,ticket_type_id,entitlement_template_id,quantity,total_times,num_people,created_at,updated_at)"
                + " VALUES(?,?,?,1,1,1,now(),now())", "tte435r2_" + s, type, template);
        String before = issue("ob", type);

        String id = idOf(change(requester, "t1", shopB, "原商户退场换乙接手").andExpect(status().isOk()));
        approve(superior, reviewOf(id), "approved").andExpect(status().isOk());

        assertThat(jdbc.queryForObject("SELECT merchant_id || '/' || COALESCE(catalog_item_code, '-') FROM entitlement_templates WHERE id = ?",
                String.class, template)).isEqualTo(shopB + "/-");
        assertThat(jdbc.queryForObject("SELECT (metadata->'moved_entitlement_templates'->0->>'entitlement_template_id') || '/'"
                + " || (metadata->'moved_entitlement_templates'->0->>'cleared_catalog_item_code') FROM audit_events"
                + " WHERE event_name = 'amusement.project.merchant_change.approved' AND business_id = ?", String.class, id))
                .isEqualTo(template + "/" + templateItem);
        String after = issue("oa", type);
        assertThat(entitlementMerchant(before)).isEqualTo(shopA);
        assertThat(entitlementMerchant(after)).isEqualTo(shopB);
    }

    /**
     * ⑧ 第十八批 DJ 段第 597 条 597-R1（第十八批裁决 104 第 3 题、规矩 48「没批的能撤回：申请人自己撤回，审批人那边的单子一并撤掉」）：申请人撤回
     * 待审批的申请，申请记已撤回；撤回不是审批，不记审批人与审批时间（控制席判定改动 4）；复核单记已撤回、不记已驳回（改动 2，ENUM:282 把已驳回与
     * 提交人自行撤回分开）、没有待审节点，上级再批报复核单不存在；项目所属商户与内部结算价引用都不变，撤回留痕一条；可以重新申请。
     * 修复前没有该接口：状态断言红。
     */
    @Test
    void requesterWithdrawsPendingChangeAndReviewIsWithdrawn() throws Exception {
        String id = idOf(change(requester, "w1", shopB, "建时选错了所属商户").andExpect(status().isOk()));
        String review = reviewOf(id);
        withdraw(requester, id).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.id").value(id))
                .andExpect(jsonPath("$.data.status").value("withdrawn"));
        assertThat(column("decided_by", id)).isNull();
        assertThat(column("decided_at", id)).isNull();
        assertThat(reviewState(review)).isEqualTo("withdrawn/withdrawn/0");
        approve(superior, review, "approved").andExpect(status().isNotFound())
                .andExpect(jsonPath("$.detail_code").value("SUPERVISOR_REVIEW_NOT_FOUND"));
        assertThat(owner()).isEqualTo(shopA);
        assertThat(item()).isEqualTo(item);
        assertThat(events("withdrawn", id)).isEqualTo(1);
        change(requester, "w2", shopB, "建时选错了所属商户").andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value("pending_approval"));
    }

    /**
     * ⑨ 597-R1：上级、同事撤别人的申请 403（只有申请人本人或最高权限能撤回），够不到项目所在综合体的员工 403（范围闸最先），申请与复核单仍待审；
     * 最高权限撤申请人的可以（控制席判定改动 1，规矩 3「它是可以做所有操作的……他不需要任何人批准，可以直接操作」），留痕记最高权限账号。
     */
    @Test
    void onlyRequesterOrMasterMayWithdraw() throws Exception {
        RequestPostProcessor colleague = account("col", complexA, null, "role_435r2_" + s);
        String id = idOf(change(requester, "o1", shopB, "建时选错了所属商户").andExpect(status().isOk()));
        for (RequestPostProcessor other : List.of(superior, colleague)) {
            withdraw(other, id).andExpect(status().isForbidden())
                    .andExpect(jsonPath("$.detail_code").value("AMUSEMENT_PROJECT_MERCHANT_CHANGE_NOT_REQUESTER"))
                    .andExpect(jsonPath("$.message").value("只有申请人本人或最高权限能撤回这条申请"));
        }
        withdraw(far, id).andExpect(status().isForbidden()).andExpect(jsonPath("$.detail_code").value("PROJECT_SCOPE_MISMATCH"));
        assertThat(column("status", id)).isEqualTo("pending_approval");
        assertThat(reviewState(reviewOf(id))).startsWith("pending_review/");

        withdraw(master(), id).andExpect(status().isOk()).andExpect(jsonPath("$.data.status").value("withdrawn"));
        assertThat(reviewState(reviewOf(id))).isEqualTo("withdrawn/withdrawn/0");
        assertThat(jdbc.queryForObject("SELECT actor_id FROM audit_events WHERE event_name = 'amusement.project.merchant_change.withdrawn'"
                + " AND business_id = ?", String.class, id)).isEqualTo(SessionIssuer.MASTER_USER_ID);
    }

    /** ⑩ 597-R1：只有待审批的能撤：已驳回、已撤回、已批准（项目已改挂）、最高权限本人提交即生效的再撤都 409，状态与项目不变；该项目下没有这条申请 404。 */
    @Test
    void onlyPendingChangeIsWithdrawable() throws Exception {
        String rejected = idOf(change(requester, "n1", shopB, "原商户退场换乙接手").andExpect(status().isOk()));
        approve(superior, reviewOf(rejected), "rejected").andExpect(status().isOk());
        String withdrawn = idOf(change(requester, "n2", shopB, "原商户退场换乙接手").andExpect(status().isOk()));
        withdraw(requester, withdrawn).andExpect(status().isOk());
        String approved = idOf(change(requester, "n3", shopB, "原商户退场换乙接手").andExpect(status().isOk()));
        approve(superior, reviewOf(approved), "approved").andExpect(status().isOk());
        for (String id : List.of(rejected, withdrawn, approved)) {
            withdraw(requester, id).andExpect(status().isConflict())
                    .andExpect(jsonPath("$.detail_code").value("AMUSEMENT_PROJECT_MERCHANT_CHANGE_NOT_WITHDRAWABLE"));
        }
        assertThat(column("status", rejected) + "/" + column("status", withdrawn) + "/" + column("status", approved))
                .isEqualTo("rejected/withdrawn/approved");
        assertThat(owner()).isEqualTo(shopB);

        String direct = idOf(change(master(), "n4", shopA, "原商户退场换乙接手").andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value("approved")));
        withdraw(master(), direct).andExpect(status().isConflict())
                .andExpect(jsonPath("$.detail_code").value("AMUSEMENT_PROJECT_MERCHANT_CHANGE_NOT_WITHDRAWABLE"));
        assertThat(owner()).isEqualTo(shopA);
        withdraw(requester, "apmc_none_" + s).andExpect(status().isNotFound())
                .andExpect(jsonPath("$.detail_code").value("AMUSEMENT_PROJECT_MERCHANT_CHANGE_NOT_FOUND"));
    }

    // ── 夹具 ─────────────────────────────────────────────────────────────────────────────────────

    private String verification(String tag, String session) {
        String id = "av435r2_" + tag + "_" + s;
        amusements.saveVerification(AmusementVerificationRecord.entry(id, project, session, "cred435", null, "staff435", "success", null,
                List.of(), Instant.now(), 1, null, null));
        return id;
    }

    /** 已收款的票务订单经后台出票接口（蛇形键）出票，返回订单号。 */
    private String issue(String tag, String type) throws Exception {
        String order = "to435r2_" + tag + "_" + s;
        jdbc.update("INSERT INTO ticket_orders(id,order_no,ticket_type_id,quantity,sales_channel,amount_cent,pay_status,issue_status,status,"
                + "created_at,updated_at) VALUES(?,?,?,1,'web',0,'paid','not_issued','created',now(),now())", order, order, type);
        send(requester, post("/api/v1/ticketing/orders/" + order + "/issue"), "{\"idempotency_key\":\"iss435-" + tag + "-" + s
                + "\",\"reason\":\"客人在前台补票\"}").andExpect(status().isOk());
        return order;
    }

    private String entitlementMerchant(String order) {
        return jdbc.queryForObject("SELECT merchant_id FROM issued_entitlements WHERE order_id = ?", String.class, order);
    }

    private String url() {
        return "/api/v1/amusement/projects/" + project + "/merchant-change-requests";
    }

    /** 前端提交形状：新所属游乐商户、理由；merchantId 为空时不带该键。 */
    private ResultActions change(RequestPostProcessor who, String key, String merchantId, String reason) throws Exception {
        String merchant = merchantId == null ? "" : ",\"merchant_id\":\"" + merchantId + "\"";
        return send(who, post(url()), "{\"idempotency_key\":\"apmc-" + key + "-" + s + "\",\"reason\":\"" + reason + "\"" + merchant + "}");
    }

    private ResultActions approve(RequestPostProcessor who, String review, String decision) throws Exception {
        return send(who, post("/api/v1/platform/supervisor-review/" + review + "/approve"), "{\"decision\":\"" + decision
                + "\",\"comment\":\"已核对\",\"idempotency_key\":\"ap_" + UUID.randomUUID() + "\"}");
    }

    /** 前端撤回形状：POST …/merchant-change-requests/{request_id}/withdraw，请求体为空对象。 */
    private ResultActions withdraw(RequestPostProcessor who, String requestId) throws Exception {
        return send(who, post(url() + "/" + requestId + "/withdraw"), "{}");
    }

    private ResultActions send(RequestPostProcessor who, MockHttpServletRequestBuilder request, String body) throws Exception {
        return mockMvc.perform(request.with(who).contentType(MediaType.APPLICATION_JSON).content(body));
    }

    private String idOf(ResultActions result) throws Exception {
        return JsonPath.read(result.andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8), "$.data.id");
    }

    private String reviewOf(String requestId) {
        return column("review_id", requestId);
    }

    /** 复核单状态／结论／待审节点数，如 withdrawn/withdrawn/0。 */
    private String reviewState(String review) {
        return jdbc.queryForObject("SELECT d.review_status || '/' || COALESCE(d.decision, '-') || '/' || (SELECT count(*) FROM supervisor_review_nodes n"
                + " WHERE n.review_id = d.review_id AND n.status = 'pending') FROM supervisor_review_decisions d WHERE d.review_id = ?", String.class, review);
    }

    private String column(String name, String requestId) {
        return jdbc.queryForObject("SELECT " + name + " FROM amusement_project_merchant_change_requests WHERE id = ?", String.class, requestId);
    }

    private int requests() {
        return jdbc.queryForObject("SELECT count(*) FROM amusement_project_merchant_change_requests WHERE amusement_project_id = ?", Integer.class,
                project);
    }

    private int events(String suffix, String requestId) {
        return jdbc.queryForObject("SELECT count(*) FROM audit_events WHERE event_name = ? AND business_id = ?", Integer.class,
                "amusement.project.merchant_change." + suffix, requestId);
    }

    private String owner() {
        return jdbc.queryForObject("SELECT merchant_id FROM amusement_projects WHERE id = ?", String.class, project);
    }

    private String item() {
        return jdbc.queryForObject("SELECT catalog_item_code FROM amusement_projects WHERE id = ?", String.class, project);
    }

    private void merchant(String id, String name, String type) {
        jdbc.update("INSERT INTO merchants (id, merchant_name, merchant_type, project_id, status, created_at, updated_at)"
                + " VALUES (?, ?, ?, ?, 'active', now(), now())", id, name, type, complexA);
    }

    private String role() {
        String role = "role_435r2_" + s;
        jdbc.update("INSERT INTO roles(id,role_name,description,data_scope,status,created_at) VALUES(?,?,'改正所属商户回归','project','active',now())",
                role, "改正所属商户回归角色" + System.nanoTime());
        jdbc.update("INSERT INTO role_permissions(role_id,permission_code) SELECT ?,permission_code FROM permissions WHERE permission_code IN("
                + "'amusement.session.manage','amusement.session.view','governance.supervisor_review.view','governance.supervisor_review.approve')", role);
        return role;
    }

    private RequestPostProcessor account(String tag, String complex, String merchantId, String role) {
        String userId = user(tag);
        jdbc.update("INSERT INTO access_users(id,username,account_type,organization_id,merchant_id,status,created_at) VALUES(?,?,'staff',?,?,'active',now())",
                userId, userId, complex, merchantId);
        jdbc.update("INSERT INTO user_roles(user_id,role_id) VALUES(?,?)", userId, role);
        jdbc.update("INSERT INTO staff_level_assignments(user_id,staff_level_id,organization_id) VALUES(?,'lvl_m3_upper',?)", userId, complex);
        return session(new AccessActor(userId, userId, "staff", complex, merchantId, "active"));
    }

    /** 持授权 U 盘密钥的最高权限本人（生产会话形状：master_authority，所属公司 platform-company）。 */
    private RequestPostProcessor master() {
        return session(new AccessActor(SessionIssuer.MASTER_USER_ID, SessionIssuer.MASTER_USERNAME, SessionIssuer.MASTER_ACCOUNT_TYPE,
                "platform-company", null, "active"));
    }

    private RequestPostProcessor session(AccessActor actor) {
        return request -> {
            request.addHeader("X-Terminal-Type", "web");
            return authentication(new UsernamePasswordAuthenticationToken(actor, null,
                    List.of(new SimpleGrantedAuthority("ROLE_P0_STAFF")))).postProcessRequest(request);
        };
    }

    private String user(String tag) {
        return "usr_435r2_" + tag + "_" + s;
    }
}
