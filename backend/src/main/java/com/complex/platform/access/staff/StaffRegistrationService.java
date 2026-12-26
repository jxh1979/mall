package com.complex.platform.access.staff;

// 文件版本：V0.08

import com.complex.platform.access.AccessActor;
import com.complex.platform.access.AccessRepository;
import com.complex.platform.access.AuthorizationService;
import com.complex.platform.access.staff.dto.StaffSelfRegistrationRequest;
import com.complex.platform.common.api.ApiException;
import com.complex.platform.common.api.PageResponse;
import com.complex.platform.common.idempotency.IdempotencyRepository;
import com.complex.platform.common.idempotency.IdempotencyService;
import com.complex.platform.evidence.AuditEventService;
import com.complex.platform.governance.BusinessEntityRecord;
import com.complex.platform.governance.MerchantOperationEntityGate;
import com.complex.platform.governance.MerchantRecord;
import com.complex.platform.governance.PlatformRepository;
import com.complex.platform.ticketing.TicketDomainCompanyPort;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Instant;
import java.util.*;
import java.util.function.Predicate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import static com.complex.platform.common.Strings.trimToNull;


/** 注册阶段尚无员工账号；公开入口只产生待审申请，不发放账号或权限。 */
@Service
public class StaffRegistrationService {
    private final JdbcStaffRepository staff;
    private final PlatformRepository platform;
    private final AccessRepository access;
    private final AuditEventService audit;
    private final IdempotencyService publicRequests;
    private final TicketDomainCompanyPort domains;
    private static final Set<String> COMPANY_ROLES = Set.of("platform", "project_company", "management_company");

    public StaffRegistrationService(JdbcStaffRepository staff, PlatformRepository platform, AccessRepository access,
            AuditEventService audit, IdempotencyRepository idempotency, ObjectMapper json, TicketDomainCompanyPort domains) {
        this.staff = staff;
        this.domains = domains;
        this.platform = platform;
        this.access = access;
        this.audit = audit;
        // 公开申请没有已认证主体，复用幂等实现的独立操作命名空间；响应仅含申请编号与状态。
        this.publicRequests = new IdempotencyService(idempotency, json);
    }

    public record CompanyOption(String id, String name) {}
    public record Receipt(String id, String registrationStatus) {}

    /**
     * 私人手机自助注册可选的公司：在用的顶层平台公司与平台自己的公司（第十八批 DV 段第 722 条 722-R1，JDV-38；BSM:1464 公司员工本人注册、商户员工由商户代交）。
     * 登记为 management_company 的对方公司不列；商户代交注册的所属公司另按 {@link #companyChain} 取运营主体，照旧放行对方公司（规矩 65）。
     */
    public List<CompanyOption> companies() {
        List<CompanyOption> options = PageResponse.all(page -> platform.listBusinessEntitiesPaged(page, 500)).stream().filter(e -> "active".equals(e.status())
                        && ("platform".equals(e.entityRole()) || MerchantOperationEntityGate.platformOwnCompany(e)))
                .map(e -> new CompanyOption(e.id(),e.entityName())).toList();
        audit.recordSuccess("staff.registration_companies_viewed", null, "business_entity", "all", null, null, Map.of("count", options.size()));
        return options;
    }

    @Transactional
    public Receipt selfRegister(StaffSelfRegistrationRequest request) {
        try {
        if (request == null) throw ApiException.badRequest("VALIDATION_FAILED", "须填写注册资料");
        String name = requireText(request.name(), "员工姓名");
        if (name.length()>128 || (request.phone()!=null && request.phone().length()>64)
                || (request.idDoc()!=null && request.idDoc().length()>128)) {
            throw ApiException.badRequest("VALIDATION_FAILED", "注册资料长度超出限制");
        }
        // U05-003/U06-002：公开入口的唯一身份证明是该私人手机安装时生成的设备公钥/指纹（不读硬件识别码）；缺失或不符即拒。
        String devicePublicKey = requireText(request.devicePublicKey(), "私人手机设备公钥");
        String deviceFingerprint = requireText(request.deviceFingerprintHash(), "私人手机设备指纹");
        byte[] der;
        try {
            der = java.util.Base64.getDecoder().decode(devicePublicKey);
        } catch (IllegalArgumentException e) {
            throw ApiException.badRequest("DEVICE_PROOF_INVALID", "设备公钥须为 Base64 编码的 X.509 公钥");
        }
        if (der.length == 0 || !deviceFingerprint.equalsIgnoreCase(sha256Hex(der))) {
            throw ApiException.badRequest("DEVICE_PROOF_INVALID", "设备指纹与设备公钥不符");
        }
        String companyId = requireText(request.companyId(), "所属公司");
        if (companies().stream().noneMatch(c -> c.id().equals(companyId))) {
            throw ApiException.badRequest("COMPANY_NOT_FOUND", "所属公司不存在或已停用");
        }
        String merchantId = trimToNull(request.merchantId());
        if (merchantId != null) {
            MerchantRecord merchant = requireMerchant(merchantId);
            if (!"self_operated".equals(merchant.cooperationForm()) || companyChain(merchant).stream().noneMatch(c -> c.id().equals(companyId))) {
                throw ApiException.badRequest("COMPANY_SELF_REGISTRATION_REQUIRED", "该商户不属于所选公司的自营商户");
            }
        }
        return publicRequests.execute("publicStaffSelfRegistration", request.idempotencyKey(), request, () -> {
            // 同一指纹只能绑定一名员工；放在幂等执行内，同一请求重放仍返回原申请编号。
            if (staff.isFingerprintBound(deviceFingerprint)) {
                throw ApiException.conflict("DEVICE_ALREADY_BOUND", "该私人手机已绑定其他员工，不能重复注册");
            }
            Instant now = Instant.now();
            var profile = new StaffProfileRecord("staff_"+UUID.randomUUID(),projectOf(companyId),merchantId,null,name,
                    trimToNull(request.phone()),trimToNull(request.idDoc()),null,"submitted",null,null,null,"active",now,now)
                    .withCompanyRoute(companyId,"company_self");
            staff.saveProfile(profile);
            // 安装即绑定：首次私人手机绑定直接生效（T1 当前实现），审批通过后即可按该凭证验签。
            staff.saveCredential(new StaffDeviceCredentialRecord("scred_"+UUID.randomUUID(), profile.id(), devicePublicKey,
                    deviceFingerprint.toLowerCase(java.util.Locale.ROOT), "active", null, "trusted", null, now, null, now, now));
            audit.recordSuccess("staff.self_registered",null,"staff_profile",profile.id(),null,request.idempotencyKey(),
                    Map.of("company_id",companyId,"registration_source","company_self","device_fingerprint_hash",deviceFingerprint));
            return new Receipt(profile.id(),profile.registrationStatus());
        },Receipt.class);
        } catch (RuntimeException exception) {
            audit.recordFailure("staff.self_register_failed", null, "staff_profile", null, null, request == null ? null : request.idempotencyKey(), exception instanceof ApiException api ? api.code() : exception.getClass().getSimpleName());
            throw exception;
        }
    }

    String actorCompany(AccessActor actor) {
        String ownCompany = staff.findProfileByUserId(actor.id()).map(StaffProfileRecord::companyId).orElse(null);
        if (ownCompany != null) return ownCompany;
        return access.findUserPositionAssignment(actor.id()).map(p -> trimToNull(p.organizationId()))
                .orElseGet(() -> requireText(actor.organizationId(), "所属公司"));
    }

    /**
     * 商户代交注册的员工所属经营主体，也是发薪主体（BSM:1501「由该员工所属经营主体依法代扣个人所得税并通过银行发放」；V445 列注释「工资单发放主体＝人员所属主体」）：
     * 商户当前生效的运营主体，没有则取档案主体（main 无主体父链，V410 已删 parent_entity_id）。审批公司另按业态定（第 721 条，{@link #domainReader}），不改所属公司。
     */
    String merchantStaffCompany(String merchantId) {
        MerchantRecord merchant = requireMerchant(requireText(merchantId,"商户"));
        if ("self_operated".equals(merchant.cooperationForm())) throw ApiException.badRequest("COMPANY_SELF_REGISTRATION_REQUIRED", "自营商户员工须在私人手机自助注册");
        // 第 721 条（JDT-28，规矩 12；ENUM:195「选“其他”的商户，必须在商户档案里指定一家主管公司并说明理由」）：
        // 档案没有主管公司就定不出由谁审批，提交即拦、不落注册单。
        if ("other".equals(merchant.merchantType()) && trimToNull(merchant.supervisingCompanyId()) == null) {
            throw ApiException.conflict("MERCHANT_SUPERVISING_COMPANY_MISSING",
                    "业态为「其他」的商户未在商户档案指定主管公司，定不出由哪家公司审批员工注册：须先在商户档案指定主管公司");
        }
        return companyChain(merchant).getFirst().id();
    }

    /**
     * 第 721 条（BSM:1464「商户员工由商户代该员工提交注册申请，经对应域公司批准后账号生效——城市项目公司、娱乐平台公司或游乐公司，按该商户所属经营域确定」；
     * 规矩 65〔JDT-25〕「该域公司的人能只读查看本域商户的全部员工」；JDT-29〔PGM:659 按项目隔离〕）：本人所属公司是员工所属商户业态对应的域公司
     * （同 {@link TicketDomainCompanyPort#domainCompanyOfMerchant(String, String)}：酒吧娱乐平台公司、游乐游乐公司、演出传媒传媒公司、餐饮零售城市项目公司、「其他」档案主管公司；
     * JDT-23：按员工登记项目〔注册单所填项目〕解析，商户在多个项目经营的，城市项目公司与收入归属取登记项目的，「其他」档案主管公司不随项目变），
     * 且员工登记项目在入口权限码可触及的项目内（本人项目、可跨项目角色勾选的项目；最高权限不受限）。这一路只读看本域商户的全部员工（全部注册与在职状态），
     * 另可审批其中商户代交的待审注册；不开放任何写口。商户账号不走这一路；全部项目可触及的、只凭可跨项目角色触及的，勾选项目里本就全部可办理，也不走这一路；
     * 定不出域公司的商户不按域公司认，列表不因一家商户的配置缺失整页失败。
     * ponytail: 逐商户查一次域公司（同一次判定内按商户与登记项目缓存），本人项目里商户上千家时改按项目批量解析。
     */
    Predicate<StaffProfileRecord> domainReader(AccessActor actor, AuthorizationService.ProjectReach reach) {
        if (trimToNull(actor.merchantId()) != null || reach.platformAdmin() || !reach.ownBySource()) return profile -> false;
        String company = actorCompany(actor);
        Map<String, Boolean> byMerchant = new HashMap<>();
        return profile -> profile.merchantId() != null && reach.covers(profile.projectId())
                && byMerchant.computeIfAbsent(profile.merchantId() + "|" + profile.projectId(), key -> {
                    try {
                        return company.equals(domains.domainCompanyOfMerchant(profile.merchantId(), profile.projectId()));
                    } catch (ApiException unresolved) {
                        return false;
                    }
                });
    }

    /** 第 721 条（BSM:1464）：商户代交的注册，本人所属公司是该商户业态域公司的可审批（范围同 {@link #domainReader}）。 */
    boolean approvesAsDomainCompany(AccessActor actor, AuthorizationService.ProjectReach reach, StaffProfileRecord profile) {
        return "merchant_submitted".equals(profile.registrationSource()) && domainReader(actor, reach).test(profile);
    }

    private String projectOf(String companyId) {
        // 员工档案 project_id 与既有 requireProjectScope（actor.organizationId）同义＝所属公司本身；main 无父链可上溯。
        return platform.findBusinessEntityById(companyId)
                .filter(e -> "active".equals(e.status()) && COMPANY_ROLES.contains(e.entityRole()))
                .map(BusinessEntityRecord::id)
                .orElseThrow(() -> ApiException.conflict("REGISTRATION_PROJECT_UNRESOLVED", "所属公司不存在、已停用或不是经营主体公司"));
    }

    private static String sha256Hex(byte[] bytes) {
        try {
            byte[] digest = java.security.MessageDigest.getInstance("SHA-256").digest(bytes);
            StringBuilder sb = new StringBuilder(digest.length * 2);
            for (byte b : digest) sb.append(String.format("%02x", b));
            return sb.toString();
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private static String requireText(String value, String label) {
        String result=trimToNull(value);
        if (result==null) throw ApiException.badRequest("VALIDATION_FAILED", "请填写"+label);
        return result;
    }

    private MerchantRecord requireMerchant(String id) {
        return platform.findMerchantById(id).filter(m -> "active".equals(m.status()) && m.archivedAt()==null && !"approved".equals(m.deleteStatus()))
                .orElseThrow(() -> ApiException.badRequest("MERCHANT_NOT_FOUND", "商户不存在、已停用或已存档"));
    }

    private List<BusinessEntityRecord> companyChain(MerchantRecord merchant) {
        // 商户的经营主体公司＝生效绑定的运营主体，否则档案上的 business_entity_id；单层，不再沿已删除的父链向上收集。
        // 775-R3：公司暂停、拉黑后名下在营的店照常办，不核公司在用。
        List<BusinessEntityRecord> companies = platform.findActiveBusinessEntityBindingByMerchantId(merchant.id())
                .map(b -> b.operationEntityId()).or(() -> Optional.ofNullable(merchant.businessEntityId()))
                .flatMap(platform::findBusinessEntityById)
                .filter(e -> COMPANY_ROLES.contains(e.entityRole())).stream().toList();
        if (companies.isEmpty()) throw ApiException.conflict("REGISTRATION_COMPANY_UNRESOLVED", "该商户尚未维护有效的经营主体公司归属，请到『组织与商户档案』，在该商户的『操作』里建主体绑定");
        return companies;
    }
}
