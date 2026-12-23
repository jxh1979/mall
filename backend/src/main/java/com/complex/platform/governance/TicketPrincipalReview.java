package com.complex.platform.governance;

// 文件版本：V0.02

import com.complex.platform.access.AccessActor;
import com.complex.platform.access.AccessRepository;
import com.complex.platform.access.AuthorizationService;
import com.complex.platform.access.staff.JdbcStaffRepository;
import com.complex.platform.ticketing.TicketDomainCompanyPort;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Component;

/** 第 629 条：主理人两种票务申请由本店所属娱乐平台公司复核，不能用账号机构代替票种所属酒吧。 */
@Component
public class TicketPrincipalReview {
    private final NamedParameterJdbcTemplate jdbc;
    private final MerchantOwnerAccounts owners;
    private final TicketDomainCompanyPort domains;
    private final AuthorizationService auth;
    private final AccessRepository access;
    private final JdbcStaffRepository staff;

    public TicketPrincipalReview(NamedParameterJdbcTemplate jdbc, MerchantOwnerAccounts owners,
            TicketDomainCompanyPort domains, AuthorizationService auth, AccessRepository access, JdbcStaffRepository staff) {
        this.jdbc = jdbc;
        this.owners = owners;
        this.domains = domains;
        this.auth = auth;
        this.access = access;
        this.staff = staff;
    }

    public String archiveBar(List<String> ids) {
        var bars = jdbc.queryForList("SELECT DISTINCT bar_id FROM ticket_types WHERE id IN (:ids)",
                Map.of("ids", ids), String.class);
        return bars.size() == 1 ? principalBar(bars.getFirst()) : null;
    }

    public String dynamicBar(String ruleId) {
        var bars = jdbc.queryForList("""
                SELECT t.bar_id FROM ticket_dynamic_pricing_rules r
                  JOIN ticket_types t ON t.id = r.ticket_type_id WHERE r.id = :id
                """, Map.of("id", ruleId), String.class);
        // 准入先于业务存在性检查。尚未建好规则时只认本人挂靠的店，使用放行单时再比对一次。
        return principalBar(bars.isEmpty() ? auth.currentMerchantIdQuietly().orElse(null) : bars.getFirst());
    }

    private String principalBar(String bar) {
        return bar != null && owners.principal(bar, Instant.now()).filter(auth.currentActor().id()::equals).isPresent()
                ? bar : null;
    }

    /** 第 832 条：规矩 57 把派驻人员排除在动票价之外，复核同样算；批量存档不受此限。 */
    public boolean eligible(String bar, String action, String userId, String permission, int level) {
        var user = access.findUserById(userId).orElse(null);
        if (user == null || !"active".equals(user.status()) || user.merchantId() != null
                || !auth.holdsPermissionViaRole(userId, permission) || (auth.levelRankOf(userId) + 2) / 3 < level) {
            return false;
        }
        var projects = jdbc.queryForList("SELECT project_id FROM merchants WHERE id = :id AND merchant_type = 'bar'",
                Map.of("id", bar), String.class);
        if (projects.isEmpty() || !domains.domainCompanyOfMerchant(bar).equals(domains.companyOfUser(userId))) return false;
        var actor = new AccessActor(user.id(), user.username(), user.accountType(), user.organizationId(), null, user.status());
        if ("ticketing.dynamic_pricing_publish".equals(action) && !auth.isPlatformAdmin(actor)
                && staff.dispatchAt(userId, bar, Instant.now()).isPresent()) return false;
        return projects.getFirst() == null || auth.projectReach(actor, permission).covers(projects.getFirst());
    }
}
