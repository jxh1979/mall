package com.complex.platform.governance;

// 文件版本：V0.02

import com.complex.platform.access.AccessUser;
import com.complex.platform.auth.SessionIssuer;
import com.complex.platform.common.BusinessDayResolver;
import com.complex.platform.dividend.DividendRecords.DividendPlanRecord;
import com.complex.platform.dividend.DividendRepository;
import java.time.Instant;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Component;

/** 第 628 条：只按老板账号和生效方案判断，不拿负责人姓名、商户号或管理员角色猜身份。 */
@Component
public class MerchantOwnerAccounts {
    private static final List<String> EXTERNAL_ACCOUNT_TYPES = List.of("outsourced_vendor", "dealer");
    private final NamedParameterJdbcTemplate jdbc;
    private final DividendRepository dividends;
    private final BusinessDayResolver days;

    public MerchantOwnerAccounts(NamedParameterJdbcTemplate jdbc,
                                 @org.springframework.context.annotation.Lazy DividendRepository dividends,
                                 BusinessDayResolver days) {
        this.jdbc = jdbc;
        this.dividends = dividends;
        this.days = days;
    }

    public Optional<String> principal(String merchantId, Instant at) {
        return dividends.findPlanInForce(merchantId, days.businessDate(null, merchantId, at))
                .map(DividendPlanRecord::principalUserId);
    }

    /** 第 1215 条（PGM:528「在商户档案中明确指定老板账号，酒吧已有主理人的按生效的分红方案认定」）：有主理人只认主理人；没有才认档案里的老板账号，且须仍挂本店。 */
    public boolean isOwnerOf(String userId, String merchantId, Instant at) {
        return principal(merchantId, at).map(userId::equals).orElseGet(() -> !jdbc.queryForList("""
                SELECT 1 FROM merchants m JOIN access_users u ON u.id = m.owner_user_id AND u.merchant_id = m.id
                 WHERE m.id = :merchant AND u.id = :user
                """, Map.of("merchant", merchantId, "user", userId), Integer.class).isEmpty());
    }

    public boolean isMerchantOwner(String userId) {
        return sources(List.of(userId)).containsKey(userId);
    }

    public boolean requiresDirectSuperior(AccessUser user) {
        return !EXTERNAL_ACCOUNT_TYPES.contains(user.accountType())
                && !(SessionIssuer.MASTER_USER_ID.equals(user.id()) && SessionIssuer.MASTER_USERNAME.equals(user.username())
                && SessionIssuer.MASTER_ACCOUNT_TYPE.equals(user.accountType()))
                && !isMerchantOwner(user.id());
    }

    /** 仅为调用方已限定的账号解析老板身份。主理人可以没有商户号，不能从别家借用一个挂店账号。 */
    private Map<String, String> sources(Collection<String> ids) {
        if (ids.isEmpty()) return Map.of();
        Map<String, String> result = new HashMap<>();
        Instant now = Instant.now();
        Map<String, Optional<String>> byBar = new HashMap<>();
        jdbc.query("""
                SELECT m.id, m.merchant_type, u.id AS candidate, true AS from_profile
                  FROM merchants m JOIN access_users u ON u.id = m.owner_user_id AND u.merchant_id = m.id
                 WHERE u.id IN (:ids)
                UNION
                SELECT m.id, m.merchant_type, u.id, false
                  FROM dividend_plans p JOIN merchants m ON m.id = p.merchant_id AND m.merchant_type = 'bar'
                  JOIN access_users u ON u.id = p.principal_user_id AND (u.merchant_id IS NULL OR u.merchant_id = m.id)
                 WHERE u.id IN (:ids) AND p.status = 'active'
                """, Map.of("ids", ids), rs -> {
            String id = rs.getString("id");
            String candidate = rs.getString("candidate");
            Optional<String> principal = "bar".equals(rs.getString("merchant_type"))
                    ? byBar.computeIfAbsent(id, bar -> principal(bar, now)) : Optional.empty();
            if (principal.isPresent()) {
                if (principal.get().equals(candidate)) result.put(candidate, "dividend_plan");
            } else if (rs.getBoolean("from_profile")) {
                result.put(candidate, "profile");
            }
        });
        return result;
    }

    public List<AccessUser> withSources(List<AccessUser> users) {
        Map<String, String> owners = sources(users.stream().map(AccessUser::id).collect(java.util.stream.Collectors.toSet()));
        return users.stream().map(u -> owners.containsKey(u.id()) ? u.withMerchantOwnerSource(owners.get(u.id())) : u).toList();
    }

    public java.util.Set<String> withoutSuperiors(Collection<String> ids) {
        if (ids.isEmpty()) return java.util.Set.of();
        var result = new java.util.HashSet<>(sources(ids).keySet());
        result.addAll(jdbc.queryForList("""
                SELECT id FROM access_users WHERE id IN (:ids) AND
                    (account_type IN (:external) OR (id = :master AND username = :name AND account_type = :kind))
                """, Map.of("ids", ids, "external", EXTERNAL_ACCOUNT_TYPES, "master", SessionIssuer.MASTER_USER_ID, "name", SessionIssuer.MASTER_USERNAME,
                        "kind", SessionIssuer.MASTER_ACCOUNT_TYPE), String.class));
        return result;
    }
}
