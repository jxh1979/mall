package com.complex.platform.customer;

// 文件版本：V0.01

import static com.complex.platform.common.Strings.trimToNull;

import com.complex.platform.access.AuthorizationService;
import com.complex.platform.common.PhoneMask;
import com.complex.platform.common.api.ApiException;
import com.complex.platform.common.idempotency.IdempotencyService;
import com.complex.platform.common.idempotency.IdempotentReplayContext;
import com.complex.platform.customer.dto.StoredValueCounterRefundRequest;
import com.complex.platform.customer.dto.StoredValueRefundCodeRequest;
import com.complex.platform.customer.dto.StoredValueRefundCodeResponse;
import com.complex.platform.customer.dto.StoredValueRefundRequest;
import com.complex.platform.evidence.AuditEventService;
import com.complex.platform.evidence.AuditedOperation;
import com.complex.platform.evidence.AuditedOperationExecutor;
import com.complex.platform.gate.GuardedAction;
import com.complex.platform.ticketing.TicketingRepository;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.HexFormat;
import java.util.Map;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * 办退卡的客人确认。第十八批 EC 段第 637 条（2026-12-01 看-25 落实句「办退卡须客人短信验证码或动态码确认。」；BSM:585「凡是出示出来给人验证的二维码……
 * 都不是一张固定的图」）：客人本人出示动态退卡码，或员工发到客人档案手机号的短信验证码。最高权限与拉黑客人的待退事项同样要码；
 * 系统自动做的（账户关闭、消费退款、撤销柜台充值）不经本类，不要码。
 */
@Service
public class StoredValueRefundConfirmService {

    private static final String PERMISSION = "customer.stored_value.refund";
    private static final String BUSINESS_TYPE = "customer_stored_value";
    private static final String CODE_PREFIX = "svrf_";
    private static final AuditedOperation ISSUE = AuditedOperation.of("stored_value.refund_code_issued",
            "stored_value.refund_code_issue_failed", "not_applicable", BUSINESS_TYPE);
    private static final SecureRandom RANDOM = new SecureRandom();

    /** 员工发码的结果：只给掩码手机号。 */
    public record SmsCodeSent(String phoneMasked, Instant requestedAt) {
    }

    private final JdbcTemplate jdbc;
    private final CustomerRepository repository;
    private final CustomerService customerService;
    private final StoredValueService storedValueService;
    private final CustomerOtpVerifier otpVerifier;
    private final TicketingRepository ticketing;
    private final AuthorizationService auth;
    private final IdempotencyService idempotency;
    private final AuditedOperationExecutor operations;
    private final AuditEventService audit;

    public StoredValueRefundConfirmService(JdbcTemplate jdbc, CustomerRepository repository, CustomerService customerService,
            StoredValueService storedValueService, CustomerOtpVerifier otpVerifier, TicketingRepository ticketing, AuthorizationService auth,
            IdempotencyService idempotency, AuditedOperationExecutor operations, AuditEventService audit) {
        this.jdbc = jdbc;
        this.repository = repository;
        this.customerService = customerService;
        this.storedValueService = storedValueService;
        this.otpVerifier = otpVerifier;
        this.ticketing = ticketing;
        this.auth = auth;
        this.idempotency = idempotency;
        this.operations = operations;
        this.audit = audit;
    }

    /** 客人给本人名下未销户的卡取一枚动态退卡码：旧码当即作废，库里只存摘要，明文只在返回里。客人会话由控制器核。 */
    @Transactional
    public StoredValueRefundCodeResponse issueDynamicCode(String customerId, String accountId) {
        return operations.readSingle(ISSUE, () -> {
            String status = jdbc.queryForList("SELECT status FROM customer_stored_value_accounts WHERE id = ? AND customer_id = ? FOR UPDATE",
                    String.class, accountId, customerId).stream().findFirst().orElseThrow(StoredValueRefundConfirmService::cardNotFound);
            requireOpen(status);
            byte[] random = new byte[16];
            RANDOM.nextBytes(random);
            String code = CODE_PREFIX + HexFormat.of().formatHex(random);
            Instant now = Instant.now();
            int window = ticketing.findQrRefreshIntervalSeconds();
            Instant expiresAt = now.plusSeconds(window);
            jdbc.update("UPDATE stored_value_refund_codes SET status = 'revoked' WHERE account_id = ? AND status = 'active'", accountId);
            jdbc.update("""
                    INSERT INTO stored_value_refund_codes (id, account_id, customer_id, code_hash, issued_at, expires_at,
                        refresh_interval_seconds, status) VALUES (?,?,?,?,?,?,?,'active')
                    """, "svrc_" + UUID.randomUUID().toString().replace("-", ""), accountId, customerId, sha256Hex(code),
                    Timestamp.from(now), Timestamp.from(expiresAt), window);
            return new StoredValueRefundCodeResponse(accountId, code, expiresAt, window);
        }, issued -> ((StoredValueRefundCodeResponse) issued).accountId());
    }

    /** 员工把退卡验证码发到客人档案里的手机号。范围闸放在幂等之前，重提也要过（同 StoredValueFreezeService）。 */
    @Transactional
    @GuardedAction(capability = PERMISSION, permission = PERMISSION)
    public SmsCodeSent requestSmsCode(String customerId, StoredValueRefundCodeRequest request) {
        CustomerStoredValueAccountRecord card = repository.findStoredValueAccount(customerId, request.projectId(), request.merchantId())
                .orElseThrow(StoredValueRefundConfirmService::cardNotFound);
        StoredValueRefundLookupService.requireRefundScope(auth, card, PERMISSION);
        requireOpen(card.status());
        return idempotency.execute("requestStoredValueRefundCode:" + customerId, request.idempotencyKey(), request, () -> {
            String phone = phoneOf(customerId);
            if (phone == null) {
                throw ApiException.conflict("STORED_VALUE_CUSTOMER_PHONE_MISSING", "该客人没有可用的手机号，不能发送验证码");
            }
            customerService.enforceOtpRateLimit(phone);
            otpVerifier.requestCode(phone, PERMISSION);
            SmsCodeSent sent = new SmsCodeSent(PhoneMask.mask(phone), Instant.now());
            audit.recordSuccess("stored_value.refund_sms_code_requested", PERMISSION, BUSINESS_TYPE, card.id(), null, request.idempotencyKey(),
                    Map.of("customer_id", customerId));
            return sent;
        }, SmsCodeSent.class);
    }

    /** 线上退卡：先按原规则退，再核客人的码；码不对整笔回滚。 */
    @Transactional
    public CustomerStoredValueTransactionRecord refund(String customerId, StoredValueRefundRequest request) {
        return confirmed(storedValueService.refund(customerId, request.projectId(), request.merchantId(),
                request.amountCent() == null ? 0L : request.amountCent(), request.reason(), Boolean.TRUE.equals(request.closeAccount()),
                request.idempotencyKey()), request.verificationCode(), request.idempotencyKey());
    }

    /** 柜台退卡：同上。 */
    @Transactional
    public CustomerStoredValueTransactionRecord counterRefund(String customerId, StoredValueCounterRefundRequest request) {
        return confirmed(storedValueService.counterRefund(customerId, request.projectId(), request.merchantId(),
                request.amountCent() == null ? 0L : request.amountCent(), request.reason(), Boolean.TRUE.equals(request.closeAccount()),
                request.redemptionVoucherNo(), request.idempotencyKey()), request.verificationCode(), request.idempotencyKey());
    }

    private CustomerStoredValueTransactionRecord confirmed(CustomerStoredValueTransactionRecord txn, String code, String idempotencyKey) {
        // 同一编号重提只返回第一次的流水（PGM:303），那次已核过码、码也用掉了，不再核。
        IdempotentReplayContext request = IdempotentReplayContext.current();
        if (request != null && request.replayed()) {
            return txn;
        }
        String method = verifyAndConsume(txn.accountId(), txn.customerId(), code);
        audit.recordSuccess("stored_value.refund_confirmed", PERMISSION, BUSINESS_TYPE, txn.accountId(), null, idempotencyKey,
                Map.of("txn_id", txn.id(), "confirmation_method", method));
        return txn;
    }

    /** 核客人的码并用掉，返回核验方式。不回 401：401 只表示员工自己的登录会话失效，后台网页收到会送回登录页（同存酒的员工侧核码）。 */
    private String verifyAndConsume(String accountId, String customerId, String verificationCode) {
        String code = trimToNull(verificationCode);
        if (code != null && code.startsWith(CODE_PREFIX)) {
            if (jdbc.update("UPDATE stored_value_refund_codes SET status = 'consumed', consumed_at = now()"
                    + " WHERE account_id = ? AND customer_id = ? AND code_hash = ? AND status = 'active' AND expires_at > ?",
                    accountId, customerId, sha256Hex(code), Timestamp.from(Instant.now())) != 1) {
                throw codeInvalid();
            }
            return "dynamic_code";
        }
        String phone = phoneOf(customerId);
        if (code == null || phone == null) {
            throw codeInvalid();
        }
        customerService.enforceOtpRateLimit(phone);
        try {
            otpVerifier.verify(phone, code, PERMISSION);
        } catch (ApiException error) {
            throw "CUSTOMER_OTP_INVALID".equals(error.code()) ? codeInvalid() : error;
        }
        return "sms";
    }

    /** 客人档案手机号；已注销的客人没有，为空。 */
    private String phoneOf(String customerId) {
        return repository.findCustomerById(customerId).map(customer -> trimToNull(customer.phone())).orElse(null);
    }

    private static void requireOpen(String status) {
        if ("closed".equals(status)) {
            throw ApiException.conflict("STORED_VALUE_ACCOUNT_CLOSED", "储值账户已销户");
        }
    }

    private static ApiException cardNotFound() {
        return ApiException.notFound("STORED_VALUE_ACCOUNT_NOT_FOUND", "储值账户不存在或已被删除");
    }

    private static ApiException codeInvalid() {
        return ApiException.conflict("STORED_VALUE_REFUND_CODE_INVALID", "验证码不正确或已过期，请客人重新出示");
    }

    private static String sha256Hex(String value) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }
}
