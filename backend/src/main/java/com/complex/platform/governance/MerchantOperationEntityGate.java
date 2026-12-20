package com.complex.platform.governance;

// 文件版本：V0.02

import com.complex.platform.common.api.ApiException;
import java.util.Set;

/**
 * 第十八批 DQ 段第 716 条 716-R3a（规矩 63〔JDQ2-06〕：租赁、联营、代运营、服务商接入、其他这五类合作方式的商户，运营主体不能选平台自己的公司；合作方式未定
 * 按非自营〔JDQ3-02〕；最高权限也拦〔JDQ3-04〕；只管运营主体，合同主体、结算主体不拦〔JDQ3-06〕；细化 PGM:495「区分自营、租赁、联营、代运营、服务商接入、
 * 其他等合作方式」、PGM:497「四类主体可分属不同公司」、BSM:1017「酒吧的合作方式可以是自营」）。新建绑定、激活绑定、商户建档与改合作方式时由 PlatformService
 * 调用；招商签约自动建档经新建绑定同样拦住。
 * 第十八批 DV 段第 722 条 722-R1（V410 注释 M010-002/003 答「删除」：对方公司登记为 management_company、不加角色；JDV-37、JDV-38）：「平台自己的公司」
 * 以 {@link #platformOwnCompany} 为后端唯一判定，「其他」业态主管公司候选（PlatformService）与员工自助注册公司列表（StaffRegistrationService）同用。
 */
public final class MerchantOperationEntityGate {

    // ponytail: 四家域公司按 V354 出厂编号认；将来另建同类公司时改成在主体档案上加标记
    private static final Set<String> DOMAIN_COMPANIES = Set.of("be_ent_platform", "be_amusement", "be_media", "be_central_catering");

    private MerchantOperationEntityGate() {
    }

    /** 平台自己的公司：城市项目公司按角色认，四家域公司按编号认；顶层平台公司不算（JDQ3-01），登记为 management_company 的对方公司不算。 */
    public static boolean platformOwnCompany(BusinessEntityRecord entity) {
        return "project_company".equals(entity.entityRole()) || DOMAIN_COMPANIES.contains(entity.id());
    }

    /** 非自营（含合作方式未定）商户的运营主体不能是平台自己的公司。 */
    static void require(PlatformRepository repository, String cooperationForm, String operationEntityId) {
        if ("self_operated".equals(cooperationForm) || operationEntityId == null) {
            return;
        }
        repository.findBusinessEntityById(operationEntityId)
                .filter(MerchantOperationEntityGate::platformOwnCompany)
                .ifPresent(entity -> {
                    throw ApiException.badRequest("MERCHANT_OPERATION_ENTITY_NOT_ALLOWED",
                            "非自营商户的运营主体不能选平台自己的公司；公司自己经营的请把合作方式登记为自营");
                });
    }
}
