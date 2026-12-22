package com.complex.platform.ticketing;

// 文件版本：V0.01

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.complex.platform.amusement.AmusementBusinessDayService;
import com.complex.platform.amusement.AmusementBusinessDayTestFixture;
import com.complex.platform.amusement.AmusementRepository;
import com.complex.platform.amusement.AmusementSessionLifecycleService;
import com.complex.platform.customer.CustomerRepository;
import com.complex.platform.governance.review.SupervisorReviewService;
import com.complex.platform.support.AppendOnlyTestBypass;
import com.complex.platform.support.CustomerTicketPaymentFixture;
import com.complex.platform.support.WebLoginFixture;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;

/**
 * 第 536 条（BSM:1269「通过触摸屏一体机展示游乐设施开放、排队、容量、暂停、故障和维护状态。」；BSM:1272「整个游乐项目停止新增核销并停止运行」）：
 * 项目因设备停用、整个项目故障停止运行时，状态看板 stopped=true，项目营业态 open_status 不变。
 * 第 476 条（ENUM:148「局部设备或单个项目故障，才允许在客人付款前明确提示后继续销售。」；BSM:858「凡与客人有关的规则一律在其消费之前告知」）：
 * 购票商品与客人待付订单带出所含游乐项目当前的故障提示，不拦购买；只提示故障，不提示巡检超期。
 *
 * <p>prod 档：员工账号走真实网页登录，设备建档、分级批准、登记故障、检修确认、合格巡检走真实接口；客人请求按客人端真实形状。不开测试事务、逐项清理。</p>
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
class AmusementFaultDisplayProdHttpTests {

    @DynamicPropertySource
    static void masterPublicKey(DynamicPropertyRegistry registry) {
        WebLoginFixture.masterPublicKey(registry);
    }

    @Autowired private AmusementRepository repository;
    @Autowired private AmusementSessionLifecycleService lifecycle;
    @Autowired private AmusementBusinessDayService days;
    @Autowired private SupervisorReviewService reviews;
    @Autowired private CustomerRepository customers;
    @Autowired private ObjectMapper json;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private MockMvc mockMvc;

    private AmusementTicketJdbcFixture.Data f;
    private AmusementIncidentHttpSupport http;
    private CustomerTicketPaymentFixture shop;

    @BeforeEach
    void seed() {
        f = AmusementTicketJdbcFixture.seed(jdbc, repository, lifecycle, days, reviews, 3, "per_use", 10);
        SecurityContextHolder.clearContext();
        http = new AmusementIncidentHttpSupport(mockMvc, jdbc, f.complex());
    }

    @AfterEach
    void cleanup() {
        try {
            if (shop != null) {
                jdbc.update("UPDATE ticket_types SET status='draft' WHERE id=?", shop.ticketTypeId);
                // 订单与客人手机号按本类密钥加密，留库会让别的用例列订单时解不开。
                AppendOnlyTestBypass.updateOnTable(jdbc, "ticket_order_sales_contracts", "ticket_sales_snapshot_immutable",
                        "DELETE FROM ticket_order_sales_contracts WHERE order_id IN (SELECT id FROM ticket_orders WHERE customer_id=?)", shop.customerId);
                jdbc.update("DELETE FROM ticket_orders WHERE customer_id=?", shop.customerId);
                jdbc.update("DELETE FROM customers WHERE id=?", shop.customerId);
            }
            AmusementTicketJdbcFixture.cleanupTicket(jdbc, f);
        } finally {
            SecurityContextHolder.clearContext();
        }
    }

    /** 依赖关系的关键设备故障：营业态仍是 open，看板 stopped=true；检修确认加合格巡检放行后 stopped=false。 */
    @Test
    void boardShowsStoppedWhileDependentCriticalDeviceFaultIsOpen() throws Exception {
        String car = http.device(f.project(), "car", "3 号车", "critical", "dependent");
        assertThat(http.board(f.project())).containsEntry("open_status", "open").containsEntry("stopped", false);
        http.fault(f.project(), car);
        assertThat(http.board(f.project())).containsEntry("open_status", "open").containsEntry("stopped", true).containsEntry("fault_count", 1);
        http.release(f.project(), car);
        assertThat(http.board(f.project())).containsEntry("open_status", "open").containsEntry("stopped", false).containsEntry("fault_count", 0);
    }

    /** 登记为整个项目的故障：stopped=true。 */
    @Test
    void boardShowsStoppedForWholeProjectFault() throws Exception {
        http.fault(f.project(), null);
        assertThat(http.board(f.project())).containsEntry("open_status", "open").containsEntry("stopped", true);
    }

    /** 辅助设备故障：判「可继续运行」前 stopped=true，判后 stopped=false，未结故障数照数。 */
    @Test
    void boardKeepsRunningWhenAuxiliaryFaultIsJudgedContinue() throws Exception {
        String fan = http.device(f.project(), "fan", "排队区风扇", "auxiliary", null);
        http.fault(f.project(), fan);
        assertThat(http.board(f.project())).containsEntry("stopped", true);
        http.send(http.staff("judge", "amusement.device.continue_judge", "amusement.device.view"),
                "/api/v1/amusement/projects/" + f.project() + "/devices/" + http.deviceId(fan) + "/continue-judgements",
                Map.of("conclusion", "continue", "conditions", List.of("其余关键安全设备运行正常"))).andExpect(status().isOk());
        assertThat(http.board(f.project())).containsEntry("stopped", false).containsEntry("fault_count", 1);
    }

    /**
     * 综合体通票含两个游乐项目：项目一的不依赖关键设备故障→只提示那台设备，仍能下单；另一台不依赖的关键设备只是超期→整项目因故障停止运行，换成项目级一句；
     * 故障改登记为整个项目→项目级一句；放行后没有提示（超期那台不提示）。不含该项目权益的票种一直是空数组。
     */
    @Test
    void ticketProductsCarryCurrentFaultNoticesWithoutBlockingPurchase() throws Exception {
        sellPassWithTwoProjects();
        String car = http.device(f.project(), "car", "3 号车", "critical", "independent");
        String track = http.device(f.project(), "track", "轨道", "critical", "independent");
        assertThat(notices(shop.ticketTypeId)).isEmpty();

        String incident = http.fault(f.project(), car);
        assertThat(notices(shop.ticketTypeId)).containsExactly("「碰碰车」的「3 号车」当前因故障停用，恢复前不能使用");
        assertThat(notices(f.type())).isEmpty();
        shop.createOrder(1, Map.of()).andExpect(status().isOk());

        jdbc.update("UPDATE amusement_devices SET last_pass_inspection_at = now() - interval '25 hours' WHERE device_code=?", track);
        assertThat(notices(shop.ticketTypeId)).containsExactly("「碰碰车」当前因故障停止运行，恢复前不能玩");

        http.changeDevice(incident, null).andExpect(status().isOk());
        assertThat(notices(shop.ticketTypeId)).containsExactly("「碰碰车」当前因故障停止运行，恢复前不能玩");
        http.release(f.project(), null);
        // 项目级合格巡检把超期那台一并刷新；再让它超期一次，只有超期不提示。
        jdbc.update("UPDATE amusement_devices SET last_pass_inspection_at = now() - interval '25 hours' WHERE device_code=?", track);
        assertThat(notices(shop.ticketTypeId)).isEmpty();
    }

    /** 客人下单没付→设备故障→「我的订单」该单带提示；付清后不再带。 */
    @Test
    void pendingOrderCarriesFaultNoticesUntilPaid() throws Exception {
        sellPassWithTwoProjects();
        String car = http.device(f.project(), "car", "3 号车", "critical", "independent");
        String order = shop.createOrderId(1);
        assertThat(orderNotices(order)).isEmpty();
        http.fault(f.project(), car);
        assertThat(orderNotices(order)).containsExactly("「碰碰车」的「3 号车」当前因故障停用，恢复前不能使用");
        jdbc.update("UPDATE ticket_orders SET pay_status='paid' WHERE id=?", order);
        assertThat(orderNotices(order)).isEmpty();
    }

    // ---------- 夹具与请求 ----------

    /** 在售通票：一份「碰碰车」（夹具项目）权益、一份「海盗船」（同综合体另一项目）权益；夹具票种 {@code f.type()} 不含指定项目的权益、不在售另上架。 */
    private void sellPassWithTwoProjects() {
        shop = new CustomerTicketPaymentFixture(mockMvc, jdbc, json, customers, 0L);
        String k = shop.suffix;
        String other = "ap_ef_" + k;
        jdbc.update("UPDATE amusement_projects SET project_name='碰碰车' WHERE id=?", f.project());
        jdbc.update("INSERT INTO amusement_projects(id,project_name,capacity,open_status,created_at,updated_at) VALUES(?,'海盗船',20,'open',now(),now())", other);
        AmusementBusinessDayTestFixture.bind(jdbc, other, f.complex());
        jdbc.update("UPDATE entitlement_templates SET amusement_project_id=? WHERE id=?", f.project(), "et_b14pay_" + k);
        jdbc.update("INSERT INTO entitlement_templates (id, name, entitlement_type, default_total_times, default_value_cent, status,"
                + " merchant_id, entitlement_kind, consumption_window, amusement_project_id, created_at, updated_at)"
                + " VALUES (?, '海盗船项目', 'amusement', 1, 0, 'active', ?, 'virtual', 'per_use', ?, now(), now())", "et_ef_" + k, shop.merchantId, other);
        jdbc.update("INSERT INTO ticket_type_entitlements (id, ticket_type_id, entitlement_template_id, quantity, total_times,"
                + " num_people, value_amount_cent, component_price_cent, created_at, updated_at)"
                + " VALUES (?, ?, ?, 1, 1, 1, 0, 0, now(), now())", "bind_ef_" + k, shop.ticketTypeId, "et_ef_" + k);
        jdbc.update("UPDATE ticket_types SET status='published',weekday_price_cent=100,weekend_price_cent=100,holiday_price_cent=100 WHERE id=?", f.type());
    }

    /** 匿名读客人端购票商品里该票种的故障提示。 */
    private List<String> notices(String ticketType) throws Exception {
        List<List<String>> rows = AmusementIncidentHttpSupport.read(mockMvc.perform(get("/api/v1/customer/ticket-products").header("X-Terminal-Type", "miniapp"))
                .andExpect(status().isOk()), "$.data.items[?(@.ticket_type_id == '" + ticketType + "')].fault_notices");
        assertThat(rows).as("票种 " + ticketType + " 的 fault_notices").hasSize(1);
        return rows.get(0);
    }

    private List<String> orderNotices(String order) throws Exception {
        List<List<String>> rows = AmusementIncidentHttpSupport.read(shop.listOrders().andExpect(status().isOk()),
                "$.data.items[?(@.id == '" + order + "')].fault_notices");
        assertThat(rows).as("订单 " + order + " 的 fault_notices").hasSize(1);
        return rows.get(0);
    }
}
