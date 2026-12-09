package com.complex.platform.access;

// 文件版本：V0.01

import com.complex.platform.common.api.ApiException;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Component;

/**
 * 第十八批 DF 段第 459、463 条：不挂商户的员工账号读商户数据的范围（分红、商户费用、合规三张清单、库存台账页共用）。依据：
 * PGM:659「所有业务数据默认按项目隔离，普通岗位没有跨项目查看权；只有项目之上的获授权岗位才可以跨项目汇总。」
 * 「被分配了可跨项目角色的员工（含经岗位得到），在所分配的权限内可以查看、处理该角色可查看项目的数据。」；
 * PGM:682「审计人员分两类：内部稽核可查看本综合体全部数据，外部审计/监管只能查看划定的范围与时间段；两类都只能查看、不能修改任何业务数据。」；
 * BSM:1793「平台财务：出分红单、审阅、把关净利润基数、发起发放。」；第十八批裁决 71「既然是最高权限，不应该什么都能看到吗？」。
 * {@link #forReach} 写法照 324-R1 {@link com.complex.platform.evidence.AuditEventService.ReadScope#of}。
 * 459-R5（2026-12-01 判-3②「划了哪些就给哪些」，逐项放开、全部加时段）：外部人员账号经 projectReach 只到本人项目，划了时段的由各读取接
 * {@link AuditDataWindow}（第十八批裁决 77）；商户账号对平台侧旁载 403（{@link #forPlatformReach}）；写入口用 {@link #forWrite}。
 */
@Component
public class MerchantDataReadScope {

    private final AuthorizationService authorization;
    private final NamedParameterJdbcTemplate jdbc;

    public MerchantDataReadScope(AuthorizationService authorization, NamedParameterJdbcTemplate jdbc) {
        this.authorization = authorization;
        this.jdbc = jdbc;
    }

    /**
     * merchantId：商户账号的本商户（含派驻期取派驻酒吧，即 currentMerchantScope 的值），非空即商户（主理人）视图；
     * merchantIds：按项目收窄时可读的商户，null＝不收窄，空集合＝一家都读不到；projectIds：按项目收窄时可触及的项目，null＝不收窄。
     */
    public record Read(String merchantId, Set<String> merchantIds, Set<String> projectIds) {

        /** 商户账号取本商户，否则取请求参数（空白当未传）。 */
        public String merchantFilter(String requested) {
            if (merchantId != null) {
                return merchantId;
            }
            return requested == null || requested.isBlank() ? null : requested.trim();
        }

        public boolean covers(String merchant) {
            return (merchantId == null || merchantId.equals(merchant))
                    && (merchantIds == null || (merchant != null && merchantIds.contains(merchant)));
        }
    }

    /**
     * 最高权限、平台管理员→不收窄；商户账号→本商户；其余不挂商户的→入口权限码可触及项目经营的商户（主项目或已批准经营项目），
     * 外部人员账号经 projectReach 只到本人项目，划了时段的由各读取接 {@link AuditDataWindow}；没有项目归属由 projectReach 403 PROJECT_SCOPE_REQUIRED。
     */
    public Read forReach(String permissionCode) {
        AccessActor actor = authorization.currentActor();
        if (authorization.isMasterAuthority(actor)) {
            return new Read(null, null, null);
        }
        try {
            return new Read(authorization.currentMerchantScope().orElse(null), null, null);
        } catch (ApiException exception) {
            if (!"MERCHANT_SCOPE_REQUIRED".equals(exception.code())) {
                throw exception;
            }
            Set<String> projects = authorization.projectReach(actor, permissionCode).organizationIds();
            return new Read(null, merchantsIn(projects), projects);
        }
    }

    /**
     * 第十八批 DF 段 459-R6（第 492 条；PGM:659）：持股分红页平台侧旁载（暂不分红登记、关停结算、借款、税率）——同 {@link #forReach}，
     * 商户账号 403 PLATFORM_SCOPE_REQUIRED（文案照 {@link AuthorizationService#requirePlatformScope} 的商户分支）。
     */
    public Read forPlatformReach(String permissionCode) {
        Read read = forReach(permissionCode);
        if (read.merchantId() != null) {
            throw ApiException.forbidden("PLATFORM_SCOPE_REQUIRED", "商户账号无权查看平台级经营分析");
        }
        return read;
    }

    /**
     * 第十八批 DF 段第 491、493 条：写入口的商户范围。外部人员账号一律 403 MERCHANT_SCOPE_REQUIRED（PGM:682「两类都只能查看、不能修改任何业务数据」、
     * PGM:681 外包只办被指派的工单或任务；459-R5 去掉 forReach 的回抛后，写入不跟着放开）；其余同 {@link #forReach}。单条核对仍用 {@link #requireReadable}。
     */
    public Read forWrite(String permissionCode) {
        if (authorization.isOutsourcedVendor(authorization.currentActor())) {
            throw ApiException.forbidden("MERCHANT_SCOPE_REQUIRED", "此操作必须在商户范围内进行");
        }
        return forReach(permissionCode);
    }

    /** 单条读取：商户账号读别家 403 CROSS_MERCHANT_FORBIDDEN；按项目收窄时读不在可触及项目的商户 403 CROSS_PROJECT_FORBIDDEN。 */
    public void requireReadable(Read read, String merchantId) {
        if (read.merchantId() != null && !read.merchantId().equals(merchantId)) {
            throw ApiException.forbidden("CROSS_MERCHANT_FORBIDDEN", "无权操作其他商户的数据");
        }
        if (read.merchantIds() != null && !read.covers(merchantId)) {
            throw ApiException.forbidden("CROSS_PROJECT_FORBIDDEN", AuthorizationService.PROJECT_OUT_OF_REACH);
        }
    }

    /** 在这些项目经营的商户：主项目在内，或已批准的经营项目（merchant_projects，与 JdbcAuditEventRepository 324-R1 同口径）。 */
    public Set<String> merchantsIn(Set<String> projectIds) {
        if (projectIds.isEmpty()) {
            return new HashSet<>();
        }
        return new HashSet<>(jdbc.queryForList("SELECT id FROM merchants WHERE project_id IN (:ids)"
                + " UNION SELECT merchant_id FROM merchant_projects WHERE project_id IN (:ids)", Map.of("ids", projectIds), String.class));
    }
}
