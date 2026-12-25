package com.complex.platform.customer;

// 文件版本：V0.04

import com.complex.platform.access.AuthorizationService;
import com.complex.platform.common.Strings;
import com.complex.platform.common.api.ApiException;
import com.complex.platform.common.idempotency.IdempotencyService;
import com.complex.platform.common.money.MoneyRounding;
import com.complex.platform.customer.dto.StoredValueCounterTopupRequest;
import com.complex.platform.evidence.AuditEventService;
import com.complex.platform.finance.FinanceRepository;
import com.complex.platform.finance.StoredValueCounterTopupLedgerEntries;
import com.complex.platform.gate.GuardedAction;
import com.complex.platform.gate.SensitiveLocationGuard;
import com.complex.platform.governance.MerchantOwnerAccounts;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * 第十八批 CT 段第 424 条 424-R3：发卡商户柜台开卡充值。依据：BSM:833（第十八批裁决 79 新句）「商户级卡的发行、充值、余额与退款完全由发卡商户自行办理，
 * 不经平台」「商户卡仍由发卡商户直接收款和退款」「商户的员工只能管理本商户发行的储值卡」「充值必须支付成功才入账、不凭空加余额」；BSM:1066、ENUM:107
 * 「现金（记收款人）、POS（记流水号+收款人）」；ENUM:86「须在客人充值之前告知」「每笔充值一样拆为本金与赠送金两段分别记账」；BSM:1630、BSM:1876、
 * 第十八批裁决 31（现场收款查位置）；BSM:1596、BSM:1598（储值充值到账短信）；BSM:902（后台不得新增会员）；PGM:303（重复提交返回第一次的结果并提示已完成）。
 *
 * <p>按当前账号分支。挂商户的账号只办本商户卡（卡范围：客人、项目为空、本商户，与酒吧结账扣商户卡同一范围），柜台收款不建财务支付意向（钱在发卡商户处，
 * 不进平台核算，AUD-059）。不挂商户的账号办所选综合体的通用卡（第十八批裁决 105 A3，J424-129「项目公司服务台员工按手机号给已注册客人开通用卡，收现金或POS
 * （记收款人、POS流水号），即时入账、发到账短信，钱记长沙项目公司预收款，写法同商户柜台。」；ENUM:86「充值资金由长沙项目公司统一收取并作为预收款挂账」）：
 * 项目侧按本码可触及的项目（同柜台退卡 376-R1 口径），平台管理员与最高权限任一启用综合体；写收款通路批次（TK-19）并记该综合体预收（与通用卡线上充值同一
 * 内部核算口径）。两种卡的收款方式、POS 流水号与收款人都记在 stored_value_counter_topups。
 */
@Service
public class StoredValueCounterTopupService {

    static final String PERMISSION = "customer.stored_value.topup";
    private static final String OPERATION = "counterTopupStoredValue";

    private final CustomerRepository repository;
    private final StoredValueService storedValueService;
    private final JdbcStoredValueCounterTopupRepository counterTopups;
    private final AuthorizationService authorizationService;
    private final SensitiveLocationGuard locationGuard;
    private final IdempotencyService idempotencyService;
    private final AuditEventService auditEventService;
    private final FinanceRepository financeRepository;
    private final StoredValueCounterTopupLedgerEntries ledgerEntries;
    private final MerchantOwnerAccounts owners;

    public StoredValueCounterTopupService(CustomerRepository repository, StoredValueService storedValueService,
            JdbcStoredValueCounterTopupRepository counterTopups, AuthorizationService authorizationService,
            SensitiveLocationGuard locationGuard, IdempotencyService idempotencyService, AuditEventService auditEventService,
            FinanceRepository financeRepository, StoredValueCounterTopupLedgerEntries ledgerEntries, MerchantOwnerAccounts owners) {
        this.repository = repository;
        this.storedValueService = storedValueService;
        this.counterTopups = counterTopups;
        this.authorizationService = authorizationService;
        this.locationGuard = locationGuard;
        this.idempotencyService = idempotencyService;
        this.auditEventService = auditEventService;
        this.financeRepository = financeRepository;
        this.ledgerEntries = ledgerEntries;
        this.owners = owners;
    }

    // PGM:528：商户老板不办一线柜台充值，原办理人错充需退款的走退卡。主理人账号可以不挂商户号。
    String counterTopupBlockedReason() {
        var actor = authorizationService.currentActor();
        return !authorizationService.isMasterAuthority(actor) && owners.isMerchantOwner(actor.id())
                ? "商户老板不办理柜台充值，请由有权限的员工办理。已发生错充需退款的，请走正常退卡流程。" : null;
    }

    public void requireCounterOperator() {
        String blocked = counterTopupBlockedReason();
        if (blocked != null) {
            throw ApiException.forbidden("COUNTER_TOPUP_OWNER_FORBIDDEN", blocked);
        }
    }

    /**
     * ENUM:86 充值前告知：将办的卡的扣款顺序、赠送金与退卡规则，由柜台员工向客人说明。挂商户的账号读本商户卡，另带发卡状态（第十八批裁决 105 推出项 D7，
     * 规矩 36「进开卡区即知」）；不挂商户的账号读所选综合体的通用卡（A3、D8），通用卡无发卡闸，发卡状态为空。
     */
    public StoredValueCounterTopupRulesView rules(String projectId) {
        authorizationService.requirePermission(PERMISSION);
        String merchantId = authorizationService.currentMerchantIdQuietly().orElse(null);
        if (merchantId == null) {
            return new StoredValueCounterTopupRulesView(storedValueService.topupRules(generalCardProject(projectId), null), null, counterTopupBlockedReason());
        }
        return new StoredValueCounterTopupRulesView(storedValueService.topupRules(null, merchantId), issuanceStatus(merchantId), counterTopupBlockedReason());
    }

    /** 第十八批裁决 105 A3：不挂商户的账号可办通用卡的已启用综合体（项目侧按本码可触及的项目，平台管理员与最高权限全部）；挂商户的账号为空。 */
    public List<JdbcStoredValueCounterTopupRepository.CounterTopupProject> projects() {
        authorizationService.requirePermission(PERMISSION);
        if (authorizationService.currentMerchantIdQuietly().isPresent()) {
            return List.of();
        }
        AuthorizationService.ProjectReach reach = authorizationService.projectReach(authorizationService.currentActor(), PERMISSION);
        return counterTopups.activeProjects().stream().filter(project -> reach.covers(project.projectId())).toList();
    }

    @Transactional
    @GuardedAction(capability = PERMISSION, permission = PERMISSION)
    public CustomerStoredValueTransactionRecord topup(StoredValueCounterTopupRequest request) {
        String merchantId = authorizationService.currentMerchantIdQuietly().orElse(null);
        String projectId = merchantId == null ? generalCardProject(request.projectId()) : null;
        // 现场收款进定位闸，且在幂等之前：重放不能绕过（裁决 31）。按办理柜台所在综合体判（推出项 D2，第十八批裁决 18「按业务发生地」）：
        // 商户卡按本商户主项目与各已批准经营项目，通用卡按所选综合体。
        locationGuard.checkAny(OPERATION, merchantId == null ? List.of(projectId) : financeRepository.listMerchantOperatingProjectIds(merchantId));
        return idempotencyService.execute(OPERATION, request.idempotencyKey(), request, () -> credit(merchantId, projectId, request),
                CustomerStoredValueTransactionRecord.class);
    }

    /** merchantId 与 projectId 恰有一个：商户卡办本商户卡，通用卡办所选综合体的卡。 */
    private CustomerStoredValueTransactionRecord credit(String merchantId, String projectId, StoredValueCounterTopupRequest request) {
        requireCounterOperator();
        String method = request.paymentMethod().trim();
        if (!"cash".equals(method) && !"pos".equals(method)) {
            throw ApiException.badRequest("VALIDATION_FAILED", "收款方式只能是现金或 POS 刷卡");
        }
        String posNo = "pos".equals(method) ? Strings.requireText(request.posTransactionNo(), "pos_transaction_no") : null;
        // 收款人一律取办理这一笔的那一次登录会话的操作人（同酒吧结账）。
        String cashier = authorizationService.currentActor().id();
        CustomerRecord customer = requireTopupCustomer(repository.findCustomerByPhone(request.phone().trim()));
        if (merchantId != null) {
            storedValueService.requireCardIssuanceEnabled(merchantId);
        }
        Instant now = Instant.now();
        CustomerStoredValueAccountRecord account = openCard(customer.id(), projectId, merchantId);
        Optional<CustomerRepository.StoredValueBonusVersion> bonus = storedValueService.bonusVersion(projectId, merchantId, now);
        long principalCent = request.amountCent();
        long bonusCent = bonus.map(version -> MoneyRounding.bpsOf(principalCent, version.bps())).orElse(0L);
        long principalAfter = account.principalCent() + principalCent;
        long bonusAfter = account.bonusCent() + bonusCent;
        repository.saveStoredValueAccount(storedValueService.withSplit(account, principalAfter, bonusAfter, account.status(), now));
        CustomerStoredValueTransactionRecord txn = repository.saveStoredValueTransaction(new CustomerStoredValueTransactionRecord(
                "svtxn_" + UUID.randomUUID().toString().replace("-", ""), account.id(), customer.id(), "topup",
                principalCent + bonusCent, principalAfter + bonusAfter, null, "柜台充值",
                "svct_" + UUID.randomUUID().toString().replace("-", ""), now, now, principalCent, bonusCent,
                bonus.map(CustomerRepository.StoredValueBonusVersion::id).orElse(null)));
        // TK-19：每笔充值保留剩余本金、支付通路与收款时固化的通路费率（批次编号＝流水编号），通路＝收款方式；未配置通路费＝0，不拒入账。
        // 467-R2：商户卡也写批次，不涉平台通路费，另记当时的退款规则。
        CustomerRepository.StoredValueRouteFee fee = merchantId == null ? repository.findStoredValueRouteFee(projectId, method)
                : new CustomerRepository.StoredValueRouteFee(null, 0, null);
        repository.saveStoredValueTopupBatch(new StoredValueTopupBatchRecord(txn.id(), account.id(), customer.id(), projectId, method,
                fee.feeBps(), fee.configId(), fee.configVersion(), principalCent, principalCent, now));
        String prepaidItemId = null;
        if (merchantId == null) {
            // ENUM:86「充值资金由长沙项目公司统一收取并作为预收款挂账」：记该综合体预收；营业日已封账 409 DAY_CLOSE_LOCKED，整笔回滚。
            prepaidItemId = ledgerEntries.recordGeneralCardTopup(txn.id(), projectId, principalCent);
        }
        counterTopups.insert(txn.id(), merchantId, projectId, method, posNo, cashier, prepaidItemId, now);
        Map<String, Object> detail = new LinkedHashMap<>();
        if (projectId != null) {
            detail.put("project_id", projectId);
        }
        detail.put("payment_method", method);
        if (posNo != null) {
            detail.put("pos_transaction_no", posNo);
        }
        detail.put("amount_cent", principalCent);
        auditEventService.recordSuccess("stored_value.counter_topup", PERMISSION, "customer_stored_value", account.id(), null,
                request.idempotencyKey(), detail);
        storedValueService.notifyStoredValueAfterCommit(txn, account, StoredValueService.NOTIFICATION_EVENT_TOPUP,
                StoredValueService.STORED_VALUE_TOPUP_TEMPLATE, "svtopup:" + txn.id(), principalCent, principalAfter + bonusAfter);
        return txn;
    }

    /** 与客人端充值同一账号状态口径：拉黑、注销的不办；后台不建会员。 */
    CustomerRecord requireTopupCustomer(Optional<CustomerRecord> customer) {
        return customer.filter(found -> "active".equals(found.status()) || "suspended".equals(found.status()))
                .orElseThrow(() -> ApiException.notFound("CUSTOMER_NOT_FOUND", "该手机号未注册会员或账户不可用，请客人先在客人端注册"));
    }

    /**
     * 锁住要入账的卡，没有就新建。退卡并销卡的老客人再入账：卡范围唯一，同一张卡恢复正常后入账（销卡时本金已退清、赠送金已作废）；冻结卡照旧入账、
     * 状态不变。
     */
    CustomerStoredValueAccountRecord openCard(String customerId, String projectId, String merchantId) {
        CustomerStoredValueAccountRecord account = storedValueService.loadOrCreateAccountForUpdate(customerId, projectId, merchantId);
        if (!"closed".equals(account.status())) {
            return account;
        }
        if (merchantId == null) {
            // 通用卡销卡时本金已退清：旧批次剩余本金一并清零，此后消费只按本次及以后的批次分摊通路费（TK-19）。
            for (StoredValueTopupBatchRecord batch : repository.listOpenStoredValueTopupBatchesForUpdate(account.id())) {
                repository.addStoredValueTopupBatchRemaining(batch.id(), -batch.remainingPrincipalCent());
            }
        }
        return storedValueService.withSplit(account, account.principalCent(), account.bonusCent(), "active", Instant.now());
    }

    /**
     * 不挂商户的账号办综合体通用卡（A3）：所选综合体必填；须在本码可触及的项目内（项目侧按本人项目与可跨项目角色勾选的项目，376-R1；
     * 平台管理员与最高权限任一），否则 403 CROSS_PROJECT_FORBIDDEN；须为已启用的综合体。
     */
    private String generalCardProject(String requested) {
        String projectId = Strings.requireText(requested, "project_id");
        authorizationService.requireReachableProject(projectId, PERMISSION, "无权为该综合体办理通用卡充值");
        if (!counterTopups.projectActive(projectId)) {
            throw ApiException.badRequest("VALIDATION_FAILED", "综合体不存在或未生效");
        }
        return projectId;
    }

    /** D7：发卡闸在读规则时不报错、只给状态（酒吧先于持股、持股先于开关，同 requireCardIssuanceEnabled 的判定顺序）。 */
    private String issuanceStatus(String merchantId) {
        try {
            storedValueService.requireCardIssuanceEnabled(merchantId);
            return "issuable";
        } catch (ApiException blocked) {
            return switch (blocked.code()) {
                case "MERCHANT_CARD_BAR_NOT_ISSUABLE" -> "bar_merchant";
                case "MERCHANT_CARD_PLATFORM_MAJORITY" -> "platform_majority";
                case "STORED_VALUE_CARD_ISSUANCE_DISABLED" -> "issuance_disabled";
                default -> throw blocked;
            };
        }
    }
}
