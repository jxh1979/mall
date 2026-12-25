package com.complex.platform.amusement;

// 文件版本：V0.02

import com.complex.platform.access.AuditDataWindow;
import com.complex.platform.access.AuthorizationService;
import com.complex.platform.common.api.ApiException;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Function;
import java.util.function.Supplier;

/**
 * 第十八批 DE 段第 462 条 462-R1（PGM:682「审计人员分两类：内部稽核可查看本综合体全部数据，外部审计/监管只能查看划定的范围与时间段；
 * 两类都只能查看、不能修改任何业务数据。」；PGM:659「被分配了可跨项目角色的员工（含经岗位得到），在所分配的权限内可以查看、处理该角色可查看项目的数据。」；
 * 第十八批裁决 71「既然是最高权限，不应该什么都能看到吗？」；第十八批裁决 77「各清单、明细、导出只看得到这段时间发生的记录」）：
 * 安全巡检、维保记录、巡检到期任务、团体预订四张清单对不挂商户账号的读取范围。平台管理员、最高权限看全部；其余账号（内部稽核、不挂商户的项目侧员工、
 * 外部审计）按入口权限码可触及的综合体（游乐项目所属综合体取 AmusementBusinessDayService.complexId，同 AmusementService.visibleProjectRows），
 * 解析不到综合体的游乐项目按不可见；外审数据时段按各清单的发生时刻筛。商户账号由调用方照旧按本商户取数，不经此类。
 * 第 483、611 条起单条办理的范围闸也在此：{@link #requireReachable}（事件登记、处理、关闭）、{@link #requireOperable}（其余写入与单条读取）。
 */
final class AmusementProjectReadScope {

    private final AuthorizationService auth;
    /** 营业日服务在 AmusementService 是字段注入，构造时尚未注入，取用时再读。 */
    private final Supplier<AmusementBusinessDayService> businessDays;

    AmusementProjectReadScope(AuthorizationService auth, Supplier<AmusementBusinessDayService> businessDays) {
        this.auth = auth;
        this.businessDays = businessDays;
    }

    /** 平台管理员与最高权限：不按综合体与外审时段筛。 */
    boolean unrestricted() {
        var actor = auth.currentActor();
        return auth.isPlatformAdmin(actor) || auth.isMasterAuthority(actor);
    }

    // ponytail: 项目侧先全量取出再内存筛（团体预订另做内存分页），单据量大时下沉到 SQL。
    <T> List<T> rows(List<T> rows, Function<T, String> amusementProjectId, Function<T, Instant> occurredAt, String permission) {
        if (unrestricted()) {
            return rows;
        }
        var reach = auth.projectReach(auth.currentActor(), permission);
        Map<String, Boolean> visible = new HashMap<>();
        return rows.stream()
                .filter(row -> AuditDataWindow.covers(occurredAt.apply(row))
                        && visible.computeIfAbsent(amusementProjectId.apply(row), id -> {
                            try {
                                return reach.covers(businessDays.get().complexId(id));
                            } catch (ApiException unresolved) {
                                if ("AMUSEMENT_BUSINESS_DAY_CONFIGURATION_REQUIRED".equals(unresolved.code())
                                        || "AMUSEMENT_PROJECT_NOT_FOUND".equals(unresolved.code())) return false;
                                throw unresolved;
                            }
                        }))
                .toList();
    }

    /**
     * 第十八批 DE 段第 462 条 462-R8（补记一②照搬全园故障 AmusementParkWideFaultService.initiate 的 requireReachableProject；看-38；
     * PGM:659「在所分配的权限内可以查看、处理该角色可查看项目的数据」；第十八批裁决 71）：单条办理的范围闸，调用方放在幂等之前。
     * 商户账号（含派驻期内）照旧只核本商户；平台管理员、最高权限不核（第 462 条 12-05 补记、判-2）；其余不挂商户的账号按入口权限码可触及
     * 该游乐项目所属综合体（含可跨项目角色勾选的），越界 403 CROSS_PROJECT_FORBIDDEN，没有项目归属 403 PROJECT_SCOPE_REQUIRED，
     * 游乐项目没有唯一综合体归属 409 AMUSEMENT_BUSINESS_DAY_CONFIGURATION_REQUIRED。单测未注入营业日服务时只核商户。
     */
    void requireReachable(String amusementProjectId, String ownerMerchantId, String permission, String crossMerchantMessage) {
        Optional<String> merchant = auth.currentMerchantIdQuietly();
        if (merchant.isPresent()) {
            if (!merchant.get().equals(ownerMerchantId)) {
                throw ApiException.forbidden("CROSS_MERCHANT_FORBIDDEN", crossMerchantMessage);
            }
        } else if (businessDays.get() != null && !unrestricted()) {
            auth.requireReachableProject(businessDays.get().complexId(amusementProjectId), permission, AuthorizationService.PROJECT_OUT_OF_REACH);
        }
    }

    /** 第 483、611 条（PGM:681 外包「只能处理被指派的工单、负责的区域或任务」；PGM:682）：同 {@link #requireReachable}，另拒没有商户的外部人员账号。 */
    void requireOperable(String amusementProjectId, String ownerMerchantId, String permission, String crossMerchantMessage) {
        rejectExternalWithoutMerchant();
        requireReachable(amusementProjectId, ownerMerchantId, permission, crossMerchantMessage);
    }

    /** 同上，比游乐项目自己的商户；项目不存在 404。 */
    void requireOperable(Optional<AmusementProjectRecord> found, String permission) {
        AmusementProjectRecord project = found.orElseThrow(() -> ApiException.notFound("PROJECT_NOT_FOUND", "游乐项目不存在或已被删除"));
        requireOperable(project.id(), project.merchantId(), permission, "该游乐项目不属于当前商户");
    }

    void rejectExternalWithoutMerchant() {
        if (auth.currentMerchantIdQuietly().isEmpty() && auth.isOutsourcedVendor(auth.currentActor())) {
            throw ApiException.forbidden("MERCHANT_SCOPE_REQUIRED", "此操作必须在商户范围内进行");
        }
    }
}
