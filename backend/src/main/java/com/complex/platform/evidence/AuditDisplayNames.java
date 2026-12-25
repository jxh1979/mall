// 文件版本：V0.03
package com.complex.platform.evidence;

import com.complex.platform.common.crypto.PiiCipher;
import java.util.Collection;
import java.util.HashMap;
import java.util.Map;
import org.springframework.jdbc.core.RowCallbackHandler;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;

/**
 * 第十八批 CU 段（第十八批裁决 98 推出项 3～5）：操作留痕显示用的名字，只读。权限中文名含已停用的（规矩 19「写清楚」）；员工档案姓名（已-15「改成人名」，
 * 档案姓名经 PiiCipher 加密落库，读出先解密）；商户名称（已-15「改成店名」，取法同 BarSuspendedOrderBoard 导出的酒吧列）。
 */
@Repository
public class AuditDisplayNames {

    private final NamedParameterJdbcTemplate jdbc;
    private final PiiCipher piiCipher;

    AuditDisplayNames(NamedParameterJdbcTemplate jdbc, PiiCipher piiCipher) {
        this.jdbc = jdbc;
        this.piiCipher = piiCipher;
    }

    /** 权限表全部权限（含已停用 retired）的码与中文名，只作显示。 */
    Map<String, String> permissions() {
        return names("SELECT permission_code AS code, permission_name AS name FROM permissions", new MapSqlParameterSource());
    }

    /** 账号编号 → 员工档案姓名（同一账号有多份档案取最新建的，密文解密后放）；没有档案的、解出为空的不在表里。 */
    public Map<String, String> staffNames(Collection<String> userIds) {
        Map<String, String> names = userIds.isEmpty() ? new HashMap<>() : names("SELECT DISTINCT ON (user_id) user_id AS code, name FROM staff_profiles"
                + " WHERE user_id IN (:ids) ORDER BY user_id, created_at DESC", new MapSqlParameterSource("ids", userIds));
        names.replaceAll((userId, stored) -> piiCipher.decrypt(stored));
        names.values().removeIf(name -> name == null || name.isBlank());
        return names;
    }

    /** 商户编号 → 商户名称；查不到的不在表里。 */
    public Map<String, String> merchantNames(Collection<String> merchantIds) {
        return merchantIds.isEmpty() ? new HashMap<>() : names("SELECT id AS code, merchant_name AS name FROM merchants WHERE id IN (:ids)",
                new MapSqlParameterSource("ids", merchantIds));
    }

    private Map<String, String> names(String sql, MapSqlParameterSource params) {
        Map<String, String> names = new HashMap<>();
        jdbc.query(sql, params, (RowCallbackHandler) rs -> names.put(rs.getString("code"), rs.getString("name")));
        return names;
    }
}
