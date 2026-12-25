package com.complex.platform.settlement;

import com.complex.platform.common.LocalZone;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Set;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;

/**
 * 业态收入归属读写:把 9 类收入流映射到收款方 —— 或某个经营主体(L2 项目公司 / L3 业态主体),
 * 或「产生这笔收入的各商户自己」(V355 beneficiary_kind)。
 *
 * <p>读(结算用):{@link #resolveManagementEntity} 项目特例优先→平台默认→未配置返 null,
 * 范式照 {@code JdbcSettlementBillRepository.findRetentionBps}(COALESCE(project_id,'__DEFAULT__'))。
 * <p>写(后台可配):{@link #upsert} 覆盖同 (项目, 业态流) 的 active 归属;草案由 {@link #upsertDraft} 落，转正、下线、到日换走结算配置通用做法（NEW4-R1）。
 */
// ponytail: 单表读写仓储,无接口(one impl);REST/OpenAPI 管理面延后,先打通层级+归属+结算标注。
@Repository
public class RevenueStreamAttributionRepository {

    private static final org.slf4j.Logger log =
            org.slf4j.LoggerFactory.getLogger(RevenueStreamAttributionRepository.class);

    /**
     * 合法业态收入流(与 V355 CHECK 一致);写入前先校验,避免落库时才被 DB 拒。
     * 口径逐条来自业务速查表「六业态收入归属」+ 系统地图「通票收入分账全流程/通票结算口径」。
     */
    public static final Set<String> REVENUE_STREAMS = Set.of(
            "all_pass_ticket", "table_dining", "bar_service_fee",
            "amusement_ticket", "performance_ticket", "venue_rent",
            "ticket_service_fee", "pass_gift_cost", "supply_goods");

    /** 收款方类型:归某个经营主体 / 归产生该笔收入的各商户自己(与 V355 chk_rsa_beneficiary_kind 一致)。 */
    public static final Set<String> BENEFICIARY_KINDS = Set.of("entity", "per_merchant");

    /** 能归「各商户自己」的收入流（1114-R2；BSM:1719～1724、ENUM:230：订台低消、二次消费、额外酒水与非散台服务费），其余每类都有一家公司。 */
    public static final Set<String> PER_MERCHANT_STREAMS = Set.of("table_dining", "bar_service_fee");

    /**
     * 1244-R1（BSM:1717～1724、752；ENUM:230；看-6「你应该设想是如何不出现」）：每类收入只能归写明的那家公司，否则 400。域公司按出厂编号认、城市项目公司按角色认，
     * 同 {@code MerchantOperationEntityGate.platformOwnCompany}；前端 platformOwnCompany.ts 有同一张对照。
     */
    public void requireOwner(String stream, String kind, String companyId) {
        String refusal = switch (stream) {
            case "all_pass_ticket", "ticket_service_fee", "pass_gift_cost" -> "be_ent_platform".equals(companyId) ? null : "这类收入只能归娱乐平台公司";
            case "amusement_ticket" -> "be_amusement".equals(companyId) ? null : "这类收入只能归游乐公司";
            case "performance_ticket" -> "be_media".equals(companyId) ? null : "这类收入只能归传媒公司";
            case "supply_goods" -> "be_central_catering".equals(companyId) ? null : "这类收入只能归中央餐饮公司";
            case "venue_rent" -> cityProjectCompany(companyId) ? null : "这类收入只能归城市项目公司";
            case "table_dining", "bar_service_fee" -> "per_merchant".equals(kind) ? null : "这类收入只能归各商户自己";
            default -> "未知业态收入流：" + stream;
        };
        if (refusal != null) {
            throw com.complex.platform.common.api.ApiException.badRequest("VALIDATION_FAILED", refusal);
        }
    }

    /** 1244-R1：复核时按草案行再核一次；不是在审草案的不管，由转正报错。 */
    public void requireDraftOwner(String id) {
        jdbcTemplate.query("SELECT revenue_stream, beneficiary_kind, management_entity_id FROM revenue_stream_attribution"
                + " WHERE id = :id AND is_draft = TRUE AND status = 'active'", new MapSqlParameterSource("id", id), rs -> {
                    requireOwner(rs.getString(1), rs.getString(2), rs.getString(3));
                });
    }

    private boolean cityProjectCompany(String companyId) {
        return Boolean.TRUE.equals(jdbcTemplate.queryForObject(
                "SELECT EXISTS (SELECT 1 FROM business_entities WHERE id = :id AND entity_role = 'project_company')",
                new MapSqlParameterSource("id", companyId), Boolean.class));
    }

    /** 某个在用综合体的一类收入还没指定归哪家公司（1114-R3）。 */
    public record Unattributed(String projectId, String projectName, String revenueStream) {
    }

    /** 解析结果:收款方类型 + 主体 id(per_merchant 时主体 id 为 null,表示归各商户自己,不是「未配置」)。 */
    public record Attribution(String beneficiaryKind, String managementEntityId) {
    }

    private final NamedParameterJdbcTemplate jdbcTemplate;

    /**
     * 归属缺失时是否阻断(fail-loud)。
     *
     * <p>新瀑布里赠送权益预估成本(G)与门票综合服务费(F)的收款方就是这个解析结果,
     * 返 null 意味着「有金额没有收款方」——对账时业务人员看不出这笔钱该找谁要,
     * 按 DEC-DATA-BACKEND-ACCURATE-001「宁可阻断不可近似」应当直接拒绝结算。
     *
     * <p>🔴 本刀(S1)默认 <b>false</b>:只观测告警、不阻断,行为与 V355 之前逐字一致
     * (未配置返 null),引擎逐分不变。等运营把 9 条归属在结算配置中心配齐、
     * S2/S6 真正用到收款方时再由用户拍板翻开关。
     */
    private final boolean failLoudOnMissing;

    public RevenueStreamAttributionRepository(
            NamedParameterJdbcTemplate jdbcTemplate,
            @org.springframework.beans.factory.annotation.Value(
                    "${settlement.attribution.fail-loud.enabled:false}") boolean failLoudOnMissing) {
        this.jdbcTemplate = jdbcTemplate;
        this.failLoudOnMissing = failLoudOnMissing;
    }

    /**
     * 解析某(项目, 业态收入流)的收入归属主体 id:项目特例优先,否则平台默认,否则 null(未配置)。
     *
     * @param projectId     项目(综合体维度);null=只查平台默认
     * @param revenueStream 业态收入流(见 {@link #REVENUE_STREAMS})
     * @return L3 管理公司 business_entities.id;未配置返 null
     */
    public String resolveManagementEntity(String projectId, String revenueStream) {
        Attribution hit = resolveAttribution(projectId, revenueStream);
        return hit == null ? null : hit.managementEntityId();
    }

    /**
     * 解析某(项目, 业态收入流)的收款方:项目特例优先,否则平台默认,否则未配置。
     *
     * <p>与 {@link #resolveManagementEntity} 的区别:本方法能区分「归各商户自己(per_merchant)」
     * 与「压根没配」——前者主体 id 本就为 null 且完全合法,后者是配置缺口。
     *
     * @return 未配置返 null(阻断开关关时);开关开时未配置直接抛 REVENUE_STREAM_ATTRIBUTION_MISSING
     */
    public Attribution resolveAttribution(String projectId, String revenueStream) {
        // V329 结算配置中心批1:草案(is_draft=TRUE)不进结算读侧,只读正式生效归属(与 6 张单行 scope 表 finder 一致)。
        // 现存行 V329 前无 is_draft、迁移默认 FALSE=视同已批准,故本过滤对现存数据零行为变更。
        Attribution hit = jdbcTemplate.query("""
                SELECT beneficiary_kind, management_entity_id FROM revenue_stream_attribution
                 WHERE status = 'active' AND is_draft = FALSE
                   AND revenue_stream = :revenue_stream
                   AND COALESCE(project_id, '__DEFAULT__') IN (COALESCE(:project_id, '__DEFAULT__'), '__DEFAULT__')
                 ORDER BY (project_id IS NOT NULL) DESC
                 LIMIT 1
                """,
                new MapSqlParameterSource()
                        .addValue("project_id", projectId)
                        .addValue("revenue_stream", revenueStream),
                rs -> rs.next()
                        ? new Attribution(rs.getString("beneficiary_kind"), rs.getString("management_entity_id"))
                        : null);
        if (hit == null) {
            String scope = projectId == null ? "平台默认" : projectId;
            if (failLoudOnMissing) {
                throw com.complex.platform.common.api.ApiException.badRequest(
                        "REVENUE_STREAM_ATTRIBUTION_MISSING",
                        "收入归属未配置:业态收入流「" + revenueStream + "」(范围:" + scope
                                + ")尚未在结算配置中心指定收款方,拒绝结算。请先配置归属并复核转正。");
            }
            log.warn("收入归属未配置(阻断开关关闭·按现状返空不阻断):revenue_stream={} scope={}", revenueStream, scope);
        }
        return hit;
    }

    /**
     * 1202-R1（PGM:498「所有调整一律只对生效时间之后的业务有效，不追溯改变历史」；BSM:521）：某一刻这类收入归谁的子查询，一行 beneficiary_kind、management_entity_id；
     * 参数是外层列或绑定变量。本综合体的先于平台默认；那一刻还没有任何归属的取现行。
     * NEW4-R1：批了没用过就被后批的一版顶掉的（停用、有生效起始日期、没有启用时刻）不算；出厂行也没有启用时刻，但用过，靠没有生效起始日期区分。
     */
    public static String attributionAt(String project, String stream, String at) {
        String inForce = "(" + ConfigVersionAt.inForce(at) + ")";
        return "SELECT beneficiary_kind, management_entity_id FROM revenue_stream_attribution WHERE is_draft = FALSE AND revenue_stream = " + stream
                + " AND (project_id = " + project + " OR project_id IS NULL) AND (status = 'active' OR " + inForce + ")"
                + " AND NOT (status = 'inactive' AND effective_from IS NOT NULL AND activated_at IS NULL)"
                + " ORDER BY " + inForce + " DESC, (project_id IS NOT NULL) DESC, activated_at DESC NULLS LAST LIMIT 1";
    }

    /** 按月收的钱看计费月最后一刻归谁：次月 1 日北京时间零点前一秒。 */
    public static Instant monthEnd(LocalDate firstDay) {
        return firstDay.plusMonths(1).atStartOfDay(LocalZone.ID).toInstant().minusSeconds(1);
    }

    /** 某一刻的收款方；没配过的同 {@link #resolveAttribution(String, String)}。 */
    public Attribution resolveAttribution(String projectId, String revenueStream, Instant at) {
        Attribution hit = jdbcTemplate.query(attributionAt(":project_id", ":revenue_stream", ":at"),
                new MapSqlParameterSource().addValue("project_id", projectId).addValue("revenue_stream", revenueStream)
                        .addValue("at", java.sql.Timestamp.from(at)),
                rs -> rs.next() ? new Attribution(rs.getString("beneficiary_kind"), rs.getString("management_entity_id")) : null);
        return hit != null ? hit : resolveAttribution(projectId, revenueStream);
    }

    public String resolveManagementEntity(String projectId, String revenueStream, Instant at) {
        Attribution hit = resolveAttribution(projectId, revenueStream, at);
        return hit == null ? null : hit.managementEntityId();
    }

    /**
     * 配置(upsert)某(项目, 业态流)的收入归属主体。同键已有 active 行则覆盖 management_entity_id。
     * 幂等落点 = 唯一键 (COALESCE(project_id,'__DEFAULT__'), revenue_stream) WHERE status='active'。
     */
    public void upsert(RevenueStreamAttributionRecord record) {
        MapSqlParameterSource params = bindParams(record);
        jdbcTemplate.update("""
                INSERT INTO revenue_stream_attribution (
                    id, project_id, revenue_stream, management_entity_id, beneficiary_kind,
                    status, updated_by, updated_at
                )
                VALUES (
                    :id, :project_id, :revenue_stream, :management_entity_id, :beneficiary_kind,
                    'active', :updated_by, :updated_at
                )
                ON CONFLICT (COALESCE(project_id, '__DEFAULT__'), revenue_stream, is_draft) WHERE status = 'active'
                DO UPDATE SET
                    management_entity_id = EXCLUDED.management_entity_id,
                    beneficiary_kind     = EXCLUDED.beneficiary_kind,
                    updated_by           = EXCLUDED.updated_by,
                    updated_at           = EXCLUDED.updated_at
                """, params);
    }

    /** 写入前先校验流/收款方类型/主体列组合,避免落库时才被 DB CHECK 拒(错误码对业务人员不可读)。 */
    private MapSqlParameterSource bindParams(RevenueStreamAttributionRecord record) {
        if (!REVENUE_STREAMS.contains(record.revenueStream())) {
            throw com.complex.platform.common.api.ApiException.badRequest(
                    "INVALID_REVENUE_STREAM", "未知业态收入流:" + record.revenueStream());
        }
        String kind = record.beneficiaryKind() == null ? "entity" : record.beneficiaryKind();
        if (!BENEFICIARY_KINDS.contains(kind)) {
            throw com.complex.platform.common.api.ApiException.badRequest(
                    "INVALID_BENEFICIARY_KIND", "未知收款方类型:" + kind);
        }
        boolean hasEntity = record.managementEntityId() != null && !record.managementEntityId().isBlank();
        if ("entity".equals(kind) && !hasEntity) {
            throw com.complex.platform.common.api.ApiException.badRequest(
                    "VALIDATION_FAILED", "收款方为「某个经营主体」时必须指定主体");
        }
        if ("per_merchant".equals(kind) && hasEntity) {
            throw com.complex.platform.common.api.ApiException.badRequest(
                    "VALIDATION_FAILED", "收款方为「各商户自己」时不得再指定单一主体");
        }
        return new MapSqlParameterSource()
                .addValue("id", record.id())
                .addValue("project_id", record.projectId())
                .addValue("revenue_stream", record.revenueStream())
                .addValue("management_entity_id", hasEntity ? record.managementEntityId() : null)
                .addValue("beneficiary_kind", kind)
                .addValue("updated_by", record.updatedBy())
                .addValue("updated_at",
                        java.sql.Timestamp.from(record.updatedAt() == null ? Instant.now() : record.updatedAt()));
    }

    /**
     * V329(复核修订):落草案归属(is_draft=TRUE)走 <b>Path 2</b> —— INSERT 草案行 ON CONFLICT 到「同 scope 的草案槽」
     * ((scope, revenue_stream, is_draft) WHERE status='active'),<b>不动生效行</b>(is_draft=FALSE),编辑期归属不回落 null(保值)。
     * RETURNING id 返回真实落地行 id(草案槽命中保留首行 id),供审计 business_id 用。
     */
    public String upsertDraft(RevenueStreamAttributionRecord record, LocalDate effectiveFrom) {
        MapSqlParameterSource params = bindParams(record).addValue("effective_from", effectiveFrom);
        return jdbcTemplate.queryForObject("""
                INSERT INTO revenue_stream_attribution (
                    id, project_id, revenue_stream, management_entity_id, beneficiary_kind,
                    status, is_draft, effective_from, updated_by, updated_at
                )
                VALUES (
                    :id, :project_id, :revenue_stream, :management_entity_id, :beneficiary_kind,
                    'active', TRUE, :effective_from, :updated_by, :updated_at
                )
                ON CONFLICT (COALESCE(project_id, '__DEFAULT__'), revenue_stream, is_draft) WHERE status = 'active'
                DO UPDATE SET
                    management_entity_id = EXCLUDED.management_entity_id,
                    beneficiary_kind     = EXCLUDED.beneficiary_kind,
                    effective_from       = EXCLUDED.effective_from,
                    updated_by           = EXCLUDED.updated_by,
                    updated_at           = EXCLUDED.updated_at
                RETURNING id
                """, params, String.class);
    }

    /** 1114-R1：这行生效归属下线后，它管的范围是否再没有归属——全平台默认行一律是，综合体自己的行看有没有默认行兜着；草案不影响，返回 false。 */
    public boolean leavesRevenueUnattributed(String id) {
        return Boolean.TRUE.equals(jdbcTemplate.queryForObject("""
                SELECT EXISTS (SELECT 1 FROM revenue_stream_attribution a
                                WHERE a.id = :id AND a.status = 'active' AND a.is_draft = FALSE
                                  AND (a.project_id IS NULL OR NOT EXISTS (
                                       SELECT 1 FROM revenue_stream_attribution d
                                        WHERE d.project_id IS NULL AND d.revenue_stream = a.revenue_stream
                                          AND d.status = 'active' AND d.is_draft = FALSE)))
                """, new MapSqlParameterSource("id", id), Boolean.class));
    }

    /** 1114-R3：在用综合体里要归某一家公司、却既没有本综合体也没有全平台默认归属的收入。 */
    public List<Unattributed> listUnattributed() {
        return jdbcTemplate.query("""
                SELECT p.id, p.name, s.stream
                  FROM projects p
                 CROSS JOIN unnest(ARRAY[:streams]) AS s(stream)
                 WHERE p.status = 'active'
                   AND NOT EXISTS (SELECT 1 FROM revenue_stream_attribution a
                                    WHERE a.status = 'active' AND a.is_draft = FALSE AND a.beneficiary_kind = 'entity'
                                      AND a.revenue_stream = s.stream AND (a.project_id = p.id OR a.project_id IS NULL))
                 ORDER BY p.name, p.id, s.stream
                """, new MapSqlParameterSource("streams",
                        REVENUE_STREAMS.stream().filter(stream -> !PER_MERCHANT_STREAMS.contains(stream)).toList()),
                (rs, i) -> new Unattributed(rs.getString("id"), rs.getString("name"), rs.getString("stream")));
    }
}
