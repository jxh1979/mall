package com.complex.platform.ops.golive;

// 文件版本：V0.01

import com.complex.platform.auth.SessionIssuer;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.springframework.jdbc.core.RowCallbackHandler;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Component;

/**
 * 第 1058 条 1058-R2：除最高权限本人外，谁持有哪些办理权限、够不够得着本综合体。判定口径照 AuthorizationService（有效权限、经角色持有、可触及项目），
 * 逐人调它一人要十来条查询，这里一条查完；两边一致由 PeopleGoLiveChecksProdHttpTests 逐种情形比对。
 */
@Component
class PermissionHolders {

    /** viaRole：经岗位派生或直接分配的角色持有；reaches：凭这个权限码够得着本综合体。 */
    record Holding(String permissionCode, String userId, boolean viaRole, boolean reaches) {
    }

    private final NamedParameterJdbcTemplate jdbc;

    PermissionHolders(NamedParameterJdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** 默认管理员角色另含的 9 个权限治理码不在上线要查的名单里，这里不处理。 */
    List<Holding> of(String projectId, Collection<String> codes) {
        return jdbc.query("""
                WITH accounts AS (
                    SELECT u.id, u.account_type = 'platform_admin' AS admin, NULLIF(btrim(u.organization_id), '') AS own,
                           COALESCE(btrim(u.merchant_id), '') <> '' OR u.account_type = 'outsourced_vendor' AS own_only
                      FROM access_users u
                     WHERE u.status = 'active' AND u.id <> :master
                       AND NOT EXISTS (SELECT 1 FROM staff_profiles s WHERE s.user_id = u.id AND s.employment_status IN ('suspended', 'departed'))
                       AND NOT EXISTS (SELECT 1 FROM staff_employment_status_revisions r JOIN supervisor_review_decisions d ON d.review_id = r.review_id
                                        WHERE r.user_id = u.id AND r.applied_at IS NULL AND r.after_status IN ('suspended', 'departed')
                                          AND d.review_status = 'approved' AND r.effective_at <= now())
                ), codes AS (
                    SELECT permission_code AS code, NOT requires_approval AND risk_level IN ('low', 'medium') AS daily
                      FROM permissions WHERE permission_code IN (:codes) AND status = 'active'
                ), held_roles AS (
                    SELECT user_id, role_id, FALSE AS by_position FROM user_roles
                    UNION ALL
                    SELECT p.user_id, p.assigned_role_id, TRUE FROM user_position_assignments p
                     WHERE NOT EXISTS (SELECT 1 FROM user_roles d WHERE d.user_id = p.user_id AND d.role_id = p.assigned_role_id)
                ), templates AS (
                    SELECT a.target_id AS user_id, i.permission_code AS code, i.effect,
                           EXISTS (SELECT 1 FROM user_position_assignments p WHERE p.user_id = a.target_id AND a.id = ANY (p.position_application_ids)) AS by_position
                      FROM permission_template_applications a JOIN permission_templates t ON t.id = a.template_id AND t.status = 'active'
                      JOIN permission_template_items i ON i.template_id = t.id
                     WHERE a.target_type = 'user' AND a.status = 'active' AND NOT a.consumed
                       AND COALESCE(GREATEST(a.valid_from, t.valid_from), now()) <= now() AND COALESCE(LEAST(a.valid_until, t.valid_to), 'infinity') > now()
                ), grants AS (
                    SELECT h.user_id, c.code, h.by_position, r.id AS role_id
                      FROM held_roles h JOIN roles r ON r.id = h.role_id AND r.status = 'active'
                      JOIN role_permissions p ON p.role_id = r.id JOIN codes c ON c.code = p.permission_code
                     WHERE r.id <> 'role_platform_admin' OR c.daily
                    UNION ALL
                    SELECT user_id, code, by_position, NULL FROM templates WHERE effect = 'grant'
                    UNION ALL
                    SELECT subject_id, permission_code, FALSE, NULL FROM temporary_permission_grants
                     WHERE subject_type = 'user' AND status = 'active' AND NOT consumed AND COALESCE(valid_from, now()) <= now()
                       AND COALESCE(expires_at, 'infinity') > now()
                    UNION ALL
                    SELECT user_id, permission_code, FALSE, NULL FROM user_permission_overrides WHERE effect = 'grant'
                    UNION ALL
                    SELECT a.id, c.code, FALSE, NULL FROM accounts a CROSS JOIN codes c WHERE a.admin AND c.daily
                ), ticked AS (
                    SELECT v.role_id, a.id AS user_id, v.viewable_id
                      FROM accounts a JOIN held_roles h ON h.user_id = a.id
                      JOIN (SELECT role_id, viewable_id FROM role_viewable_projects
                            UNION ALL SELECT id, '*' FROM roles WHERE view_all_projects) v ON v.role_id = h.role_id
                     WHERE NOT EXISTS (SELECT 1 FROM role_viewable_project_holds w
                                        WHERE w.user_id = a.id AND w.role_id = v.role_id AND w.viewable_id = v.viewable_id)
                )
                SELECT c.code, a.id AS user_id, bool_or(g.role_id IS NOT NULL) AS via_role,
                       bool_or(CASE
                           WHEN a.admin THEN TRUE
                           WHEN a.own IS NULL THEN FALSE
                           WHEN a.own_only OR g.role_id IS NULL
                                OR NOT EXISTS (SELECT 1 FROM roles r WHERE r.id = g.role_id AND (r.view_all_projects
                                               OR EXISTS (SELECT 1 FROM role_viewable_projects v WHERE v.role_id = r.id))) THEN a.own = :project
                           WHEN EXISTS (SELECT 1 FROM ticked t WHERE t.user_id = a.id AND t.role_id = g.role_id)
                                THEN EXISTS (SELECT 1 FROM ticked t WHERE t.user_id = a.id AND t.role_id = g.role_id AND t.viewable_id IN ('*', :project))
                           ELSE a.own = :project AND EXISTS (SELECT 1 FROM role_viewable_project_holds w
                                                              WHERE w.user_id = a.id AND w.role_id = g.role_id AND w.viewable_id = '-') END) AS reaches
                  FROM grants g JOIN accounts a ON a.id = g.user_id JOIN codes c ON c.code = g.code
                 WHERE NOT EXISTS (SELECT 1 FROM user_permission_overrides o WHERE o.user_id = a.id AND o.permission_code = c.code
                                      AND o.effect = 'deny' AND o.origin <> 'position_hold')
                   AND NOT EXISTS (SELECT 1 FROM templates t WHERE t.user_id = a.id AND t.code = c.code AND t.effect = 'deny')
                   AND NOT (g.by_position AND EXISTS (SELECT 1 FROM user_permission_overrides o WHERE o.user_id = a.id AND o.permission_code = c.code
                                                         AND o.effect = 'deny' AND o.origin = 'position_hold'))
                 GROUP BY c.code, a.id
                """, Map.of("master", SessionIssuer.MASTER_USER_ID, "codes", codes, "project", projectId),
                (rs, n) -> new Holding(rs.getString("code"), rs.getString("user_id"), rs.getBoolean("via_role"), rs.getBoolean("reaches")));
    }

    /** 权限码 → 中文名。 */
    Map<String, String> permissionNames(Collection<String> codes) {
        Map<String, String> names = new HashMap<>();
        jdbc.query("SELECT permission_code, permission_name FROM permissions WHERE permission_code IN (:codes)", Map.of("codes", codes),
                (RowCallbackHandler) rs -> names.put(rs.getString("permission_code"), rs.getString("permission_name")));
        return names;
    }
}
