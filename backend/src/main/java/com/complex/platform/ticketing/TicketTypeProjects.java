package com.complex.platform.ticketing;

// 文件版本：V0.01

import com.complex.platform.amusement.AmusementBusinessDayService;
import com.complex.platform.common.api.ApiException;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;
import java.util.stream.Collectors;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/**
 * 第十八批 EN 段第 581 条 581-R1（PGM:413「所有基础对象都要带“综合体项目归属”。」；PGM:659「所有业务数据默认按项目隔离」；第十八批裁决 18
 * 「按业务发生地」，只有一个时自动带；规矩 12 在配置环节拦住）：票种所属综合体在建票时选定，没选的首次发布时按各权益提供方共同经营的综合体定下，定下后不再改。
 * 商户经营的综合体＝主综合体与已加的经营综合体里在用的那些；没登记任何综合体的商户不参与判断。
 */
@Component
class TicketTypeProjects {

    private static final String REQUIRED = "TICKET_TYPE_PROJECT_REQUIRED";
    private static final String NOT_IN_PROJECT = "TICKET_TYPE_PROVIDER_NOT_IN_PROJECT";

    private final JdbcTemplate jdbc;

    TicketTypeProjects(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** 建票时要写入票种的综合体：选了的核对后照用；没选的单一酒吧门票只在一个综合体经营时自动带；通票留空，发布时定。 */
    String resolveOnCreate(String projectId, String barId) {
        if (projectId != null) {
            if (jdbc.queryForList("SELECT id FROM projects WHERE id = ? AND status = 'active'", String.class, projectId).isEmpty()) {
                throw ApiException.badRequest("VALIDATION_FAILED", "所选综合体不存在或已停用");
            }
            if (barId != null) {
                requireProvider(projectId, barId);
            }
            return projectId;
        }
        if (barId == null) {
            return null;
        }
        Map<String, String> projects = of(barId);
        if (projects.size() > 1) {
            throw ApiException.conflict(REQUIRED, "该酒吧在「" + String.join("」「", projects.values()) + "」经营，请选定这张票所属的综合体");
        }
        return projects.isEmpty() ? null : projects.keySet().iterator().next();
    }

    /** 提供方须在票种所属综合体经营。 */
    void requireProvider(String projectId, String merchantId) {
        Map<String, String> projects = of(merchantId);
        if (!projects.isEmpty() && !projects.containsKey(projectId)) {
            throw ApiException.conflict(NOT_IN_PROJECT, "商户「" + jdbc.queryForObject("SELECT merchant_name FROM merchants WHERE id = ?", String.class, merchantId)
                    + "」不在这张票所属的综合体「" + jdbc.queryForObject("SELECT name FROM projects WHERE id = ?", String.class, projectId) + "」经营");
        }
    }

    /**
     * 游乐权益指定的游乐项目须在票种所属综合体：到场只认该项目所在的综合体，对不上或定不出的票收了钱也核销不了。经营商户没登记任何综合体的不参与判断。
     */
    void requireAmusementProject(String projectId, String templateId) {
        List<String> misplaced = jdbc.query("""
                SELECT a.project_name, own.name AS ticket_complex, at_complex.name AS amusement_complex
                  FROM entitlement_templates t JOIN amusement_projects a ON a.id = t.amusement_project_id
                  JOIN projects own ON own.id = ?
                  JOIN (%s) located ON located.amusement_project_id = a.id
                  LEFT JOIN projects at_complex ON at_complex.id = located.complex_id
                 WHERE t.id = ? AND located.complex_id IS DISTINCT FROM own.id
                   AND EXISTS (SELECT 1 FROM merchants WHERE id = a.merchant_id AND project_id IS NOT NULL
                               UNION ALL SELECT 1 FROM merchant_projects WHERE merchant_id = a.merchant_id)
                """.formatted(AmusementBusinessDayService.COMPLEXES_SQL), (rs, n) -> {
                    String name = "游乐项目「" + rs.getString("project_name") + "」";
                    String at = rs.getString("amusement_complex");
                    return at == null
                            ? name + "还定不出在哪个综合体，须先给它指定空间，才能放进综合体「" + rs.getString("ticket_complex") + "」的票"
                            : name + "在综合体「" + at + "」，不在这张票所属的综合体「" + rs.getString("ticket_complex") + "」";
                }, projectId, templateId);
        if (!misplaced.isEmpty()) {
            throw ApiException.conflict(NOT_IN_PROJECT, misplaced.get(0));
        }
    }

    /** 首次发布：已有综合体的逐个核对提供方与游乐项目；没有的取各提供方共同经营的综合体，恰好一个就记到票种上，返回带上该值的票种。 */
    TicketTypeRecord fixOnPublish(TicketTypeRecord type, Collection<TicketingRepository.TemplateProvider> providers) {
        if (providers.isEmpty()) {
            return type; // 由发布闸报须至少绑定一个权益
        }
        Set<String> merchants = providers.stream().map(TicketingRepository.TemplateProvider::providerMerchantId).filter(Objects::nonNull)
                .collect(Collectors.toCollection(TreeSet::new));
        if (type.barId() != null) {
            merchants.add(type.barId());
        }
        if (type.projectId() != null) {
            merchants.forEach(merchant -> requireProvider(type.projectId(), merchant));
            providers.forEach(provider -> requireAmusementProject(type.projectId(), provider.templateId()));
            return type;
        }
        Map<String, String> common = null;
        for (String merchant : merchants) {
            Map<String, String> own = of(merchant);
            if (common == null || own.isEmpty()) {
                common = own.isEmpty() ? common : own;
            } else {
                common.keySet().retainAll(own.keySet());
            }
        }
        if (common == null) {
            return type;
        }
        if (common.isEmpty()) {
            throw ApiException.conflict(NOT_IN_PROJECT, "各项权益的提供方没有共同经营的综合体，不能放在同一张票里；请按综合体分别建票种");
        }
        if (common.size() > 1) {
            throw ApiException.conflict(REQUIRED, "提供方在「" + String.join("」「", common.values()) + "」都经营，请另建票种并选定所属综合体");
        }
        String project = common.keySet().iterator().next();
        providers.forEach(provider -> requireAmusementProject(project, provider.templateId()));
        jdbc.update("UPDATE ticket_types SET project_id = ? WHERE id = ? AND project_id IS NULL", project, type.id());
        return type.withProject(project);
    }

    /** 商户经营的在用综合体（编号→名称，按名称排）。 */
    private Map<String, String> of(String merchantId) {
        Map<String, String> projects = new LinkedHashMap<>();
        jdbc.query("""
                SELECT p.id, p.name FROM projects p
                  JOIN (SELECT project_id FROM merchants WHERE id = ? UNION SELECT project_id FROM merchant_projects WHERE merchant_id = ?) m
                    ON m.project_id = p.id
                 WHERE p.status = 'active' ORDER BY p.name, p.id
                """, rs -> {
                    projects.put(rs.getString("id"), rs.getString("name"));
                }, merchantId, merchantId);
        return projects;
    }
}
