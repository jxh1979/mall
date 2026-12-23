package com.complex.platform.inventory;

// 文件版本：V0.03

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.complex.platform.dealer.JdbcDealerOrderRepository;
import com.complex.platform.support.WebLoginFixture;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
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
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

/** 库存写入的真实网页登录回归：盘点期间业务照常办、差异按清点时刻算（第 835 条），直接入库与报溢核库位（第 834 条），收货库位申请。 */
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
class InventoryStockProdHttpTests {

    @DynamicPropertySource
    static void masterPublicKey(DynamicPropertyRegistry registry) {
        WebLoginFixture.masterPublicKey(registry);
    }

    @Autowired private MockMvc mvc;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private ObjectMapper json;
    @Autowired private InventoryRepository repository;
    @Autowired private JdbcDealerOrderRepository dealerOrders;
    @Autowired private PlatformTransactionManager transactions;

    /** 盘点单建于 10 点、11 点清点；种子流水在此之前，用例里经接口办的业务都在此之后。 */
    private static final Instant OPENED = Instant.parse("2026-10-01T02:00:00Z"), COUNTED = Instant.parse("2026-10-01T03:00:00Z");

    private final String suffix = String.valueOf(System.nanoTime());
    private final String project = "project_" + suffix, merchant = "merchant_" + suffix, borrower = "borrower_" + suffix;
    private final String item = "item_" + suffix, warehouse = "wh_" + suffix, shelf = "loc_" + suffix;
    private final String code = "trace_" + suffix;
    private WebLoginFixture login;
    private RequestPostProcessor keeper;

    @BeforeEach
    void seed() throws Exception {
        String entity = "be_" + suffix;
        jdbc.update("INSERT INTO projects(id,venue_type,name,status,created_at,updated_at) VALUES(?,'mall','库存回归综合体','active',now(),now())", project);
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
                OPENED.minusSeconds(60), merchant), project);
        login = new WebLoginFixture(mvc, jdbc);
        keeper = login.staff("warehouse_" + suffix, "staff", project, merchant, "inventory.stock.move", "inventory.stock.adjust",
                "inventory.transfer_order.manage", "inventory.stocktake.create", "inventory.stocktake.variance_record",
                "inventory.stocktake.view", "evidence.attachment.create");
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
    void shelfCanBeRegisteredWhileItsWarehouseIsBeingCounted() throws Exception {
        var boss = supervisor();
        String location = "counting_" + suffix;
        String review = pending(location);
        start(warehouse + "_2");
        decideShelf(boss, review, "approved").andExpect(status().isOk());
        assertThat(registered(location)).isOne();
    }

    @Test
    void movementCannotUseTheLocationOfADifferentSelectedWarehouse() throws Exception {
        call(keeper, "stock-movements/transfer", Map.of("warehouse_id", warehouse, "from_location_id", shelf,
                "to_location_id", shelf + "_2", "items", List.of(Map.of("item_id", item, "quantity", 1))))
                .andExpect(status().isBadRequest());
        assertThat(available()).isEqualTo(5);
    }

    private String start() throws Exception {
        return start(warehouse);
    }

    private String start(String where) throws Exception {
        var response = call(keeper, "stocktakes", Map.of("warehouse_id", where, "business_date", "2026-10-01"))
                .andExpect(status().isOk()).andReturn().getResponse();
        String id = json.readTree(response.getContentAsByteArray()).path("data").path("id").asText();
        jdbc.update("UPDATE stocktake SET created_at=? WHERE id=?", java.sql.Timestamp.from(OPENED), id);
        return id;
    }

    private ResultActions recordVariance(RequestPostProcessor who, String stocktake, String what, int counted, Object countedAt) throws Exception {
        Map<String, Object> body = new LinkedHashMap<>(Map.of("item_id", what, "counted_qty", counted, "reason", "shortage"));
        if (countedAt != null) body.put("counted_at", countedAt.toString());
        return call(who, "stocktakes/" + stocktake + "/variances", body);
    }

    /** 按 COUNTED 清点到 counted 件登记差异，核对系统算出的账面数与差异数。 */
    private void varianceIs(RequestPostProcessor who, String stocktake, String what, int counted, int book) throws Exception {
        var response = recordVariance(who, stocktake, what, counted, COUNTED).andExpect(status().isOk()).andReturn().getResponse();
        var data = json.readTree(response.getContentAsByteArray()).path("data");
        assertThat(new BigDecimal(data.path("book_qty").asText())).isEqualByComparingTo(String.valueOf(book));
        assertThat(new BigDecimal(data.path("variance_qty").asText())).isEqualByComparingTo(String.valueOf(counted - book));
    }

    private int available() {
        return jdbc.queryForObject("SELECT available_quantity FROM inventory_stock_balances WHERE item_id=? AND location_id=?", Integer.class, item, shelf);
    }

    private ResultActions movement(String path, String location) throws Exception {
        return call(keeper, path, Map.of("from_location_id", location, "operator_note", "日常领用",
                "items", List.of(Map.of("item_id", item, "quantity", 1, "unit", "台"))));
    }

    @ParameterizedTest
    @ValueSource(strings = {"stock-movements", "stock-movements/outbound", "stock-movements/damage"})
    void outboundAndDamageContinueWhileCountingAndTheVarianceStaysZero(String path) throws Exception {
        String id = start();
        movement(path, shelf).andExpect(status().isOk());
        assertThat(available()).isEqualTo(4);
        varianceIs(keeper, id, item, 5, 5);
    }

    @Test
    void reviewingStocktakeDoesNotStopTheWarehouseEither() throws Exception {
        String id = start();
        jdbc.update("UPDATE stocktake SET status='reviewing' WHERE id=?", id);
        movement("stock-movements", shelf).andExpect(status().isOk());
        varianceIs(keeper, id, item, 5, 5);
        assertThat(available()).isEqualTo(4);
    }

    // 规矩 75：清点 5 件之后经销出库 2 件，登记实盘 5，差异为 0；清点时刻改到出库之后则按出库后的 3 件算。
    @Test
    void dealerShipmentAfterTheCountIsDeductedFromTheBookQuantity() throws Exception {
        String id = start();
        assertThat(dealerOrders.reserveInWarehouse(item, warehouse, 2)).isTrue();
        assertThat(dealerOrders.shipFromWarehouse(item, warehouse, 2, "dealer_order", "do_" + suffix, "warehouse_" + suffix,
                COUNTED.plusSeconds(600), List.of())).isTrue();
        assertThat(available()).isEqualTo(3);
        varianceIs(keeper, id, item, 5, 5);
        recordVariance(keeper, start(), item, 3, COUNTED.plusSeconds(601)).andExpect(status().isOk()).andExpect(jsonPath("$.data.variance_qty").value(0));
    }

    // 清点后又收 5 件、卖出 3 件；同一库房内移库不影响，移到另一个库房算出库。
    @Test
    void receiptsSalesAndMovesAfterTheCountAreNettedPerWarehouse() throws Exception {
        String id = start(), inner = "inner_" + suffix;
        jdbc.update("INSERT INTO warehouse_locations(id,warehouse_id) VALUES(?,?)", inner, warehouse);
        call(keeper, "stock-in", Map.of("source_type", "initial", "warehouse_id", shelf, "items", List.of(Map.of("item_id", item, "quantity", 5))))
                .andExpect(status().isOk());
        call(keeper, "stock-movements", Map.of("from_location_id", shelf, "operator_note", "销售出库",
                "items", List.of(Map.of("item_id", item, "quantity", 3)))).andExpect(status().isOk());
        call(keeper, "stock-movements/transfer", Map.of("from_location_id", shelf, "to_location_id", inner,
                "items", List.of(Map.of("item_id", item, "quantity", 2)))).andExpect(status().isOk());
        varianceIs(keeper, id, item, 5, 5);
        call(keeper, "stock-movements/transfer", Map.of("from_location_id", shelf, "to_location_id", shelf + "_2",
                "items", List.of(Map.of("item_id", item, "quantity", 1)))).andExpect(status().isOk());
        varianceIs(keeper, start(), item, 4, 5);
        varianceIs(keeper, start(warehouse + "_2"), item, 5, 5);
    }

    // 出库时顺手填了入库位置：余额只减不加，流水也不能记成入库，否则账面数把这一件算两遍。
    @Test
    void plainOutboundNeverCountsAsAnInboundAtTheLocationItNames() throws Exception {
        String id = start(warehouse + "_2");
        call(keeper, "stock-movements", Map.of("from_location_id", shelf, "to_location_id", shelf + "_2", "operator_note", "领用",
                "items", List.of(Map.of("item_id", item, "quantity", 1)))).andExpect(status().isOk());
        varianceIs(keeper, id, item, 5, 5);
    }

    // 盘点纠账是补记早已发生的差额，不算清点后的进出：另一张盘点单再登记同一处短缺，不会再扣第二次。
    @Test
    void approvedCorrectionIsNotDeductedAgainByAnotherStocktakeOfTheSameCount() throws Exception {
        String id = start();
        var response = recordVariance(keeper, id, item, 4, COUNTED).andExpect(status().isOk()).andReturn().getResponse();
        String variance = json.readTree(response.getContentAsByteArray()).path("data").path("id").asText();
        call(login.staff("reviewer_" + suffix, "staff", project, merchant, "inventory.stocktake.variance_review"),
                "stocktakes/" + id + "/variances/" + variance + "/review", Map.of("decision", "approved")).andExpect(status().isOk());
        assertThat(available()).isEqualTo(4);
        varianceIs(keeper, start(), item, 4, 4);
        recordVariance(keeper, start(), item, 4, COUNTED.plusSeconds(60)).andExpect(status().isOk()).andExpect(jsonPath("$.data.variance_qty").value(0));
    }

    private String pendingVariance(int counted, Instant countedAt) throws Exception {
        String id = start();
        var response = recordVariance(keeper, id, item, counted, countedAt).andExpect(status().isOk()).andReturn().getResponse();
        return "stocktakes/" + id + "/variances/" + json.readTree(response.getContentAsByteArray()).path("data").path("id").asText() + "/review";
    }

    /** 账面数在登记之后变了，批准被拒、库存不动；差异仍待复核，可以驳回。被拒的请求放在保存点里发，同生产整笔回滚。 */
    private void approvalIsRefusedBecauseTheBookChanged(RequestPostProcessor reviewer, String variance, int balance) throws Exception {
        TransactionTemplate nested = new TransactionTemplate(transactions);
        nested.setPropagationBehavior(TransactionDefinition.PROPAGATION_NESTED);
        ResultActions refused = nested.execute(tx -> {
            try {
                ResultActions result = call(reviewer, variance, Map.of("decision", "approved"));
                tx.setRollbackOnly();
                return result;
            } catch (Exception failure) {
                throw new IllegalStateException(failure);
            }
        });
        refused.andExpect(status().isConflict()).andExpect(jsonPath("$.detail_code").value("INVENTORY_VARIANCE_BOOK_CHANGED"))
                .andExpect(jsonPath("$.message").value(org.hamcrest.Matchers.containsString("请先驳回，再重新清点实物，按新的清点时刻登记")));
        assertThat(available()).isEqualTo(balance);
        call(reviewer, variance, Map.of("decision", "rejected")).andExpect(status().isOk());
        assertThat(available()).isEqualTo(balance);
    }

    // 两张盘点单都登记了同一处短缺、都待复核：先批哪一张都只扣一次。
    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void theSameShortagePendingOnTwoStocktakesIsDeductedOnce(boolean earlierCountFirst) throws Exception {
        String earlier = pendingVariance(4, COUNTED), later = pendingVariance(4, COUNTED.plusSeconds(60));
        var reviewer = login.staff("reviewer_" + suffix, "staff", project, merchant, "inventory.stocktake.variance_review");
        call(reviewer, earlierCountFirst ? earlier : later, Map.of("decision", "approved")).andExpect(status().isOk());
        assertThat(available()).isEqualTo(4);
        approvalIsRefusedBecauseTheBookChanged(reviewer, earlierCountFirst ? later : earlier, 4);
    }

    // 清点时已在库里的 2 件，登记盘盈之后才补登到货、实际时间填在清点之前：批准不能再加一遍。
    @Test
    void aReceiptBackfilledBeforeTheCountIsNotAddedAgainByTheOverage() throws Exception {
        String overage = pendingVariance(7, COUNTED);
        repository.atomicIncreaseStockBalance(item, shelf, 2, "balance_" + suffix, merchant, warehouse, project);
        repository.saveStockMovement(new StockMovementRecord("movement_late_" + suffix, "inbound", item, null, shelf, 2,
                1_000L, null, "purchase_request", "pr_late_" + suffix, null, null, List.of(), "completed",
                COUNTED.minusSeconds(600), merchant), project);
        approvalIsRefusedBecauseTheBookChanged(
                login.staff("reviewer_" + suffix, "staff", project, merchant, "inventory.stocktake.variance_review"), overage, 7);
    }

    // 第 859 条：账面数是整个库房的合计，同一张盘点单里同一物料分批各登一次会把库存扣光，只许登记一次；驳回后可重新登记。
    @Test
    void anItemIsRecordedOncePerStocktakeUnlessTheEarlierVarianceWasRejected() throws Exception {
        String id = start();
        var response = recordVariance(keeper, id, item, 3, COUNTED).andExpect(status().isOk()).andReturn().getResponse();
        String variance = json.readTree(response.getContentAsByteArray()).path("data").path("id").asText();
        recordVariance(keeper, id, item, 2, COUNTED).andExpect(status().isConflict())
                .andExpect(jsonPath("$.detail_code").value("INVENTORY_VARIANCE_ALREADY_RECORDED"))
                .andExpect(jsonPath("$.message").value(org.hamcrest.Matchers.containsString("已登记过")));
        assertThat(jdbc.queryForObject("SELECT count(*) FROM inventory_variance WHERE stocktake_id=?", Integer.class, id)).isOne();

        call(login.staff("rejecter_" + suffix, "staff", project, merchant, "inventory.stocktake.variance_review"),
                "stocktakes/" + id + "/variances/" + variance + "/review", Map.of("decision", "rejected")).andExpect(status().isOk());
        varianceIs(keeper, id, item, 5, 5);
        // 两人同时登记越过服务端检查时由数据库唯一约束拦住。
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> jdbc.update(
                "INSERT INTO inventory_variance(id,stocktake_id,item_id,variance_qty,variance_amount_cent,reason) VALUES(?,?,?,-1,0,'shortage')",
                "variance_race_" + suffix, id, item)).isInstanceOf(org.springframework.dao.DuplicateKeyException.class);
    }

    @Test
    void blankCountTimeMeansNow() throws Exception {
        String id = start();
        movement("stock-movements", shelf).andExpect(status().isOk());
        Instant before = Instant.now();
        var response = recordVariance(keeper, id, item, 4, null).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.variance_qty").value(0)).andReturn().getResponse();
        assertThat(Instant.parse(json.readTree(response.getContentAsByteArray()).path("data").path("counted_at").asText()))
                .isBetween(before, Instant.now());
    }

    @Test
    void countTimeStaysWithinTheStocktakeAndIsShownOnTheVariance() throws Exception {
        String id = start();
        for (Object wrong : List.of(Instant.now().plusSeconds(600), OPENED.minusSeconds(1))) {
            recordVariance(keeper, id, item, 5, wrong).andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.message").value(org.hamcrest.Matchers.containsString("清点时刻")));
        }
        recordVariance(keeper, id, item, 5, COUNTED).andExpect(status().isOk()).andExpect(jsonPath("$.data.counted_at").value(COUNTED.toString()));
        mvc.perform(get("/api/v1/inventory/stocktakes/" + id).with(keeper)).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.variances.length()").value(1))
                .andExpect(jsonPath("$.data.variances[0].counted_at").value(COUNTED.toString()));
    }

    // 第 834 条：直接入库、报溢只进已建档且与物料同一商户的库位，余额挂该库位的商户、库房、项目。
    private ResultActions intake(String path, String location) throws Exception {
        return call(keeper, path, "stock-in".equals(path)
                ? Map.of("source_type", "initial", "warehouse_id", location, "items", List.of(Map.of("item_id", item, "quantity", 2)))
                : Map.of("adjustment_type", "gain", "reason", "清点多出", "items", List.of(Map.of("item_id", item, "location_id", location, "quantity", 2))));
    }

    @ParameterizedTest
    @CsvSource({"stock-in,没建档的库位", "stock-in,别家的库位", "stock-in,别家的库房",
            "stock-adjustments,没建档的库位", "stock-adjustments,别家的库位", "stock-adjustments,别家的库房"})
    void intakeRejectsAnUnregisteredOrForeignLocation(String path, String wrong) throws Exception {
        String location = wrong + suffix;
        jdbc.update("INSERT INTO warehouses(id,project_id,warehouse_type,name,status,merchant_id) VALUES(?,?,'bar','其他店库房','active',?)",
                "别家的库房" + suffix, project, borrower);
        jdbc.update("INSERT INTO warehouse_locations(id,warehouse_id) VALUES(?,?)", "别家的库位" + suffix, "别家的库房" + suffix);
        intake(path, location).andExpect(status().isBadRequest()).andExpect(jsonPath("$.detail_code").value("TRANSFER_RECEIVE_WAREHOUSE_INVALID"));
        assertThat(jdbc.queryForObject("SELECT count(*) FROM inventory_stock_balances WHERE location_id=?", Integer.class, location)).isZero();
    }

    @ParameterizedTest
    @ValueSource(strings = {"stock-in", "stock-adjustments"})
    void intakeBalanceBelongsToTheWarehouseOfItsLocation(String path) throws Exception {
        String fresh = "fresh_" + suffix;
        jdbc.update("INSERT INTO warehouse_locations(id,warehouse_id) VALUES(?,?)", fresh, warehouse);
        intake(path, fresh).andExpect(status().isOk());
        assertThat(jdbc.queryForMap("SELECT quantity,merchant_id,warehouse_id,project_id FROM inventory_stock_balances WHERE item_id=? AND location_id=?", item, fresh))
                .containsEntry("quantity", 2).containsEntry("merchant_id", merchant).containsEntry("warehouse_id", warehouse).containsEntry("project_id", project);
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
        return "high-value-reviews/" + jdbc.queryForObject("SELECT id FROM inventory_high_value_reviews WHERE merchant_id=? AND review_status='pending'",
                String.class, merchant) + "/review";
    }

    private int adjustmentMovements() {
        return jdbc.queryForObject("SELECT count(*) FROM inventory_stock_movements WHERE item_id=? AND business_type='inventory_stock_adjustment'",
                Integer.class, item);
    }

    @ParameterizedTest
    @ValueSource(strings = {"counting", "reviewing"})
    void pendingDamageCanBeApprovedAndDeductedDuringTheStocktake(String phase) throws Exception {
        String review = submitHighValueDamage();
        var supervisor = login.staff("supervisor_" + suffix, "staff", project, merchant, "inventory.high_value.review");
        String id = start();
        jdbc.update("UPDATE stocktake SET status=? WHERE id=?", phase, id);
        call(supervisor, review, Map.of("decision", "approved", "reason", "核对报损"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.review_status").value("approved"));
        assertThat(available()).isEqualTo(4);
        assertThat(adjustmentMovements()).isOne();
        varianceIs(keeper, id, item, 5, 5);
    }

    /** 高价值物料不填清点时刻登记差异（就是现在，晚于此前登记的报损），核对账面数，返回复核路径。 */
    private String countedNow(String stocktake, int counted, int book) throws Exception {
        var data = json.readTree(call(keeper, "stocktakes/" + stocktake + "/variances", Map.of("item_id", item, "counted_qty", counted, "reason", "shortage",
                "photo_attachment_ids", List.of(upload("count.jpg", "image/jpeg", "photo")),
                "video_attachment_ids", List.of(upload("count.mp4", "video/mp4", "video"))))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsByteArray()).path("data");
        assertThat(new BigDecimal(data.path("book_qty").asText())).isEqualByComparingTo(String.valueOf(book));
        assertThat(new BigDecimal(data.path("variance_qty").asText())).isEqualByComparingTo(String.valueOf(counted - book));
        return "stocktakes/" + stocktake + "/variances/" + data.path("id").asText() + "/review";
    }

    private RequestPostProcessor reviewerOfDamageAndVariance() throws Exception {
        return login.staff("supervisor_" + suffix, "staff", project, merchant, "inventory.high_value.review", "inventory.stocktake.variance_review");
    }

    /** 第 1048 条：碎 1 台先登记报损等主管复核，再清点（4 台即只碎这 1 台，3 台即另丢 1 台）；两张单先批哪张，余额都等于实物。 */
    @ParameterizedTest
    @CsvSource({"4,true", "4,false", "3,true", "3,false"})
    void damageRegisteredBeforeTheCountIsDeductedOnceWhicheverIsApprovedFirst(int counted, boolean damageFirst) throws Exception {
        String damage = submitHighValueDamage(), variance = countedNow(start(), counted, 4);
        assertThat(available()).isEqualTo(5);
        var reviewer = reviewerOfDamageAndVariance();
        for (String review : damageFirst ? List.of(damage, variance) : List.of(variance, damage)) {
            call(reviewer, review, Map.of("decision", "approved", "reason", "核对实物")).andExpect(status().isOk());
        }
        assertThat(available()).isEqualTo(counted);
    }

    /** 报损被驳回后账面数变了，差异不能照批；重登报损并重新清点，两张批完等于实物 3 台。 */
    @Test
    void rejectedDamageMakesTheVarianceBeCountedAgain() throws Exception {
        String damage = submitHighValueDamage(), stocktake = start(), variance = countedNow(stocktake, 3, 4);
        var reviewer = reviewerOfDamageAndVariance();
        call(reviewer, damage, Map.of("decision", "rejected", "reason", "照片拍错了")).andExpect(status().isOk());
        String again = submitHighValueDamage();
        approvalIsRefusedBecauseTheBookChanged(reviewer, variance, 5);
        String recount = countedNow(stocktake, 3, 4);
        for (String review : List.of(again, recount)) {
            call(reviewer, review, Map.of("decision", "approved", "reason", "核对实物")).andExpect(status().isOk());
        }
        assertThat(available()).isEqualTo(3);
    }

    /** 第 674 条（PGM:948「盘点差异，都要看商户归属」）：别店的、本库房没有余额的平台物料，以及不存在的编号都不能记进本店盘点单。 */
    @ParameterizedTest
    @CsvSource({"平台物料,403,CROSS_MERCHANT_FORBIDDEN", "别店物料,403,CROSS_MERCHANT_FORBIDDEN", "没有的编号,404,INVENTORY_ITEM_NOT_FOUND"})
    void varianceRefusesAnItemThatIsNeitherOursNorInThisWarehouse(String which, int expected, String code) throws Exception {
        String what = "other_" + suffix;
        if (!"没有的编号".equals(which)) {
            jdbc.update("INSERT INTO inventory_items(id,item_name,item_type,unit,min_quantity,status,merchant_id,created_at,updated_at)"
                    + " VALUES(?,?,'equipment','台',0,'active',?,now(),now())", what, which, "别店物料".equals(which) ? borrower : null);
        }
        recordVariance(keeper, start(), what, 0, COUNTED).andExpect(status().is(expected)).andExpect(jsonPath("$.detail_code").value(code));
        assertThat(jdbc.queryForObject("SELECT count(*) FROM inventory_variance WHERE item_id=?", Integer.class, what)).isZero();
    }

    /** 商户自采合同可以买没有商户归属的平台物料，收进本店库房后照常盘点。 */
    @Test
    void platformGoodsReceivedUnderTheMerchantsOwnContractCanBeCounted() throws Exception {
        String goods = "goods_" + suffix, supplier = "sup_" + suffix, contract = "sc_" + suffix, purchase = "pur_" + suffix, buyer = "buyer_" + suffix;
        jdbc.update("INSERT INTO inventory_items(id,item_name,item_type,unit,min_quantity,status,created_at,updated_at) VALUES(?,'平台啤酒','beverage','箱',0,'active',now(),now())", goods);
        jdbc.update("INSERT INTO inventory_suppliers(id,supplier_name,supplier_type,status,created_at,updated_at) VALUES(?,'酒水供应商','general','active',now(),now())", supplier);
        jdbc.update("INSERT INTO supplier_qualifications(id,supplier_id,qualification_type,valid_from,valid_to,status)"
                + " VALUES(?,?,'business_license',current_date-1,current_date+365,'active')", "qual_" + suffix, supplier);
        String terms = json.writeValueAsString(new PurchaseContractTerms("be_" + suffix, "credit_term", "accepted_actual_unit_price", Map.of(),
                "each_receipt", 30, null, java.time.LocalDate.parse("2026-09-01"), null, null, null));
        jdbc.update("INSERT INTO supply_contracts(id,contract_no,supplier_id,project_id,merchant_id,contract_mode,valid_from,valid_to,purchasable_scope,approval_status,settlement_terms)"
                + " VALUES(?,?,?,?,?,'merchant_self_purchase',current_date-1,current_date+365,jsonb_build_array(?::text),'approved',?::jsonb)",
                contract, "SC-" + suffix, supplier, project, merchant, goods, terms);
        var purchaser = login.staff(buyer, "staff", project, merchant, "inventory.purchase_request.manage", "evidence.attachment.create");
        jdbc.update("INSERT INTO inventory_purchase_requests(id,request_no,supplier_id,item_id,quantity,status,project_id,merchant_id,supply_contract_id,contract_snapshot,ordered_at,requested_by,created_at,updated_at)"
                + " VALUES(?,?,?,?,8,'ordered',?,?,?,jsonb_build_object('terms',?::jsonb),'2026-09-30T02:00:00Z',?,now(),now())",
                purchase, "PR-" + suffix, supplier, goods, project, merchant, contract, terms, buyer);
        String proof = json.readTree(mvc.perform(multipart("/api/v1/evidence/attachments/upload")
                        .file(new MockMultipartFile("file", "receipt.jpg", "image/jpeg", new byte[]{1, 2, 3}))
                        .param("business_type", "inventory_purchase_request").param("business_id", purchase).param("attachment_role", "photo").with(purchaser))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsByteArray()).path("data").path("id").asText();
        call(purchaser, "purchase-requests/" + purchase + "/receive", Map.of("location_id", shelf, "warehouse_id", warehouse, "note", "全数合格",
                "unit_cost_cent", 200, "arrived_quantity", 8, "accepted_quantity", 8, "rejected_quantity", 0, "received_at", COUNTED.minusSeconds(600).toString(),
                "evidence_attachment_ids", List.of(proof))).andExpect(status().isOk());
        recordVariance(keeper, start(), goods, 8, null).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.book_qty").value(8)).andExpect(jsonPath("$.data.variance_qty").value(0));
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
    void savedBottleDisposalFinishesItsSecondSignatureDuringTheStocktake() throws Exception {
        jdbc.update("UPDATE warehouses SET warehouse_type='saved_bottle' WHERE id=?", warehouse);
        repository.atomicIncreaseStockBalance(item, warehouse, 2, "saved_" + suffix, merchant, warehouse, project);
        movement("stock-movements", warehouse).andExpect(status().isOk()).andExpect(jsonPath("$.data.status").value("pending_review"));
        String review = reviewPath();
        var supervisor = login.staff("supervisor_" + suffix, "staff", project, merchant, "inventory.high_value.review");
        var finance = login.staff("finance_" + suffix, "staff", project, merchant, "finance.ar_ap.manage");
        call(supervisor, review, Map.of("decision", "approved", "role", "supervisor", "reason", "同意处置"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.review_status").value("pending"));
        String id = start();
        call(finance, review, Map.of("decision", "approved", "role", "finance", "reason", "已核对"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.review_status").value("approved"));
        assertThat(jdbc.queryForObject("SELECT available_quantity FROM inventory_stock_balances WHERE item_id=? AND location_id=?",
                Integer.class, item, warehouse)).isEqualTo(1);
        assertThat(adjustmentMovements()).isOne();
        varianceIs(keeper, id, item, 7, 7);
    }

    @Test
    void workOrderIssueContinuesDuringTheStocktake() throws Exception {
        String actor = "engineer_" + suffix, wo = "repair_" + suffix, parts = "parts_" + suffix;
        String wh = "main_" + suffix, loc = "bin_" + suffix;
        var manager = login.staff(actor, "staff", project, null, "facility.work_order.manage",
                "inventory.stocktake.create", "inventory.stocktake.variance_record");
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
        String stocktake = json.readTree(call(manager, "stocktakes", Map.of("warehouse_id", wh)).andExpect(status().isOk())
                .andReturn().getResponse().getContentAsByteArray()).path("data").path("id").asText();
        jdbc.update("UPDATE stocktake SET created_at=? WHERE id=?", java.sql.Timestamp.from(OPENED), stocktake);
        mvc.perform(post("/api/v1/facility/work-orders/" + wo + "/materials").with(manager)
                .contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsBytes(Map.of("location_id", loc, "item_id", parts,
                        "quantity", 1, "idempotency_key", "issue_" + suffix)))).andExpect(status().isOk());
        assertThat(jdbc.queryForObject("SELECT available_quantity FROM inventory_stock_balances WHERE item_id=? AND location_id=?",
                Integer.class, parts, loc)).isEqualTo(1);
        varianceIs(manager, stocktake, parts, 2, 2);
    }

    private String borrow() throws Exception {
        var response = call(keeper, "transfer-orders", Map.of("transfer_type", "lending", "lending_mode", "borrow",
                "from_owner_type", "merchant", "from_owner_id", merchant, "from_location_id", shelf,
                "to_owner_type", "merchant", "to_owner_id", borrower, "return_due_at", Instant.now().plusSeconds(86400).toString(),
                "lines", List.of(Map.of("item_id", item, "quantity", 1, "unit_price_cent", 10000, "trace_codes", List.of(code)))))
                .andExpect(status().isOk()).andReturn().getResponse();
        return json.readTree(response.getContentAsByteArray()).path("data").path("id").asText();
    }

    /** 第 795 条：不写明借用还是买断，收货会照买断转走货权却不挂应付（BSM:1202「借」「调」），建单就拦下。 */
    @ParameterizedTest
    @ValueSource(strings = {"", "lend"})
    void lendingWithoutBorrowOrPurchaseModeIsRejected(String mode) throws Exception {
        call(keeper, "transfer-orders", Map.of("transfer_type", "lending", "lending_mode", mode,
                "from_owner_type", "merchant", "from_owner_id", merchant, "from_location_id", shelf,
                "to_owner_type", "merchant", "to_owner_id", borrower,
                "lines", List.of(Map.of("item_id", item, "quantity", 1, "unit_price_cent", 10000, "trace_codes", List.of(code)))))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value("请选择借调方式：借用或买断"));
    }

    @Test
    void lendingOutDuringTheStocktakeIsDeductedFromTheBookQuantity() throws Exception {
        String id = borrow(), stocktake = start();
        call(keeper, "transfer-orders/" + id + "/ship", Map.of("scanned_trace_codes", List.of(code))).andExpect(status().isOk());
        assertThat(available()).isEqualTo(4);
        varianceIs(keeper, stocktake, item, 5, 5);
    }

    @Test
    void lendingReturnDuringTheStocktakeNetsOutTheEarlierShipment() throws Exception {
        String id = borrow();
        var other = login.staff("borrow_" + suffix, "staff", project, borrower, "inventory.transfer_order.manage");
        var scan = Map.of("scanned_trace_codes", List.of(code));
        call(keeper, "transfer-orders/" + id + "/ship", scan).andExpect(status().isOk());
        call(other, "transfer-orders/" + id + "/receive", scan).andExpect(status().isOk());
        String stocktake = start();
        call(keeper, "transfer-orders/" + id + "/return", Map.of("lines", List.of(
                Map.of("line_id", id + "_l0", "returned_quantity", 1, "trace_codes", List.of(code))))).andExpect(status().isOk());
        assertThat(available()).isEqualTo(5);
        varianceIs(keeper, stocktake, item, 5, 5);
    }
}
