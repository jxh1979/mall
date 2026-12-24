package com.complex.platform.settlement;

// 文件版本：V0.02

import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.authentication;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.complex.platform.access.AccessActor;
import com.complex.platform.amusement.AmusementBusinessDayTestFixture;
import com.complex.platform.auth.SessionIssuer;
import com.complex.platform.common.BusinessDayResolver;
import com.complex.platform.common.LocalZone;
import com.complex.platform.governance.review.SupervisorReviewApprovalRequest;
import com.complex.platform.governance.review.SupervisorReviewService;
import com.complex.platform.support.StaffRequestFixture;
import com.complex.platform.ticketing.SettlementSettledEvent;
import com.complex.platform.ticketing.TicketRewardFacts;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.charset.StandardCharsets;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.util.AopTestUtils;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders;
import org.springframework.test.web.servlet.request.RequestPostProcessor;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * 第十八批 DH 段第 395 条 E1-RF1～E1-RF6 用例共用夹具：综合体、酒吧与游乐、通路费各版、付清的票款与付款时固化的通路费、出票（池快照与分摊记账走真实
 * 监听）、核销（真实消费者）、追溯与追溯激励的真实请求。表行都随测试事务回滚；综合体与商户当时建档（建档前的营业日不查最终）。
 */
final class RouteFeeRetroFixture {

    static final String BASE = "/api/v1/settlement/config";

    final JdbcTemplate jdbc;
    private final MockMvc mvc;
    private final ApplicationEventPublisher events;
    private final SettlementSettledConsumer settled;
    private final RouteFeeShares shares;
    private final SupervisorReviewService reviews;
    private final PlatformTransactionManager transactions;
    private final ObjectMapper json = new ObjectMapper();
    final String s = UUID.randomUUID().toString().replace("-", "").substring(0, 10);
    final String project = "prj_rf395_" + s;
    final String type = "tt_rf395_" + s;
    final StaffRequestFixture staffs;
    final RequestPostProcessor staff;
    final RequestPostProcessor finance;
    final LocalDate today;
    String evidence;
    private int seq;

    RouteFeeRetroFixture(JdbcTemplate jdbc, MockMvc mvc, ApplicationEventPublisher events, SettlementSettledConsumer settled,
                         RouteFeeShares shares, SupervisorReviewService reviews, PlatformTransactionManager transactions,
                         BusinessDayResolver businessDays) throws Exception {
        this.jdbc = jdbc;
        this.mvc = mvc;
        this.events = events;
        this.settled = settled;
        this.shares = shares;
        this.reviews = reviews;
        this.transactions = transactions;
        jdbc.update("INSERT INTO projects (id, venue_type, name, status, created_at, updated_at) VALUES (?, 'complex', '通路费追溯综合体', 'active', now(), now())",
                project);
        jdbc.update("""
                INSERT INTO ticket_types (id, ticket_name, base_calendar_price_mode, stock_required, status, created_at, updated_at)
                VALUES (?, '通路费追溯通票', 'fixed_price', FALSE, 'published', now(), now())""", type);
        // 本综合体本票种门票综合服务费 0（别的扣项只按各例自己配的）。
        jdbc.update("""
                INSERT INTO comprehensive_service_fee_configs (id, project_id, merchant_id, ticket_type_id, fee_bps, monthly_cap_amount_cent, status, is_draft)
                VALUES (?, ?, NULL, ?, 0, NULL, 'active', FALSE)""", "csfc_rf395_" + s, project, type);
        staffs = new StaffRequestFixture(jdbc);
        staff = staffs.staff("usr_rf395_cfg_" + s, "staff", project, null, "settlement.config.manage", "settlement.config.view");
        // 1135-R2：全国通用的配置要有全部项目范围，角色勾「可以查看全部项目」。
        jdbc.update("UPDATE roles SET view_all_projects = TRUE WHERE id = ?", "role_usr_rf395_cfg_" + s);
        finance = staffs.staff("usr_rf395_fin_" + s, "staff", project, null, "finance.ar_ap.manage");
        today = businessDays.businessDate(project, null, Instant.now());
        if (mvc != null) {
            evidence = upload();
        }
    }

    // ---------- 主数据 ----------

    String merchant(String label, String format) {
        String id = "m_rf395_" + label + "_" + s;
        jdbc.update("INSERT INTO merchants (id, merchant_name, merchant_type, status, project_id, created_at, updated_at)"
                + " VALUES (?, ?, ?, 'active', ?, now(), now())", id, "通路费追溯" + label, format, project);
        return id;
    }

    /** 本综合体微信通路费一版（fee_layer＝route）；active 的启用时刻由触发器记。 */
    String route(int bps, int versionNo, String status, LocalDate effectiveFrom) {
        return route("wechat", bps, versionNo, status, effectiveFrom);
    }

    String route(String channel, int bps, int versionNo, String status, LocalDate effectiveFrom) {
        String id = "cfc_rf395_" + (++seq) + "_" + s;
        jdbc.update("""
                INSERT INTO channel_fee_configs (id, project_id, channel, fee_bps, effective_from, status, is_draft, fee_layer, version_no)
                VALUES (?, ?, ?, ?, ?, ?, FALSE, 'route', ?)""", id, project, channel, bps, effectiveFrom, status, versionNo);
        return id;
    }

    /** 本综合体一版已发布分账方案（出厂档位）与第一段 bar 固定 fixed（每份），一年前生效。 */
    String scheme(String bar, long fixed) {
        String id = "tdsv_rf395_" + (++seq) + "_" + s;
        Instant effective = Instant.now().minusSeconds(86_400L * 400);
        jdbc.update("INSERT INTO ticket_distribution_scheme_versions (id, project_id, status, notified_at, effective_at) VALUES (?, ?, 'notified', ?, ?)",
                id, project, Timestamp.from(effective.minusSeconds(86_400L * 31)), Timestamp.from(effective));
        jdbc.update("""
                INSERT INTO ticket_distribution_participant_tiers (version_id, participant_count, rank_no, share_bps)
                SELECT ?, participant_count, rank_no, share_bps FROM ticket_distribution_participant_tiers
                 WHERE version_id = 'tdsv_factory' AND participant_count <= 3""", id);
        jdbc.update("INSERT INTO ticket_distribution_first_segment_rows (version_id, merchant_id, rule_type, per_guest_cent, fixed_amount_cent)"
                + " VALUES (?, ?, 'fixed', NULL, ?)", id, bar, fixed);
        return id;
    }

    /** 本综合体本票种每张票的赠送权益预估成本。 */
    void giftCost(long perTicket) {
        jdbc.update("""
                INSERT INTO pass_gift_cost_configs (id, project_id, ticket_type_id, prededuct_mode, ticket_gift_amount_cent,
                    monthly_cap_amount_cent, status, is_draft, updated_by)
                VALUES (?, ?, ?, 'by_ticket_amount', ?, NULL, 'active', FALSE, 'tester')""", "pgc_rf395_" + s, project, type, perTicket);
    }

    // ---------- 票款与票 ----------

    /** 已付清的订单与一笔付款时固化的通路费；本单销售渠道费同真实付款链固化（官方渠道不扣）。返回订单号。 */
    String order(Instant paidAt, long amount, long fee, String configId) {
        String id = orderOnly(paidAt, amount);
        pay(id, "wechat", amount, fee, configId, paidAt);
        return id;
    }

    /** 已付清的订单（付款另记）；本单销售渠道费同真实付款链固化。 */
    String orderOnly(Instant paidAt, long amount) {
        String id = "o_rf395_" + (++seq) + "_" + s;
        Timestamp at = Timestamp.from(paidAt);
        jdbc.update("""
                INSERT INTO ticket_orders (id, order_no, ticket_type_id, quantity, sales_channel, amount_cent, currency, pay_status,
                    issue_status, status, created_at, updated_at, project_id, paid_at)
                VALUES (?, ?, ?, 1, 'app', ?, 'CNY', 'paid', 'issued', 'created', ?, ?, ?, ?)""", id, "RF" + seq + s, type, amount, at, at, project, at);
        shares.fixSalesChannelFee(id);
        return id;
    }

    /** 本单一笔付款与付款时固化的通路费。返回付款编号。 */
    String pay(String order, String channel, long amount, long fee, String configId, Instant fixedAt) {
        String pay = "pi_rf395_" + (++seq) + "_" + s;
        jdbc.update("""
                INSERT INTO ticket_payment_intents (id, business_order_type, business_order_id, amount_cent, currency, channel,
                    status, created_at, updated_at) VALUES (?, 'ticket_order', ?, ?, 'CNY', ?, 'succeeded', ?, ?)""",
                pay, order, amount, channel, Timestamp.from(fixedAt), Timestamp.from(fixedAt));
        jdbc.update("""
                INSERT INTO ticket_payment_route_fees (payment_intent_id, order_id, project_id, payment_channel, amount_cent, fee_cent, config_id, fixed_at)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?)""", pay, order, project, channel, amount, fee, configId, Timestamp.from(fixedAt));
        return pay;
    }

    /** 一张父票：people 人、各权益 times 次；parts 为商户 → 份额（酒吧入场、游乐 amusement_entry）。返回票号。 */
    String ticket(String order, int people, int times, Map<String, Long> parts) {
        String ticket = "tk_" + order;
        Timestamp at = jdbc.queryForObject("SELECT paid_at FROM ticket_orders WHERE id = ?", Timestamp.class, order);
        jdbc.update("""
                INSERT INTO ticket_instances (id, ticket_no, order_id, ticket_type_id, seq_in_order, num_people, total_times, status, created_at, updated_at)
                VALUES (?, ?, ?, ?, 1, ?, ?, 'active', ?, ?)""", ticket, "NO" + ticket, order, type, people, times, at, at);
        parts.forEach((merchant, allocated) -> entitlement(order, ticket, merchant, times, allocated, at));
        return ticket;
    }

    String entitlement(String order, String ticket, String merchant, int times, long allocated, Timestamp at) {
        String format = jdbc.queryForObject("SELECT merchant_type FROM merchants WHERE id = ?", String.class, merchant);
        return entitlement("ent_" + ticket + "_" + merchant, "bar".equals(format) ? "entry" : "amusement_entry", order, ticket, merchant, times,
                allocated, at);
    }

    /** 一条权益（人份 1，未用）。 */
    String entitlement(String id, String entType, String order, String ticket, String merchant, int times, long allocated, Timestamp at) {
        String template = "et_rf395_" + (++seq) + "_" + s;
        jdbc.update("""
                INSERT INTO entitlement_templates (id, name, entitlement_type, default_total_times, default_value_cent, status,
                    merchant_id, created_at, updated_at) VALUES (?, '入场', ?, ?, 0, 'active', ?, now(), now())""", template, entType, times, merchant);
        jdbc.update("""
                INSERT INTO issued_entitlements (id, ticket_type_id, order_id, entitlement_template_id, entitlement_code,
                    entitlement_type, merchant_id, total_times, used_times, status, valid_from, valid_to, created_at, updated_at,
                    allocated_revenue_cent, parent_ticket_id, slot_index)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, 0, 'active', ?, ?, now(), now(), ?, ?, 1)""",
                id, type, order, template, id, entType, merchant, times, at, Timestamp.from(at.toInstant().plusSeconds(86_400L * 30)),
                allocated, ticket);
        return id;
    }

    /** 出票：池快照与分摊记账走真实监听。 */
    void issue(String order) {
        events.publishEvent(new TicketRewardFacts.Issued(order));
    }

    /** 某家第 used 次核销（本次核销额由消费者按次数拆）。返回事实编号。 */
    String verify(String ticket, String merchant, int used, Instant at) {
        Map<String, Object> e = jdbc.queryForMap("SELECT order_id, entitlement_type, total_times, allocated_revenue_cent FROM issued_entitlements"
                + " WHERE id = ?", "ent_" + ticket + "_" + merchant);
        jdbc.update("UPDATE issued_entitlements SET used_times = ? WHERE id = ?", used, "ent_" + ticket + "_" + merchant);
        String vid = "v_rf395_" + (++seq) + "_" + s;
        // 生产在提交后另开事务跑（REQUIRES_NEW）；这里直调本体，留在测试事务里看得到夹具。
        SettlementSettledConsumer target = AopTestUtils.getUltimateTargetObject(settled);
        target.onSettlementSettled(new SettlementSettledEvent(vid, at, "ent_" + ticket + "_" + merchant, (String) e.get("order_id"), type,
                (String) e.get("entitlement_type"), merchant, ((Number) e.get("total_times")).intValue(), used, 1,
                ((Number) e.get("allocated_revenue_cent")).longValue(), at.plusSeconds(86_400L * 30), null, null, null, project, ticket));
        return "st_vs_" + vid;
    }

    /** 另一份已执行的追溯在某池快照记下的差额（夹具直插，executed_at 一分钟前）。返回申请编号。 */
    String executedDelta(String component, String targetType, String target, String order, long delta) {
        String app = "scra_rf395_x" + (++seq) + "_" + s;
        jdbc.update("INSERT INTO settlement_config_retro_applications (id, config_type, config_id, retro_from, retro_to, reason, status,"
                + " submitted_by, reason_category, fee_label) VALUES (?, 'pass_gift_cost', 'pgc_default', DATE '2007-01-01', DATE '2007-01-31',"
                + " '别的追溯', 'executed', 'usr_rf395', 'late_contract', '赠送权益预估成本')", app);
        jdbc.update("""
                INSERT INTO ticket_retro_deltas (application_id, round_no, component, target_type, target_id, order_id, delta_cent, executed_at)
                VALUES (?, 1, ?, ?, ?, ?, ?, clock_timestamp() - interval '1 minute')""", app, component, targetType, target, order, delta);
        return app;
    }

    /** 「追溯补退」retro_adjustment 付账日规则（执行要用）。 */
    void retroRoute() {
        com.complex.platform.support.InternalPayDayFixtures.seed(jdbc);
        jdbc.update("""
                INSERT INTO internal_pay_day_rules (id, kind, route, statement_day, pay_slot, effective_from, status, reason, submitted_by,
                    decided_by, decided_at)
                VALUES (?, 'route', 'retro_adjustment', 1, 1, DATE '2000-01-01', 'approved', '测试夹具', 'fixture-finance', 'fixture-approver',
                    now() - interval '1 day')""", "ipdr_rf395_" + s);
    }

    static Instant at(LocalDate day, int hour) {
        return day.atTime(hour, 0).atZone(LocalZone.ID).toInstant();
    }

    static Map<String, Long> parts(Object... pairs) {
        Map<String, Long> out = new LinkedHashMap<>();
        for (int i = 0; i < pairs.length; i += 2) {
            out.put((String) pairs[i], ((Number) pairs[i + 1]).longValue());
        }
        return out;
    }

    // ---------- 请求 ----------

    ResultActions submit(RequestPostProcessor who, String configId, LocalDate from) throws Exception {
        return mvc.perform(post(BASE + "/retro-applications").with(who).contentType(MediaType.APPLICATION_JSON).content("""
                {"idempotency_key": "%s", "config_type": "channel_fee", "config_id": "%s", "retro_from": "%s",
                 "reason_category": "entry_error", "reason": "录错", "evidence_attachment_ids": ["%s"]}"""
                .formatted(key(), configId, from, evidence)));
    }

    /** 带截止日期（空＝生效前一天）与勾选综合体（全平台版本用）的提交。 */
    ResultActions submit(RequestPostProcessor who, String configId, LocalDate from, LocalDate to, String... projects) throws Exception {
        String chosen = projects.length == 0 ? "null" : "[\"" + String.join("\", \"", projects) + "\"]";
        return mvc.perform(post(BASE + "/retro-applications").with(who).contentType(MediaType.APPLICATION_JSON).content("""
                {"idempotency_key": "%s", "config_type": "channel_fee", "config_id": "%s", "retro_from": "%s", "retro_to": %s,
                 "project_ids": %s, "reason_category": "entry_error", "reason": "录错", "evidence_attachment_ids": ["%s"]}"""
                .formatted(key(), configId, from, to == null ? "null" : "\"" + to + "\"", chosen, evidence)));
    }

    ResultActions incentive(RequestPostProcessor who, String configId, LocalDate from) throws Exception {
        return mvc.perform(post(BASE + "/retro-incentive-applications").with(who).contentType(MediaType.APPLICATION_JSON).content("""
                {"idempotency_key": "%s", "config_type": "channel_fee", "config_id": "%s", "retro_from": "%s",
                 "project_ids": ["%s"], "reason": "合同晚签补扣"}""".formatted(key(), configId, from, project)));
    }

    ResultActions decide(RequestPostProcessor who, String id, boolean approve) throws Exception {
        return mvc.perform(post(BASE + "/retro-incentive-applications/" + id + (approve ? "/approve" : "/reject")).with(who)
                .contentType(MediaType.APPLICATION_JSON).content("{\"idempotency_key\": \"" + key() + "\"}"));
    }

    ResultActions register(String app, long refunded, long paid) throws Exception {
        return register(app, false, refunded, paid);
    }

    ResultActions register(String app, boolean atRate, long refunded, long paid) throws Exception {
        return mvc.perform(post(BASE + "/retro-applications/" + app + "/counterparty-settlements").with(finance).contentType(MediaType.APPLICATION_JSON)
                .content("""
                        {"idempotency_key": "%s", "already_at_rate": %s, "refunded_cent": %d, "paid_cent": %d, "settled_on": "%s",
                         "evidence_attachment_ids": ["%s"]}""".formatted(key(), atRate, refunded, paid, today.minusDays(1), evidence)));
    }

    ResultActions get(RequestPostProcessor who, String path) throws Exception {
        return mvc.perform(MockMvcRequestBuilders.get(BASE + path).with(who));
    }

    ResultActions execute(RequestPostProcessor who, String app) throws Exception {
        return mvc.perform(post(BASE + "/retro-applications/" + app + "/execute").with(who).contentType(MediaType.APPLICATION_JSON)
                .content("{\"idempotency_key\": \"" + key() + "\"}"));
    }

    JsonNode detail(String app) throws Exception {
        return read(get(master(), "/retro-applications/" + app).andExpect(status().isOk())).path("data");
    }

    /** 最高权限经统一审批批准（预期失败的放在保存点里，失败回滚到批准前）。 */
    void approve(String review) {
        AmusementBusinessDayTestFixture.master();
        try {
            TransactionTemplate nested = new TransactionTemplate(transactions);
            nested.setPropagationBehavior(TransactionDefinition.PROPAGATION_NESTED);
            nested.executeWithoutResult(tx -> reviews.approve(review,
                    new SupervisorReviewApprovalRequest("rf395-" + UUID.randomUUID(), "复核", List.of(), null, "approved", "核实")));
        } finally {
            SecurityContextHolder.clearContext();
        }
    }

    /** 预期失败的请求放在保存点里发（失败会让测试事务标只回滚）。 */
    ResultActions isolated(Request call) {
        TransactionTemplate nested = new TransactionTemplate(transactions);
        nested.setPropagationBehavior(TransactionDefinition.PROPAGATION_NESTED);
        return nested.execute(tx -> {
            try {
                ResultActions result = call.perform();
                tx.setRollbackOnly();
                return result;
            } catch (Exception error) {
                throw new IllegalStateException(error);
            }
        });
    }

    interface Request {
        ResultActions perform() throws Exception;
    }

    String appStatus(String app) {
        return jdbc.queryForObject("SELECT status FROM settlement_config_retro_applications WHERE id = ?", String.class, app);
    }

    int applications(String configId) {
        return jdbc.queryForObject("SELECT count(*) FROM settlement_config_retro_applications WHERE config_id = ?", Integer.class, configId);
    }

    int routeDeltas(String app) {
        return jdbc.queryForObject("SELECT count(*) FROM ticket_retro_deltas WHERE application_id = ? AND component = 'route_fee'", Integer.class, app);
    }

    JsonNode read(ResultActions result) throws Exception {
        return json.readTree(result.andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8));
    }

    String key() {
        return "rf395-" + (++seq) + "-" + s;
    }

    private String upload() throws Exception {
        String body = mvc.perform(multipart("/api/v1/evidence/attachments/upload")
                        .file(new MockMultipartFile("file", "statement.pdf", "application/pdf", "%PDF-1.4 rf".getBytes(StandardCharsets.UTF_8)))
                        .param("business_type", "settlement_config_retro_application").with(master()))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        return json.readTree(body).path("data").path("id").asText();
    }

    /** 平台账号（项目之上的平台权限）。 */
    RequestPostProcessor platform(String tag, String... permissions) {
        return staffs.staff("usr_rf395_" + tag + "_" + s, "platform_admin", "org", null, permissions);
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
