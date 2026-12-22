package com.complex.platform.ticketing;

// 文件版本：V0.03

import static com.complex.platform.common.Strings.trimToNull;

import com.complex.platform.access.AccessActor;
import com.complex.platform.access.AuthorizationService;
import com.complex.platform.common.LocalZone;
import com.complex.platform.common.api.ApiException;
import com.complex.platform.dividend.DividendRepository;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/**
 * 第十八批 BP 段第 354 条：票种、派生价、动态价、权益模板与第三方券配置各写入口的商户与经营域范围。
 *
 * <p>354-R1（ENUM:32「单一酒吧门票由对应酒吧商户定价、销售并确认已核销部分的收入」；PGM:429「自行定价、销售并确认单一酒吧门票已核销部分的收入」；
 * BSM:707「④看不到别的商户和别的项目的数据」）：有商户号的（商户账号、派驻期内人员）只能办理本店的单一酒吧门票与本店提供的权益模板；没有商户号的人员不能办理
 * 挂了酒吧的票种。平台管理员（BSM:588「拥有系统里全部日常功能权限」）与最高权限本人（BSM:576）不受限。范围闸放在控制器入口、幂等之前。
 *
 * <p>354-R2（ENUM:32「酒吧通票由娱乐平台公司负责；纯游乐票和纯游乐通票由游乐公司负责；演出票由传媒公司负责」；PGM:419「单一经营域的定价、售票、内部结算和
 * 分配规则由对应域主管公司负责」）：没有商户号的人员只能办理本公司主管经营域的票——票属于哪个域按现表有价权益（各业态价格大于 0）的提供方定（BSM:749「零元免费
 * 权益不参与域间分配」，同跨域判定口径）；跨域组合通票与还没有有价权益的票不设域闸；绑权益只对已上架的票设域闸（组合配置逐条写入）。
 *
 * <p>300-R1（第十八批裁决 74）：域内票的票种规则由对应域主管公司的人审批，审批人资格同此处取法。
 *
 * <p>第十八批 DL 段第 615 条（看-40 操作员原话「派驻人员不允许动票价，票价只允许娱乐平台公司和主理人自己动」；第十批裁决 10「主理人取该酒吧分红方案里的主理人」）：
 * 单一酒吧门票动票价——新建票种、改价、新建派生价，派生价的存档、取消存档、申请删除，新建与发布动态价（规矩 57）——只许本店主理人（该酒吧当日生效分红方案的主理人）
 * 与娱乐平台公司的人（没有商户号即不在派驻期、所属公司是该酒吧的域主管公司）；派驻人员、本店非主理人员工、别店账号一律不行；没有生效分红方案的酒吧只剩娱乐平台公司的人
 * （规矩 58）。单一酒吧门票其余写入口（上架、存档、取消存档、申请删除、配权益、售卖设置、最低赠酒、申请可退、撤回规则版本）对娱乐平台公司的人放行（规矩 56），
 * 配权益只能配该酒吧提供的模板。JDL-24（规矩 36）：{@link #pricingScope()} 供页面预先变灰，与定价闸同一判断。
 *
 * <p>第十八批 EN 段：581-R1 {@link #pricingScope()} 一并带出可选的综合体；762-R1 没指定主管公司的「其他」商户不能进票；764-R1 域主管公司按票种所属综合体取，
 * 跨域判定与审批人判定共用（ENUM:195「选“其他”的商户，必须在商户档案里指定一家主管公司」）。
 */
@Component
public class TicketTypeWriteScope {

    static final String SCOPE_FORBIDDEN = "TICKET_TYPE_SCOPE_FORBIDDEN";

    private final AuthorizationService auth;
    private final TicketingRepository repository;
    private final TicketDomainCompanyPort port;
    private final DividendRepository dividends;
    private final JdbcTemplate jdbc;

    public TicketTypeWriteScope(AuthorizationService auth, TicketingRepository repository, TicketDomainCompanyPort port,
            DividendRepository dividends, JdbcTemplate jdbc) {
        this.auth = auth;
        this.repository = repository;
        this.port = port;
        this.dividends = dividends;
        this.jdbc = jdbc;
    }

    /** 建票：单一酒吧门票走第 615 条定价闸；通票有商户号的不能建。 */
    public void requireCreate(String barId) {
        if (unrestricted()) {
            return;
        }
        String bar = trimToNull(barId);
        if (bar != null) {
            requireBarPricing(bar);
        } else if (auth.currentMerchantIdQuietly().isPresent()) {
            throw merchantOnly();
        }
    }

    /** 改已有票种（发布、撤回、存档、售卖设置、最低赠酒杯数、申请可退）：商户闸＋域闸。票种不存在不拦，交原逻辑报 404。 */
    public void requireWrite(String ticketTypeId) {
        check(ticketTypeId, false, null);
    }

    /** 绑权益：商户闸＋已上架票的域闸（未上架票的组成不按域限制）；娱乐平台公司的人给单一酒吧门票只能配该酒吧提供的模板（规矩 56）。 */
    public void requireBind(String ticketTypeId, String templateId) {
        check(ticketTypeId, true, trimToNull(templateId));
    }

    /** 第 615 条、规矩 57：改价、新建派生价、新建动态价。单一酒吧门票只许本店主理人与娱乐平台公司的人；通票同 {@link #requireWrite}。 */
    public void requirePricing(String ticketTypeId) {
        String id = trimToNull(ticketTypeId);
        if (id == null || unrestricted()) {
            return;
        }
        String bar = repository.findTicketTypeById(id).map(type -> trimToNull(type.barId())).orElse(null);
        if (bar == null) {
            check(id, false, null);
        } else {
            requireBarPricing(bar);
        }
    }

    /** 派生价存档、取消存档、申请删除：按所属票种，单一酒吧门票算动票价（规矩 57）。 */
    public void requirePriceRule(String priceRuleId) {
        repository.findPriceRuleById(priceRuleId).ifPresent(rule -> requirePricing(rule.ticketTypeId()));
    }

    /** 动态价发布：按所属票种，单一酒吧门票算动票价（第 615 条、规矩 57）。 */
    public void requireDynamicRule(String dynamicRuleId) {
        repository.findDynamicPricingRuleById(dynamicRuleId).ifPresent(rule -> requirePricing(rule.ticketTypeId()));
    }

    /**
     * JDL-24（规矩 36「系统事先知道必被拒的先变灰并写明该走哪条路」）：当前账号能给哪些酒吧的单一酒吧门票定价，与定价闸同一判断，无副作用。
     * 平台管理员、最高权限为全部酒吧；定不出域主管公司的酒吧（定价闸会报 409）按不能定价列。
     * 581-R1：projects 为建票可选的综合体——没有商户号的给全部在用综合体，商户账号（含派驻期内人员）只给本店经营的、bar_ids 只含本店（BSM:707）。
     */
    public PricingScope pricingScope() {
        if (unrestricted()) {
            return new PricingScope(true, List.of(), null, projectOptions(null));
        }
        String own = auth.currentMerchantIdQuietly().orElse(null);
        // ponytail: 逐家酒吧判一次（每家三四次查询），酒吧多到成为负担时改成批量取主理人与域主管公司
        return new PricingScope(false, jdbc.queryForList("SELECT id FROM merchants WHERE merchant_type = 'bar' AND archived_at IS NULL"
                + " AND delete_status <> 'approved' ORDER BY id", String.class).stream().filter(bar -> {
                    try {
                        return canPrice(bar);
                    } catch (ApiException unresolved) {
                        return false;
                    }
                }).toList(), own, projectOptions(own));
    }

    private List<ProjectOption> projectOptions(String own) {
        Map<String, ProjectOption> options = new LinkedHashMap<>();
        jdbc.query("WITH shops AS (SELECT id, project_id FROM merchants WHERE "
                + (own == null ? "merchant_type = 'bar' AND archived_at IS NULL AND delete_status <> 'approved'" : "id = ?")
                + "), located AS (SELECT id, project_id FROM shops"
                + " UNION SELECT s.id, mp.project_id FROM shops s JOIN merchant_projects mp ON mp.merchant_id = s.id)"
                + " SELECT p.id, p.name, l.id AS shop_id FROM projects p " + (own == null ? "LEFT " : "") + "JOIN located l ON l.project_id = p.id"
                + " WHERE p.status = 'active' ORDER BY p.name, p.id, l.id", rs -> {
                    ProjectOption option = options.get(rs.getString("id"));
                    if (option == null) {
                        option = new ProjectOption(rs.getString("id"), rs.getString("name"), new ArrayList<>());
                        options.put(option.projectId(), option);
                    }
                    if (rs.getString("shop_id") != null) {
                        option.barIds().add(rs.getString("shop_id"));
                    }
                }, own == null ? new Object[0] : new Object[] {own});
        return List.copyOf(options.values());
    }

    /** 定价范围：all_bars 为真时 bar_ids 为空；merchant_id 为本人所属商户（派驻期内为派驻商户），没有为空。 */
    public record PricingScope(boolean allBars, List<String> barIds, String merchantId, List<ProjectOption> projects) {
    }

    /** 建票可选的综合体及在该综合体经营的酒吧。 */
    public record ProjectOption(String projectId, String projectName, List<String> barIds) {
    }

    /** 建权益模板：有商户号的只能建本店提供的。 */
    public void requireTemplateMerchant(String merchantId) {
        if (unrestricted()) {
            return;
        }
        Optional<String> own = auth.currentMerchantIdQuietly();
        if (own.isPresent() && !own.get().equals(trimToNull(merchantId))) {
            throw ApiException.forbidden(SCOPE_FORBIDDEN, "商户账号只能办理本店提供的权益模板");
        }
    }

    /** 权益模板存档、取消存档、申请删除：按模板提供方。模板不存在不拦。 */
    public void requireTemplate(String templateId) {
        repository.findEntitlementTemplateById(templateId).ifPresent(template -> requireTemplateMerchant(template.merchantId()));
    }

    /** 全场统一设置（二维码刷新间隔，BSM:741「二维码按后台统一设置的刷新间隔自动刷新」）：有商户号的不能改。 */
    public void requireNotMerchant() {
        if (!unrestricted() && auth.currentMerchantIdQuietly().isPresent()) {
            throw ApiException.forbidden(SCOPE_FORBIDDEN, "商户账号不能修改全场统一设置");
        }
    }

    /**
     * 300-R1：域内票的最终审批人须是这张票对应域主管公司的人（BSM:1673「域内规则由对应域主管公司负责」）。
     *
     * @param merchants 有价权益的提供方商户（没有有价权益时取全部权益的提供方）
     * @param projectId 票种所属综合体（空则按各商户主综合体）
     */
    public void requireDomainApprover(String approverId, Collection<String> merchants, String projectId) {
        Set<String> owners = companies(merchants, projectId);
        if (owners.size() != 1) {
            throw ApiException.conflict("TICKET_TYPE_DOMAIN_COMPANY_UNRESOLVED", "定不出这张票由哪家域主管公司审批");
        }
        String company = owners.iterator().next();
        if (!company.equals(port.companyOfUser(approverId))) {
            throw ApiException.badRequest("VALIDATION_FAILED",
                    "这张票由「" + port.companyName(company) + "」负责，最终审批人须是该公司的人员");
        }
    }

    /** 764-R1（ENUM:195「域内通票不得仅因商户业态再次做域间拆分」）：有价权益的提供方按主管公司归并后分属两家及以上公司即跨域组合通票。 */
    boolean crossDomain(Collection<String> paidMerchants, String projectId) {
        return companies(paidMerchants, projectId).size() >= 2;
    }

    /** 762-R1（ENUM:195「未指定的不得开通任何结算与分账」）：没指定主管公司的「其他」商户的权益（零元同样）不能绑进票种、不能随票发布。 */
    static void requireSupervisingCompany(Collection<TicketingRepository.TemplateProvider> providers) {
        providers.stream().filter(provider -> "other".equals(provider.merchantType()) && provider.supervisingCompanyId() == null)
                .findFirst().ifPresent(provider -> {
                    throw ApiException.conflict("MERCHANT_SUPERVISING_COMPANY_MISSING", "商户「" + provider.providerMerchantName()
                            + "」业态为「其他」，还没有在商户档案指定主管公司；请先去商户档案补齐");
                });
    }

    private void check(String ticketTypeId, boolean binding, String templateId) {
        String id = trimToNull(ticketTypeId);
        if (id == null || unrestricted()) {
            return;
        }
        TicketTypeRecord type = repository.findTicketTypeById(id).orElse(null);
        if (type == null) {
            return;
        }
        String bar = trimToNull(type.barId());
        Optional<String> own = auth.currentMerchantIdQuietly();
        if (own.isPresent()) {
            if (!own.get().equals(bar)) {
                throw merchantOnly();
            }
            return;
        }
        if (bar != null) {
            // 规矩 56：娱乐平台公司的人可整张代办单一酒吧门票；配权益只能配该酒吧提供的模板（提供方取 COALESCE(merchant_id, exclusive_merchant_id)）。
            if (!barCompanyStaff(bar)) {
                throw barOnly();
            }
            if (templateId != null && repository.findEntitlementTemplateById(templateId).filter(template -> !bar.equals(provider(template))).isPresent()) {
                throw ApiException.forbidden(SCOPE_FORBIDDEN, "单一酒吧门票只能配该酒吧提供的权益模板");
            }
            return;
        }
        if (binding && !"published".equals(type.status())) {
            return;
        }
        Set<String> owners = companies(paidProviders(repository.listTicketTypeEntitlements(id)), type.projectId());
        if (owners.size() != 1) {
            return; // 没有有价权益，或跨域组合通票
        }
        String company = owners.iterator().next();
        if (!company.equals(port.companyOfUser(auth.currentActor().id()))) {
            throw ApiException.forbidden(SCOPE_FORBIDDEN, "这张票由「" + port.companyName(company) + "」负责，只有该公司人员可以办理");
        }
    }

    /** 有价权益（各业态价格大于 0）的提供方商户。 */
    private List<String> paidProviders(List<TicketTypeEntitlementRecord> bindings) {
        List<String> templates = bindings.stream()
                .filter(binding -> binding.componentPriceCent() != null && binding.componentPriceCent() > 0L)
                .map(TicketTypeEntitlementRecord::entitlementTemplateId).distinct().toList();
        Map<String, TicketingRepository.TemplateProvider> providers = repository.findTemplateProviders(templates);
        return templates.stream().map(providers::get).filter(provider -> provider != null && provider.providerMerchantId() != null)
                .map(TicketingRepository.TemplateProvider::providerMerchantId).distinct().toList();
    }

    /** 商户清单在该综合体的域主管公司（去重）；定不出的商户由端口抛 409。 */
    private Set<String> companies(Collection<String> merchants, String projectId) {
        return merchants.stream().filter(merchant -> merchant != null).map(merchant -> port.domainCompanyOfMerchant(merchant, projectId))
                .collect(Collectors.toCollection(LinkedHashSet::new));
    }

    private void requireBarPricing(String bar) {
        if (!canPrice(bar)) {
            throw ApiException.forbidden(SCOPE_FORBIDDEN, "单一酒吧门票的新建和定价只能由本店主理人或娱乐平台公司的人员办理，派驻期内的人员不能办理");
        }
    }

    /** 第 615 条：该酒吧当日生效分红方案的主理人（第十批裁决 10），或娱乐平台公司的人；没有生效方案的酒吧只剩后者（规矩 58）。 */
    private boolean canPrice(String bar) {
        String me = auth.currentActor().id();
        return dividends.findPlanInForce(bar, LocalDate.now(LocalZone.ID)).filter(plan -> me.equals(plan.principalUserId())).isPresent()
                || barCompanyStaff(bar);
    }

    /** 第 615 条、规矩 56：娱乐平台公司的人——没有商户号（不在派驻期），所属公司是该酒吧的域主管公司。 */
    private boolean barCompanyStaff(String bar) {
        if (auth.currentMerchantIdQuietly().isPresent()) {
            return false;
        }
        String company = port.companyOfUser(auth.currentActor().id());
        return company != null && company.equals(port.domainCompanyOfMerchant(bar));
    }

    private static String provider(EntitlementTemplateRecord template) {
        String merchant = trimToNull(template.merchantId());
        return merchant != null ? merchant : trimToNull(template.exclusiveMerchantId());
    }

    private boolean unrestricted() {
        AccessActor actor = auth.currentActor();
        return auth.isPlatformAdmin(actor) || auth.isMasterAuthority(actor);
    }

    private static ApiException merchantOnly() {
        return ApiException.forbidden(SCOPE_FORBIDDEN, "商户账号只能办理本店的单一酒吧门票");
    }

    private static ApiException barOnly() {
        return ApiException.forbidden(SCOPE_FORBIDDEN, "单一酒吧门票只能由本店或娱乐平台公司的人员办理");
    }
}
