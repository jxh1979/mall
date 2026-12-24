package com.complex.platform.contract;

// 文件版本：V0.02

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.BDDMockito.given;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.complex.platform.analytics.LocalLlmClient;
import com.complex.platform.analytics.LocalLlmJson;
import com.complex.platform.gate.JdbcAdmissionFactRepository;
import com.complex.platform.support.WebLoginFixture;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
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
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.request.RequestPostProcessor;
import org.springframework.transaction.annotation.Transactional;

/**
 * 第 888 条 888-R7（PGM:532「对合同文本、人工录入摘要、证照/保险材料中的关键日期、责任主体……疑似缺失项给出提示」「AI 结果只作为“待人工确认建议”」；
 * PGM:531 换证更新后不再阻断；PGM:686 个人信息；规矩 36 事先知道必被拒的先写原因）：合同起草、证照录入的 AI 预填。
 * 经真实网页登录、真实授权链、原起草与原证照接口；模型用假客户端。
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
class ContractPrefillProdHttpTests {

    private static final String BASE = "/api/v1/ai-prefill/batches";
    private static final String ITEMS = "/api/v1/compliance/expiry-items";
    private static final String CONTRACT = "contract_draft";
    private static final String EXPIRY = "expiry_item";
    private static final String DRAFT = "contract.draft.manage";
    private static final String MERCHANTS = "merchant.profile.view";
    private static final String COMPANIES = "entity.binding.view";
    private static final String EXPIRY_MANAGE = "compliance.expiry_item.manage";
    private static final String NOT_FOUND = "文字里没有找到，请自己核对";
    /** 带标签的人名、住址、电话、账户，都不许落库、不许送模型。 */
    private static final String PERSONAL = "法定代表人：张小三 住所：某市某路一号 联系电话：13800000000\n开户行：某银行城东支行 账号：6222020000000000000\n";
    private static final List<String> PRIVATE = List.of("张小三", "某市某路", "13800000000", "城东支行", "6222020000000000000");

    @DynamicPropertySource
    static void masterPublicKey(DynamicPropertyRegistry registry) {
        WebLoginFixture.masterPublicKey(registry);
    }

    @MockitoBean private LocalLlmClient model;
    @Autowired private MockMvc mockMvc;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private ObjectMapper json;
    @Autowired private JdbcAdmissionFactRepository facts;

    private final String s = String.valueOf(System.nanoTime());
    /** 名称用短一点的数字后缀，免得被当成银行卡号隐去。 */
    private final String n = s.substring(s.length() - 6);
    private final String project = "prj_cdp_a_" + s;
    private final String otherProject = "prj_cdp_b_" + s;
    private final String companyName = "合同预填甲餐饮有限公司" + n;
    private final String shopName = "甲小馆" + n;
    /** 假模型的答案：合同按要找的项目名，证照按原文里的一段字；没列的不答。 */
    private final Map<String, Map<String, Object>> replies = new HashMap<>();
    private final List<String> prompts = new ArrayList<>();
    private WebLoginFixture web;
    private String company;
    private String shop;
    private int seq;

    @BeforeEach
    void seed() {
        for (String id : List.of(project, otherProject)) {
            jdbc.update("INSERT INTO projects (id, venue_type, name, status, created_at, updated_at)"
                    + " VALUES (?, 'complex', ?, 'active', now(), now())", id, "合同预填综合体" + (id.equals(project) ? "甲" : "乙") + s);
        }
        company = company(companyName, "active");
        shop = merchant(shopName, project, company);
        web = new WebLoginFixture(mockMvc, jdbc);
        given(model.available()).willReturn(true);
        given(model.suggestJson(any(), any())).willAnswer(call -> {
            prompts.add(call.getArgument(1));
            return answers(json.readTree(prompts.getLast()));
        });
    }

    // ── 合同起草 ──

    /** 全程：八项里六项有建议、理由是原句；没写的两项写明没找到、点「不要这条」照样能起草；合同上存的等于确认的，批次办完。 */
    @Test
    void contractHoldsExactlyWhatWasConfirmed() throws Exception {
        RequestPostProcessor drafter = drafter("dr");
        contractReplies();
        JsonNode batch = suggested(drafter, CONTRACT, contractText(""));
        String id = batch.path("id").asText();
        assertThat(titles(batch)).containsExactly("商户", "合同主体", "结算主体", "生效日期", "到期日期", "装修截止日", "免租起", "免租止");
        assertThat(batch.path("rows")).allSatisfy(row -> assertThat(row.path("fields").get(0).path("required").asBoolean()).isTrue());
        assertThat(picked(row(batch, "商户"), "merchant_id")).isEqualTo(shop);
        assertThat(field(row(batch, "商户"), "merchant_id").path("suggested").path("label").asText()).isEqualTo(shopName);
        assertThat(picked(row(batch, "合同主体"), "contract_subject_id")).isEqualTo(company);
        assertThat(row(batch, "合同主体").path("reason").asText()).startsWith("承租方（乙方）：" + companyName.substring(0, 5));
        assertThat(value(row(batch, "生效日期"), "effective_date")).isEqualTo("2036-01-01");
        assertThat(row(batch, "生效日期").path("reason").asText()).isEqualTo("2036年1月1日起生效，至2038年12月31日届满");
        assertThat(value(row(batch, "到期日期"), "expiry_date")).isEqualTo("2038-12-31");
        assertThat(value(row(batch, "免租起"), "rent_free_start")).isEqualTo("2036-01-01");
        assertThat(value(row(batch, "免租止"), "rent_free_end")).isEqualTo("2036-02-29");
        assertThat(row(batch, "装修截止日").path("suggest_status").asText()).isEqualTo("none");
        assertThat(row(batch, "装修截止日").path("reason").asText()).isEqualTo(NOT_FOUND);
        assertThat(row(batch, "结算主体").path("suggest_status").asText()).isEqualTo("none");
        assertThat(row(batch, "结算主体").path("reason").asText()).isEqualTo("没有找到另写的付款公司，请自己核对；没有就不要这条，按合同主体");

        List<String> wanted = List.of("商户", "合同主体", "生效日期", "到期日期", "免租起", "免租止");
        for (JsonNode row : batch.path("rows")) {
            (wanted.contains(row.path("title").asText()) ? accept(drafter, id, row, Map.of()) : skip(drafter, id, row)).andExpect(status().isOk());
        }
        submit(drafter, id).andExpect(status().isOk());
        JsonNode[] rows = wanted.stream().map(title -> row(batch, title)).toArray(JsonNode[]::new);
        report(drafter, id, "ctr_nobody", rows).andExpect(status().isBadRequest()).andExpect(jsonPath("$.message").value("没有找到起草好的合同"));

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("idempotency_key", "cdp-draft-" + s);
        body.put("merchant_id", shop);
        body.put("contract_subject_id", company);
        body.put("settlement_subject_id", company);
        body.put("effective_date", value(row(batch, "生效日期"), "effective_date"));
        body.put("expiry_date", value(row(batch, "到期日期"), "expiry_date"));
        body.put("rent_terms", Map.of("base_rent_cent", 100000, "rent_free_start", "2036-01-01", "rent_free_end", "2036-02-29"));
        body.put("project_id", project);
        body.put("space_ids", List.of(space()));
        String contract = data(send(post("/api/v1/contracts"), drafter, body).andExpect(status().isOk())).path("id").asText();
        report(drafter, id, contract, rows).andExpect(status().isOk()).andExpect(jsonPath("$.data.status").value("done"));
        assertThat(jdbc.queryForMap("SELECT merchant_id, contract_subject_id, effective_date::text AS effective_date, expiry_date::text AS expiry_date"
                + " FROM contracts WHERE id = ?", contract)).isEqualTo(Map.of("merchant_id", shop, "contract_subject_id", company,
                "effective_date", "2036-01-01", "expiry_date", "2038-12-31"));
    }

    /** 第 1134 条 1134-R2（规矩 35 不许漏）：后面又登记了 500 家店和公司，早建的照样认得到、选得到。 */
    @Test
    void contractFindsPartiesBehindFiveHundredNewerOnes() throws Exception {
        newerParties();
        contractReplies();
        JsonNode batch = suggested(drafter("dr"), CONTRACT, contractText(""));
        assertThat(row(batch, "商户").path("reason").asText()).doesNotContain("档案里没有");
        assertThat(picked(row(batch, "商户"), "merchant_id")).isEqualTo(shop);
        assertThat(picked(row(batch, "合同主体"), "contract_subject_id")).isEqualTo(company);
        assertThat(options(batch, "merchant_id")).contains(shop).hasSize(501);
        assertThat(options(batch, "contract_subject_id")).contains(company).hasSize(501);
    }

    /** 档案里没有的、已停用的公司，够不着的商户，都没有建议，理由写明是哪种；人也选不到停用的公司。 */
    @Test
    void namesThatCannotBeUsedGetNoSuggestion() throws Exception {
        RequestPostProcessor drafter = drafter("dr");
        String stopped = company("合同预填停用有限公司" + n, "suspended");
        merchant("乙综合体的店" + n, otherProject, null);
        contractReplies();
        String text = "承租方（乙方）：合同预填没有的有限公司\n租金由合同预填停用有限公司" + n + "代为付款\n商铺以乙综合体的店" + n + "名义经营\n";
        reply("商户", "乙综合体的店" + n, "商铺以乙综合体的店" + n + "名义经营");
        reply("合同主体", "合同预填没有的有限公司", "承租方（乙方）：合同预填没有的有限公司");
        reply("结算主体", "合同预填停用有限公司" + n, "租金由合同预填停用有限公司" + n + "代为付款");
        JsonNode batch = suggested(drafter, CONTRACT, text);
        for (String title : List.of("商户", "合同主体", "结算主体")) {
            assertThat(row(batch, title).path("suggest_status").asText()).as(title).isEqualTo("none");
        }
        assertThat(row(batch, "商户").path("reason").asText()).isEqualTo("档案里没有：乙综合体的店" + n);
        assertThat(row(batch, "合同主体").path("reason").asText()).isEqualTo("档案里没有：合同预填没有的有限公司");
        assertThat(row(batch, "结算主体").path("reason").asText()).isEqualTo("这家公司现在不在用：合同预填停用有限公司" + n);
        assertThat(options(batch, "contract_subject_id")).contains(company).doesNotContain(stopped);
        assertThat(options(batch, "merchant_id")).containsExactly(shop);
        accept(drafter, batch.path("id").asText(), row(batch, "合同主体"), Map.of("contract_subject_id", stopped)).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value("「合同主体」选的不在可选项里，请重新选"));
    }

    /** 2 月 30 日、「交付之日起三年」推算出来的、原句对不上的，都没有建议。 */
    @Test
    void datesNotWrittenInTheTextGetNoSuggestion() throws Exception {
        contractReplies();
        reply("生效日期", "2036-02-30", "自2036年2月30日起生效");
        reply("到期日期", "2039-01-15", "租期自交付之日起三年");
        reply("免租起", "2036-01-01", "免租期从2036年1月1日开始计算");
        String text = "承租方（乙方）：" + companyName + "\n2036年1月2日签订，自2036年2月30日起生效\n业主应于2036年1月15日前交付，租期自交付之日起三年\n免租期\n2036年1月1日至2036年2月29日\n";
        JsonNode batch = suggested(drafter("dr"), CONTRACT, text);
        for (String title : List.of("生效日期", "到期日期", "免租起")) {
            assertThat(row(batch, title).path("suggest_status").asText()).as(title).isEqualTo("none");
            assertThat(row(batch, title).path("reason").asText()).as(title).isEqualTo(NOT_FOUND);
        }
        assertThat(value(row(batch, "免租止"), "rent_free_end")).isEqualTo("2036-02-29");
    }

    /** 库里的批次和送模型的正文里没有带标签的人名、住址、手机号、账户，也没有档案名单和编号；公司全称、日期都在。 */
    @Test
    void personalInformationIsNeitherStoredNorSent() throws Exception {
        contractReplies();
        merchant("没提到的店" + n, project, company);
        RequestPostProcessor both = web.staff("usr_cdp_both_" + s, "staff", project, null, DRAFT, MERCHANTS, COMPANIES, EXPIRY_MANAGE);
        String contract = suggested(both, CONTRACT, contractText(PERSONAL)).path("id").asText();
        reply("经营者名称", license("营业执照", "营业执照", "2030-01-01", "2036-12-31", "营业期限：2030年1月1日至2036年12月31日"));
        String license = suggested(both, EXPIRY, "营业执照\n经营者名称：" + companyName + "\n经营者：张小三 营业期限：2030年1月1日至2036年12月31日\n" + PERSONAL).path("id").asText();
        String stored = jdbc.queryForObject("SELECT string_agg(rows::text || coalesce(input::text, ''), ' ') FROM ai_prefill_batches WHERE id IN (?, ?)",
                String.class, contract, license);
        String sent = String.join("\n", prompts);
        for (String text : List.of(stored, sent)) {
            assertThat(text).contains(companyName, "2036年1月1日起生效", "2036年12月31日").doesNotContain(PRIVATE);
        }
        assertThat(sent).doesNotContain(shop, company, "没提到的店", "usr_cdp_", "综合体");
    }

    /** 两万字的合同只挑主体句和日期句：主体在开头、装修截止在中间、到期和另写的付款公司、店名在后面都找得到，挑出来的各不超过 4000 字；超过十万字中文说明。 */
    @Test
    void longContractsSendOnlyThePickedSentences() throws Exception {
        contractReplies();
        reply("装修截止日", "2036-03-15", "装修须在2036年3月15日前完成");
        String filler = IntStream.range(0, 280).mapToObj(i -> "第" + i + "款乙方应当遵守商场的各项管理规定，保持商铺整洁，不得擅自改动消防设施。").collect(Collectors.joining());
        String payer = "合同预填付款投资有限公司" + n;
        String payerId = company(payer, "active");
        String bar = merchant("夜色酒吧" + n, project, company);
        reply("结算主体", payer, "租金由" + payer + "代为付款");
        reply("商户", "夜色酒吧" + n, "商户名称：夜色酒吧" + n);
        String text = contractText("").replace("经双方", filler + "装修须在2036年3月15日前完成。" + filler + "经双方") + "租金由" + payer + "代为付款\n商户名称：夜色酒吧" + n;
        assertThat(text.length()).isGreaterThan(19000);
        RequestPostProcessor drafter = drafter("dr");
        JsonNode batch = suggested(drafter, CONTRACT, text);
        assertThat(picked(row(batch, "合同主体"), "contract_subject_id")).isEqualTo(company);
        assertThat(batch.path("input").path("party_text").asText()).as("按原文次序拼回").startsWith("商铺租赁合同\n出租方（甲方）")
                .endsWith("租金由" + payer + "代为付款\n商户名称：夜色酒吧" + n);
        assertThat(picked(row(batch, "结算主体"), "settlement_subject_id")).isEqualTo(payerId);
        assertThat(picked(row(batch, "商户"), "merchant_id")).isEqualTo(bar);
        assertThat(value(row(batch, "装修截止日"), "fitout_deadline")).isEqualTo("2036-03-15");
        assertThat(value(row(batch, "到期日期"), "expiry_date")).isEqualTo("2038-12-31");
        assertThat(batch.path("input").path("party_text").asText().length()).isBetween(1, 4000);
        assertThat(batch.path("input").path("date_text").asText().length()).isBetween(1, 4000);
        assertThat(prompts).isNotEmpty().allSatisfy(prompt -> assertThat(prompt.length()).isLessThan(9000));
        send(post(BASE + "/" + batch.path("id").asText() + "/abandon"), drafter, Map.of()).andExpect(status().isOk());
        create(drafter, CONTRACT, "乙".repeat(100001)).andExpect(status().isBadRequest()).andExpect(jsonPath("$.message").value("合同文字最多 100000 字"));
    }

    /** 缺管理码、缺商户或公司的查看码：建不了，页面事先写中文原因。看别人的批次要有合同查看权。 */
    @Test
    void missingPermissionsAreExplainedInChinese() throws Exception {
        refused(staff("c1", MERCHANTS, COMPANIES), CONTRACT, "当前账号没有起草合同的权限");
        refused(staff("c2", DRAFT, COMPANIES), CONTRACT, "当前账号没有查看商户档案的权限");
        refused(staff("c3", DRAFT, MERCHANTS), CONTRACT, "当前账号没有查看业务主体和绑定的权限");
        refused(staff("c4", "compliance.expiry_item.view"), EXPIRY, "当前账号没有管理合规到期事项的权限");

        String id = data(create(drafter("dr"), CONTRACT, contractText("")).andExpect(status().isOk())).path("id").asText();
        read(staff("a1", "audit.operation_log.view"), id).andExpect(status().isForbidden()).andExpect(jsonPath("$.message").value("当前账号没有查看合同的权限"));
        read(staff("a2", "audit.operation_log.view", "contract.view"), id).andExpect(status().isOk()).andExpect(jsonPath("$.data.input").isEmpty());
    }

    /** PGM:659：操作日志查看权来自可跨项目的角色、证照查看权只在甲综合体的人，看不到乙综合体那家店自己建的批次。 */
    @Test
    void licenseBatchesOfShopsBeyondReachAreClosed() throws Exception {
        String far = merchant("乙综合体的店" + n, otherProject, null);
        String theirs = data(create(web.staff("usr_cdp_far_" + s, "staff", otherProject, far, EXPIRY_MANAGE), EXPIRY, "营业执照").andExpect(status().isOk())).path("id").asText();
        String ours = data(create(web.staff("usr_cdp_own_" + s, "staff", project, shop, EXPIRY_MANAGE), EXPIRY, "营业执照").andExpect(status().isOk())).path("id").asText();
        RequestPostProcessor auditor = staff("a3", "compliance.expiry_item.view");
        String wide = "role_cdp_wide_" + s;
        jdbc.update("INSERT INTO roles (id, role_name, description, data_scope, status, view_all_projects, created_at) VALUES (?, ?, '合同预填夹具', 'project', 'active', true, now())",
                wide, "合同预填跨综合体稽核" + s);
        jdbc.update("INSERT INTO role_permissions (role_id, permission_code) VALUES (?, 'audit.operation_log.view')", wide);
        jdbc.update("INSERT INTO user_roles (user_id, role_id) VALUES (?, ?)", "usr_cdp_a3_" + s, wide);
        read(auditor, ours).andExpect(status().isOk());
        read(auditor, theirs).andExpect(status().isForbidden()).andExpect(jsonPath("$.message").value("所选项目不在本权限可触及的项目范围内"));
    }

    // ── 证照录入 ──

    /** 三段一次粘贴得三行；取到过建议的来源记智能识别、全由人填的记人工，都已人工确认；同一条重交只登记一次。 */
    @Test
    void eachPastedLicenseBecomesOneRow() throws Exception {
        RequestPostProcessor clerk = clerk("ck");
        reply("酒类", license("酒类经营许可证", "酒类商品经营许可证", null, "2036-06-30", "有效期至2036年6月30日"));
        JsonNode batch = suggested(clerk, EXPIRY, "酒类商品经营许可证\n经营者名称：" + companyName + "\n有效期至2036年6月30日\n\n  \n看不清的一张\n\n第三张也看不清");
        String id = batch.path("id").asText();
        assertThat(titles(batch)).containsExactly("第 1 张", "第 2 张", "第 3 张");
        JsonNode first = row(batch, "第 1 张");
        assertThat(first.path("notice").asText()).isEqualTo("酒类商品经营许可证\n经营者名称：" + companyName + "\n有效期至2036年6月30日");
        assertThat(first.path("reason").asText()).isEqualTo("有效期至2036年6月30日");
        assertThat(picked(first, "merchant_id")).as("执照写的是公司，对到它的店").isEqualTo(shop);
        assertThat(picked(first, "item_type")).isEqualTo("alcohol_license");
        assertThat(value(first, "item_name")).isEqualTo("酒类商品经营许可证");
        assertThat(value(first, "valid_to")).isEqualTo("2036-06-30");
        assertThat(picked(first, "handling")).as("没有同类型的证照").isEqualTo("new");
        assertThat(field(first, "document_no").path("suggested").isNull()).isTrue();
        assertThat(row(batch, "第 2 张").path("suggest_status").asText()).isEqualTo("none");

        accept(clerk, id, first, Map.of()).andExpect(status().isOk());
        accept(clerk, id, row(batch, "第 2 张"), Map.of("merchant_id", shop, "item_type", "insurance", "item_name", "财产险", "valid_to", "2036-05-31",
                "handling", "new")).andExpect(status().isOk());
        skip(clerk, id, row(batch, "第 3 张")).andExpect(status().isOk());
        submit(clerk, id).andExpect(status().isOk());
        String made = create(clerk, "cdp-1-" + s, "alcohol_license", "酒类商品经营许可证", "2036-06-30", "ai_suggestion");
        assertThat(create(clerk, "cdp-1-" + s, "alcohol_license", "酒类商品经营许可证", "2036-06-30", "ai_suggestion")).as("重交").isEqualTo(made);
        String byHand = create(clerk, "cdp-2-" + s, "insurance", "财产险", "2036-05-31", "manual");
        report(clerk, id, byHand, first).andExpect(status().isBadRequest()).andExpect(jsonPath("$.message").value("保存的不是这一条证照"));
        report(clerk, id, made, first).andExpect(status().isOk());
        report(clerk, id, byHand, row(batch, "第 2 张")).andExpect(status().isOk()).andExpect(jsonPath("$.data.status").value("done"));
        assertThat(jdbc.queryForList("SELECT source_type || '/' || human_confirmed FROM compliance_expiry_items WHERE merchant_id = ? ORDER BY source_type",
                String.class, shop)).containsExactly("ai_suggestion/true", "manual/true");
    }

    /** 第 1134 条 1134-R2（规矩 35 不许漏）：执照写的是早建的公司，照样对到它早建的店。 */
    @Test
    void licenseFindsShopBehindFiveHundredNewerOnes() throws Exception {
        newerParties();
        reply("酒类", license("酒类经营许可证", "酒类商品经营许可证", null, "2036-06-30", "有效期至2036年6月30日"));
        JsonNode batch = suggested(clerk("ck"), EXPIRY, "酒类商品经营许可证\n经营者名称：" + companyName + "\n有效期至2036年6月30日");
        assertThat(row(batch, "第 1 张").path("reason").asText()).doesNotContain("档案里没有");
        assertThat(picked(row(batch, "第 1 张"), "merchant_id")).isEqualTo(shop);
        assertThat(options(batch, "merchant_id")).contains(shop).hasSize(501);
    }

    /** PGM:531：换证默认续期，不会留着旧的那张继续拦准入；新日期不晚于旧日期由原接口说明，改了再交；续期后那句「现到××」不变。 */
    @Test
    void renewingReplacesTheOldLicense() throws Exception {
        RequestPostProcessor clerk = clerk("ck");
        String old = item(shop, "food_license", "食品经营许可证", "2026-01-31");
        assertThat(facts.isQualificationAbnormalForMerchant(shop)).isTrue();
        reply("食品", license("食品经营许可证", "食品经营许可证", "2026-02-01", "2036-01-31", "有效期限：2026年2月1日至2036年1月31日"));
        JsonNode batch = suggested(clerk, EXPIRY, "食品经营许可证\n经营者名称：" + shopName + "\n有效期限：2026年2月1日至2036年1月31日");
        String id = batch.path("id").asText();
        JsonNode row = row(batch, "第 1 张");
        String label = "给「" + shopName + "·食品经营许可证」登记续期（现到2026年1月31日）";
        assertThat(picked(row, "handling")).isEqualTo(old);
        assertThat(field(row, "handling").path("value").path("label").asText()).isEqualTo(label);

        accept(clerk, id, row, Map.of("valid_from", "2020-01-01", "valid_to", "2026-01-31")).andExpect(status().isOk());
        submit(clerk, id).andExpect(status().isOk());
        renew(clerk, old, "2020-01-01", "2026-01-31").andExpect(status().isBadRequest()).andExpect(jsonPath("$.message").value("新的有效期止必须晚于原有效期止"));
        accept(clerk, id, row, Map.of("valid_from", "2026-02-01", "valid_to", "2036-01-31")).andExpect(status().isOk());
        submit(clerk, id).andExpect(status().isOk());
        renew(clerk, old, "2026-02-01", "2036-01-31").andExpect(status().isOk());
        report(clerk, id, old, row).andExpect(status().isOk()).andExpect(jsonPath("$.data.status").value("done"));

        assertThat(jdbc.queryForList("SELECT valid_to::text FROM compliance_expiry_items WHERE merchant_id = ? AND status = 'active'", String.class, shop))
                .containsExactly("2036-01-31");
        assertThat(facts.isQualificationAbnormalForMerchant(shop)).isFalse();
        JsonNode after = data(read(clerk, id).andExpect(status().isOk()));
        assertThat(field(row(after, "第 1 张"), "handling").path("value").path("label").asText()).isEqualTo(label);
    }

    /** 同类型有两份不同名称的，办理方式空着、不选不能确认；选的那张与商户、类型对不上，或回报成另一张，都拦下。 */
    @Test
    void ambiguousRenewalMustBeChosenByHand() throws Exception {
        RequestPostProcessor clerk = clerk("ck");
        String fire = item(shop, "insurance", "财产一切险", "2036-01-31");
        String third = item(shop, "insurance", "公众责任险", "2036-01-31");
        String food = item(shop, "food_license", "食品经营许可证", "2036-01-31");
        reply("保险单", license("保险", "雇主责任险", null, "2037-01-31", "保险期间至2037年1月31日"));
        JsonNode batch = suggested(clerk, EXPIRY, "保险单 雇主责任险\n被保险人：" + companyName + "\n保险期间至2037年1月31日");
        String id = batch.path("id").asText();
        JsonNode row = row(batch, "第 1 张");
        assertThat(picked(row, "item_type")).isEqualTo("insurance");
        assertThat(field(row, "handling").path("value").isNull()).isTrue();
        accept(clerk, id, row, Map.of()).andExpect(status().isBadRequest()).andExpect(jsonPath("$.message").value("请填办理方式"));
        accept(clerk, id, row, Map.of("handling", food)).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value("办理方式选的那张不是这家商户的这类证照"));
        accept(clerk, id, row, Map.of("handling", third)).andExpect(status().isOk());
        submit(clerk, id).andExpect(status().isOk());
        report(clerk, id, fire, row).andExpect(status().isBadRequest()).andExpect(jsonPath("$.message").value("保存的不是这一条证照"));
    }

    /** 一家公司开两家店：不替人挑，理由列出店名；写「长期」的没有到期日，点「不要这条」整批照样办完。 */
    @Test
    void unclearLicensesAreLeftToThePerson() throws Exception {
        RequestPostProcessor clerk = clerk("ck");
        String two = company("合同预填两店有限公司" + n, "active");
        merchant("两店一号" + n, project, two);
        merchant("两店二号" + n, project, two);
        reply("两店", license("营业执照", "营业执照", null, "2036-12-31", "有效期至2036年12月31日"));
        reply("长期", license("营业执照", "营业执照", null, null, "营业期限：长期"));
        JsonNode batch = suggested(clerk, EXPIRY, "营业执照\n名称：合同预填两店有限公司" + n + "\n有效期至2036年12月31日\n\n营业执照\n名称：" + companyName + "\n营业期限：长期");
        JsonNode first = row(batch, "第 1 张");
        assertThat(field(first, "merchant_id").path("suggested").isNull()).isTrue();
        assertThat(first.path("reason").asText()).startsWith("对得上的不止一家，请自己选：").contains("两店一号" + n, "两店二号" + n);
        assertThat(field(first, "handling").path("suggested").isNull()).as("商户没定，办理方式也不替人定").isTrue();
        JsonNode second = row(batch, "第 2 张");
        assertThat(field(second, "valid_to").path("suggested").isNull()).isTrue();
        assertThat(second.path("reason").asText()).isEqualTo("写的是长期有效，没有到期日，请点不要这条");
        String id = batch.path("id").asText();
        skip(clerk, id, first).andExpect(status().isOk());
        skip(clerk, id, second).andExpect(status().isOk());
        submit(clerk, id).andExpect(status().isOk()).andExpect(jsonPath("$.data.status").value("done"));
    }

    /** 商户账号只能给本店登记，看不到别家的店和证照；最高权限各综合体都看得到；段数、每段字数有上限。 */
    @Test
    void merchantAccountsSeeOnlyTheirOwnShop() throws Exception {
        String other = merchant("别家店" + n, project, company);
        item(other, "food_license", "别家食品证", "2036-01-31");
        String own = item(shop, "food_license", "食品经营许可证", "2036-01-31");
        RequestPostProcessor merchant = web.staff("usr_cdp_mer_" + s, "staff", project, shop, EXPIRY_MANAGE);
        create(merchant, EXPIRY, "证".repeat(1001)).andExpect(status().isBadRequest()).andExpect(jsonPath("$.message").value("第 1 张的文字超过 1000 字，请只贴这张证照上的字"));
        create(merchant, EXPIRY, "证\n\n".repeat(101)).andExpect(status().isBadRequest()).andExpect(jsonPath("$.message").value("一次最多 100 张证照，请分几次贴"));
        JsonNode batch = data(create(merchant, EXPIRY, "食品经营许可证").andExpect(status().isOk()));
        assertThat(options(batch, "merchant_id")).containsExactly(shop);
        assertThat(options(batch, "handling")).containsExactly("new", own);
        assertThat(options(batch, "item_type")).hasSize(9);
        assertThat(jdbc.queryForObject("SELECT merchant_id FROM ai_prefill_batches WHERE id = ?", String.class, batch.path("id").asText())).isEqualTo(shop);
        assertThat(options(data(create(clerk("ck"), EXPIRY, "食品经营许可证").andExpect(status().isOk())), "merchant_id")).containsExactlyInAnyOrder(shop, other);
        String far = merchant("乙综合体的店" + n, otherProject, null);
        // 别的测试类留下的商户联系人用它们自己的密钥加密，最高权限看全部时会解密报错；本例会回滚，先清空。
        jdbc.update("UPDATE merchants SET contact_name = NULL, contact_phone = NULL, secondary_contact_name = NULL, secondary_contact_phone = NULL");
        RequestPostProcessor master = web.master();
        for (String scene : List.of(CONTRACT, EXPIRY)) {
            assertThat(options(data(create(master, scene, "食品经营许可证").andExpect(status().isOk())), "merchant_id")).as(scene).contains(shop, other, far);
        }
    }

    // ── 夹具 ──

    private String contractText(String extra) {
        return "商铺租赁合同\n出租方（甲方）：某商业管理有限公司\n承租方（乙方）：" + companyName + "\n" + extra
                + "业主应于2036年1月15日前交付商铺；乙方以" + shopName + "店名对外经营。\n经双方授权代表签字并加盖公章后自2036年1月1日起生效，至2038年12月31日届满。\n免租期：\n2036年1月1日至2036年2月29日\n";
    }

    private void contractReplies() {
        String effective = "2036年1月1日起生效，至2038年12月31日届满";
        reply("商户", shopName, "乙方以" + shopName + "店名对外经营");
        reply("合同主体", companyName, "承租方（乙方）：" + companyName);
        reply("生效日期", "2036-01-01", effective);
        reply("到期日期", "2038-12-31", effective);
        reply("免租起", "2036-01-01", "2036年1月1日至2036年2月29日");
        reply("免租止", "2036-02-29", "2036年1月1日至2036年2月29日");
    }

    private void reply(String key, String value, String quote) {
        reply(key, Map.of("value", value, "quote", quote));
    }

    private void reply(String key, Map<String, Object> answer) {
        replies.put(key, answer);
    }

    /** 证照上的商户名照抄原文里「名称」「被保险人」后面那段。 */
    private Map<String, Object> license(String type, String name, String from, String to, String quote) {
        Map<String, Object> answer = new HashMap<>(Map.of("type", type, "name", name, "quote", quote));
        answer.put("valid_from", from);
        answer.put("valid_to", to);
        return answer;
    }

    private LocalLlmJson answers(JsonNode prompt) {
        List<Map<String, Object>> items = new ArrayList<>();
        for (JsonNode wanted : prompt.path("要找的")) {
            add(items, wanted, replies.get(wanted.path("项目").asText()));
        }
        for (JsonNode license : prompt.path("证照")) {
            String text = license.path("文字").asText();
            replies.entrySet().stream().filter(one -> one.getValue().containsKey("type") && text.contains(one.getKey())).findFirst().ifPresent(one -> {
                Map<String, Object> answer = new HashMap<>(one.getValue());
                answer.put("company", text.replaceAll("(?s).*(?:名称|被保险人)：(\\S+).*", "$1"));
                add(items, license, answer);
            });
        }
        return new LocalLlmJson(true, json.valueToTree(Map.of("items", items)), null, "假模型");
    }

    private static void add(List<Map<String, Object>> items, JsonNode asked, Map<String, Object> answer) {
        if (answer != null) {
            Map<String, Object> item = new HashMap<>(answer);
            item.put("no", asked.path("序号").asInt());
            items.add(item);
        }
    }

    private String company(String name, String status) {
        String id = "be_cdp_" + (++seq) + "_" + s;
        jdbc.update("INSERT INTO business_entities (id, entity_name, entity_role, status, created_at, updated_at)"
                + " VALUES (?, ?, 'management_company', ?, now(), now())", id, name, status);
        jdbc.update("INSERT INTO business_entity_projects (business_entity_id, project_id) VALUES (?, ?)", id, project);
        return id;
    }

    private String merchant(String name, String project, String company) {
        String id = "mch_cdp_" + (++seq) + "_" + s;
        jdbc.update("INSERT INTO merchants (id, merchant_name, merchant_type, cooperation_form, business_entity_id, project_id, status, created_at, updated_at)"
                + " VALUES (?, ?, 'catering', 'lease', ?, ?, 'active', now(), now())", id, name, company, project);
        return id;
    }

    /** 同一综合体里更晚登记的 500 家公司和 500 家店。 */
    private void newerParties() {
        jdbc.update("INSERT INTO business_entities (id, entity_name, entity_role, status, created_at, updated_at) SELECT ?::text || no, '后登记的公司' || no,"
                + " 'management_company', 'active', now() + interval '1 minute', now() FROM generate_series(1, 500) no", "be_cdp_n" + s + "_");
        jdbc.update("INSERT INTO business_entity_projects (business_entity_id, project_id) SELECT id, ? FROM business_entities WHERE id LIKE ?",
                project, "be_cdp_n" + s + "_%");
        jdbc.update("INSERT INTO merchants (id, merchant_name, merchant_type, cooperation_form, project_id, status, created_at, updated_at)"
                + " SELECT ?::text || no, '后登记的店' || no, 'catering', 'lease', ?, 'active', now() + interval '1 minute', now()"
                + " FROM generate_series(1, 500) no", "mch_cdp_n" + s + "_", project);
    }

    private String space() {
        String id = "sp_cdp_" + s;
        jdbc.update("INSERT INTO spaces (id, space_name, space_type, floor_no, area_square_meter, polygon_points, status, project_id, created_at, updated_at)"
                + " VALUES (?, ?, 'shop', '1F', 50, '[]'::jsonb, 'active', ?, now(), now())", id, "合同预填铺位" + n, project);
        return id;
    }

    private String item(String merchant, String type, String name, String validTo) {
        String id = "cei_cdp_" + (++seq) + "_" + s;
        jdbc.update("INSERT INTO compliance_expiry_items (id, subject_type, subject_id, merchant_id, item_type, item_name, valid_to, expiry_action, status,"
                + " owner_user_id, source_type, human_confirmed, created_at, updated_at) VALUES (?, 'merchant', ?, ?, ?, ?, ?, 'block_operation', 'active',"
                + " 'usr_cdp', 'manual', true, now(), now())", id, merchant, merchant, type, name, LocalDate.parse(validTo));
        return id;
    }

    private RequestPostProcessor staff(String tag, String... permissions) throws Exception {
        return web.staff("usr_cdp_" + tag + "_" + s, "staff", project, null, permissions);
    }

    private RequestPostProcessor drafter(String tag) throws Exception {
        return staff(tag, DRAFT, MERCHANTS, COMPANIES);
    }

    private RequestPostProcessor clerk(String tag) throws Exception {
        return staff(tag, EXPIRY_MANAGE);
    }

    private String create(RequestPostProcessor who, String key, String type, String name, String validTo, String source) throws Exception {
        return data(send(post(ITEMS), who, Map.of("idempotency_key", key, "subject_type", "merchant", "subject_id", shop, "merchant_id", shop, "item_type", type,
                "item_name", name, "valid_to", validTo, "owner_user_id", "usr_cdp_ck_" + s, "source_type", source, "human_confirmed", true))
                .andExpect(status().isOk())).path("id").asText();
    }

    private ResultActions renew(RequestPostProcessor who, String item, String from, String to) throws Exception {
        return send(post(ITEMS + "/" + item + "/renewal"), who, Map.of("idempotency_key", "cdp-renew-" + (++seq) + "-" + s, "valid_from", from, "valid_to", to));
    }

    /** 查能不能用、建批，两处说的原因一样。 */
    private void refused(RequestPostProcessor who, String scene, String reason) throws Exception {
        JsonNode current = data(mockMvc.perform(get(BASE + "/current").param("scene", scene).param("target", "new").with(who)).andExpect(status().isOk()));
        assertThat(current.path("can_start").asBoolean()).isFalse();
        assertThat(current.path("cannot_start_reason").asText()).isEqualTo(reason);
        create(who, scene, "合同").andExpect(status().isForbidden()).andExpect(jsonPath("$.message").value(reason));
    }

    private ResultActions create(RequestPostProcessor who, String scene, String text) throws Exception {
        return send(post(BASE), who, Map.of("scene", scene, "target", "new", "input", Map.of("text", text)));
    }

    /** 建批后照页面的做法循环取，直到没有待取的。 */
    private JsonNode suggested(RequestPostProcessor who, String scene, String text) throws Exception {
        String id = data(create(who, scene, text).andExpect(status().isOk())).path("id").asText();
        for (int i = 0; i < 20; i++) {
            JsonNode batch = data(send(post(BASE + "/" + id + "/suggest"), who, Map.of()).andExpect(status().isOk()));
            if (batch.path("pending_count").asInt() == 0) {
                return batch;
            }
        }
        throw new AssertionError("取建议没有停下来");
    }

    private ResultActions accept(RequestPostProcessor who, String id, JsonNode row, Map<String, Object> values) throws Exception {
        return send(put(BASE + "/" + id + "/rows/" + row.path("row_key").asText()), who, Map.of("decision", "accept", "values", values));
    }

    private ResultActions skip(RequestPostProcessor who, String id, JsonNode row) throws Exception {
        return send(put(BASE + "/" + id + "/rows/" + row.path("row_key").asText()), who, Map.of("decision", "skip"));
    }

    private ResultActions submit(RequestPostProcessor who, String id) throws Exception {
        return send(post(BASE + "/" + id + "/submit"), who, Map.of());
    }

    private ResultActions report(RequestPostProcessor who, String id, String result, JsonNode... rows) throws Exception {
        return send(post(BASE + "/" + id + "/submitted"), who,
                Map.of("row_keys", Arrays.stream(rows).map(row -> row.path("row_key").asText()).toList(), "result_id", result));
    }

    private ResultActions read(RequestPostProcessor who, String id) throws Exception {
        return mockMvc.perform(get(BASE + "/" + id).with(who));
    }

    private ResultActions send(MockHttpServletRequestBuilder request, RequestPostProcessor who, Map<String, Object> body) throws Exception {
        return mockMvc.perform(request.with(who).contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsString(body)));
    }

    private JsonNode data(ResultActions result) throws Exception {
        return json.readTree(result.andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8)).path("data");
    }

    private static List<String> titles(JsonNode batch) {
        List<String> titles = new ArrayList<>();
        batch.path("rows").forEach(row -> titles.add(row.path("title").asText()));
        return titles;
    }

    private static JsonNode row(JsonNode batch, String title) {
        for (JsonNode row : batch.path("rows")) {
            if (title.equals(row.path("title").asText())) {
                return row;
            }
        }
        throw new AssertionError("批次里没有 " + title);
    }

    private static JsonNode field(JsonNode row, String key) {
        for (JsonNode field : row.path("fields")) {
            if (key.equals(field.path("key").asText())) {
                return field;
            }
        }
        throw new AssertionError("这一条没有 " + key);
    }

    /** 建议的单选原值。 */
    private static String picked(JsonNode row, String key) {
        return field(row, key).path("suggested").path("value").asText();
    }

    private static String value(JsonNode row, String key) {
        return field(row, key).path("suggested").asText();
    }

    private static List<String> options(JsonNode batch, String key) {
        List<String> values = new ArrayList<>();
        for (JsonNode option : batch.path("options")) {
            if (key.equals(option.path("field_key").asText())) {
                option.path("choices").forEach(choice -> values.add(choice.path("value").asText()));
            }
        }
        return values;
    }
}
