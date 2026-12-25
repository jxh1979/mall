package com.complex.platform.leasing;

// 文件版本：V0.02

import static org.assertj.core.api.Assertions.assertThat;

import com.complex.platform.support.ContractProdFlowFixture;
import com.complex.platform.support.WebLoginFixture;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.util.ArrayList;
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
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders;
import org.springframework.test.web.servlet.request.RequestPostProcessor;
import org.springframework.transaction.annotation.Transactional;

/**
 * 第十八批 EW 段第 773 条（ENUM:259「看板对已签合同但尚未交付的铺位另加「已签待交」标注并关联合同与交付依据」；PGM:540；JDV-15、JDV-16、JDV-17）：
 * 招商签约必须定下铺位——意向没填意向铺位的签约时补选，只能选本综合体的商铺或摊位；可选清单整个综合体全量给出，有签约权限就取得到。
 * prod 档：线索、意向、推进、签约、提交、审批都走真实接口与网页登录，签约人只有 leasing.convert；夹具随测试事务回滚。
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
class LeasingSignSpaceProdHttpTests {

    private static final String NOT_ALLOWED = "签约铺位只能选本综合体的商铺或摊位";

    @DynamicPropertySource
    static void masterPublicKey(DynamicPropertyRegistry registry) {
        WebLoginFixture.masterPublicKey(registry);
    }

    @Autowired private MockMvc mockMvc;
    @Autowired private ObjectMapper json;
    @Autowired private JdbcTemplate jdbc;

    private final String s = String.valueOf(System.nanoTime());
    private final String other = "prj_lss_" + s;
    private ContractProdFlowFixture flow;
    private RequestPostProcessor signer;

    @BeforeEach
    void seed() throws Exception {
        flow = new ContractProdFlowFixture(mockMvc, jdbc, json);
        signer = flow.staff("sign", "leasing.convert");
        jdbc.update("INSERT INTO projects (id, venue_type, name, status, created_at, updated_at) VALUES (?, 'complex', ?, 'active', now(), now())",
                other, "签约铺位别的综合体" + s);
    }

    /**
     * 线索与意向都没填铺位：不带铺位、带别的综合体的、带公共区的都 400，合同与商户都不落；带本综合体商铺才签得成，看板该铺洽谈中，审批通过后标「已签待交」，
     * 同一请求重发返回同一份合同，意向自己不回写铺位。改前不带铺位也 200：第一处状态断言红。
     */
    @Test
    void intentWithoutSpaceMustPickOneOfThisComplexWhenSigning() throws Exception {
        String shop = flow.shop("lss", 80);
        String hall = flow.space("hall", "public_area", 200);
        String foreign = otherShop();
        String intent = pendingSigning(null);
        int merchants = merchants();

        rejected(sign(intent, null, "none"), "请选择签约铺位");
        rejected(sign(intent, foreign, "foreign"), NOT_ALLOWED);
        rejected(sign(intent, hall, "hall"), NOT_ALLOWED);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM contracts WHERE project_id = ?", Integer.class, flow.project)).isZero();
        assertThat(merchants()).isEqualTo(merchants);

        String contract = ok(sign(intent, shop, "ok")).path("id").asText();
        assertThat(spacesOf(contract)).containsExactly(shop);
        assertThat(jdbc.queryForObject("SELECT m.mall_block_code FROM merchants m JOIN contracts c ON c.merchant_id = m.id WHERE c.id = ?",
                String.class, contract)).as("自动建的商户档案带上铺位").isEqualTo(shop);
        assertThat(jdbc.queryForObject("SELECT intended_space_id FROM leasing_intents WHERE id = ?", String.class, intent)).isNull();
        assertThat(board(shop).path("rental_status").asText()).isEqualTo("negotiating");
        assertThat(ok(sign(intent, shop, "ok")).path("id").asText()).as("重发").isEqualTo(contract);

        flow.approveAll(flow.submit(contract));
        assertThat(board(shop).path("signed_pending_contract_id").asText()).as("已签待交").isEqualTo(contract);
    }

    /** 意向已有铺位的照用意向的，请求里带的不算。守护用例。 */
    @Test
    void intentWithSpaceIgnoresTheRequestedOne() throws Exception {
        String own = flow.shop("own", 60);
        String another = flow.shop("another", 70);
        assertThat(spacesOf(ok(sign(pendingSigning(own), another, "own")).path("id").asText())).containsExactly(own);
    }

    /**
     * 可选铺位清单：本综合体的商铺与摊位全给（建得最早、排在 500 行以后的也在，且能签），带楼层；公共区与别的综合体不出；签约人没有
     * governance.space.view 也取得到，没有 leasing.convert 403。改前没有这个接口：状态断言红。
     */
    @Test
    void signSpacesListsEveryShopAndBoothOfTheComplex() throws Exception {
        String oldest = flow.shop("oldest", 40);
        jdbc.update("UPDATE spaces SET created_at = now() - interval '900 days' WHERE id = ?", oldest);
        String booth = flow.space("booth", "booth", 10);
        String hall = flow.space("hall", "public_area", 200);
        String foreign = otherShop();
        jdbc.update("INSERT INTO spaces (id, space_name, space_type, floor_no, area_square_meter, polygon_points, status, project_id, created_at, updated_at)"
                + " SELECT ? || n, '签约清单铺位' || n, 'shop', '2F', 20, '[]'::jsonb, 'active', ?, now(), now() FROM generate_series(1, 501) n",
                "sp_lss_" + s + "_", flow.project);
        String intent = pendingSigning(null);
        String path = "/api/v1/leasing/intents/" + intent + "/sign-spaces";

        JsonNode rows = ok(get(signer, path));
        List<String> ids = new ArrayList<>();
        rows.forEach(row -> ids.add(row.path("space_id").asText()));
        assertThat(ids).hasSize(503).contains(oldest, booth).doesNotContain(hall, foreign);
        assertThat(rows.get(0).path("floor_no").asText()).isEqualTo("1F");
        assertThat(get(flow.staff("nosign", "leasing.intent.manage"), path).getStatus()).isEqualTo(403);
        assertThat(spacesOf(ok(sign(intent, oldest, "oldest")).path("id").asText())).containsExactly(oldest);
    }

    /**
     * 第 1117 条 1117-R3（ENUM:195「每个商户必须归入一种业态」；PGM:502「签约转商户自动带入联系人与联系方式、意向业态/面积/位置……」）：建线索不带意向业态、
     * 或业态不认识的 400，库里没有线索；带餐饮走完签约，自动建的商户业态是餐饮。改前不带业态也 200：第一处状态断言红。
     */
    @Test
    void leadNeedsABusinessTypeAndTheSignedMerchantTakesIt() throws Exception {
        for (String type : new String[]{null, "restaurant"}) {
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("idempotency_key", flow.key("notype"));
            body.put("contact_name", "没选业态联系人");
            body.put("source", "outbound");
            body.put("project_id", flow.project);
            body.put("intended_business_type", type);
            MockHttpServletResponse response = mockMvc.perform(MockMvcRequestBuilders.post("/api/v1/leasing/leads").with(flow.drafter)
                    .contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsString(body))).andReturn().getResponse();
            String text = response.getContentAsString(StandardCharsets.UTF_8);
            assertThat(response.getStatus()).as(text).isEqualTo(400);
            assertThat(json.readTree(text).path("message").asText()).contains("意向业态");
        }
        assertThat(jdbc.queryForObject("SELECT count(*) FROM leasing_leads WHERE project_id = ?", Integer.class, flow.project)).isZero();

        String contract = ok(sign(pendingSigning(flow.shop("type", 50)), null, "type")).path("id").asText();
        assertThat(jdbc.queryForObject("SELECT m.merchant_type FROM merchants m JOIN contracts c ON c.merchant_id = m.id WHERE c.id = ?", String.class,
                contract)).isEqualTo("catering");
    }

    // ---------- 夹具 ----------

    private String otherShop() {
        String id = "sp_lss_other_" + s;
        jdbc.update("INSERT INTO spaces (id, space_name, space_type, floor_no, area_square_meter, polygon_points, status, project_id, created_at,"
                + " updated_at) VALUES (?, '别的综合体铺位', 'shop', '1F', 30, '[]'::jsonb, 'active', ?, now(), now())", id, other);
        return id;
    }

    /** 新建线索与意向（给了铺位才填意向铺位）并逐级推进到待签约，关键阶段由直接上级确认。 */
    private String pendingSigning(String space) throws Exception {
        String lead = flow.post(flow.drafter, "/api/v1/leasing/leads", Map.of("idempotency_key", flow.key("lead"), "contact_name", "签约铺位联系人",
                "source", "outbound", "intended_business_type", "catering", "project_id", flow.project)).path("id").asText();
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("idempotency_key", flow.key("intent"));
        body.put("lead_id", lead);
        body.put("intended_space_id", space);
        body.put("rent_terms", Map.of("base_rent_cent", ContractProdFlowFixture.BASE_RENT_CENT));
        String intent = flow.post(flow.drafter, "/api/v1/leasing/intents", body).path("id").asText();
        for (String stage : List.of("requirement_confirmed", "proposal_quoted", "negotiation", "pending_signing")) {
            String review = flow.post(flow.drafter, "/api/v1/leasing/intents/" + intent + "/advance",
                    Map.of("idempotency_key", flow.key("adv"), "target_stage", stage)).path("pending_review_id").asText("");
            if (!review.isBlank() && !"null".equals(review)) {
                flow.approveAll(review);
            }
        }
        return intent;
    }

    /** 不选签约商户（自动建档）签约；space 为空时不带 space_id。 */
    private MockHttpServletResponse sign(String intent, String space, String key) throws Exception {
        LocalDate effective = ContractProdFlowFixture.businessDate().withDayOfMonth(1).plusMonths(1);
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("idempotency_key", "lss-" + key + "-" + s);
        body.put("contract_subject_id", flow.subject);
        body.put("effective_date", effective.toString());
        body.put("expiry_date", effective.plusYears(1).minusDays(1).toString());
        if (space != null) {
            body.put("space_id", space);
        }
        return mockMvc.perform(MockMvcRequestBuilders.post("/api/v1/leasing/intents/" + intent + "/sign").with(signer)
                .contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsString(body))).andReturn().getResponse();
    }

    private MockHttpServletResponse get(RequestPostProcessor who, String path) throws Exception {
        return mockMvc.perform(MockMvcRequestBuilders.get(path).with(who)).andReturn().getResponse();
    }

    private JsonNode board(String space) throws Exception {
        for (JsonNode row : flow.get(flow.drafter, "/api/v1/contracts/space-rental-status")) {
            if (space.equals(row.path("space_id").asText())) {
                return row;
            }
        }
        throw new AssertionError("看板没有这间铺位");
    }

    private List<String> spacesOf(String contract) {
        return jdbc.queryForList("SELECT space_id FROM contract_spaces WHERE contract_id = ?", String.class, contract);
    }

    private int merchants() {
        return jdbc.queryForObject("SELECT count(*) FROM merchants WHERE project_id = ?", Integer.class, flow.project);
    }

    private JsonNode ok(MockHttpServletResponse response) throws Exception {
        String text = response.getContentAsString(StandardCharsets.UTF_8);
        assertThat(response.getStatus()).as(text).isEqualTo(200);
        return json.readTree(text).path("data");
    }

    private void rejected(MockHttpServletResponse response, String message) throws Exception {
        String text = response.getContentAsString(StandardCharsets.UTF_8);
        assertThat(response.getStatus()).as(text).isEqualTo(400);
        assertThat(json.readTree(text).path("message").asText()).isEqualTo(message);
    }
}
