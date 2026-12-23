package com.complex.platform.access.staff;

// 文件版本：V0.01

import com.complex.platform.common.PhoneMask;
import com.complex.platform.common.api.ApiException;
import com.complex.platform.common.crypto.BlindIndex;
import java.util.List;
import java.util.Map;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Component;

/** 第十八批 FJ 段第 852 条（规矩 81）：员工用档案里的手机号登录，一个手机号只归一个在职员工账号。账号上只存号码摘要，不落明文（PGM:876）。 */
@Component
public class StaffLoginNames {

    private final NamedParameterJdbcTemplate jdbc;
    private final BlindIndex blindIndex;

    public StaffLoginNames(NamedParameterJdbcTemplate jdbc, BlindIndex blindIndex) {
        this.jdbc = jdbc;
        this.blindIndex = blindIndex;
    }

    static String normalize(String phone) {
        String number = PhoneMask.mobile(phone);
        if (number == null) {
            throw ApiException.badRequest("STAFF_PHONE_INVALID", "员工用手机号登录，须先在员工档案登记正确的 11 位手机号");
        }
        return number;
    }

    /** 登录口：填的是手机号，换成持这个号的在职员工账号的登录名；没人持有或不是手机号的原样返回。 */
    public String resolve(String loginName) {
        String number = PhoneMask.mobile(loginName);
        return number == null ? loginName
                : holders(blindIndex.hash(number)).stream().map(holder -> (String) holder.get("username")).findFirst().orElse(loginName);
    }

    /** 核这个号能不能给这个账号用，返回账号上要存的摘要；已归其他在职员工的拒绝。 */
    String claim(String userId, String phone) {
        String hash = blindIndex.hash(normalize(phone));
        // 同一刻两个人登记同一个号时排队，后到的看得见前一笔。
        jdbc.query("SELECT pg_advisory_xact_lock(hashtextextended('staff-phone:' || :hash, 0))", Map.of("hash", hash), rs -> { });
        if (holders(hash).stream().anyMatch(holder -> !userId.equals(holder.get("id")))) {
            throw ApiException.conflict("STAFF_PHONE_IN_USE", "该手机号已归其他在职员工使用，一个手机号只能有一个在用账号");
        }
        return hash;
    }

    void assign(String userId, String phone) {
        jdbc.update("UPDATE access_users SET phone_hash = :hash WHERE id = :id", Map.of("hash", claim(userId, phone), "id", userId));
    }

    /** 离职或档案已删的不占号。 */
    private List<Map<String, Object>> holders(String hash) {
        return jdbc.queryForList("""
                SELECT u.id, u.username
                  FROM access_users u
                  JOIN staff_profiles p ON p.user_id = u.id
                 WHERE u.phone_hash = :phone_hash AND p.employment_status <> 'departed' AND p.delete_status <> 'approved'
                """, Map.of("phone_hash", hash));
    }
}
