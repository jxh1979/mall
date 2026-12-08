package com.complex.platform.bar;

// 文件版本：V0.01

import com.complex.platform.access.AuditDataWindow;
import com.complex.platform.access.AuthorizationService;
import com.complex.platform.common.api.ApiException;
import java.time.Instant;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Function;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Component;

/**
 * 第十八批 DE 段第 461 条 461-R1、461-R2（PGM:682「审计人员分两类：内部稽核可查看本综合体全部数据，外部审计/监管只能查看划定的范围与时间段；
 * 两类都只能查看、不能修改任何业务数据。」；PGM:659「被分配了可跨项目角色的员工（含经岗位得到），在所分配的权限内可以查看、处理该角色可查看项目的数据。」；
 * 第十八批裁决 77「各清单、明细、导出只看得到这段时间发生的记录；没有发生日期的资料照常显示」）：卡座与订台页三张清单、订单页账单奖励的读取范围。
 * 平台管理员、最高权限看全部；商户账号（含派驻期内的员工，与 currentMerchantScope 同取）只看本商户；其余账号（内部稽核、不挂商户的项目侧员工、
 * 外部审计）按入口权限码可触及的项目（酒吧所属项目 merchants.project_id，同 JdbcBarRepository.listOrdersInProjects 的 18T 项目侧口径），
 * 外审数据时段按各清单的发生时刻筛。
 */
@Component
class BarProjectReadScope {

    private final AuthorizationService auth;
    private final NamedParameterJdbcTemplate jdbc;

    BarProjectReadScope(AuthorizationService auth, NamedParameterJdbcTemplate jdbc) {
        this.auth = auth;
        this.jdbc = jdbc;
    }

    /** 461-R1：byMerchant 按商户范围取数（空＝全部）；occurredAt 为空的行（资料）不按外审时段筛。 */
    <T> List<T> list(String permission, Function<Optional<String>, List<T>> byMerchant,
            Function<T, String> barId, Function<T, Instant> occurredAt) {
        var actor = auth.currentActor();
        if (auth.isPlatformAdmin(actor) || auth.isMasterAuthority(actor)) {
            return byMerchant.apply(Optional.empty());
        }
        Optional<String> merchant = auth.currentMerchantIdQuietly();
        if (merchant.isPresent()) {
            return byMerchant.apply(merchant);
        }
        Set<String> projects = auth.projectReach(actor, permission).organizationIds();
        if (projects.isEmpty()) {
            return List.of();
        }
        Set<String> bars = new HashSet<>(jdbc.queryForList("SELECT id FROM merchants WHERE project_id IN (:projects)",
                Map.of("projects", projects), String.class));
        // ponytail: 项目侧先全量取出再内存筛，酒吧单据量大时下沉到 SQL（JdbcBarRepository 超过 1500 行，本段不往里加方法）。
        return byMerchant.apply(Optional.empty()).stream()
                .filter(row -> bars.contains(barId.apply(row)) && AuditDataWindow.covers(occurredAt.apply(row)))
                .toList();
    }

    /** 461-R2：单张单据所属酒吧的读闸。商户越界同 BarBillingService.checkMerchantOwnership；项目侧越界 403 CROSS_PROJECT_FORBIDDEN。 */
    void requireBar(String barId, String merchantId, String permission) {
        var actor = auth.currentActor();
        if (auth.isPlatformAdmin(actor) || auth.isMasterAuthority(actor)) {
            return;
        }
        Optional<String> merchant = auth.currentMerchantIdQuietly();
        if (merchant.isPresent()) {
            if (!merchant.get().equals(merchantId)) {
                throw ApiException.forbidden("CROSS_MERCHANT_FORBIDDEN", "无权操作其他商户的数据");
            }
            return;
        }
        List<String> project = jdbc.queryForList("SELECT project_id FROM merchants WHERE id = :bar", Map.of("bar", barId), String.class);
        if (project.isEmpty() || !auth.projectReach(actor, permission).covers(project.get(0))) {
            throw ApiException.forbidden("CROSS_PROJECT_FORBIDDEN", AuthorizationService.PROJECT_OUT_OF_REACH);
        }
    }
}
