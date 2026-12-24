package com.complex.platform.settlement;

// 文件版本：V0.02

import static com.complex.platform.common.Strings.trimToNull;

import com.complex.platform.access.AccessActor;
import com.complex.platform.access.AuthorizationService;
import com.complex.platform.common.BusinessDayResolver;
import com.complex.platform.common.api.ApiException;
import java.time.Instant;
import java.time.LocalDate;
import java.util.Optional;
import java.util.stream.Stream;
import org.springframework.stereotype.Service;

/**
 * 第十八批 DR 段第 622 条 622-R7（JDR-11 日期框最早今天）：配置范围的当前营业日，给各涉钱配置的生效起始日期框作最早可选日。有商户按该商户（酒吧按该酒吧，
 * 其他商户按所属综合体），没有商户按项目，都空为平台默认营业日；与各落草案接口的 400「生效起始日期不得早于今天（按营业日）」是同一判断
 * （{@link SettlementConfigScheduledActivationService#scopeBusinessDate}）。
 * 2026-12-15 18DR 控制席判定第 4 点（PGM:528 红线④）：按保存口同一范围核——最高权限不受限；商户账号只能查本商户，只核本商户相等
 * （同 {@link InternalPriceScope#requireSubmitter} 与分红口；商户员工可挂在已批准的经营项目上，自营商户员工可挂在经营主体公司，查本商户不再核该商户所属项目），
 * 别家 403 CROSS_MERCHANT_FORBIDDEN；所带项目，没带的取非商户账号所带商户的所属项目，须在本人持有的任一保存口权限码可触及的范围内（同非积分商户账单异议期保存口
 * {@link AuthorizationService#requireReachableProject} 的 {@link AuthorizationService#canReachProject}），否则 403 CROSS_PROJECT_FORBIDDEN；不带参数给平台默认营业日。
 */
@Service
public class ScopeBusinessDateService {

    /** 用到营业日最早可选日的保存口权限码：结算配置维护、内部结算价提交、分红方案维护，及第 1136 条在业务页维护的物业费单价、退款额度与规则、会员配置。 */
    private static final String[] SAVE_PERMISSIONS = {"settlement.config.manage", InternalPriceScope.SUBMIT, "finance.dividend.manage",
            "finance.property_fee.manage", "refund.authority.manage", "customer.loyalty.manage"};

    private final AuthorizationService authorizationService;
    private final SettlementConfigScheduledActivationService scheduledActivation;
    private final BusinessDayResolver businessDays;

    public ScopeBusinessDateService(AuthorizationService authorizationService, SettlementConfigScheduledActivationService scheduledActivation,
                                    BusinessDayResolver businessDays) {
        this.authorizationService = authorizationService;
        this.scheduledActivation = scheduledActivation;
        this.businessDays = businessDays;
    }

    public ScopeBusinessDate read(AccessActor actor, String projectId, String merchantId) {
        String project = trimToNull(projectId);
        String merchant = trimToNull(merchantId);
        if (!authorizationService.isMasterAuthority(actor)) {
            Optional<String> ownMerchant = authorizationService.currentMerchantIdQuietly();
            if (merchant != null && ownMerchant.isPresent() && !ownMerchant.get().equals(merchant)) {
                throw ApiException.forbidden("CROSS_MERCHANT_FORBIDDEN", "无权操作其他商户的数据");
            }
            String target = project != null || ownMerchant.isPresent() ? project : businessDays.projectOfMerchant(merchant);
            if (target != null && Stream.of(SAVE_PERMISSIONS).noneMatch(code -> authorizationService.canReachProject(actor, target, code))) {
                throw ApiException.forbidden("CROSS_PROJECT_FORBIDDEN", AuthorizationService.PROJECT_OUT_OF_REACH);
            }
        }
        Instant now = Instant.now();
        var allowed = scheduledActivation.allowedDates(project, merchant, now);
        return new ScopeBusinessDate(scheduledActivation.scopeBusinessDate(project, merchant, now),
                allowed == null ? null : allowed.earliest(), allowed == null ? null : allowed.latest());
    }

    /**
     * 配置范围的当前营业日，与第 1139 条 1139-R4 结算规则生效起始日期能填的两头（都含）；该范围没配「生效日期范围」时两头都为空，不限。
     * 分红、内部应付、点单与第 1136 条在业务页维护的钱数不受这个范围限制，只用营业日。
     */
    public record ScopeBusinessDate(LocalDate businessDate, LocalDate earliestEffectiveDate, LocalDate latestEffectiveDate) {
    }
}
