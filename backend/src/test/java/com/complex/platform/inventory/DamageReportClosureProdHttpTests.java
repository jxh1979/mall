package com.complex.platform.inventory;

// 文件版本：V0.04

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.complex.platform.bar.BarOrderItemRecord;
import com.complex.platform.bar.BarOrderRecord;
import com.complex.platform.bar.BarRepository;
import com.complex.platform.bar.BarTableRecord;
import com.complex.platform.support.WebLoginFixture;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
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
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * 报损的真实网页登录回归。BSM:1197「报损仅限两种情形：物品长时间存放过期，以及碰落等造成的损坏」没有排除已开封的酒：
 * 按毫升只扣该库位已开瓶余量（第 570 条）；登记前先告知这件按不按高价值处理（第 571 条）；登记时照片视频分栏留存、当场核真假，
 * 扣库存之后补齐现场照片视频、经财务确认才可废弃（第 794 条）；登错了由主管冲回再登（第 572 条）。
 * 存酒作废与报损相反：不分价值高低都要照片视频并经主管复核（第 1217 条），放在这里和低价值报损对照。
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
class DamageReportClosureProdHttpTests {

    @DynamicPropertySource
    static void masterPublicKey(DynamicPropertyRegistry registry) {
        WebLoginFixture.masterPublicKey(registry);
    }

    @Autowired private MockMvc mvc;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private ObjectMapper json;
    @Autowired private InventoryRepository repository;
    @Autowired private BarRepository bars;

    private static final Instant ARRIVED = Instant.parse("2026-10-01T02:00:00Z");

    private final String suffix = String.valueOf(System.nanoTime());
    private final String project = "project_" + suffix, bar = "bar_" + suffix, otherBar = "bar2_" + suffix;
    private final String item = "item_" + suffix, warehouse = "wh_" + suffix, shelf = "loc_" + suffix;
    private WebLoginFixture login;
    private RequestPostProcessor keeper;

    @BeforeEach
    void seed() throws Exception {
        String entity = "be_" + suffix;
        jdbc.update("INSERT INTO projects(id,venue_type,name,status,created_at,updated_at) VALUES(?,'mall','报损回归综合体','active',now(),now())", project);
        jdbc.update("INSERT INTO business_entities(id,entity_name,entity_role,status,created_at,updated_at) VALUES(?,'报损主体','project_company','active',now(),now())", entity);
        jdbc.update("INSERT INTO business_entity_projects(business_entity_id,project_id) VALUES(?,?)", entity, project);
        for (String m : List.of(bar, otherBar)) {
            jdbc.update("INSERT INTO merchants(id,merchant_name,merchant_type,business_entity_id,project_id,status,created_at,updated_at)"
                    + " VALUES(?,?,'bar',?,?,'active',now(),now())", m, m.equals(bar) ? "报损酒吧" : "隔壁酒吧", entity, project);
            jdbc.update("INSERT INTO contracts(id,merchant_id,contract_subject_id,settlement_subject_id,effective_date,expiry_date,lifecycle_status,allowed_business_scope,created_at,updated_at)"
                    + " VALUES(?,?,?,?,current_date-1,current_date+365,'effective','[\"inventory\",\"finance\",\"bar\"]'::jsonb,now(),now())", "ct_" + m, m, entity, entity);
        }
        jdbc.update("INSERT INTO inventory_items(id,item_name,item_type,unit,min_quantity,status,merchant_id,spec_volume_ml,created_at,updated_at)"
                + " VALUES(?,'威士忌七百毫升瓶装','liquor','瓶',0,'active',?,700,now(),now())", item, bar);
        jdbc.update("INSERT INTO warehouses(id,project_id,warehouse_type,name,status,merchant_id) VALUES(?,?,'bar_counter','一号吧台','active',?)",
                warehouse, project, bar);
        jdbc.update("INSERT INTO warehouse_locations(id,warehouse_id) VALUES(?,?)", shelf, warehouse);
        repository.atomicIncreaseStockBalance(item, shelf, 10, "balance_" + suffix, bar, warehouse, project);
        login = new WebLoginFixture(mvc, jdbc);
        keeper = login.staff("keeper_" + suffix, "staff", project, bar, "inventory.stock.move", "inventory.stock.adjust",
                "evidence.attachment.create", "bar.product.manage", "bar.order.create");
    }

    /** 不回滚的三例会留库：综合体不停用，会被别的用例跑的定时任务扫到。 */
    @AfterEach
    void suspendProject() {
        jdbc.update("UPDATE projects SET status='suspended' WHERE id=?", project);
    }

    /** 采购到货流水（与采购收货写入的行同形）：高低价值只看最近一次实际到货价，出厂阈值 5000 元。 */
    private void arrival(long unitCostCent) {
        repository.saveStockMovement(new StockMovementRecord("movement_" + suffix, "inbound", item, null, shelf, 10,
                unitCostCent, null, "purchase_request", "pr_" + suffix, null, null, List.of(), "completed", ARRIVED, bar), project);
    }

    private void opened(int volumeMl) {
        jdbc.update("UPDATE inventory_stock_balances SET opened_volume_ml=? WHERE item_id=? AND location_id=?", volumeMl, item, shelf);
    }

    private ResultActions call(RequestPostProcessor actor, String path, Map<String, ?> body) throws Exception {
        Map<String, Object> data = new LinkedHashMap<>(body);
        data.putIfAbsent("idempotency_key", UUID.randomUUID().toString());
        return mvc.perform(post("/api/v1/" + path).with(actor).contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsBytes(data)));
    }

    /** 后台库存台账「登记报损」的请求形状：amount 是瓶数或毫升（quantity／volume_ml）。 */
    private ResultActions damage(Map<String, ?> amount, List<String> photos, List<String> videos) throws Exception {
        Map<String, Object> line = new LinkedHashMap<>(amount);
        line.put("item_id", item);
        return call(keeper, "inventory/stock-movements/damage", Map.of("from_location_id", shelf, "operator_note", "碰落等损坏：吧台碰落",
                "items", List.of(line), "photo_attachment_ids", photos, "video_attachment_ids", videos));
    }

    private String upload(String name, String mime, String role) throws Exception {
        return upload(keeper, name, mime, role);
    }

    private String upload(RequestPostProcessor who, String name, String mime, String role) throws Exception {
        var response = mvc.perform(multipart("/api/v1/evidence/attachments/upload")
                        .file(new MockMultipartFile("file", name, mime, new byte[]{1, 2, 3}))
                        .param("business_type", "inventory_stock_adjustment").param("attachment_role", role).with(who))
                .andExpect(status().isOk()).andReturn().getResponse();
        return json.readTree(response.getContentAsByteArray()).path("data").path("id").asText();
    }

    private String photo() throws Exception {
        return upload("damage.jpg", "image/jpeg", "photo");
    }

    private String video() throws Exception {
        return upload("damage.mp4", "video/mp4", "video");
    }

    private RequestPostProcessor supervisor() throws Exception {
        return login.staff("supervisor_" + suffix, "staff", project, bar, "inventory.high_value.review");
    }

    private ResultActions decide(RequestPostProcessor who, String decision) throws Exception {
        return decide(who, jdbc.queryForObject("SELECT subject_id FROM inventory_high_value_reviews WHERE merchant_id=?", String.class, bar), decision);
    }

    private ResultActions decide(RequestPostProcessor who, String subject, String decision) throws Exception {
        String review = jdbc.queryForObject("SELECT id FROM inventory_high_value_reviews WHERE subject_id=?", String.class, subject);
        return call(who, "inventory/high-value-reviews/" + review + "/review", Map.of("decision", decision, "reason", "核对无误"));
    }

    private Map<String, Object> balance() {
        return jdbc.queryForMap("SELECT quantity,available_quantity,opened_volume_ml FROM inventory_stock_balances WHERE item_id=? AND location_id=?", item, shelf);
    }

    private List<Map<String, Object>> damageMovements() {
        return jdbc.queryForList("SELECT quantity,volume_ml,total_cost_cent,source_location_id,merchant_id FROM inventory_stock_movements"
                + " WHERE item_id=? AND business_type='inventory_stock_adjustment'", item);
    }

    private List<Map<String, Object>> adjustments() {
        return jdbc.queryForList("SELECT status,quantity,volume_ml,created_by,photo_attachment_ids::text AS photos,"
                + "video_attachment_ids::text AS videos,consumed_batches::text AS batches FROM inventory_stock_adjustments WHERE item_id=?", item);
    }

    private void assertBalance(int bottles, int openedMl) {
        assertThat(balance()).containsEntry("quantity", bottles).containsEntry("available_quantity", bottles).containsEntry("opened_volume_ml", openedMl);
    }

    private void assertUntouched(int openedMl) {
        assertBalance(10, openedMl);
        assertThat(damageMovements()).isEmpty();
        assertThat(adjustments()).isEmpty();
    }

    /** 审批整行更新之后，登记时写下的几栏都还在。 */
    private void assertKept(String status, int bottles, Integer volumeMl, String photo, String video) {
        assertThat(adjustments()).singleElement().satisfies(row -> assertThat(row)
                .containsEntry("status", status).containsEntry("quantity", bottles).containsEntry("volume_ml", volumeMl)
                .containsEntry("created_by", "keeper_" + suffix)
                .containsEntry("photos", "[\"" + photo + "\"]").containsEntry("videos", "[\"" + video + "\"]"));
    }

    @Test
    void openedRemainderIsReportedInMillilitresWithoutTouchingBottles() throws Exception {
        arrival(1_000L);
        // 真实按杯出品：先开一瓶，余量留在库位上。
        var product = call(keeper, "bar/products", Map.of("bar_id", bar, "product_name", "威士忌单杯", "category", "spirit", "price_cent", 5000,
                "status", "active", "inventory_item_id", item, "stock_location_id", shelf, "stock_deduction_required", true,
                "standard_pour_volume", 25)).andExpect(status().isOk()).andReturn().getResponse();
        Instant now = Instant.now();
        String table = "table_" + suffix, order = "order_" + suffix;
        bars.saveTable(new BarTableRecord(table, bar, bar, "台" + suffix, "吧台位", "bar_counter", 4, 0, 0L, "CNY", "active", now, now));
        bars.saveOrder(new BarOrderRecord(order, bar, bar, table, null, null, "staff", "created", 10_000L, "CNY",
                "web", null, null, now, now, "standard", null));
        bars.saveOrderItem(new BarOrderItemRecord("line_" + suffix, order,
                json.readTree(product.getContentAsByteArray()).path("data").path("id").asText(), "威士忌单杯", 2, 5_000L, 10_000L,
                "pending", now, now, null, 0L, false, null, null, null, false, false, null));
        call(keeper, "bar/orders/" + order + "/deliver", Map.of("operator_note", "已送达", "delivery_photo_attachment_ids", List.of(),
                "delivered_items", List.of(Map.of("order_item_id", "line_" + suffix, "quantity", 2)))).andExpect(status().isOk());
        int left = (int) balance().get("opened_volume_ml");
        assertBalance(9, left);
        assertThat(left).isGreaterThan(200);

        damage(Map.of("volume_ml", 200), List.of(), List.of()).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value("completed")).andExpect(jsonPath("$.data.quantity").value(0))
                .andExpect(jsonPath("$.data.volume_ml").value(200)).andExpect(jsonPath("$.data.created_by").value("keeper_" + suffix));

        assertBalance(9, left - 200);
        assertThat(damageMovements()).singleElement().satisfies(row -> assertThat(row).containsEntry("quantity", 0)
                .containsEntry("volume_ml", 200).containsEntry("total_cost_cent", 0L).containsEntry("source_location_id", shelf)
                .containsEntry("merchant_id", bar));
    }

    @Test
    void reportingMoreThanTheOpenedRemainderIsRefused() throws Exception {
        arrival(1_000L);
        opened(150);
        damage(Map.of("volume_ml", 200), List.of(), List.of()).andExpect(status().isConflict())
                .andExpect(jsonPath("$.message").value("该库位已开瓶余量不足"));
        assertUntouched(150);
    }

    @ParameterizedTest
    @CsvSource({"approved,completed,300", "rejected,rejected,500"})
    void highValueMillilitresWaitForTheSupervisorAndKeepWhatWasRegistered(String decision, String status, int openedAfter) throws Exception {
        arrival(600_000L);
        opened(500);
        String photo = photo(), video = video();
        damage(Map.of("volume_ml", 200), List.of(photo), List.of(video)).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value("pending_review"));
        assertBalance(10, 500);
        assertThat(damageMovements()).isEmpty();

        var boss = supervisor();
        mvc.perform(get("/api/v1/inventory/high-value-reviews").with(boss)).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.items[0].subject_summary.quantity").value(0))
                .andExpect(jsonPath("$.data.items[0].subject_summary.volume_ml").value(200));
        decide(boss, decision).andExpect(status().isOk());

        assertBalance(10, openedAfter);
        assertThat(damageMovements()).hasSize("approved".equals(decision) ? 1 : 0)
                .allSatisfy(row -> assertThat(row).containsEntry("quantity", 0).containsEntry("volume_ml", 200).containsEntry("total_cost_cent", 0L));
        assertKept(status, 0, 200, photo, video);
    }

    @Test
    void approvalOfHighValueMillilitresIsRefusedOnceTheRemainderIsGone() throws Exception {
        arrival(600_000L);
        opened(500);
        damage(Map.of("volume_ml", 200), List.of(photo()), List.of(video())).andExpect(status().isOk());
        opened(100);
        decide(supervisor(), "approved").andExpect(status().isConflict()).andExpect(jsonPath("$.message").value("该库位已开瓶余量不足"));
        assertBalance(10, 100);
        assertThat(adjustments()).singleElement().satisfies(row -> assertThat(row).containsEntry("status", "pending_review"));
    }

    @Test
    void approvedHighValueBottlesKeepRegistrantPhotosAndVideos() throws Exception {
        arrival(600_000L);
        String photo = photo(), video = video();
        damage(Map.of("quantity", 3), List.of(photo), List.of(video)).andExpect(status().isOk());
        decide(supervisor(), "approved").andExpect(status().isOk());
        assertBalance(7, 0);
        assertKept("completed", 3, null, photo, video);
    }

    @ParameterizedTest
    @CsvSource(value = {"damage,1,200", "damage,-,-", "damage,-,0", "gain,-,200", "count_correction,-,200"}, nullValues = "-")
    void bottlesAndMillilitresAreExclusiveAndMillilitresAreForDamageOnly(String type, Integer quantity, Integer volumeMl) throws Exception {
        arrival(1_000L);
        opened(500);
        Map<String, Object> line = new LinkedHashMap<>(Map.of("item_id", item, "location_id", shelf));
        line.put("quantity", quantity);
        line.put("volume_ml", volumeMl);
        call(keeper, "inventory/stock-adjustments", Map.of("adjustment_type", type, "reason", "核对数量", "items", List.of(line)))
                .andExpect(status().isBadRequest());
        assertUntouched(500);
    }

    @ParameterizedTest
    @CsvSource({"false,EVIDENCE_ATTACHMENT_NOT_FOUND", "true,EVIDENCE_ATTACHMENT_KIND_MISMATCH"})
    void lowValueDamageRefusesFakeOrMisplacedEvidenceBeforeDeducting(boolean videoAsPhoto, String code) throws Exception {
        arrival(1_000L);
        damage(Map.of("quantity", 1), List.of(videoAsPhoto ? video() : "no_such_" + suffix), List.of()).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.detail_code").value(code));
        assertUntouched(0);
    }

    @Test
    void lowValueDamageRecordsRegistrantEvidenceAndTheBatchesItTook() throws Exception {
        arrival(1_000L);
        for (int n : List.of(1, 9)) {
            repository.saveStockBatch(new InventoryStockBatchRecord("batch" + n + "_" + suffix, item, shelf, "批" + n, null, n,
                    ARRIVED.plusSeconds(86_400L * 365 + n), "active", List.of(), ARRIVED, ARRIVED, bar), project);
        }
        String photo = photo();
        damage(Map.of("quantity", 3), List.of(photo, " "), List.of()).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.photo_attachment_ids[0]").value(photo))
                .andExpect(jsonPath("$.data.consumed_batches[0].batch_id").value("batch1_" + suffix));
        assertBalance(7, 0);
        assertThat(adjustments()).singleElement().satisfies(row -> {
            assertThat(row).containsEntry("created_by", "keeper_" + suffix).containsEntry("photos", "[\"" + photo + "\"]").containsEntry("videos", "[]");
            assertThat(json.readTree((String) row.get("batches"))).isEqualTo(json.readTree(
                    "[{\"batch_id\":\"batch1_" + suffix + "\",\"quantity\":1},{\"batch_id\":\"batch9_" + suffix + "\",\"quantity\":2}]"));
        });
    }

    // ── 第 1217 条（BSM:1197）：全部存酒作废都要照片视频并经主管复核，低价值报损照旧即时扣库存 ──

    /** 散客寄存的一瓶低价值酒，30 天后到期。 */
    private String savedBottle(String label) {
        String id = "sb" + label + "_" + suffix;
        jdbc.update("INSERT INTO saved_bottles(id,bar_project_id,item_id,bottle_name,initial_quantity,remaining_quantity,unit,expire_at,status,"
                + "evidence_attachment_ids,created_at,updated_at,bottle_label_value,customer_name_or_nickname,registration_photo_refs,manual_note,merchant_id)"
                + " VALUES(?,?,?,'寄存威士忌',1,1,'瓶',now()+interval '30 days','stored','[]'::jsonb,now(),now(),?,'散客','[\"photo\"]'::jsonb,'吧台登记',?)",
                id, bar, item, label, bar);
        return id;
    }

    private ResultActions bottle(String id, String action, Map<String, ?> body) throws Exception {
        return call(keeper, "inventory/saved-bottles/" + id + "/" + action, body);
    }

    private ResultActions voided(String id, List<String> photos, List<String> videos) throws Exception {
        return bottle(id, "cancel", Map.of("reason", "瓶身碎裂", "photo_attachment_ids", photos, "video_attachment_ids", videos));
    }

    private ResultActions replaced(String id, String label) throws Exception {
        return bottle(id, "remedy", Map.of("remedy_type", "replacement", "registration_photo_refs", List.of("photo"), "bottle_label_value", "新" + label,
                "operator_note", "同品补存", "location_id", shelf));
    }

    /** 客人手机上刷出一枚取酒码，员工照它取酒。 */
    private String pickupCode(String id, String tag) throws Exception {
        String code = "swp_" + tag + suffix;
        Instant now = Instant.now();
        repository.saveSavedBottlePickupCode(new SavedBottlePickupCodeRecord("spc" + tag + "_" + suffix, id, "guest_" + suffix,
                HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(code.getBytes(StandardCharsets.UTF_8))),
                now, now.plusSeconds(300), 20, "active", null, now));
        return code;
    }

    private ResultActions claimed(String id, String label, String code) throws Exception {
        return bottle(id, "claim", Map.of("verification_code", code, "bottle_label_value", label, "claim_items", List.of(Map.of("quantity", 1))));
    }

    private String bottleStatus(String id) {
        return jdbc.queryForObject("SELECT status FROM saved_bottles WHERE id=?", String.class, id);
    }

    private int reviews() {
        return jdbc.queryForObject("SELECT count(*) FROM inventory_high_value_reviews WHERE merchant_id=?", Integer.class, bar);
    }

    @Test
    void lowValueBottleIsVoidedOnlyAfterAnotherSupervisorSawPhotoAndVideo() throws Exception {
        arrival(1_000L);
        grant("keeper_" + suffix, "bar.saved_bottle.manage", "inventory.high_value.review");
        String broken = savedBottle("1");
        voided(broken, List.of(), List.of()).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.detail_code").value("HIGH_VALUE_EVIDENCE_REQUIRED"));
        assertThat(bottleStatus(broken)).isEqualTo("stored");
        assertThat(reviews()).isZero();

        String code = pickupCode(broken, "1");
        voided(broken, List.of(photo()), List.of(video())).andExpect(status().isOk()).andExpect(jsonPath("$.data.status").value("disputed_frozen"));
        claimed(broken, "1", code).andExpect(status().isConflict());
        replaced(broken, "1").andExpect(status().isConflict()).andExpect(jsonPath("$.detail_code").value("SAVED_BOTTLE_NOT_CANCELLED"))
                .andExpect(jsonPath("$.message").value("存酒须先作废并经主管复核通过，或交平台时登记部分短少后，才能登记补存/赔付"));
        decide(keeper, broken, "approved").andExpect(status().isConflict()).andExpect(jsonPath("$.detail_code").value("HIGH_VALUE_REVIEW_SELF_APPROVAL"));
        assertThat(bottleStatus(broken)).isEqualTo("disputed_frozen");
        assertBalance(10, 0);

        decide(supervisor(), broken, "approved").andExpect(status().isOk());
        assertThat(bottleStatus(broken)).isEqualTo("cancelled");
        assertBalance(10, 0);
        replaced(broken, "1").andExpect(status().isOk());
        assertBalance(9, 0);
    }

    @Test
    void rejectedVoidGivesTheLowValueBottleBackToTheGuest() throws Exception {
        arrival(1_000L);
        grant("keeper_" + suffix, "bar.saved_bottle.manage");
        String kept = savedBottle("2"), before = pickupCode(kept, "2");
        voided(kept, List.of(photo()), List.of(video())).andExpect(status().isOk()).andExpect(jsonPath("$.data.status").value("disputed_frozen"));
        decide(supervisor(), kept, "rejected").andExpect(status().isOk());
        assertThat(bottleStatus(kept)).isEqualTo("stored");
        // 报损放在被拒的取酒之前：被拒会把本例共用的外层事务标成只能回滚，其后的准入判定一律按拦下处理。
        damage(Map.of("quantity", 1), List.of(), List.of()).andExpect(status().isOk()).andExpect(jsonPath("$.data.status").value("completed"));
        assertBalance(9, 0);
        assertThat(reviews()).isOne();
        claimed(kept, "2", before).andExpect(status().isConflict()).andExpect(jsonPath("$.detail_code").value("SAVED_BOTTLE_PICKUP_CODE_INVALID"));
        claimed(kept, "2", pickupCode(kept, "3")).andExpect(status().isOk());
    }

    // ── 第 571 条：登记前先告知这件按不按高价值处理 ──

    private ResultActions highValue(RequestPostProcessor who, String itemId, String locationId) throws Exception {
        var request = get("/api/v1/inventory/high-value-decision").with(who);
        if (itemId != null) {
            request.param("item_id", itemId);
        }
        if (locationId != null) {
            request.param("location_id", locationId);
        }
        return mvc.perform(request);
    }

    @ParameterizedTest
    @CsvSource(value = {"1000,false,below_threshold,最近一次到货价低于高价值阈值", "600000,true,above_threshold,最近一次到货价达到高价值阈值",
            "-,true,cost_unknown,没有到货价，按高价值处理"}, nullValues = "-")
    void highValueIsToldBeforeRegisteringWithoutShowingAnyAmount(Long arrivalPrice, boolean high, String basis, String reason) throws Exception {
        if (arrivalPrice != null) {
            arrival(arrivalPrice);
        }
        var response = highValue(keeper, item, shelf).andExpect(status().isOk()).andReturn().getResponse();
        assertThat(json.readTree(response.getContentAsByteArray()).path("data")).isEqualTo(json.valueToTree(Map.of("item_id", item,
                "high_value", high, "basis", basis, "reason", reason, "saved_bottle_stock", false)));
        // 到货价与阈值也不能从操作日志里漏出去。
        assertThat(jdbc.queryForList("SELECT metadata::text FROM audit_events WHERE event_name='inventory.high_value_decision.viewed' AND business_id=?",
                String.class, item)).singleElement().asString().contains(basis).doesNotContain("cent");
    }

    @Test
    void savedBottleWarehouseIsToldApart() throws Exception {
        arrival(1_000L);
        jdbc.update("INSERT INTO warehouses(id,project_id,warehouse_type,name,status,merchant_id) VALUES(?,?,'saved_bottle','存酒库房','active',?)",
                warehouse + "_s", project, bar);
        highValue(keeper, item, warehouse + "_s").andExpect(status().isOk()).andExpect(jsonPath("$.data.high_value").value(false))
                .andExpect(jsonPath("$.data.saved_bottle_stock").value(true));
        highValue(keeper, item, null).andExpect(status().isOk()).andExpect(jsonPath("$.data.saved_bottle_stock").value(false));
    }

    @Test
    void highValueLookupKeepsMerchantsApartAndNeedsAnOperatingPermission() throws Exception {
        highValue(login.staff("next_" + suffix, "staff", project, otherBar, "inventory.stock.move"), item, null).andExpect(status().isForbidden());
        highValue(login.staff("viewer_" + suffix, "staff", project, bar, "inventory.stock.view"), item, null).andExpect(status().isForbidden());
        highValue(keeper, "none_" + suffix, null).andExpect(status().isNotFound());
        highValue(keeper, null, null).andExpect(status().isBadRequest());
        for (String code : List.of("bar.saved_bottle.manage", "inventory.stocktake.variance_record")) {
            highValue(login.staff(code.replace('.', '_') + suffix, "staff", project, null, code), item, null).andExpect(status().isOk());
        }
    }

    // ── 第 794 条：扣库存之后，补齐现场照片视频、经财务确认才可废弃 ──

    private static final String REPORTS = "inventory/damage-reports";
    private static final String MASTER = "usr_master_authority";

    /** 登记一笔报损，取单号。 */
    private String registered(Map<String, ?> amount, List<String> photos, List<String> videos) throws Exception {
        return json.readTree(damage(amount, photos, videos).andExpect(status().isOk()).andReturn().getResponse().getContentAsByteArray())
                .path("data").path("id").asText();
    }

    /** 不挂商户、归属本综合体的财务业务伙伴。 */
    private RequestPostProcessor finance() throws Exception {
        return login.staff("finance_" + suffix, "staff", project, null, "finance.ar_ap.manage", "evidence.timeline.view");
    }

    private void grant(String userId, String... codes) {
        for (String code : codes) {
            jdbc.update("INSERT INTO role_permissions(role_id,permission_code) VALUES(?,?) ON CONFLICT DO NOTHING", "role_" + userId, code);
        }
    }

    private String elsewhere() {
        String other = "project2_" + suffix;
        jdbc.update("INSERT INTO projects(id,venue_type,name,status,created_at,updated_at) VALUES(?,'mall','另一综合体','active',now(),now()) ON CONFLICT DO NOTHING", other);
        return other;
    }

    private ResultActions reports(RequestPostProcessor who, String query) throws Exception {
        return mvc.perform(get("/api/v1/" + REPORTS + query).with(who));
    }

    private JsonNode firstReport(RequestPostProcessor who) throws Exception {
        return json.readTree(reports(who, "").andExpect(status().isOk()).andReturn().getResponse().getContentAsByteArray())
                .path("data").path("items").path(0);
    }

    private ResultActions evidence(RequestPostProcessor who, String id, List<String> photos, List<String> videos) throws Exception {
        return call(who, REPORTS + "/" + id + "/disposal-evidence", Map.of("photo_attachment_ids", photos, "video_attachment_ids", videos));
    }

    private ResultActions confirm(RequestPostProcessor who, String id) throws Exception {
        return call(who, REPORTS + "/" + id + "/disposal-confirmation", Map.of("note", "照片视频已核对"));
    }

    /** replacement 为空就是整笔作废。 */
    private ResultActions correct(RequestPostProcessor who, String id, Map<String, ?> replacement) throws Exception {
        Map<String, Object> body = new LinkedHashMap<>(Map.of("reason", "数量登错了"));
        body.put("replacement", replacement);
        return call(who, REPORTS + "/" + id + "/corrections", body);
    }

    private String disposalStatus(String id) {
        return jdbc.queryForObject("SELECT CASE WHEN disposal_confirmed_at IS NULL THEN status ELSE 'confirmed' END"
                + " FROM inventory_stock_adjustments WHERE id=?", String.class, id);
    }

    @Test
    void sceneEvidenceIsSupplementedAndThenFinanceConfirmsWithoutTouchingStock() throws Exception {
        arrival(1_000L);
        String id = registered(Map.of("quantity", 2), List.of(), List.of());
        assertBalance(8, 0);
        var finance = finance();
        JsonNode waiting = firstReport(finance);
        assertThat(waiting.path("disposal_status").asText()).isEqualTo("awaiting_evidence");
        assertThat(waiting.path("can_confirm").asBoolean()).isFalse();
        assertThat(waiting.path("confirm_blocked_reason").asText()).contains("照片和视频");

        String photo = photo(), video = video();
        evidence(keeper, id, List.of(photo), List.of()).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.disposal_status").value("awaiting_evidence"));
        evidence(keeper, id, List.of(photo), List.of(video)).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.disposal_status").value("awaiting_finance"))
                .andExpect(jsonPath("$.data.photo_attachment_ids.length()").value(1));
        confirm(finance, id).andExpect(status().isOk()).andExpect(jsonPath("$.data.disposal_status").value("confirmed"))
                .andExpect(jsonPath("$.data.confirm_note").value("照片视频已核对"))
                .andExpect(jsonPath("$.data.confirmed_by_label").value("finance_" + suffix));
        assertBalance(8, 0);
        assertThat(damageMovements()).hasSize(1);
        confirm(finance, id).andExpect(status().isConflict()).andExpect(jsonPath("$.message").value("财务已经确认"));
    }

    @ParameterizedTest
    @CsvSource({"false,false,还缺现场照片和视频，补齐后才能确认", "true,false,还缺现场视频，补齐后才能确认", "false,true,还缺现场照片，补齐后才能确认"})
    void financeCannotConfirmBeforeBothPhotoAndVideoAreThere(boolean hasPhoto, boolean hasVideo, String message) throws Exception {
        arrival(1_000L);
        String id = registered(Map.of("quantity", 1), hasPhoto ? List.of(photo()) : List.of(), hasVideo ? List.of(video()) : List.of());
        confirm(finance(), id).andExpect(status().isConflict()).andExpect(jsonPath("$.message").value(message));
        assertThat(disposalStatus(id)).isEqualTo("completed");
    }

    @ParameterizedTest
    @CsvSource({"true,409", "false,200"})
    void approvedHighValueStillWaitsForAnotherPersonFromFinance(boolean approverHimself, int expected) throws Exception {
        arrival(600_000L);
        String id = registered(Map.of("quantity", 3), List.of(photo()), List.of(video()));
        var boss = supervisor();
        grant("supervisor_" + suffix, "finance.ar_ap.manage");
        assertThat(firstReport(boss).path("disposal_status").asText()).isEqualTo("pending_review");
        decide(boss, "approved").andExpect(status().isOk());
        var finance = finance();
        JsonNode approved = firstReport(finance);
        assertThat(approved.path("disposal_status").asText()).isEqualTo("awaiting_finance");
        assertThat(approved.path("high_value").asBoolean()).isTrue();
        assertThat(approved.path("reviewed_by_label").asText()).isEqualTo("supervisor_" + suffix);
        confirm(approverHimself ? boss : finance, id).andExpect(status().is(expected));
        assertThat(disposalStatus(id)).isEqualTo(approverHimself ? "completed" : "confirmed");
        assertBalance(7, 0);
    }

    @ParameterizedTest
    @CsvSource({"keeper", "helper"})
    void whoeverRegisteredOrSupplementedCannotConfirm(String who) throws Exception {
        arrival(1_000L);
        String photo = photo(), video = video();
        String id = registered(Map.of("quantity", 1), List.of(photo), List.of());
        var helper = login.staff("helper_" + suffix, "staff", project, bar, "inventory.stock.move", "finance.ar_ap.manage");
        evidence(helper, id, List.of(), List.of(video)).andExpect(status().isOk());
        grant("keeper_" + suffix, "finance.ar_ap.manage");
        confirm("helper".equals(who) ? helper : keeper, id).andExpect(status().isConflict())
                .andExpect(jsonPath("$.message").value("登记、补传或复核过这张单的人不能自己确认，须由其他财务或最高权限确认"));
        assertThat(disposalStatus(id)).isEqualTo("completed");
    }

    private String registeredBy(RequestPostProcessor who, List<String> photos, List<String> videos) throws Exception {
        return data(call(who, "inventory/stock-movements/damage", Map.of("from_location_id", shelf, "operator_note", "碰落等损坏：吧台碰落",
                "items", List.of(Map.of("item_id", item, "quantity", 2)), "photo_attachment_ids", photos, "video_attachment_ids", videos))
                .andExpect(status().isOk())).path("id").asText();
    }

    private String registeredByMaster() throws Exception {
        String id = registeredBy(login.master(), List.of(photo()), List.of(video()));
        assertThat(jdbc.queryForObject("SELECT created_by FROM inventory_stock_adjustments WHERE id=?", String.class, id)).isEqualTo(MASTER);
        return id;
    }

    /** 第 568 条：不挂商户的库管替本店登记报损、补传照片视频，单子归本店，本店主管看得到、点得开。 */
    @Test
    void storekeeperWithoutMerchantRegistersAndSupplementsForTheBar() throws Exception {
        arrival(1_000L);
        RequestPostProcessor storekeeper = login.staff("depot_" + suffix, "staff", project, null, "inventory.stock.move", "evidence.attachment.create");
        String id = registeredBy(storekeeper, List.of(), List.of());
        String photo = upload(storekeeper, "damage.jpg", "image/jpeg", "photo");
        evidence(storekeeper, id, List.of(photo), List.of(upload(storekeeper, "damage.mp4", "video/mp4", "video"))).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.disposal_status").value("awaiting_finance"));
        var boss = supervisor();
        grant("supervisor_" + suffix, "evidence.timeline.view");
        assertThat(firstReport(boss).path("id").asText()).isEqualTo(id);
        open(boss, photo).andExpect(status().isOk());
        assertThat(damageMovements()).singleElement().satisfies(row -> assertThat(row).containsEntry("merchant_id", bar));
    }

    @Test
    void masterConfirmsEvenWhatHeRegisteredHimself() throws Exception {
        arrival(1_000L);
        String id = registeredByMaster();
        confirm(login.master(), id).andExpect(status().isOk()).andExpect(jsonPath("$.data.disposal_status").value("confirmed"));
    }

    @ParameterizedTest
    @CsvSource({"other_project", "other_bar", "no_finance_code"})
    void confirmationIsLimitedToFinanceThatReachesTheStock(String who) throws Exception {
        arrival(1_000L);
        String id = registered(Map.of("quantity", 1), List.of(photo()), List.of(video()));
        var actor = switch (who) {
            case "other_project" -> login.staff("far_" + suffix, "staff", elsewhere(), null, "finance.ar_ap.manage");
            case "other_bar" -> login.staff("next_" + suffix, "staff", project, otherBar, "finance.ar_ap.manage");
            default -> login.staff("viewer_" + suffix, "staff", project, bar, "inventory.stock.view");
        };
        confirm(actor, id).andExpect(status().isForbidden());
        assertThat(disposalStatus(id)).isEqualTo("completed");
    }

    @ParameterizedTest
    @CsvSource({"video_as_photo,EVIDENCE_ATTACHMENT_KIND_MISMATCH", "fake,EVIDENCE_ATTACHMENT_NOT_FOUND", "none,VALIDATION_FAILED"})
    void supplementedEvidenceMustBeRealAndInTheRightColumn(String kind, String code) throws Exception {
        arrival(1_000L);
        String id = registered(Map.of("quantity", 1), List.of(), List.of());
        List<String> photos = switch (kind) {
            case "video_as_photo" -> List.of(video());
            case "fake" -> List.of("no_such_" + suffix);
            default -> List.of(" ");
        };
        evidence(keeper, id, photos, List.of()).andExpect(status().isBadRequest()).andExpect(jsonPath("$.detail_code").value(code));
        assertThat(adjustments()).singleElement().satisfies(row -> assertThat(row).containsEntry("photos", "[]").containsEntry("videos", "[]"));
    }

    @Test
    void onlyTheOwnBarSupplementsEvidence() throws Exception {
        arrival(1_000L);
        String id = registered(Map.of("quantity", 1), List.of(), List.of());
        evidence(login.staff("next_" + suffix, "staff", project, otherBar, "inventory.stock.adjust"), id, List.of(photo()), List.of())
                .andExpect(status().isForbidden());
    }

    @Test
    void correctedReportCannotBeConfirmed() throws Exception {
        arrival(1_000L);
        String id = registered(Map.of("quantity", 1), List.of(photo()), List.of(video()));
        correct(supervisor(), id, null).andExpect(status().isOk());
        confirm(finance(), id).andExpect(status().isConflict()).andExpect(jsonPath("$.message").value("这张报损单已经更正"));
    }

    @Test
    void savedBottleStockDisposalStaysWithItsOwnTwoStepApproval() throws Exception {
        arrival(1_000L);
        String saved = warehouse + "_s";
        jdbc.update("INSERT INTO warehouses(id,project_id,warehouse_type,name,status,merchant_id) VALUES(?,?,'saved_bottle','存酒库房','active',?)",
                saved, project, bar);
        repository.atomicIncreaseStockBalance(item, saved, 4, "balance_s_" + suffix, bar, saved, project);
        call(keeper, "inventory/stock-adjustments", Map.of("adjustment_type", "damage", "reason", "过期",
                "items", List.of(Map.of("item_id", item, "location_id", saved, "quantity", 1)))).andExpect(status().isOk());
        String id = jdbc.queryForObject("SELECT id FROM inventory_stock_adjustments WHERE item_id=?", String.class, item);
        var finance = finance();
        reports(finance, "").andExpect(status().isOk()).andExpect(jsonPath("$.data.total").value(0));
        confirm(finance, id).andExpect(status().isConflict());
    }

    /** 第 568 条：平台侧替本店报废存酒库房的酒，所传照片不挂商户；这类单子不进报损清单，本店主管批之前照样点得开。 */
    @Test
    void photoOfASavedBottleDisposalOpensForTheBar() throws Exception {
        arrival(1_000L);
        String saved = warehouse + "_s";
        jdbc.update("INSERT INTO warehouses(id,project_id,warehouse_type,name,status,merchant_id) VALUES(?,?,'saved_bottle','存酒库房','active',?)",
                saved, project, bar);
        repository.atomicIncreaseStockBalance(item, saved, 4, "balance_s_" + suffix, bar, saved, project);
        RequestPostProcessor storekeeper = login.staff("depot_" + suffix, "staff", project, null, "inventory.stock.move", "evidence.attachment.create");
        String photo = upload(storekeeper, "damage.jpg", "image/jpeg", "photo");
        call(storekeeper, "inventory/stock-movements/damage", Map.of("from_location_id", saved, "operator_note", "碰落等损坏：瓶身破损",
                "items", List.of(Map.of("item_id", item, "quantity", 1)), "photo_attachment_ids", List.of(photo))).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value("pending_review"));
        var boss = supervisor();
        grant("supervisor_" + suffix, "evidence.timeline.view");
        open(boss, photo).andExpect(status().isOk());
        reports(boss, "").andExpect(status().isOk()).andExpect(jsonPath("$.data.total").value(0));
        open(login.staff("next_" + suffix, "staff", project, otherBar, "inventory.high_value.review", "evidence.timeline.view"), photo)
                .andExpect(status().isForbidden());
    }

    @Test
    void closingTheFinanceCapabilityStopsConfirmation() throws Exception {
        arrival(1_000L);
        String id = registered(Map.of("quantity", 1), List.of(photo()), List.of(video()));
        var finance = finance();
        assertThat(jdbc.update("UPDATE terminal_capability_switches SET enabled=FALSE WHERE capability_code='finance.ar_ap.manage'")).isPositive();
        confirm(finance, id).andExpect(jsonPath("$.detail_code").value("TERMINAL_DISABLED"));
        assertThat(disposalStatus(id)).isEqualTo("completed");
    }

    // ── 第 794 条：财务要先看得到单子与照片视频 ──

    private ResultActions open(RequestPostProcessor who, String attachment) throws Exception {
        return mvc.perform(get("/api/v1/evidence/attachments/" + attachment + "/file").with(who));
    }

    @Test
    void financePartnerWithoutMerchantSeesTheReportAndOpensItsPhoto() throws Exception {
        arrival(1_000L);
        String photo = photo();
        String id = registered(Map.of("quantity", 2), List.of(photo), List.of(video()));
        var finance = finance();
        jdbc.update("INSERT INTO staff_profiles(id,project_id,merchant_id,user_id,name,registration_status,status,created_at,updated_at)"
                + " VALUES(?,?,?,?,'王库管','approved','active',now(),now())", "sp_" + suffix, project, bar, "keeper_" + suffix);
        open(finance, photo).andExpect(status().isOk());
        String body = reports(finance, "").andExpect(status().isOk()).andExpect(jsonPath("$.data.total").value(1))
                .andExpect(jsonPath("$.data.items[0].id").value(id)).andExpect(jsonPath("$.data.items[0].item_name").value("威士忌七百毫升瓶装"))
                .andExpect(jsonPath("$.data.items[0].created_by_label").value("王库管（keeper_" + suffix + "）"))
                .andExpect(jsonPath("$.data.items[0].photo_attachment_ids[0]").value(photo))
                .andReturn().getResponse().getContentAsString(java.nio.charset.StandardCharsets.UTF_8);
        // PGM:660：没有价格权限的人不能从这里看到成本与到货价。
        assertThat(body).doesNotContain("cost").doesNotContain("cent");
    }

    @Test
    void financeOfAnotherProjectNeitherListsNorOpens() throws Exception {
        arrival(1_000L);
        String photo = photo();
        registered(Map.of("quantity", 2), List.of(photo), List.of());
        var far = login.staff("far_" + suffix, "staff", elsewhere(), null, "finance.ar_ap.manage", "evidence.timeline.view");
        reports(far, "").andExpect(status().isOk()).andExpect(jsonPath("$.data.total").value(0));
        open(far, photo).andExpect(status().isForbidden());
    }

    @Test
    void barStaffSeeOnlyTheirOwnBarAndMasterSeesAll() throws Exception {
        arrival(1_000L);
        String id = registered(Map.of("quantity", 2), List.of(), List.of());
        reports(keeper, "").andExpect(status().isOk()).andExpect(jsonPath("$.data.total").value(1));
        reports(login.staff("next_" + suffix, "staff", project, otherBar, "inventory.stock.view"), "").andExpect(status().isOk())
                .andExpect(jsonPath("$.data.total").value(0));
        reports(login.master(), "").andExpect(status().isOk()).andExpect(jsonPath("$.data.items[0].id").value(id));
        reports(login.staff("nobody_" + suffix, "staff", project, bar, "bar.order.create"), "").andExpect(status().isForbidden());
    }

    @Test
    void reportsAreFilteredByStepAndPaged() throws Exception {
        arrival(1_000L);
        String photo = photo(), video = video();
        String first = registered(Map.of("quantity", 1), List.of(photo), List.of(video));
        registered(Map.of("quantity", 1), List.of(photo), List.of(video));
        registered(Map.of("quantity", 1), List.of(), List.of());
        reports(keeper, "?disposal_status=awaiting_finance&page=2&page_size=1").andExpect(status().isOk())
                .andExpect(jsonPath("$.data.total").value(2)).andExpect(jsonPath("$.data.items.length()").value(1))
                .andExpect(jsonPath("$.data.items[0].id").value(first));
    }

    @Test
    void uploaderStillPreviewsBeforeSubmitting() throws Exception {
        grant("keeper_" + suffix, "evidence.timeline.view");
        open(keeper, photo()).andExpect(status().isOk());
    }

    @ParameterizedTest
    @CsvSource({"keeper,confirm,false", "keeper,correct,false", "supervisor,confirm,false", "supervisor,correct,true",
            "finance,confirm,true", "finance,correct,false"})
    void whatTheListAllowsIsWhatTheActionAccepts(String who, String action, boolean allowed) throws Exception {
        arrival(1_000L);
        String id = registered(Map.of("quantity", 1), List.of(photo()), List.of(video()));
        grant("keeper_" + suffix, "finance.ar_ap.manage", "inventory.high_value.review");
        var actor = switch (who) {
            case "keeper" -> keeper;
            case "supervisor" -> supervisor();
            default -> finance();
        };
        JsonNode row = firstReport(actor);
        assertThat(row.path("can_" + action).asBoolean()).isEqualTo(allowed);
        assertThat(row.hasNonNull(action + "_blocked_reason")).isNotEqualTo(allowed);
        int code = ("confirm".equals(action) ? confirm(actor, id) : correct(actor, id, null)).andReturn().getResponse().getStatus();
        assertThat(code == 200).as("列表与实际一致，实际返回 %s", code).isEqualTo(allowed);
    }

    // ── 第 572 条：登错了由主管更正，原单整笔冲回 ──

    private long outboundCost(String merchant, String projectId) {
        Instant now = Instant.now();
        return repository.sumOutboundCost(merchant, projectId, "", "", now.minusSeconds(3_600), now.plusSeconds(3_600)).outboundTotalCostCent();
    }

    private void batches(int... quantities) {
        for (int n : quantities) {
            repository.saveStockBatch(new InventoryStockBatchRecord("batch" + n + "_" + suffix, item, shelf, "批" + n, null, n,
                    ARRIVED.plusSeconds(86_400L * 365 + n), "active", List.of(), ARRIVED, ARRIVED, bar), project);
        }
    }

    private Map<String, Object> batch(int n) {
        return jdbc.queryForMap("SELECT quantity,status FROM inventory_stock_batches WHERE id=?", "batch" + n + "_" + suffix);
    }

    private Map<String, Object> line(String itemId, String unit, int amount) {
        return Map.of("item_id", itemId, "location_id", shelf, unit, amount);
    }

    private List<Map<String, Object>> reversals() {
        return jdbc.queryForList("SELECT movement_type,quantity,volume_ml,total_cost_cent,source_location_id,target_location_id,merchant_id,project_id,operator_id"
                + " FROM inventory_stock_movements WHERE item_id=? AND business_type='inventory_stock_adjustment_correction'", item);
    }

    @Test
    void correctedQuantityEndsUpAsIfItHadBeenRegisteredRightAtFirst() throws Exception {
        arrival(1_000L);
        batches(1, 9);
        String photo = photo();
        String id = registered(Map.of("quantity", 5), List.of(photo), List.of());
        var boss = supervisor();
        correct(boss, id, line(item, "quantity", 3)).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.original.disposal_status").value("corrected"))
                .andExpect(jsonPath("$.data.original.quantity").value(5))
                .andExpect(jsonPath("$.data.original.correction_reason").value("数量登错了"))
                .andExpect(jsonPath("$.data.original.corrected_by_label").value("supervisor_" + suffix))
                .andExpect(jsonPath("$.data.replacement.quantity").value(3))
                .andExpect(jsonPath("$.data.replacement.reason").value("碰落等损坏：吧台碰落"))
                .andExpect(jsonPath("$.data.replacement.photo_attachment_ids[0]").value(photo))
                .andExpect(jsonPath("$.data.replacement.corrects_adjustment_id").value(id));
        assertBalance(7, 0);
        assertThat(batch(1)).containsEntry("quantity", 0).containsEntry("status", "consumed");
        assertThat(batch(9)).containsEntry("quantity", 7).containsEntry("status", "active");
        assertThat(outboundCost(bar, null)).isEqualTo(3_000L);
        assertThat(jdbc.queryForMap("SELECT on_hand_quantity,total_cost_cent FROM inventory_item_cost_state WHERE item_id=?", item))
                .containsEntry("total_cost_cent", 7_000L);
        assertThat(damageMovements()).extracting(row -> row.get("quantity")).containsExactlyInAnyOrder(5, 3);
        assertThat(reversals()).singleElement().satisfies(row -> assertThat(row).containsEntry("movement_type", "return").containsEntry("quantity", 5)
                .containsEntry("total_cost_cent", 5_000L).containsEntry("target_location_id", shelf).containsEntry("operator_id", "supervisor_" + suffix));
        assertThat(firstReport(boss).path("disposal_status").asText()).isEqualTo("awaiting_evidence");
        reports(boss, "?disposal_status=corrected").andExpect(jsonPath("$.data.total").value(1))
                .andExpect(jsonPath("$.data.items[0].corrected_to_id").isNotEmpty());
    }

    private String anotherItem(long arrivalPrice) {
        String other = "item2_" + suffix;
        jdbc.update("INSERT INTO inventory_items(id,item_name,item_type,unit,min_quantity,status,merchant_id,created_at,updated_at)"
                + " VALUES(?,'另一种酒','liquor','瓶',0,'active',?,now(),now())", other, bar);
        repository.atomicIncreaseStockBalance(other, shelf, 6, "balance2_" + suffix, bar, warehouse, project);
        repository.saveStockMovement(new StockMovementRecord("movement2_" + suffix, "inbound", other, null, shelf, 6, arrivalPrice, null,
                "purchase_request", "pr2_" + suffix, null, null, List.of(), "completed", ARRIVED, bar), project);
        return other;
    }

    @ParameterizedTest
    @CsvSource({"1000,completed,5", "600000,pending_review,6"})
    void wrongItemGoesBackInFullAndTheRightOneIsRegisteredByItsOwnValue(long price, String status, int otherLeft) throws Exception {
        arrival(1_000L);
        String other = anotherItem(price);
        String id = registered(Map.of("quantity", 2), List.of(photo()), List.of(video()));
        correct(supervisor(), id, line(other, "quantity", 1)).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.replacement.status").value(status)).andExpect(jsonPath("$.data.replacement.item_id").value(other));
        assertBalance(10, 0);
        assertThat(jdbc.queryForObject("SELECT available_quantity FROM inventory_stock_balances WHERE item_id=?", Integer.class, other)).isEqualTo(otherLeft);
    }

    /** 真提交、真回滚：类级事务里看不出「整笔回滚」。 */
    @Test
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    void replacementThatCannotBeRegisteredLeavesTheOriginalUntouched() throws Exception {
        arrival(1_000L);
        String other = anotherItem(600_000L);
        String id = registered(Map.of("quantity", 2), List.of(), List.of());
        correct(supervisor(), id, line(other, "quantity", 1)).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.detail_code").value("HIGH_VALUE_EVIDENCE_REQUIRED"));
        assertThat(disposalStatus(id)).isEqualTo("completed");
        assertBalance(8, 0);
        assertThat(reversals()).isEmpty();
    }

    private JsonNode data(ResultActions result) throws Exception {
        return json.readTree(result.andReturn().getResponse().getContentAsByteArray()).path("data");
    }

    private String stocktake() throws Exception {
        grant("keeper_" + suffix, "inventory.stocktake.create", "inventory.stocktake.variance_record");
        return "inventory/stocktakes/" + data(call(keeper, "inventory/stocktakes", Map.of("warehouse_id", warehouse))
                .andExpect(status().isOk())).path("id").asText() + "/variances";
    }

    private ResultActions variance(String stocktake, String itemId, int counted, Instant at) throws Exception {
        return call(keeper, stocktake, Map.of("item_id", itemId, "counted_qty", counted, "reason", "overage", "counted_at", at.toString()));
    }

    private ResultActions approve(String stocktake, String variance) throws Exception {
        return call(login.staff("checker_" + suffix, "staff", project, bar, "inventory.stocktake.variance_review"),
                stocktake + "/" + variance + "/review", Map.of("decision", "approved"));
    }

    /** 原有 10 瓶，实碎 3 瓶、误登 5 瓶，清点得 7 瓶：更正与盘点谁先谁后，多扣的 2 瓶都只补一次。真提交、真回滚。 */
    @ParameterizedTest
    @CsvSource(value = {"更正4 更正3 登记 批准,-", "登记 更正3 批准,登记之后这件物料的账面数已变", "登记 批准 更正3,盘点已按实物核过",
            "更正4 登记 批准 更正3,盘点已按实物核过"}, nullValues = "-")
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    void bottlesTakenByMistakeComeBackOnceWhicheverOfCountAndCorrectionIsFirst(String order, String lastRefusal) throws Exception {
        arrival(1_000L);
        String report = registered(Map.of("quantity", 5), List.of(), List.of()), stocktake = stocktake(), variance = null;
        Instant counted = Instant.now();
        String[] steps = order.split(" ");
        for (int i = 0; i < steps.length; i++) {
            ResultActions done = switch (steps[i]) {
                case "登记" -> variance(stocktake, item, 7, counted);
                case "批准" -> approve(stocktake, variance);
                default -> correct(login.staff("boss" + i + "_" + suffix, "staff", project, bar, "inventory.high_value.review"), report,
                        line(item, "quantity", steps[i].charAt(2) - '0'));
            };
            if (lastRefusal != null && i == steps.length - 1) {
                done.andExpect(status().isConflict()).andExpect(jsonPath("$.message").value(org.hamcrest.Matchers.containsString(lastRefusal)));
                break;
            }
            JsonNode data = data(done.andExpect(status().isOk()));
            variance = "登记".equals(steps[i]) ? data.path("id").asText() : variance;
            report = steps[i].startsWith("更正") ? data.path("replacement").path("id").asText() : report;
        }
        assertBalance(7, 0);
        assertThat(disposalStatus(report)).isEqualTo("completed");
    }

    /** 该报的是另一种酒，盘点时它已经按少 2 瓶核过：换物料更正不能再扣一遍。 */
    @Test
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    void theRightItemAlreadyCountedShortIsNotDeductedAgain() throws Exception {
        arrival(1_000L);
        String other = anotherItem(1_000L), id = registered(Map.of("quantity", 2), List.of(), List.of()), stocktake = stocktake();
        approve(stocktake, data(variance(stocktake, other, 4, Instant.now()).andExpect(status().isOk())).path("id").asText()).andExpect(status().isOk());
        correct(supervisor(), id, line(other, "quantity", 2)).andExpect(status().isConflict());
        assertThat(jdbc.queryForObject("SELECT available_quantity FROM inventory_stock_balances WHERE item_id=?", Integer.class, other)).isEqualTo(4);
        assertBalance(8, 0);
        assertThat(disposalStatus(id)).isEqualTo("completed");
    }

    /** 第 1048 条：低价值报损清点前登记、清点后才更正成高价值的另一种酒，还在等复核：清点时它已经不在架上，账面数要先减掉。 */
    @Test
    void theHighValueReplacementStillPendingIsOffTheBookOfTheEarlierCount() throws Exception {
        arrival(1_000L);
        String other = anotherItem(600_000L), id = registered(Map.of("quantity", 2), List.of(photo()), List.of(video()));
        Instant counted = Instant.now();
        correct(supervisor(), id, line(other, "quantity", 1)).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.replacement.status").value("pending_review"));
        assertThat(repository.bookQuantityAt(other, warehouse, counted)).isEqualTo(5);
    }

    /** 更正只改数量或物料，照片视频还是原来那些人交的，他们同样不能确认更正后的这张。 */
    @ParameterizedTest
    @CsvSource({"keeper,409", "helper,409", "finance,200"})
    void whoeverHandledTheOriginalCannotConfirmTheCorrectedOne(String who, int expected) throws Exception {
        arrival(1_000L);
        String photo = photo(), video = video(), id = registered(Map.of("quantity", 5), List.of(photo), List.of());
        var helper = login.staff("helper_" + suffix, "staff", project, bar, "inventory.stock.move", "finance.ar_ap.manage");
        evidence(helper, id, List.of(), List.of(video)).andExpect(status().isOk());
        grant("keeper_" + suffix, "finance.ar_ap.manage");
        String next = data(correct(supervisor(), id, line(item, "quantity", 3)).andExpect(status().isOk())).path("replacement").path("id").asText();
        var actor = "keeper".equals(who) ? keeper : "helper".equals(who) ? helper : finance();
        JsonNode row = firstReport(actor);
        assertThat(row.path("id").asText()).isEqualTo(next);
        assertThat(row.path("can_confirm").asBoolean()).isEqualTo(expected == 200);
        confirm(actor, next).andExpect(status().is(expected));
    }

    @Test
    void supervisorWithoutMerchantCorrectsAndTheCostStaysWithTheBar() throws Exception {
        arrival(1_000L);
        String id = registered(Map.of("quantity", 5), List.of(), List.of());
        String second = registered(Map.of("quantity", 1), List.of(), List.of());
        var partner = login.staff("partner_" + suffix, "staff", project, null, "inventory.high_value.review");
        var owner = "SELECT merchant_id,project_id,warehouse_id FROM inventory_stock_balances WHERE item_id=?";
        var before = jdbc.queryForMap(owner, item);
        correct(partner, id, null).andExpect(status().isOk()).andExpect(jsonPath("$.data.replacement").doesNotExist());
        assertBalance(9, 0);
        assertThat(outboundCost(bar, null)).isEqualTo(1_000L);
        assertThat(outboundCost(null, project)).isEqualTo(1_000L);
        assertThat(jdbc.queryForMap(owner, item)).isEqualTo(before);
        assertThat(reversals()).singleElement().satisfies(row -> assertThat(row).containsEntry("merchant_id", bar).containsEntry("project_id", project));
        assertThat(firstReport(partner).has("can_replace")).as("更正内容不再分人").isFalse();
        String next = data(correct(partner, second, line(item, "quantity", 2)).andExpect(status().isOk())).path("replacement").path("id").asText();
        assertBalance(8, 0);
        assertThat(outboundCost(bar, null)).isEqualTo(2_000L);
        assertThat(jdbc.queryForObject("SELECT merchant_id FROM inventory_stock_adjustments WHERE id=?", String.class, next)).isEqualTo(bar);
    }

    /** 不挂商户、归属另一综合体的员工：own 只到他本综合体，here 经可跨项目角色到这家酒吧所在综合体。 */
    private RequestPostProcessor roaming(String name, String own, String here) throws Exception {
        String user = name + "_" + suffix, role = "roam_" + user;
        var who = login.staff(user, "staff", elsewhere(), null, own);
        jdbc.update("INSERT INTO roles(id,role_name,description,data_scope,status,created_at) VALUES(?,?,'可跨项目','project','active',now())",
                role, "可跨项目角色" + System.nanoTime());
        jdbc.update("INSERT INTO role_permissions(role_id,permission_code) VALUES(?,?)", role, here);
        jdbc.update("INSERT INTO role_viewable_projects(role_id,viewable_id) VALUES(?,?)", role, project);
        jdbc.update("INSERT INTO user_roles(user_id,role_id) VALUES(?,?)", user, role);
        return who;
    }

    /** 更正连同重登的那一张都按主管复核码的范围办，他手里只到本综合体的库存移动码不拦。 */
    @Test
    void correctionReachesAsFarAsTheReviewPermissionDoes() throws Exception {
        arrival(1_000L);
        String id = registered(Map.of("quantity", 5), List.of(), List.of());
        var boss = roaming("roamer", "inventory.stock.move", "inventory.high_value.review");
        assertThat(firstReport(boss).path("can_correct").asBoolean()).isTrue();
        correct(boss, id, line(item, "quantity", 3)).andExpect(status().isOk());
        assertBalance(7, 0);
    }

    /** 库存调整只认调整码的范围，库存移动码到得了的综合体不算。 */
    @Test
    void adjustmentReachesOnlyAsFarAsTheAdjustPermissionDoes() throws Exception {
        arrival(1_000L);
        var clerk = roaming("clerk", "inventory.stock.adjust", "inventory.stock.move");
        call(clerk, "inventory/stock-adjustments", Map.of("adjustment_type", "gain", "reason", "盘盈",
                "items", List.of(Map.of("item_id", item, "location_id", shelf, "quantity", 1))))
                .andExpect(status().isForbidden()).andExpect(jsonPath("$.detail_code").value("CROSS_PROJECT_FORBIDDEN"));
        assertBalance(10, 0);
    }

    @Test
    void registrantCannotCorrectHisOwnReport() throws Exception {
        arrival(1_000L);
        String id = registered(Map.of("quantity", 5), List.of(), List.of());
        grant("keeper_" + suffix, "inventory.high_value.review");
        correct(keeper, id, null).andExpect(status().isConflict())
                .andExpect(jsonPath("$.message").value("登记人不能更正自己登记的单，须由其他主管或最高权限更正"));
        assertBalance(5, 0);
    }

    @Test
    void masterVoidsEvenWhatHeRegisteredHimself() throws Exception {
        arrival(1_000L);
        String id = registeredByMaster();
        correct(login.master(), id, null).andExpect(status().isOk());
        assertBalance(10, 0);
    }

    @Test
    void repeatedSubmissionReversesOnceAndCorrectedReportsStayCorrected() throws Exception {
        arrival(1_000L);
        String id = registered(Map.of("quantity", 5), List.of(), List.of());
        var boss = supervisor();
        Map<String, Object> once = Map.of("reason", "登错了", "idempotency_key", UUID.randomUUID().toString());
        for (int i = 0; i < 2; i++) {
            call(boss, REPORTS + "/" + id + "/corrections", once).andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.original.disposal_status").value("corrected"));
        }
        assertBalance(10, 0);
        assertThat(reversals()).hasSize(1);
        correct(boss, id, null).andExpect(status().isConflict()).andExpect(jsonPath("$.message").value("这张报损单已经更正"));
    }

    @Test
    void approvedHighValueReportIsNotCorrectedHere() throws Exception {
        arrival(600_000L);
        String id = registered(Map.of("quantity", 3), List.of(photo()), List.of(video()));
        decide(supervisor(), "approved").andExpect(status().isOk());
        correct(login.staff("chief_" + suffix, "staff", project, bar, "inventory.high_value.review"), id, null).andExpect(status().isConflict());
        assertBalance(7, 0);
    }

    @ParameterizedTest
    @CsvSource({"no_reason,400", "other_bar,403", "gain,409"})
    void correctionNeedsAReasonTheRightBarAndADamageReport(String what, int expected) throws Exception {
        arrival(1_000L);
        String id = registered(Map.of("quantity", 1), List.of(), List.of());
        if ("gain".equals(what)) {
            jdbc.update("UPDATE inventory_stock_adjustments SET adjustment_type='gain' WHERE id=?", id);
        }
        var actor = "other_bar".equals(what) ? login.staff("next_" + suffix, "staff", project, otherBar, "inventory.high_value.review") : supervisor();
        call(actor, REPORTS + "/" + id + "/corrections", Map.of("reason", "no_reason".equals(what) ? " " : "登错了")).andExpect(status().is(expected));
        assertBalance(9, 0);
    }

    @Test
    void voidedMillilitresReturnToTheOpenedRemainderOnly() throws Exception {
        arrival(1_000L);
        opened(500);
        String id = registered(Map.of("volume_ml", 200), List.of(), List.of());
        assertBalance(10, 300);
        correct(supervisor(), id, null).andExpect(status().isOk());
        assertBalance(10, 500);
        assertThat(outboundCost(bar, null)).isZero();
        assertThat(reversals()).singleElement().satisfies(row -> assertThat(row).containsEntry("quantity", 0).containsEntry("volume_ml", 200)
                .containsEntry("total_cost_cent", 0L));
    }
}
