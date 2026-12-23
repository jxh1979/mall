package com.complex.platform.settlement;

// 文件版本：V0.04

import static com.complex.platform.support.DailyCloseFixture.markRangeFinal;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.authentication;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.complex.platform.access.AccessActor;
import com.complex.platform.auth.SessionIssuer;
import com.complex.platform.common.BusinessDayResolver;
import com.complex.platform.common.LocalZone;
import com.complex.platform.support.InternalPayDayFixtures;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.charset.StandardCharsets;
import java.sql.Date;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.RequestPostProcessor;

/**
 * 第十八批 DH 段第 395 条 E1P-R4～R6 用例共用夹具：一个综合体，酒吧、面馆（餐饮）、碰碰车（游乐）、纪念品店（其他）、小吃酒吧；娱乐平台公司（通票收入归属）、
 * 城市项目公司、游乐公司、积分结算中心；六类单据直插（与生产写入同形），申请走结算配置页真实请求（蛇形键）。
 */
final class InternalPriceRetroFixture {

    static final String BASE = "/api/v1/settlement/config";

    final JdbcTemplate jdbc;
    private final MockMvc mvc;
    private final ObjectMapper json = new ObjectMapper();
    final String s = UUID.randomUUID().toString().replace("-", "").substring(0, 10);
    final String project = "prj_ipr_" + s;
    final String type = "tt_ipr_" + s;
    final String bar = "m_ipr_bar_" + s;
    final String noodle = "m_ipr_noodle_" + s;
    final String park = "m_ipr_park_" + s;
    final String shop = "m_ipr_shop_" + s;
    final String platform = "be_ipr_plat_" + s;
    final String city = "be_ipr_city_" + s;
    final String amusementCo = "be_ipr_amu_" + s;
    final String center = "be_ipr_ctr_" + s;
    private final String device = "td_ipr_" + s;
    private final RequestPostProcessor masterSession;
    final LocalDate today;
    final LocalDate from;
    private String evidence;
    private int seq;

    InternalPriceRetroFixture(JdbcTemplate jdbc, MockMvc mvc, BusinessDayResolver days) throws Exception {
        this(jdbc, mvc, days, master(), null);
    }

    /**
     * 第十八批 DN 段 R1 意见 6、7：prod 档用例传真实破窗登录的最高权限（提交、执行追溯与上传凭证都用它）与固定的追溯起始日（空＝今天前 10 天）。
     */
    InternalPriceRetroFixture(JdbcTemplate jdbc, MockMvc mvc, BusinessDayResolver days, RequestPostProcessor masterSession, LocalDate retroFrom)
            throws Exception {
        this.jdbc = jdbc;
        this.mvc = mvc;
        this.masterSession = masterSession;
        jdbc.update("INSERT INTO projects (id, venue_type, name, status, created_at, updated_at) VALUES (?, 'complex', '内部价追溯综合体', 'active',"
                + " now() - interval '400 days', now())", project);
        merchant(bar, "天台酒吧", "bar");
        merchant(noodle, "面馆", "catering");
        merchant(park, "碰碰车", "amusement");
        merchant(shop, "纪念品店", "other");
        for (String[] e : List.of(new String[] {platform, "娱乐平台公司", "management_company"}, new String[] {city, "城市项目公司", "project_company"},
                new String[] {amusementCo, "游乐公司", "management_company"}, new String[] {center, "积分结算中心", "platform"})) {
            jdbc.update("INSERT INTO business_entities (id, entity_name, entity_role, status, created_at, updated_at) VALUES (?, ?, ?, 'active', now(), now())",
                    e[0], e[1] + s, e[2]);
        }
        jdbc.update("INSERT INTO business_entity_projects (business_entity_id, project_id) VALUES (?, ?)", city, project);
        jdbc.update("INSERT INTO revenue_stream_attribution (id, project_id, revenue_stream, management_entity_id, beneficiary_kind, status, updated_by,"
                + " updated_at) VALUES (?, ?, 'all_pass_ticket', ?, 'entity', 'active', 'tester', now())", "rsa_ipr_" + s, project, platform);
        jdbc.update("INSERT INTO ticket_types (id, ticket_name, base_calendar_price_mode, stock_required, status, created_at, updated_at)"
                + " VALUES (?, '内部价追溯通票', 'fixed_price', FALSE, 'published', now(), now())", type);
        jdbc.update("INSERT INTO terminal_devices (id, device_id, device_code, terminal_type, binding_scope, bound_space_id, location_point_id, status,"
                + " bound_at, created_at, updated_at) VALUES (?, ?, ?, 'staff_work_phone', 'space', 'sp_ipr', 'pt_ipr', 'bound', now(), now(), now())",
                device, device, device);
        InternalPayDayFixtures.seed(jdbc);
        jdbc.update("""
                INSERT INTO internal_pay_day_rules (id, kind, route, statement_day, pay_slot, effective_from, status, reason, submitted_by, decided_by,
                    decided_at) VALUES (?, 'route', 'retro_adjustment', 1, 1, DATE '2000-01-01', 'approved', '测试夹具', 'fixture-finance',
                    'fixture-approver', now() + interval '1 day')""", "ipdr_ipr_" + s);
        today = days.merchantBusinessDate(project, noodle, Instant.now());
        from = retroFrom == null ? today.minusDays(10) : retroFrom;
        if (mvc != null) {
            evidence = upload();
        }
    }

    private void merchant(String id, String name, String format) {
        jdbc.update("INSERT INTO merchants (id, merchant_name, merchant_type, status, project_id, created_at, updated_at)"
                + " VALUES (?, ?, ?, 'active', ?, now() - interval '400 days', now())", id, name, format, project);
    }

    String merchantNamed(String name, String format) {
        String id = "m_ipr_" + (++seq) + "_" + s;
        merchant(id, name, format);
        return id;
    }

    // ---------- 价目 ----------

    /** 一条已生效的价目行（60 天前生效）。返回价目行编号。 */
    String item(String merchant, String code, String name, long price) {
        return version(merchant, code, name, price, today.minusDays(60), "active");
    }

    String version(String merchant, String code, String name, long price, LocalDate effectiveFrom, String status) {
        String id = "ipc_ipr_" + (++seq) + "_" + s;
        jdbc.update("""
                INSERT INTO internal_price_catalog (id, item_code, merchant_id, category, item_name, price_cent, status, is_draft, effective_from,
                    activated_at, pack_quantity, created_at, updated_at)
                VALUES (?, ?, ?, 'food', ?, ?, ?, FALSE, ?, ?, 1, now() - interval '400 days', now() - make_interval(secs => ?))""",
                id, code, merchant, name, price, status, effectiveFrom == null ? null : Date.valueOf(effectiveFrom),
                effectiveFrom == null ? null : Timestamp.from(effectiveFrom.atStartOfDay(LocalZone.ID).toInstant()), 1000 - seq);
        return id;
    }

    /** 同一条目今天起换新价：旧的生效行停用，新行生效（启用时刻一小时前）。返回新价目行编号。 */
    String reprice(String code, long price) {
        java.util.Map<String, Object> old = jdbc.queryForMap("SELECT merchant_id, item_name FROM internal_price_catalog WHERE item_code = ?"
                + " AND is_draft = FALSE ORDER BY updated_at DESC LIMIT 1", code);
        jdbc.update("UPDATE internal_price_catalog SET status = 'inactive' WHERE item_code = ? AND is_draft = FALSE AND status = 'active'", code);
        String id = version((String) old.get("merchant_id"), code, (String) old.get("item_name"), price, today, "active");
        jdbc.update("UPDATE internal_price_catalog SET activated_at = now() - interval '1 hour', updated_at = now() WHERE id = ?", id);
        return id;
    }

    // ---------- 单据 ----------

    /** 北京时间 day 当日 hour 点。 */
    static Instant at(LocalDate day, int hour) {
        return day.atTime(hour, 0).atZone(LocalZone.ID).toInstant();
    }

    /** 一张票下一条权益与它的一次成功核销（exclusive 非空＝指定该店）。返回核销编号。 */
    String verification(String merchant, String entry, long price, Instant at, String exclusive) {
        String n = (++seq) + "_" + s;
        String order = "o_ipr_" + n;
        jdbc.update("""
                INSERT INTO ticket_orders (id, order_no, ticket_type_id, quantity, sales_channel, amount_cent, currency, pay_status, issue_status, status,
                    created_at, updated_at, project_id, paid_at) VALUES (?, ?, ?, 1, 'app', 10000, 'CNY', 'paid', 'issued', 'created', ?, ?, ?, ?)""",
                order, "IPR" + n, type, Timestamp.from(at), Timestamp.from(at), project, Timestamp.from(at));
        String template = "et_ipr_" + n;
        jdbc.update("INSERT INTO entitlement_templates (id, name, entitlement_type, default_total_times, default_value_cent, status, merchant_id,"
                + " created_at, updated_at) VALUES (?, '权益', 'meal', 1, 0, 'active', ?, now(), now())", template, merchant);
        String ent = "ent_ipr_" + n;
        jdbc.update("""
                INSERT INTO issued_entitlements (id, ticket_type_id, order_id, entitlement_template_id, entitlement_code, entitlement_type, merchant_id,
                    total_times, used_times, status, valid_from, valid_to, created_at, updated_at, allocated_revenue_cent, exclusive_merchant_id)
                VALUES (?, ?, ?, ?, ?, 'meal', ?, 1, 1, 'active', ?, ?, now(), now(), ?, ?)""", ent, type, order, template, ent, merchant,
                Timestamp.from(at.minusSeconds(86_400)), Timestamp.from(at.plusSeconds(86_400L * 30)), price, exclusive);
        String v = "v_ipr_" + n;
        jdbc.update("""
                INSERT INTO ticket_verifications (id, verification_no, entitlement_id, entitlement_code, credential_type, credential_payload, device_id,
                    point_id, status, created_at, merchant_id, settlement_price_cent, settlement_catalog_entry_id)
                VALUES (?, ?, ?, ?, 'qr', 'p', ?, 'pt_ipr', 'success', ?, ?, ?, ?)""", v, "HX" + n, ent, ent, device, Timestamp.from(at), merchant,
                price, entry);
        return v;
    }

    /** 通票送酒：核销与对酒吧的原应付（pass_drink_settlement）。 */
    String drink(String merchant, String entry, long price, Instant at) {
        String v = verification(merchant, entry, price, at, null);
        payable("arap_ipr_d_" + v, merchant, "pass_drink_settlement", v, price, merchant);
        return v;
    }

    /** 指定本店的套餐：核销与它的结算记录（ST-VS-核销号）；share 非空＝有价（域份额）。 */
    String exclusive(String merchant, String entry, long amount, Long share, Instant at) {
        String v = verification(merchant, entry, amount, at, merchant);
        jdbc.update("""
                INSERT INTO settlement_transactions (id, transaction_no, transaction_type, entitlement_id, entitlement_type, verified_count, total_times,
                    allocated_revenue_cent, verified_amount_cent, beneficiary_type, merchant_id, project_id, settlement_status, entitlement_valid_to,
                    exclusive_merchant_id, domain_share_cent, business_at, created_at, updated_at)
                SELECT ?, ?, 'verification_settled', e.id, 'meal', 1, 1, ?, ?, 'merchant', ?, ?, 'posted', e.valid_to, ?, ?, ?, ?, ?
                  FROM ticket_verifications t JOIN issued_entitlements e ON e.id = t.entitlement_id WHERE t.id = ?""",
                "st_ipr_" + v, "ST-VS-" + v, amount, amount, merchant, project, merchant, share, Timestamp.from(at), Timestamp.from(at),
                Timestamp.from(at), v);
        return v;
    }

    /** 游乐入场结算行（settled）。返回结算行编号。 */
    String amusement(String merchant, String entry, long amount, LocalDate day) {
        String v = verification(merchant, entry, amount, at(day, 14), null);
        String id = "adsl_ipr_" + v;
        jdbc.update("""
                INSERT INTO amusement_domain_settlement_lines (id, verification_id, kind, amusement_project_id, project_id, provider_merchant_id,
                    payer_entity_id, amount_cent, price_catalog_entry_id, business_at, business_date)
                VALUES (?, ?, 'settled', ?, ?, ?, ?, ?, ?, ?, ?)""", id, v, "ap_ipr_" + s, project, merchant, amusementCo, amount, entry,
                Timestamp.from(at(day, 14)), Date.valueOf(day));
        return id;
    }

    /** 故障补偿重给的一份：bearer 决定补偿的公司；对提供方挂了原应付。返回履约编号。 */
    String compensation(String merchant, String entry, long amount, String bearer, Instant at) {
        String v = verification(merchant, entry, amount, at, null);
        String n = (++seq) + "_" + s;
        jdbc.update("INSERT INTO amusement_park_wide_faults (id, project_id, status, reason, initiated_by, initiated_role, initiated_at)"
                + " VALUES (?, ?, 'lifted', '全园停电', 'usr_ipr', 'amusement_head', now())", "pwf_ipr_" + n, project);
        jdbc.update("""
                INSERT INTO amusement_fault_compensation_batches (id, fault_id, project_id, status, reason, bearer_company_id, validity_days,
                    window_from, window_to, initiated_by, initiated_role, initiated_at)
                VALUES (?, ?, ?, 'issued', '全园停电补偿', ?, 30, now() - interval '20 days', now() - interval '19 days', 'usr_ipr', 'amusement_head', now())""",
                "afcb_ipr_" + n, "pwf_ipr_" + n, project, bearer);
        String ent = jdbc.queryForObject("SELECT entitlement_id FROM ticket_verifications WHERE id = ?", String.class, v);
        jdbc.update("INSERT INTO amusement_fault_compensation_items (id, batch_id, fault_id, project_id, entitlement_id, kind, status)"
                + " VALUES (?, ?, ?, ?, ?, 'full_reissue', 'used')", "afci_ipr_" + n, "afcb_ipr_" + n, "pwf_ipr_" + n, project, ent);
        String f = "acf_ipr_" + n;
        String item = "arap_ipr_c_" + n;
        payable(item, merchant, "compensation_fulfillment", f, amount, null);
        jdbc.update("""
                INSERT INTO amusement_compensation_fulfillments (id, item_id, batch_id, entitlement_id, verification_id, project_id, bearer_company_id,
                    provider_merchant_id, settlement_price_cent, price_catalog_entry_id, payable_item_id, fulfilled_at)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)""", f, "afci_ipr_" + n, "afcb_ipr_" + n, ent, v, project, bearer, merchant, amount, entry,
                item, Timestamp.from(at));
        return f;
    }

    /** 积分兑换券：发券锁价；redeemed 为真时已核销并挂了原应付（出钱公司＝结算中心）。返回券编号。 */
    String pointsVoucher(String merchant, String code, String entry, long price, LocalDate issueDay, boolean redeemed) {
        String n = (++seq) + "_" + s;
        String definition = definition(merchant, code, price, n);
        String i = "vi_ipr_" + n;
        Instant issued = at(issueDay, 12);
        jdbc.update("""
                INSERT INTO voucher_instances (id, definition_id, customer_id, code, source_type, status, issued_at, expires_at, redeemed_at,
                    settlement_price_cent, settlement_catalog_entry_id, settlement_issue_date)
                VALUES (?, ?, 'cus_ipr', ?, 'points_redemption', ?, ?, now() + interval '30 days', ?, ?, ?, ?)""", i, definition, "Q" + n,
                redeemed ? "redeemed" : "issued", Timestamp.from(issued), redeemed ? Timestamp.from(issued.plusSeconds(3600)) : null, price, entry,
                Date.valueOf(issueDay));
        if (redeemed) {
            redemption(i, definition, merchant, price, issueDay, center);
        }
        return i;
    }

    /** 积分券此刻按 price 核销（执行之后核销用）。 */
    void redeem(String instance, long price, LocalDate day) {
        Object[] d = jdbc.queryForObject("SELECT i.definition_id, d.merchant_id FROM voucher_instances i JOIN voucher_definitions d ON d.id = i.definition_id"
                + " WHERE i.id = ?", (rs, n) -> new Object[] {rs.getString(1), rs.getString(2)}, instance);
        jdbc.update("UPDATE voucher_instances SET status = 'redeemed', redeemed_at = now() WHERE id = ?", instance);
        redemption(instance, (String) d[0], (String) d[1], price, day, center);
    }

    /** 营销赠券在 day 按内部结算价核销（不锁价、出钱公司空）。返回核销记录编号。 */
    String giftVoucher(String merchant, String code, long amount, LocalDate day) {
        return giftVoucher(merchant, code, amount, day, null);
    }

    /** 同上，出钱公司＝payer（第 531 条，券定义的出资公司）。 */
    String giftVoucher(String merchant, String code, long amount, LocalDate day, String payer) {
        String n = (++seq) + "_" + s;
        String definition = definition(merchant, code, amount, n);
        String i = "vi_ipr_" + n;
        jdbc.update("""
                INSERT INTO voucher_instances (id, definition_id, customer_id, code, source_type, status, issued_at, redeemed_at)
                VALUES (?, ?, 'cus_ipr', ?, 'marketing_grant', 'redeemed', ?, ?)""", i, definition, "G" + n, Timestamp.from(at(day, 10)),
                Timestamp.from(at(day, 12)));
        return redemption(i, definition, merchant, amount, day, payer);
    }

    private String definition(String merchant, String code, long price, String n) {
        String id = "vd_ipr_" + n;
        jdbc.update("""
                INSERT INTO voucher_definitions (id, name, voucher_kind, redeem_method, settlement_mode, merchant_id, face_value_cent, internal_price_cent,
                    catalog_item_code, status) VALUES (?, ?, 'merchant_discount', 'in_store_staff', 'internal_price', ?, ?, ?, ?, 'active')""",
                id, "内部价券" + n, merchant, price, price, code);
        return id;
    }

    private String redemption(String instance, String definition, String merchant, long amount, LocalDate day, String payer) {
        String id = "vrr_ipr_" + instance;
        String item = "arap_ipr_v_" + instance;
        payable(item, merchant, "partner_voucher", id, amount, null);
        jdbc.update("""
                INSERT INTO voucher_redemption_records (id, voucher_instance_id, definition_id, voucher_kind, customer_id, merchant_id, redeem_method,
                    settlement_mode, settlement_amount_cent, ar_ap_item_id, redeemed_at, business_date, payer_entity_id)
                VALUES (?, ?, ?, 'merchant_discount', 'cus_ipr', ?, 'in_store_staff', 'internal_price', ?, ?, ?, ?, ?)""", id, instance, definition,
                merchant, amount, item, Timestamp.from(at(day, 12)), Date.valueOf(day), payer);
        return id;
    }

    void payable(String id, String counterparty, String sourceType, String sourceId, long amount, String merchant) {
        jdbc.update("""
                INSERT INTO ar_ap_items (id, item_no, direction, counterparty_id, source_type, source_id, amount_cent, paid_amount_cent, unpaid_amount_cent,
                    currency, due_date, accounting_period, status, created_at, updated_at, merchant_id, project_id)
                VALUES (?, ?, 'payable', ?, ?, ?, ?, 0, ?, 'CNY', current_date + 30, to_char(current_date, 'YYYY-MM'), 'pending_payment', now(), now(), ?, ?)""",
                id, id, counterparty, sourceType, sourceId, amount, amount, merchant, project);
    }

    // ---------- 申请 ----------

    /** 范围各店各日都标最终（酒吧查本店、其余查综合体）。 */
    void allFinal() {
        markRangeFinal(jdbc, "project", project, from.minusDays(1), today);
        markRangeFinal(jdbc, "bar", bar, from.minusDays(1), today);
    }

    ResultActions submit(RequestPostProcessor who, String configId) throws Exception {
        return submit(who, configId, null);
    }

    /** retroTo 为空＝截止日不填（默认生效起始日期前一天）。 */
    ResultActions submit(RequestPostProcessor who, String configId, LocalDate retroTo) throws Exception {
        return mvc.perform(post(BASE + "/retro-applications").with(who).contentType(MediaType.APPLICATION_JSON).content("""
                {"idempotency_key": "%s", "config_type": "internal_price_item", "config_id": "%s", "retro_from": "%s", "retro_to": %s,
                 "reason_category": "late_contract", "reason": "内部结算价谈定晚于起始日", "evidence_attachment_ids": ["%s"]}"""
                .formatted(key(), configId, from, retroTo == null ? "null" : "\"" + retroTo + "\"", evidence)));
    }

    ResultActions execute(RequestPostProcessor who, String id) throws Exception {
        return mvc.perform(post(BASE + "/retro-applications/" + id + "/execute").with(who).contentType(MediaType.APPLICATION_JSON)
                .content("{\"idempotency_key\": \"" + key() + "\"}"));
    }

    /** 最高权限本人提交并执行。返回申请编号。 */
    String run(String configId) throws Exception {
        String id = read(submit(masterSession, configId).andExpect(status().isOk())).path("data").path("id").asText();
        execute(masterSession, id).andExpect(status().isOk());
        return id;
    }

    JsonNode detail(RequestPostProcessor who, String id) throws Exception {
        return read(mvc.perform(get(BASE + "/retro-applications/" + id).with(who)).andExpect(status().isOk())).path("data");
    }

    JsonNode read(ResultActions result) throws Exception {
        return json.readTree(result.andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8));
    }

    /** 本申请挂的追溯台账「方向|来源|金额|对方」。 */
    List<String> ledger(String app) {
        return jdbc.queryForList("SELECT i.direction || '|' || i.source_type || '|' || i.amount_cent || '|' || i.counterparty_id FROM ar_ap_items i"
                + " JOIN settlement_config_retro_ledger l ON l.ar_ap_item_id = i.id WHERE l.application_id = ? AND l.entry = 'adjust'"
                + " AND i.origin_item_id IS NULL", String.class, app);
    }

    private String key() {
        return "ipr-" + (++seq) + "-" + s;
    }

    private String upload() throws Exception {
        String body = mvc.perform(multipart("/api/v1/evidence/attachments/upload")
                        .file(new MockMultipartFile("file", "price.pdf", "application/pdf", "%PDF-1.4 ipr".getBytes(StandardCharsets.UTF_8)))
                        .param("business_type", "settlement_config_retro_application").with(masterSession))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        return json.readTree(body).path("data").path("id").asText();
    }

    static RequestPostProcessor master() {
        AccessActor actor = new AccessActor(SessionIssuer.MASTER_USER_ID, SessionIssuer.MASTER_USERNAME, SessionIssuer.MASTER_ACCOUNT_TYPE,
                "platform-company", null, "active");
        return request -> {
            request.addHeader("X-Terminal-Type", "web");
            return authentication(new UsernamePasswordAuthenticationToken(actor, null,
                    List.of(new SimpleGrantedAuthority("ROLE_P0_STAFF")))).postProcessRequest(request);
        };
    }
}
