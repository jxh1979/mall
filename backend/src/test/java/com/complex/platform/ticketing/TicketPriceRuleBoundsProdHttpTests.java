package com.complex.platform.ticketing;

// 文件版本：V0.02

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;

import com.complex.platform.support.WebLoginFixture;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.charset.StandardCharsets;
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
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.RequestPostProcessor;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Transactional;

/**
 * 第 1100 条 1100-R10（BSM:2013「新人优惠、学生票、多人票由后台配置规则（业务参数，按票种可配，须同时配置上下限）」；BSM:521）：三种派生价连同下限、上限保存，
 * 会员价、渠道价不强制、送了照核；存档、申请删除、通票规则版本获批都不丢。prod 档真实网页登录、真实接口。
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
class TicketPriceRuleBoundsProdHttpTests {

    private static final String DISCOUNT = "\"price_mode\": \"derive_from_calendar_price\", \"discount_rate\": 80";
    private static final String FIXED = "\"price_mode\": \"fixed_price\", \"weekday_price_cent\": 8000, \"weekend_price_cent\": 9000, \"holiday_price_cent\": 12000";
    private static final String DELTA = "\"price_mode\": \"amount_delta\", \"adjustment_amount_cent\": -2000";

    @DynamicPropertySource
    static void masterPublicKey(DynamicPropertyRegistry registry) {
        WebLoginFixture.masterPublicKey(registry);
    }

    @Autowired private MockMvc mockMvc;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private PlatformTransactionManager transactions;

    private final ObjectMapper json = new ObjectMapper();
    private TicketPassWebFixture fx;
    private RequestPostProcessor pricer;

    @BeforeEach
    void seed() throws Exception {
        fx = new TicketPassWebFixture(mockMvc, jdbc, transactions);
        String pricerId = "usr_1100_p_" + fx.s;
        pricer = fx.web.staff(pricerId, "staff", TicketPassWebFixture.ENT, null, "ticket.price_variant.manage", "ticket.price_variant.view",
                "ticket.product.view");
        jdbc.update("UPDATE roles SET data_scope = 'platform' WHERE id = ?", "role_" + pricerId);
    }

    /** 新人票、学生票、多人票漏填 400；打折超过 100、固定价三档里有一档越界、会员价送了越界的都 400。修前不看上下限、一律 200：状态断言即红。 */
    @Test
    void variantsWithoutBoundsOrOutsideThemAreRejected() throws Exception {
        String type = fx.type("派生价上下限票", 10000L, "");
        String discount = "折扣（百分数）、下限、上限须同时填写，满足 0 ≤ 下限 ≤ 取值 ≤ 上限 ≤ 100";
        rejected(type, "student", DISCOUNT, discount);
        rejected(type, "new_customer", DISCOUNT + ", \"min_value\": 60", discount);
        rejected(type, "group", DISCOUNT + bounds(60, 101), discount);
        rejected(type, "member", DISCOUNT + bounds(85, 95), discount);
        rejected(type, "student", FIXED + bounds(5000, 11999), "固定价（分）、下限、上限须同时填写，满足 0 ≤ 下限 ≤ 取值 ≤ 上限");
        rejected(type, "student", DELTA + bounds(-1000, 0), "加减金额（分）、下限、上限须同时填写，满足 下限 ≤ 取值 ≤ 上限");
    }

    /** 第 1138 条 1138-R1（BSM:2013「多人票……须同时配置上下限」、BSM:778 双人票起）：多人票价不带、只带取值、取值 1、超过上限、小数、字符串都 400；带齐能存、列表读得回。修前一律 200：状态断言即红。 */
    @Test
    void groupPriceNeedsMinPeople() throws Exception {
        String type = fx.type("多人票价人数票", 10000L, "");
        String whole = "满几人可用（人）、下限、上限须同时填写整数";
        String range = "满几人可用（人）、下限、上限须同时填写，满足 2 ≤ 下限 ≤ 取值 ≤ 上限";
        rejected(type, "group", DISCOUNT + bounds(60, 90), whole);
        rejected(type, "group", DISCOUNT + bounds(60, 90) + ", \"eligibility_rule\": {\"min_people\": 4}", whole);
        rejected(type, "group", DISCOUNT + bounds(60, 90) + people("3.5", 2, 20), whole);
        rejected(type, "group", DISCOUNT + bounds(60, 90) + people("\"4\"", 2, 20), whole);
        rejected(type, "group", DISCOUNT + bounds(60, 90) + people("1", 1, 20), range);
        rejected(type, "group", DISCOUNT + bounds(60, 90) + people("21", 2, 20), range);
        JsonNode saved = listed(fx.data(rule(type, "group", DISCOUNT + bounds(60, 90) + people("4", 2, 20))).path("id").asText())
                .path("eligibility_rule");
        assertThat(saved).isEqualTo(json.readTree("{\"min_people\": 4, \"min_people_lower\": 2, \"min_people_upper\": 20}"));
    }

    /** 减 20 元、下限减 30 元、上限减 10 元放行并原样返回、列表带出；会员价不送 200、两列为空；三档固定价都在界内放行。 */
    @Test
    void boundsAreSavedAndReturned() throws Exception {
        String type = fx.type("派生价上下限票", 10000L, "");
        JsonNode delta = fx.data(rule(type, "student", DELTA + bounds(-3000, -1000)));
        assertBounds(delta, -3000, -1000);
        assertBounds(listed(delta.path("id").asText()), -3000, -1000);
        assertThat(fx.data(rule(type, "member", DISCOUNT)).path("min_value").isNull()).isTrue();
        assertBounds(fx.data(rule(type, "new_customer", FIXED + bounds(5000, 12000))), 5000, 12000);
    }

    /** 存档、取消存档、再存档、申请删除、最高权限驳回删除，每一步之后上下限还在。漏搬任一处都会被整行写回抹成空：断言即红。 */
    @Test
    void archivingAndDeleteRequestKeepTheBounds() throws Exception {
        String rule = fx.data(rule(fx.type("派生价存档票", 10000L, ""), "student", DISCOUNT + bounds(60, 90))).path("id").asText();
        for (String action : new String[] {"archive", "unarchive", "archive", "delete-request"}) {
            assertBounds(fx.data(fx.write(pricer, "price-rules/" + rule + "/" + action, "\"reason\": \"这档价先不卖\"")), 60, 90);
            assertThat(stored(rule)).as(action).isEqualTo("60.00～90.00");
        }
        fx.data(fx.write(fx.web.master(), "price-rules/" + rule + "/delete-approve", "\"decision\": \"rejected\", \"comment\": \"还要用\""));
        assertThat(stored(rule)).isEqualTo("60.00～90.00");
    }

    /** 已上架跨域通票的学生票价先进草稿版，送审摘要写明上下限，获批时写入现表的那条带上下限。 */
    @Test
    void approvedPassVersionCarriesTheBounds() throws Exception {
        String project = fx.project("派生价上下限综合体");
        String pass = fx.type("派生价上下限通票", 10000L, ", \"project_id\": \"" + project + "\"");
        fx.bindBar(pass, fx.merchant("派生价上下限酒吧", "bar", project), 10000L);
        fx.data(fx.bind(pass, fx.template(fx.merchant("派生价上下限餐厅", "catering", project), "餐饮小食", "dining"), 0L));
        fx.publishAndApprove(pass);

        JsonNode student = fx.data(rule(pass, "student", DELTA + bounds(-3000, -1000)));
        assertThat(student.path("status").asText()).isEqualTo("draft");
        assertBounds(student, -3000, -1000);
        String group = fx.data(rule(pass, "group", DISCOUNT + bounds(60, 90) + people("4", 2, 20))).path("id").asText();
        fx.data(fx.publish(pass));
        assertThat(jdbc.queryForObject("SELECT reason FROM supervisor_review_decisions WHERE review_id = (SELECT review_id FROM ticket_type_rule_versions"
                + " WHERE ticket_type_id = ? AND status = 'pending_review')", String.class, pass))
                .contains("派生价：学生票 · 按基础价减 20.00 元（下限 -30.00 元，上限 -10.00 元）", "派生价：多人票 · 按基础价 80%（下限 60%，上限 90%），满 4 人可用（下限 2 人，上限 20 人）");
        fx.approve(pass);
        assertThat(stored(student.path("id").asText())).isEqualTo("-3000.00～-1000.00");
        assertThat(jdbc.queryForObject("SELECT eligibility_rule->>'min_people' FROM ticket_price_rules WHERE id = ?", String.class, group)).isEqualTo("4");
    }

    private void rejected(String type, String variant, String fields, String message) throws Exception {
        MvcResult result = rule(type, variant, fields);
        String text = result.getResponse().getContentAsString(StandardCharsets.UTF_8);
        assertThat(result.getResponse().getStatus()).as(text).isEqualTo(400);
        assertThat(json.readTree(text).path("detail_code").asText()).isEqualTo("VALIDATION_FAILED");
        assertThat(json.readTree(text).path("message").asText()).isEqualTo(message);
    }

    private MvcResult rule(String type, String variant, String fields) throws Exception {
        return fx.write(pricer, "price-rules", "\"ticket_type_id\": \"" + type + "\", \"variant_type\": \"" + variant + "\", " + fields);
    }

    private JsonNode listed(String id) throws Exception {
        for (JsonNode row : fx.data(mockMvc.perform(get("/api/v1/ticketing/price-rules").with(pricer)).andReturn()).path("items")) {
            if (id.equals(row.path("id").asText())) {
                return row;
            }
        }
        throw new AssertionError("列表里没有这条派生价：" + id);
    }

    private String stored(String id) {
        return jdbc.queryForObject("SELECT min_value || '～' || max_value FROM ticket_price_rules WHERE id = ?", String.class, id);
    }

    private static String bounds(int min, int max) {
        return ", \"min_value\": " + min + ", \"max_value\": " + max;
    }

    private static String people(String value, int lower, int upper) {
        return ", \"eligibility_rule\": {\"min_people\": " + value + ", \"min_people_lower\": " + lower + ", \"min_people_upper\": " + upper + "}";
    }

    private static void assertBounds(JsonNode rule, double min, double max) {
        assertThat(rule.path("min_value").isNumber()).as(rule.toString()).isTrue();
        assertThat(rule.path("min_value").asDouble()).isEqualTo(min);
        assertThat(rule.path("max_value").asDouble()).isEqualTo(max);
    }
}
