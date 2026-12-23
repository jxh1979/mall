package com.complex.platform.compliance;

// 文件版本：V0.02

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import com.complex.platform.compliance.dto.WecomConversationSyncRequest;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.jayway.jsonpath.JsonPath;
import java.nio.charset.StandardCharsets;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.UnaryOperator;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

/**
 * 第十八批 CU 段第 426 条（真库、真实接口、不开测试事务）。426-R1（BSM:662「……企微……把关键结果回传。」；BSM:1511「……先开发自己的系统和开放接口：
 * 第三方可以在身份核验后读取或回写平台数据……」；PGM:597「平台使用企业微信已有会话能力，统一同步、存储、质检和审计。」）：企微会话同步入站不带后台会话、
 * 不带终端头，凭企微签名、时间戳与一次性随机数核验即可同步；验签不过回 401；合规后台其余写口照旧要登录。426-R2（PGM:899「……谁发起……都要能查到。」）：
 * 签名核验通过的同步留痕操作人类型记第三方系统，没通过的（开关拒绝、验签失败）记匿名访问（第十八批裁决 98①）。CU-1、CU-5：消息命中违规词照常落库、进复核队列；
 * PGM:796「所有调用必须有日志和审计。」：验签失败照旧 401，另记一条失败留痕。
 *
 * <p>签名用验签器自带的开发占位密钥（仓库公开，不新增任何密钥）。企微同步开关用后置回出厂的关；项目、会话与留痕只增不删，夹具按纯数字后缀隔离、留在一次性库。</p>
 */
@SpringBootTest(properties = {
        "spring.datasource.url=${SETTLE_TEST_DB_URL:jdbc:postgresql://127.0.0.1:5432/complex_test}",
        "spring.datasource.username=complex",
        "spring.datasource.password=${COMPLEX_DATABASE_PASSWORD:complex_dev_pwd}"
})
@AutoConfigureMockMvc
class WecomSyncCallbackJdbcIntegrationTests {

    private static final String SYNC = "/api/v1/compliance/wecom/conversations/sync";
    private static final String SWITCH = "integration.wecom.sync";
    private static final String CONTENT = "请问今天几点营业";
    private static final ObjectMapper JSON = new ObjectMapper();

    @Autowired private MockMvc mockMvc;
    @Autowired private JdbcTemplate jdbc;

    private final String s = String.valueOf(System.nanoTime());
    private final String project = "b119_wcv_prj_" + s;
    private final WecomWebhookSignatureVerifier signer = new WecomWebhookSignatureVerifier(
            WecomWebhookSignatureVerifier.DEV_SIGNING_SECRET, false, Clock.systemUTC());

    @BeforeEach
    void seed() {
        jdbc.update("UPDATE terminal_capability_switches SET enabled = TRUE WHERE capability_code = ? AND scope_type = 'global'", SWITCH);
        jdbc.update("INSERT INTO projects (id, venue_type, name, status, created_at, updated_at) VALUES (?, 'complex', ?, 'active', now(), now())",
                project, "企微同步回归项目" + s);
    }

    @AfterEach
    void cleanup() {
        jdbc.update("UPDATE terminal_capability_switches SET enabled = FALSE WHERE capability_code = ? AND scope_type = 'global'", SWITCH);
    }

    /**
     * 426-R1：不带后台会话、不带任何终端头，签名正确的同步 200，会话落一行；同样不带会话的保存期策略写口照旧 401 AUTH_SESSION_INVALID。
     * 426-R2：同步成功留痕的操作人类型记 third_party、操作人编号为空。修复前红：同步口 401 AUTH_SESSION_INVALID；只修 R1 时留痕记 anonymous。
     */
    @Test
    @SuppressWarnings("unchecked")
    void wecomSyncNeedsNoStaffSessionOrTerminalIdentity() throws Exception {
        String key = "b119-wecom-sync-" + s;
        String conversation = "b119_wecom_conv_" + s;
        MockHttpServletResponse response = sync(key, conversation, signature -> signature);
        String body = response.getContentAsString(StandardCharsets.UTF_8);
        assertThat(response.getStatus()).as(body).isEqualTo(200);
        Map<String, Object> data = (Map<String, Object>) JsonPath.<Map<String, Object>>read(body, "$").get("data");
        assertThat((String) data.get("conversation_id")).startsWith("wcv_");
        assertThat(data).containsEntry("messages_stored", 1);
        assertThat(conversations(conversation)).isEqualTo(1);

        Map<String, Object> audit = jdbc.queryForMap("SELECT actor_type, actor_id FROM audit_events WHERE event_name = 'wecom.conversation_synced'"
                + " AND idempotency_key = ?", key);
        assertThat(audit.get("actor_type")).isEqualTo("third_party");
        assertThat(audit.get("actor_id")).isNull();

        assertUnauthorized(mockMvc.perform(post("/api/v1/compliance/wecom/retention-policies")
                .contentType(MediaType.APPLICATION_JSON).content("{}")).andReturn().getResponse(), "AUTH_SESSION_INVALID");
    }

    /** 426-R1：不带签名回 401 WECOM_WEBHOOK_SIGNATURE_MISSING，签名改错一位回 401 WECOM_WEBHOOK_SIGNATURE_INVALID，会话不落行。修复前红：都是 AUTH_SESSION_INVALID。 */
    @Test
    void wecomSyncFailingVerificationReturns401() throws Exception {
        String conversation = "b119_wecom_bad_" + s;
        assertUnauthorized(sync("b119-wecom-unsigned-" + s, conversation, null), "WECOM_WEBHOOK_SIGNATURE_MISSING");
        assertUnauthorized(sync("b119-wecom-tampered-" + s, conversation,
                signature -> (signature.charAt(0) == '0' ? "1" : "0") + signature.substring(1)), "WECOM_WEBHOOK_SIGNATURE_INVALID");
        assertThat(conversations(conversation)).isZero();
    }

    /**
     * 第十八批 CU 段第 426 条（CU-1、CU-5；BSM:1645「企业微信会话每天归档后自动进入规则检查，疑似违规进入复核队列。」）：消息命中内置违规规则（「私聊」）时照常 200，
     * 会话与消息落库，wecom_risk_hits、analytics_risk_alerts 各一行，统一表 risk_alerts 一行、上报人记 system:wecom，不记 wecom.risk.unified_alert_failed。
     * 修复前红：500（统一预警上报取登录人抛错，把同步事务标成只回滚）。
     */
    @Test
    void wecomSyncWithRiskHitStoresMessagesAndQueuesForReview() throws Exception {
        MockHttpServletResponse response = sync("b119-wecom-hit-" + s, "b119_wecom_hit_" + s, "方便的话加个微信私聊", nonce(), now(),
                signature -> signature);
        String body = response.getContentAsString(StandardCharsets.UTF_8);
        assertThat(response.getStatus()).as(body).isEqualTo(200);
        assertThat(JsonPath.<Integer>read(body, "$.data.flagged_for_review")).isEqualTo(1);
        String conversation = JsonPath.read(body, "$.data.conversation_id");
        String messages = "SELECT id FROM wecom_messages WHERE conversation_id = ?";
        assertThat(count("SELECT count(*) FROM wecom_messages WHERE conversation_id = ?", conversation)).isEqualTo(1);
        assertThat(count("SELECT count(*) FROM wecom_risk_hits WHERE conversation_id = ?", conversation)).isEqualTo(1);
        assertThat(count("SELECT count(*) FROM analytics_risk_alerts WHERE source_domain = 'wecom' AND object_id IN (" + messages + ")",
                conversation)).isEqualTo(1);
        assertThat(jdbc.queryForList("SELECT first_reported_by FROM risk_alerts WHERE source_domain = 'wecom' AND source_ref LIKE ?",
                String.class, "wecom_conversation:" + conversation + "/%")).containsExactly("system:wecom");
        assertThat(count("SELECT count(*) FROM audit_events WHERE event_name = 'wecom.risk.unified_alert_failed' AND business_id IN ("
                + messages + ")", conversation)).isZero();
    }

    /** 第十八批 EM 段 543-R1（BSM:1646「企业微信会话每天归档」；LocalZone 用户拍板）：消息按北京日历日归档，北京 6 月 18 日凌晨 1 点半的消息归 6 月 18 日。 */
    @Test
    void wecomMessageBusinessDateIsBeijingCalendarDay() throws Exception {
        MockHttpServletResponse response = sync("b163-wecom-day-" + s, "b163_wecom_day_" + s, CONTENT, Instant.parse("2026-06-17T17:30:00Z"),
                nonce(), now(), signature -> signature);
        String body = response.getContentAsString(StandardCharsets.UTF_8);
        assertThat(response.getStatus()).as(body).isEqualTo(200);
        assertThat(jdbc.queryForObject("SELECT business_date::text FROM wecom_messages WHERE conversation_id = ?", String.class,
                JsonPath.<String>read(body, "$.data.conversation_id"))).isEqualTo("2026-06-18");
    }

    /** PGM:796「所有调用必须有日志和审计。」：签名改错一位照旧 401，另记一条失败留痕；第十八批裁决 98①：没过签名核验记 anonymous。修复前红：不留痕。 */
    @Test
    void wecomSyncBadSignatureIsAuditedAsAnonymous() throws Exception {
        String key = "b119-wecom-badsig-" + s;
        assertUnauthorized(sync(key, "b119_wecom_badsig_" + s, CONTENT, nonce(), now(),
                signature -> (signature.charAt(0) == '0' ? "1" : "0") + signature.substring(1)), "WECOM_WEBHOOK_SIGNATURE_INVALID");
        assertSyncFailureAudited(key, "WECOM_WEBHOOK_SIGNATURE_INVALID");
    }

    /** 同上：时间戳比服务端早 10 分钟（超出前后 5 分钟）照旧 401，另记一条失败留痕、记 anonymous。修复前红：不留痕。 */
    @Test
    void wecomSyncExpiredTimestampIsAuditedAsAnonymous() throws Exception {
        String key = "b119-wecom-expired-" + s;
        assertUnauthorized(sync(key, "b119_wecom_expired_" + s, CONTENT, nonce(), now() - 600, signature -> signature),
                "WECOM_WEBHOOK_TIMESTAMP_EXPIRED");
        assertSyncFailureAudited(key, "WECOM_WEBHOOK_TIMESTAMP_EXPIRED");
    }

    /** 同上：同一随机数先配一份报文同步成功，再配另一份报文（签名正确）判重放，照旧 401，另记一条失败留痕、记 anonymous。修复前红：不留痕。 */
    @Test
    void wecomSyncNonceReplayIsAuditedAsAnonymous() throws Exception {
        String nonce = nonce();
        MockHttpServletResponse first = sync("b119-wecom-first-" + s, "b119_wecom_first_" + s, CONTENT, nonce, now(), signature -> signature);
        assertThat(first.getStatus()).as(first.getContentAsString(StandardCharsets.UTF_8)).isEqualTo(200);
        String key = "b119-wecom-replay-" + s;
        assertUnauthorized(sync(key, "b119_wecom_replay_" + s, "另一份报文", nonce, now(), signature -> signature), "WECOM_WEBHOOK_NONCE_REPLAY");
        assertSyncFailureAudited(key, "WECOM_WEBHOOK_NONCE_REPLAY");
    }

    /**
     * 第十八批裁决 98①（没过核验记匿名访问）：「企业微信」开关关着时先被拒（403），请求还没过签名核验，拒绝留痕 terminal.access_rejected 的操作人类型记
     * anonymous。修复前红：按整串路径记 third_party。
     */
    @Test
    void wecomSyncRejectedBySwitchIsAuditedAsAnonymous() throws Exception {
        jdbc.update("UPDATE terminal_capability_switches SET enabled = FALSE WHERE capability_code = ? AND scope_type = 'global'", SWITCH);
        Timestamp before = Timestamp.from(Instant.now());
        MockHttpServletResponse response = sync("b119-wecom-off-" + s, "b119_wecom_off_" + s, signature -> signature);
        assertThat(response.getStatus()).as(response.getContentAsString(StandardCharsets.UTF_8)).isEqualTo(403);
        assertThat(jdbc.queryForList("SELECT actor_type FROM audit_events WHERE event_name = 'terminal.access_rejected' AND business_id = ?"
                + " AND occurred_at >= ?", String.class, SWITCH, before)).containsExactly("anonymous");
    }

    // ── 夹具 ──

    /** 企微会话同步（蛇形键、一条不带发送时间的消息），每次新 nonce、当前秒时间戳；signature 为 null 时不带签名头，否则对正确签名做变换后带上。 */
    private MockHttpServletResponse sync(String key, String conversation, UnaryOperator<String> signature) throws Exception {
        return sync(key, conversation, CONTENT, nonce(), now(), signature);
    }

    /** 同上，消息内容、随机数与时间戳由调用方给。 */
    private MockHttpServletResponse sync(String key, String conversation, String content, String nonce, long ts,
            UnaryOperator<String> signature) throws Exception {
        return sync(key, conversation, content, null, nonce, ts, signature);
    }

    /** 同上，另给消息发送时间（为空则报文不带）。 */
    private MockHttpServletResponse sync(String key, String conversation, String content, Instant sentAt, String nonce, long ts,
            UnaryOperator<String> signature) throws Exception {
        String messageId = "b119_wecom_msg_" + s;
        String sender = "b119_wecom_sender_" + s;
        WecomConversationSyncRequest request = new WecomConversationSyncRequest(key, conversation, project, null, null,
                List.of(new WecomConversationSyncRequest.Message(messageId, sender, content, sentAt)));
        Map<String, Object> message = new LinkedHashMap<>();
        message.put("external_message_id", messageId);
        message.put("sender_ref", sender);
        message.put("content", content);
        if (sentAt != null) message.put("sent_at", sentAt.toString());
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("idempotency_key", key);
        body.put("external_conversation_id", conversation);
        body.put("project_id", project);
        body.put("messages", List.of(message));
        MockHttpServletRequestBuilder call = post(SYNC)
                .header("X-Wecom-Timestamp", String.valueOf(ts)).header("X-Wecom-Nonce", nonce)
                .contentType(MediaType.APPLICATION_JSON).content(JSON.writeValueAsString(body));
        if (signature != null) {
            call.header("X-Wecom-Signature", signature.apply(signer.sign(signer.canonical(request, nonce, ts))));
        }
        return mockMvc.perform(call).andReturn().getResponse();
    }

    private static String nonce() {
        return "n_" + UUID.randomUUID();
    }

    private static long now() {
        return Clock.systemUTC().instant().getEpochSecond();
    }

    private long count(String sql, Object... args) {
        return jdbc.queryForObject(sql, Long.class, args);
    }

    /** wecom.conversation_sync_failed 恰一行：结果 failure、带错误码；没过签名核验，操作人类型记 anonymous（第十八批裁决 98①）。 */
    private void assertSyncFailureAudited(String key, String errorCode) {
        List<Map<String, Object>> rows = jdbc.queryForList("SELECT event_result, metadata->>'error_code' AS error_code, actor_type FROM audit_events"
                + " WHERE event_name = 'wecom.conversation_sync_failed' AND idempotency_key = ?", key);
        assertThat(rows).as("wecom.conversation_sync_failed 留痕").hasSize(1);
        assertThat(rows.get(0)).containsEntry("event_result", "failure").containsEntry("error_code", errorCode);
        assertThat(rows.get(0)).containsEntry("actor_type", "anonymous");
    }

    private long conversations(String externalId) {
        return jdbc.queryForObject("SELECT count(*) FROM wecom_conversations WHERE external_conversation_id = ?", Long.class, externalId);
    }

    private static void assertUnauthorized(MockHttpServletResponse response, String detailCode) throws Exception {
        String body = response.getContentAsString(StandardCharsets.UTF_8);
        assertThat(response.getStatus()).as(body).isEqualTo(401);
        assertThat(JsonPath.<String>read(body, "$.detail_code")).isEqualTo(detailCode);
    }
}
