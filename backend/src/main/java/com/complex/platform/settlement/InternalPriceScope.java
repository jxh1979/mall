package com.complex.platform.settlement;

// 文件版本：V0.06

import static com.complex.platform.common.Strings.trimToNull;

import com.complex.platform.access.AccessActor;
import com.complex.platform.access.AuthorizationService;
import com.complex.platform.common.api.ApiException;
import com.complex.platform.settlement.JdbcSettlementConfigWriteRepository.CatalogEntryRow;
import com.complex.platform.settlement.SettlementConfigWriteRequests.InternalPriceItemRequest;
import com.complex.platform.ticketing.TicketDomainCompanyPort;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.stream.Stream;
import org.springframework.dao.EmptyResultDataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/**
 * 第十八批 AW 段 291（ENUM:54「实际提供商品或服务的主体提交，对应域主管公司审批，提交人与审批人分离：酒吧由娱乐平台公司审批，游乐由游乐公司审批，
 * 演出传媒由传媒公司审批，中央餐饮供应的酒水或小食由中央餐饮公司内部差人审批；餐饮与零售商户……统一由城市项目公司审批……业态为“其他”的商户，
 * 由其商户档案上指定的主管公司审批」；PGM:432「由公司内部提交人与审批人分离审批」；BSM:576「持授权 U 盘密钥的最高权限本人发起的操作，不需要经过任何审批」）：
 * 内部结算价的提交人与审批人范围。人员所属公司取法同 TicketRewardConfigService，域主管公司取法同 SettlementExpiryJob 到期归属。
 *
 * <p>第十八批 BP 段 354-R2、300-R1：商户的域主管公司、人员所属公司与公司名称经 {@link TicketDomainCompanyPort} 供票种写入口与票种规则审批共用，取法不变。
 */
@Component
public class InternalPriceScope implements TicketDomainCompanyPort {

    /** 内部结算价提交（V662，高敏、授出前审批）。 */
    public static final String SUBMIT = "settlement.internal_price.submit";

    private final JdbcTemplate jdbc;
    private final AuthorizationService auth;
    private final RevenueStreamAttributionRepository attributions;
    private final JdbcSettlementTransactionRepository transactions;

    public InternalPriceScope(JdbcTemplate jdbc, AuthorizationService auth, RevenueStreamAttributionRepository attributions,
                              JdbcSettlementTransactionRepository transactions) {
        this.jdbc = jdbc;
        this.auth = auth;
        this.attributions = attributions;
        this.transactions = transactions;
    }

    /** 内部结算价属敏感信息（ENUM:235 查看单独授权）：三个查看码任一。 */
    public void requireViewCode() {
        if (Stream.of("settlement.config.view", "bar.internal_settlement_price.view", "voucher.internal_price.view")
                .noneMatch(auth::currentActorHasPermission)) {
            throw ApiException.forbidden("INTERNAL_PRICE_FORBIDDEN", "内部结算价属敏感信息,仅授权后台人员可见");
        }
    }

    /**
     * 第 888 条 888-R4（BSM:1672「未获价格权限的……也无权查看或修改」「不得跨项目引用」）：能看某一家提供方的内部结算价——最高权限与平台管理员不限，
     * 商户账号只本商户，其余按审批公司或提供公司为本人公司，与目录列表（{@link #handledBy}）同一口径。
     */
    public void requireViewable(String merchantId, String providerEntityId) {
        requireViewCode();
        boolean visible;
        try {
            visible = auth.currentMerchantReadScope().map(own -> own.equals(merchantId)).orElse(true);
        } catch (ApiException error) {
            if (!"MERCHANT_SCOPE_REQUIRED".equals(error.code())) {
                throw error;
            }
            visible = handles(companyOfUser(auth.currentActor().id()), merchantId, providerEntityId);
        }
        if (!visible) {
            throw ApiException.forbidden("INTERNAL_PRICE_FORBIDDEN", "只能查看本商户，或本公司提供、由本公司审批的内部结算价");
        }
    }

    /**
     * 291-R2：只能由实际提供方提交——商户账号只报本商户、主体人员只报本公司；返回是否最高权限本人（提交即生效）。
     */
    public boolean requireSubmitter(InternalPriceItemRequest request) {
        auth.requirePermission(SUBMIT);
        AccessActor actor = auth.currentActor();
        if (auth.isMasterAuthority(actor)) {
            return true;
        }
        String merchant = request == null ? null : trimToNull(request.merchantId());
        String entity = request == null ? null : trimToNull(request.providerEntityId());
        Optional<String> own = auth.currentMerchantIdQuietly();
        boolean provider = own.isPresent()
                ? own.get().equals(merchant) && entity == null
                : merchant == null && entity != null && entity.equals(companyOfUser(actor.id()));
        if (!provider) {
            throw ApiException.forbidden("INTERNAL_PRICE_SUBMITTER_SCOPE",
                    "内部结算价只能由实际提供商品或服务的主体提交：商户人员只能报本商户的价格，经营主体人员只能报本公司提供的价格");
        }
        return false;
    }

    /** 291-R1：转正须由对应域主管公司的人审批；最高权限本人放行。 */
    public void requireApprover(CatalogEntryRow draft, String actorId) {
        if (auth.isMasterAuthority(auth.currentActor())) {
            return;
        }
        String company = approvingCompany(draft.merchantId(), draft.providerEntityId());
        if (!company.equals(companyOfUser(actorId))) {
            throw ApiException.forbidden("INTERNAL_PRICE_APPROVER_SCOPE",
                    "内部结算价须由对应域主管公司审批：本条目应由「" + companyName(company) + "」的人员审批");
        }
    }

    /**
     * 第十八批 BA 段第 355 条控制席并入（BSM:1671「实际提供商品或服务的主体提交价格，对应域主管公司审批」）：不挂商户的人员在目录列表只看本公司可办的条目——
     * 提供主体为本公司的（可提交，也由本公司内部差人审批）与域主管公司为本公司的（可审批）；定不出审批公司的条目不列。
     * ponytail: 逐条按商户算审批公司（每条一两次查询），目录条目多到成为负担时改成按商户批量算。
     */
    public List<CatalogEntryRow> handledBy(String userId, List<CatalogEntryRow> rows) {
        String company = companyOfUser(userId);
        return company == null ? List.of() : rows.stream().filter(row -> handles(company, row.merchantId(), row.providerEntityId())).toList();
    }

    private boolean handles(String company, String merchantId, String providerEntityId) {
        try {
            return company != null && company.equals(approvingCompany(merchantId, providerEntityId));
        } catch (ApiException | EmptyResultDataAccessException unresolved) {
            return false;
        }
    }

    /** 提供主体自己提供的（中央餐饮、城市项目公司自营停车等）由该主体内部差人审批；商户按业态定域主管公司。 */
    private String approvingCompany(String merchantId, String providerEntityId) {
        return providerEntityId != null ? providerEntityId : domainCompanyOfMerchant(merchantId);
    }

    /** 商户按业态定域主管公司：餐饮零售取项目城市项目公司（须恰好一家），「其他」取商户档案主管公司，游乐、演出、酒吧取收入归属；定不出 409。 */
    @Override
    public String domainCompanyOfMerchant(String merchantId) {
        return domainCompanyOfMerchant(merchantId, null);
    }

    /** 第 721 条 JDT-23：按所给项目解析（项目为空按商户主项目，即单参口径）；「其他」的档案主管公司不随项目变。 */
    @Override
    public String domainCompanyOfMerchant(String merchantId, String projectId) {
        Map<String, Object> m = jdbc.queryForMap("SELECT merchant_name, merchant_type, project_id, supervising_company_id FROM merchants WHERE id = ?",
                merchantId);
        String project = projectId != null ? projectId : (String) m.get("project_id");
        String company = switch (String.valueOf(m.get("merchant_type"))) {
            case "catering", "retail" -> {
                List<String> companies = transactions.findProjectCompanies(project);
                if (companies.size() != 1) {
                    throw ApiException.conflict("CITY_PROJECT_COMPANY_MISSING",
                            "定不出该由哪家公司负责：餐饮与零售商户由该项目城市项目公司负责，项目「" + project
                                    + "」有效城市项目公司" + companies.size() + "家，须恰好一家；请先在主体档案关联");
                }
                yield companies.getFirst();
            }
            case "other" -> {
                // 第十八批 EN 段 762-R1（ENUM:195；规矩 40 写名称不写编号）：未指定主管公司的，写明去商户档案补齐（同 TicketTypeWriteScope.requireSupervisingCompany）。
                if (m.get("supervising_company_id") == null) {
                    throw ApiException.conflict("MERCHANT_SUPERVISING_COMPANY_MISSING", "商户「" + m.get("merchant_name")
                            + "」业态为「其他」，还没有在商户档案指定主管公司；请先去商户档案补齐");
                }
                yield (String) m.get("supervising_company_id");
            }
            case "amusement" -> attributions.resolveManagementEntity(project, "amusement_ticket");
            case "media" -> attributions.resolveManagementEntity(project, "performance_ticket");
            default -> attributions.resolveManagementEntity(project, TicketDistributionSettlementService.REVENUE_STREAM_ALL_PASS_TICKET);
        };
        if (company == null) {
            throw ApiException.conflict("REVENUE_STREAM_ATTRIBUTION_MISSING",
                    "定不出该由哪家公司负责：商户「" + merchantId + "」业态的域主管公司未配置（收入归属或商户档案主管公司）；请先补齐");
        }
        return company;
    }

    /** 人员所属公司：在职已审员工档案公司，否则任职机构，否则账号机构（同 TicketRewardConfigService.requireApproverScope）。 */
    @Override
    public String companyOfUser(String userId) {
        List<String> companies = jdbc.queryForList("SELECT COALESCE((SELECT company_id FROM staff_profiles WHERE user_id=u.id AND status='active'"
                + " AND registration_status='approved' ORDER BY updated_at DESC LIMIT 1),(SELECT organization_id FROM user_position_assignments"
                + " WHERE user_id=u.id AND assigned_at<=now()),u.organization_id) FROM access_users u WHERE u.id=? AND u.status='active'"
                + " AND NOT EXISTS(SELECT 1 FROM staff_profiles s WHERE s.user_id=u.id AND (s.status<>'active' OR s.registration_status<>'approved'))",
                String.class, userId);
        return companies.size() == 1 ? companies.getFirst() : null;
    }

    @Override
    public String companyName(String companyId) {
        List<String> names = jdbc.queryForList("SELECT entity_name FROM business_entities WHERE id = ?", String.class, companyId);
        return names.isEmpty() ? companyId : names.getFirst();
    }
}
