package com.complex.platform.ticketing;

// 文件版本：V0.01

import com.complex.platform.common.api.ApiException;
import java.util.Collection;
import java.util.List;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/**
 * 第十八批 EN 段第 510 条（BSM:573「下线就不能再用：已存档的票种、商品等，不能再被拿去下单、配价、组套餐」；规矩 12 在配置环节拦住）：
 * 权益模板存档前查有没有在用它的在架票种（510-R1）；票种发布、恢复在售前查组成里有没有已存档的权益（510-R2）。
 */
@Component
class EntitlementTemplateInUseGuard {

    private final JdbcTemplate jdbc;

    EntitlementTemplateInUseGuard(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** 510-R1：在架票种（含单一酒吧门票、暂停售卖的）绑着它，或已提交审批的票种规则版本里有它，都不许存档。 */
    void requireNotInUse(String templateId) {
        List<String> tickets = jdbc.queryForList("""
                SELECT ticket_name FROM (
                    SELECT t.ticket_name FROM ticket_type_entitlements b JOIN ticket_types t ON t.id = b.ticket_type_id
                     WHERE b.entitlement_template_id = ? AND t.status = 'published' AND t.archived_at IS NULL AND t.delete_status = 'none'
                    UNION
                    SELECT t.ticket_name FROM ticket_type_rule_versions v JOIN ticket_types t ON t.id = v.ticket_type_id
                     WHERE v.status = 'pending_review'
                       AND EXISTS (SELECT 1 FROM jsonb_array_elements(v.entitlements) e WHERE e ->> 'entitlement_template_id' = ?)) used
                 ORDER BY 1
                """, String.class, templateId, templateId);
        if (!tickets.isEmpty()) {
            throw ApiException.conflict("ENTITLEMENT_TEMPLATE_IN_USE",
                    "该权益正在被票种「" + String.join("」「", tickets) + "」使用：规则在审批中的先撤回提交，撤回后仍在用的，请先存档这些票种");
        }
    }

    /** 510-R2：组成里有已存档的权益就拒；action 如「不能发布」。 */
    static void requireLive(Collection<TicketingRepository.TemplateProvider> providers, String action) {
        List<String> archived = providers.stream().filter(TicketingRepository.TemplateProvider::archived)
                .map(TicketingRepository.TemplateProvider::templateName).distinct().sorted().toList();
        if (!archived.isEmpty()) {
            throw ApiException.conflict("ENTITLEMENT_TEMPLATE_ARCHIVED",
                    "权益「" + String.join("」「", archived) + "」已存档，" + action + "，请先在已存档内容里取消存档该权益");
        }
    }
}
