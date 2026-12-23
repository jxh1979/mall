package com.complex.platform.ticketing;

// 文件版本：V0.01

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import com.complex.platform.support.WebLoginFixture;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.charset.StandardCharsets;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.RequestPostProcessor;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * prod 档通票用例的公共造数（第 510、581、762、764 条；调用方 @Transactional 回滚，不清理）：娱乐平台公司提交人与其直接上级审批人真实网页登录，
 * 按组合配置写入顺序建票、建权益模板、配权益、发布、审批，全走后台接口。
 */
final class TicketPassWebFixture {

    static final String ENT = "be_ent_platform";
    private static final String TICKETING = "/api/v1/ticketing/";

    final String s = String.valueOf(System.nanoTime());
    final WebLoginFixture web;
    final String approverId = "usr_tpw_a_" + s;
    final RequestPostProcessor submitter;
    final RequestPostProcessor approver;

    private final MockMvc mockMvc;
    private final JdbcTemplate jdbc;
    private final PlatformTransactionManager transactions;
    private final ObjectMapper json = new ObjectMapper();
    private int seq;

    TicketPassWebFixture(MockMvc mockMvc, JdbcTemplate jdbc, PlatformTransactionManager transactions) throws Exception {
        this.mockMvc = mockMvc;
        this.jdbc = jdbc;
        this.transactions = transactions;
        this.web = new WebLoginFixture(mockMvc, jdbc);
        String submitterId = "usr_tpw_s_" + s;
        submitter = web.staff(submitterId, "staff", ENT, null, "ticket.product.manage", "ticket.product.view", "ticket.entitlement.manage",
                "governance.supervisor_review.view", "governance.supervisor_review.approve");
        approver = web.staff(approverId, "staff", ENT, null, "ticket.product.publish.approve", "governance.supervisor_review.view",
                "governance.supervisor_review.approve");
        jdbc.update("UPDATE roles SET data_scope = 'platform' WHERE id = ?", "role_" + submitterId);
        jdbc.update("UPDATE roles SET data_scope = 'platform', view_all_projects = TRUE WHERE id = ?", "role_" + approverId);
        jdbc.update("INSERT INTO staff_level_assignments (user_id, staff_level_id, organization_id) VALUES (?, 'lvl_m3_upper', ?)", approverId, ENT);
        jdbc.update("INSERT INTO org_hierarchy (user_id, superior_id) VALUES (?, ?)", submitterId, approverId);
    }

    String project(String label) {
        String id = "prj_tpw_" + (++seq) + "_" + s;
        jdbc.update("INSERT INTO projects (id, venue_type, name, status, created_at, updated_at) VALUES (?, 'complex', ?, 'active', now(), now())",
                id, label + s);
        return id;
    }

    /** 商户档案；业态为酒吧的另配一杯赠酒商品（引用已生效内部结算价目录条目，发布闸要）。 */
    String merchant(String label, String type, String project) {
        String id = "mch_tpw_" + (++seq) + "_" + s;
        jdbc.update("INSERT INTO merchants (id, merchant_name, merchant_type, status, project_id, created_at, updated_at)"
                + " VALUES (?, ?, ?, 'active', ?, now(), now())", id, label + s, type, project);
        if ("bar".equals(type)) {
            jdbc.update("INSERT INTO internal_price_catalog (id, item_code, merchant_id, category, item_name, price_cent, status, is_draft,"
                    + " updated_by, created_at, updated_at) VALUES (?, ?, ?, 'beverage', '赠酒一杯', 2000, 'active', FALSE, 'seed_tpw', now(), now())",
                    "sku_" + id, "sku_" + id, id);
            jdbc.update("INSERT INTO bar_products (id, bar_id, product_name, product_type, price_cent, currency, inventory_item_id,"
                    + " stock_location_id, stock_deduction_required, status, internal_settlement_price_cent, catalog_item_code, created_at, updated_at)"
                    + " VALUES (?, ?, '赠酒一杯', 'beverage', 3800, 'CNY', NULL, 'default', FALSE, 'active', 2000, ?, now(), now())",
                    "bp_" + id, id, "sku_" + id);
        }
        return id;
    }

    /** 建票（日历价三档同价、不打折）；extra 为追加的 JSON 字段（以逗号开头），没有传空串。 */
    MvcResult create(RequestPostProcessor who, String name, long priceCent, String extra) throws Exception {
        return write(who, "ticket-types", ("\"ticket_name\": \"%s\", \"base_calendar_price_mode\": \"weekday_weekend_holiday\", \"weekday_price_cent\": %d,"
                + " \"weekend_price_cent\": %d, \"holiday_price_cent\": %d, \"stock_required\": false, \"combo_discount_rate\": 100%s")
                .formatted(name + s, priceCent, priceCent, priceCent, extra));
    }

    String type(String name, long priceCent, String extra) throws Exception {
        return data(create(submitter, name, priceCent, extra)).path("id").asText();
    }

    String template(String merchant, String name, String type) throws Exception {
        return data(write(submitter, "entitlement-templates", ("\"name\": \"%s\", \"entitlement_type\": \"%s\", \"default_total_times\": 1,"
                + " \"default_value_cent\": 0, \"status\": \"active\", \"merchant_id\": \"%s\", \"bar_item_ref\": %s")
                .formatted(name + (++seq) + s, type, merchant, "gift_drink".equals(type) ? "\"bp_" + merchant + "\"" : "null"))).path("id").asText();
    }

    /** 配一份权益；票面价 0 的记平台出资。 */
    MvcResult bind(String type, String template, long componentPriceCent) throws Exception {
        return write(submitter, "ticket-types/" + type + "/entitlements", ("\"entitlement_template_id\": \"%s\", \"quantity\": 1, \"total_times\": 1,"
                + " \"num_people\": 1, \"component_price_cent\": %d, \"cost_bearer\": %s")
                .formatted(template, componentPriceCent, componentPriceCent == 0L ? "\"platform_funded\"" : "null"));
    }

    /** 给票配一家酒吧的有价入场（priceCent）与一杯平台出资赠酒，返回入场模板。 */
    String bindBar(String type, String bar, long priceCent) throws Exception {
        String entry = template(bar, "酒吧入场", "entry");
        data(bind(type, entry, priceCent));
        data(bind(type, template(bar, "平台赠酒", "gift_drink"), 0L));
        return entry;
    }

    MvcResult publish(String type) throws Exception {
        return publish(submitter, type);
    }

    MvcResult publish(RequestPostProcessor who, String type) throws Exception {
        return write(who, "ticket-types/" + type + "/publish", "\"reason\": \"配好上架\", \"final_approver_id\": \"" + approverId + "\"");
    }

    /** 提交上架并由审批人批准，票种即上架。 */
    void publishAndApprove(String type) throws Exception {
        data(publish(type));
        approve(type);
        assertThat(jdbc.queryForObject("SELECT status FROM ticket_types WHERE id = ?", String.class, type)).isEqualTo("published");
    }

    void approve(String type) throws Exception {
        String review = jdbc.queryForObject("SELECT review_id FROM ticket_type_rule_versions WHERE ticket_type_id = ? AND status = 'pending_review'",
                String.class, type);
        data(mockMvc.perform(post("/api/v1/platform/supervisor-review/" + review + "/approve").with(approver).contentType(MediaType.APPLICATION_JSON)
                .content("{\"decision\": \"approved\", \"comment\": \"已核对\", \"idempotency_key\": \"tpw-ap-" + (++seq) + "-" + s + "\"}")).andReturn());
    }

    /** 票务写接口：路径相对 /api/v1/ticketing/，自动带幂等键。 */
    MvcResult write(RequestPostProcessor who, String path, String fields) throws Exception {
        return mockMvc.perform(post(TICKETING + path).with(who).contentType(MediaType.APPLICATION_JSON)
                .content("{\"idempotency_key\": \"tpw-" + (++seq) + "-" + s + "\", " + fields + "}")).andReturn();
    }

    JsonNode data(MvcResult result) throws Exception {
        assertThat(result.getResponse().getStatus()).as(text(result)).isEqualTo(200);
        return json.readTree(text(result)).path("data");
    }

    /** 预期 409 的请求放进保存点发（失败会让测试事务标只回滚，同 PassPoolOverflowGateProdTests.isolated），断言错误码与文案片段，返回文案。 */
    String assertConflict(Call call, String detailCode, String... parts) {
        TransactionTemplate savepoint = new TransactionTemplate(transactions);
        savepoint.setPropagationBehavior(TransactionDefinition.PROPAGATION_NESTED);
        MvcResult result = savepoint.execute(tx -> {
            try {
                MvcResult sent = call.send();
                tx.setRollbackOnly();
                return sent;
            } catch (Exception error) {
                throw new IllegalStateException(error);
            }
        });
        try {
            assertThat(result.getResponse().getStatus()).as(text(result)).isEqualTo(409);
            JsonNode body = json.readTree(text(result));
            assertThat(body.path("detail_code").asText()).isEqualTo(detailCode);
            assertThat(body.path("message").asText()).contains(parts);
            return body.path("message").asText();
        } catch (java.io.IOException error) {
            throw new IllegalStateException(error);
        }
    }

    interface Call {
        MvcResult send() throws Exception;
    }

    private static String text(MvcResult result) throws java.io.UnsupportedEncodingException {
        return result.getResponse().getContentAsString(StandardCharsets.UTF_8);
    }
}
