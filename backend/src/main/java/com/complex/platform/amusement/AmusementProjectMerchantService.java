package com.complex.platform.amusement;

// 文件版本：V0.01

import static com.complex.platform.common.Strings.trimToNull;

import com.complex.platform.access.AuthorizationService;
import com.complex.platform.common.api.ApiException;
import java.util.Optional;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

/**
 * 第十八批 DA 段第 435 条 435-R1（BSM:1932「因为票务、酒吧、游乐、商户、员工、设备都必须知道自己属于哪个综合体、哪个项目、哪个空间、哪个商户、由谁负责」；
 * ENUM:195「每个商户必须归入一种业态，业态用于确定经营域、主管公司和域内结算规则：酒吧归娱乐平台公司，游乐归游乐公司」；PGM:744「前端隐藏只是辅助，
 * 后端接口必须独立校验。」；同类先例 BSM:1017「各处填写「所属酒吧」时从已引进的酒吧商户里下拉选择，不再手工输入。」）：新建游乐项目的所属商户。
 * 有商户范围的账号只能挂本商户（不填即本商户，填别的商户 403 CROSS_MERCHANT_FORBIDDEN）；平台管理员须填已登记的游乐业态商户（否则 400
 * AMUSEMENT_PROJECT_MERCHANT_INVALID），不填 400 VALIDATION_FAILED（第十八批裁决 99①：游乐项目必须挂一家游乐商户，游乐公司自己经营的也先建一家合作方式为自营的游乐商户再挂上）。
 */
@Service
public class AmusementProjectMerchantService {

    private final AuthorizationService auth;
    private final JdbcTemplate jdbc;

    public AmusementProjectMerchantService(AuthorizationService auth, JdbcTemplate jdbc) {
        this.auth = auth;
        this.jdbc = jdbc;
    }

    String ownerForCreate(String requested) {
        String merchantId = trimToNull(requested);
        Optional<String> scope = auth.currentMerchantScope();
        if (scope.isPresent()) {
            if (merchantId != null && !merchantId.equals(scope.get())) {
                throw ApiException.forbidden("CROSS_MERCHANT_FORBIDDEN", "游乐项目只能登记在本商户名下");
            }
            return scope.get();
        }
        com.complex.platform.common.Strings.requireText(merchantId, "merchant_id");
        return requireAmusementMerchant(merchantId);
    }

    /** 所属游乐商户须为已登记的游乐业态商户，否则 400 AMUSEMENT_PROJECT_MERCHANT_INVALID（新建与建后改正所属商户共用，第十八批裁决 99②）。 */
    String requireAmusementMerchant(String merchantId) {
        if (!jdbc.queryForList("SELECT merchant_type FROM merchants WHERE id = ?", String.class, merchantId).contains("amusement")) {
            throw ApiException.badRequest("AMUSEMENT_PROJECT_MERCHANT_INVALID", "所属游乐商户须为已登记的游乐业态商户");
        }
        return merchantId;
    }
}
