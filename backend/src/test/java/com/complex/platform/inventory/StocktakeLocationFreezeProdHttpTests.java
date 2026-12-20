package com.complex.platform.inventory;

// 文件版本：V0.01

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.complex.platform.support.WebLoginFixture;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.RequestPostProcessor;
import org.springframework.transaction.annotation.Transactional;

/** 第 576 条：库房盘点冻结其已建档库位，其他库房和已结束的盘点不受影响。 */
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
@Transactional
class StocktakeLocationFreezeProdHttpTests {

    @DynamicPropertySource
    static void masterPublicKey(DynamicPropertyRegistry registry) {
        WebLoginFixture.masterPublicKey(registry);
    }

    @Autowired private MockMvc mvc;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private ObjectMapper json;
    @Autowired private InventoryRepository repository;

    private final String suffix = String.valueOf(System.nanoTime());
    private final String project = "project_" + suffix, merchant = "merchant_" + suffix, borrower = "borrower_" + suffix;
    private final String item = "item_" + suffix, warehouse = "wh_" + suffix, shelf = "loc_" + suffix;
    private final String code = "trace_" + suffix;
    private WebLoginFixture login;
    private RequestPostProcessor keeper;

    @BeforeEach
    void seed() throws Exception {
        String entity = "be_" + suffix;
        jdbc.update("INSERT INTO projects(id,venue_type,name,status,created_at,updated_at) VALUES(?,'mall','盘点冻结综合体','active',now(),now())", project);
        jdbc.update("INSERT INTO business_entities(id,entity_name,entity_role,status,created_at,updated_at) VALUES(?,'盘点主体','project_company','active',now(),now())", entity);
        jdbc.update("INSERT INTO business_entity_projects(business_entity_id,project_id) VALUES(?,?)", entity, project);
        for (String m : List.of(merchant, borrower)) {
            jdbc.update("INSERT INTO merchants(id,merchant_name,merchant_type,business_entity_id,project_id,status,created_at,updated_at)"
                    + " VALUES(?,?,'retail',?,?,'active',now(),now())", m, m.equals(merchant) ? "出借门店" : "借入门店", entity, project);
            jdbc.update("INSERT INTO contracts(id,merchant_id,contract_subject_id,settlement_subject_id,effective_date,expiry_date,lifecycle_status,allowed_business_scope,created_at,updated_at)"
                    + " VALUES(?,?,?,?,current_date-1,current_date+365,'effective','[\"inventory\",\"finance\"]'::jsonb,now(),now())", "ct_" + m, m, entity, entity);
        }
        jdbc.update("INSERT INTO inventory_items(id,item_name,item_type,unit,min_quantity,status,merchant_id,created_at,updated_at,non_consumable)"
                + " VALUES(?,'音响','equipment','台',0,'active',?,now(),now(),true)", item, merchant);
        jdbc.update("INSERT INTO inventory_trace_codes(id,trace_code,item_id,merchant_id,owner_type,owner_id) VALUES(?,?,?,?,'merchant',?)",
                "tc_" + suffix, code, item, merchant, merchant);
        for (String tag : List.of("", "_2")) {
            jdbc.update("INSERT INTO warehouses(id,project_id,warehouse_type,name,status,merchant_id) VALUES(?,?,'bar',?,'active',?)",
                    warehouse + tag, project, tag.isEmpty() ? "一号库" : "二号库", merchant);
            jdbc.update("INSERT INTO warehouse_locations(id,warehouse_id) VALUES(?,?)", shelf + tag, warehouse + tag);
            repository.atomicIncreaseStockBalance(item, shelf + tag, 5, "balance_" + suffix + tag, merchant, warehouse + tag, project);
        }
        repository.saveStockMovement(new StockMovementRecord("movement_" + suffix, "inbound", item, null, shelf, 1,
                1_000L, null, "purchase_request", "pr_" + suffix, null, null, List.of(), "completed",
                Instant.now().minusSeconds(60), merchant), project);
        login = new WebLoginFixture(mvc, jdbc);
        keeper = login.staff("warehouse_" + suffix, "staff", project, merchant, "inventory.stock.move", "inventory.stock.adjust",
                "inventory.transfer_order.manage", "inventory.stocktake.create", "evidence.attachment.create");
    }

    private ResultActions call(RequestPostProcessor actor, String path, Map<String, ?> body) throws Exception {
        Map<String, Object> data = new LinkedHashMap<>(body);
        data.put("idempotency_key", UUID.randomUUID().toString());
        return mvc.perform(post("/api/v1/inventory/" + path).with(actor).contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsBytes(data)));
    }

    private RequestPostProcessor supervisor() throws Exception {
        var boss = login.staff("boss_" + suffix, "staff", project, merchant, "governance.supervisor_review.approve",
                "governance.supervisor_review.view");
        jdbc.update("INSERT INTO org_hierarchy(user_id,superior_id) VALUES(?,?)", "warehouse_" + suffix, "boss_" + suffix);
        return boss;
    }

    private ResultActions requestShelf(String destination, String location) throws Exception {
        return call(keeper, "warehouse-locations/requests", Map.of("source_type", "movement", "source_id", item,
                "from_location_id", shelf, "warehouse_id", destination, "location_id", location));
    }

    private String pending(String location) throws Exception {
        var result = requestShelf(warehouse + "_2", location).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value("pending_review")).andReturn().getResponse();
        return json.readTree(result.getContentAsByteArray()).path("data").path("review_id").asText();
    }

    private ResultActions decideShelf(RequestPostProcessor who, String review, String decision) throws Exception {
        return mvc.perform(post("/api/v1/platform/supervisor-review/" + review + "/approve").with(who)
                .contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsBytes(Map.of("decision", decision,
                        "idempotency_key", UUID.randomUUID().toString(), "comment", "核实仓库与库位", "operator_note", "收货库位申请"))));
    }

    private int registered(String location) {
        return jdbc.queryForObject("SELECT count(*) FROM warehouse_locations WHERE id=?", Integer.class, location);
    }

    private ResultActions options(RequestPostProcessor who) throws Exception {
        return mvc.perform(get("/api/v1/inventory/warehouse-locations/receipt-options").with(who)
                .param("source_type", "movement").param("source_id", item).param("from_location_id", shelf));
    }

    @Test
    void receiptOptionsAreLimitedToTheSourceAndDoNotGrantWarehouseManagement() throws Exception {
        String foreign = "other_" + suffix;
        jdbc.update("INSERT INTO warehouses(id,project_id,warehouse_type,name,status,merchant_id) VALUES(?,?,'bar','其他店库房','active',?)",
                foreign, project, borrower);
        jdbc.update("INSERT INTO warehouse_locations(id,warehouse_id) VALUES(?,?)", "elsewhere_" + suffix, foreign);
        options(keeper).andExpect(status().isOk()).andExpect(jsonPath("$.data.warehouses.length()").value(2))
                .andExpect(jsonPath("$.data.locations.length()").value(2))
                .andExpect(jsonPath("$.data.warehouses[?(@.id == '" + foreign + "')]").isEmpty());
        mvc.perform(get("/api/v1/inventory/warehouse-locations").with(keeper)).andExpect(status().isForbidden());
        options(login.staff("wrong_" + suffix, "staff", project, borrower, "inventory.stock.move")).andExpect(status().isForbidden());
        options(login.staff("view_" + suffix, "staff", project, merchant, "inventory.stock.view")).andExpect(status().isForbidden());
        requestShelf(foreign, "bad_" + suffix).andExpect(status().isBadRequest());
        requestShelf(warehouse + "_2", shelf).andExpect(status().isBadRequest());
    }

    @Test
    void missingSupervisorBlocksSubmission() throws Exception {
        String location = "no_boss_" + suffix;
        requestShelf(warehouse + "_2", location).andExpect(status().isConflict())
                .andExpect(jsonPath("$.detail_code").value("DIRECT_SUPERIOR_REQUIRED"));
        assertThat(registered(location)).isZero();
    }

    @Test
    void changedWarehouseOwnerBlocksApproval() throws Exception {
        var boss = supervisor();
        String location = "changed_" + suffix;
        String review = pending(location);
        jdbc.update("UPDATE warehouses SET merchant_id=? WHERE id=?", borrower, warehouse + "_2");
        decideShelf(boss, review, "approved").andExpect(status().isBadRequest());
        assertThat(registered(location)).isZero();
    }

    @Test
    void revokedReceiptPermissionBlocksApproval() throws Exception {
        var boss = supervisor();
        String location = "revoked_" + suffix;
        String review = pending(location);
        jdbc.update("DELETE FROM user_roles WHERE user_id=?", "warehouse_" + suffix);
        decideShelf(boss, review, "approved").andExpect(status().isForbidden());
        assertThat(registered(location)).isZero();
    }

    @Test
    void configuredSecondLevelIsRequiredBeforeRegistration() throws Exception {
        var boss = supervisor();
        var director = login.staff("director_" + suffix, "staff", project, merchant, "governance.supervisor_review.approve",
                "governance.supervisor_review.view");
        jdbc.update("INSERT INTO org_hierarchy(user_id,superior_id) VALUES(?,?)", "boss_" + suffix, "director_" + suffix);
        String location = "tier_" + suffix;
        String review = pending(location);
        decideShelf(boss, review, "approved").andExpect(status().isOk())
                .andExpect(jsonPath("$.data.review_status").value("pending_review"));
        assertThat(registered(location)).isZero();
        decideShelf(director, review, "approved").andExpect(status().isOk());
        assertThat(registered(location)).isOne();
        jdbc.update("UPDATE supervisor_review_policies SET approval_level='one_level_up',required_level=1 WHERE policy_code='inventory_location_registration'");
        String another = "single_" + suffix;
        decideShelf(boss, pending(another), "approved").andExpect(status().isOk());
        assertThat(registered(another)).isOne();
    }

    @Test
    void shelfApprovalRegistersOnceAndNeverMovesStock() throws Exception {
        var boss = supervisor();
        String location = "shelf_new_" + suffix;
        String review = pending(location);
        assertThat(pending(location)).isEqualTo(review);
        assertThat(registered(location)).isZero();
        decideShelf(boss, review, "approved").andExpect(status().isOk());
        assertThat(registered(location)).isOne();
        options(keeper).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.locations[?(@.id == '" + location + "' && @.warehouse_id == '" + warehouse + "_2')]").isNotEmpty());
        assertThat(available()).isEqualTo(5);
        var data = Map.of("warehouse_id", warehouse + "_2", "from_location_id", shelf, "to_location_id", location,
                "items", List.of(Map.of("item_id", item, "quantity", 1, "unit", "台")));
        call(keeper, "stock-movements/transfer", data).andExpect(status().isOk());
        call(keeper, "stock-movements/transfer", data).andExpect(status().isOk());
        assertThat(available()).isEqualTo(3);
        assertThat(jdbc.queryForObject("SELECT quantity FROM inventory_stock_balances WHERE item_id=? AND location_id=?",
                Integer.class, item, location)).isEqualTo(2);
    }

    private int shelfAudits(String event) {
        return jdbc.queryForObject("SELECT count(*) FROM audit_events WHERE actor_id=? AND event_name=?", Integer.class,
                "warehouse_" + suffix, "inventory.warehouse_location." + event);
    }

    @Test
    void receiptQueryAndMalformedRequestsAreAuditedWithoutCreatingALocation() throws Exception {
        String path = "/api/v1/inventory/warehouse-locations/requests";
        options(keeper).andExpect(status().isOk());
        assertThat(shelfAudits("receipt_options")).isOne();
        mvc.perform(get("/api/v1/inventory/warehouse-locations/receipt-options").with(keeper)
                .param("source_type", "movement").param("source_id", item)).andExpect(status().isBadRequest());
        assertThat(shelfAudits("receipt_options_failed")).isOne();
        mvc.perform(post(path).with(keeper).contentType(MediaType.APPLICATION_JSON)).andExpect(status().isBadRequest());
        requestShelf(warehouse, "x".repeat(65)).andExpect(status().isBadRequest());
        requestShelf("x".repeat(65), "new_" + suffix).andExpect(status().isBadRequest());
        mvc.perform(post(path).with(keeper).contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsBytes(Map.of(
                "source_type", "movement", "source_id", item, "from_location_id", shelf, "warehouse_id", warehouse,
                "location_id", "new_" + suffix, "idempotency_key", "x".repeat(129))))).andExpect(status().isBadRequest());
        assertThat(shelfAudits("request_failed")).isEqualTo(4);
        assertThat(shelfAudits("requested")).isZero();
        assertThat(registered("new_" + suffix)).isZero();
    }

    @Test
    void identicalSubmissionReadsTheFinalStatusWithoutOpeningAnotherReview() throws Exception {
        var boss = supervisor();
        String location = "replay_" + suffix;
        String url = "/api/v1/inventory/warehouse-locations/requests";
        byte[] body = json.writeValueAsBytes(Map.of("idempotency_key", "location_" + suffix, "source_type", "movement",
                "source_id", item, "from_location_id", shelf, "warehouse_id", warehouse + "_2", "location_id", location));
        var response = mvc.perform(post(url).with(keeper).contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isOk()).andReturn().getResponse();
        String review = json.readTree(response.getContentAsByteArray()).path("data").path("review_id").asText();
        decideShelf(boss, review, "approved").andExpect(status().isOk());
        mvc.perform(post(url).with(keeper).contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.status").value("approved"))
                .andExpect(jsonPath("$.data.review_id").value(review));
        assertThat(registered(location)).isOne();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM warehouse_location_requests WHERE location_id=?", Integer.class, location)).isOne();
        assertThat(shelfAudits("requested")).isOne();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM audit_events WHERE event_name='inventory.warehouse_location.registration_approved' "
                + "AND business_id=? AND metadata->>'review_id'=?", Integer.class, location, review)).isOne();
    }

    @Test
    void sameMerchantCannotRequestOrUseALocationInAnotherProject() throws Exception {
        String other = project + "_b", location = "other_" + suffix;
        jdbc.update("INSERT INTO projects(id,venue_type,name,status,created_at,updated_at) VALUES(?,'mall','另一个综合体','active',now(),now())", other);
        jdbc.update("UPDATE warehouses SET project_id=? WHERE id=?", other, warehouse + "_2");
        options(keeper).andExpect(status().isOk()).andExpect(jsonPath("$.data.warehouses.length()").value(1));
        requestShelf(warehouse + "_2", location).andExpect(status().isBadRequest());
        call(keeper, "stock-movements/transfer", Map.of("warehouse_id", warehouse + "_2", "from_location_id", shelf,
                "to_location_id", shelf + "_2", "items", List.of(Map.of("item_id", item, "quantity", 1))))
                .andExpect(status().isBadRequest());
        assertThat(registered(location)).isZero();
        assertThat(available()).isEqualTo(5);
    }

    @Test
    void rejectionLeavesNoLocationAndAllowsAnotherRequest() throws Exception {
        var boss = supervisor();
        String location = "retry_" + suffix;
        String review = pending(location);
        decideShelf(boss, review, "rejected").andExpect(status().isOk());
        assertThat(registered(location)).isZero();
        assertThat(pending(location)).isNotEqualTo(review);
    }

    @Test
    void stocktakeStartedAfterSubmissionStillBlocksShelfApproval() throws Exception {
        var boss = supervisor();
        String location = "locked_" + suffix;
        String review = pending(location);
        start();
        locked(decideShelf(boss, review, "approved"));
        assertThat(registered(location)).isZero();
        assertThat(available()).isEqualTo(5);
    }

    @Test
    void movementCannotUseTheLocationOfADifferentSelectedWarehouse() throws Exception {
        call(keeper, "stock-movements/transfer", Map.of("warehouse_id", warehouse, "from_location_id", shelf,
                "to_location_id", shelf + "_2", "items", List.of(Map.of("item_id", item, "quantity", 1))))
                .andExpect(status().isBadRequest());
        assertThat(available()).isEqualTo(5);
    }

    private String start() throws Exception {
        var response = call(keeper, "stocktakes", Map.of("warehouse_id", warehouse, "business_date", "2026-12-01"))
                .andExpect(status().isOk()).andReturn().getResponse();
        return json.readTree(response.getContentAsByteArray()).path("data").path("id").asText();
    }

    private void locked(ResultActions request) throws Exception {
        request.andExpect(status().isConflict()).andExpect(jsonPath("$.detail_code").value("INVENTORY_WAREHOUSE_STOCKTAKE_LOCKED"));
    }

    private int available() {
        return jdbc.queryForObject("SELECT available_quantity FROM inventory_stock_balances WHERE item_id=? AND location_id=?", Integer.class, item, shelf);
    }

    private ResultActions movement(String path, String location) throws Exception {
        return call(keeper, path, Map.of("from_location_id", location, "operator_note", "核对盘点冻结",
                "items", List.of(Map.of("item_id", item, "quantity", 1, "unit", "台"))));
    }

    @ParameterizedTest
    @ValueSource(strings = {"stock-movements", "stock-movements/outbound", "stock-movements/damage"})
    void countingBlocksOutboundAndDamageAtRegisteredShelf(String path) throws Exception {
        start();
        locked(movement(path, shelf));
        assertThat(available()).isEqualTo(5);
    }

    @Test
    void reviewingFreezesOnlyItsOwnWarehouseAndClosingUnfreezes() throws Exception {
        String id = start();
        jdbc.update("UPDATE stocktake SET status='reviewing' WHERE id=?", id);
        assertThat(repository.hasActiveStocktakeForWarehouse(warehouse)).isTrue();
        assertThat(repository.hasActiveStocktakeForWarehouse(shelf)).isTrue();
        assertThat(repository.hasActiveStocktakeForWarehouse(shelf + "_2")).isFalse();
        movement("stock-movements", shelf + "_2").andExpect(status().isOk());
        call(keeper, "stocktakes/" + id + "/close", Map.of()).andExpect(status().isOk());
        movement("stock-movements", shelf).andExpect(status().isOk());
        assertThat(available()).isEqualTo(4);
    }

    private String upload(String name, String mime, String role) throws Exception {
        var response = mvc.perform(multipart("/api/v1/evidence/attachments/upload")
                        .file(new MockMultipartFile("file", name, mime, new byte[]{1, 2, 3}))
                        .param("business_type", "inventory_stock_adjustment").param("attachment_role", role).with(keeper))
                .andExpect(status().isOk()).andReturn().getResponse();
        return json.readTree(response.getContentAsByteArray()).path("data").path("id").asText();
    }

    private String submitHighValueDamage() throws Exception {
        jdbc.update("UPDATE inventory_items SET manual_high_value=true WHERE id=?", item);
        call(keeper, "stock-movements/damage", Map.of("from_location_id", shelf, "operator_note", "碰落损坏",
                "items", List.of(Map.of("item_id", item, "quantity", 1, "unit", "台")),
                "photo_attachment_ids", List.of(upload("damage.jpg", "image/jpeg", "photo")),
                "video_attachment_ids", List.of(upload("damage.mp4", "video/mp4", "video"))))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.status").value("pending_review"));
        return reviewPath();
    }

    private String reviewPath() {
        return "high-value-reviews/" + jdbc.queryForObject("SELECT id FROM inventory_high_value_reviews WHERE merchant_id=?",
                String.class, merchant) + "/review";
    }

    private void assertPendingWithoutDeduction(String location, int expected) {
        assertThat(jdbc.queryForObject("SELECT available_quantity FROM inventory_stock_balances WHERE item_id=? AND location_id=?",
                Integer.class, item, location)).isEqualTo(expected);
        assertThat(jdbc.queryForObject("SELECT review_status FROM inventory_high_value_reviews WHERE merchant_id=?",
                String.class, merchant)).isEqualTo("pending");
        assertThat(jdbc.queryForObject("SELECT status FROM inventory_stock_adjustments WHERE item_id=?",
                String.class, item)).isEqualTo("pending_review");
        assertThat(adjustmentMovements()).isZero();
    }

    private int adjustmentMovements() {
        return jdbc.queryForObject("SELECT count(*) FROM inventory_stock_movements WHERE item_id=? AND business_type='inventory_stock_adjustment'",
                Integer.class, item);
    }

    @ParameterizedTest
    @ValueSource(strings = {"counting", "reviewing"})
    void pendingDamageCannotDeductUntilTheWarehouseStocktakeCloses(String phase) throws Exception {
        String review = submitHighValueDamage();
        var supervisor = login.staff("supervisor_" + suffix, "staff", project, merchant, "inventory.high_value.review");
        String id = start();
        jdbc.update("UPDATE stocktake SET status=? WHERE id=?", phase, id);
        var approve = Map.of("decision", "approved", "reason", "核对报损");
        locked(call(supervisor, review, approve));
        assertPendingWithoutDeduction(shelf, 5);

        call(keeper, "stocktakes/" + id + "/close", Map.of()).andExpect(status().isOk());
        call(supervisor, review, approve).andExpect(status().isOk()).andExpect(jsonPath("$.data.review_status").value("approved"));
        assertThat(available()).isEqualTo(4);
        assertThat(adjustmentMovements()).isOne();
    }

    @Test
    void stocktakeDoesNotBlockDamageRejection() throws Exception {
        String review = submitHighValueDamage();
        var supervisor = login.staff("supervisor_" + suffix, "staff", project, merchant, "inventory.high_value.review");
        start();
        call(supervisor, review, Map.of("decision", "rejected", "reason", "登记数量错误"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.review_status").value("rejected"));
        assertThat(available()).isEqualTo(5);
        assertThat(adjustmentMovements()).isZero();
    }

    @Test
    void savedBottleDisposalPreservesFirstSignatureAndFreezesFinalDeduction() throws Exception {
        jdbc.update("UPDATE warehouses SET warehouse_type='saved_bottle' WHERE id=?", warehouse);
        repository.atomicIncreaseStockBalance(item, warehouse, 2, "saved_" + suffix, merchant, warehouse, project);
        movement("stock-movements", warehouse).andExpect(status().isOk()).andExpect(jsonPath("$.data.status").value("pending_review"));
        String review = reviewPath();
        String supervisorId = "supervisor_" + suffix;
        var supervisor = login.staff(supervisorId, "staff", project, merchant, "inventory.high_value.review");
        var finance = login.staff("finance_" + suffix, "staff", project, merchant, "finance.ar_ap.manage");
        call(supervisor, review, Map.of("decision", "approved", "role", "supervisor", "reason", "同意处置"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.review_status").value("pending"));
        String id = start();
        var approve = Map.of("decision", "approved", "role", "finance", "reason", "已核对");
        locked(call(finance, review, approve));
        assertPendingWithoutDeduction(warehouse, 2);
        assertThat(jdbc.queryForMap("SELECT supervisor_approved_by,finance_approved_by FROM inventory_high_value_reviews WHERE merchant_id=?", merchant))
                .containsEntry("supervisor_approved_by", supervisorId).containsEntry("finance_approved_by", null);
        call(keeper, "stocktakes/" + id + "/close", Map.of()).andExpect(status().isOk());
        call(finance, review, approve).andExpect(status().isOk()).andExpect(jsonPath("$.data.review_status").value("approved"));
        assertThat(jdbc.queryForObject("SELECT available_quantity FROM inventory_stock_balances WHERE item_id=? AND location_id=?",
                Integer.class, item, warehouse)).isEqualTo(1);
        assertThat(adjustmentMovements()).isOne();
    }

    @Test
    void workOrderIssueChecksTheShelfWarehouseBeforeDeducting() throws Exception {
        String actor = "engineer_" + suffix, wo = "repair_" + suffix, parts = "parts_" + suffix;
        String wh = "main_" + suffix, loc = "bin_" + suffix;
        var manager = login.staff(actor, "staff", project, null, "facility.work_order.manage", "inventory.stocktake.create");
        jdbc.update("INSERT INTO warehouses(id,project_id,warehouse_type,name,status) VALUES(?,?,'main','工程配件库','active')", wh, project);
        jdbc.update("INSERT INTO warehouse_locations(id,warehouse_id) VALUES(?,?)", loc, wh);
        jdbc.update("INSERT INTO inventory_items (id,item_name,item_type,unit,status,created_at,updated_at)"
                + " VALUES (?,'门锁锁芯','material','个','active',now(),now())", parts);
        repository.atomicIncreaseStockBalance(parts, loc, 2, "partbal_" + suffix, null, wh, project);
        jdbc.update("""
                INSERT INTO facility_work_orders (id, code, work_order_type, priority, status, title, source, reporter_id, reporter_type,
                    assignee_id, response_due_at, handle_due_at, assigned_at, responded_at, project_id, merchant_id)
                VALUES (?, ?, 'other', 'normal', 'processing', '更换商户门锁', 'platform', ?, 'staff', ?, now() + interval '4 hours',
                    now() + interval '2 days', now(), now(), ?, ?)""", wo, "FWO-" + suffix, actor, actor, project, merchant);
        call(manager, "stocktakes", Map.of("warehouse_id", wh)).andExpect(status().isOk());
        locked(mvc.perform(post("/api/v1/facility/work-orders/" + wo + "/materials").with(manager)
                .contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsBytes(Map.of("location_id", loc, "item_id", parts,
                        "quantity", 1, "idempotency_key", "issue_" + suffix)))));
        assertThat(jdbc.queryForObject("SELECT available_quantity FROM inventory_stock_balances WHERE item_id=? AND location_id=?",
                Integer.class, parts, loc)).isEqualTo(2);
    }

    private String borrow() throws Exception {
        var response = call(keeper, "transfer-orders", Map.of("transfer_type", "lending", "lending_mode", "borrow",
                "from_owner_type", "merchant", "from_owner_id", merchant, "from_location_id", shelf,
                "to_owner_type", "merchant", "to_owner_id", borrower, "return_due_at", Instant.now().plusSeconds(86400).toString(),
                "lines", List.of(Map.of("item_id", item, "quantity", 1, "unit_price_cent", 10000, "trace_codes", List.of(code)))))
                .andExpect(status().isOk()).andReturn().getResponse();
        return json.readTree(response.getContentAsByteArray()).path("data").path("id").asText();
    }

    @Test
    void borrowShipmentCannotDeductDuringStocktake() throws Exception {
        String id = borrow();
        start();
        locked(call(keeper, "transfer-orders/" + id + "/ship", Map.of("scanned_trace_codes", List.of(code))));
        assertThat(available()).isEqualTo(5);
    }

    @Test
    void borrowReturnCannotReplenishDuringStocktake() throws Exception {
        String id = borrow();
        var other = login.staff("borrow_" + suffix, "staff", project, borrower, "inventory.transfer_order.manage");
        var scan = Map.of("scanned_trace_codes", List.of(code));
        call(keeper, "transfer-orders/" + id + "/ship", scan).andExpect(status().isOk());
        call(other, "transfer-orders/" + id + "/receive", scan).andExpect(status().isOk());
        start();
        locked(call(keeper, "transfer-orders/" + id + "/return", Map.of("lines", List.of(
                Map.of("line_id", id + "_l0", "returned_quantity", 1, "trace_codes", List.of(code))))));
        assertThat(available()).isEqualTo(4);
    }
}
