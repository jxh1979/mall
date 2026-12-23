package com.complex.platform.analytics;

// 文件版本：V0.07

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.authentication;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.complex.platform.access.AccessActor;
import com.complex.platform.access.AccessRepository;
import com.complex.platform.access.AccessUser;
import com.complex.platform.access.RoleRecord;
import com.jayway.jsonpath.JsonPath;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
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
import org.springframework.test.web.servlet.request.RequestPostProcessor;
import org.springframework.transaction.annotation.Transactional;

/**
 * M737（可跨项目角色·批 3 集团视图与分析）真库＋真实接口回归：真实角色勾选 → 真实判定 → 真实接口 → 真实 SQL。
 * 依据：治理地图「权限规则」「被分配了可跨项目角色的员工（含经岗位得到），在所分配的权限内可以查看、处理该角色可查看项目的数据。」
 * 「勾选全部项目的可以查看全部项目（含以后新建的项目），逐个勾选的只能查看被选中的项目」；业务地图「谁会看」
 * 「项目级操作人员只看自己所在项目范围内的 KPI 和明细，看不到别的项目。」；治理地图「KPI 可见性分层」
 * 「全平台合计只给平台管理员和勾选了「可以查看全部项目」的人看；只逐个勾选了项目的人，只能分别查看被选中项目各自的数据。」
 *
 * <p>夹具随测试事务回滚：项目表里两个项目 A、B（编号带每次运行的随机后缀），操作人都是归属 A 的员工；
 * 角色直接经权限仓储建立并分配（勾了「可以查看全部项目」、只逐个勾了 B、两项都没勾的普通角色三种）。
 * 会话主体的归属、商户、账号类型、状态与账号行一致。共享库里有别的数据：断言只看本次夹具建的行（编号都以随机后缀结尾）。
 * 被拒绝的请求留下的失败留痕是独立事务，按随机后缀隔离留在库里。
 */
@SpringBootTest(properties = {
        "spring.datasource.url=${SETTLE_TEST_DB_URL:jdbc:postgresql://127.0.0.1:5432/complex_test}",
        "spring.datasource.username=complex",
        "spring.datasource.password=${COMPLEX_DATABASE_PASSWORD:complex_dev_pwd}"
})
@AutoConfigureMockMvc
@Transactional
class AnalyticsCrossProjectJdbcIntegrationTests {

    @Autowired
    private AccessRepository accessRepository;

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired
    private com.complex.platform.common.BusinessDayResolver businessDayResolver;

    @Autowired
    private AnalyticsRepository analyticsRepository;

    @Autowired
    private com.complex.platform.common.crypto.PiiCipher piiCipher;

    private final String suffix = UUID.randomUUID().toString().substring(0, 8);
    private final String projectA = "prj_m737_a_" + suffix;
    private final String projectB = "prj_m737_b_" + suffix;
    // 在职员工数是余额类指标：截至日取明天，夹具里刚建的账号都落在截至日窗末之前
    private final String headcountUrl = "/api/v1/analytics/metric-detail?metric=staff.active_headcount&size=200&to="
            + LocalDate.now(ZoneOffset.UTC).plusDays(1);

    @BeforeEach
    void createProjects() {
        for (String projectId : List.of(projectA, projectB)) {
            jdbcTemplate.update("INSERT INTO projects (id, venue_type, name, status, created_at, updated_at) "
                    + "VALUES (?, 'complex', ?, 'active', now(), now())", projectId, "M737 " + projectId);
        }
    }

    // J1（2.5 项目明细按可触及项目下推）：A、B 各一个空置铺位与一笔逾期应收，另有一笔项目列为空的逾期应收。
    // 应收行的 project_id 是用例手工写进去的——现行合同类出账不带这一列；这条钉的是过滤谓词，不代表页面建出来的数据。
    // 修复前 A 的普通员工两个列表都拿到 A、B 两个项目的行（第一处断言即红）。
    @Test
    void drillDownListsOnlyShowRowsInReachableProjects() throws Exception {
        String spaceA = vacantSpace("a", projectA);
        String spaceB = vacantSpace("b", projectB);
        String debtorA = overdueReceivable("a", projectA);
        String debtorB = overdueReceivable("b", projectB);
        String debtorNone = overdueReceivable("none", null);
        String[] codes = {"contract.view", "finance.ar_ap.view"};

        // A 的普通员工：只有 A 的
        RequestPostProcessor plain = staffOfA("plain", plainRole("plain", codes));
        assertThat(vacantSpaces(plain)).containsExactly(spaceA);
        assertThat(debtors(plain)).containsExactly(debtorA);

        // 角色勾 B 且权限另有普通来源：A、B
        RequestPostProcessor both = staffOfA("both", tickedBRole("both_t", codes), plainRole("both_p", codes));
        assertThat(vacantSpaces(both)).containsExactlyInAnyOrder(spaceA, spaceB);
        assertThat(debtors(both)).containsExactlyInAnyOrder(debtorA, debtorB);

        // 只勾 B：只有 B（本人项目 A 没被勾、又没有其他来源）
        RequestPostProcessor ticked = staffOfA("ticked", tickedBRole("ticked", codes));
        assertThat(vacantSpaces(ticked)).containsExactly(spaceB);
        assertThat(debtors(ticked)).containsExactly(debtorB);

        // 以上三种人都看不到项目列为空的那一行；M737-F07：勾了全部项目的人也一样（只到项目为止），只有平台管理员不按项目列过滤
        RequestPostProcessor all = staffOfA("all", allProjectsRole("all", codes));
        assertThat(vacantSpaces(all)).containsExactlyInAnyOrder(spaceA, spaceB);
        assertThat(debtors(all)).containsExactlyInAnyOrder(debtorA, debtorB);
        RequestPostProcessor admin = platformAdmin(codes);
        assertThat(vacantSpaces(admin)).containsExactlyInAnyOrder(spaceA, spaceB);
        assertThat(debtors(admin)).containsExactlyInAnyOrder(debtorA, debtorB, debtorNone);
    }

    // J2（2.8 指标明细，登记了项目列的指标）：在职员工数——夹具里的员工账号就是数据。A 的在职员工是下面四名操作人，B 一名，
    // 另有一名平台公司员工（归属不在项目集合里）。可触及项目按「查看经营分析看板」与登记项权限「查看账号」两个码取交集。
    // 修复前只勾 B 的人看到的是本人项目 A 的四名（第一处断言即红）。
    @Test
    void projectScopedMetricDetailFollowsTheProjectsBothCodesReach() throws Exception {
        String[] codes = {"analytics.dashboard.view", "access.user.view"};
        RequestPostProcessor ticked = staffOfA("ticked", tickedBRole("ticked", codes));
        RequestPostProcessor mixed = staffOfA("mixed",
                tickedBRole("mixed_t", "analytics.dashboard.view"), plainRole("mixed_p", "access.user.view"));
        RequestPostProcessor plain = staffOfA("plain", plainRole("plain", codes));
        RequestPostProcessor all = staffOfA("all", allProjectsRole("all", codes));
        account("b", "staff", projectB, null);
        account("out", "staff", "platform-company", null);
        List<String> staffOfProjectA = List.of(userId("ticked"), userId("mixed"), userId("plain"), userId("all"));

        // 两个码都经只勾 B 的角色持有：合计＝B 的在职员工数
        mockMvc.perform(get(headcountUrl).with(ticked))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.summary_value").value(1))
                .andExpect(jsonPath("$.data.total_rows").value(1))
                .andExpect(jsonPath("$.data.rows[0].id").value(userId("b")));
        // 看板码来自勾 B 的角色、查看账号码只来自普通角色：两个码都覆盖到的项目一个没有，0 行
        mockMvc.perform(get(headcountUrl).with(mixed))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.summary_value").value(0))
                .andExpect(jsonPath("$.data.total_rows").value(0))
                .andExpect(jsonPath("$.data.rows").isEmpty());
        // 普通员工：本人项目 A 的（守护）
        assertThat(headcount(plain)).containsExactlyInAnyOrderElementsOf(staffOfProjectA);
        // 勾全部：A、B 两边的员工都有；平台公司员工没有（治理地图「权限规则」：「平台公司员工、平台管理员、最高权限、外部机构账号一律碰不到」）
        assertThat(headcount(all)).containsAll(staffOfProjectA).contains(userId("b")).doesNotContain(userId("out"));
    }

    // J2（2.8 指标明细，没有项目列的指标）：酒吧订单数，登记项权限「查看酒吧订单」。两个码都经勾全部的角色持有的人看平台全量
    // （修复前 403，第一处断言即红）；逐个勾选者、普通员工、两个码里只有一个经勾全部的角色持有的人仍被拒（守护）。
    @Test
    void platformOnlyMetricDetailOpensOnlyToHoldersOfBothCodesThroughAllProjectsRoles() throws Exception {
        String url = "/api/v1/analytics/metric-detail?metric=bar.order_count";
        String[] codes = {"analytics.dashboard.view", "bar.order.view"};

        mockMvc.perform(get(url).with(staffOfA("all", allProjectsRole("all", codes))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.metric_key").value("bar.order_count"));

        for (RequestPostProcessor denied : List.of(
                staffOfA("ticked", tickedBRole("ticked", codes)),
                staffOfA("plain", plainRole("plain", codes)),
                staffOfA("half", allProjectsRole("half_a", "analytics.dashboard.view"), plainRole("half_p", "bar.order.view")))) {
            mockMvc.perform(get(url).with(denied))
                    .andExpect(status().isForbidden())
                    .andExpect(jsonPath("$.detail_code").value("PLATFORM_METRIC_PROJECT_FORBIDDEN"));
        }
    }

    // J3（2.7 商户类分析按经营项目）：商户甲（主项目 A）、乙（主项目 B）、丙（主项目为空），各有健康分与经营汇总行。
    // 经营项目＝主项目加 merchant_projects 追加的项目（V441 表注释：「商户经营项目＝merchants.project_id（主项目）加本表」）。
    // 修复前不带商户归属的员工调这两个入口是 403（第一处即红）。
    @Test
    void merchantAnalyticsOnlyShowMerchantsOperatingInReachableProjects() throws Exception {
        String merchantA = merchant("a", projectA);
        String merchantB = merchant("b", projectB);
        String merchantNone = merchant("none", null);
        String code = "analytics.dashboard.view";
        // M737-F05：甲签了一份项目为空的合同（合同工作台起草不提交「所属综合体」，正常录入的合同都是这样），照常按经营项目出
        jdbcTemplate.update("""
                INSERT INTO contracts (id, merchant_id, contract_subject_id, settlement_subject_id, effective_date, expiry_date,
                        lifecycle_status, created_at, updated_at)
                VALUES (?, ?, 'subj_m737', 'subj_m737', DATE '2099-01-01', DATE '2099-12-31', 'drafting', now(), now())
                """, "ctr_m737_a_" + suffix, merchantA);

        // A 的普通员工：只有在 A 经营的商户
        RequestPostProcessor plain = staffOfA("plain", plainRole("plain", code));
        assertThat(merchantHealth(plain)).containsExactly(merchantA);
        assertThat(merchantSummaries(plain)).containsExactly(merchantA);

        // 只勾 B：只有在 B 经营的商户
        RequestPostProcessor ticked = staffOfA("ticked", tickedBRole("ticked", code));
        assertThat(merchantHealth(ticked)).containsExactly(merchantB);
        assertThat(merchantSummaries(ticked)).containsExactly(merchantB);

        // 勾全部：项目集合内经营的商户；主项目为空的商户不出
        RequestPostProcessor all = staffOfA("all", allProjectsRole("all", code));
        assertThat(merchantHealth(all)).containsExactlyInAnyOrder(merchantA, merchantB);
        assertThat(merchantSummaries(all)).containsExactlyInAnyOrder(merchantA, merchantB);

        // 商户甲追加经营项目 B 后，只勾 B 的人也看得到它
        jdbcTemplate.update("INSERT INTO merchant_projects (merchant_id, project_id) VALUES (?, ?)", merchantA, projectB);
        assertThat(merchantHealth(ticked)).containsExactlyInAnyOrder(merchantA, merchantB);
        assertThat(merchantSummaries(ticked)).containsExactlyInAnyOrder(merchantA, merchantB);

        // 带商户归属的账号：照旧只看本商户（守护）——归属 A、商户是丙，按项目出的话会是甲
        RequestPostProcessor merchantAccount = account("mch", "staff", projectA, merchantNone, plainRole("mch", code));
        assertThat(merchantHealth(merchantAccount)).containsExactly(merchantNone);
        assertThat(merchantSummaries(merchantAccount)).containsExactly(merchantNone);

        // 平台管理员：全部商户，含主项目为空的
        RequestPostProcessor admin = platformAdmin(code);
        assertThat(merchantHealth(admin)).containsExactlyInAnyOrder(merchantA, merchantB, merchantNone);
        assertThat(merchantSummaries(admin)).containsExactlyInAnyOrder(merchantA, merchantB, merchantNone);
    }

    // J4（2.6 指标快照逐段留）：很靠后的同一经营日有平台段、项目段 A 与 B、商户段甲（主项目 A）与乙（主项目 B）、商户分项目段甲|A。
    // 修复前 A 的普通员工拿到全表，含平台段与 B 的两段（第一处断言即红）。18F 第 80 条：商户合计段只给勾了全部项目的人，其余人拿分项目段。
    @Test
    void metricSnapshotsOnlyShowReachableSegments() throws Exception {
        String merchantA = merchant("a", projectA);
        String merchantB = merchant("b", projectB);
        String platform = snapshot("pf", "platform", null);
        String ofProjectA = snapshot("pa", "project", projectA);
        String ofProjectB = snapshot("pb", "project", projectB);
        String ofMerchantA = snapshot("ma", "merchant", merchantA);
        String ofMerchantB = snapshot("mb", "merchant", merchantB);
        String ofMerchantProjectA = snapshot("mpa", "merchant_project", merchantA + "|" + projectA);
        String code = "analytics.dashboard.view";

        // A 的普通员工：只有项目段 A 与在 A 经营的商户在 A 的分项目段，平台段、商户合计段不出
        assertThat(snapshots(staffOfA("plain", plainRole("plain", code)))).containsExactlyInAnyOrder(ofProjectA, ofMerchantProjectA);
        // 勾全部：含平台段与商户合计段
        assertThat(snapshots(staffOfA("all", allProjectsRole("all", code))))
                .containsExactlyInAnyOrder(platform, ofProjectA, ofProjectB, ofMerchantA, ofMerchantB, ofMerchantProjectA);
    }

    // 第十八批 DB 段 J438-05、J438-06（BSM:1839「卡片上的数字就是它下面明细的合计，点进去能核到每一笔」；PGM:272）：车位出租明细逐个列出
    // 未标不可租的车位（已租的带所绑合同）与在职员工登记车辆，与 occupancyAreasByProject 车位两列同口径；范围同空置铺位明细（M737-F07）。
    // A：已租车位 pk_let（绑生效合同）、空置车位 pk_free、不可租车位 pk_off、一间商铺；员工车辆在职且登记中、账号停用、登记已撤销各一辆。
    // B：空置车位 pkb_free、在职员工车辆一辆。修复前没有这个接口（第一处断言即红）。
    @Test
    void parkingRentalDetailListsEachSpaceAndStaffVehicleMatchingCardWithinReach() throws Exception {
        LocalDate today = LocalDate.now(ZoneOffset.UTC);
        String let = parkingSpace("pk_let", projectA, "active");
        String free = parkingSpace("pk_free", projectA, "active");
        parkingSpace("pk_off", projectA, "unavailable");
        vacantSpace("a", projectA);
        String freeB = parkingSpace("pkb_free", projectB, "active");
        String contract = "ct_m737_pk_" + suffix;
        jdbcTemplate.update("""
                INSERT INTO contracts (id, merchant_id, contract_subject_id, settlement_subject_id, effective_date, expiry_date,
                        lifecycle_status, created_at, updated_at)
                VALUES (?, 'mch_m737_pk', 'subj_m737', 'subj_m737', ?, ?, 'effective', now(), now())
                """, contract, today.minusDays(5), today.plusDays(30));
        jdbcTemplate.update("INSERT INTO contract_spaces (contract_id, space_id) VALUES (?, ?)", contract, let);
        String onA = staffVehicle("on", projectA, "active", "active");
        staffVehicle("left", projectA, "active", "inactive");
        staffVehicle("revoked", projectA, "revoked", "active");
        // 第十八批 EO 段第 589 条 589-R1（PGM:581 停岗、离职生效后立即撤销员工业务权限）：账号还启用但已离职的员工的车不列、不计。
        staffVehicle("gone", projectA, "active", "active");
        jdbcTemplate.update("INSERT INTO staff_profiles(id,project_id,user_id,name,registration_status,status,employment_status,created_at,updated_at)"
                + " VALUES(?,?,?,'离职员工','approved','active','departed',now(),now())", "sp_m737_pv_gone_" + suffix, projectA,
                "usr_m737_pv_gone_" + suffix);
        String onB = staffVehicle("onb", projectB, "active", "active");
        // 员工写「姓名（账号）」：档案姓名经 PiiCipher 加密落库（同 JdbcStaffRepository），明细出解密后的姓名；修复前原样出密文 enc:v1:…
        String staffName = "王车位";
        jdbcTemplate.update("INSERT INTO staff_profiles(id,project_id,user_id,name,registration_status,status,created_at,updated_at)"
                + " VALUES(?,?,?,?,'approved','active',now(),now())", "sp_m737_pv_on_" + suffix, projectA, "usr_m737_pv_on_" + suffix,
                piiCipher.encrypt(staffName));
        String code = "contract.view";

        // 平台管理员：全部车位与车辆；不可租车位、商铺、停用账号与已撤销登记的车辆不出
        RequestPostProcessor admin = platformAdmin(code);
        assertThat(parkingRentalSpaces(admin)).containsExactlyInAnyOrder(let + "=" + contract, free + "=null", freeB + "=null");
        assertThat(parkingRentalVehicles(admin)).containsExactlyInAnyOrder(onA, onB);
        mockMvc.perform(get("/api/v1/analytics/occupancy/parking-rental").with(admin)).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.staff_vehicles[?(@.vehicle_id == '" + onA + "')].staff_name").value(staffName));

        // 同口径：A 的车位行数＝卡片分母；A 有合同的车位数加 A 的车辆数＝卡片分子
        RequestPostProcessor plain = staffOfA("plain", plainRole("plain", code));
        List<String> spacesOfA = parkingRentalSpaces(plain);
        List<String> vehiclesOfA = parkingRentalVehicles(plain);
        assertThat(spacesOfA).containsExactlyInAnyOrder(let + "=" + contract, free + "=null");
        assertThat(vehiclesOfA).containsExactly(onA);
        AnalyticsRecords.OccupancyAreas card = analyticsRepository.occupancyAreasByProject(today).get(projectA);
        assertThat(card.parkingSpaces()).isEqualByComparingTo(String.valueOf(spacesOfA.size()));
        assertThat(card.parkingRentedSpaces()).isEqualByComparingTo(
                String.valueOf(spacesOfA.stream().filter(row -> !row.endsWith("=null")).count() + vehiclesOfA.size()));

        // 只勾 B：只有 B 的；勾全部：A 与 B
        RequestPostProcessor ticked = staffOfA("ticked", tickedBRole("ticked", code));
        assertThat(parkingRentalSpaces(ticked)).containsExactly(freeB + "=null");
        assertThat(parkingRentalVehicles(ticked)).containsExactly(onB);
        RequestPostProcessor all = staffOfA("all", allProjectsRole("all", code));
        assertThat(parkingRentalSpaces(all)).containsExactlyInAnyOrder(let + "=" + contract, free + "=null", freeB + "=null");
        assertThat(parkingRentalVehicles(all)).containsExactlyInAnyOrder(onA, onB);
    }

    // 第十八批 DB 段 J439-08（PGM:445「汇总多个综合体的收入、客流、异常、商户和结算」）、J439-23（PGM:447「汇总、下钻各项目明细」、PGM:448
    // 「全平台合计只给平台管理员和勾选了「可以查看全部项目」的人看」）：很靠后的经营日有平台段、项目段 A 与 B、商户分项目段 m1|A、m2|A、m1|B
    // 与商户段 m1、m2。项目行商户数按本项目商户分项目快照计；全平台口径的人在项目行上方另得「全平台合计」一行。
    // 修复前首行是项目行（J439-23 即红）、A 行商户数为 0（J439-08 即红）。
    @Test
    void groupOverviewProjectMerchantCountAndPlatformTotalRow() throws Exception {
        LocalDate day = LocalDate.of(9000, 1, 15);
        String m1 = "mch_m737_g1_" + suffix;
        String m2 = "mch_m737_g2_" + suffix;
        etl(day, "revenue.net", "finance", "platform", null, "50000");
        etl(day, "revenue.net", "finance", "project", projectA, "30000");
        etl(day, "revenue.net", "finance", "project", projectB, "20000");
        etl(day, "revenue.bar", "bar", "merchant_project", m1 + "|" + projectA, "100");
        etl(day, "verify.done", "ticketing", "merchant_project", m2 + "|" + projectA, "1");
        etl(day, "supply.balance", "supply", "merchant_project", m1 + "|" + projectB, "5");
        etl(day, "revenue.bar", "bar", "merchant", m1, "100");
        etl(day, "verify.done", "ticketing", "merchant", m2, "1");
        String code = "analytics.group.view";
        String url = "/api/v1/analytics/group-overview?groupBy=project";
        RequestPostProcessor admin = platformAdmin(code);

        String body = mockMvc.perform(get(url).with(admin))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        org.assertj.core.api.SoftAssertions.assertSoftly(soft -> {
            soft.assertThat(String.valueOf(JsonPath.<Object>read(body, "$.data.business_date"))).isEqualTo("9000-01-15");
            soft.assertThat(String.valueOf(JsonPath.<Object>read(body, "$.data.projects[0].project_id"))).isEqualTo("platform");
            soft.assertThat(String.valueOf(JsonPath.<Object>read(body, "$.data.projects[0].project_name"))).isEqualTo("全平台合计");
            soft.assertThat(String.valueOf(JsonPath.<Object>read(body, "$.data.projects[0].merchant_count"))).isEqualTo("2");
            soft.assertThat(new java.math.BigDecimal(String.valueOf(JsonPath.<Object>read(body, "$.data.projects[0].metrics['revenue.net'].value"))))
                    .isEqualByComparingTo("50000");
            soft.assertThat(values(body, "$.data.projects[?(@.project_id=='" + projectA + "')].merchant_count")).containsExactly("2");
            soft.assertThat(values(body, "$.data.projects[?(@.project_id=='" + projectA + "')].project_name")).containsExactly("M737 " + projectA);
            soft.assertThat(values(body, "$.data.projects[?(@.project_id=='" + projectB + "')].merchant_count")).containsExactly("1");
        });

        // 勾全部：也有全平台合计行；只勾 B：只有 B 一行，没有全平台合计
        assertThat(groupOverviewRows(staffOfA("all", allProjectsRole("all", code)), url)).contains("platform", projectA, projectB);
        assertThat(groupOverviewRows(staffOfA("ticked", tickedBRole("ticked", code)), url)).containsExactly(projectB);

        // 第十八批 EO 段 591-R1（已-15「改成店名、人名、单号、百分比」）：按主体分组时行名写主体名称，没有关联主体的写「未关联主体」；
        // 行编号与数值不变。改前两行的行名都是编号。
        String entity = "ent_m737_" + suffix;
        jdbcTemplate.update("INSERT INTO business_entities (id, entity_name, entity_role, status, created_at, updated_at) "
                + "VALUES (?, '甲商业管理公司', 'management_company', 'active', now(), now())", entity);
        jdbcTemplate.update("UPDATE merchants SET business_entity_id = ? WHERE id = ?", entity, merchant("ent", projectA));
        jdbcTemplate.update("UPDATE projects SET merchant_id = ? WHERE id = ?", "mch_m737_ent_" + suffix, projectA);
        String byEntity = mockMvc.perform(get("/api/v1/analytics/group-overview?groupBy=entity").with(admin))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        assertThat(values(byEntity, "$.data.projects[*].project_name")).containsExactlyInAnyOrder("全平台合计", "甲商业管理公司", "未关联主体");
        assertThat(values(byEntity, "$.data.projects[*].project_id")).containsExactlyInAnyOrder("platform", entity, "entity_unassigned");
        assertThat(new java.math.BigDecimal(values(byEntity,
                "$.data.projects[?(@.project_name=='甲商业管理公司')].metrics['revenue.net'].value").getFirst())).isEqualByComparingTo("30000");
        assertThat(new java.math.BigDecimal(values(byEntity,
                "$.data.projects[?(@.project_name=='未关联主体')].metrics['revenue.net'].value").getFirst())).isEqualByComparingTo("20000");
    }

    // 第十八批 DB 段 J439-21（已-15「改成店名、人名、单号、百分比」、规矩 40）：指标快照项目段各行带项目名称 segment_name；
    // 修复前响应没有 segment_name（第一处断言即红）。
    // 第十八批 EO 段 588-R1（已-15「改成店名、人名、单号、百分比」）：商户段写店名，商户分项目段写「店名｜综合体名」；编号查不到时名称为空、
    // 页面照旧写编号。改前后两种段的名称为空。
    @Test
    void projectSegmentSnapshotRowsCarryProjectName() throws Exception {
        String ofProjectA = snapshot("pa", "project", projectA);
        String m = merchant("m", projectA);
        jdbcTemplate.update("UPDATE merchants SET merchant_name = '小面馆' WHERE id = ?", m);
        String ofMerchantA = snapshot("ma", "merchant", m);
        String ofMerchantProject = snapshot("mpa", "merchant_project", m + "|" + projectA);
        String ofUnknownMerchant = snapshot("mu", "merchant", "mch_m737_none_" + suffix);
        String ofUnknownProject = snapshot("mpu", "merchant_project", m + "|prj_m737_none_" + suffix);

        String body = mockMvc.perform(get("/api/v1/analytics/business-metric-snapshots").with(platformAdmin("analytics.dashboard.view")))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        assertThat(values(body, "$.data.items[?(@.snapshot_id=='" + ofProjectA + "')].segment_name")).containsExactly("M737 " + projectA);
        assertThat(values(body, "$.data.items[?(@.snapshot_id=='" + ofMerchantA + "')].segment_name")).containsExactly("小面馆");
        assertThat(values(body, "$.data.items[?(@.snapshot_id=='" + ofMerchantProject + "')].segment_name"))
                .containsExactly("小面馆｜M737 " + projectA);
        for (String unknown : List.of(ofUnknownMerchant, ofUnknownProject)) {
            assertThat(values(body, "$.data.items[?(@.snapshot_id=='" + unknown + "')].segment_name")).isSubsetOf("null");
        }
    }

    // J5（M737-F06 租售比逐商户行）：商户甲（主项目 A）与「无」（主项目为空——V432 不回填历史商户的项目）同一账期各有一笔合同租金（100 分、900 分）。
    // 逐商户行只有平台管理员不过滤；勾了全部项目的人也只出有经营项目的商户，平台合计仍含全部商户。修复前勾全部的人拿到「无」一行（第一处断言即红）。
    @Test
    void rentToSalesRowsForAllProjectsHoldersOnlyShowMerchantsOperatingInProjects() throws Exception {
        String merchantA = merchant("a", projectA);
        String merchantNone = merchant("none", null);
        rent("a", merchantA, projectA, 100);
        rent("none", merchantNone, null, 900);

        RequestPostProcessor all = staffOfA("all", allProjectsRole("all", "contract.view"));
        assertThat(rentToSalesMerchants(all)).containsExactly(merchantA);
        assertThat(platformRentCent(all)).isEqualTo(1000L);

        RequestPostProcessor admin = platformAdmin("contract.view");
        assertThat(rentToSalesMerchants(admin)).containsExactlyInAnyOrder(merchantA, merchantNone);
    }

    // J6（M737-F07 商户服务工单超时明细）：商户甲（主项目 A）与「无」（主项目为空——V432 不回填历史商户的项目）各有一张今天到期、已标超时的服务工单。
    // 勾了全部项目的人只看到有经营项目的商户的工单；平台管理员两张都看到。修复前勾全部的人拿到「无」那张（第一处断言即红）。
    @Test
    void overdueMerchantWorkOrdersForAllProjectsHoldersOnlyShowMerchantsOperatingInProjects() throws Exception {
        String merchantA = merchant("a", projectA);
        String merchantNone = merchant("none", null);
        String woA = overdueMerchantWorkOrder("a", merchantA);
        String woNone = overdueMerchantWorkOrder("none", merchantNone);

        RequestPostProcessor all = staffOfA("all", allProjectsRole("all", "facility.work_order.manage"));
        assertThat(overdueMerchantWorkOrders(all)).containsExactly(woA);

        RequestPostProcessor admin = platformAdmin("facility.work_order.manage");
        assertThat(overdueMerchantWorkOrders(admin)).containsExactlyInAnyOrder(woA, woNone);
    }

    // J7（M737-F08 复盘锁重试）：A 的员工只经角色「可查看 A、B」持有 analytics.review.lock，用提交编号 K 建锁（建在 A），
    // 同一编号立刻重试返回同一把锁。角色的可查看项目减掉 A（减少审批生效后的状态：直接删 role_viewable_projects 那一行）后，
    // 同一编号、同一内容重试被拒，不返回 A 的锁、不新增锁。修复前减掉 A 后的重试拿到 A 的锁（减掉 A 之后第一处断言即红）。
    @Test
    void reviewLockRetryAfterOwnProjectLeavesReachIsDenied() throws Exception {
        String reduced = role("reduced", false, List.of(projectA, projectB), "analytics.review.lock");
        RequestPostProcessor staff = staffOfA("lock", reduced);
        String key = "m737-lock-" + suffix;
        String body = """
                {"idempotency_key": "%s", "domain": "all", "operator_note": "月度复盘", "metric_count": 3}
                """.formatted(key);
        String lockId = JsonPath.read(createReviewLock(staff, body).andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8), "$.data.id");
        assertThat(reviewLockProject(key)).isEqualTo(projectA);

        // 仍可触及 A：同一编号重试照旧返回第一次的锁，不新增
        String again = JsonPath.read(createReviewLock(staff, body).andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8), "$.data.id");
        assertThat(again).isEqualTo(lockId);
        assertThat(reviewLockCount(key)).isEqualTo(1);

        // 角色的可查看项目减掉 A 并生效：同一编号重试被拒，不返回 A 的锁，锁数量不变
        jdbcTemplate.update("DELETE FROM role_viewable_projects WHERE role_id = ? AND viewable_id = ?", reduced, projectA);
        createReviewLock(staff, body)
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.detail_code").value("CROSS_ORG_FORBIDDEN"));
        assertThat(reviewLockCount(key)).isEqualTo(1);
    }

    // J8（M737-F10 复盘锁的商户、外包账号）：A 的员工先建一把锁；归属 A 的商户账号与外包账号只经「员工单独授予」（不挂角色）持有
    // analytics.review.lock，列表与新建都 403 PLATFORM_SCOPE_REQUIRED、原提示，不建锁。修复前商户账号的列表拿到 200（第一处断言即红）。
    @Test
    void reviewLocksDenyMerchantAndOutsourcedAccountsGrantedThePermission() throws Exception {
        RequestPostProcessor staff = staffOfA("owner", plainRole("owner", "analytics.review.lock"));
        createReviewLock(staff, reviewLockBody("m737-lock-owner-" + suffix)).andExpect(status().isOk());

        assertReviewLocksDenied("mch", grantedReviewLock("mch", "merchant", merchant("lock", projectA)), "商户账号无权查看平台级经营分析");
        assertReviewLocksDenied("vendor", grantedReviewLock("vendor", "outsourced_vendor", null), "外包供应商无权查看平台级数据");
    }

    // 18F 第 80 条 R2（治理地图「只逐个勾选了项目的人，只能分别查看被选中项目各自的数据。」；裁决 M737-iter4 说明（三）「跨项目经营商户的金额按项目拆分」）：
    // 商户 m 主项目 A、追加经营项目 B，同一账期 A、B 各一笔合同租金（100 分、900 分）。店级与业态级都按（商户/业态, 项目）出行、金额只取该项目的；
    // 能到 A、B 的人分两行、不跨项目合计；平台合计照旧只给平台管理员。修复前 A 的普通员工拿到的那行不带项目、租金 1000 分（第一处断言即红）。
    @Test
    void rentToSalesSplitsCrossProjectMerchantByProject() throws Exception {
        String m = merchant("x", projectA);
        jdbcTemplate.update("INSERT INTO merchant_projects (merchant_id, project_id) VALUES (?, ?)", m, projectB);
        rent("xa", m, projectA, 100);
        rent("xb", m, projectB, 900);
        String code = "contract.view";
        String rowA = m + "|" + projectA + "|100";
        String rowB = m + "|" + projectB + "|900";
        String typeA = "catering|" + projectA + "|100";
        String typeB = "catering|" + projectB + "|900";

        RequestPostProcessor plain = staffOfA("plain", plainRole("plain", code));
        assertThat(rentToSalesRows(plain, "by_merchant")).containsExactly(rowA);
        assertThat(rentToSalesRows(plain, "by_merchant_type")).containsExactly(typeA);
        RequestPostProcessor ticked = staffOfA("ticked", tickedBRole("ticked", code));
        assertThat(rentToSalesRows(ticked, "by_merchant")).containsExactly(rowB);
        assertThat(rentToSalesRows(ticked, "by_merchant_type")).containsExactly(typeB);
        RequestPostProcessor both = staffOfA("both", tickedBRole("both_t", code), plainRole("both_p", code));
        assertThat(rentToSalesRows(both, "by_merchant")).containsExactlyInAnyOrder(rowA, rowB);
        assertThat(rentToSalesRows(both, "by_merchant_type")).containsExactlyInAnyOrder(typeA, typeB);
        RequestPostProcessor admin = platformAdmin(code);
        assertThat(rentToSalesRows(admin, "by_merchant")).containsExactlyInAnyOrder(rowA, rowB);
        assertThat(rentToSalesRows(admin, "by_merchant_type")).containsExactlyInAnyOrder(typeA, typeB);
        assertThat(platformRentCent(admin)).isEqualTo(1000L);

        // 第十八批 EO 段 593-R1（已-15、规矩 40）：两档各行带综合体名称，平台行没有。改前响应没有 project_name。
        String body = mockMvc.perform(get("/api/v1/analytics/rent-to-sales?month=2098-07").with(admin))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        for (String tier : List.of("by_merchant", "by_merchant_type")) {
            for (String project : List.of(projectA, projectB)) {
                assertThat(values(body, "$.data." + tier + "[?(@.project_id=='" + project + "')].project_name")).as(tier)
                        .containsExactly("M737 " + project);
            }
        }
        assertThat(JsonPath.<Map<String, Object>>read(body, "$.data.platform").get("project_name")).isNull();
    }

    // 18F 第 80 条 R4（治理地图「只逐个勾选了项目的人，只能分别查看被选中项目各自的数据。」；裁决 M737-iter4 说明（三）「跨项目经营商户的金额按项目拆分」）：
    // 商户 m 主项目 A、追加经营项目 B，A、B 各一笔已逾期未收应收。欠费商户明细按（商户, 项目）出行：能到 A、B 的人两行、不合成一行；
    // A 的普通员工只有 A 那行；平台管理员也是两行。金额取极大值，理由同 overdueReceivable。修复前能到 A、B 的人拿到一行、不带项目（第一处断言即红）。
    @Test
    void overdueDebtorsSplitCrossProjectMerchantByProject() throws Exception {
        String m = merchant("y", projectA);
        jdbcTemplate.update("INSERT INTO merchant_projects (merchant_id, project_id) VALUES (?, ?)", m, projectB);
        overdueReceivableOf("ya", m, projectA, 9000000000100L);
        overdueReceivableOf("yb", m, projectB, 9000000000900L);
        String code = "finance.ar_ap.view";
        String rowA = m + "|" + projectA + "|9000000000100";
        String rowB = m + "|" + projectB + "|9000000000900";

        RequestPostProcessor both = staffOfA("both", tickedBRole("both_t", code), plainRole("both_p", code));
        assertThat(debtorRows(both)).containsExactlyInAnyOrder(rowA, rowB);
        assertThat(debtorRows(staffOfA("plain", plainRole("plain", code)))).containsExactly(rowA);
        assertThat(debtorRows(platformAdmin(code))).containsExactlyInAnyOrder(rowA, rowB);
    }

    // 18F 第 80 条 R3（治理地图「只逐个勾选了项目的人，只能分别查看被选中项目各自的数据。」；业务地图「项目级操作人员只看自己所在项目范围内的 KPI 和明细，
    // 看不到别的项目。」；裁决 M737-iter4 说明（三）「跨项目经营商户的金额按项目拆分」）：商户 m 主项目 A、追加经营项目 B，很靠后的同一经营日 A、B 各一笔
    // 合同租金应收（100 分、900 分）。真实 ETL 后商户段仍是合计 1000，另出商户分项目段 m|A＝100、m|B＝900，净收入同样拆开。指标快照列表：没勾全部项目的人
    // 不拿商户合计段、只拿可触及项目的分项目段；勾全部的人合计加两行；平台管理员全表。修复前没有分项目段（第二处断言即红）。
    @Test
    void metricSnapshotsSplitCrossProjectMerchantByProject() throws Exception {
        LocalDate day = LocalDate.of(2097, 11, 18);
        String m = merchant("z", projectA);
        jdbcTemplate.update("INSERT INTO merchant_projects (merchant_id, project_id) VALUES (?, ?)", m, projectB);
        contractRentDue("za", m, projectA, 100, day);
        contractRentDue("zb", m, projectB, 900, day);
        new DashboardAggregationJob(analyticsRepository, businessDayResolver, false).refreshSnapshots(day);

        assertThat(snapshotValue("revenue.contract_rent", day, "merchant", m)).isEqualByComparingTo("1000");
        assertThat(snapshotValue("revenue.contract_rent", day, "merchant_project", m + "|" + projectA)).isEqualByComparingTo("100");
        assertThat(snapshotValue("revenue.contract_rent", day, "merchant_project", m + "|" + projectB)).isEqualByComparingTo("900");
        assertThat(snapshotValue("revenue.net", day, "merchant_project", m + "|" + projectA)).isEqualByComparingTo("100");
        assertThat(snapshotValue("revenue.net", day, "merchant_project", m + "|" + projectB)).isEqualByComparingTo("900");

        String code = "analytics.dashboard.view";
        String total = "merchant:" + m;
        String ofA = "merchant_project:" + m + "|" + projectA;
        String ofB = "merchant_project:" + m + "|" + projectB;
        assertThat(rentSnapshotSegments(staffOfA("plain", plainRole("plain", code)), m)).containsExactly(ofA);
        assertThat(rentSnapshotSegments(staffOfA("ticked", tickedBRole("ticked", code)), m)).containsExactly(ofB);
        assertThat(rentSnapshotSegments(staffOfA("both", tickedBRole("both_t", code), plainRole("both_p", code)), m))
                .containsExactlyInAnyOrder(ofA, ofB);
        assertThat(rentSnapshotSegments(staffOfA("all", allProjectsRole("all", code)), m)).containsExactlyInAnyOrder(total, ofA, ofB);
        assertThat(rentSnapshotSegments(platformAdmin(code), m)).containsExactlyInAnyOrder(total, ofA, ofB);
    }

    // ROOT-04-R2（BSM「采购、库管和酒吧店长看采购周期……」；BSM「项目级操作人员只看自己所在项目范围内的 KPI 和明细」；裁决 M01）：
    // A、B 各一次到货，A 的普通员工按前端真实请求只拿到 A 的到货行与按商品及单位的分组。修复前该指标未登记，400（第一处断言即红）。
    @Test
    void receivedDetailByRealQueryShapeOnlyShowsReachableProject() throws Exception {
        java.time.LocalDate day = java.time.LocalDate.of(2098, 3, 10);
        java.time.Instant at = businessDayResolver.start(null, null, day).plusSeconds(3600);
        String receiptA = purchaseReceipt("a", projectA, 12, 10, 2, at);
        purchaseReceipt("b", projectB, 3, 3, 0, at);
        RequestPostProcessor plain = staffOfA("plain", plainRole("plain", "analytics.dashboard.view", "inventory.purchase_request.view"));

        mockMvc.perform(get("/api/v1/analytics/metric-detail?metric=supply.received&from=" + day + "&to=" + day + "&page=1&size=20").with(plain))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.total_rows").value(1))
                .andExpect(jsonPath("$.data.rows[0].id").value(receiptA))
                .andExpect(jsonPath("$.data.rows[0].projectId").value(projectA))
                .andExpect(jsonPath("$.data.group_columns[0].key").value("itemName"))
                .andExpect(jsonPath("$.data.groups.length()").value(1))
                .andExpect(jsonPath("$.data.groups[0].acceptedQuantity").value(10))
                .andExpect(jsonPath("$.data.groups[0].rejectedQuantity").value(2));
    }

    // ROOT-04-R3（BSM「风险：待复核、异常事件、补录数量、第三方差异。」；裁决 M02「补录提交即计数，状态另列」）：
    // A、B 各一笔锁账后补录，A 的普通员工按前端真实请求只拿到 A 的一笔。修复前该指标未登记，400（第一处断言即红）。
    @Test
    void manualBackfillDetailByRealQueryShapeOnlyShowsReachableProject() throws Exception {
        java.time.LocalDate day = java.time.LocalDate.of(2098, 3, 10);
        java.time.Instant at = businessDayResolver.start(null, null, day).plusSeconds(3600);
        String backfillA = lockedBackfill("a", projectA, at);
        lockedBackfill("b", projectB, at);
        RequestPostProcessor plain = staffOfA("plain", plainRole("plain", "analytics.dashboard.view", "governance.supervisor_review.view"));

        mockMvc.perform(get("/api/v1/analytics/metric-detail?metric=risk.manual_backfill&from=" + day + "&to=" + day + "&page=1&size=20").with(plain))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.summary_value").value(1))
                .andExpect(jsonPath("$.data.rows[0].id").value(backfillA))
                .andExpect(jsonPath("$.data.rows[0].sourceType").value("locked_backfill"))
                .andExpect(jsonPath("$.data.rows[0].status").value("pending"));
    }

    // ── 夹具 ─────────────────────────────────────────────────────────────────────────────────────

    /** 一次实际到货（V485 purchase_receipts 一行），返回到货记录编号。 */
    private String purchaseReceipt(String tag, String projectId, int arrived, int accepted, int rejected, java.time.Instant at) {
        String s = tag + "_" + suffix;
        jdbcTemplate.update("INSERT INTO inventory_suppliers (id, supplier_name, status, created_at, updated_at) VALUES (?, '供应商', 'active', now(), now())", "sup_" + s);
        jdbcTemplate.update("INSERT INTO inventory_items (id, item_name, item_type, unit, status, created_at, updated_at) VALUES (?, '酒', 'beverage', '瓶', 'active', now(), now())", "item_" + s);
        jdbcTemplate.update("INSERT INTO warehouses (id, project_id, warehouse_type, name, status) VALUES (?, ?, 'main', '主仓', 'active')", "wh_" + s, projectId);
        jdbcTemplate.update("INSERT INTO access_users (id, username, account_type, organization_id, status, created_at) VALUES (?, ?, 'staff', ?, 'active', now())", "usr_rcv_" + s, "usr_rcv_" + s, projectId);
        jdbcTemplate.update("INSERT INTO inventory_purchase_requests (id, request_no, supplier_id, item_id, quantity, status, project_id, created_at, updated_at) "
                + "VALUES (?, ?, ?, ?, ?, 'arrived', ?, now(), now())", "pr_" + s, "pr_" + s, "sup_" + s, "item_" + s, arrived, projectId);
        jdbcTemplate.update("""
                INSERT INTO purchase_receipts (id, purchase_id, project_id, supplier_id, item_id, warehouse_id, location_id,
                        arrived_quantity, accepted_quantity, rejected_quantity, unit_cost_cent, received_at, received_by, evidence_attachment_ids)
                VALUES (?, ?, ?, ?, ?, ?, 'loc_main', ?, ?, ?, 100, ?, ?, '[]'::jsonb)
                """, "prec_" + s, "pr_" + s, projectId, "sup_" + s, "item_" + s, "wh_" + s, arrived, accepted, rejected,
                java.sql.Timestamp.from(at), "usr_rcv_" + s);
        return "prec_" + s;
    }

    /** 一笔待审的锁账后补录（应收挂在给定项目、已锁账），返回补录编号。 */
    private String lockedBackfill(String tag, String projectId, java.time.Instant at) {
        String s = tag + "_" + suffix;
        jdbcTemplate.update("INSERT INTO finance_daily_closes (id, business_date, scope_type, scope_id, status, locked_at, created_at) "
                + "VALUES (?, DATE '2098-03-10', 'project', ?, 'locked', now(), now())", "close_" + s, projectId);
        jdbcTemplate.update("""
                INSERT INTO ar_ap_items (id, item_no, direction, counterparty_id, source_type, source_id, amount_cent, paid_amount_cent,
                        unpaid_amount_cent, currency, due_date, status, created_at, updated_at, project_id, locked_day_close_id)
                VALUES (?, ?, 'receivable', 'cp', 'manual', ?, 100, 0, 100, 'CNY', DATE '2098-03-10', 'pending_collection', now(), now(), ?, ?)
                """, "ar_bf_" + s, "ar_bf_" + s, "ar_bf_" + s, projectId, "close_" + s);
        jdbcTemplate.update("""
                INSERT INTO ar_ap_adjustments (id, ar_ap_item_id, locked_day_close_id, adjustment_amount_cent, approval_status,
                        requested_by, reason, created_at)
                VALUES (?, ?, ?, 30, 'pending', 'usr_bf', '核实少记', ?)
                """, "adj_" + s, "ar_bf_" + s, "close_" + s, java.sql.Timestamp.from(at));
        return "adj_" + s;
    }

    /** 一张今天到期、已标超时的商户服务工单（超时明细取当日窗口）。 */
    private String overdueMerchantWorkOrder(String tag, String merchantId) {
        String id = "mwo_m737_" + tag + "_" + suffix;
        // 没选综合体时看的是最先换日的综合体的当天；库里有别的综合体换日更早时，此刻可能还没到夹具综合体的那一天，所以到期时刻取那一天的起点
        java.time.Instant dueAt = businessDayResolver.start(projectA, null, businessDayResolver.latestBusinessDate(java.time.Instant.now()));
        jdbcTemplate.update("""
                INSERT INTO merchant_service_work_orders (id, merchant_id, work_order_type, priority, status, title, description,
                        reported_by_user_id, reported_channel, due_at, created_at, updated_at, sla_breached)
                VALUES (?, ?, 'repair', 'high', 'created', ?, 'M737', 'usr_m737', 'web', ?, now(), now(), TRUE)
                """, id, merchantId, id, java.sql.Timestamp.from(dueAt));
        return id;
    }

    /** 2098-07 账期的一笔合同租金应收（租售比分子），挂在给定项目（可为空）；账期远在未来，库里没有同期的行。 */
    private void rent(String tag, String merchantId, String projectId, long cent) {
        String id = "ar_m737_rent_" + tag + "_" + suffix;
        jdbcTemplate.update("""
                INSERT INTO ar_ap_items (id, item_no, direction, counterparty_id, source_type, source_id, amount_cent, paid_amount_cent,
                        unpaid_amount_cent, currency, due_date, accounting_period, status, created_at, updated_at, merchant_id, project_id)
                VALUES (?, ?, 'receivable', ?, 'contract_rent', ?, ?, 0, ?, 'CNY', DATE '2098-07-31', '2098-07', 'pending_collection',
                        now(), now(), ?, ?)
                """, id, id, merchantId, id, cent, cent, merchantId, projectId);
    }

    /**
     * 第十八批 N 段第 124 条 124-R5（PGM L738「访问被拒绝也要留痕，便于排查是权限问题还是开关问题。」；OpenAPI upsertHolidayPeriod 的
     * x-audit-event-failure）：经营参数页按前端蛇形键录入节假日，结束日期早于开始日期 400（服务层判，已进控制器方法体），落
     * analytics.holiday_calendar.update_failed（独立事务、不随测试回滚，按本次幂等键查）。
     */
    @Test
    void holidayPeriodEndingBeforeItStartsRecordsUpdateFailure() throws Exception {
        String key = "r5hol-" + suffix;
        mockMvc.perform(post("/api/v1/analytics/holiday-calendar").with(platformAdmin("analytics.operating_params.manage"))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"holiday_name\":\"国庆节\",\"holiday_year\":2026,\"start_date\":\"2026-10-07\","
                                + "\"end_date\":\"2026-10-01\",\"idempotency_key\":\"" + key + "\"}"))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.detail_code").value("VALIDATION_FAILED"));
        assertThat(jdbcTemplate.queryForList("""
                SELECT business_type || '|' || business_id || '|' || permission_code || '|' || (metadata->>'error_code')
                  FROM audit_events WHERE event_name = 'analytics.holiday_calendar.update_failed' AND event_result = 'failure'
                   AND idempotency_key = ?""", String.class, key))
                .containsExactly("holiday_calendar|new|analytics.operating_params.manage|VALIDATION_FAILED");
    }

    private String userId(String tag) {
        return "usr_m737_" + tag + "_" + suffix;
    }

    /** 建一名账号、挂上给定角色，返回以其身份登录的会话（后台 Web 终端＋生产过滤器放入的 AccessActor 主体，四项与账号行一致）。 */
    private RequestPostProcessor account(String tag, String accountType, String organizationId, String merchantId,
                                         String... roleIds) {
        String userId = userId(tag);
        accessRepository.createUser(new AccessUser(userId, userId, accountType, organizationId, merchantId, "active", Instant.now()));
        for (String roleId : roleIds) {
            accessRepository.assignUserRole(userId, roleId);
        }
        AccessActor actor = new AccessActor(userId, userId, accountType, organizationId, merchantId, "active");
        return request -> {
            request.addHeader("X-Terminal-Type", "web");
            return authentication(new UsernamePasswordAuthenticationToken(actor, null,
                    List.of(new SimpleGrantedAuthority("ROLE_P0_STAFF")))).postProcessRequest(request);
        };
    }

    /** 归属项目 A、不带商户归属的员工。 */
    private RequestPostProcessor staffOfA(String tag, String... roleIds) {
        return account(tag, "staff", projectA, null, roleIds);
    }

    /** 平台管理员；入口权限码另给一个明确的角色。 */
    private RequestPostProcessor platformAdmin(String... codes) {
        return account("admin", "platform_admin", "org", null, plainRole("admin", codes));
    }

    /** 普通角色：两项勾选都没有。 */
    private String plainRole(String tag, String... codes) {
        return role(tag, false, List.of(), codes);
    }

    /** 勾了「可以查看全部项目」的角色。 */
    private String allProjectsRole(String tag, String... codes) {
        return role(tag, true, List.of(), codes);
    }

    /** 只逐个勾选了项目 B 的角色。 */
    private String tickedBRole(String tag, String... codes) {
        return role(tag, false, List.of(projectB), codes);
    }

    private String role(String tag, boolean viewAll, List<String> ticked, String... codes) {
        String roleId = "role_m737_" + tag + "_" + suffix;
        accessRepository.createRole(new RoleRecord(roleId, "M737 " + tag + " " + suffix, null, "project", "active", Instant.now(),
                List.of(codes), null, viewAll, ticked));
        return roleId;
    }

    // 空置铺位：没有生效合同的商铺。面积取极大值——铺位列表按面积降序、最多 200 行，不过滤的人（勾全部、平台管理员）也要看得到夹具行。
    private String vacantSpace(String tag, String projectId) {
        String id = "sp_m737_" + tag + "_" + suffix;
        jdbcTemplate.update("""
                INSERT INTO spaces (id, project_id, space_name, space_type, floor_no, area_square_meter, polygon_points,
                        status, created_at, updated_at)
                VALUES (?, ?, ?, 'shop', '1F', 90000000, '[]'::jsonb, 'active', now(), now())
                """, id, projectId, id);
        return id;
    }

    /** 车位（第十八批 DB 段 J438-06）：status 为 active，或 unavailable（人工标为不可租）。 */
    private String parkingSpace(String tag, String projectId, String status) {
        String id = "sp_m737_" + tag + "_" + suffix;
        jdbcTemplate.update("""
                INSERT INTO spaces (id, project_id, space_name, space_type, floor_no, area_square_meter, polygon_points,
                        status, created_at, updated_at)
                VALUES (?, ?, ?, 'parking', 'B1', 12, '[]'::jsonb, ?, now(), now())
                """, id, projectId, id, status);
        return id;
    }

    /** 员工登记车辆（V533）：账号直接写 access_users（userStatus 为账号状态），status 为登记状态。返回车辆编号。 */
    private String staffVehicle(String tag, String projectId, String status, String userStatus) {
        String user = "usr_m737_pv_" + tag + "_" + suffix;
        jdbcTemplate.update("INSERT INTO access_users (id, username, account_type, organization_id, status, created_at) "
                + "VALUES (?, ?, 'staff', ?, ?, now())", user, user, projectId, userStatus);
        String id = "psv_m737_" + tag + "_" + suffix;
        jdbcTemplate.update("INSERT INTO parking_staff_vehicles (id, project_id, user_id, plate_no, status, registered_by) "
                + "VALUES (?, ?, ?, ?, ?, 'm737')", id, projectId, user, "粤M" + tag.toUpperCase(), status);
        return id;
    }

    /** 某经营日一行 ETL 日快照（随测试事务回滚）。 */
    private void etl(LocalDate day, String metricKey, String domain, String segmentType, String segmentId, String value) {
        analyticsRepository.upsertMetricSnapshot(new AnalyticsRecords.MetricSnapshotKey(metricKey, domain, "daily", day, segmentType, segmentId),
                new java.math.BigDecimal(value), "etl_aggregate", Instant.now());
    }

    // 一笔逾期未清应收，返回欠费商户编号（欠费列表按商户汇总，每笔用各自的商户编号）。金额取极大值，理由同上（按未清金额降序、最多 200 行）。
    private String overdueReceivable(String tag, String projectId) {
        String id = "ar_m737_" + tag + "_" + suffix;
        String merchantId = "mch_m737_ar_" + tag + "_" + suffix;
        jdbcTemplate.update("""
                INSERT INTO ar_ap_items (id, item_no, direction, counterparty_id, amount_cent, paid_amount_cent,
                        unpaid_amount_cent, currency, due_date, status, created_at, updated_at, merchant_id, project_id)
                VALUES (?, ?, 'receivable', ?, 9000000000000, 0, 9000000000000, 'CNY', current_date - 10, 'open',
                        now(), now(), ?, ?)
                """, id, id, merchantId, merchantId, projectId);
        return merchantId;
    }

    /** 给定商户在给定项目、到期日为给定经营日的一笔合同租金应收（指标快照 revenue.contract_rent 按到期日当日确认）。 */
    private void contractRentDue(String tag, String merchantId, String projectId, long cent, LocalDate due) {
        String id = "ar_m737_due_" + tag + "_" + suffix;
        jdbcTemplate.update("""
                INSERT INTO ar_ap_items (id, item_no, direction, counterparty_id, source_type, source_id, amount_cent, paid_amount_cent,
                        unpaid_amount_cent, currency, due_date, accounting_period, status, created_at, updated_at, merchant_id, project_id)
                VALUES (?, ?, 'receivable', ?, 'contract_rent', ?, ?, 0, ?, 'CNY', ?, ?, 'pending_collection', now(), now(), ?, ?)
                """, id, id, merchantId, id, cent, cent, due, java.time.YearMonth.from(due).toString(), merchantId, projectId);
    }

    /** 某指标某经营日某段的日快照值，没有该行为 null。 */
    private java.math.BigDecimal snapshotValue(String metricKey, LocalDate day, String segmentType, String segmentId) {
        List<java.math.BigDecimal> values = jdbcTemplate.queryForList("""
                SELECT actual_value FROM analytics_business_metric_snapshots
                 WHERE metric_key = ? AND period_type = 'daily' AND business_date = ? AND segment_type = ? AND segment_id = ?
                """, java.math.BigDecimal.class, metricKey, day, segmentType, segmentId);
        return values.isEmpty() ? null : values.getFirst();
    }

    /** 给定商户在给定项目的一笔已逾期未收应收。 */
    private void overdueReceivableOf(String tag, String merchantId, String projectId, long cent) {
        String id = "ar_m737_" + tag + "_" + suffix;
        jdbcTemplate.update("""
                INSERT INTO ar_ap_items (id, item_no, direction, counterparty_id, amount_cent, paid_amount_cent,
                        unpaid_amount_cent, currency, due_date, status, created_at, updated_at, merchant_id, project_id)
                VALUES (?, ?, 'receivable', ?, ?, 0, ?, 'CNY', current_date - 10, 'open', now(), now(), ?, ?)
                """, id, id, merchantId, cent, cent, merchantId, projectId);
    }

    /** 一个商户（主项目可为空），带一行健康分、一行经营汇总。 */
    private String merchant(String tag, String projectId) {
        String id = "mch_m737_" + tag + "_" + suffix;
        jdbcTemplate.update("INSERT INTO merchants (id, merchant_name, merchant_type, status, created_at, updated_at, project_id) "
                + "VALUES (?, ?, 'catering', 'active', now(), now(), ?)", id, id, projectId);
        jdbcTemplate.update("""
                INSERT INTO analytics_merchant_health_scores (merchant_id, score, score_level, risk_count,
                        overdue_ar_amount_cents, last_reviewed_at, summary, created_at, updated_at)
                VALUES (?, 80, 'healthy', 0, 0, now(), 'M737', now(), now())
                """, id);
        jdbcTemplate.update("""
                INSERT INTO analytics_merchant_summaries (merchant_id, merchant_name, merchant_type, revenue_amount_cents,
                        order_count, risk_alert_count, settlement_status, business_date, created_at, updated_at)
                VALUES (?, ?, 'catering', 100, 1, 0, 'settled', current_date, now(), now())
                """, id, id);
        return id;
    }

    /** 2099-12-31 的一行指标快照（指标键带随机后缀，不与库里的行撞唯一键），返回快照编号。 */
    private String snapshot(String tag, String segmentType, String segmentId) {
        String id = "snap_m737_" + tag + "_" + suffix;
        jdbcTemplate.update("""
                INSERT INTO analytics_business_metric_snapshots (snapshot_id, metric_key, domain, period_type, business_date,
                        segment_type, segment_id, actual_value, trend_direction, projection_method, created_at)
                VALUES (?, ?, 'analytics', 'daily', DATE '2099-12-31', ?, ?, 1, 'flat', 'etl_aggregate', now())
                """, id, "m737_" + suffix, segmentType, segmentId);
        return id;
    }

    // ── 取数 ─────────────────────────────────────────────────────────────────────────────────────

    /** 以给定身份 GET（须 200），取出该 JSON 路径下属于本次夹具的编号（都以随机后缀结尾）；共享库里别的行不看。 */
    private List<String> mine(RequestPostProcessor session, String url, String path) throws Exception {
        List<String> ids = JsonPath.read(mockMvc.perform(get(url).with(session))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8), path);
        return ids.stream().filter(id -> id != null && id.endsWith(suffix)).toList();
    }

    private List<String> vacantSpaces(RequestPostProcessor session) throws Exception {
        return mine(session, "/api/v1/analytics/occupancy/vacant-spaces", "$.data.items[*].space_id");
    }

    /** 车位出租明细里本次夹具的车位「编号=所绑合同」（空置写 null）。 */
    private List<String> parkingRentalSpaces(RequestPostProcessor session) throws Exception {
        List<Map<String, Object>> rows = JsonPath.read(mockMvc.perform(get("/api/v1/analytics/occupancy/parking-rental").with(session))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8), "$.data.spaces[*]");
        return rows.stream().filter(r -> r.get("space_id") != null && r.get("space_id").toString().endsWith(suffix))
                .map(r -> r.get("space_id") + "=" + r.get("contract_id")).toList();
    }

    private List<String> parkingRentalVehicles(RequestPostProcessor session) throws Exception {
        return mine(session, "/api/v1/analytics/occupancy/parking-rental", "$.data.staff_vehicles[*].vehicle_id");
    }

    /** 集团总览各行编号（全平台合计行为 platform），只看本次夹具的项目与全平台合计行。 */
    private List<String> groupOverviewRows(RequestPostProcessor session, String url) throws Exception {
        String body = mockMvc.perform(get(url).with(session))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        return values(body, "$.data.projects[*].project_id").stream()
                .filter(id -> id.equals("platform") || id.endsWith(suffix)).toList();
    }

    /** JSON 路径下各值的字符串形式（null 写作 "null"）。 */
    private static List<String> values(String body, String path) {
        List<Object> raw = JsonPath.read(body, path);
        return raw.stream().map(String::valueOf).toList();
    }

    private List<String> debtors(RequestPostProcessor session) throws Exception {
        return mine(session, "/api/v1/analytics/finance-receivables/debtors", "$.data.items[*].merchant_id");
    }

    /** 欠费商户明细各行的「商户|项目|未清金额」，只看本次夹具的商户。 */
    private List<String> debtorRows(RequestPostProcessor session) throws Exception {
        List<Map<String, Object>> rows = JsonPath.read(mockMvc.perform(get("/api/v1/analytics/finance-receivables/debtors").with(session))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8), "$.data.items[*]");
        return rows.stream().filter(r -> r.get("merchant_id") != null && r.get("merchant_id").toString().endsWith(suffix))
                .map(r -> r.get("merchant_id") + "|" + r.get("project_id") + "|" + r.get("outstanding_cent")).toList();
    }

    private List<String> headcount(RequestPostProcessor session) throws Exception {
        return mine(session, headcountUrl, "$.data.rows[*].id");
    }

    private List<String> merchantHealth(RequestPostProcessor session) throws Exception {
        return mine(session, "/api/v1/analytics/merchant-health", "$.data.items[*].merchant_id");
    }

    private List<String> merchantSummaries(RequestPostProcessor session) throws Exception {
        return mine(session, "/api/v1/analytics/merchants", "$.data.items[*].merchant_id");
    }

    /** 指标快照列表里给定商户的 revenue.contract_rent 各段「段型:段编号」（段编号以该商户编号起头）。 */
    private List<String> rentSnapshotSegments(RequestPostProcessor session, String merchantId) throws Exception {
        List<Map<String, Object>> rows = JsonPath.read(mockMvc.perform(get("/api/v1/analytics/business-metric-snapshots").with(session))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8), "$.data.items[*]");
        return rows.stream().filter(r -> "revenue.contract_rent".equals(r.get("metric_key")) && r.get("segment_id") != null
                        && r.get("segment_id").toString().startsWith(merchantId))
                .map(r -> r.get("segment_type") + ":" + r.get("segment_id")).toList();
    }

    private List<String> snapshots(RequestPostProcessor session) throws Exception {
        return mine(session, "/api/v1/analytics/business-metric-snapshots", "$.data.items[*].snapshot_id");
    }

    private org.springframework.test.web.servlet.ResultActions createReviewLock(RequestPostProcessor session, String body) throws Exception {
        return mockMvc.perform(post("/api/v1/analytics/review-locks").with(session)
                .contentType(MediaType.APPLICATION_JSON).content(body));
    }

    private String reviewLockProject(String key) {
        return jdbcTemplate.queryForObject("SELECT project_id FROM business_review_locks WHERE idempotency_key = ?", String.class, key);
    }

    private int reviewLockCount(String key) {
        Integer n = jdbcTemplate.queryForObject("SELECT COUNT(*) FROM business_review_locks WHERE idempotency_key = ?", Integer.class, key);
        return n == null ? 0 : n;
    }

    private static String reviewLockBody(String key) {
        return """
                {"idempotency_key": "%s", "domain": "all", "operator_note": "月度复盘", "metric_count": 3}
                """.formatted(key);
    }

    /** 归属 A 的账号，只经「员工单独授予」持有 analytics.review.lock（不挂角色）。 */
    private RequestPostProcessor grantedReviewLock(String tag, String accountType, String merchantId) {
        RequestPostProcessor session = account(tag, accountType, projectA, merchantId);
        accessRepository.saveUserPermissionOverrides(userId(tag), List.of("analytics.review.lock"), AccessRepository.Effect.GRANT,
                "M737-F10", userId("owner"));
        return session;
    }

    /** 复盘锁列表与新建都 403 PLATFORM_SCOPE_REQUIRED、原提示，不建锁。 */
    private void assertReviewLocksDenied(String tag, RequestPostProcessor session, String message) throws Exception {
        mockMvc.perform(get("/api/v1/analytics/review-locks").with(session))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.detail_code").value("PLATFORM_SCOPE_REQUIRED"))
                .andExpect(jsonPath("$.message").value(message));
        String key = "m737-lock-" + tag + "-" + suffix;
        createReviewLock(session, reviewLockBody(key))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.detail_code").value("PLATFORM_SCOPE_REQUIRED"))
                .andExpect(jsonPath("$.message").value(message));
        assertThat(reviewLockCount(key)).isZero();
    }

    private List<String> overdueMerchantWorkOrders(RequestPostProcessor session) throws Exception {
        return mine(session, "/api/v1/analytics/work-order-sla/overdue-orders?source=merchant", "$.data.items[*].work_order_id");
    }

    private List<String> rentToSalesMerchants(RequestPostProcessor session) throws Exception {
        return mine(session, "/api/v1/analytics/rent-to-sales?month=2098-07", "$.data.by_merchant[*].key");
    }

    /** 租售比某一档各行的「编号|项目|租金」，只看本次夹具的项目（项目编号以随机后缀结尾）。 */
    private List<String> rentToSalesRows(RequestPostProcessor session, String tier) throws Exception {
        List<Map<String, Object>> rows = JsonPath.read(mockMvc.perform(get("/api/v1/analytics/rent-to-sales?month=2098-07").with(session))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8), "$.data." + tier + "[*]");
        return rows.stream().filter(r -> r.get("project_id") != null && r.get("project_id").toString().endsWith(suffix))
                .map(r -> r.get("key") + "|" + r.get("project_id") + "|" + r.get("rent_cent")).toList();
    }

    private long platformRentCent(RequestPostProcessor session) throws Exception {
        Number cent = JsonPath.read(mockMvc.perform(get("/api/v1/analytics/rent-to-sales?month=2098-07").with(session))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8), "$.data.platform.rent_cent");
        return cent.longValue();
    }
}
