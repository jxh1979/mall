package com.complex.platform.access.staff;

// 文件版本：V0.02

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.complex.platform.customer.PointsSettlementCenter;
import com.complex.platform.customer.TicketRewardConfig;
import com.complex.platform.support.WebLoginFixture;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.request.RequestPostProcessor;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * 第十八批 DT 段第 721 条 721-R1、721-R2（BSM:1464「商户员工由商户代该员工提交注册申请，经对应域公司批准后账号生效——城市项目公司、娱乐平台公司或游乐公司，
 * 按该商户所属经营域确定」；BSM:1501 员工所属经营主体发薪；ENUM:195 业态定经营域与主管公司；ENUM:32「城市项目公司不负责上述票务产品的定价、售票或收款」；
 * PGM:419 单一经营域归该域主管公司；PGM:659 按项目隔离；规矩 65 域公司只读看本域商户全部员工；规矩 66 业态积分获取率由全国积分结算中心审批；
 * JDT-23、JDT-28、JDT-29、JDT-30）。
 *
 * <p>prod 档：账号走真实网页登录（WebLoginFixture），请求按前端蛇形键经真实接口与真实授权链。甲、乙两个综合体，娱乐平台公司（酒吧）、游乐公司、传媒公司按收入归属，
 * 甲城市项目公司按主体关联，「其他」商户按档案主管公司；非自营商户的运营主体都是对方公司。主体、商户、绑定、票种为夹具直插；预期被拒的请求放进保存点
 * （被拒即回滚到请求前，同生产整笔回滚），夹具随测试事务回滚。全国积分参数按当前时刻生效（「当时生效」本身取当前时刻），其余时间写死。</p>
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
class MerchantDomainCompanyProdHttpTests {

    @DynamicPropertySource
    static void masterPublicKey(DynamicPropertyRegistry registry) {
        WebLoginFixture.masterPublicKey(registry);
    }

    @Autowired private MockMvc mockMvc;
    @Autowired private ObjectMapper json;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private PlatformTransactionManager transactions;
    @Autowired private PointsSettlementCenter centers;

    private final String s = String.valueOf(System.nanoTime());
    private final String jia = "prj_mdc_j_" + s;
    private final String yi = "prj_mdc_y_" + s;
    private final String ent = "be_mdc_p_" + s;           // 娱乐平台公司（酒吧域，甲乙两地收入归属）
    private final String amu = "be_mdc_g_" + s;           // 游乐公司
    private final String media = "be_mdc_m_" + s;         // 传媒公司
    private final String city = "be_mdc_c_" + s;          // 甲综合体城市项目公司
    private final String sup = "be_mdc_s_" + s;           // 「其他」商户档案上的主管公司
    private final String counterparty = "be_mdc_x_" + s;  // 对方公司：非自营商户的运营主体＝员工所属公司（发薪主体）
    private final Instant future = Instant.parse("2098-03-01T00:00:00Z").plus(Math.floorMod(s.hashCode(), 400_000), ChronoUnit.MINUTES);
    private WebLoginFixture web;
    private int seq;

    @BeforeEach
    void seed() {
        for (String project : List.of(jia, yi)) {
            jdbc.update("INSERT INTO projects (id, venue_type, name, status, created_at, updated_at) VALUES (?, 'complex', ?, 'active', now(), now())",
                    project, "域公司口径综合体" + project.substring(8));
        }
        entity(ent, "management_company", "域公司口径娱乐平台公司");
        entity(amu, "management_company", "域公司口径游乐公司");
        entity(media, "management_company", "域公司口径传媒公司");
        entity(city, "project_company", "域公司口径城市项目公司");
        entity(sup, "management_company", "域公司口径主管公司");
        entity(counterparty, "management_company", "域公司口径对方公司");
        for (String company : List.of(ent, amu, media, city, sup, counterparty)) {
            link(company, jia);
        }
        link(ent, yi);
        link(counterparty, yi);
        attribution(jia, "all_pass_ticket", ent);
        attribution(jia, "amusement_ticket", amu);
        attribution(jia, "performance_ticket", media);
        attribution(yi, "all_pass_ticket", ent);
        web = new WebLoginFixture(mockMvc, jdbc);
    }

    /**
     * 721-R1＋规矩 65：甲综合体五类非自营商户（联营酒吧、联营游乐、联营演出、租赁餐厅、租赁「其他」）替员工提交注册，员工所属公司（发薪主体）照旧是运营主体（对方公司）；
     * 各业态域公司的人事在员工列表里只读看到本域那一位（城市项目公司看餐厅、档案主管公司看「其他」），能批，批完照旧只读看得到；存档、改销售岗、改员工状态 403；
     * 别的域公司批不了。自营酒吧照旧走本人注册 400。改前域公司人事列表里没有这些单：第一处列表断言红。
     */
    @Test
    void merchantRegistrationReviewedByFormatDomainCompanyAndVisibleReadOnly() throws Exception {
        Map<String, String> merchants = new LinkedHashMap<>();
        merchants.put(ent, merchant("b", "bar", "joint_operation", jia, null));
        merchants.put(amu, merchant("am", "amusement", "joint_operation", jia, null));
        merchants.put(media, merchant("md", "media", "joint_operation", jia, null));
        merchants.put(city, merchant("r", "catering", "lease", jia, null));
        merchants.put(sup, merchant("o", "other", "lease", jia, sup));
        Map<String, String> registrations = new LinkedHashMap<>();
        for (Map.Entry<String, String> entry : merchants.entrySet()) {
            registrations.put(entry.getKey(), id(submit(entry.getValue(), jia).andExpect(status().isOk())));
        }
        for (String registration : registrations.values()) {
            assertThat(jdbc.queryForMap("SELECT company_id, registration_source, registration_status FROM staff_profiles WHERE id = ?", registration))
                    .as("员工所属公司（发薪主体）照旧是运营主体").containsEntry("company_id", counterparty)
                    .containsEntry("registration_source", "merchant_submitted").containsEntry("registration_status", "submitted");
        }
        Map<String, RequestPostProcessor> hr = new LinkedHashMap<>();
        for (String company : merchants.keySet()) {
            hr.put(company, hr("hr" + hr.size(), company, jia));
        }

        for (String company : merchants.keySet()) {
            // 改前红：域公司人事列表里没有本域商户代交的注册
            assertThat(visible(hr.get(company), registrations.values())).as("域公司 %s 只读看到本域那一位", company)
                    .containsExactly(Map.entry(registrations.get(company), true));
        }
        error(isolated(() -> review(hr.get(city), registrations.get(ent))), 403, "CROSS_ORG_FORBIDDEN");
        for (String company : merchants.keySet()) {
            review(hr.get(company), registrations.get(company)).andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.registration_status").value("approved"));
            assertThat(jdbc.queryForObject("SELECT company_id FROM staff_profiles WHERE id = ?", String.class, registrations.get(company)))
                    .isEqualTo(counterparty);
        }

        String barStaff = registrations.get(ent);
        RequestPostProcessor entHr = hr.get(ent);
        assertThat(visible(entHr, registrations.values())).as("批完照旧只读看得到").containsExactly(Map.entry(barStaff, true));
        error(isolated(() -> send(entHr, post("/api/v1/staff/profiles/" + barStaff + "/archive"), Map.of("reason", "域公司试存档"))),
                403, "CROSS_ORG_FORBIDDEN");
        error(isolated(() -> send(entHr, post("/api/v1/staff/profiles/" + barStaff + "/sales-position"),
                Map.of("sales_position", true, "reason", "域公司试改销售岗"))), 403, "CROSS_ORG_FORBIDDEN");
        error(isolated(() -> send(entHr, post("/api/v1/staff/profiles/" + barStaff + "/employment-status"),
                Map.of("idempotency_key", key("es"), "employment_status", "employed", "reason", "域公司试改员工状态"))), 403, "CROSS_ORG_FORBIDDEN");

        String selfBar = merchant("sb", "bar", "self_operated", jia, null);
        error(isolated(() -> submit(selfBar, jia)), 400, "COMPANY_SELF_REGISTRATION_REQUIRED");
    }

    /**
     * JDT-29（PGM:659「所有业务数据默认按项目隔离」）：乙综合体联营酒吧代交的注册，娱乐平台公司在甲综合体的人事列表里看不到、批不了；
     * 娱乐平台公司在乙综合体的人事只读看得到并能批。改前乙的人事也看不到：对照断言红。
     */
    @Test
    void domainCompanyReachStopsAtReachableProjects() throws Exception {
        String registration = id(submit(merchant("by", "bar", "joint_operation", yi, null), yi).andExpect(status().isOk()));
        RequestPostProcessor jiaHr = hr("pj", ent, jia);
        RequestPostProcessor yiHr = hr("py", ent, yi);

        assertThat(visible(jiaHr, List.of(registration))).isEmpty();
        error(isolated(() -> review(jiaHr, registration)), 403, "CROSS_ORG_FORBIDDEN");
        assertThat(visible(yiHr, List.of(registration))).containsExactly(Map.entry(registration, true));
        review(yiHr, registration).andExpect(status().isOk()).andExpect(jsonPath("$.data.registration_status").value("approved"));
    }

    /** JDT-28（规矩 12；ENUM:195「选“其他”的商户，必须在商户档案里指定一家主管公司」）：档案没有主管公司的「其他」商户替员工提交注册 409、不落注册单。改前 200：状态断言红。 */
    @Test
    void otherFormatWithoutSupervisingCompanyRejectedAtSubmit() throws Exception {
        String other = merchant("on", "other", "lease", jia, null);
        isolated(() -> submit(other, jia)).andExpect(status().isConflict())
                .andExpect(jsonPath("$.detail_code").value("MERCHANT_SUPERVISING_COMPANY_MISSING"))
                .andExpect(jsonPath("$.message", containsString("须先在商户档案指定主管公司")));
        assertThat(jdbc.queryForObject("SELECT count(*) FROM staff_profiles WHERE merchant_id = ?", Integer.class, other)).isZero();
    }

    /**
     * 规矩 66（取代 DEC-R8-93「由对应域主管公司审批」半句）：业态积分获取率的最终审批人须属于当时生效的全国积分参数里的积分发行费收款主体（全国积分结算中心）：
     * 中心的人 200；娱乐平台公司、城市项目公司的人 400。改前只认该业态在营商户运营主体中的域主管公司，中心的人 400：第一处断言红。
     */
    @Test
    void merchantPointsRateApprovedByNationalPointsCenter() throws Exception {
        String center = "be_mdc_n_" + s;
        entity(center, "management_company", "域公司口径全国积分结算中心");
        national(center);
        assertThat(centers.entityId(Instant.now())).as("夹具的全国积分参数是当时生效的那一版").isEqualTo(center);
        String centerApprover = approver("n", center);
        RequestPostProcessor submitter = submitter("n", centerApprover);

        rewardConfig(submitter, merchantPoints(centerApprover)).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value("pending_review"));
        for (String domain : List.of(ent, city)) {
            String domainApprover = approver("d" + domain.charAt(7), domain);
            rejected(isolated(() -> rewardConfig(submitter, merchantPoints(domainApprover))), "全国积分结算中心");
        }
    }

    /**
     * 721-R2（PGM:419、ENUM:195、JDT-26）＋JDT-30（ENUM:32）：只含租赁餐厅权益的公司票，域主管公司是城市项目公司——城市项目公司的人可作最终审批人，
     * 对方公司（运营主体）的人不行；酒吧＋餐厅的公司票，销售方填娱乐平台公司过了销售方这一关（停在缺合同凭证），填城市项目公司 400（城市项目公司不售票）。
     * 改前域主管公司按运营主体取＝对方公司，城市项目公司的人 400：第一处断言红。
     */
    @Test
    void ticketDomainCompaniesFollowMerchantFormat() throws Exception {
        String restaurant = merchant("tr", "catering", "lease", jia, null);
        String bar = merchant("tb", "bar", "joint_operation", jia, null);
        String diningTicket = ticket("t1", restaurant);
        String comboTicket = ticket("t2", bar, restaurant);
        String cityApprover = approver("c", city);
        String counterpartyApprover = approver("x", counterparty);
        RequestPostProcessor submitter = submitter("c", cityApprover);

        rewardConfig(submitter, ticketPoints(jia, diningTicket, cityApprover)).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value("pending_review"));
        rejected(isolated(() -> rewardConfig(submitter, ticketPoints(jia, diningTicket, counterpartyApprover))), "本票种对应的域主管公司");
        rejected(isolated(() -> rewardConfig(submitter, salesContract(comboTicket, ent, cityApprover))), "须上传对应销售合同凭证");
        rejected(isolated(() -> rewardConfig(submitter, salesContract(comboTicket, city, cityApprover))), "城市项目公司");
    }

    /**
     * JDT-26（PGM:419 单一经营域归该域主管公司、跨域才交平台；18DT 控制席判定第 5 点「单一域由该域主管公司批、跨域照旧交顶层平台」）：两家联营酒吧（运营主体分别是
     * 对方公司甲、乙）拼成的公司票按酒吧域由娱乐平台公司的人批——200、待审；酒吧＋餐厅的公司票跨两个域，城市项目公司的人批不了——400「全国或跨域奖励须由顶层平台
     * 主管审批」。现码已对，变异验证：去掉域主管公司的去重时两家酒吧算成两个域，第一处断言红。
     */
    @Test
    void singleDomainTicketApprovedByDomainCompanyCrossDomainByTopPlatform() throws Exception {
        String counterpartyYi = "be_mdc_x2_" + s;
        entity(counterpartyYi, "management_company", "域公司口径对方公司乙");
        link(counterpartyYi, jia);
        String barJia = merchant("tj", "bar", "joint_operation", jia, null);
        String barYi = merchant("tk", "bar", "joint_operation", jia, null);
        jdbc.update("UPDATE merchants SET business_entity_id = ? WHERE id = ?", counterpartyYi, barYi);
        jdbc.update("UPDATE business_entity_bindings SET target_entity_id = ?, operation_entity_id = ?, contract_entity_id = ?, settlement_entity_id = ?"
                + " WHERE merchant_id = ?", counterpartyYi, counterpartyYi, counterpartyYi, counterpartyYi, barYi);
        String restaurant = merchant("tc", "catering", "lease", jia, null);
        String barsTicket = ticket("t3", barJia, barYi);
        String comboTicket = ticket("t4", barJia, restaurant);
        String entApprover = approver("e", ent);
        String cityApprover = approver("c", city);
        RequestPostProcessor submitter = submitter("e", entApprover);

        rewardConfig(submitter, ticketPoints(jia, barsTicket, entApprover)).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value("pending_review"));
        rejected(isolated(() -> rewardConfig(submitter, ticketPoints(jia, comboTicket, cityApprover))), "全国或跨域奖励须由顶层平台主管审批");
    }

    /**
     * 规矩 65 只读只针对「本域商户」的员工；BSM:1464（自营商户视同公司自有，其员工按公司自有员工路径办理）；18DT 控制席判定第 2 点「这些写口照旧只认原有可触及范围」：
     * 娱乐平台公司人事本人项目里，所属公司是娱乐平台公司、挂在自营酒吧（酒吧域公司也是娱乐平台公司）的已批准员工，列表里 read_only＝false，存档 200。
     * 现码已对，变异验证：域公司只读那一路改成覆盖（put）时本公司员工被降成只读，第一处断言红。
     */
    @Test
    void ownCompanyStaffAtSelfOperatedBarStaysWritable() throws Exception {
        RequestPostProcessor entHr = hr("po", ent, jia);
        String selfBar = merchant("so", "bar", "self_operated", jia, null);
        String own = "stf_mdc_own_" + s;
        jdbc.update("INSERT INTO staff_profiles (id, project_id, merchant_id, user_id, name, company_id, registration_source, registration_status, status,"
                + " employment_status, created_at, updated_at) VALUES (?, ?, ?, NULL, ?, ?, 'company_self', 'approved', 'active', 'employed', now(), now())",
                own, jia, selfBar, "域公司口径自营酒吧员工" + s, ent);

        assertThat(visible(entHr, List.of(own))).as("本公司员工可办理，不因酒吧域公司也是本公司而降成只读").containsExactly(Map.entry(own, false));
        send(entHr, post("/api/v1/staff/profiles/" + own + "/archive"), Map.of("reason", "本公司员工离职存档")).andExpect(status().isOk());
    }

    /**
     * JDT-23（PGM:659「一个商户要在别的项目经营的，由能管理商户档案的人在商户档案里加经营项目，要经过审批才生效」；城市项目公司一个综合体一家）：
     * 主项目在甲、经审批在乙经营的租赁餐厅替乙的员工提交注册，域公司按注册单所填项目（乙）解析——乙的城市项目公司人事只读看得到、能批；
     * 甲的城市项目公司人事看不到、批不了。改前按商户主项目解析成甲的城市项目公司：乙的人事列表断言红。
     */
    @Test
    void crossProjectMerchantRegistrationReviewedByRegisteredProjectCityCompany() throws Exception {
        String cityYi = cityOfYi();
        String restaurant = merchant("ry", "catering", "lease", jia, null);
        operatesIn(restaurant, yi);
        String registration = id(submit(restaurant, yi).andExpect(status().isOk()));
        RequestPostProcessor yiCityHr = hr("cy", cityYi, yi);
        RequestPostProcessor jiaCityHr = hr("cj", city, jia);

        // 改前红：域公司按主项目解析成甲的城市项目公司，乙的人事列表里没有这一单
        assertThat(visible(yiCityHr, List.of(registration))).as("乙城市项目公司只读看得到").containsExactly(Map.entry(registration, true));
        assertThat(visible(jiaCityHr, List.of(registration))).as("甲城市项目公司看不到").isEmpty();
        error(isolated(() -> review(jiaCityHr, registration)), 403, "CROSS_ORG_FORBIDDEN");
        review(yiCityHr, registration).andExpect(status().isOk()).andExpect(jsonPath("$.data.registration_status").value("approved"));
        assertThat(jdbc.queryForObject("SELECT company_id FROM staff_profiles WHERE id = ?", String.class, registration)).isEqualTo(counterparty);
    }

    /**
     * JDT-23：乙综合体的公司票含这家餐厅（主项目在甲、经审批在乙经营）的权益，域主管公司按票种所在综合体（乙）解析为乙的城市项目公司——
     * 乙城市项目公司的人可作最终审批人，甲城市项目公司的人不行。改前按主项目解析成甲的城市项目公司、未关联乙即拦：第一处断言红。
     */
    @Test
    void crossProjectMerchantTicketDomainCompanyFollowsTicketProject() throws Exception {
        String cityYi = cityOfYi();
        String restaurant = merchant("ty", "catering", "lease", jia, null);
        operatesIn(restaurant, yi);
        String diningTicket = ticket("ty", restaurant);
        String yiApprover = approver("cy", cityYi);
        String jiaApprover = approver("cj", city);
        RequestPostProcessor submitter = submitter("cy", yiApprover);

        rewardConfig(submitter, ticketPoints(yi, diningTicket, yiApprover)).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value("pending_review"));
        rejected(isolated(() -> rewardConfig(submitter, ticketPoints(yi, diningTicket, jiaApprover))), "本票种对应的域主管公司");
    }

    // ---------- 夹具 ----------

    private void entity(String id, String role, String name) {
        jdbc.update("INSERT INTO business_entities (id, entity_name, entity_role, status, created_at, updated_at) VALUES (?, ?, ?, 'active', now(), now())",
                id, name + s, role);
    }

    private void link(String entity, String project) {
        jdbc.update("INSERT INTO business_entity_projects (business_entity_id, project_id) VALUES (?, ?)", entity, project);
    }

    private void attribution(String project, String stream, String entity) {
        jdbc.update("INSERT INTO revenue_stream_attribution (id, project_id, revenue_stream, management_entity_id, beneficiary_kind, status, updated_by,"
                + " updated_at) VALUES (?, ?, ?, ?, 'entity', 'active', 'fixture-mdc', now())", "rsa_" + stream.substring(0, 3) + "_" + project, project, stream,
                entity);
    }

    /** 商户（主项目＝所给综合体）。非自营的档案主体与生效绑定的运营主体都是对方公司；自营的档案主体是娱乐平台公司。 */
    private String merchant(String tag, String type, String cooperation, String project, String supervising) {
        String id = "mch_mdc_" + tag + "_" + s;
        boolean self = "self_operated".equals(cooperation);
        jdbc.update("INSERT INTO merchants (id, merchant_name, merchant_type, cooperation_form, business_entity_id, project_id, supervising_company_id,"
                        + " supervising_company_reason, status, created_at, updated_at) VALUES (?, ?, ?, ?, ?, ?, ?, ?, 'active', now(), now())",
                id, "域公司口径商户" + (++seq) + s, type, cooperation, self ? ent : counterparty, project, supervising, supervising == null ? null : "域公司口径指定主管公司");
        if (!self) {
            jdbc.update("INSERT INTO business_entity_bindings (id, source_entity_type, source_entity_id, target_entity_type, target_entity_id, binding_type,"
                    + " status, created_at, merchant_id, operation_entity_id, contract_entity_id, settlement_entity_id, effective_from, updated_at)"
                    + " VALUES (gen_random_uuid(), 'merchant', ?, 'business_entity', ?, 'four_party', 'active', now(), ?, ?, ?, ?, ?, now())",
                    id, counterparty, id, counterparty, counterparty, counterparty, LocalDate.of(2026, 1, 1));
        }
        return id;
    }

    /** 某公司在某综合体的人事：账号归属该综合体，所属公司取已批准的员工档案（档案自己不挂商户）。 */
    private RequestPostProcessor hr(String tag, String company, String project) throws Exception {
        String user = "usr_mdc_" + tag + "_" + s;
        RequestPostProcessor session = web.staff(user, "staff", project, null, "staff.profile.view", "staff.profile.review", "staff.profile.submit");
        jdbc.update("INSERT INTO staff_profiles (id, project_id, merchant_id, user_id, name, company_id, registration_status, status, employment_status,"
                + " created_at, updated_at) VALUES (?, ?, NULL, ?, ?, ?, 'approved', 'active', 'employed', now(), now())",
                "stf_mdc_" + tag + "_" + s, project, user, "域公司口径人事" + (++seq) + s, company);
        return session;
    }

    /** 积分配置最终审批人：账号归属该公司，有审批职级与审批权限。 */
    private String approver(String tag, String company) throws Exception {
        String user = "usr_mdc_ap_" + tag + "_" + s;
        web.staff(user, "staff", company, null, "ticket.reward.config.manage", "ticket.reward.config.view", "ticket.reward.rule.approve",
                "governance.supervisor_review.approve");
        jdbc.update("INSERT INTO staff_level_assignments (user_id, staff_level_id, organization_id, assigned_by, assigned_at)"
                + " VALUES (?, 'lvl_m1_lower', ?, 'fixture-hr-approved', now())", user, company);
        return user;
    }

    /** 积分配置提交人（平台侧，全国范围），直属上级＝该最终审批人。 */
    private RequestPostProcessor submitter(String tag, String superior) throws Exception {
        String user = "usr_mdc_sub_" + tag + "_" + s;
        RequestPostProcessor session = web.staff(user, "platform_admin", null, null, "ticket.reward.config.manage", "ticket.reward.config.view");
        jdbc.update("INSERT INTO org_hierarchy (user_id, superior_id) VALUES (?, ?)", user, superior);
        return session;
    }

    /** 当时生效的全国积分参数（积分发行费收款主体＝全国积分结算中心）。 */
    private void national(String receiver) throws Exception {
        Instant at = Instant.now().minusSeconds(1).truncatedTo(ChronoUnit.MICROS);
        jdbc.update("INSERT INTO ticket_reward_config_versions (id, kind, version, payload, effective_at, published_at, status, created_by, created_at, approved_at)"
                        + " VALUES (?, 'national', ?, ?::jsonb, ?, ?, 'approved', 'fixture-mdc', ?, ?)",
                "trc_mdc_" + s, "V" + s.substring(s.length() - 9) + ".01",
                json.writeValueAsString(new TicketRewardConfig.Values(null, null, null, 24, 1, 720, new BigDecimal("0.01"), new BigDecimal("0.001"),
                        new BigDecimal("100"), receiver, null, null, null, List.of())),
                Timestamp.from(at), Timestamp.from(at.minusSeconds(60)), Timestamp.from(at.minusSeconds(120)), Timestamp.from(at.minusSeconds(60)));
    }

    /** 乙综合体自己的城市项目公司（一个综合体只有一家）。 */
    private String cityOfYi() {
        String id = "be_mdc_cy_" + s;
        entity(id, "project_company", "域公司口径乙城市项目公司");
        link(id, yi);
        return id;
    }

    /** 商户经审批在主项目以外经营的项目（merchant_projects 只放已生效的追加项目）。 */
    private void operatesIn(String merchant, String project) {
        jdbc.update("INSERT INTO merchant_projects (merchant_id, project_id) VALUES (?, ?)", merchant, project);
    }

    /** 公司票（不挂酒吧），逐个商户挂一条权益模板。 */
    private String ticket(String tag, String... merchants) {
        String id = "tt_mdc_" + tag + "_" + s;
        jdbc.update("INSERT INTO ticket_types (id, ticket_name, base_calendar_price_mode, status, created_at, updated_at) VALUES (?, ?, 'fixed', 'active', now(), now())",
                id, "域公司口径公司票" + tag + s);
        for (String merchant : merchants) {
            String template = "et_" + tag + "_" + merchant;
            jdbc.update("INSERT INTO entitlement_templates (id, name, entitlement_type, default_total_times, default_value_cent, status, merchant_id,"
                    + " entitlement_kind, consumption_window, created_at, updated_at) VALUES (?, ?, 'ticket', 1, 100, 'active', ?, 'virtual', 'per_use', now(), now())",
                    template, "域公司口径权益" + (++seq) + s, merchant);
            jdbc.update("INSERT INTO ticket_type_entitlements (id, ticket_type_id, entitlement_template_id, quantity, total_times, num_people,"
                    + " value_amount_cent, component_price_cent, created_at, updated_at) VALUES (?, ?, ?, 1, 1, 1, 100, 0, now(), now())",
                    "tte_" + tag + "_" + merchant, id, template);
        }
        return id;
    }

    // ---------- 请求 ----------

    /** 商户账号（归属该综合体、带商户）替员工提交注册。 */
    private ResultActions submit(String merchant, String project) throws Exception {
        RequestPostProcessor shop = web.staff("usr_" + merchant, "staff", project, merchant, "staff.profile.submit");
        return send(shop, post("/api/v1/staff/registrations"),
                Map.of("idempotency_key", key("reg"), "project_id", project, "merchant_id", merchant, "name", "域公司口径新员工", "phone", StaffTestActors.phone()));
    }

    private ResultActions review(RequestPostProcessor who, String registration) throws Exception {
        return send(who, post("/api/v1/staff/registrations/" + registration + "/review"),
                Map.of("idempotency_key", key("rev"), "decision", "approve", "initial_password", "mdc-probe-initial-pass"));
    }

    /** 员工列表里属于给定注册单的行：编号 → 只读标记。 */
    private List<Map.Entry<String, Boolean>> visible(RequestPostProcessor who, Collection<String> ids) throws Exception {
        JsonNode items = json.readTree(mockMvc.perform(get("/api/v1/staff/profiles").with(who)).andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8)).at("/data/items");
        List<Map.Entry<String, Boolean>> rows = new ArrayList<>();
        for (JsonNode item : items) {
            if (ids.contains(item.path("id").asText())) {
                rows.add(Map.entry(item.path("id").asText(), item.path("read_only").asBoolean()));
            }
        }
        return rows;
    }

    private Map<String, Object> merchantPoints(String approver) {
        return rewardBody("merchant_points", null, null, Map.of("fixed_value", 1000, "minimum_value", 1, "maximum_value", 100000), approver, "bar");
    }

    private Map<String, Object> ticketPoints(String project, String ticket, String approver) {
        return rewardBody("points", project, ticket, Map.of("fixed_value", 10, "minimum_value", 1, "maximum_value", 100), approver, null);
    }

    private Map<String, Object> salesContract(String ticket, String seller, String approver) {
        return rewardBody("sales_contract", jia, ticket, Map.of("seller_entity_id", seller, "contract_number", "MDC-" + s, "attachment_ids", List.of()),
                approver, null);
    }

    private Map<String, Object> rewardBody(String kind, String project, String ticket, Map<String, Object> values, String approver, String format) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("idempotency_key", key("trc"));
        body.put("kind", kind);
        body.put("project_id", project);
        body.put("ticket_type_id", ticket);
        body.put("business_format", format);
        body.put("values", values);
        body.put("effective_at", future.toString());
        body.put("reason", "域公司口径积分配置");
        body.put("final_approver_id", approver);
        body.put("parallel_lines", List.of());
        return body;
    }

    private ResultActions rewardConfig(RequestPostProcessor who, Map<String, Object> body) throws Exception {
        return send(who, post("/api/v1/loyalty/ticket-reward-configs"), body);
    }

    private ResultActions send(RequestPostProcessor who, MockHttpServletRequestBuilder request, Map<String, Object> body) throws Exception {
        return mockMvc.perform(request.with(who).contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsString(body)));
    }

    private String id(ResultActions result) throws Exception {
        return json.readTree(result.andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8)).at("/data/id").asText();
    }

    private String key(String tag) {
        return "mdc-" + tag + "-" + s + "-" + (++seq);
    }

    private static void error(ResultActions result, int status, String code) throws Exception {
        result.andExpect(status().is(status)).andExpect(jsonPath("$.detail_code").value(code));
    }

    private static void rejected(ResultActions result, String message) throws Exception {
        result.andExpect(status().isBadRequest()).andExpect(jsonPath("$.message", containsString(message)));
    }

    /** 预期被拒的请求放在保存点里发：被拒即回滚到请求前（同生产整笔回滚），测试事务不被标只回滚。 */
    private ResultActions isolated(Request call) {
        TransactionTemplate nested = new TransactionTemplate(transactions);
        nested.setPropagationBehavior(TransactionDefinition.PROPAGATION_NESTED);
        return nested.execute(tx -> {
            try {
                ResultActions result = call.perform();
                tx.setRollbackOnly();
                return result;
            } catch (Exception failure) {
                throw new IllegalStateException(failure);
            }
        });
    }

    private interface Request {
        ResultActions perform() throws Exception;
    }
}
