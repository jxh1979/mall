package com.complex.platform.parking;

// 文件版本：V0.02

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import com.complex.platform.common.BusinessDayResolver;
import com.complex.platform.customer.CustomerRepository;
import com.complex.platform.finance.gateway.PaymentGatewayRequest;
import com.complex.platform.finance.gateway.PaymentGatewayResult;
import com.complex.platform.finance.gateway.PaymentGatewayRouter;
import com.complex.platform.support.WebLoginFixture;
import com.complex.platform.voucher.ParkingVoucherDefinitions;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.jayway.jsonpath.JsonPath;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.transaction.annotation.Transactional;

/**
 * 第 886 条停车抵免券发放（开台赠、积分兑换、花钱购买与退款）三个用例类共用：正式环境档位、客人会话真接口、真库，支付渠道用替身。
 * 停车参数见 {@link ParkingFixture#policy}：一张抵 120 分、兑换要 100 积分、售价 5 元。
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
        "keyvault.keys.pii-index=prod-test-pii-index-blind-secret-32-bytes-minimum",
        ParkingFixture.SECRET_PROPERTY
})
@Transactional
abstract class ParkingVoucherProdHttpSupport {

    static final String GATEWAY = "pk_gateway";
    static final String PARKING = "/api/v1/customer/parking";

    @DynamicPropertySource
    static void masterPublicKey(DynamicPropertyRegistry registry) {
        WebLoginFixture.masterPublicKey(registry);
    }

    @Autowired MockMvc mockMvc;
    @Autowired JdbcTemplate jdbc;
    @Autowired ObjectMapper json;
    @Autowired CustomerRepository customers;
    @Autowired BusinessDayResolver businessDays;
    @Autowired ParkingVoucherDefinitions definitions;
    @MockitoBean PaymentGatewayRouter gateway;

    ParkingFixture f;
    String company;
    String customer;
    String token;
    WebLoginFixture web;

    @BeforeEach
    void seedParking() {
        f = new ParkingFixture(jdbc, "pvh");
        f.policy();
        f.steadyDay(businessDays);
        company = f.company();
        definitions.save(f.project, "停车抵免券（停车回归项目，抵 120 分钟）");
        String[] c = f.customer(customers, "c");
        customer = c[0];
        token = c[1];
        web = new WebLoginFixture(mockMvc, jdbc);
        when(gateway.isGatewayEnabled()).thenReturn(true);
        when(gateway.initiatePayment(any())).thenAnswer(inv -> new PaymentGatewayResult(PaymentGatewayResult.Status.PENDING, GATEWAY,
                "ref_" + UUID.randomUUID(), "pending"));
        when(gateway.queryStatus(anyString())).thenAnswer(inv -> new PaymentGatewayResult(PaymentGatewayResult.Status.PENDING, GATEWAY,
                inv.getArgument(0), "pending"));
    }

    /** 不回滚的用例收尾：清掉别的跑次解不开的加密手机号；没付的付款单挪到 2020 年，免得结算作业的用例查到；停用留下的综合体，免得它很晚的营业日起点让看板的用例多算一遍昨日（含上次中断留下的）。 */
    void cleanUp() {
        jdbc.update("UPDATE projects SET status='inactive' WHERE id LIKE 'pvh%'");
        jdbc.update("UPDATE customers SET phone=NULL WHERE id LIKE ?", "pk\\_cus\\_%" + f.suffix);
        jdbc.update("UPDATE finance_payment_intents SET created_at='2020-01-01' WHERE status='created' AND business_order_id IN"
                + " (SELECT id FROM parking_payments WHERE project_id LIKE 'pvh%' UNION ALL SELECT id FROM parking_voucher_orders WHERE project_id LIKE 'pvh%')");
    }

    ResultActions customerGet(String who, String path) throws Exception {
        return mockMvc.perform(get(path).header("X-Terminal-Type", "miniapp").header("X-Customer-Token", who));
    }

    ResultActions customerPost(String who, String path, Map<String, ?> body) throws Exception {
        return mockMvc.perform(post(path).header("X-Terminal-Type", "miniapp").header("X-Customer-Token", who)
                .contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsString(body)));
    }

    /** 这笔已在渠道付成（客人还没回前台）。 */
    void succeedAtGateway(String businessType, String businessId) {
        Map<String, Object> intent = jdbc.queryForMap("SELECT gateway_ref, amount_cent FROM finance_payment_intents WHERE business_order_type=?"
                + " AND business_order_id=?", businessType, businessId);
        String ref = (String) intent.get("gateway_ref");
        when(gateway.queryStatus(ref)).thenReturn(new PaymentGatewayResult(PaymentGatewayResult.Status.SUCCEEDED, GATEWAY, ref, "", null,
                new PaymentGatewayRequest(businessType, businessId, ((Number) intent.get("amount_cent")).longValue(), "CNY", "wechat", ref, null, null)));
    }

    /** 一张券：统一台账的状态、来源与锁价，加停车附表。 */
    Map<String, Object> voucher(String id) {
        return jdbc.queryForMap("SELECT i.status, i.source_type, i.source_ref, i.issued_at, i.expires_at, i.revoke_reason, i.settlement_price_cent,"
                + " i.settlement_catalog_entry_id, i.settlement_issue_date, i.settlement_payer_entity_id, i.settlement_payer_config_id, v.*"
                + " FROM voucher_instances i JOIN parking_vouchers v ON v.voucher_instance_id=i.id WHERE i.id=?", id);
    }

    /** 客人名下的停车抵免券编号，先发的在前。 */
    List<String> vouchersOf(String customerId) {
        return jdbc.queryForList("SELECT i.id FROM voucher_instances i JOIN voucher_definitions d ON d.id=i.definition_id"
                + " WHERE d.voucher_kind='parking' AND i.customer_id=? ORDER BY i.issued_at, i.id", String.class, customerId);
    }

    int audits(String event, String businessId) {
        return jdbc.queryForObject("SELECT count(*) FROM audit_events WHERE event_name=? AND business_id=?", Integer.class, event, businessId);
    }

    /** 后台按综合体关掉小程序客人端。 */
    void closeCustomerTerminal() {
        jdbc.update("INSERT INTO terminal_capability_switches(id,terminal_type,capability_code,scope_type,scope_id,enabled,reason,created_at,updated_at)"
                + " VALUES(?,'miniapp','terminal.enabled','project',?,FALSE,'停用该综合体客人端',now(),now())", "tcs_pvh_" + f.suffix, f.project);
    }

    static String key() {
        return "pvh_" + UUID.randomUUID();
    }

    static String body(ResultActions result) throws Exception {
        return result.andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
    }

    static String id(ResultActions result) throws Exception {
        return JsonPath.read(body(result), "$.data.id");
    }
}
