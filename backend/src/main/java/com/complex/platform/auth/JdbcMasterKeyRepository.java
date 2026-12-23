// 文件版本：V0.01
package com.complex.platform.auth;

import static com.complex.platform.common.jdbc.JdbcTimestamps.nullableInstant;
import static com.complex.platform.common.jdbc.JdbcTimestamps.timestampWithTimeZone;

import com.complex.platform.common.crypto.PiiCipher;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;

/**
 * 第十八批 ES 段第 750～752 条（PGM:868）：最高权限钥匙登记、办理单、保管人预留信息与更新提醒参数（V987）。全表至多一把有效，验签以它为准；
 * 预留手机号、人脸照只存密文。
 */
@Repository
class JdbcMasterKeyRepository {

    private final NamedParameterJdbcTemplate jdbc;
    private final PiiCipher piiCipher;

    JdbcMasterKeyRepository(NamedParameterJdbcTemplate jdbc, PiiCipher piiCipher) {
        this.jdbc = jdbc;
        this.piiCipher = piiCipher;
    }

    record RegisteredKey(String publicKey, String fingerprint) {
    }

    Optional<RegisteredKey> findActive() {
        return jdbc.query("SELECT public_key, fingerprint FROM master_authority_keys WHERE status = 'active'",
                (rs, n) -> new RegisteredKey(rs.getString("public_key"), rs.getString("fingerprint"))).stream().findFirst();
    }

    /** 登记过（含已失效）。 */
    boolean isRegistered(String fingerprint) {
        return Boolean.TRUE.equals(jdbc.queryForObject(
                "SELECT EXISTS (SELECT 1 FROM master_authority_keys WHERE fingerprint = :fingerprint)",
                Map.of("fingerprint", fingerprint), Boolean.class));
    }

    /** 登记第一把有效钥匙；已有有效钥匙、或这把登记过，都不落行。 */
    void registerFirst(RegisteredKey key) {
        jdbc.update("""
                INSERT INTO master_authority_keys (id, public_key, fingerprint, status, activated_at)
                VALUES (:id, :public_key, :fingerprint, 'active', now())
                ON CONFLICT DO NOTHING
                """, Map.of("id", newKeyId(), "public_key", key.publicKey(), "fingerprint", key.fingerprint()));
    }

    /** 当前有效钥匙的启用时间，连同预留信息登记时间与提醒参数。 */
    record Status(String fingerprint, Instant activatedAt, Instant holderRegisteredAt,
                  Integer remindDays, Integer remindMinDays, Integer remindMaxDays, Instant remindedAt) {
    }

    record Holder(String phone, String face) {
    }

    record Change(String id, String changeType, String status, String oldFingerprint, String newFingerprint, String oldKeyCondition,
                  String frozenReason, Instant createdAt, Instant authorizedAt, Instant activatedAt) {
    }

    record Recovery(String status, String oldFingerprint, String newFingerprint, String oldKeyCondition, String verifyNonce) {
    }

    Status status() {
        return jdbc.queryForObject("""
                SELECT k.fingerprint, k.activated_at, p.holder_registered_at, p.remind_days, p.remind_min_days, p.remind_max_days, p.reminded_at
                  FROM master_authority_keys k LEFT JOIN master_key_profile p ON p.id = 1
                 WHERE k.status = 'active'
                """, Map.of(), (rs, n) -> new Status(rs.getString("fingerprint"), nullableInstant(rs, "activated_at"),
                nullableInstant(rs, "holder_registered_at"), rs.getObject("remind_days", Integer.class),
                rs.getObject("remind_min_days", Integer.class), rs.getObject("remind_max_days", Integer.class), nullableInstant(rs, "reminded_at")));
    }

    /** 旧钥匙失效；它已经不是有效的那把时不动、返回 false。 */
    boolean retire(String fingerprint, Instant at) {
        return jdbc.update("UPDATE master_authority_keys SET status = 'retired', retired_at = :at WHERE fingerprint = :fingerprint AND status = 'active'",
                Map.of("fingerprint", fingerprint, "at", timestampWithTimeZone(at))) == 1;
    }

    void activate(RegisteredKey key, Instant at) {
        jdbc.update("""
                INSERT INTO master_authority_keys (id, public_key, fingerprint, status, activated_at)
                VALUES (:id, :public_key, :fingerprint, 'active', :at)
                """, Map.of("id", newKeyId(), "public_key", key.publicKey(), "fingerprint", key.fingerprint(), "at", timestampWithTimeZone(at)));
    }

    /** 登记保管人预留信息，替换原来的。 */
    void saveHolder(Holder holder, String consentVersion, String consentScope, Instant at) {
        jdbc.update("""
                INSERT INTO master_key_profile (id, holder_phone, holder_face, face_consent_version, face_consent_scope, face_consent_at, holder_registered_at)
                VALUES (1, :holder_phone, :holder_face, :version, :scope, :at, :at)
                ON CONFLICT (id) DO UPDATE SET holder_phone = EXCLUDED.holder_phone, holder_face = EXCLUDED.holder_face,
                    face_consent_version = EXCLUDED.face_consent_version, face_consent_scope = EXCLUDED.face_consent_scope,
                    face_consent_at = EXCLUDED.face_consent_at, holder_registered_at = EXCLUDED.holder_registered_at
                """, new MapSqlParameterSource()
                .addValue("holder_phone", piiCipher.encrypt(holder.phone()))
                .addValue("holder_face", piiCipher.encrypt(holder.face()))
                .addValue("version", consentVersion)
                .addValue("scope", consentScope)
                .addValue("at", timestampWithTimeZone(at)));
    }

    Optional<Holder> findHolder() {
        return jdbc.query("SELECT holder_phone, holder_face FROM master_key_profile WHERE holder_registered_at IS NOT NULL",
                (rs, n) -> new Holder(piiCipher.decrypt(rs.getString("holder_phone")), piiCipher.decrypt(rs.getString("holder_face"))))
                .stream().findFirst();
    }

    void insertChange(String id, String changeType, String status, String oldFingerprint, String newFingerprint,
                      String oldKeyCondition, String frozenReason, Instant at) {
        jdbc.update("""
                INSERT INTO master_key_changes (id, change_type, status, old_key_id, new_key_id, old_key_condition, frozen_reason, created_at, activated_at)
                VALUES (:id, :change_type, :status, (SELECT id FROM master_authority_keys WHERE fingerprint = :old_fingerprint),
                    (SELECT id FROM master_authority_keys WHERE fingerprint = :new_fingerprint), :condition, :reason, :at, :activated_at)
                """, new MapSqlParameterSource()
                .addValue("id", id)
                .addValue("change_type", changeType)
                .addValue("status", status)
                .addValue("old_fingerprint", oldFingerprint)
                .addValue("new_fingerprint", newFingerprint)
                .addValue("condition", oldKeyCondition)
                .addValue("reason", frozenReason)
                .addValue("at", timestampWithTimeZone(at))
                .addValue("activated_at", "activated".equals(status) ? timestampWithTimeZone(at) : null));
    }

    List<Change> changes() {
        return jdbc.query("""
                SELECT c.*, o.fingerprint AS old_fingerprint, n.fingerprint AS new_fingerprint
                  FROM master_key_changes c JOIN master_authority_keys o ON o.id = c.old_key_id
                  LEFT JOIN master_authority_keys n ON n.id = c.new_key_id
                 ORDER BY c.created_at DESC, c.id
                """, (rs, n) -> new Change(rs.getString("id"), rs.getString("change_type"), rs.getString("status"),
                rs.getString("old_fingerprint"), rs.getString("new_fingerprint"), rs.getString("old_key_condition"), rs.getString("frozen_reason"),
                nullableInstant(rs, "created_at"), nullableInstant(rs, "authorized_at"), nullableInstant(rs, "activated_at")));
    }

    Optional<Recovery> findRecovery(String id, boolean lock) {
        return jdbc.query("""
                SELECT c.status, c.old_key_condition, c.verify_nonce, o.fingerprint AS old_fingerprint, n.fingerprint AS new_fingerprint
                  FROM master_key_changes c JOIN master_authority_keys o ON o.id = c.old_key_id
                  LEFT JOIN master_authority_keys n ON n.id = c.new_key_id
                 WHERE c.id = :id AND c.change_type = 'recovery'
                """ + (lock ? " FOR UPDATE OF c" : ""), Map.of("id", id), (rs, n) -> new Recovery(rs.getString("status"),
                rs.getString("old_fingerprint"), rs.getString("new_fingerprint"), rs.getString("old_key_condition"), rs.getString("verify_nonce"))).stream().findFirst();
    }

    void freezeRecovery(String id, String reason) {
        jdbc.update("UPDATE master_key_changes SET status = 'frozen', frozen_reason = :reason WHERE id = :id", Map.of("id", id, "reason", reason));
    }

    void authorizeRecovery(String id, String nonce, Instant at) {
        jdbc.update("UPDATE master_key_changes SET status = 'authorized', verify_nonce = :nonce, authorized_at = :at WHERE id = :id",
                Map.of("id", id, "nonce", nonce, "at", timestampWithTimeZone(at)));
    }

    void activateRecovery(String id, String newFingerprint, Instant at) {
        jdbc.update("""
                UPDATE master_key_changes SET status = 'activated', activated_at = :at,
                    new_key_id = (SELECT id FROM master_authority_keys WHERE fingerprint = :fingerprint) WHERE id = :id
                """, Map.of("id", id, "fingerprint", newFingerprint, "at", timestampWithTimeZone(at)));
    }

    void saveReminder(Integer days, Integer minDays, Integer maxDays) {
        jdbc.update("""
                INSERT INTO master_key_profile (id, remind_days, remind_min_days, remind_max_days) VALUES (1, :days, :min_days, :max_days)
                ON CONFLICT (id) DO UPDATE SET remind_days = EXCLUDED.remind_days, remind_min_days = EXCLUDED.remind_min_days,
                    remind_max_days = EXCLUDED.remind_max_days
                """, new MapSqlParameterSource().addValue("days", days).addValue("min_days", minDays).addValue("max_days", maxDays));
    }

    void acknowledgeReminder(Instant at) {
        jdbc.update("UPDATE master_key_profile SET reminded_at = :at WHERE id = 1", Map.of("at", timestampWithTimeZone(at)));
    }

    private static String newKeyId() {
        return "mak_" + UUID.randomUUID().toString().replace("-", "");
    }
}
