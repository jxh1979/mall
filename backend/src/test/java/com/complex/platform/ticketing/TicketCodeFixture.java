package com.complex.platform.ticketing;

// 文件版本：V0.01

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.when;

import java.sql.Timestamp;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * 第 867 条起核销口只认动态码：给按固定票号造数的核销用例签发一枚真实签名的动态码。
 * 刷新窗口与到期时刻放在十年后，替换过时钟的用例也在窗内；过窗、改码的拒绝由 TicketDynamicCodeProdHttpTests 覆盖。
 */
public final class TicketCodeFixture {

    /** prod 档测试类统一配置的签名密钥。 */
    public static final String PROD_SECRET = "prod-test-ticket-signing-secret-32-bytes-minimum";

    private TicketCodeFixture() {
    }

    public static String dynamic(JdbcTemplate jdbc, String entitlementCode) {
        return dynamic(jdbc, entitlementCode, TicketCredentialSigner.DEV_SIGNING_SECRET);
    }

    public static String dynamic(JdbcTemplate jdbc, String entitlementCode, String secret) {
        Map<String, Object> entitlement = jdbc.queryForMap(
                "SELECT id, order_id FROM issued_entitlements WHERE entitlement_code = ?", entitlementCode);
        String id = "tcred_" + UUID.randomUUID().toString().replace("-", "");
        String token = unregistered();
        Instant window = Instant.now().plus(3650, ChronoUnit.DAYS).truncatedTo(ChronoUnit.MILLIS);
        TicketCredentialSigner signer = new TicketCredentialSigner(secret, "v1");
        String signature = signer.sign(signer.canonical(token, (String) entitlement.get("id"), id, window, window));
        jdbc.update("INSERT INTO ticket_credentials (id, entitlement_id, order_id, nonce, credential_hash, credential_type, issued_at,"
                + " expires_at, status, created_at, updated_at, refresh_interval_seconds, window_started_at, signature_value, signature_version)"
                + " VALUES (?, ?, ?, ?, encode(sha256(convert_to(?, 'UTF8')), 'hex'), 'dynamic_qr', now(), ?, 'active', now(), now(), 60, ?, ?, 'v1')",
                id, entitlement.get("id"), entitlement.get("order_id"), id, token,
                Timestamp.from(window), Timestamp.from(window), signature);
        return token;
    }

    /** 格式对、没有签发登记的动态码。 */
    public static String unregistered() {
        return TicketCodes.dynamic(Instant.now());
    }

    /** 桩仓储：token 指向这条权益的有效动态码，可消费一次。 */
    static void stub(TicketingRepository repository, String token, IssuedEntitlementRecord entitlement) {
        Instant now = Instant.now();
        when(repository.findTicketCredentialByToken(token)).thenReturn(Optional.of(new TicketCredentialRecord(
                "credential_1", entitlement.id(), entitlement.orderId(), token, "nonce1", "hash1", "dynamic_qr",
                now, now.plusSeconds(60), "active", 1, now, now, 60, now, null, null)));
        when(repository.findIssuedEntitlementById(entitlement.id())).thenReturn(Optional.of(entitlement));
        when(repository.markTicketCredentialConsumed(any(), any())).thenReturn(1);
    }
}
