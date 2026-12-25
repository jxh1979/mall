package com.complex.platform.amusement;

// 文件版本：V0.01

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.request;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.complex.platform.governance.review.SupervisorReviewService;
import com.complex.platform.support.WebLoginFixture;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.jayway.jsonpath.JsonPath;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.HttpMethod;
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
 * 第 483、484、611 条（PGM:430 游乐公司负责游乐经营域的内部结算审批与域内分配；BSM:1261「建立游乐项目和项目入口点位。」；BSM:1933；
 * PGM:659「在所分配的权限内可以查看、处理该角色可查看项目的数据」；PGM:681、PGM:682）：不挂商户的游乐公司员工在自己够得着的综合体里建项目、建设备、
 * 排场次、配规则、办巡检检修，越界逐个 403；最高权限与平台管理员代建的记录归项目所属商户；外部人员账号不放开。
 * 甲、乙两个综合体各一家游乐商户、一个游乐项目。prod 档真实网页登录，夹具随事务回滚；同一测试事务里一次 403 会把共用事务标成只回滚，
 * 带准入闸的入口（批准恢复营业、检修确认、团体预订批准）因此都排在 403 之前。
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
class AmusementProjectSideWriteProdHttpTests {

    private static final String API = "/api/v1/amusement";
    private static final String OTHER_PROJECT = "CROSS_PROJECT_FORBIDDEN";
    private static final String OTHER_MERCHANT = "CROSS_MERCHANT_FORBIDDEN";
    private static final String NO_MERCHANT = "MERCHANT_SCOPE_REQUIRED";
    private static final String[] MANAGE = {"amusement.session.manage", "amusement.session.view", "amusement.project.manage",
            "amusement.project_entitlement.manage", "amusement.capacity_config.manage", "amusement.device.manage", "amusement.device.view",
            "amusement.over_capacity_policy.configure", "amusement.over_capacity_policy.view", "amusement.entitlement_session.initiate",
            "amusement.entitlement_session.view", "amusement.entitlement_session.claim", "amusement.safety_notice.manage",
            "amusement.safety_notice.view", "amusement.safety_inspection.view", "amusement.queue.manage", "amusement.reservation.manage",
            "amusement.group_booking.manage", "amusement.group_booking.approve"};
    private static final String[] SAFETY = {"amusement.safety_inspection.create", "amusement.safety_inspection.submit",
            "amusement.safety_inspection.rectify", "amusement.safety_inspection.recheck", "amusement.safety_inspection.approve_reopen",
            "amusement.safety_inspection.view", "amusement.safety_template.view", "amusement.maintenance.read", "amusement.maintenance.submit",
            "amusement.maintenance.confirm", "evidence.attachment.create"};

    @DynamicPropertySource
    static void masterPublicKey(DynamicPropertyRegistry registry) {
        WebLoginFixture.masterPublicKey(registry);
    }

    @Autowired private MockMvc mockMvc;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private AmusementBusinessDayService businessDays;
    @Autowired private SupervisorReviewService reviews;

    private final ObjectMapper json = new ObjectMapper();
    private final String s = String.valueOf(System.nanoTime());
    private final String vendor = "sup_ha611_" + s;
    private WebLoginFixture web;
    private Park a;
    private Park b;
    private int seq;

    /** 综合体、游乐商户、游乐项目、开放中的场次；商户只在本综合体经营，项目即解析到本综合体。 */
    private record Park(String complex, String merchant, String amusement, String session) {
    }

    @BeforeEach
    void seed() throws Exception {
        web = new WebLoginFixture(mockMvc, jdbc);
        a = park("a", "甲");
        b = park("b", "乙");
        jdbc.update("INSERT INTO inventory_suppliers(id,supplier_name,supplier_type,status,created_at,updated_at)"
                + " VALUES(?,?,'general','active',now(),now())", vendor, "游乐检修公司" + s);
        web.staff(user("class"), "staff", a.complex(), null, "amusement.device.class.approve",
                "governance.supervisor_review.view", "governance.supervisor_review.approve");
    }

    /** NEW1-R5：最高权限、平台管理员替甲家项目建的设备归甲家，甲家设备台账看得到是自己的，乙家看不了。 */
    @Test
    void devicesBuiltByPlatformSideBelongToTheProjectsMerchant() throws Exception {
        RequestPostProcessor owner = web.staff(user("own"), "staff", a.complex(), a.merchant(), MANAGE);
        RequestPostProcessor other = web.staff(user("oth"), "staff", b.complex(), b.merchant(), MANAGE);
        for (ResultActions built : List.of(device(company("pad", "platform_admin", a, MANAGE), a), device(web.master(), a, null))) {
            String device = id(ok("平台侧建设备", built));
            assertThat(jdbc.queryForObject("SELECT merchant_id FROM amusement_devices WHERE id=?", String.class, device)).isEqualTo(a.merchant());
            assertThat(this.<List<String>>read(ok("甲家看设备台账", get(owner, "/projects/" + a.amusement() + "/devices")),
                    "$.data.items[?(@.id=='" + device + "')].merchant_id")).containsExactly(a.merchant());
        }
        refused("乙家看甲家设备台账", get(other, "/projects/" + a.amusement() + "/devices"), OTHER_MERCHANT);
    }

    /** NEW1-R5：给甲家项目发的安全提示甲家看得到；不选项目的是全场提示，平台侧发的不记商户。带项目的权益会话归项目商户。 */
    @Test
    void noticesAndEntitlementSessionsFollowTheProject() throws Exception {
        RequestPostProcessor owner = web.staff(user("own"), "staff", a.complex(), a.merchant(), MANAGE);
        RequestPostProcessor admin = company("pad", "platform_admin", a, MANAGE);
        for (RequestPostProcessor who : List.of(admin, web.master())) {
            String forProject = id(ok("给甲家项目发安全提示", notice(who, a, true)));
            String forAll = id(ok("全场安全提示", notice(who, a, false)));
            assertThat(this.<List<String>>read(ok("甲家看安全提示", get(owner, "/safety-notices")), "$.data.items[*].id"))
                    .contains(forProject).doesNotContain(forAll);
            assertThat(noticeMerchant(forAll)).isNull();
        }
        ok("平台管理员发起权益会话", entitlementSession(admin, a)).andExpect(jsonPath("$.data.merchant_id").value(a.merchant()));
        assertThat(noticeMerchant(id(ok("商户自己发全场提示", notice(owner, a, false))))).isEqualTo(a.merchant());
    }

    /** 483-R1：甲综合体不挂商户的游乐公司员工，经营设置逐个办得成。修复前全部 403 MERCHANT_SCOPE_REQUIRED。 */
    @Test
    void projectSideStaffManagesProjectsWithinReach() throws Exception {
        AmusementBusinessDayTestFixture.approve(jdbc, businessDays, reviews, a.complex(), "Asia/Shanghai", 10, Instant.parse("2026-01-01T02:00:00Z"));
        RequestPostProcessor staff = company("mgr", "staff", a, MANAGE);
        writes(staff, a).forEach((what, call) -> ok(what, call.get()));
        ok("排场次", session(staff, a));
        ok("存档权益", entitlementChange(staff, a, "archive"));
        ok("恢复权益", entitlementChange(staff, a, "unarchive"));
        ok("看权益", get(staff, "/projects/" + a.amusement() + "/entitlements"));
        ok("看开放资格", get(staff, "/projects/" + a.amusement() + "/open-eligibility"));
        String entitlement = id(ok("发起权益会话", entitlementSession(staff, a)).andExpect(jsonPath("$.data.merchant_id").value(a.merchant())));
        ok("看权益会话", get(staff, "/entitlement-sessions/" + entitlement));
        ok("领取权益会话", post(staff, "/entitlement-sessions/" + entitlement + "/claim", Map.of("claimed_by", "一体机")));
        String queue = id(ok("排队", queue(staff, a)));
        ok("排队改状态", post(staff, "/queue-entries/" + queue + "/status", Map.of("action", "called", "reason", "叫号")));
        String booking = id(ok("团体预订", booking(staff, a)));
        ok("批准团体预订", post(staff, "/group-bookings/" + booking + "/approve", Map.of("approval_note", "同意")));
        ok("释放团体预订", post(staff, "/group-bookings/" + booking + "/release", Map.of("reason", "客人取消")));
    }

    /** 483-R1：同一个人对乙综合体的项目逐个 403（排场次先过原有的场次范围闸，码为 FORBIDDEN）；没有幂等占位、没有落库。 */
    @Test
    void projectSideStaffRefusedOutOfReach() throws Exception {
        RequestPostProcessor platform = company("pad", "platform_admin", b, MANAGE);
        String queue = id(ok("乙家排队", queue(platform, b)));
        String booking = id(ok("乙家团体预订", booking(platform, b)));
        String entitlement = id(ok("乙家权益会话", entitlementSession(platform, b)));
        RequestPostProcessor staff = company("mgr", "staff", a, MANAGE);
        int before = jdbc.queryForObject("SELECT count(*) FROM idempotency_records", Integer.class);
        refused("批准团体预订", post(staff, "/group-bookings/" + booking + "/approve", Map.of("approval_note", "同意")), OTHER_PROJECT);
        refused("释放团体预订", post(staff, "/group-bookings/" + booking + "/release", Map.of("reason", "客人取消")), OTHER_PROJECT);
        refused("排队改状态", post(staff, "/queue-entries/" + queue + "/status", Map.of("action", "called", "reason", "叫号")), OTHER_PROJECT);
        refused("看权益会话", get(staff, "/entitlement-sessions/" + entitlement), OTHER_PROJECT);
        refused("领取权益会话", post(staff, "/entitlement-sessions/" + entitlement + "/claim", Map.of("claimed_by", "一体机")), OTHER_PROJECT);
        writes(staff, b).forEach((what, call) -> refused(what, call.get(), OTHER_PROJECT));
        refused("排场次", session(staff, b), "FORBIDDEN");
        refused("存档权益", entitlementChange(staff, b, "archive"), OTHER_PROJECT);
        refused("看权益", get(staff, "/projects/" + b.amusement() + "/entitlements"), OTHER_PROJECT);
        refused("看开放资格", get(staff, "/projects/" + b.amusement() + "/open-eligibility"), OTHER_PROJECT);
        refused("发起权益会话", entitlementSession(staff, b), OTHER_PROJECT);
        refused("排队", queue(staff, b), OTHER_PROJECT);
        refused("团体预订", booking(staff, b), OTHER_PROJECT);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM idempotency_records", Integer.class)).isEqualTo(before);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM amusement_devices WHERE project_id=?", Integer.class, b.amusement())).isZero();
    }

    /** 483-R1：可跨项目角色勾了乙综合体的能给乙家配规则；勾选撤掉后拿同一请求编号重发是 403，拿不到第一次的结果。 */
    @Test
    void replayAfterLosingReachIsRefused() throws Exception {
        RequestPostProcessor staff = company("tick", "staff", a, MANAGE);
        jdbc.update("INSERT INTO role_viewable_projects(role_id,viewable_id) VALUES(?,?)", "role_" + user("tick"), b.complex());
        Map<String, Object> body = Map.of("idempotency_key", "ha483-replay-" + s, "rule_type", "height", "rule_value", ">=120");
        String url = API + "/projects/" + b.amusement() + "/rules";
        ok("勾了乙综合体", send(staff, HttpMethod.POST, url, body));
        ok("同一编号重发", send(staff, HttpMethod.POST, url, body));
        jdbc.update("DELETE FROM role_viewable_projects WHERE role_id=?", "role_" + user("tick"));
        refused("撤掉勾选后重发", send(staff, HttpMethod.POST, url, body), OTHER_PROJECT);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM amusement_project_rules WHERE project_id=?", Integer.class, b.amusement())).isEqualTo(1);
    }

    /** 483-R1：外部人员账号照旧一律 403；商户员工办别家的照旧 403 CROSS_MERCHANT_FORBIDDEN，办自己家的不受影响。 */
    @Test
    void externalAccountsAndOtherMerchantsStayRefused() throws Exception {
        RequestPostProcessor external = company("ext", "outsourced_vendor", a, MANAGE);
        writes(external, a).forEach((what, call) -> refused("外部人员" + what, call.get(), NO_MERCHANT));
        refused("外部人员发起权益会话", entitlementSession(external, a), NO_MERCHANT);
        refused("外部人员发全场提示", notice(external, a, false), NO_MERCHANT);
        RequestPostProcessor owner = web.staff(user("own"), "staff", a.complex(), a.merchant(), MANAGE);
        writes(owner, b).forEach((what, call) -> refused("商户员工" + what, call.get(), OTHER_MERCHANT));
        ok("商户员工给自己家配规则", rule(owner, a));
    }

    /** NEW1-R5、J3：没选游乐项目的权益会话没有综合体可核，不挂商户的员工照旧 403；全场安全提示按所选综合体核。 */
    @Test
    void recordsWithoutAProjectStayWithinTheAccountsComplex() throws Exception {
        RequestPostProcessor staff = company("mgr", "staff", a, MANAGE);
        assertThat(noticeMerchant(id(ok("给本综合体发全场提示", notice(staff, a, false))))).isNull();
        refused("给乙综合体发全场提示", notice(staff, b, false), OTHER_PROJECT);
        refused("不带项目发起权益会话", post(staff, "/entitlement-sessions", Map.of("entitlement_ref", "ref" + s, "ttl_seconds", 600)), NO_MERCHANT);
    }

    /** 483-R2：最高权限、游乐公司员工新建项目选甲商户，落库归甲家，补甲综合体的空间；选乙家商户、乙综合体空间都 403；不选商户被拒。 */
    @Test
    void projectsAreCreatedForAReachableMerchantAndSpace() throws Exception {
        RequestPostProcessor staff = company("mgr", "staff", a, MANAGE);
        String here = space(a, a);
        String elsewhere = space(b, a);
        for (RequestPostProcessor who : List.of(web.master(), staff)) {
            String created = id(ok("新建甲家项目", project(who, a.merchant())));
            assertThat(jdbc.queryForObject("SELECT merchant_id FROM amusement_projects WHERE id=?", String.class, created)).isEqualTo(a.merchant());
            ok("补甲综合体的空间", assignSpace(who, created, here)).andExpect(jsonPath("$.data.space_id").value(here));
        }
        refused("选乙综合体的空间", assignSpace(staff, a.amusement(), elsewhere), OTHER_PROJECT);
        refused("给乙家项目补空间", assignSpace(staff, b.amusement(), here), OTHER_PROJECT);
        refused("选乙家商户", project(staff, b.merchant()), OTHER_PROJECT);
        project(staff, null).andExpect(status().isBadRequest()).andExpect(jsonPath("$.detail_code").value("VALIDATION_FAILED"));
        refused("外部人员新建项目", project(company("ext", "outsourced_vendor", a, MANAGE), a.merchant()), NO_MERCHANT);
        assertThat(jdbc.queryForObject("SELECT space_id FROM amusement_projects WHERE id=?", String.class, a.amusement())).isNull();
    }

    /** 483-R3：游乐公司员工、最高权限给甲项目选内部结算价目 200；乙家项目 403；商户员工照旧按「商户不能决定」拒；项目不存在照旧 404。 */
    @Test
    void domainCompanyStaffChoosesInternalPriceItem() throws Exception {
        String item = "sku_ha483_" + s;
        jdbc.update("INSERT INTO internal_price_catalog(id,item_code,merchant_id,category,item_name,price_cent,status,is_draft,updated_by,created_at,updated_at)"
                + " VALUES(?,?,?,'service','游乐项目结算价',3000,'active',FALSE,'seed_ha483',now(),now())", item + "_v1", item, a.merchant());
        RequestPostProcessor staff = company("mgr", "staff", a, MANAGE);
        ok("员工选甲项目价目", priceItem(staff, a.amusement(), item)).andExpect(jsonPath("$.data.catalog_item_code").value(item));
        ok("最高权限选甲项目价目", priceItem(web.master(), a.amusement(), item));
        refused("员工选乙项目价目", priceItem(staff, b.amusement(), item), OTHER_PROJECT);
        refused("商户员工", priceItem(web.staff(user("own"), "staff", a.complex(), a.merchant(), MANAGE), a.amusement(), item),
                "AMUSEMENT_SETTLEMENT_RULE_DOMAIN_COMPANY_ONLY");
        priceItem(staff, "amu_ha483_none_" + s, item).andExpect(status().isNotFound()).andExpect(jsonPath("$.detail_code").value("PROJECT_NOT_FOUND"));
    }

    /** 611-R1：甲综合体不挂商户的巡检员建不合格巡检、提交、整改，另一主管复检、批准恢复营业；自己办过的单自己批不了；同样动作对乙家的单逐步 403。 */
    @Test
    void inspectionRunsEndToEndWithinReach() throws Exception {
        jdbc.update("UPDATE amusement_projects SET open_status='maintenance' WHERE id IN (?,?)", a.amusement(), b.amusement());
        RequestPostProcessor inspector = company("ins", "staff", a, SAFETY);
        RequestPostProcessor supervisor = company("sup", "staff", a, SAFETY);
        String mine = id(ok("新建巡检", inspection(inspector, a, "fail", null)));
        for (String step : List.of("submit", "rectify")) ok(step, inspectionStep(inspector, mine, step, null));
        ok("复检", inspectionStep(supervisor, mine, "recheck", upload(supervisor))).andExpect(jsonPath("$.data.reopen_status").value("pending_approval"));
        RequestPostProcessor boss = company("bos", "staff", a, SAFETY);
        ok("批准恢复营业", inspectionStep(boss, mine, "approve-reopen", null)).andExpect(jsonPath("$.data.reopen_status").value("approved"));
        assertThat(jdbc.queryForObject("SELECT open_status FROM amusement_projects WHERE id=?", String.class, a.amusement())).isEqualTo("open");

        RequestPostProcessor platform = company("pad", "platform_admin", b, SAFETY);
        String theirs = id(ok("乙家巡检", inspection(platform, b, "fail", null)));
        String second = id(ok("第二张巡检", inspection(inspector, a, "fail", null)));
        for (String step : List.of("submit", "rectify")) ok(step, inspectionStep(inspector, second, step, null));
        ok("复检第二张", inspectionStep(supervisor, second, "recheck", upload(supervisor)));
        inspectionStep(inspector, second, "approve-reopen", null)
                .andExpect(status().isConflict()).andExpect(jsonPath("$.detail_code").value("SINGLE_HAND_CLOSE_FORBIDDEN"));

        refused("给乙家建巡检", inspection(inspector, b, "fail", null), OTHER_PROJECT);
        for (String step : List.of("submit", "rectify", "recheck")) refused(step, inspectionStep(inspector, theirs, step, null), OTHER_PROJECT);
        assertThat(jdbc.queryForObject("SELECT inspection_status FROM amusement_safety_inspections WHERE id=?", String.class, theirs)).isEqualTo("created");
        refused("外部人员建巡检", inspection(company("ext", "outsourced_vendor", a, SAFETY), a, "fail", null), NO_MERCHANT);
    }

    /** 611-R1：别的综合体的巡检、检修，主管也批准、确认不了（放在最前，准入闸在共用事务被标成只回滚之前）。 */
    @Test
    void approvalStepsRefusedOutOfReach() throws Exception {
        RequestPostProcessor platform = company("pad", "platform_admin", b, SAFETY);
        String inspection = id(ok("乙家巡检", inspection(platform, b, "fail", null)));
        String record = id(ok("乙家检修", maintenance(platform, b)));
        refused("批准乙家恢复营业", inspectionStep(company("bos", "staff", a, SAFETY), inspection, "approve-reopen", null), OTHER_PROJECT);
        refused("看乙家检修", get(company("bos", "staff", a, SAFETY), "/maintenance-records/" + record), OTHER_PROJECT);
        refused("填乙家检修", maintenance(company("bos", "staff", a, SAFETY), b), OTHER_PROJECT);
    }

    /** 611-R1：检修员填检修、看详情，主管确认恢复营业；对乙家检修确认 403。 */
    @Test
    void maintenanceRunsEndToEndWithinReach() throws Exception {
        jdbc.update("UPDATE amusement_projects SET open_status='maintenance' WHERE id=?", a.amusement());
        String theirs = id(ok("乙家检修", maintenance(company("pad", "platform_admin", b, SAFETY), b)));
        RequestPostProcessor engineer = company("eng", "staff", a, SAFETY);
        RequestPostProcessor supervisor = company("sup", "staff", a, SAFETY);
        String record = id(ok("填检修", maintenance(engineer, a)));
        ok("看检修详情", get(engineer, "/maintenance-records/" + record));
        ok("主管确认", post(supervisor, "/maintenance-records/" + record + "/confirm-resume", Map.of()))
                .andExpect(jsonPath("$.data.status").value("confirmed"));
        assertThat(jdbc.queryForObject("SELECT open_status FROM amusement_projects WHERE id=?", String.class, a.amusement())).isEqualTo("open");
        refused("确认乙家检修", post(supervisor, "/maintenance-records/" + theirs + "/confirm-resume", Map.of()), OTHER_PROJECT);
        refused("外部人员填检修", maintenance(company("ext", "outsourced_vendor", a, SAFETY), a), NO_MERCHANT);
    }

    /** 611-R5：填检修页先读项目、维保单位（供应商）、设备再提交；不挂商户的检修员四步都走得通。 */
    @Test
    void maintenanceFormOpensForProjectSideStaff() throws Exception {
        RequestPostProcessor engineer = company("eng", "staff", a, "amusement.session.view", "amusement.device.view", "inventory.supplier.view",
                "amusement.maintenance.submit");
        ok("读项目", get(engineer, "/projects"));
        assertThat(this.<List<String>>read(ok("读供应商", perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders
                .get("/api/v1/inventory/suppliers").with(engineer))), "$.data.items[*].id")).contains(vendor);
        ok("读设备", get(engineer, "/projects/" + a.amusement() + "/devices"));
        ok("填检修", maintenance(engineer, a));
    }

    /** 611-R2：甲综合体不挂商户的员工更正甲家故障单登记的设备 200；乙家的 403、外部人员 403，设备不变。 */
    @Test
    void faultDeviceIsCorrectedWithinReach() throws Exception {
        String permission = "amusement.maintenance.confirm";
        for (Park park : List.of(a, b)) {
            for (String code : List.of("OLD-", "NEW-")) {
                jdbc.update("INSERT INTO amusement_devices(id,project_id,device_code,name,status,safety_check_interval_hours,last_pass_inspection_at,"
                        + "merchant_id,created_at,updated_at,safety_class) VALUES(?,?,?,'排队闸机','active',24,now(),?,now(),now(),'auxiliary')",
                        code + park.amusement(), park.amusement(), code + park.amusement(), park.merchant());
            }
            jdbc.update("INSERT INTO amusement_incidents(id,project_id,amusement_project_id,severity,incident_type,status,title,description,reported_by_user_id,"
                    + "reported_channel,occurred_at,evidence_attachment_ids,created_at,updated_at,merchant_id,device_id)"
                    + " VALUES(?,?,?,'low','fault','created','闸机故障','夹具登记的设备故障',?,'web',now(),'[]'::jsonb,now(),now(),?,?)",
                    "inc_" + park.amusement(), park.amusement(), park.amusement(), "rep" + s, park.merchant(), "OLD-" + park.amusement());
        }
        RequestPostProcessor staff = company("mgr", "staff", a, permission);
        ok("改甲家登记设备", deviceChange(staff, a)).andExpect(jsonPath("$.data.device_id").value("NEW-" + a.amusement()));
        refused("改乙家登记设备", deviceChange(staff, b), OTHER_PROJECT);
        refused("外部人员改登记设备", deviceChange(company("ext", "outsourced_vendor", b, permission), b), NO_MERCHANT);
        assertThat(jdbc.queryForObject("SELECT device_id FROM amusement_incidents WHERE id=?", String.class, "inc_" + b.amusement()))
                .isEqualTo("OLD-" + b.amusement());
    }

    /** 611-R3：甲综合体不挂商户的员工看到平台通用模板与甲家模板、看不到乙家的，并用甲家模板建成巡检；最高权限全看；商户只看自己的。 */
    @Test
    void templatesFollowReachableComplexes() throws Exception {
        String common = template("common", null);
        String own = template("own", a.merchant());
        String other = template("other", b.merchant());
        RequestPostProcessor staff = company("ins", "staff", a, SAFETY);
        assertThat(this.<List<String>>read(ok("员工看模板", get(staff, "/safety-templates")), "$.data.items[*].id")).contains(common, own).doesNotContain(other);
        ok("用甲家模板建巡检", inspection(staff, a, "fail", own)).andExpect(jsonPath("$.data.template_id").value(own));
        assertThat(this.<List<String>>read(ok("最高权限看模板", get(web.master(), "/safety-templates")), "$.data.items[*].id")).contains(common, own, other);
        assertThat(this.<List<String>>read(ok("商户看模板", get(web.staff(user("own"), "staff", a.complex(), a.merchant(), SAFETY), "/safety-templates")),
                "$.data.items[*].id")).contains(own).doesNotContain(common, other);
    }

    /** 611-R4：不挂商户的员工真传现场照片（不记商户），带它建成甲家合格巡检；带它给乙家建巡检 403；乙家的附件绑不动；外部人员传不了。 */
    @Test
    void inspectionPhotoIsUploadedByProjectSideStaff() throws Exception {
        RequestPostProcessor staff = company("ins", "staff", a, SAFETY);
        String photo = upload(staff);
        assertThat(jdbc.queryForObject("SELECT merchant_id FROM evidence_attachments WHERE id=?", String.class, photo)).isNull();
        Map<String, Object> passed = Map.of("overall_result", "pass", "evidence_attachment_ids", List.of(photo),
                "items", List.of(Map.of("item_code", "guardrail", "item_name", "开放前护栏检查", "result", "pass", "severity", "high")));
        ok("带照片建甲家合格巡检", post(staff, "/safety-inspections", with(passed, "project_id", a.amusement())))
                .andExpect(jsonPath("$.data.evidence_attachment_ids[0]").value(photo));
        refused("带同一照片给乙家建巡检", post(staff, "/safety-inspections", with(passed, "project_id", b.amusement())), OTHER_PROJECT);
        String theirs = upload(web.staff(user("oth"), "staff", b.complex(), b.merchant(), SAFETY));
        refused("绑定乙家附件", send(staff, HttpMethod.POST, "/api/v1/evidence/attachments/" + theirs + "/bind", Map.of("idempotency_key", key(),
                "business_type", "amusement_safety_inspection", "business_id", "insp" + s, "attachment_role", "photo")), NO_MERCHANT);
        refused("外部人员上传", sendPhoto(company("ext", "outsourced_vendor", a, SAFETY)), NO_MERCHANT);
    }

    /**
     * 611-R4（BSM:1197「必须以照片+视频双证据并经主管复核」）：平台侧替甲家报损所传的照片不挂商户，甲家主管凭引用它的报损单点得开；
     * 单子上误引用的乙家照片、别家账号照旧 403。不挂商户的员工也能传报损照片，外部人员传不了。
     */
    @Test
    void damagePhotoWithoutMerchantOpensForTheReportsOwner() throws Exception {
        String[] codes = {"evidence.attachment.create", "evidence.timeline.view", "inventory.stock.adjust"};
        String photo = id(ok("平台侧传报损照片", sendPhoto(company("pad", "platform_admin", a, codes), "inventory_stock_adjustment")));
        RequestPostProcessor other = web.staff(user("oth"), "staff", b.complex(), b.merchant(), codes);
        String theirs = id(ok("乙家传报损照片", sendPhoto(other, "inventory_stock_adjustment")));
        jdbc.update("INSERT INTO inventory_items(id,item_name,item_type,unit,min_quantity,status,merchant_id,created_at,updated_at)"
                + " VALUES(?,'气泡水','beverage','瓶',0,'active',?,now(),now())", "itm_" + s, a.merchant());
        jdbc.update("INSERT INTO inventory_stock_adjustments(id,item_id,location_id,adjustment_type,quantity,reason,status,created_at,merchant_id,photo_attachment_ids)"
                + " VALUES(?,?,?,'damage',1,'碰落','completed',now(),?,jsonb_build_array(?,?))", "adj_" + s, "itm_" + s, "loc_" + s, a.merchant(), photo, theirs);
        RequestPostProcessor owner = web.staff(user("own"), "staff", a.complex(), a.merchant(), codes);
        ok("甲家点开平台侧所传照片", perform(file(photo).with(owner)));
        refused("甲家点乙家照片", perform(file(theirs).with(owner)), OTHER_MERCHANT);
        refused("乙家点甲家报损照片", perform(file(photo).with(other)), OTHER_MERCHANT);
        String staffPhoto = id(ok("不挂商户员工传报损照片", sendPhoto(company("ins", "staff", a, codes), "inventory_stock_adjustment")));
        assertThat(jdbc.queryForObject("SELECT merchant_id FROM evidence_attachments WHERE id=?", String.class, staffPhoto)).isNull();
        refused("外部人员传报损照片", sendPhoto(company("ext", "outsourced_vendor", a, codes), "inventory_stock_adjustment"), NO_MERCHANT);
    }

    // ---------- 动作 ----------

    private interface Call {
        ResultActions get();
    }

    /** 483-R1 各经营设置写入口（建设备、规则、绑权益、超容策略、给项目发安全提示）。 */
    private Map<String, Call> writes(RequestPostProcessor who, Park park) {
        Map<String, Call> calls = new LinkedHashMap<>();
        calls.put("建设备", () -> device(who, park));
        calls.put("配规则", () -> rule(who, park));
        calls.put("绑权益", () -> post(who, "/projects/" + park.amusement() + "/entitlements", Map.of("entitlement_type", "amusement_ride_" + s)));
        calls.put("配超容策略", () -> send(who, HttpMethod.PUT, API + "/projects/" + park.amusement() + "/over-capacity-policy",
                Map.of("idempotency_key", key(), "operating_capacity", 5, "disposal_mode", "warn_only")));
        calls.put("给项目发安全提示", () -> notice(who, park, true));
        return calls;
    }

    private ResultActions device(RequestPostProcessor who, Park park) {
        return device(who, park, user("class"));
    }

    /** 建设备随附分级复核：approver 为指定的最终审批人；最高权限没有上级，不指定。 */
    private ResultActions device(RequestPostProcessor who, Park park, String approver) {
        Map<String, Object> body = Map.of("device_code", "HA-" + (++seq) + "-" + s, "name", "旋转木马主机", "status", "active",
                "safety_check_interval_hours", 24, "safety_class", "auxiliary", "operator_note", "按安全评估定为辅助设备");
        return post(who, "/projects/" + park.amusement() + "/devices", approver == null ? body : with(body, "final_approver_id", approver));
    }

    private ResultActions rule(RequestPostProcessor who, Park park) {
        return post(who, "/projects/" + park.amusement() + "/rules", Map.of("rule_type", "height", "rule_value", ">=120"));
    }

    private ResultActions notice(RequestPostProcessor who, Park park, boolean forProject) {
        Map<String, Object> body = Map.of("project_id", park.complex(), "notice_type", "safety_notice", "title", "乘坐须知", "content_version", "V1",
                "content_text", "请系好安全带", "status", "active");
        return post(who, "/safety-notices", forProject ? with(body, "amusement_project_id", park.amusement()) : body);
    }

    private ResultActions session(RequestPostProcessor who, Park park) {
        return post(who, "/sessions", Map.of("project_id", park.amusement(), "start_time", "2026-06-01T06:00:00Z", "end_time", "2026-06-01T08:00:00Z",
                "status", "scheduled"));
    }

    private ResultActions entitlementChange(RequestPostProcessor who, Park park, String action) {
        return post(who, "/projects/" + park.amusement() + "/entitlements/amusement_ride_" + s + "/" + action, Map.of("reason", "本季不再接受这类权益"));
    }

    private ResultActions entitlementSession(RequestPostProcessor who, Park park) {
        return post(who, "/entitlement-sessions", Map.of("entitlement_ref", "ref" + s, "project_id", park.amusement(), "ttl_seconds", 600));
    }

    private ResultActions queue(RequestPostProcessor who, Park park) {
        return post(who, "/queue-entries", Map.of("project_id", park.amusement(), "session_id", park.session(), "customer_id", "cus" + s));
    }

    private ResultActions booking(RequestPostProcessor who, Park park) {
        return post(who, "/group-bookings", Map.of("project_id", park.amusement(), "session_id", park.session(), "booking_type", "group",
                "customer_name", "春游团", "party_size", 2, "reserved_capacity", 2));
    }

    private ResultActions project(RequestPostProcessor who, String merchant) {
        Map<String, Object> body = Map.of("project_name", "碰碰车" + (++seq), "capacity", 10, "open_status", "maintenance");
        return post(who, "/projects", merchant == null ? body : with(body, "merchant_id", merchant));
    }

    private ResultActions assignSpace(RequestPostProcessor who, String amusement, String space) {
        return send(who, HttpMethod.PUT, API + "/projects/" + amusement + "/space", Map.of("idempotency_key", key(), "space_id", space));
    }

    private ResultActions priceItem(RequestPostProcessor who, String amusement, String item) {
        return send(who, HttpMethod.PUT, API + "/projects/" + amusement + "/internal-price-item",
                Map.of("idempotency_key", key(), "catalog_item_code", item));
    }

    private ResultActions inspection(RequestPostProcessor who, Park park, String result, String template) {
        Map<String, Object> body = Map.of("project_id", park.amusement(), "overall_result", result,
                "items", List.of(Map.of("item_code", "guardrail", "item_name", "护栏", "result", result, "severity", "high")));
        return post(who, "/safety-inspections", template == null ? body : with(body, "template_id", template));
    }

    private ResultActions inspectionStep(RequestPostProcessor who, String inspection, String step, String photo) {
        Map<String, Object> body = switch (step) {
            case "recheck" -> Map.of("action_result", "pass", "comment", "复检通过", "attachment_ids", photo == null ? List.of() : List.of(photo));
            case "approve-reopen" -> Map.of("reason", "主管现场确认整改到位");
            default -> Map.of("comment", "护栏松动，已紧固");
        };
        return post(who, "/safety-inspections/" + inspection + "/" + step, body);
    }

    private ResultActions maintenance(RequestPostProcessor who, Park park) {
        return post(who, "/maintenance-records", Map.of("project_id", park.amusement(), "maintenance_vendor_id", vendor, "engineer_name", "张工",
                "result", "pass", "source_terminal", "web"));
    }

    private ResultActions deviceChange(RequestPostProcessor who, Park park) {
        return post(who, "/incidents/inc_" + park.amusement() + "/device-change",
                Map.of("device_id", "NEW-" + park.amusement(), "reason", "现场核实是另一台闸机"));
    }

    private static org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder file(String attachment) {
        return org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get("/api/v1/evidence/attachments/" + attachment + "/file");
    }

    private ResultActions sendPhoto(RequestPostProcessor who) {
        return sendPhoto(who, "amusement_safety_inspection");
    }

    private ResultActions sendPhoto(RequestPostProcessor who, String type) {
        return perform(multipart("/api/v1/evidence/attachments/upload").file(new MockMultipartFile("file", "guardrail.jpg", "image/jpeg", new byte[]{1, 2, 3}))
                .param("business_type", type).param("attachment_role", "photo").with(who));
    }

    private String upload(RequestPostProcessor who) {
        return id(ok("上传现场照片", sendPhoto(who)));
    }

    // ---------- 夹具 ----------

    private String user(String tag) {
        return "usr_ha483_" + tag + "_" + s;
    }

    /** 不挂商户的账号；设备分级复核人是其直接上级（建设备随附分级复核）。 */
    private RequestPostProcessor company(String tag, String accountType, Park park, String... permissions) throws Exception {
        RequestPostProcessor who = web.staff(user(tag), accountType, park.complex(), null, permissions);
        jdbc.update("INSERT INTO org_hierarchy(user_id,superior_id) VALUES(?,?) ON CONFLICT DO NOTHING", user(tag), user("class"));
        return who;
    }

    private Park park(String tag, String label) {
        String n = tag + "_" + s;
        Park park = new Park("prj_ha483_" + n, "mch_ha483_" + n, "amu_ha483_" + n, "ses_ha483_" + n);
        jdbc.update("INSERT INTO projects(id,venue_type,name,status,created_at,updated_at) VALUES(?,'complex',?,'active',now(),now())",
                park.complex(), "游乐公司办理" + label + "综合体" + s);
        jdbc.update("INSERT INTO merchants(id,merchant_name,merchant_type,project_id,status,created_at,updated_at)"
                + " VALUES(?,?,'amusement',?,'active',now(),now())", park.merchant(), "游乐公司办理" + label + "商户" + s, park.complex());
        jdbc.update("INSERT INTO amusement_projects(id,project_name,capacity,open_status,eligibility_rule_json,merchant_id,created_at,updated_at)"
                + " VALUES(?,?,10,'open','{}'::jsonb,?,now(),now())", park.amusement(), "旋转木马" + label + s, park.merchant());
        jdbc.update("INSERT INTO amusement_sessions(id,project_id,start_time,end_time,capacity,used_capacity,status,created_at,updated_at)"
                + " VALUES(?,?,now() - interval '1 hour',now() + interval '1 hour',10,0,'open',now(),now())", park.session(), park.amusement());
        return park;
    }

    /** at 综合体里一处归 owner 商户的游乐空间。 */
    private String space(Park at, Park owner) {
        String id = "spc_ha483_" + (++seq) + "_" + s;
        jdbc.update("INSERT INTO spaces(id,project_id,merchant_id,space_name,space_type,status,created_at,updated_at)"
                + " VALUES(?,?,?,?,'amusement','active',now(),now())", id, at.complex(), owner.merchant(), "游乐空间" + seq + s);
        return id;
    }

    private String noticeMerchant(String notice) {
        return jdbc.queryForObject("SELECT merchant_id FROM amusement_safety_notices WHERE id=?", String.class, notice);
    }

    private String template(String tag, String merchant) {
        String id = "tpl_ha611_" + tag + "_" + s;
        jdbc.update("INSERT INTO amusement_safety_templates(id,template_name,items_json,status,merchant_id,created_at,updated_at)"
                + " VALUES(?,?,'[{\"name\":\"guardrail\"}]'::jsonb,'active',?,now(),now())", id, "开放前巡检模板" + s, merchant);
        return id;
    }

    // ---------- 请求与断言 ----------

    private String key() {
        return "ha483-" + s + "-" + (++seq);
    }

    private static Map<String, Object> with(Map<String, Object> body, String name, Object value) {
        Map<String, Object> copy = new HashMap<>(body);
        copy.put(name, value);
        return copy;
    }

    private ResultActions get(RequestPostProcessor who, String path) {
        return perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get(API + path).with(who));
    }

    private ResultActions post(RequestPostProcessor who, String path, Map<String, Object> body) {
        return send(who, HttpMethod.POST, API + path, with(body, "idempotency_key", key()));
    }

    private ResultActions send(RequestPostProcessor who, HttpMethod method, String url, Map<String, Object> body) {
        try {
            return perform(request(method, url).with(who).contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsString(body)));
        } catch (com.fasterxml.jackson.core.JsonProcessingException exception) {
            throw new IllegalStateException(exception);
        }
    }

    private ResultActions perform(org.springframework.test.web.servlet.RequestBuilder request) {
        try {
            return mockMvc.perform(request);
        } catch (Exception exception) {
            throw new IllegalStateException(exception);
        }
    }

    private static ResultActions ok(String what, ResultActions result) {
        assertThat(result.andReturn().getResponse().getStatus()).as("%s：%s", what, body(result)).isEqualTo(200);
        return result;
    }

    private static void refused(String what, ResultActions result, String code) {
        assertThat(result.andReturn().getResponse().getStatus()).as("%s：%s", what, body(result)).isEqualTo(403);
        assertThat(JsonPath.<String>read(body(result), "$.detail_code")).as(what).isEqualTo(code);
    }

    private <T> T read(ResultActions result, String path) {
        return JsonPath.read(body(result), path);
    }

    private static String id(ResultActions result) {
        return JsonPath.read(body(result), "$.data.id");
    }

    private static String body(ResultActions result) {
        return new String(result.andReturn().getResponse().getContentAsByteArray(), StandardCharsets.UTF_8);
    }
}
