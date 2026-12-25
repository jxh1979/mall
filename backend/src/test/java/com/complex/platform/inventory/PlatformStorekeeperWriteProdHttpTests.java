package com.complex.platform.inventory;

// 文件版本：V0.01

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;

import com.complex.platform.support.WebLoginFixture;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.jayway.jsonpath.JsonPath;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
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

/**
 * 第 568、1254、594、611 条（BSM:1165「记录入库、出库、调拨、盘点、报损、报溢和库存调整。」；PGM:659 按综合体分别授权；PGM:948「库存报损和盘点差异，
 * 都要看商户归属、合同范围和复核权限」；BSM:576「最高权限本人发起的操作，不需要经过任何审批」）：不挂商户的库管在够得着的综合体里登记平台物料与商户物料，
 * 越界逐个 403；平台侧代办的单据归父对象；最高权限报的高价值提交即批，照片视频照旧要。甲乙两个综合体各一家酒吧、三个平台库房、一个吧台、一个存酒库房。
 * prod 档真实网页登录，夹具随事务回滚；一次失败会把共用事务标成只回滚，要过准入闸的动作都排在预期失败之前。
 */
@AutoConfigureMockMvc
@ActiveProfiles("prod")
@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:postgresql://127.0.0.1:5432/complex_test",
        "spring.datasource.username=complex",
        "spring.datasource.password=${COMPLEX_DATABASE_PASSWORD:complex_dev_pwd}",
        "complex.database.credential-separation.enforced=false",
        "ticket.credential.signing.secret=prod-test-ticket-signing-secret-32-bytes-minimum",
        "bar.invitation.signing.secret=prod-test-bar-invitation-signing-secret-32-bytes-minimum",
        "compliance.wecom.webhook.signing.secret=prod-test-wecom-webhook-signing-secret-32-bytes-minimum",
        "keyvault.keys.pii=prod-test-pii-keyvault-secret-32-bytes-minimum",
        "keyvault.keys.pii-index=prod-test-pii-index-blind-secret-32-bytes-minimum"
})
@Transactional
class PlatformStorekeeperWriteProdHttpTests {

    private static final String OTHER_PROJECT = "CROSS_PROJECT_FORBIDDEN";
    private static final String OTHER_MERCHANT = "CROSS_MERCHANT_FORBIDDEN";
    private static final String NO_MERCHANT = "MERCHANT_SCOPE_REQUIRED";
    private static final String MASTER = "usr_master_authority";
    private static final String[] KEEP = {"inventory.stock.move", "inventory.stock.adjust", "inventory.stock.view", "inventory.warehouse.manage",
            "inventory.trace_code.register", "inventory.supplier.view", "inventory.supplier.manage", "evidence.attachment.create", "bar.saved_bottle.manage"};
    private static final String REVIEW = "inventory.high_value.review";
    /** 到货价，分；出厂阈值 5000 元。 */
    private static final long LOW = 1_000L;
    private static final long HIGH = 600_000L;

    @DynamicPropertySource
    static void masterPublicKey(DynamicPropertyRegistry registry) {
        WebLoginFixture.masterPublicKey(registry);
    }

    @Autowired private MockMvc mvc;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private ObjectMapper json;

    private final String s = String.valueOf(System.nanoTime());
    private WebLoginFixture web;
    private Side a;
    private Side b;
    private int seq;

    /** 综合体、酒吧；总库、消耗品库、礼品库是平台的，吧台与存酒库房是酒吧的。 */
    private record Side(String tag, String project, String bar, String main, String supplies, String gifts, String counter, String cellar) {
    }

    @BeforeEach
    void seed() throws Exception {
        web = new WebLoginFixture(mvc, jdbc);
        a = side("a", "甲");
        b = side("b", "乙");
    }

    // ---------- 568-R1：登记库存移动与报损 ----------

    /** 甲综合体的库管把平台物料入甲总库、调到甲消耗品库、出库、报损，余额与流水对得上，流水不挂商户、记在甲综合体。 */
    @Test
    void storekeeperWorksPlatformStockInHerComplex() throws Exception {
        String water = item(a, null, LOW);
        RequestPostProcessor keeper = keeper(a);
        ok("入库", in(keeper, water, a.main(), 10));
        ok("调到消耗品库", transfer(keeper, water, a.main(), a.supplies(), 4));
        ok("出库", out(keeper, water, a.supplies(), 1));
        ok("报损", damage(keeper, water, a.supplies(), 1)).andExpect(jsonPath("$.data.status").value("completed"));

        assertThat(left(water, a.main())).isEqualTo(6);
        assertThat(left(water, a.supplies())).isEqualTo(2);
        assertThat(jdbc.queryForList("SELECT movement_type || ' ' || quantity FROM inventory_stock_movements WHERE item_id = ? AND merchant_id IS NULL"
                + " AND project_id = ? AND business_type IS DISTINCT FROM 'purchase_request'", String.class, water, a.project()))
                .containsExactlyInAnyOrder("inbound 10", "transfer 4", "outbound 1", "damage 1");
        String wine = item(a, a.bar(), LOW);
        stock(wine, a.counter(), 3);
        ok("甲综合体里酒吧的物料也归她管", out(keeper, wine, a.counter(), 1));
        assertThat(left(wine, a.counter())).isEqualTo(2);
    }

    /** 来源或目标库位在乙综合体、物料是乙吧的、库位没建档的都 403，余额与幂等记录不动；商户员工、外部人员照旧拦。 */
    @Test
    void storekeeperStaysInReach() throws Exception {
        String water = item(a, null, LOW);
        stock(water, a.main(), 5);
        stock(water, b.main(), 5);
        String theirs = item(b, b.bar(), LOW);
        stock(theirs, b.counter(), 5);
        RequestPostProcessor keeper = keeper(a);
        int records = idempotencyRecords();
        refused("乙总库出库", out(keeper, water, b.main(), 1), OTHER_PROJECT);
        refused("乙总库入库", in(keeper, water, b.main(), 1), OTHER_PROJECT);
        refused("乙总库调到甲总库", transfer(keeper, water, b.main(), a.main(), 1), OTHER_PROJECT);
        refused("甲总库调到乙总库", transfer(keeper, water, a.main(), b.main(), 1), OTHER_PROJECT);
        refused("没建档的库位出库", out(keeper, water, "没建档" + s, 1), OTHER_PROJECT);
        refused("乙吧物料出库", out(keeper, theirs, b.counter(), 1), OTHER_PROJECT);
        refused("甲吧员工动乙吧物料", out(barStaff(a), theirs, b.counter(), 1), OTHER_MERCHANT);
        RequestPostProcessor outsider = web.staff(user("ext"), "outsourced_vendor", a.project(), null, KEEP);
        refused("外部人员出库", out(outsider, water, a.main(), 1), NO_MERCHANT);
        assertThat(idempotencyRecords()).isEqualTo(records);
        assertThat(List.of(left(water, a.main()), left(water, b.main()), left(theirs, b.counter()))).containsOnly(5);
    }

    /** 报损另有准入闸，事务里已有失败请求时先被它拦下，所以一例只发一次。 */
    @ParameterizedTest
    @ValueSource(strings = {"乙总库", "乙吧物料", "外部人员"})
    void damageStaysInReach(String which) throws Exception {
        String item = "乙吧物料".equals(which) ? item(b, b.bar(), LOW) : item(b, null, LOW);
        String location = "乙吧物料".equals(which) ? b.counter() : b.main();
        stock(item, location, 5);
        int records = idempotencyRecords();
        boolean outside = "外部人员".equals(which);
        RequestPostProcessor who = outside ? web.staff(user("ext"), "outsourced_vendor", b.project(), null, KEEP) : keeper(a);
        refused(which + "报损", damage(who, item, location, 1), outside ? NO_MERCHANT : OTHER_PROJECT);
        assertThat(idempotencyRecords()).isEqualTo(records);
        assertThat(left(item, location)).isEqualTo(5);
    }

    /** 可跨综合体的员工勾了乙综合体时办成的六件事，撤掉勾选后拿同一请求编号重发都是 403，拿不到第一次的结果，也没有再办一次。 */
    @Test
    void replayAfterLosingReachIsRefused() throws Exception {
        String water = item(b, null, LOW);
        String wine = item(b, b.bar(), LOW);
        String malt = item(b, null, HIGH);
        stock(malt, b.main(), 3);
        stock(water, b.main(), 1);
        String[] codes = java.util.stream.Stream.concat(java.util.Arrays.stream(KEEP), java.util.stream.Stream.of(REVIEW)).toArray(String[]::new);
        RequestPostProcessor staff = web.staff(user("roam"), "staff", a.project(), null, codes);
        jdbc.update("INSERT INTO role_viewable_projects(role_id,viewable_id) VALUES(?,?)", "role_" + user("roam"), b.project());
        ok("报损待复核", damage(keeper(b), malt, b.main(), 1, photo(keeper(b)), video(keeper(b))));
        Map<String, Map<String, Object>> calls = new LinkedHashMap<>();
        // 报损另有准入闸，事务里有过失败请求就先被它拦下，所以排第一。
        calls.put("/stock-movements/damage", outbound(water, b.main(), 1));
        calls.put("/stock-in", inbound(water, b.main(), 2));
        calls.put("/items/" + wine + "/safety-stock", Map.of("min_quantity", 3));
        calls.put("/items/" + wine + "/high-value-mark", Map.of("manual_high_value", true, "reason", "限量款"));
        calls.put("/trace-codes", Map.of("item_id", wine));
        calls.put("/high-value-reviews/" + review(malt) + "/review", Map.of("decision", "approved", "reason", "核对无误"));
        calls.replaceAll((path, body) -> with(body, "idempotency_key", key()));
        for (int round = 0; round < 2; round++) {
            for (Map.Entry<String, Map<String, Object>> call : calls.entrySet()) {
                ok("勾着乙综合体 " + call.getKey(), send(staff, call.getKey(), call.getValue()));
            }
        }
        jdbc.update("DELETE FROM role_viewable_projects WHERE role_id=?", "role_" + user("roam"));
        for (Map.Entry<String, Map<String, Object>> call : calls.entrySet()) {
            refused("撤掉勾选后重发 " + call.getKey(), send(staff, call.getKey(), call.getValue()), OTHER_PROJECT);
        }
        assertThat(left(water, b.main())).isEqualTo(2);
        assertThat(left(malt, b.main())).isEqualTo(2);
    }

    // ---------- 1254-R1：平台物料调拨 ----------

    /** 甲总库调到甲礼品库：两边余额、批次、流水综合体都对；乙综合体的库管调不了，跨综合体仍被「须属于同一项目」拒绝。 */
    @ParameterizedTest
    @ValueSource(strings = {"最高权限", "甲综合体库管"})
    void platformStockMovesBetweenWarehousesOfOneComplex(String who) throws Exception {
        String water = item(a, null, LOW);
        stock(water, a.main(), 5);
        ok(who + "调拨", transfer("最高权限".equals(who) ? web.master() : keeper(a), water, a.main(), a.gifts(), 3));

        assertThat(left(water, a.main())).isEqualTo(2);
        assertThat(left(water, a.gifts())).isEqualTo(3);
        assertThat(jdbc.queryForList("SELECT location_id || ' ' || quantity FROM inventory_stock_batches WHERE item_id = ? AND project_id = ? AND merchant_id IS NULL",
                String.class, water, a.project())).containsExactlyInAnyOrder(a.main() + " 2", a.gifts() + " 3");
        assertThat(jdbc.queryForList("SELECT project_id FROM inventory_stock_movements WHERE item_id = ? AND movement_type = 'transfer'", String.class, water))
                .containsExactly(a.project());
        refused("乙综合体库管调甲的平台物料", transfer(keeper(b), water, a.main(), a.gifts(), 1), OTHER_PROJECT);
        ResultActions across = transfer(web.master(), water, a.main(), b.main(), 1);
        assertThat(across.andReturn().getResponse().getStatus()).as(text(across)).isEqualTo(400);
        assertThat(text(across)).contains("调拨出库与接收库房须属于同一项目");
        assertThat(left(water, a.main())).isEqualTo(2);
    }

    // ---------- 568-R2：建规格、安全库存、标高价值、物品码 ----------

    @ParameterizedTest
    @ValueSource(strings = {"最高权限", "甲综合体库管"})
    void itemsAreMaintainedWithinReach(String who) throws Exception {
        boolean master = "最高权限".equals(who);
        RequestPostProcessor keeper = master ? web.master() : keeper(a);
        RequestPostProcessor boss = master ? web.master() : boss(a);
        String wine = item(a, a.bar(), LOW);
        String water = id(ok("建规格", newItem(keeper)));
        assertThat(jdbc.queryForObject("SELECT merchant_id FROM inventory_items WHERE id = ?", String.class, water)).as("平台物料").isNull();
        for (String item : List.of(water, wine)) {
            ok("改安全库存", safetyStock(keeper, item)).andExpect(jsonPath("$.data.min_quantity").value(3));
            ok("标高价值", mark(boss, item)).andExpect(jsonPath("$.data.manual_high_value").value(true));
        }
        for (ResultActions traced : List.of(ok("登记甲吧物料的物品码", trace(keeper, wine, null)), ok("替甲吧登记平台物料的物品码", trace(keeper, water, a.bar())))) {
            assertThat(jdbc.queryForObject("SELECT merchant_id FROM inventory_trace_codes WHERE id = ?", String.class, id(traced))).isEqualTo(a.bar());
        }
        ResultActions ownerless = trace(keeper, water, null);
        assertThat(ownerless.andReturn().getResponse().getStatus()).as(text(ownerless)).isEqualTo(400);
    }

    @Test
    void itemsOutOfReachAreRefused() throws Exception {
        String theirs = item(b, b.bar(), LOW);
        String water = item(b, null, LOW);
        int records = idempotencyRecords();
        refused("乙吧物料改安全库存", safetyStock(keeper(a), theirs), OTHER_PROJECT);
        refused("乙吧物料标高价值", mark(boss(a), theirs), OTHER_PROJECT);
        refused("乙吧物料登记物品码", trace(keeper(a), theirs, null), OTHER_PROJECT);
        refused("替乙吧登记物品码", trace(keeper(a), water, b.bar()), OTHER_PROJECT);
        refused("甲吧员工改乙吧安全库存", safetyStock(barStaff(a), theirs), OTHER_MERCHANT);
        RequestPostProcessor outsider = web.staff(user("ext"), "outsourced_vendor", b.project(), null, KEEP);
        refused("外部人员建规格", newItem(outsider), NO_MERCHANT);
        refused("外部人员改安全库存", safetyStock(outsider, water), NO_MERCHANT);
        refused("外部人员登记物品码", trace(outsider, theirs, null), NO_MERCHANT);
        assertThat(idempotencyRecords()).isEqualTo(records);
        assertThat(jdbc.queryForObject("SELECT min_quantity FROM inventory_items WHERE id = ?", Integer.class, theirs)).isZero();
    }

    // ---------- 568-R3：最高权限提交即批，平台物料的高价值报损有人批 ----------

    /** 最高权限报损、报盘点差异当场扣库存，复核单记本人批准；缺视频仍被拒。 */
    @Test
    void masterReportsHighValueLossAtOnce() throws Exception {
        String malt = item(a, null, HIGH);
        stock(malt, a.main(), 5);
        RequestPostProcessor master = web.master();
        String photo = photo(master);
        String video = video(master);
        ok("报损", damage(master, malt, a.main(), 1, photo, video)).andExpect(jsonPath("$.data.status").value("completed"));
        assertThat(left(malt, a.main())).isEqualTo(4);
        assertThat(jdbc.queryForMap("SELECT review_status, reviewer_user_id, created_by, reviewed_at IS NOT NULL AS dated FROM inventory_high_value_reviews WHERE id = ?",
                review(malt))).containsEntry("review_status", "approved").containsEntry("reviewer_user_id", MASTER).containsEntry("created_by", MASTER)
                .containsEntry("dated", true);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM audit_events WHERE event_name = 'inventory.high_value_review_decided' AND business_id = ?"
                + " AND actor_id = ?", Integer.class, review(malt), MASTER)).isEqualTo(1);
        ok("盘点差异", send(master, "/stock-adjustments", Map.of("adjustment_type", "count_correction", "reason", "盘点少一瓶",
                "items", List.of(Map.of("item_id", malt, "location_id", a.main(), "quantity", 1)), "photo_attachment_ids", List.of(photo),
                "video_attachment_ids", List.of(video)))).andExpect(jsonPath("$.data.status").value("completed"));
        assertThat(left(malt, a.main())).isEqualTo(3);

        ResultActions noVideo = damage(master, malt, a.main(), 1, photo, null);
        assertThat(noVideo.andReturn().getResponse().getStatus()).as(text(noVideo)).isEqualTo(400);
        assertThat(text(noVideo)).contains("HIGH_VALUE_EVIDENCE_REQUIRED");
        assertThat(left(malt, a.main())).isEqualTo(3);
    }

    /** 存酒库房的出库与报废：最高权限一次办完，主管、财务两道都记本人；员工报的由最高权限批一次也算两道，主管已批的那一道不改。 */
    @Test
    void masterDisposesSavedBottleStockInOneStep() throws Exception {
        String wine = item(a, a.bar(), LOW);
        stock(wine, a.cellar(), 9);
        RequestPostProcessor master = web.master();
        ok("赠送出库", out(master, wine, a.cellar(), 1)).andExpect(jsonPath("$.data.status").value("completed"));
        ok("报废", damage(master, wine, a.cellar(), 1)).andExpect(jsonPath("$.data.status").value("completed"));
        assertThat(left(wine, a.cellar())).isEqualTo(7);
        assertThat(approvals(wine)).hasSize(2).containsOnly("approved " + MASTER + " " + MASTER);

        ok("员工报废", damage(barStaff(a), wine, a.cellar(), 1)).andExpect(jsonPath("$.data.status").value("pending_review"));
        ok("最高权限批一次", decide(master, pending(wine), "supervisor")).andExpect(jsonPath("$.data.review_status").value("approved"));
        assertThat(left(wine, a.cellar())).isEqualTo(6);
        ok("员工再报废", damage(barStaff(a), wine, a.cellar(), 1));
        String second = pending(wine);
        ok("甲综合体主管批", decide(boss(a), second, "supervisor")).andExpect(jsonPath("$.data.review_status").value("pending"));
        ok("最高权限批财务一道", decide(master, second, "finance")).andExpect(jsonPath("$.data.review_status").value("approved"));
        assertThat(left(wine, a.cellar())).isEqualTo(5);
        assertThat(approvals(wine)).hasSize(4).containsOnly("approved " + MASTER + " " + MASTER, "approved " + user("boss_a") + " " + MASTER);
    }

    /** 最高权限作废存酒当场生效；以最高权限名义留下的待复核单，本人也批得了。 */
    @Test
    void masterVoidsASavedBottleAtOnce() throws Exception {
        String wine = item(a, a.bar(), LOW);
        RequestPostProcessor master = web.master();
        String bottle = savedBottle(wine, "一号");
        ok("作废", voidBottle(master, bottle)).andExpect(jsonPath("$.data.status").value("cancelled"));
        assertThat(jdbc.queryForMap("SELECT r.review_status, r.reviewer_user_id, r.merchant_id, s.status, s.cancel_reason FROM inventory_high_value_reviews r"
                + " JOIN saved_bottles s ON s.id = r.subject_id WHERE s.id = ?", bottle)).containsEntry("review_status", "approved")
                .containsEntry("reviewer_user_id", MASTER).containsEntry("merchant_id", a.bar()).containsEntry("status", "cancelled")
                .containsEntry("cancel_reason", "瓶身破损");

        String other = savedBottle(wine, "二号");
        ok("员工作废", voidBottle(barStaff(a), other)).andExpect(jsonPath("$.data.status").value("disputed_frozen"));
        String review = jdbc.queryForObject("SELECT id FROM inventory_high_value_reviews WHERE subject_id = ?", String.class, other);
        jdbc.update("UPDATE inventory_high_value_reviews SET created_by = ? WHERE id = ?", MASTER, review);
        ok("本人批本人的", decide(master, review, null)).andExpect(jsonPath("$.data.review_status").value("approved"));
        assertThat(jdbc.queryForObject("SELECT status FROM saved_bottles WHERE id = ?", String.class, other)).isEqualTo("cancelled");
    }

    /** 人工例外取酒「须由另一名主管复核」不约束最高权限。 */
    @Test
    void masterReviewsTheManualPickupHeStarted() throws Exception {
        String id = "own_" + s;
        jdbc.update("INSERT INTO saved_bottle_manual_pickups(id,saved_bottle_id,merchant_id,project_id,phone_hash,history_condition,initiated_by,initiated_at,status)"
                + " VALUES(?,?,?,?,'h','orders_total',?,now(),'initiated')", id, savedBottle(item(a, a.bar(), LOW), "三号"), a.bar(), a.project(), MASTER);
        ok("复核", send(web.master(), "/saved-bottles/manual-pickups/" + id + "/review", Map.of())).andExpect(jsonPath("$.data.status").value("reviewed"));
    }

    /** 自己代办的存酒续存、自己登记的存酒赔付，最高权限本人批得了；赔付批一次两道都算过，员工已批的那一道不改。 */
    @ParameterizedTest
    @ValueSource(strings = {"续存", "赔付", "赔付主管已批"})
    void masterReviewsWhatHeStarted(String what) throws Exception {
        RequestPostProcessor master = web.master();
        String wine = item(a, a.bar(), LOW);
        if ("续存".equals(what)) {
            String bottle = savedBottle(wine, "五号");
            ok(what, reviewRenewal(master, renewal(bottle, MASTER))).andExpect(jsonPath("$.data.status").value("effective"));
            assertThat(jdbc.queryForObject("SELECT s.expire_at = r.previous_expire_at + interval '30 days' AND r.reviewed_by = r.operator_id"
                    + " FROM saved_bottle_renewals r JOIN saved_bottles s ON s.id = r.saved_bottle_id WHERE s.id = ?", Boolean.class, bottle)).isTrue();
            return;
        }
        boolean supervised = "赔付主管已批".equals(what);
        String remedy = compensation(master, master, wine);
        if (supervised) {
            ok("本店主管批", approveRemedy(barManager(), remedy, "supervisor")).andExpect(jsonPath("$.data.customer_delivery_status").value("pending_approval"));
        }
        ok("最高权限批一次", approveRemedy(master, remedy, supervised ? "finance" : "supervisor"))
                .andExpect(jsonPath("$.data.customer_delivery_status").value("approved"));
        assertThat(jdbc.queryForMap("SELECT created_by, supervisor_approved_by, finance_approved_by, supervisor_approved_at IS NOT NULL AND finance_approved_at IS NOT NULL AS dated"
                + " FROM saved_bottle_remedies WHERE id = ?", remedy)).containsEntry("created_by", MASTER).containsEntry("finance_approved_by", MASTER)
                .containsEntry("supervisor_approved_by", supervised ? user("mgr_a") : MASTER).containsEntry("dated", true);
    }

    /** 别人照旧：自己代办的续存、自己登记的赔付自己批不了，赔付的主管、财务两道不得同一人。 */
    @Test
    void othersStillCannotReviewTheirOwn() throws Exception {
        String wine = item(a, a.bar(), LOW);
        RequestPostProcessor manager = barManager();
        String renewal = renewal(savedBottle(wine, "五号"), user("mgr_a"));
        String own = compensation(web.master(), manager, wine);
        String others = compensation(web.master(), barStaff(a), wine);
        ok("主管一道", approveRemedy(manager, others, "supervisor")).andExpect(jsonPath("$.data.customer_delivery_status").value("pending_approval"));

        conflict("自审续存", reviewRenewal(manager, renewal), "SAVED_BOTTLE_RENEWAL_SELF_REVIEW");
        conflict("自批赔付", approveRemedy(manager, own, "supervisor"), "SAVED_BOTTLE_REMEDY_SELF_APPROVAL");
        conflict("财务一道同一人", approveRemedy(manager, others, "finance"), "SAVED_BOTTLE_REMEDY_SAME_APPROVER");
    }

    /** 平台管理员（挂在乙综合体）替甲吧登记补存：出库流水归甲吧和甲综合体。 */
    @Test
    void replacementStockLeavesTheBarsOwnComplex() throws Exception {
        String wine = item(a, a.bar(), LOW);
        stock(wine, a.counter(), 2);
        String bottle = savedBottle(wine, "四号");
        ok("作废", voidBottle(web.master(), bottle));
        ok("登记补存", send(admin(), "/saved-bottles/" + bottle + "/remedy", Map.of("remedy_type", "replacement", "registration_photo_refs", List.of("photo"),
                "bottle_label_value", "新瓶" + s, "location_id", a.counter(), "operator_note", "破损补存")));
        assertThat(left(wine, a.counter())).isEqualTo(1);
        assertThat(jdbc.queryForMap("SELECT merchant_id, project_id FROM inventory_stock_movements WHERE item_id = ? AND business_type = 'saved_bottle_remedy'", wine))
                .containsEntry("merchant_id", a.bar()).containsEntry("project_id", a.project());
    }

    /** 平台物料的高价值报损：甲综合体不挂商户的主管看得到、批得了；存酒库房报废由主管、财务两人各批一道。 */
    @Test
    void supervisorAndFinanceWithoutMerchantReviewWithinReach() throws Exception {
        String malt = item(a, null, HIGH);
        stock(malt, a.main(), 3);
        RequestPostProcessor keeper = keeper(a);
        ok("报损", damage(keeper, malt, a.main(), 1, photo(keeper), video(keeper))).andExpect(jsonPath("$.data.status").value("pending_review"));
        String loss = review(malt);
        String wine = item(a, a.bar(), LOW);
        stock(wine, a.cellar(), 2);
        ok("存酒库房报废", damage(barStaff(a), wine, a.cellar(), 1));
        String disposal = pending(wine);
        ok("员工作废存酒", voidBottle(barStaff(a), savedBottle(wine, "三号")));
        String bottleVoid = jdbc.queryForObject("SELECT id FROM inventory_high_value_reviews WHERE merchant_id = ? AND subject_type = 'saved_bottle_void'",
                String.class, a.bar());

        assertThat(reviews(boss(a))).contains(loss, disposal).doesNotContain(bottleVoid);
        assertThat(reviews(boss(b))).doesNotContain(loss, disposal, bottleVoid);
        assertThat(reviews(finance(a))).contains(disposal).doesNotContain(loss, bottleVoid);
        assertThat(reviews(finance(b))).doesNotContain(disposal);
        assertThat(reviews(web.staff(user("shopboss"), "staff", a.project(), a.bar(), REVIEW))).contains(disposal, bottleVoid).doesNotContain(loss);
        assertThat(reviews(web.master())).contains(loss, disposal, bottleVoid);

        ok("甲主管批报损", decide(boss(a), loss, null)).andExpect(jsonPath("$.data.review_status").value("approved"));
        assertThat(left(malt, a.main())).isEqualTo(2);
        ok("甲主管批报废", decide(boss(a), disposal, "supervisor")).andExpect(jsonPath("$.data.review_status").value("pending"));
        ok("甲财务批报废", decide(finance(a), disposal, "finance")).andExpect(jsonPath("$.data.review_status").value("approved"));
        assertThat(left(wine, a.cellar())).isEqualTo(1);
    }

    /** 乙综合体的主管、财务批不了甲的；存酒作废对不挂商户的主管照旧不放开；外部人员读不了清单。 */
    @Test
    void reviewsOutOfReachAreRefused() throws Exception {
        String malt = item(a, null, HIGH);
        stock(malt, a.main(), 3);
        RequestPostProcessor keeper = keeper(a);
        ok("报损", damage(keeper, malt, a.main(), 1, photo(keeper), video(keeper)));
        String wine = item(a, a.bar(), LOW);
        stock(wine, a.cellar(), 2);
        ok("存酒库房报废", damage(barStaff(a), wine, a.cellar(), 1));
        String disposal = pending(wine);
        String bottle = savedBottle(wine, "四号");
        ok("员工作废存酒", voidBottle(barStaff(a), bottle));
        String bottleVoid = jdbc.queryForObject("SELECT id FROM inventory_high_value_reviews WHERE subject_id = ?", String.class, bottle);
        int records = idempotencyRecords();
        refused("乙主管批甲的报损", decide(boss(b), review(malt), null), OTHER_PROJECT);
        refused("乙主管批甲的报废", decide(boss(b), disposal, "supervisor"), OTHER_PROJECT);
        refused("乙财务批甲的报废", decide(finance(b), disposal, "finance"), OTHER_PROJECT);
        refused("甲吧主管批平台的报损", decide(web.staff(user("shopboss"), "staff", a.project(), a.bar(), REVIEW), review(malt), null), OTHER_MERCHANT);
        refused("不挂商户的主管批存酒作废", decide(boss(a), bottleVoid, null), NO_MERCHANT);
        RequestPostProcessor outsider = web.staff(user("extboss"), "outsourced_vendor", a.project(), null, REVIEW);
        refused("外部人员批报损", decide(outsider, review(malt), null), NO_MERCHANT);
        refused("外部人员看清单", mvc.perform(get("/api/v1/inventory/high-value-reviews").with(outsider)), NO_MERCHANT);
        assertThat(idempotencyRecords()).isEqualTo(records);
        assertThat(left(malt, a.main())).isEqualTo(3);
        assertThat(left(wine, a.cellar())).isEqualTo(2);
    }

    // ---------- NEW1-R6：平台侧代办的单据归父对象 ----------

    /** 平台侧替甲吧报损、出库：单据与复核单归甲吧，流水记在来源库房的综合体（不是操作人的），甲吧员工看得到。 */
    @ParameterizedTest
    @ValueSource(strings = {"最高权限", "平台管理员"})
    void stockPapersBelongToTheOwnerOfTheGoods(String who) throws Exception {
        RequestPostProcessor platform = "最高权限".equals(who) ? web.master() : admin();
        String wine = item(a, a.bar(), LOW);
        stock(wine, a.counter(), 5);
        ok("报损", damage(platform, wine, a.counter(), 1));
        ok("出库", out(platform, wine, a.counter(), 1));
        String malt = item(a, a.bar(), HIGH);
        stock(malt, a.counter(), 5);
        ok("高价值报损", damage(platform, malt, a.counter(), 1, photo(platform), video(platform)));

        assertThat(jdbc.queryForList("SELECT merchant_id FROM inventory_stock_adjustments WHERE item_id IN (?, ?)", String.class, wine, malt))
                .containsExactly(a.bar(), a.bar());
        assertThat(jdbc.queryForObject("SELECT merchant_id FROM inventory_high_value_reviews WHERE id = ?", String.class, review(malt))).isEqualTo(a.bar());
        List<String> movements = jdbc.queryForList("SELECT id FROM inventory_stock_movements WHERE item_id = ? AND movement_type IN ('damage', 'outbound')"
                + " AND merchant_id = ? AND project_id = ?", String.class, wine, a.bar(), a.project());
        assertThat(movements).hasSize(2);
        ResultActions seen = mvc.perform(get("/api/v1/inventory/stock-movements?size=200").with(barStaff(a)));
        assertThat(JsonPath.<List<String>>read(text(ok("甲吧看流水", seen)), "$.data.items[*].id")).containsAll(movements);
    }

    // ---------- 611-R5：供应商 ----------

    /** 不挂商户的员工看平台供应商与可触及综合体里商户的供应商；商户账号只看本商户；外部人员只到本人综合体。 */
    @Test
    void suppliersFollowReach() throws Exception {
        String common = supplier(admin());
        String ours = supplier(barStaff(a));
        String theirs = supplier(barStaff(b));
        assertThat(suppliers(keeper(a))).contains(common, ours).doesNotContain(theirs);
        assertThat(suppliers(web.master())).contains(common, ours, theirs);
        assertThat(suppliers(barStaff(a))).contains(ours).doesNotContain(common, theirs);
        assertThat(suppliers(web.staff(user("ext"), "outsourced_vendor", a.project(), null, KEEP))).contains(ours).doesNotContain(theirs);
    }

    // ---------- 动作 ----------

    private ResultActions in(RequestPostProcessor who, String item, String warehouse, int quantity) {
        return send(who, "/stock-in", inbound(item, warehouse, quantity));
    }

    private static Map<String, Object> inbound(String item, String warehouse, int quantity) {
        return Map.of("source_type", "initial", "warehouse_id", warehouse, "items", List.of(Map.of("item_id", item, "quantity", quantity)));
    }

    private ResultActions out(RequestPostProcessor who, String item, String from, int quantity) {
        return send(who, "/stock-movements", outbound(item, from, quantity));
    }

    private static Map<String, Object> outbound(String item, String from, int quantity) {
        return Map.of("from_location_id", from, "operator_note", "碰落等损坏：搬运碰落", "items", List.of(Map.of("item_id", item, "quantity", quantity)));
    }

    private ResultActions transfer(RequestPostProcessor who, String item, String from, String to, int quantity) {
        return send(who, "/stock-movements/transfer", with(outbound(item, from, quantity), "to_location_id", to));
    }

    private ResultActions damage(RequestPostProcessor who, String item, String from, int quantity) {
        return send(who, "/stock-movements/damage", outbound(item, from, quantity));
    }

    private ResultActions damage(RequestPostProcessor who, String item, String from, int quantity, String photo, String video) {
        Map<String, Object> body = with(outbound(item, from, quantity), "photo_attachment_ids", List.of(photo));
        return send(who, "/stock-movements/damage", video == null ? body : with(body, "video_attachment_ids", List.of(video)));
    }

    private ResultActions newItem(RequestPostProcessor who) {
        return send(who, "/items", Map.of("item_name", "矿泉水" + (++seq) + s, "category", "消耗品", "unit", "瓶"));
    }

    private ResultActions safetyStock(RequestPostProcessor who, String item) {
        return send(who, "/items/" + item + "/safety-stock", Map.of("min_quantity", 3));
    }

    private ResultActions mark(RequestPostProcessor who, String item) {
        return send(who, "/items/" + item + "/high-value-mark", Map.of("manual_high_value", true, "reason", "限量款"));
    }

    private ResultActions trace(RequestPostProcessor who, String item, String merchant) {
        Map<String, Object> body = Map.of("item_id", item);
        return send(who, "/trace-codes", merchant == null ? body : with(body, "merchant_id", merchant));
    }

    private ResultActions voidBottle(RequestPostProcessor who, String bottle) throws Exception {
        return send(who, "/saved-bottles/" + bottle + "/cancel", Map.of("reason", "瓶身破损", "photo_attachment_ids", List.of(photo(who)),
                "video_attachment_ids", List.of(video(who))));
    }

    /** 一笔待复核的代办续存。 */
    private String renewal(String bottle, String operator) {
        String id = "sbrn_" + (++seq) + "_" + s;
        jdbc.update("INSERT INTO saved_bottle_renewals(id,saved_bottle_id,merchant_id,project_id,phone_hash,extension_days,previous_expire_at,new_expire_at,"
                + "renewal_count,max_renewals,limit_config_version,days_config_version,operator_id,operation_source,confirmation_method,status)"
                + " SELECT ?,id,merchant_id,?,'h',30,expire_at,expire_at+interval '30 days',1,3,'v','v',?,'web','sms','pending_review' FROM saved_bottles WHERE id=?",
                id, a.project(), operator, bottle);
        return id;
    }

    private ResultActions reviewRenewal(RequestPostProcessor who, String renewal) {
        return send(who, "/saved-bottles/renewals/" + renewal + "/review", Map.of("decision", "approve"));
    }

    /** 作废一瓶存酒并登记赔付 50 元，返回赔付单号。 */
    private String compensation(RequestPostProcessor voids, RequestPostProcessor registers, String wine) throws Exception {
        String bottle = savedBottle(wine, "赔付" + seq);
        ok("作废", voidBottle(voids, bottle));
        return id(ok("登记赔付", send(registers, "/saved-bottles/" + bottle + "/remedy", Map.of("remedy_type", "compensation", "amount_cent", 5_000))));
    }

    private ResultActions approveRemedy(RequestPostProcessor who, String remedy, String role) {
        return send(who, "/saved-bottles/remedies/" + remedy + "/approve", Map.of("role", role));
    }

    private ResultActions decide(RequestPostProcessor who, String review, String role) {
        Map<String, Object> body = Map.of("decision", "approved", "reason", "核对无误");
        return send(who, "/high-value-reviews/" + review + "/review", role == null ? body : with(body, "role", role));
    }

    private String supplier(RequestPostProcessor who) {
        return id(ok("建供应商", send(who, "/suppliers", Map.of("supplier_name", "范围供应商" + (++seq) + s))));
    }

    private String photo(RequestPostProcessor who) throws Exception {
        return upload(who, "damage.jpg", "image/jpeg", "photo");
    }

    private String video(RequestPostProcessor who) throws Exception {
        return upload(who, "damage.mp4", "video/mp4", "video");
    }

    private String upload(RequestPostProcessor who, String name, String mime, String role) throws Exception {
        return id(ok("上传现场照片视频", mvc.perform(multipart("/api/v1/evidence/attachments/upload").file(new MockMultipartFile("file", name, mime, new byte[]{1, 2, 3}))
                .param("business_type", "inventory_stock_adjustment").param("attachment_role", role).with(who))));
    }

    // ---------- 读数 ----------

    private int left(String item, String location) {
        return jdbc.queryForObject("SELECT available_quantity FROM inventory_stock_balances WHERE item_id = ? AND location_id = ?", Integer.class, item, location);
    }

    private int idempotencyRecords() {
        return jdbc.queryForObject("SELECT count(*) FROM idempotency_records", Integer.class);
    }

    /** 这个物料唯一或最早的复核单。 */
    private String review(String item) {
        return jdbc.queryForObject("SELECT r.id FROM inventory_high_value_reviews r JOIN inventory_stock_adjustments s ON s.id = r.subject_id"
                + " WHERE s.item_id = ? ORDER BY r.created_at LIMIT 1", String.class, item);
    }

    private String pending(String item) {
        return jdbc.queryForObject("SELECT r.id FROM inventory_high_value_reviews r JOIN inventory_stock_adjustments s ON s.id = r.subject_id"
                + " WHERE s.item_id = ? AND r.review_status = 'pending'", String.class, item);
    }

    /** 这个物料每张复核单的状态与主管、财务两道批准人。 */
    private List<String> approvals(String item) {
        return jdbc.queryForList("SELECT r.review_status || ' ' || r.supervisor_approved_by || ' ' || r.finance_approved_by FROM inventory_high_value_reviews r"
                + " JOIN inventory_stock_adjustments s ON s.id = r.subject_id WHERE s.item_id = ?", String.class, item);
    }

    private List<String> reviews(RequestPostProcessor who) throws Exception {
        return JsonPath.read(text(ok("看复核清单", mvc.perform(get("/api/v1/inventory/high-value-reviews").with(who)))), "$.data.items[*].id");
    }

    private List<String> suppliers(RequestPostProcessor who) throws Exception {
        return JsonPath.read(text(ok("看供应商", mvc.perform(get("/api/v1/inventory/suppliers").with(who)))), "$.data.items[*].id");
    }

    // ---------- 夹具 ----------

    private String user(String tag) {
        return "usr_psk_" + tag + "_" + s;
    }

    private RequestPostProcessor keeper(Side side) throws Exception {
        return web.staff(user("keeper_" + side.tag()), "staff", side.project(), null, KEEP);
    }

    private RequestPostProcessor boss(Side side) throws Exception {
        return web.staff(user("boss_" + side.tag()), "staff", side.project(), null, REVIEW);
    }

    private RequestPostProcessor finance(Side side) throws Exception {
        return web.staff(user("fin_" + side.tag()), "staff", side.project(), null, "finance.ar_ap.manage");
    }

    private RequestPostProcessor barStaff(Side side) throws Exception {
        return web.staff(user("bar_" + side.tag()), "staff", side.project(), side.bar(), KEEP);
    }

    /** 甲吧主管，同时持赔付的主管、财务两道权限码。 */
    private RequestPostProcessor barManager() throws Exception {
        return web.staff(user("mgr_a"), "staff", a.project(), a.bar(), REVIEW, "finance.ar_ap.manage", "bar.saved_bottle.manage", "bar.saved_bottle.renewal.review");
    }

    /** 平台管理员挂在乙综合体：代办甲吧的单据时，操作人的综合体与货物的综合体不同。 */
    private RequestPostProcessor admin() throws Exception {
        return web.staff(user("adm"), "platform_admin", b == null ? null : b.project(), null, KEEP);
    }

    private Side side(String tag, String label) throws Exception {
        String n = tag + "_" + s;
        String project = "prj_psk_" + n;
        String bar = "bar_psk_" + n;
        String entity = "ent_psk_" + n;
        jdbc.update("INSERT INTO projects(id,venue_type,name,status,created_at,updated_at) VALUES(?,'complex',?,'active',now(),now())", project, "库管回归" + label + "综合体" + s);
        jdbc.update("INSERT INTO business_entities(id,entity_name,entity_role,status,created_at,updated_at) VALUES(?,?,'project_company','active',now(),now())",
                entity, "库管回归" + label + "主体" + s);
        jdbc.update("INSERT INTO business_entity_projects(business_entity_id,project_id) VALUES(?,?)", entity, project);
        jdbc.update("INSERT INTO merchants(id,merchant_name,merchant_type,business_entity_id,project_id,status,created_at,updated_at)"
                + " VALUES(?,?,'bar',?,?,'active',now(),now())", bar, "库管回归" + label + "吧" + s, entity, project);
        // 存酒作废的准入闸按合同经营范围判。
        jdbc.update("INSERT INTO contracts(id,merchant_id,contract_subject_id,settlement_subject_id,effective_date,expiry_date,lifecycle_status,"
                + "allowed_business_scope,created_at,updated_at) VALUES(?,?,?,?,current_date-1,current_date+365,'effective','[\"inventory\",\"bar\"]'::jsonb,now(),now())",
                "ct_psk_" + n, bar, entity, entity);
        Side bare = new Side(tag, project, bar, null, null, null, null, null);
        return new Side(tag, project, bar, warehouse(bare, "main", null), warehouse(bare, "consumable", null), warehouse(bare, "gift", null),
                warehouse(bare, "bar_counter", bar), warehouse(bare, "saved_bottle", bar));
    }

    /** 库管自己建库房（第 391 条已放开）；库房编号可直接当库位用。 */
    private String warehouse(Side side, String type, String merchant) throws Exception {
        Map<String, Object> body = Map.of("project_id", side.project(), "warehouse_type", type, "name", type + side.tag() + s);
        return id(ok("建库房", send(keeper(side), "/warehouses", merchant == null ? body : with(body, "merchant_id", merchant))));
    }

    /** 物料由平台管理员或本店员工建；另落一笔采购到货流水，高低价值只看最近一次到货价。 */
    private String item(Side side, String merchant, long unitCostCent) throws Exception {
        String item = id(ok("建物料", newItem(merchant == null ? admin() : barStaff(side))));
        jdbc.update("INSERT INTO inventory_stock_movements(id,movement_type,item_id,target_location_id,quantity,business_type,status,created_at,merchant_id,"
                + "project_id,unit_cost_cent,total_cost_cent) VALUES(?,'inbound',?,?,1,'purchase_request','completed',timestamptz '2026-10-01 02:00:00+00',?,?,?,?)",
                "arr_" + item, item, side.main(), merchant, side.project(), unitCostCent, unitCostCent);
        return item;
    }

    private void stock(String item, String warehouse, int quantity) throws Exception {
        ok("期初入库", in(admin(), item, warehouse, quantity));
    }

    /** 甲吧一瓶散客存酒。 */
    private String savedBottle(String item, String label) {
        String id = "sb_" + (++seq) + "_" + s;
        jdbc.update("INSERT INTO saved_bottles(id,bar_project_id,item_id,bottle_name,initial_quantity,remaining_quantity,unit,expire_at,status,"
                + "evidence_attachment_ids,created_at,updated_at,bottle_label_value,customer_name_or_nickname,registration_photo_refs,manual_note,merchant_id)"
                + " VALUES(?,?,?,'寄存威士忌',1,1,'瓶',now()+interval '30 days','stored','[]'::jsonb,now(),now(),?,'散客','[\"photo\"]'::jsonb,'吧台登记',?)",
                id, a.bar(), item, label, a.bar());
        return id;
    }

    // ---------- 请求与断言 ----------

    private String key() {
        return "psk-" + s + "-" + (++seq);
    }

    private static Map<String, Object> with(Map<String, Object> body, String name, Object value) {
        Map<String, Object> copy = new HashMap<>(body);
        copy.put(name, value);
        return copy;
    }

    private ResultActions send(RequestPostProcessor who, String path, Map<String, Object> body) {
        try {
            return mvc.perform(post("/api/v1/inventory" + path).with(who).contentType(MediaType.APPLICATION_JSON)
                    .content(json.writeValueAsBytes(body.containsKey("idempotency_key") ? body : with(body, "idempotency_key", key()))));
        } catch (Exception exception) {
            throw new IllegalStateException(exception);
        }
    }

    private static ResultActions ok(String what, ResultActions result) {
        assertThat(result.andReturn().getResponse().getStatus()).as("%s：%s", what, text(result)).isEqualTo(200);
        return result;
    }

    private static void refused(String what, ResultActions result, String code) {
        assertThat(result.andReturn().getResponse().getStatus()).as("%s：%s", what, text(result)).isEqualTo(403);
        assertThat(JsonPath.<String>read(text(result), "$.detail_code")).as(what).isEqualTo(code);
    }

    private static void conflict(String what, ResultActions result, String code) {
        assertThat(result.andReturn().getResponse().getStatus()).as("%s：%s", what, text(result)).isEqualTo(409);
        assertThat(JsonPath.<String>read(text(result), "$.detail_code")).as(what).isEqualTo(code);
    }

    private static String id(ResultActions result) {
        return JsonPath.read(text(result), "$.data.id");
    }

    private static String text(ResultActions result) {
        return new String(result.andReturn().getResponse().getContentAsByteArray(), StandardCharsets.UTF_8);
    }
}
