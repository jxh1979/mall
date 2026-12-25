package com.complex.platform.ticketing;

// 文件版本：V0.01

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;

import com.complex.platform.amusement.AmusementBusinessDayService;
import com.complex.platform.amusement.AmusementRepository;
import com.complex.platform.amusement.AmusementSessionLifecycleService;
import com.complex.platform.common.BusinessDayResolver;
import com.complex.platform.customer.CustomerRepository;
import com.complex.platform.governance.review.SupervisorReviewService;
import com.complex.platform.settlement.SettlementExpiryJob;
import com.complex.platform.support.WebLoginFixture;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Instant;
import java.time.LocalDate;
import java.time.YearMonth;
import java.time.temporal.ChronoUnit;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.RequestPostProcessor;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * 第 1239 条（BSM:800「该票所含的各项权益……只能在完成检票环节所在的那一个场次内核销」「场次结束时仍未核销的权益即行终结」；ENUM:46「完成检票环节后不得再用于开启
 * 另一个场次」）：普通单次通票入过场，剩下的换一晚不能用；多次票剩余次数（BSM:780）与补偿补发的照用。
 *
 * <p>prod 档、不开测试事务：登录、取码、刷码核销、故障补偿、我的票都走真实 HTTP；「换一晚」用夹具把已发生的整体往回挪一天。</p>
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
class SingleVisitPassOneSessionProdHttpTests {

    private static final String CROSS_SESSION = "MULTI_PERSON_CROSS_SESSION_FORBIDDEN";

    @DynamicPropertySource
    static void masterPublicKey(DynamicPropertyRegistry registry) {
        WebLoginFixture.masterPublicKey(registry);
    }

    @Autowired private AmusementRepository repository;
    @Autowired private AmusementSessionLifecycleService lifecycle;
    @Autowired private AmusementBusinessDayService days;
    @Autowired private SupervisorReviewService reviews;
    @Autowired private CustomerRepository customers;
    @Autowired private BusinessDayResolver businessDays;
    @Autowired private SettlementExpiryJob expiryJob;
    @Autowired private PlatformTransactionManager transactions;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private ObjectMapper json;
    @Autowired private MockMvc mockMvc;

    private ParkFaultTicketFixture f;
    private String guest;

    @BeforeEach
    void setUp() throws Exception {
        f = new ParkFaultTicketFixture(mockMvc, jdbc, json, customers, repository, lifecycle, days, reviews);
        businessDays.invalidate();
        guest = f.customer();
    }

    @AfterEach
    void tearDown() {
        f.close();
    }

    /** ① 第一晚进了大楼和甲酒吧，第二晚去乙酒吧被拒：不扣次、没有成功的核销记录、不落结算事实。 */
    @Test
    void leftoverBarEntryIsRefusedTheNextNight() throws Exception {
        String[] pass = pass(1);
        assertThat(f.admit(pass[0], guest)).isEqualTo("success");
        assertThat(f.admit(pass[1], guest)).isEqualTo("success");
        f.rewind(1);

        assertThat(f.admit(pass[2], guest)).isEqualTo(CROSS_SESSION);
        assertThat(jdbc.queryForObject("SELECT used_times FROM issued_entitlements WHERE id = ?", Integer.class, pass[2])).isZero();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM ticket_verifications WHERE entitlement_id = ? AND status = 'success'", Integer.class, pass[2])).isZero();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM settlement_transactions WHERE entitlement_id = ?", Integer.class, pass[2])).isZero();
    }

    /** ①续 我的票：当晚都还可用；第二天起没去的乙酒吧显示作废，去过的甲酒吧保持原状态，第三方合作券由第三方核销、照旧可用；两次票剩下的照旧可用。 */
    @Test
    void leftoverRightsShowAsForfeitedOnceTheSessionIsOver() throws Exception {
        String[] pass = pass(1);
        String voucher = f.right(ticketOf(pass[0]), 1, "dining", f.barB, 1, "per_use");
        jdbc.update("INSERT INTO partner_voucher_configs (entitlement_template_id, settlement_mode, partner_kind, partner_id) VALUES (?, 'free_marketing',"
                + " 'merchant', ?)", "tpl_" + voucher, f.barB);
        String[] twice = pass(2);
        for (String first : List.of(pass[0], pass[1], twice[0])) {
            assertThat(f.admit(first, guest)).isEqualTo("success");
        }
        assertThat(status(pass[2])).as("当晚").isEqualTo("active");
        String used = status(pass[1]);
        f.rewind(1);

        assertThat(status(pass[2])).as("没去的乙酒吧").isEqualTo("forfeited");
        assertThat(status(pass[1])).as("去过的甲酒吧").isEqualTo(used);
        assertThat(status(voucher)).as("第三方合作券").isEqualTo("active");
        assertThat(List.of(status(twice[0]), status(twice[2]))).as("两次票").containsOnly("active");
        assertThat(jdbc.queryForObject("SELECT status FROM issued_entitlements WHERE id = ?", String.class, pass[2])).as("库里不改").isEqualTo("active");
    }

    /**
     * ①再续 ENUM:48「按场次终结制作为未核销份额进入分账减除」：上个月入场、票面这个月才到期，没吃的餐饮 50.00 元是入场那个月项目公司的收入。
     */
    @Test
    void unusedDiningShareIsIncomeOfTheMonthOfTheVisit() throws Exception {
        String dining = "pft_dining_" + f.s;
        jdbc.update("INSERT INTO merchants (id, merchant_name, merchant_type, status, project_id, created_at, updated_at)"
                + " VALUES (?, ?, 'catering', 'active', ?, now(), now())", dining, "单次通票测试餐厅" + f.s, f.complex);
        String[] pass = pass(1);
        String meal = f.right(ticketOf(pass[0]), 1, "dining", dining, 1, "per_use");
        assertThat(f.admit(pass[0], guest)).isEqualTo("success");
        LocalDate today = LocalDate.now();
        LocalDate visit = today.withDayOfMonth(1).minusDays(5);
        f.rewind((int) ChronoUnit.DAYS.between(visit, today));
        jdbc.update("UPDATE issued_entitlements SET allocated_revenue_cent = 5000, valid_to = now() + interval '1 day' WHERE id = ?", meal);
        String company = "be_pft_" + f.s;
        RequestPostProcessor finance = f.web.staff("usr_pft_fin_" + f.s, "staff", f.complex, null, "finance.entity_tax.view");

        // 别的用例留下的票先挡在外面；整笔回滚，不留归集事实与结算单。
        List<Long> income = new TransactionTemplate(transactions).execute(tx -> {
            tx.setRollbackOnly();
            jdbc.update("UPDATE issued_entitlements SET allocated_revenue_cent = NULL WHERE order_id IS NULL OR order_id NOT IN"
                    + " (SELECT id FROM ticket_orders WHERE project_id = ?)", f.complex);
            jdbc.update("INSERT INTO business_entities (id, entity_name, entity_role, status, created_at, updated_at) VALUES (?, ?, 'project_company', 'active', now(),"
                    + " now())", company, "单次通票测试项目公司" + f.s);
            jdbc.update("INSERT INTO business_entity_projects (business_entity_id, project_id) VALUES (?, ?)", company, f.complex);
            expiryJob.expireUnverified(Instant.now());
            return List.of(revenue(finance, company, YearMonth.from(visit)), revenue(finance, company, YearMonth.from(today)));
        });
        assertThat(income).as("入场那个月、票面到期那个月").containsExactly(5000L, 0L);
    }

    /** ② 同一晚甲、乙两家都能进。 */
    @Test
    void bothBarsAreOpenTheSameNight() throws Exception {
        for (String right : pass(1)) {
            assertThat(f.admit(right, guest)).isEqualTo("success");
        }
    }

    /** ③ 两次票第一晚用过一次，第二晚照常进。 */
    @Test
    void secondVisitOfATwoVisitPassStillWorks() throws Exception {
        String[] pass = pass(2);
        assertThat(f.admit(pass[0], guest)).isEqualTo("success");
        f.rewind(1);
        assertThat(f.admit(pass[0], guest)).isEqualTo("success");
        assertThat(f.admit(pass[2], guest)).isEqualTo("success");
    }

    /** ④ 故障补偿补发的那份第二晚可用，原来没喝的那杯不行。 */
    @Test
    void reissuedShareIsUsableTheNextNight() throws Exception {
        String ticket = f.ticket(guest);
        String entry = f.right(ticket, 1, "entry", null, 1, "per_use");
        String drink = f.right(ticket, 1, "drink", f.barA, 1, "per_use");
        String ride = f.wheel(ticket, 1);
        assertThat(f.admit(entry, guest)).isEqualTo("success");
        assertThat(f.admit(ride, guest)).isEqualTo("success");
        String fault = f.fault();
        f.compensate(fault);
        f.lift(fault);
        f.rewind(1);

        assertThat(f.admit(drink, guest)).isEqualTo(CROSS_SESSION);
        assertThat(f.admit(f.reissued(ticket, 1, "drink"), guest)).isEqualTo("success");
    }

    /** 财务页读该公司某月收入（该月分账单已确认才读得出）。 */
    private long revenue(RequestPostProcessor finance, String company, YearMonth month) {
        jdbc.update("INSERT INTO settlement_bills (id, project_id, period_start, period_end, status) VALUES (?, ?, ?, ?, 'confirmed')",
                "sb_pft_" + month + "_" + f.s, f.complex, month.atDay(1), month.atEndOfMonth());
        try {
            return f.data(mockMvc.perform(get("/api/v1/finance/entity-taxes/profits").with(finance).param("business_entity_id", company)
                    .param("start_month", month.toString()).param("end_month", month.toString())).andReturn()).path("revenue_cent").asLong(-1);
        } catch (Exception failure) {
            throw new IllegalStateException(failure);
        }
    }

    private String status(String right) throws Exception {
        return f.myTicket(guest, right).path("status").asText();
    }

    private String ticketOf(String right) {
        return jdbc.queryForObject("SELECT parent_ticket_id FROM issued_entitlements WHERE id = ?", String.class, right);
    }

    /** 一张通票：大楼、甲酒吧、乙酒吧各一条入场，每条 visits 次。 */
    private String[] pass(int visits) {
        String ticket = f.ticket(guest);
        return new String[] {f.right(ticket, 1, "entry", null, visits, "per_use"), f.right(ticket, 1, "entry", f.barA, visits, "per_use"),
                f.right(ticket, 1, "entry", f.barB, visits, "per_use")};
    }
}
