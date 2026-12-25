package com.complex.platform.support;

// 文件版本：V0.03

import static org.assertj.core.api.Assertions.assertThat;

import com.complex.platform.common.LocalZone;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders;
import org.springframework.test.web.servlet.request.RequestPostProcessor;

/**
 * 第十八批 DV 段（第 582 条 582-R1 起建，后续各组复用）合同真实流水的 prod 档夹具：项目、合同主体（对方公司）、商户、本项目三类合同审批模板
 * （新建、变更、到期终止；主线默认最终审批人＝总经理，三条平行线）、组织层级（起草人→经理→总经理）与三条平行审批线（起点人→该线最终审批人，
 * approval_lines.entry_user_id 随测试事务回滚），造法同 ContractApprovalChainJdbcIntegrationTests；人员一律经 {@link WebLoginFixture#staff}
 * 建号并真实网页登录。起草、提交、逐节点审批（POST /api/v1/platform/supervisor-review/{review_id}/approve）、生效、退租都走真实接口、蛇形键。
 * 起草人另持招商码（意向关键阶段由直接上级经理确认）与变更、结算码。只在 @Transactional 测试里用（夹具随测试回滚）。
 */
public final class ContractProdFlowFixture {

    public static final List<String> LINE_CODES = List.of("business_review", "finance_review", "legal_review");
    public static final long BASE_RENT_CENT = 100000L;

    private final MockMvc mockMvc;
    private final JdbcTemplate jdbc;
    private final ObjectMapper json;
    private final WebLoginFixture web;
    private final String s = String.valueOf(System.nanoTime());
    private final Map<String, RequestPostProcessor> sessions = new HashMap<>();
    private final Map<String, String> lineFinal = new LinkedHashMap<>();
    private int seq;

    public final String project;
    public final String subject;
    public final String merchant;
    public final String gm;
    public final RequestPostProcessor drafter;

    public ContractProdFlowFixture(MockMvc mockMvc, JdbcTemplate jdbc, ObjectMapper json) throws Exception {
        this.mockMvc = mockMvc;
        this.jdbc = jdbc;
        this.json = json;
        this.web = new WebLoginFixture(mockMvc, jdbc);
        project = "prj_cpf_" + s;
        subject = "be_cpf_" + s;
        merchant = "mch_cpf_" + s;
        jdbc.update("INSERT INTO projects (id, venue_type, name, status, created_at, updated_at) VALUES (?, 'complex', ?, 'active', now(), now())",
                project, "合同流水综合体" + s);
        jdbc.update("INSERT INTO business_entities (id, entity_name, entity_role, status, created_at, updated_at)"
                + " VALUES (?, ?, 'management_company', 'active', now(), now())", subject, "合同流水对方公司" + s);
        jdbc.update("INSERT INTO business_entity_projects (business_entity_id, project_id) VALUES (?, ?)", subject, project);
        jdbc.update("INSERT INTO merchants (id, merchant_name, merchant_type, cooperation_form, business_entity_id, project_id, status, created_at,"
                + " updated_at) VALUES (?, ?, 'catering', 'lease', ?, ?, 'active', now(), now())", merchant, "合同流水商户" + s, subject, project);
        String drafterId = user("dr", "contract.draft.manage", "contract.lifecycle.activate", "contract.change.manage",
                "contract.settlement.manage", "leasing.lead.manage", "leasing.intent.manage", "leasing.convert");
        String manager = user("mg", "governance.supervisor_review.approve");
        gm = user("gm", "governance.supervisor_review.approve");
        superior(drafterId, manager);
        superior(manager, gm);
        for (String code : LINE_CODES) {
            String entry = user(code.substring(0, 3) + "e", "governance.supervisor_review.approve");
            String fin = user(code.substring(0, 3) + "f", "governance.supervisor_review.approve");
            superior(entry, fin);
            jdbc.update("UPDATE approval_lines SET entry_user_id = ? WHERE line_code = ?", entry, code);
            lineFinal.put(code, fin);
        }
        for (String type : List.of("new", "change", "expiry_termination")) {
            jdbc.update("INSERT INTO contract_approval_flows (id, project_id, contract_type, name, active, default_final_approver_id)"
                    + " VALUES (?, ?, ?, ?, true, ?)", "caf_cpf_" + type + "_" + s, project, type, "合同流水·" + type, gm);
        }
        drafter = sessions.get(drafterId);
    }

    /** 营业日（北京时间当天）。 */
    public static LocalDate businessDate() {
        return LocalDate.now(LocalZone.ID);
    }

    /** 本项目另一个员工账号（如看板账号），真实网页登录。 */
    public RequestPostProcessor staff(String tag, String... permissions) throws Exception {
        return sessions.get(user(tag, permissions));
    }

    /** 本项目另一家在营商户。 */
    public String tenant(String name) {
        String id = "mch_cpf_" + (++seq) + "_" + s;
        jdbc.update("INSERT INTO merchants (id, merchant_name, merchant_type, cooperation_form, business_entity_id, project_id, status, created_at,"
                + " updated_at) VALUES (?, ?, 'catering', 'lease', ?, ?, 'active', now(), now())", id, name, subject, project);
        return id;
    }

    /** 本项目商铺（可租）。 */
    public String shop(String tag, int areaSqm) {
        return space(tag, "shop", areaSqm);
    }

    /** 本项目某类空间（shop 商铺、booth 摊位、parking 车位）。 */
    public String space(String tag, String type, int areaSqm) {
        String id = "sp_cpf_" + tag + "_" + s;
        jdbc.update("INSERT INTO spaces (id, space_name, space_type, floor_no, area_square_meter, polygon_points, status, project_id, created_at,"
                + " updated_at) VALUES (?, ?, ?, '1F', ?, '[]'::jsonb, 'active', ?, now(), now())", id, "合同流水铺位" + tag + s, type, areaSqm, project);
        return id;
    }

    // ---------- 合同流水 ----------

    /** 合同工作台起草（月租 1000 元，所租铺位随起草绑定），返回合同号。 */
    public String draft(LocalDate effective, LocalDate expiry, String... spaceIds) throws Exception {
        return draft(Map.of("base_rent_cent", BASE_RENT_CENT), effective, expiry, spaceIds);
    }

    /** 同上，租金条款自定（如每平米计租）。 */
    public String draft(Map<String, Object> rentTerms, LocalDate effective, LocalDate expiry, String... spaceIds) throws Exception {
        return draftFor(merchant, rentTerms, effective, expiry, spaceIds);
    }

    /** 同上，签给指定商户（如 {@link #tenant} 建的另一家店）。 */
    public String draftFor(String merchant, Map<String, Object> rentTerms, LocalDate effective, LocalDate expiry, String... spaceIds)
            throws Exception {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("idempotency_key", key("draft"));
        body.put("merchant_id", merchant);
        body.put("contract_subject_id", subject);
        body.put("settlement_subject_id", subject);
        body.put("effective_date", effective.toString());
        body.put("expiry_date", expiry.toString());
        body.put("rent_terms", rentTerms);
        body.put("project_id", project);
        body.put("space_ids", List.of(spaceIds));
        return post(drafter, "/api/v1/contracts", body).path("id").asText();
    }

    /** 提交审批（主线最终审批人＝总经理，三条平行线各指定该线最终审批人），返回复核单号。 */
    public String submit(String contractId) throws Exception {
        return post(drafter, "/api/v1/contracts/" + contractId + "/submit", Map.of("idempotency_key", key("submit"),
                "final_approver_id", gm, "parallel_lines", parallelLines(), "reason", "提交审批")).path("review_id").asText();
    }

    public RequestPostProcessor approver(String id) {
        return sessions.get(id);
    }

    /** 复核单各节点按线、按序由各自审批人逐个通过。 */
    public void approveAll(String reviewId) throws Exception {
        for (String approver : jdbc.queryForList("SELECT approver_id FROM supervisor_review_nodes WHERE review_id = ? AND status = 'pending'"
                + " ORDER BY line_code, seq", String.class, reviewId)) {
            decide(approver, reviewId, "approved");
        }
    }

    /** 主线第一个节点驳回（整单退回起草）。 */
    public void reject(String reviewId) throws Exception {
        decide(jdbc.queryForObject("SELECT approver_id FROM supervisor_review_nodes WHERE review_id = ? AND line_code = 'main' AND seq = 1",
                String.class, reviewId), reviewId, "rejected");
    }

    /** 生效（填所租铺位）。 */
    public JsonNode activate(String contractId, String... spaceIds) throws Exception {
        return post(drafter, "/api/v1/contracts/" + contractId + "/activate", Map.of("idempotency_key", key("activate"),
                "space_ids", List.of(spaceIds)));
    }

    /** 按退租日发起退租变更、齐单核对（无缺件），再逐级审批到终审落账。 */
    public void moveOut(String contractId, LocalDate moveOutDate) throws Exception {
        String reviewId = post(drafter, "/api/v1/contracts/" + contractId + "/changes", Map.of("idempotency_key", key("moveout"),
                "change_type", "move_out", "payload", Map.of("move_out_date", moveOutDate.toString()), "final_approver_id", gm,
                "parallel_lines", parallelLines(), "reason", "到期前退租")).path("review_id").asText();
        String settlement = null;
        for (JsonNode item : get(drafter, "/api/v1/contracts/" + contractId + "/settlements").path("items")) {
            if ("pending_settlement".equals(item.path("status").asText())) {
                settlement = item.path("id").asText();
            }
        }
        assertThat(settlement).as("退租发起即开待结算单").isNotNull();
        post(drafter, "/api/v1/contracts/settlements/" + settlement + "/documents-check", Map.of("idempotency_key", key("docs")));
        approveAll(reviewId);
    }

    // ---------- 请求 ----------

    /** POST，断言 200（失败时带响应体），返回 data。 */
    public JsonNode post(RequestPostProcessor who, String path, Map<String, Object> body) throws Exception {
        return ok(MockMvcRequestBuilders.post(path).contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsString(body)), who, path);
    }

    /** GET，断言 200（失败时带响应体），返回 data。 */
    public JsonNode get(RequestPostProcessor who, String path) throws Exception {
        return ok(MockMvcRequestBuilders.get(path), who, path);
    }

    public String key(String tag) {
        return "cpf-" + tag + "-" + s + "-" + (++seq);
    }

    private JsonNode ok(MockHttpServletRequestBuilder request, RequestPostProcessor who, String path) throws Exception {
        MvcResult result = mockMvc.perform(request.with(who)).andReturn();
        String text = result.getResponse().getContentAsString(StandardCharsets.UTF_8);
        assertThat(result.getResponse().getStatus()).as("%s → %s", path, text).isEqualTo(200);
        return json.readTree(text).path("data");
    }

    private void decide(String approver, String reviewId, String decision) throws Exception {
        post(sessions.get(approver), "/api/v1/platform/supervisor-review/" + reviewId + "/approve", Map.of("idempotency_key", key("decide"),
                "decision", decision, "comment", "approved".equals(decision) ? "同意" : "条款需调整"));
    }

    public List<Map<String, Object>> parallelLines() {
        return LINE_CODES.stream().<Map<String, Object>>map(code -> Map.of("line_code", code, "final_approver_id", lineFinal.get(code))).toList();
    }

    private String user(String tag, String... permissions) throws Exception {
        String id = "u_cpf_" + tag + "_" + s;
        sessions.put(id, web.staff(id, "staff", project, null, permissions));
        return id;
    }

    private void superior(String userId, String superiorId) {
        jdbc.update("INSERT INTO org_hierarchy (user_id, superior_id) VALUES (?, ?)", userId, superiorId);
    }
}
