package com.complex.platform.ticketing;

// 文件版本：V0.01

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.complex.platform.customer.CustomerRecord;
import com.complex.platform.customer.CustomerRepository;
import com.complex.platform.support.WebLoginFixture;
import com.jayway.jsonpath.JsonPath;
import java.time.Instant;
import java.util.List;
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
import org.springframework.transaction.annotation.Transactional;

/**
 * 第 878 条（PGM:528「④看不到别的商户和别的项目的数据」；PGM:659「所有业务数据默认按项目隔离」）：票实例、门票转赠两个清单按所属订单收窄——
 * 商户账号只列本商户受理或本酒吧的订单，不挂商户的账号只列可触及综合体的订单，平台管理员与最高权限不限。真实网页登录，夹具随事务回滚。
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
class TicketInstanceTransferScopeProdHttpTests {

    @DynamicPropertySource
    static void masterPublicKey(DynamicPropertyRegistry registry) {
        WebLoginFixture.masterPublicKey(registry);
    }

    private static final String INSTANCES = "/api/v1/ticketing/ticket-instances";
    private static final String TRANSFERS = "/api/v1/ticketing/ticket-transfers";
    private static final String[] CODES = {"ticket.verify.view", "ticket.transfer.read"};

    @Autowired private MockMvc mockMvc;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private CustomerRepository customers;

    private final String s = String.valueOf(System.nanoTime());
    private final String p1 = "tits_p1_" + s;
    private final String p2 = "tits_p2_" + s;
    private final String shop = "tits_shop_" + s;
    private final String bar = "tits_bar_" + s;
    private WebLoginFixture web;

    @BeforeEach
    void setUp() {
        web = new WebLoginFixture(mockMvc, jdbc);
        for (String project : List.of(p1, p2)) {
            jdbc.update("INSERT INTO projects(id,venue_type,name,status,created_at,updated_at) VALUES(?,'complex','票实例清单隔离综合体','active',now(),now())",
                    project);
        }
        merchant(shop, "amusement", p1);
        merchant(bar, "bar", p2);
        jdbc.update("INSERT INTO ticket_types (id, ticket_name, base_calendar_price_mode, status, created_at, updated_at)"
                + " VALUES (?, '票实例清单隔离门票', 'fixed', 'active', now(), now())", "tt_tits_" + s);
        String phone = "136" + String.format("%08d", Math.floorMod(s.hashCode(), 100_000_000));
        customers.saveCustomer(new CustomerRecord("cus_tits_" + s, phone, "***", "active", null, null, Instant.now(), Instant.now()));
        ticket("shop", p1, shop, null);
        ticket("agent", p2, bar, null);
        ticket("self", p2, null, bar); // 客人自助购单店票：订单只落酒吧、不落受理商户
        ticket("none", null, null, null);
    }

    @Test
    void merchantAccountSeesOnlyTicketsOfOwnOrders() throws Exception {
        assertSees(web.staff("usr_tits_shop_" + s, "staff", p1, shop, CODES), "shop");
        assertSees(web.staff("usr_tits_bar_" + s, "staff", p2, bar, CODES), "agent", "self");
    }

    @Test
    void projectStaffSeesOnlyTicketsOfReachableComplex() throws Exception {
        assertSees(web.staff("usr_tits_p1_" + s, "staff", p1, null, CODES), "shop");
        assertSees(web.staff("usr_tits_p2_" + s, "staff", p2, null, CODES), "agent", "self");
    }

    @Test
    void platformAdminAndMasterSeeEveryTicket() throws Exception {
        assertSees(web.staff("usr_tits_admin_" + s, "platform_admin", "platform-company", null, CODES), "shop", "agent", "self", "none");
        assertSees(web.master(), "shop", "agent", "self", "none");
    }

    private void assertSees(RequestPostProcessor who, String... tags) throws Exception {
        for (String url : List.of(INSTANCES, TRANSFERS)) {
            List<String> ids = JsonPath.read(mockMvc.perform(get(url).with(who)).andExpect(status().isOk())
                    .andReturn().getResponse().getContentAsString(), "$.data.items[*].id");
            String prefix = (INSTANCES.equals(url) ? "ti" : "tx") + "_tits_" + s + "_";
            assertThat(ids.stream().filter(id -> id.contains(s)).map(id -> id.replace(prefix, "")))
                    .as(url).containsExactlyInAnyOrder(tags);
        }
    }

    private void merchant(String id, String type, String project) {
        jdbc.update("INSERT INTO merchants (id, merchant_name, merchant_type, project_id, status, created_at, updated_at)"
                + " VALUES (?, '票实例清单隔离商户', ?, ?, 'active', now(), now())", id, type, project);
    }

    private void ticket(String tag, String project, String merchant, String barId) {
        String order = "to_tits_" + s + "_" + tag;
        String instance = "ti_tits_" + s + "_" + tag;
        jdbc.update("INSERT INTO ticket_orders (id, order_no, ticket_type_id, quantity, sales_channel, amount_cent, pay_status, issue_status, status,"
                + " created_at, updated_at, merchant_id, bar_id, project_id) VALUES (?, ?, ?, 1, 'web', 8800, 'paid', 'issued', 'created',"
                + " now(), now(), ?, ?, ?)", order, order, "tt_tits_" + s, merchant, barId, project);
        jdbc.update("INSERT INTO ticket_instances (id, ticket_no, order_id, ticket_type_id, seq_in_order, num_people, total_times,"
                + " status, created_at, updated_at) VALUES (?, ?, ?, ?, 1, 1, 1, 'active', now(), now())", instance, instance, order, "tt_tits_" + s);
        jdbc.update("INSERT INTO ticket_transfers (id, parent_ticket_id, slot_index, initiator_customer_id, channel, claim_code, status,"
                + " created_at, updated_at) VALUES (?, ?, 1, ?, 'link', ?, 'pending', now(), now())",
                "tx_tits_" + s + "_" + tag, instance, "cus_tits_" + s, "cc_" + s + "_" + tag);
    }
}
