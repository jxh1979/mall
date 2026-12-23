package com.complex.platform.dealer;

// 文件版本：V0.01

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.complex.platform.access.AccessActor;
import com.complex.platform.dealer.dto.*;
import com.complex.platform.evidence.EvidenceEventService;
import com.complex.platform.inventory.PurchaseContractTerms;
import com.complex.platform.support.WebLoginFixture;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Instant;
import java.time.LocalDate;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.RequestPostProcessor;
import org.springframework.transaction.annotation.Transactional;

/**
 * 第 793 条（BSM:1242「确认有质量问题的隔离禁售，后续一律退回供应商处理（不得转为普通报损，也不得回流可售库存）」）：
 * 采购入库 → 经销出库 → 客户退货验收为质量问题 → 隔离 → 按原采购退回供应商并调应付。
 */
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
class DealerQualityReturnToSupplierProdHttpTests {
    private static final String INVENTORY = "/api/v1/inventory/";

    @DynamicPropertySource
    static void masterPublicKey(DynamicPropertyRegistry registry) {
        WebLoginFixture.masterPublicKey(registry);
    }

    @Autowired private MockMvc mvc;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private ObjectMapper json;
    @Autowired private EvidenceEventService evidence;
    @Autowired private DealerService dealers;
    @Autowired private DealerOrderService orders;
    @Autowired private DealerDeliveryService delivery;
    @Autowired private DealerReturnService returns;

    private final String suffix = String.valueOf(System.nanoTime());
    private final String project = "project_" + suffix, entity = "be_" + suffix, supplier = "sup_" + suffix, item = "item_" + suffix;
    private final String warehouse = "wh_" + suffix, shelf = "loc_" + suffix, purchase = "pur_" + suffix;
    private final String buyerId = "buyer_" + suffix, salesId = "sales_" + suffix, managerId = "manager_" + suffix;
    private final String financeId = "finance_" + suffix, storeId = "store_" + suffix;
    private RequestPostProcessor buyer, manager, finance;

    @BeforeEach
    void seed() throws Exception {
        jdbc.update("INSERT INTO projects(id,venue_type,name,status,created_at,updated_at) VALUES(?,'mall','退供综合体','active',now(),now())", project);
        jdbc.update("INSERT INTO business_entities(id,entity_name,entity_role,status,created_at,updated_at) VALUES(?,'平台采购公司','project_company','active',now(),now())", entity);
        jdbc.update("INSERT INTO business_entity_projects(business_entity_id,project_id) VALUES(?,?)", entity, project);
        jdbc.update("INSERT INTO inventory_items(id,item_name,item_type,unit,min_quantity,status,created_at,updated_at) VALUES(?,'经销威士忌','beverage','箱',0,'active',now(),now())", item);
        jdbc.update("INSERT INTO inventory_suppliers(id,supplier_name,supplier_type,status,created_at,updated_at) VALUES(?,'酒水供应商','general','active',now(),now())", supplier);
        jdbc.update("INSERT INTO supplier_qualifications(id,supplier_id,qualification_type,valid_from,valid_to,status)"
                + " VALUES(?,?,'business_license',current_date-1,current_date+365,'active')", "qual_" + suffix, supplier);
        jdbc.update("INSERT INTO warehouses(id,project_id,warehouse_type,name,status) VALUES(?,?,'main','经销中心仓','active')", warehouse, project);
        jdbc.update("INSERT INTO warehouse_locations(id,warehouse_id) VALUES(?,?)", shelf, warehouse);
        WebLoginFixture login = new WebLoginFixture(mvc, jdbc);
        String[] dealer = {"dealer.view", "dealer.manage", "dealer.review", "dealer.price_catalog.edit", "dealer.price_catalog.approve", "dealer.order.view",
                "dealer.order.manage", "dealer.order.review", "dealer.order.payment.verify", "dealer.order.ship", "dealer.return.view",
                "dealer.return.manage", "dealer.return.review", "dealer.return.inspect", "evidence.attachment.create", "evidence.timeline.view"};
        buyer = login.staff(buyerId, "staff", project, null, "inventory.purchase_request.view", "inventory.purchase_request.manage",
                "inventory.stock.view", "inventory.stock.adjust", "inventory.cost.view", "evidence.attachment.create");
        manager = login.staff(managerId, "staff", project, null, with(dealer, "governance.supervisor_review.approve", "governance.supervisor_review.view",
                "inventory.purchase.approve", "inventory.quarantine.approve"));
        finance = login.staff(financeId, "staff", project, null, with(dealer, "governance.supervisor_review.approve", "governance.supervisor_review.view",
                "inventory.purchase_request.view", "inventory.purchase.approve", "inventory.quarantine.approve", "inventory.cost.view", "finance.ar_ap.manage", "finance.ar_ap.view"));
        login.staff(salesId, "staff", project, null, dealer);
        login.staff(storeId, "staff", project, null, dealer);
        for (String user : List.of(buyerId, managerId, financeId)) {
            jdbc.update("INSERT INTO staff_level_assignments(user_id,staff_level_id,organization_id) VALUES(?,'lvl_m3_upper',?)", user, project);
        }
        jdbc.update("INSERT INTO org_hierarchy(user_id,superior_id) VALUES(?,?)", buyerId, managerId);
        jdbc.update("INSERT INTO approval_lines(line_code,line_name,min_start_rank,entry_user_id,status) VALUES('finance_review','财务复核',1,?,'active')"
                + " ON CONFLICT(line_code) DO UPDATE SET entry_user_id=EXCLUDED.entry_user_id,status='active'", financeId);
    }

    @AfterEach
    void clear() {
        SecurityContextHolder.clearContext();
    }

    /** 复检回可售与报损两个出口都不收质量退货，库存不变。 */
    @Test
    void qualityReturnCannotBeReleasedOrScrapped() throws Exception {
        purchased("credit_term");
        String lot = qualityReturn(10, 5);
        for (String way : List.of("release_resalable", "scrap")) {
            act(buyerId);
            var files = List.of(evidence.uploadAttachment(DealerTestDeliveries.file(), "inventory_quarantine", lot, "other").id(),
                    evidence.uploadAttachment(DealerTestDeliveries.video(), "inventory_quarantine", lot, "other").id());
            send(buyer, "quarantine/" + lot + "/dispositions", Map.of("quantity", 1, "disposition_type", way, "reason", "漏液",
                    "evidence_attachment_ids", files, "final_approver_id", managerId, "parallel_lines", financeLine()))
                    .andExpect(status().isConflict()).andExpect(jsonPath("$.detail_code").value("QUALITY_RETURN_SUPPLIER_ONLY"));
        }
        assertThat(count("inventory_quarantine_dispositions WHERE lot_id=?", lot)).isZero();
        assertStock(95, 90, 5);
    }

    /** 退供只动隔离余额与总数；在途数量占用；被驳回后放开；财务复核照既有规则冲减应付。 */
    @Test
    void supplierReturnTakesTheQuarantinedGoodsAndReducesThePayable() throws Exception {
        String receipt = purchased("credit_term"), lot = qualityReturn(10, 5);
        assertThat(payable()).isEqualTo(20_000);
        assertThat(returnable(lot)).isEqualTo(5);

        var refused = propose(receipt, 5, lot, null).andExpect(status().isOk()).andExpect(jsonPath("$.data.quarantine_lot_id").value(lot)).andReturn();
        String original = jdbc.queryForObject("SELECT reason FROM supervisor_review_decisions WHERE review_id=?", String.class, at(refused, "review_id"));
        assertThat(json.readTree(original).at("/quarantine_lot/id").asText()).isEqualTo(lot);
        assertThat(json.readTree(original).at("/quarantine_lot/dealer_return_no").asText())
                .isEqualTo(jdbc.queryForObject("SELECT r.return_no FROM dealer_returns r JOIN dealer_return_lines l ON l.return_id=r.id JOIN inventory_quarantine_lots q ON q.source_id=l.id WHERE q.id=?", String.class, lot));
        assertThat(returnable(lot)).isNull();
        propose(receipt, 1, lot, null).andExpect(status().isBadRequest()).andExpect(jsonPath("$.message", containsString("隔离实物可退数量")));
        decide(manager, at(refused, "review_id"), "rejected");
        assertThat(returnable(lot)).isEqualTo(5);
        propose(receipt, 6, lot, null).andExpect(status().isBadRequest());

        var accepted = propose(receipt, 3, lot, null).andExpect(status().isOk()).andReturn();
        String ret = at(accepted, "id");
        decide(finance, at(accepted, "review_id"), "approved");
        decide(manager, at(accepted, "review_id"), "approved");
        propose(receipt, 3, lot, null).andExpect(status().isBadRequest());
        assertStock(95, 90, 5);

        handOver(ret).andExpect(status().isOk()).andExpect(jsonPath("$.data.status").value("handed_over"))
                .andExpect(jsonPath("$.data.actual_cost_cent").value(600));
        assertStock(92, 90, 2);
        assertThat(jdbc.queryForObject("SELECT remaining_quantity FROM inventory_quarantine_lots WHERE id=?", Integer.class, lot)).isEqualTo(2);
        assertThat(jdbc.queryForObject("SELECT quantity FROM inventory_stock_batches WHERE item_id=?", Integer.class, item)).isEqualTo(100);
        assertThat(jdbc.queryForMap("SELECT movement_type,quantity,source_location_id,status FROM inventory_stock_movements WHERE business_type='purchase_return' AND business_id=?", ret))
                .containsEntry("movement_type", "return_to_supplier").containsEntry("quantity", 3).containsEntry("source_location_id", shelf);
        assertThat(returnable(lot)).isEqualTo(2);

        review(ret).andExpect(status().isOk()).andExpect(jsonPath("$.data.payable_reduction_cent").value(600));
        assertThat(payable()).isEqualTo(19_400);
    }

    /** 寄售的货售出才有应付，质量退回须指到那笔已确认的售出结算；可登记售出数量不受影响。 */
    @Test
    void consignmentQualityReturnMustPointToTheConfirmedSale() throws Exception {
        String receipt = purchased("consignment"), lot = qualityReturn(30, 5);
        String sale = at(sell(receipt, 30).andExpect(status().isOk()).andReturn(), "id");
        propose(receipt, 5, lot, null).andExpect(status().isBadRequest()).andExpect(jsonPath("$.message", containsString("先登记售出并复核")));
        act(buyerId);
        send(finance, "purchase-consignment-sales/" + sale + "/confirm", Map.of("decision", "confirmed", "reason", "核对出清单",
                "evidence_attachment_ids", proof("inventory_purchase_request", purchase))).andExpect(status().isOk());

        var accepted = propose(receipt, 5, lot, sale).andExpect(status().isOk()).andReturn();
        String ret = at(accepted, "id");
        decide(finance, at(accepted, "review_id"), "approved");
        decide(manager, at(accepted, "review_id"), "approved");
        handOver(ret).andExpect(status().isOk());
        assertStock(70, 70, 0);
        review(ret).andExpect(status().isOk());
        assertThat(jdbc.queryForObject("SELECT a.amount_cent FROM ar_ap_items a JOIN purchase_consignment_sales s ON s.payable_id=a.id WHERE s.id=?", Integer.class, sale))
                .isEqualTo(5_000);
        sell(receipt, 71).andExpect(status().isConflict());
        sell(receipt, 70).andExpect(status().isOk());
    }

    /** 别的物料、别的货权、别的综合体、交付差异来源的隔离实物都不能挂在本采购上退。 */
    @Test
    void onlyThisPurchasesQualityReturnsCanBeSentBack() throws Exception {
        String receipt = purchased("credit_term"), other = "item_other_" + suffix, merchant = "merchant_" + suffix;
        jdbc.update("INSERT INTO inventory_items(id,item_name,item_type,unit,min_quantity,status,created_at,updated_at) VALUES(?,'经销啤酒','beverage','箱',0,'active',now(),now())", other);
        jdbc.update("INSERT INTO merchants(id,merchant_name,merchant_type,business_entity_id,project_id,status,created_at,updated_at)"
                + " VALUES(?,'自采门店','retail',?,?,'active',now(),now())", merchant, entity, project);
        String elsewhere = lot("综合体", item, null, "dealer_return_line");
        jdbc.update("UPDATE inventory_quarantine_lots SET project_id=? WHERE id=?", "project2_" + suffix, elsewhere);
        for (String lot : List.of(lot("物料", other, null, "dealer_return_line"), lot("货权", item, merchant, "dealer_return_line"), elsewhere,
                lot("差异", item, null, "dealer_delivery_resolution"), "iql_missing")) {
            propose(receipt, 1, lot, null).andExpect(status().isBadRequest()).andExpect(jsonPath("$.message", containsString("经销质量退货的隔离实物")));
        }
        mvc.perform(get(INVENTORY + "purchase-requests/" + purchase).with(buyer)).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.quarantine_lots.length()").value(0));
    }

    private String lot(String tag, String goods, String owner, String source) {
        String id = "iql_" + tag + suffix, place = "loc_" + tag + suffix;
        jdbc.update("INSERT INTO inventory_stock_balances(id,item_id,location_id,quantity,reserved_quantity,available_quantity,updated_at,warehouse_id,project_id,quarantined_quantity,merchant_id)"
                + " VALUES(?,?,?,5,0,0,now(),?,?,5,?)", "bal_" + tag + suffix, goods, place, warehouse, project, owner);
        jdbc.update("INSERT INTO inventory_quarantine_lots(id,stock_balance_id,item_id,warehouse_id,project_id,source_type,source_id,quantity,remaining_quantity,evidence_attachment_ids,received_by,received_at)"
                + " VALUES(?,?,?,?,?,?,?,5,5,'[\"attachment\"]'::jsonb,?,now())", id, "bal_" + tag + suffix, goods, warehouse, project, source, id, storeId);
        return id;
    }

    /** 已批准并下单的平台采购 100 箱、单价 2 元，经接口全数合格收货，返回入库单号。 */
    private String purchased(String method) throws Exception {
        boolean consignment = "consignment".equals(method);
        String terms = json.writeValueAsString(new PurchaseContractTerms(entity, method, "accepted_actual_unit_price", Map.of(),
                consignment ? "confirmed_sale" : "each_receipt", 30, null, LocalDate.parse("2026-09-01"), null, consignment ? "已核验的经销出清单" : null, null));
        jdbc.update("INSERT INTO supply_contracts(id,contract_no,supplier_id,project_id,contract_mode,valid_from,valid_to,purchasable_scope,approval_status,settlement_terms)"
                + " VALUES(?,?,?,?,'platform_purchase_distribution',current_date-1,current_date+365,jsonb_build_array(?::text),'approved',?::jsonb)",
                "sc_" + suffix, "SC-" + suffix, supplier, project, item, terms);
        jdbc.update("INSERT INTO inventory_purchase_requests(id,request_no,supplier_id,item_id,quantity,status,project_id,supply_contract_id,contract_snapshot,ordered_at,requested_by,created_at,updated_at)"
                + " VALUES(?,?,?,?,100,'ordered',?,?,jsonb_build_object('terms',?::jsonb),'2026-09-30T02:00:00Z',?,now(),now())",
                purchase, "PR-" + suffix, supplier, item, project, "sc_" + suffix, terms, buyerId);
        send(buyer, "purchase-requests/" + purchase + "/receive", Map.of("location_id", shelf, "warehouse_id", warehouse, "note", "全数合格",
                "unit_cost_cent", 200, "arrived_quantity", 100, "accepted_quantity", 100, "rejected_quantity", 0, "received_at", "2026-10-01T02:00:00Z",
                "evidence_attachment_ids", proof("inventory_purchase_request", purchase))).andExpect(status().isOk());
        return jdbc.queryForObject("SELECT id FROM purchase_receipts WHERE purchase_id=?", String.class, purchase);
    }

    /** 经销售出 sold 箱并签收，客户退回 bad 箱，验收全部为质量问题；返回隔离批次。 */
    private String qualityReturn(int sold, int bad) {
        act(salesId);
        String dealer = dealers.createDealer(new DealerCreateRequest(key(), "退货经销商" + suffix, "9131" + suffix, "法人", "联系人", "13900000000")).id();
        DealerTestDocuments.submit(dealers, evidence, dealer, key());
        act(managerId);
        dealers.reviewDealer(dealer, new DealerReviewRequest(key(), "approve", true, true, true, true, "通过"));
        act(salesId);
        String contract = dealers.createContract(dealer, new DealerContractRequest(key(), "DC-" + suffix, entity, warehouse,
                LocalDate.now().minusDays(1), LocalDate.now().plusYears(1))).id();
        orders.updateContractTerms(contract, new DealerContractTermsRequest(key(), true, 3000, null, 3, 30, 1_000L, 50_000L, "dealer", null, null, null,
                "payment_notified", null, "shipped", null));
        String catalog = dealers.createCatalogDraft(contract, new DealerCatalogDraftRequest(key(), "目录",
                List.of(new DealerCatalogLineRequest(item, "箱", 1_000L, 1300, null)))).id();
        dealers.submitCatalog(catalog, key());
        act(managerId);
        dealers.decideCatalog(catalog, new DealerCatalogDecisionRequest(key(), "approve", "通过"));
        act(salesId);
        String order = orders.createOrderDraft(dealer, new DealerOrderDraftRequest(key(), contract, List.of(new DealerOrderLineRequest(item, "箱", sold, null)), "质量退货")).id();
        orders.submitOrder(order, key());
        act(managerId);
        orders.reviewOrder(order, new DealerOrderDecisionRequest(key(), "approve", "通过"));
        act(salesId);
        String payment = orders.registerPayment(order, new DealerPaymentRequest(key(), "bank_transfer", sold * 500L, Instant.now(), "TXN-" + suffix)).id();
        act(financeId);
        orders.verifyPayment(payment, new DealerPaymentVerifyRequest(key(), "approve", "核验"));
        act(storeId);
        orders.shipOrder(order, new DealerShipRequest(key(), "出库"));
        act(salesId);
        delivery.receive(order, DealerTestDeliveries.full(order, orders.listLines(order).items(), DealerTestDeliveries.proof(evidence, order)));
        String ret = returns.requestReturn(order, new DealerReturnRequest(key(), "quality_issue", List.of(new DealerReturnLineRequest(item, "箱", bad)), "漏液")).id();
        act(managerId);
        returns.decideReturn(ret, new DealerReturnDecisionRequest(key(), "approve", "确认"));
        act(storeId);
        returns.receiveReturn(ret, key());
        returns.inspectReturn(ret, new DealerReturnInspectionRequest(key(), List.of(new DealerReturnInspectionLineRequest(item, "箱", bad, 0, bad, "漏液隔离")),
                "验收", List.of(evidence.uploadAttachment(DealerTestDeliveries.file(), "dealer_return", ret, "other").id())));
        return jdbc.queryForObject("SELECT q.id FROM inventory_quarantine_lots q JOIN dealer_return_lines l ON l.id=q.source_id WHERE l.return_id=?", String.class, ret);
    }

    private ResultActions propose(String receipt, int quantity, String lot, String sale) throws Exception {
        var body = new LinkedHashMap<String, Object>(Map.of("receipt_id", receipt, "quantity", quantity, "return_unit_price_cent", 200,
                "responsibility_terms", "质量问题由供应商承担", "reason", "客户退回漏液", "final_approver_id", managerId, "parallel_lines", financeLine(),
                "evidence_attachment_ids", proof("inventory_purchase_request", purchase), "quarantine_lot_id", lot));
        body.put("consignment_sale_id", sale);
        return send(buyer, "purchase-requests/" + purchase + "/returns", body);
    }

    private ResultActions handOver(String ret) throws Exception {
        return send(buyer, "purchase-returns/" + ret + "/handover", Map.of("handed_over_at", Instant.now().toString(),
                "evidence_attachment_ids", proof("purchase_return", ret)));
    }

    private ResultActions review(String ret) throws Exception {
        return send(finance, "purchase-returns/" + ret + "/finance-review", Map.of("reason", "核对退货单价", "evidence_attachment_ids", proof("purchase_return", ret)));
    }

    private ResultActions sell(String receipt, int quantity) throws Exception {
        return send(buyer, "purchase-requests/" + purchase + "/consignment-sales", Map.of("receipt_id", receipt, "quantity", quantity,
                "sale_basis", "已核验的经销出清单", "source_reference", "OUT-" + quantity, "sold_at", "2026-10-02T02:00:00Z",
                "evidence_attachment_ids", proof("inventory_purchase_request", purchase)));
    }

    private void decide(RequestPostProcessor who, String review, String decision) throws Exception {
        mvc.perform(post("/api/v1/platform/supervisor-review/" + review + "/approve").with(who).contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsBytes(Map.of("decision", decision, "idempotency_key", key(), "comment", "核对实物与单据", "operator_note", "退供审批"))))
                .andExpect(status().isOk());
    }

    private ResultActions send(RequestPostProcessor who, String path, Map<String, ?> body) throws Exception {
        var data = new LinkedHashMap<String, Object>(body);
        data.put("idempotency_key", key());
        return mvc.perform(post(INVENTORY + path).with(who).contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsBytes(data)));
    }

    /** 采购明细里这批隔离实物还能退的数量；不在清单里时为空。 */
    private Integer returnable(String lot) throws Exception {
        var data = json.readTree(mvc.perform(get(INVENTORY + "purchase-requests/" + purchase).with(buyer)).andExpect(status().isOk())
                .andReturn().getResponse().getContentAsByteArray()).at("/data/quarantine_lots");
        for (var row : data) {
            if (lot.equals(row.path("id").asText())) {
                assertThat(row.path("item_id").asText()).isEqualTo(item);
                assertThat(row.path("warehouse_id").asText()).isEqualTo(warehouse);
                return row.path("returnable_quantity").asInt();
            }
        }
        return null;
    }

    private String at(org.springframework.test.web.servlet.MvcResult result, String field) throws Exception {
        return json.readTree(result.getResponse().getContentAsByteArray()).path("data").path(field).asText();
    }

    private List<String> proof(String type, String id) {
        act(buyerId);
        return List.of(evidence.uploadAttachment(DealerTestDeliveries.file(), type, id, "other").id());
    }

    private void assertStock(int total, int available, int quarantined) {
        assertThat(jdbc.queryForMap("SELECT quantity,available_quantity,quarantined_quantity FROM inventory_stock_balances WHERE item_id=? AND location_id=?", item, shelf))
                .containsEntry("quantity", total).containsEntry("available_quantity", available).containsEntry("quarantined_quantity", quarantined);
    }

    private int payable() {
        return jdbc.queryForObject("SELECT a.amount_cent FROM ar_ap_items a JOIN purchase_receipts r ON r.payable_id=a.id WHERE r.purchase_id=?", Integer.class, purchase);
    }

    private int count(String sql, Object... args) {
        return jdbc.queryForObject("SELECT count(*) FROM " + sql, Integer.class, args);
    }

    private List<Map<String, String>> financeLine() {
        return List.of(Map.of("line_code", "finance_review", "final_approver_id", financeId));
    }

    private void act(String user) {
        SecurityContextHolder.getContext().setAuthentication(new UsernamePasswordAuthenticationToken(
                new AccessActor(user, user, "staff", project, null, "active"), "test", List.of()));
    }

    private static String[] with(String[] base, String... more) {
        return java.util.stream.Stream.concat(java.util.Arrays.stream(base), java.util.Arrays.stream(more)).toArray(String[]::new);
    }

    private static String key() {
        return UUID.randomUUID().toString();
    }
}
