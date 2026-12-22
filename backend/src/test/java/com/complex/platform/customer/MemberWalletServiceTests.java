package com.complex.platform.customer;

// 文件版本：V0.08

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.complex.platform.common.api.ApiException;
import com.complex.platform.common.idempotency.IdempotencyService;
import com.complex.platform.customer.dto.StoredValueFreezeRequest;
import com.complex.platform.evidence.AuditEventService;
import com.complex.platform.finance.FinanceService;
import com.complex.platform.finance.PaymentIntentRecord;
import com.complex.platform.finance.dto.PaymentIntentRequest;
import com.complex.platform.support.InMemoryIdempotencyRepository;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * 会员忠诚度 第2部分（V090）单测：储值充值（绑支付意图：无支付不加余额）/消费不足拒/冻结阻断；
 * 发卡资格/资金模式/代收应付/预收退卡。
 */
class MemberWalletServiceTests {

    private static final Instant T0 = Instant.parse("2026-01-01T00:00:00Z");

    private AuditEventService audit() {
        return new AuditEventService(event -> event);
    }

    // ============================================================
    // 储值：充值绑支付意图 —— 无支付不加余额，支付成功后入账
    // ============================================================

    @Test
    void topupAddsBalanceOnlyAfterPaymentSucceeds() {
        InMemoryRepo repo = seeded();
        FakeFinance finance = new FakeFinance();
        StoredValueService service = new StoredValueService(repo, finance, audit(), gatewayRouter(true), null, null,
                Clock.fixed(T0, ZoneOffset.UTC));

        // 发起充值：仅建支付意图（created），不建卡（第十八批裁决 105 A1：付成功才开卡）。
        PaymentIntentRecord intent = service.topup("c1", null, null, 10_000L, "wechat", "topup-1");
        assertThat(intent.status()).isEqualTo("created");
        assertThat(repo.storedValue.get("c1|null|null")).isNull();

        // 支付未成功时入账被拒（不凭空加余额，也不出卡）。
        assertThatThrownBy(() -> service.settleTopup("c1", null, null, intent.id()))
                .isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.code()).isEqualTo("PAYMENT_NOT_SUCCEEDED"));
        assertThat(repo.storedValue.get("c1|null|null")).isNull();

        // 支付成功后入账：余额 +10000。
        finance.markPaymentIntentSucceeded(intent.id());
        CustomerStoredValueTransactionRecord txn = service.settleTopup("c1", null, null, intent.id());
        assertThat(txn.txnType()).isEqualTo("topup");
        assertThat(repo.storedValue.get("c1|null|null").balanceCent()).isEqualTo(10_000L);
        // V231 资金/时间铁律：充值即支付，topup 流水 paid_at=交易完成时刻（本用例固定时钟 T0），非 null。
        assertThat(txn.paidAt()).isEqualTo(T0);

        // 重复入账同一支付意图：不重复加余额。
        CustomerStoredValueTransactionRecord again = service.settleTopup("c1", null, null, intent.id());
        assertThat(again.id()).isEqualTo(txn.id());
        assertThat(repo.storedValue.get("c1|null|null").balanceCent()).isEqualTo(10_000L);
    }

    @Test
    void consumeRejectedWhenInsufficient() {
        InMemoryRepo repo = seeded();
        FakeFinance finance = new FakeFinance();
        StoredValueService service = new StoredValueService(repo, finance, audit(), gatewayRouter(true), null, null,
                Clock.fixed(T0, ZoneOffset.UTC));
        // 充值 5000 入账
        PaymentIntentRecord intent = service.topup("c1", null, null, 5_000L, "wechat", "topup-2");
        finance.markPaymentIntentSucceeded(intent.id());
        service.settleTopup("c1", null, null, intent.id());
        // 消费 3000 OK
        service.consumeInternal("c1", null, null, 3_000L, "buy", "consume-1");
        assertThat(repo.storedValue.get("c1|null|null").balanceCent()).isEqualTo(2_000L);
        // 消费 5000 不足拒
        assertThatThrownBy(() -> service.consumeInternal("c1", null, null, 5_000L, "buy", "consume-2"))
                .isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.code()).isEqualTo("STORED_VALUE_INSUFFICIENT"));
        assertThat(repo.storedValue.get("c1|null|null").balanceCent()).isEqualTo(2_000L);
    }

    @Test
    void freezeBlocksConsumeAndUnfreezeRestores() {
        InMemoryRepo repo = seeded();
        FakeFinance finance = new FakeFinance();
        StoredValueService service = new StoredValueService(repo, finance, audit(), gatewayRouter(true), null, null,
                Clock.fixed(T0, ZoneOffset.UTC));
        service.configureMerchantCard("m1", true, "merchant_prepaid");
        settleMerchantCard(service, finance, repo, "m1", 5_000L, "topup-3");
        // 第十八批 EC 段第 638 条：通用卡冻结要批准（StoredValueFreezeApprovalJdbcIntegrationTests），这里用当场生效的商户卡。
        StoredValueFreezeService freezes = freezes(repo, service, null);

        freezes.freeze("c1", new StoredValueFreezeRequest(null, "m1", "risk", "fz-1"));
        assertThat(repo.storedValue.get("c1|null|m1").status()).isEqualTo("frozen");
        assertThatThrownBy(() -> service.consumeInternal("c1", null, "m1", 1_000L, "buy", "c-frozen"))
                .isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.code()).isEqualTo("STORED_VALUE_ACCOUNT_FROZEN"));

        freezes.unfreeze("c1", new StoredValueFreezeRequest(null, "m1", "cleared", "fz-2"));
        assertThat(repo.storedValue.get("c1|null|m1").status()).isEqualTo("active");
        CustomerStoredValueTransactionRecord txn = service.consumeInternal("c1", null, "m1", 1_000L, "buy", "c-ok");
        assertThat(txn.balanceAfterCent()).isEqualTo(4_000L);
        // V231：消费非充值支付，paid_at 必须为 null（仅 topup 记支付时刻）。
        assertThat(txn.paidAt()).isNull();
    }

    @Test
    void refundReturnsBalanceAndClosesAccount() {
        InMemoryRepo repo = seeded();
        FakeFinance finance = new FakeFinance();
        StoredValueService service = new StoredValueService(repo, finance, audit(), gatewayRouter(true), null, null,
                Clock.fixed(T0, ZoneOffset.UTC));
        PaymentIntentRecord intent = service.topup("c1", null, null, 5_000L, "wechat", "topup-4");
        finance.markPaymentIntentSucceeded(intent.id());
        service.settleTopup("c1", null, null, intent.id());
        service.refund("c1", null, null, 5_000L, "refund all", true, "refund-1");
        assertThat(repo.storedValue.get("c1|null|null").balanceCent()).isZero();
        assertThat(repo.storedValue.get("c1|null|null").status()).isEqualTo("closed");
        // AUD-060：渠道未兑付（开关关=RESERVED）→ 登记一笔 requested 退款待办，不得静默记成功。
        assertThat(finance.payoutRefunds).hasSize(1);
        assertThat(finance.payoutRefunds.get(0)).contains("5000");
    }

    @Test
    void settleTopupRejectsWhenScopeDiffersFromTopupBinding() {
        // AUD-058：入账只认充值时绑定的卡范围——指名商户卡/跨项目/他人 customerId 均拒，资金不入错卡。
        InMemoryRepo repo = seeded();
        FakeFinance finance = new FakeFinance();
        StoredValueService service = new StoredValueService(repo, finance, audit(), gatewayRouter(true), null, null,
                Clock.fixed(T0, ZoneOffset.UTC));
        PaymentIntentRecord intent = service.topup("c1", null, null, 5_000L, "wechat", "topup-scope");
        finance.markPaymentIntentSucceeded(intent.id());

        // 通用卡充值被指名入商户卡 → 拒（结算口径错位）。
        assertThatThrownBy(() -> service.settleTopup("c1", null, "m1", intent.id()))
                .isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.code()).isEqualTo("STORED_VALUE_SCOPE_MISMATCH"));
        // 跨项目 → 拒。
        assertThatThrownBy(() -> service.settleTopup("c1", "p9", null, intent.id()))
                .isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.code()).isEqualTo("STORED_VALUE_SCOPE_MISMATCH"));
        // 他人 customerId → 意图不属于该充值。
        repo.saveCustomer(new CustomerRecord("c2", "139", "139", "active", null, T0, T0, T0));
        assertThatThrownBy(() -> service.settleTopup("c2", null, null, intent.id()))
                .isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.code()).isEqualTo("VALIDATION_FAILED"));
        // 与绑定一致 → 照常入账。
        service.settleTopup("c1", null, null, intent.id());
        assertThat(repo.storedValue.get("c1|null|null").balanceCent()).isEqualTo(5_000L);
    }

    @Test
    void refundWithoutRechargeRoutesRecordsPayoutInsteadOfCallingGateway() {
        // 缺原充值分笔路线时不得拿账户编号向网关退款；余额只扣一次并登记待办。
        InMemoryRepo repo = seeded();
        FakeFinance finance = new FakeFinance();
        com.complex.platform.finance.gateway.PaymentGatewayRouter failing =
                org.mockito.Mockito.mock(com.complex.platform.finance.gateway.PaymentGatewayRouter.class);
        org.mockito.Mockito.when(failing.isGatewayEnabled()).thenReturn(true);
        org.mockito.Mockito.when(failing.refund(org.mockito.ArgumentMatchers.any()))
                .thenReturn(new com.complex.platform.finance.gateway.PaymentGatewayResult(
                        com.complex.platform.finance.gateway.PaymentGatewayResult.Status.FAILED,
                        "prov", null, "declined"));
        List<com.complex.platform.evidence.AuditEvent> refundEvents = new ArrayList<>();
        var refundAudit = new com.complex.platform.evidence.AuditEventRepository() {
            @Override public com.complex.platform.evidence.AuditEvent save(com.complex.platform.evidence.AuditEvent event) {
                refundEvents.add(event);
                return event;
            }
            @Override public List<com.complex.platform.evidence.AuditEvent> searchOperationEvents(
                    String type, String id, String actor, String event, Instant from, Instant to, int limit, String merchant) {
                return refundEvents.stream().filter(e -> type.equals(e.businessType()) && id.equals(e.businessId())
                        && event.equals(e.eventName())).toList();
            }
        };
        StoredValueService service = new StoredValueService(repo, finance, new AuditEventService(refundAudit),
                failing, null, null, Clock.fixed(T0, ZoneOffset.UTC));
        PaymentIntentRecord intent = service.topup("c1", null, null, 5_000L, "wechat", "topup-gwfail");
        finance.markPaymentIntentSucceeded(intent.id());
        service.settleTopup("c1", null, null, intent.id());

        service.refund("c1", null, null, 5_000L, "r", true, "rf-fail");
        service.refund("c1", null, null, 5_000L, "r", true, "rf-fail");
        assertThat(finance.payoutRefunds).hasSize(1);
        assertThat(repo.storedValue.get("c1|null|null").balanceCent()).isZero();
        org.mockito.Mockito.verify(failing, org.mockito.Mockito.never()).refund(org.mockito.ArgumentMatchers.any());
    }

    @Test
    void merchantCardIsolatedFromProjectCardAndOnlyConsumableByItsMerchant() {
        // B1d⑤ phase2：同一会员的「综合体通用卡」与「商户 m1 的商户级卡」互相独立；
        // 指定 m1 消费只扣 m1 卡（只扣指定的那一张）；商户卡只能在该发卡商户消费（拿 m2 范围取不到 m1 卡，不误扣）。
        InMemoryRepo repo = seeded();
        FakeFinance finance = new FakeFinance();
        StoredValueService service = new StoredValueService(repo, finance, audit(), gatewayRouter(true), null, null,
                Clock.fixed(T0, ZoneOffset.UTC));
        PaymentIntentRecord p = service.topup("c1", null, null, 8_000L, "wechat", "tp-prj");
        finance.markPaymentIntentSucceeded(p.id());
        service.settleTopup("c1", null, null, p.id());
        service.configureMerchantCard("m1", true, "merchant_prepaid");
        settleMerchantCard(service, finance, repo, "m1", 3_000L, "tp-m1");

        assertThat(repo.storedValue.get("c1|null|null").balanceCent()).isEqualTo(8_000L);
        assertThat(repo.storedValue.get("c1|null|m1").balanceCent()).isEqualTo(3_000L);

        // 指定 m1 消费只扣 m1 卡，通用卡不动。
        service.consumeInternal("c1", null, "m1", 1_000L, "buy at m1", "cs-m1");
        assertThat(repo.storedValue.get("c1|null|m1").balanceCent()).isEqualTo(2_000L);
        assertThat(repo.storedValue.get("c1|null|null").balanceCent()).isEqualTo(8_000L);

        // 商户卡只能在该商户消费：m2 范围取不到 m1 卡 → 账户不存在，不误扣 m1/通用卡。
        assertThatThrownBy(() -> service.consumeInternal("c1", null, "m2", 500L, "buy at m2", "cs-m2"))
                .isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.code()).isEqualTo("STORED_VALUE_ACCOUNT_NOT_FOUND"));
    }

    @Test
    void merchantCardRefundRuleRejectsWhenNotAllowedAndConfigRoundTrips() {
        // B1d⑤ phase3：商户配置「不可退」→ 该商户卡退款被拒；配置「可退+比例」→ 退款放行（按比例打款，余额全额扣减）。
        InMemoryRepo repo = seeded();
        FakeFinance finance = new FakeFinance();
        StoredValueService service = new StoredValueService(repo, finance, audit(), gatewayRouter(true), null, null,
                Clock.fixed(T0, ZoneOffset.UTC));
        service.refundRules = cardAsOneTopup(repo);
        platformCollectRule(repo, "m1");
        settleMerchantCard(service, finance, repo, "m1", 5_000L, "tp-m1r");

        // 商户 m1 配「不可退」→ 退款被拒，余额不动。
        service.configureMerchantRefundRule("m1", false, 10000);
        assertThat(service.getMerchantRefundRule("m1").refundAllowed()).isFalse();
        assertThatThrownBy(() -> service.refund("c1", null, "m1", 1_000L, "r", false, "rf-deny"))
                .isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.code()).isEqualTo("STORED_VALUE_REFUND_NOT_ALLOWED"));
        assertThat(repo.storedValue.get("c1|null|m1").balanceCent()).isEqualTo(5_000L);

        // 改配「可退、80%」→ 退款放行；余额按请求额全额扣减（差额为商户留存，打款按比例由渠道处理）。
        service.configureMerchantRefundRule("m1", true, 8000);
        service.refund("c1", null, "m1", 5_000L, "refund", true, "rf-ok");
        assertThat(repo.storedValue.get("c1|null|m1").balanceCent()).isZero();
        assertThat(repo.storedValue.get("c1|null|m1").status()).isEqualTo("closed");

        // 通用卡不受商户退款规则约束（默认全额可退）。
        PaymentIntentRecord p = service.topup("c1", null, null, 2_000L, "wechat", "tp-prjr");
        finance.markPaymentIntentSucceeded(p.id());
        service.settleTopup("c1", null, null, p.id());
        service.refund("c1", null, null, 2_000L, "refund", true, "rf-prj");
        assertThat(repo.storedValue.get("c1|null|null").balanceCent()).isZero();
    }

    @Test
    void merchantStaffCanOnlyOperateOwnMerchantCards() {
        // B1d⑤ phase4 员工端卡范围隔离：商户 m1 范围的员工只能冻结本商户(m1)的商户卡；
        // 操作他商户(m2)卡或综合体通用卡(merchant 空)均 CROSS_MERCHANT_FORBIDDEN；平台管理员(scope 空)放行。
        InMemoryRepo repo = seeded();
        repo.saveStoredValueAccount(new CustomerStoredValueAccountRecord("a_m1", "c1", null, "m1", 1_000L, "active", T0, T0));
        repo.saveStoredValueAccount(new CustomerStoredValueAccountRecord("a_m2", "c1", null, "m2", 1_000L, "active", T0, T0));
        repo.saveStoredValueAccount(new CustomerStoredValueAccountRecord("a_prj", "c1", null, null, 1_000L, "active", T0, T0));

        com.complex.platform.access.AuthorizationService merchantAuth =
                org.mockito.Mockito.mock(com.complex.platform.access.AuthorizationService.class);
        org.mockito.Mockito.when(merchantAuth.currentMerchantScope()).thenReturn(Optional.of("m1"));
        // 第十八批 BC 段 365-R1：冻结、解冻改按退卡范围口径（requireRefundScope 取 currentMerchantIdQuietly），替身同步
        org.mockito.Mockito.when(merchantAuth.currentMerchantIdQuietly()).thenReturn(Optional.of("m1"));
        StoredValueService m1Staff = new StoredValueService(repo, new FakeFinance(), audit(),
                gatewayRouter(true), merchantAuth, null,
                Clock.fixed(T0, ZoneOffset.UTC));

        // 本商户卡 → 放行。
        StoredValueFreezeService m1Freezes = freezes(repo, m1Staff, merchantAuth);
        assertThat(m1Freezes.freeze("c1", new StoredValueFreezeRequest(null, "m1", "risk", "fz-m1")).accountStatus()).isEqualTo("frozen");
        // 他商户卡 → 拒。
        assertThatThrownBy(() -> m1Freezes.freeze("c1", new StoredValueFreezeRequest(null, "m2", "x", "fz-m2")))
                .isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.code()).isEqualTo("CROSS_MERCHANT_FORBIDDEN"));
        // 清单 P1-1:consume 也须受卡范围约束——商户 m1 员工不得扣他商户(m2)卡(越权扣款);
        // scope 校验在状态检查之前,越权即拒不泄露卡状态。
        assertThatThrownBy(() -> m1Staff.consumeInternal("c1", null, "m2", 100L, "x", "sv-c-m2"))
                .isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.code()).isEqualTo("CROSS_MERCHANT_FORBIDDEN"));
        // 第十八批 BD 段 367-R1（BSM:833「①综合体通用卡：综合体内各商户通用」）：内部消费扣通用卡不过商户范围闸（酒吧结账按客人指定扣通用卡）。
        assertThat(m1Staff.consumeInternal("c1", null, null, 100L, "x", "sv-c-prj").balanceAfterCent()).isEqualTo(900L);
        // 综合体通用卡 → 拒（商户员工不得操作平台级卡）。
        assertThatThrownBy(() -> m1Freezes.freeze("c1", new StoredValueFreezeRequest(null, null, "x", "fz-general")))
                .isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.code()).isEqualTo("CROSS_MERCHANT_FORBIDDEN"));
        // 配置他商户退款规则 → 拒。
        assertThatThrownBy(() -> m1Staff.configureMerchantRefundRule("m2", true, 5000))
                .isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.code()).isEqualTo("CROSS_MERCHANT_FORBIDDEN"));

        // 第十八批裁决 79（BSM:833「商户级卡的发行、充值、余额与退款完全由发卡商户自行办理，不经平台」）：不挂商户的平台账号
        // （currentMerchantIdQuietly 空）碰商户卡 CROSS_MERCHANT_FORBIDDEN；综合体通用卡照常办见 StoredValueFreezeScopeJdbcIntegrationTests。
        com.complex.platform.access.AuthorizationService platformAuth =
                org.mockito.Mockito.mock(com.complex.platform.access.AuthorizationService.class);
        org.mockito.Mockito.when(platformAuth.currentMerchantScope()).thenReturn(Optional.empty());
        StoredValueService platform = new StoredValueService(repo, new FakeFinance(), audit(),
                gatewayRouter(true), platformAuth, null,
                Clock.fixed(T0, ZoneOffset.UTC));
        assertThatThrownBy(() -> freezes(repo, platform, platformAuth).freeze("c1", new StoredValueFreezeRequest(null, "m2", "x", "fz-pf")))
                .isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.code()).isEqualTo("CROSS_MERCHANT_FORBIDDEN"));
    }

    // ============================================================
    // 支付渠道开关（V093）：储值退款打款
    // ============================================================

    private com.complex.platform.finance.gateway.PaymentGatewayRouter gatewayRouter(boolean enabled) {
        com.complex.platform.terminal.TerminalDeviceRepository terminalRepo =
                org.mockito.Mockito.mock(com.complex.platform.terminal.TerminalDeviceRepository.class);
        org.mockito.Mockito.when(terminalRepo.resolveEffectiveSwitch(
                org.mockito.ArgumentMatchers.eq("*"),
                org.mockito.ArgumentMatchers.eq(com.complex.platform.finance.gateway.PaymentGatewayRouter.CAPABILITY),
                org.mockito.ArgumentMatchers.anyMap()))
                .thenReturn(Optional.of(new com.complex.platform.terminal.TerminalCapabilitySwitchRecord(
                        "tcs_payment_gateway_off", "*",
                        com.complex.platform.finance.gateway.PaymentGatewayRouter.CAPABILITY,
                        "global", "global", enabled, "test", T0, T0)));
        return new com.complex.platform.finance.gateway.PaymentGatewayRouter(terminalRepo);
    }

    @Test
    void storedValueRefundWithGatewayOnDoesNotCrashAndReturnsBalance() {
        InMemoryRepo repo = seeded();
        FakeFinance finance = new FakeFinance();
        StoredValueService service = new StoredValueService(repo, finance, audit(),
                gatewayRouter(true), null, null, Clock.fixed(T0, ZoneOffset.UTC));
        PaymentIntentRecord intent = service.topup("c1", null, null, 5_000L, "wechat", "topup-gw");
        finance.markPaymentIntentSucceeded(intent.id());
        service.settleTopup("c1", null, null, intent.id());
        // 退款：系统内余额退回；渠道打款占位不崩。
        service.refund("c1", null, null, 5_000L, "refund all", true, "refund-gw");
        assertThat(repo.storedValue.get("c1|null|null").balanceCent()).isZero();
        assertThat(repo.storedValue.get("c1|null|null").status()).isEqualTo("closed");
    }

    // ============================================================
    // 资金双花防护（B1b）：空幂等键必须拒，否则无幂等保护→可重复扣减/退款
    // ============================================================

    @Test
    void consumeRejectsBlankIdempotencyKey() {
        InMemoryRepo repo = seeded();
        FakeFinance finance = new FakeFinance();
        StoredValueService service = new StoredValueService(repo, finance, audit(), gatewayRouter(true), null, null,
                Clock.fixed(T0, ZoneOffset.UTC));
        PaymentIntentRecord intent = service.topup("c1", null, null, 5_000L, "wechat", "topup-b1b-c");
        finance.markPaymentIntentSucceeded(intent.id());
        service.settleTopup("c1", null, null, intent.id());

        assertThatThrownBy(() -> service.consumeInternal("c1", null, null, 1_000L, "buy", null))
                .isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.code()).isEqualTo("VALIDATION_FAILED"));
        assertThatThrownBy(() -> service.consumeInternal("c1", null, null, 1_000L, "buy", "   "))
                .isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.code()).isEqualTo("VALIDATION_FAILED"));
        // 余额未被扣减（空键被拒，未发生扣减）。
        assertThat(repo.storedValue.get("c1|null|null").balanceCent()).isEqualTo(5_000L);
    }

    @Test
    void refundRejectsBlankIdempotencyKey() {
        InMemoryRepo repo = seeded();
        FakeFinance finance = new FakeFinance();
        StoredValueService service = new StoredValueService(repo, finance, audit(), gatewayRouter(true), null, null,
                Clock.fixed(T0, ZoneOffset.UTC));
        PaymentIntentRecord intent = service.topup("c1", null, null, 5_000L, "wechat", "topup-b1b-r");
        finance.markPaymentIntentSucceeded(intent.id());
        service.settleTopup("c1", null, null, intent.id());

        assertThatThrownBy(() -> service.refund("c1", null, null, 1_000L, "r", false, null))
                .isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.code()).isEqualTo("VALIDATION_FAILED"));
        assertThatThrownBy(() -> service.refund("c1", null, null, 1_000L, "r", false, ""))
                .isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.code()).isEqualTo("VALIDATION_FAILED"));
        // 余额未被退减。
        assertThat(repo.storedValue.get("c1|null|null").balanceCent()).isEqualTo(5_000L);
    }

    // ============================================================
    // AUD-058/059/060/061：发卡资格 / 资金模式定格 / 代收应付 / 预收退卡
    // ============================================================

    @Test
    void merchantCardTopupRejectedOnCustomerSideEvenAfterIssuanceEnabled() {
        // 第十八批裁决 105 A2（J424-10）：客人端不给商户卡充值——发卡开没开都 409 STORED_VALUE_MERCHANT_COUNTER_ONLY，不建支付意向、不建卡；
        // 发卡资格闸改由柜台开卡充值覆盖（StoredValueCounterTopupJdbcIntegrationTests）。通用卡照常发起。
        InMemoryRepo repo = seeded();
        FakeFinance finance = new FakeFinance();
        StoredValueService service = new StoredValueService(repo, finance, audit(), gatewayRouter(true), null, null,
                Clock.fixed(T0, ZoneOffset.UTC));
        assertThatThrownBy(() -> service.topup("c1", null, "mX", 5_000L, "wechat", "tp-noissue"))
                .isInstanceOfSatisfying(ApiException.class,
                        e -> assertThat(e.code()).isEqualTo("STORED_VALUE_MERCHANT_COUNTER_ONLY"));
        service.configureMerchantCard("mX", true, "merchant_prepaid");
        assertThatThrownBy(() -> service.topup("c1", null, "mX", 5_000L, "wechat", "tp-issued"))
                .isInstanceOfSatisfying(ApiException.class,
                        e -> assertThat(e.code()).isEqualTo("STORED_VALUE_MERCHANT_COUNTER_ONLY"));
        assertThat(finance.intents).isEmpty();
        assertThat(repo.storedValue.get("c1|null|mX")).isNull();
        service.topup("c1", null, null, 1_000L, "wechat", "tp-prjok");
        assertThat(finance.intents).hasSize(1);
    }

    @Test
    void fundModeFrozenAtOpenAndIssuingMerchantOnly() {
        InMemoryRepo repo = seeded();
        FakeFinance finance = new FakeFinance();
        StoredValueService platform = new StoredValueService(repo, finance, audit(), gatewayRouter(true), null, null,
                Clock.fixed(T0, ZoneOffset.UTC));
        // 第十八批第 11 条（BSM L833；DEC-CFG-2026-08-03-11 关闭平台代收开关）：平台也不能再设平台代收。
        assertThatThrownBy(() -> platform.configureMerchantCard("mX", true, "platform_collect"))
                .isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.code()).isEqualTo("VALIDATION_FAILED"));
        platformCollectRule(repo, "mX");
        settleMerchantCard(platform, finance, repo, "mX", 5_000L, "tp-frz");
        assertThat(repo.storedValue.get("c1|null|mX").fundOwnership()).isEqualTo("platform_collect");
        // 后台改为商户预收 → 已发卡不变（仍 platform_collect）。
        platform.configureMerchantCard("mX", true, "merchant_prepaid");
        assertThat(repo.storedValue.get("c1|null|mX").fundOwnership()).isEqualTo("platform_collect");

        // 第十八批裁决 79（ENUM:86「其扣款顺序由发卡商户自定、由发卡商户在商户后台自行设置」；BSM:833「商户级卡的发行……完全由发卡商户自行办理，不经平台」）：
        // 发卡商户本商户账号可设本商户卡；不挂商户的平台账号（currentMerchantIdQuietly 空）→ MERCHANT_SCOPE_REQUIRED。
        com.complex.platform.access.AuthorizationService merchantAuth =
                org.mockito.Mockito.mock(com.complex.platform.access.AuthorizationService.class);
        org.mockito.Mockito.when(merchantAuth.currentMerchantIdQuietly()).thenReturn(Optional.of("mX"));
        StoredValueService merchantSvc = new StoredValueService(repo, finance, audit(),
                gatewayRouter(true), merchantAuth, null,
                Clock.fixed(T0, ZoneOffset.UTC));
        assertThat(merchantSvc.configureMerchantCard("mX", true, "merchant_prepaid").cardIssuanceEnabled()).isTrue();
        com.complex.platform.access.AuthorizationService platformAuth =
                org.mockito.Mockito.mock(com.complex.platform.access.AuthorizationService.class);
        StoredValueService platformSvc = new StoredValueService(repo, finance, audit(),
                gatewayRouter(true), platformAuth, null,
                Clock.fixed(T0, ZoneOffset.UTC));
        assertThatThrownBy(() -> platformSvc.configureMerchantCard("mX", true, "merchant_prepaid"))
                .isInstanceOfSatisfying(ApiException.class,
                        e -> assertThat(e.code()).isEqualTo("MERCHANT_SCOPE_REQUIRED"));
    }

    @Test
    void platformCollectConsumeGeneratesMerchantPayableAndPrepaidDoesNot() {
        InMemoryRepo repo = seeded();
        FakeFinance finance = new FakeFinance();
        StoredValueService service = new StoredValueService(repo, finance, audit(), gatewayRouter(true), null, null,
                Clock.fixed(T0, ZoneOffset.UTC));
        platformCollectRule(repo, "mPC");
        settleMerchantCard(service, finance, repo, "mPC", 5_000L, "tp-pc");
        CustomerStoredValueTransactionRecord consumed = service.consumeInternal("c1", null, "mPC", 2_000L, "buy", "cs-pc");
        assertThat(finance.merchantPayables).containsExactly("mPC|" + consumed.id() + "|2000");

        service.configureMerchantCard("mPP", true, "merchant_prepaid");
        settleMerchantCard(service, finance, repo, "mPP", 5_000L, "tp-pp");
        service.consumeInternal("c1", null, "mPP", 1_000L, "buy", "cs-pp");
        assertThat(finance.merchantPayables).hasSize(1);
    }

    @Test
    void merchantPrepaidCardRefundRejectedOnlineWhilePlatformCollectAllowed() {
        InMemoryRepo repo = seeded();
        FakeFinance finance = new FakeFinance();
        StoredValueService service = new StoredValueService(repo, finance, audit(), gatewayRouter(true), null, null,
                Clock.fixed(T0, ZoneOffset.UTC));
        service.configureMerchantCard("mPP", true, "merchant_prepaid");
        service.refundRules = cardAsOneTopup(repo);
        settleMerchantCard(service, finance, repo, "mPP", 5_000L, "tp-refuse");
        assertThatThrownBy(() -> service.refund("c1", null, "mPP", 1_000L, "r", false, "rf-prepaid"))
                .isInstanceOfSatisfying(ApiException.class,
                        e -> assertThat(e.code()).isEqualTo("STORED_VALUE_MERCHANT_PREPAID_REFUND_IN_STORE"));
        assertThat(repo.storedValue.get("c1|null|mPP").balanceCent()).isEqualTo(5_000L);

        platformCollectRule(repo, "mPC");
        settleMerchantCard(service, finance, repo, "mPC", 5_000L, "tp-pcref");
        service.refund("c1", null, "mPC", 5_000L, "refund", true, "rf-pc");
        assertThat(repo.storedValue.get("c1|null|mPC").balanceCent()).isZero();
    }

    // 积分转赠用例已随「积分转赠下线」移除（HTML：积分不支持会员间转赠）。
    // InMemoryRepo 仍保留转赠 repo 桩方法以实现 CustomerRepository 接口（转赠 repo 方法留孤儿）。

    // ============================================================
    // helpers
    // ============================================================

    /** 退款规则替身：整张商户卡当一笔充值、规则取内存仓现值；逐笔固化由 StoredValueRefundRuleVersion 两个真库类验。 */
    private static StoredValueRefundRules cardAsOneTopup(InMemoryRepo repo) {
        return new StoredValueRefundRules(null) {
            @Override
            Quote quote(String accountId, String merchantId) {
                StoredValueMerchantRefundRuleRecord rule = repo.findStoredValueMerchantRefundRule(merchantId).orElseThrow();
                long principal = repo.storedValue.values().stream().filter(card -> card.id().equals(accountId)).findFirst().orElseThrow()
                        .principalCent();
                return new Quote(List.of(new RefundBatch("批次", T0, principal, rule.refundAllowed(), rule.refundRatioBps())));
            }

            @Override
            void consume(Quote quote, long principalCent) {
            }
        };
    }

    /**
     * 第十八批裁决 105（A1、A2）：客人端不再给商户卡发起充值，发起也不再建卡。商户卡入账前提（已绑定卡范围、已付成功的支付意向）直接落在替身
     * finance 与内存仓上，入账照走 settleTopup——首次入账即开卡、开卡时定格资金模式。
     */
    private static void settleMerchantCard(StoredValueService service, FakeFinance finance, InMemoryRepo repo, String merchantId,
                                           long amountCent, String key) {
        PaymentIntentRecord intent = finance.create("stored_value_topup_merchant", "c1", amountCent, key);
        repo.bindStoredValueTopupIntent(intent.id(), "c1", null, merchantId, T0);
        finance.markPaymentIntentSucceeded(intent.id());
        service.settleTopup("c1", null, merchantId, intent.id());
    }

    /** 冻结、解冻服务：商户卡当场生效，不碰申请表与审批，这几项给空。 */
    private StoredValueFreezeService freezes(InMemoryRepo repo, StoredValueService service,
                                             com.complex.platform.access.AuthorizationService auth) {
        return new StoredValueFreezeService(null, repo, service, auth,
                new IdempotencyService(new InMemoryIdempotencyRepository(), new ObjectMapper()), null, null, audit());
    }

    /** 已定格为平台代收的商户卡规则（第十八批第 11 条关闭入口后只剩此前定格的旧卡），直写规则行以覆盖下游分支。 */
    private static void platformCollectRule(InMemoryRepo repo, String merchantId) {
        repo.saveStoredValueMerchantRefundRule(new StoredValueMerchantRefundRuleRecord(merchantId, true, 10000, true, "platform_collect", T0, T0));
    }

    private InMemoryRepo seeded() {
        InMemoryRepo repo = new InMemoryRepo();
        repo.saveCustomer(new CustomerRecord("c1", "138", "138", "active", null, T0, T0, T0));
        return repo;
    }

    /** 测试用 finance：模拟已确认渠道回执；真实渠道校验另由 M006StoredValuePaymentTests 覆盖。 */
    private static final class FakeFinance extends FinanceService {
        private final Map<String, PaymentIntentRecord> intents = new java.util.LinkedHashMap<>();
        private int seq = 0;

        FakeFinance() {
            super(null, null, null, null, null);
        }

        PaymentIntentRecord create(String type, String orderId, long amount, String key) {
            PaymentIntentRecord intent = new PaymentIntentRecord(
                    "pi_" + (++seq), type, orderId, amount, "CNY", "wechat", "created", T0, T0);
            intents.put(intent.id(), intent);
            return intent;
        }

        @Override
        public PaymentIntentRecord createPaymentIntent(PaymentIntentRequest request) {
            return create(request.businessOrderType(), request.businessOrderId(),
                    request.amountCent(), request.idempotencyKey());
        }

        @Override
        public Optional<PaymentIntentRecord> findPaymentIntent(String id) {
            return Optional.ofNullable(intents.get(id));
        }

        @Override
        public Optional<PaymentIntentRecord> findPaymentIntentForUpdate(String id) {
            return findPaymentIntent(id);
        }

        @Override
        public PaymentIntentRecord confirmOnlinePaymentIntent(String id, String merchantId, String fundMode) {
            PaymentIntentRecord intent = intents.get(id);
            if (intent == null || !"succeeded".equals(intent.status())) {
                throw ApiException.conflict("PAYMENT_NOT_SUCCEEDED", "该支付尚未成功");
            }
            return intent;
        }

        @Override
        public PaymentIntentRecord markPaymentIntentSucceeded(String id) {
            PaymentIntentRecord i = intents.get(id);
            PaymentIntentRecord s = new PaymentIntentRecord(i.id(), i.businessOrderType(),
                    i.businessOrderId(), i.amountCent(), i.currency(), i.channel(), "succeeded", i.createdAt(), T0);
            intents.put(id, s);
            return s;
        }

        // AUD-060 储值退款未兑付登记退款待办：记录调用供断言（真实实现落 finance_refunds requested）。
        final List<String> payoutRefunds = new ArrayList<>();

        @Override
        public String recordStoredValuePayoutRefund(String accountId, long payoutCent, String reason,
                                                    String merchantId, String projectId, String idempotencyKey,
                                                    boolean accountClosure) {
            String id = "refund_sv_" + idempotencyKey;
            payoutRefunds.add(id + "|" + accountId + "|" + payoutCent + "|manual");
            return id;
        }

        // AUD-059 平台代收商户卡消费逐笔应付：记录调用供断言。
        final List<String> merchantPayables = new ArrayList<>();

        @Override
        public com.complex.platform.finance.ArApItemRecord recordStoredValueMerchantPayable(
                String merchantId, String consumeTxnId, long amountCent, String idempotencyKey) {
            merchantPayables.add(merchantId + "|" + consumeTxnId + "|" + amountCent);
            return null;
        }
    }

    /** 复用 V090 相关方法的内存 repo（只实现本测试用到的方法）。 */
    private static final class InMemoryRepo implements CustomerRepository {
        final Map<String, CustomerRecord> customers = new java.util.LinkedHashMap<>();
        final Map<String, CustomerPointsAccountRecord> points = new java.util.LinkedHashMap<>();
        final List<CustomerPointsLedgerRecord> pointsLedger = new ArrayList<>();
        final Map<String, CustomerStoredValueAccountRecord> storedValue = new java.util.LinkedHashMap<>();
        final List<CustomerStoredValueTransactionRecord> storedValueTxns = new ArrayList<>();

        @Override public Optional<CustomerRecord> findCustomerByPhone(String phone) {
            return customers.values().stream().filter(c -> phone.equals(c.phone())).findFirst();
        }
        @Override public Optional<CustomerRecord> findCustomerById(String id) {
            return Optional.ofNullable(customers.get(id));
        }
        @Override public CustomerRecord saveCustomer(CustomerRecord c) { customers.put(c.id(), c); return c; }
        @Override public CustomerSessionRecord saveSession(CustomerSessionRecord s) { return s; }
        @Override public Optional<CustomerSessionRecord> findSessionByToken(String t) { return Optional.empty(); }
        @Override public int revokeSessionByToken(String t) { return 0; }
        @Override public CustomerConsentRecord saveConsent(CustomerConsentRecord c) { return c; }
        @Override public Optional<CustomerPointsAccountRecord> findPointsByCustomerId(String id) {
            return Optional.ofNullable(points.get(id));
        }
        @Override public Optional<CustomerPointsAccountRecord> findPointsByCustomerIdForUpdate(String id) {
            return Optional.ofNullable(points.get(id));
        }
        @Override public CustomerPointsAccountRecord savePoints(CustomerPointsAccountRecord a) {
            points.put(a.customerId(), a); return a;
        }
        @Override public CustomerPointsLedgerRecord savePointsLedger(CustomerPointsLedgerRecord l) {
            pointsLedger.add(l); return l;
        }
        @Override public List<CustomerPointsLedgerRecord> listPointsLedgerByCustomerId(String id) {
            return pointsLedger.stream().filter(l -> id.equals(l.customerId())).toList();
        }
        @Override public Optional<CustomerRedemptionCatalogItemRecord> findRedemptionCatalogItemById(String id) { return Optional.empty(); }
        @Override public List<CustomerRedemptionCatalogItemRecord> listActiveRedemptionCatalogItems(Instant n) { return List.of(); }
        @Override public CustomerPointsRedemptionRecord savePointsRedemption(CustomerPointsRedemptionRecord r) { return r; }
        @Override public List<CustomerPointsRedemptionRecord> listPointsRedemptionsByCustomerId(String id) { return List.of(); }
        @Override public List<CustomerBarReservationOptionResponse> listBarReservationOptions() { return List.of(); }
        @Override public Optional<com.complex.platform.bar.BarTableRecord> findActiveBarTableForReservation(String b, String t, String tt) { return Optional.empty(); }
        @Override public com.complex.platform.bar.BarReservationRecord saveCustomerBarReservation(com.complex.platform.bar.BarReservationRecord r) { return r; }
        @Override public java.util.List<com.complex.platform.bar.BarDepositRuleRecord> listDepositRules(String barId) { return java.util.List.of(); }

        // V090 storedValue（B1d⑤ 卡范围 (customer, project, merchant)）
        @Override public List<CustomerStoredValueAccountRecord> listStoredValueAccountsByCustomer(String cid) {
            return storedValue.values().stream().filter(a -> cid.equals(a.customerId())).toList();
        }
        @Override public Optional<CustomerStoredValueAccountRecord> findStoredValueAccount(String cid, String pid) {
            return findStoredValueAccount(cid, pid, null);
        }
        @Override public Optional<CustomerStoredValueAccountRecord> findStoredValueAccountForUpdate(String cid, String pid) {
            return findStoredValueAccount(cid, pid, null);
        }
        @Override public Optional<CustomerStoredValueAccountRecord> findStoredValueAccount(String cid, String pid, String mid) {
            return storedValue.values().stream()
                    .filter(a -> cid.equals(a.customerId()) && java.util.Objects.equals(pid, a.projectId())
                            && java.util.Objects.equals(mid, a.merchantId())).findFirst();
        }
        @Override public Optional<CustomerStoredValueAccountRecord> findStoredValueAccountForUpdate(String cid, String pid, String mid) {
            return findStoredValueAccount(cid, pid, mid);
        }
        @Override public CustomerStoredValueAccountRecord saveStoredValueAccount(CustomerStoredValueAccountRecord a) {
            storedValue.put(a.customerId() + "|" + a.projectId() + "|" + a.merchantId(), a); return a;
        }
        @Override public CustomerStoredValueTransactionRecord saveStoredValueTransaction(CustomerStoredValueTransactionRecord t) {
            storedValueTxns.add(t); return t;
        }
        final Map<String, StoredValueMerchantRefundRuleRecord> refundRules = new java.util.LinkedHashMap<>();
        @Override public Optional<StoredValueMerchantRefundRuleRecord> findStoredValueMerchantRefundRule(String mid) {
            return Optional.ofNullable(refundRules.get(mid));
        }
        @Override public StoredValueMerchantRefundRuleRecord saveStoredValueMerchantRefundRule(StoredValueMerchantRefundRuleRecord r) {
            refundRules.put(r.merchantId(), r); return r;
        }
        @Override public Optional<CustomerStoredValueTransactionRecord> findStoredValueTransactionByIdempotencyKey(String k) {
            return storedValueTxns.stream().filter(t -> k != null && k.equals(t.idempotencyKey())).findFirst();
        }
        @Override public boolean storedValueTransactionExistsForPaymentIntent(String pi) {
            return storedValueTxns.stream().anyMatch(t -> "topup".equals(t.txnType()) && pi.equals(t.paymentIntentId()));
        }
        // AUD-058 充值支付意图 ↔ 卡范围绑定
        final Map<String, StoredValueTopupIntentScope> topupIntents = new java.util.LinkedHashMap<>();
        @Override public int bindStoredValueTopupIntent(String pi, String cid, String pjid, String mid, Instant at) {
            StoredValueTopupIntentScope existing = topupIntents.get(pi);
            if (existing != null
                    && (!java.util.Objects.equals(existing.customerId(), cid)
                        || !java.util.Objects.equals(existing.projectId(), pjid)
                        || !java.util.Objects.equals(existing.merchantId(), mid))) {
                return 0; // AUD 复核 P1-1②：同一支付意图已绑不同卡范围 → 冲突
            }
            topupIntents.put(pi, new StoredValueTopupIntentScope(pi, cid, pjid, mid));
            return 1;
        }
        @Override public Optional<StoredValueTopupIntentScope> findStoredValueTopupIntent(String pi) {
            return Optional.ofNullable(topupIntents.get(pi));
        }

    }
}
