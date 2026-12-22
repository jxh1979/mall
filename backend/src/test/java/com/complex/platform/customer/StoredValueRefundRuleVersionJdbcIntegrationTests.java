package com.complex.platform.customer;

// 文件版本：V0.01

import static org.assertj.core.api.Assertions.assertThat;

import com.complex.platform.access.AccessActor;
import com.complex.platform.customer.dto.StoredValueCounterTopupRequest;
import com.complex.platform.finance.FinanceRepository;
import com.complex.platform.finance.PaymentIntentRecord;
import com.complex.platform.finance.dto.OfflinePaymentConfirmRequest;
import com.complex.platform.support.TestSecurityActors;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.ThreadLocalRandom;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.transaction.annotation.Transactional;

/**
 * 第十八批 EC 段第 467 条 467-R1、467-R2（ENUM:86「每笔充值固化当时的收款主体、发行主体、各通路的通道费率和退款规则版本。」；BSM:521「每一笔单据在生成时
 * 就把所用配置版本固化在单上」；ENUM:86「综合体通用卡和商户级卡的消费退款均退回原消费卡余额」）：退款规则改一次记一个版本，商户卡每笔充值记下当时的版本、
 * 可否退与比例；消费、消费退款、撤回之后各批次剩余之和都等于卡上本金。修复前规则没有版本，商户卡不写批次。
 * 列按 to_jsonb 取，缺列时是断言失败而不是语句报错。
 */
@SpringBootTest(properties = {
        "spring.datasource.url=${SETTLE_TEST_DB_URL:jdbc:postgresql://127.0.0.1:5432/complex_test}",
        "spring.datasource.username=complex",
        "spring.datasource.password=${COMPLEX_DATABASE_PASSWORD:complex_dev_pwd}"
})
@Transactional
class StoredValueRefundRuleVersionJdbcIntegrationTests {

    @Autowired private StoredValueService storedValueService;
    @Autowired private StoredValueCounterTopupService counterTopups;
    @Autowired private CustomerRepository customers;
    @Autowired private FinanceRepository financeRepository;
    @Autowired private JdbcTemplate jdbc;

    private final String s = String.format("%010d", ThreadLocalRandom.current().nextLong(10_000_000_000L));
    private final String merchantId = "mch_b153r_" + s;
    private final String customerId = "cus_b153r_" + s;
    private final String phone = "139" + s.substring(2);

    @BeforeEach
    void seed() {
        jdbc.update("INSERT INTO merchants (id, merchant_name, merchant_type, status, created_at, updated_at)"
                + " VALUES (?, ?, 'amusement', 'active', now(), now())", merchantId, "退款规则版本商户" + s);
        Instant now = Instant.now();
        customers.saveCustomer(new CustomerRecord(customerId, phone, "139****" + phone.substring(7), "active", null, null, now, now));
        String user = "usr_b153r_" + s;
        jdbc.update("INSERT INTO access_users (id, username, account_type, organization_id, merchant_id, status, created_at)"
                + " VALUES (?, ?, 'staff', 'org_1', ?, 'active', now())", user, user, merchantId);
        jdbc.update("INSERT INTO roles (id, role_name, created_at) VALUES (?, ?, now())", "role_" + user, "退款规则版本回归" + s);
        for (String code : List.of("customer.stored_value.topup", "customer.stored_value.refund", "finance.payment.register")) {
            jdbc.update("INSERT INTO role_permissions (role_id, permission_code) VALUES (?, ?)", "role_" + user, code);
        }
        jdbc.update("INSERT INTO user_roles (user_id, role_id) VALUES (?, ?)", user, "role_" + user);
        SecurityContextHolder.getContext().setAuthentication(new UsernamePasswordAuthenticationToken(
                new AccessActor(user, user, "staff", "org_1", merchantId, "active"), "token", List.of()));
    }

    @AfterEach
    void signOut() {
        TestSecurityActors.clear();
    }

    /** 467-R1：可否退或比例变了才进一版；同值再存、只改发卡开关或扣款顺序不变。 */
    @Test
    void versionMovesOnlyWhenRefundTermsChange() {
        storedValueService.configureMerchantRefundRule(merchantId, true, 8000);
        assertThat(ruleVersion()).isEqualTo("1");
        storedValueService.configureMerchantRefundRule(merchantId, true, 5000);
        assertThat(ruleVersion()).isEqualTo("2");
        storedValueService.configureMerchantRefundRule(merchantId, true, 5000);
        storedValueService.configureMerchantCard(merchantId, true, null, "bonus_first");
        storedValueService.configureMerchantCard(merchantId, false, null, "principal_first");
        assertThat(ruleVersion()).isEqualTo("2");
        storedValueService.configureMerchantRefundRule(merchantId, false, 5000);
        assertThat(ruleVersion()).isEqualTo("3");
    }

    /** 467-R2：80% 时充一笔、改 50% 再充一笔，两批各记自己的版本与比例，通路＝收款方式、费率 0；改成不可退后再充的记不可退。 */
    @Test
    void eachTopupKeepsTheRuleOfItsOwnTime() {
        rule(true, 8000);
        topup("a", 1000);
        rule(true, 5000);
        topup("b", 2000);
        rule(false, 5000);
        topup("c", 3000);
        assertThat(batches()).containsExactly("cash fee 0 v2 true 8000 left 1000", "cash fee 0 v3 true 5000 left 2000",
                "cash fee 0 v4 false 5000 left 3000");
    }

    /** 467-R2：发卡商户从没设过退款规则（V176 默认可退、全额）：批次记版本 0、可退、10000。走线下确认收款入账那条路。 */
    @Test
    void aMerchantWithoutARuleIsPinnedAsFullyRefundable() {
        TestSecurityActors.asMasterAuthority();
        Instant now = Instant.now();
        String payment = "pay_b153r_" + s;
        financeRepository.savePaymentIntent(new PaymentIntentRecord(payment, "stored_value_topup_merchant", customerId, 4000L, "CNY", "pos",
                "created", now, now));
        customers.bindStoredValueTopupIntent(payment, customerId, null, merchantId, now);
        storedValueService.confirmOfflineTopupAndSettle(payment, new OfflinePaymentConfirmRequest("b153r-cfm-" + s, null, List.of(), payment,
                4000L, "pos", now));
        assertThat(batches()).containsExactly("pos fee 0 v0 true 10000 left 4000");
    }

    /** 467-R2：消费按各批剩余比例扣，消费退款按原批次恢复，撤回退款再扣回；每一步各批剩余之和都等于卡上本金。 */
    @Test
    void batchesFollowTheCardThroughConsumeRefundAndUndo() {
        rule(true, 8000);
        topup("a", 1000);
        topup("b", 3000);
        var consume = storedValueService.consumeInternal(customerId, null, merchantId, 2000L, "商户卡消费", "b153r-c-" + s);
        assertThat(lefts()).containsExactly(500L, 1500L);
        var refund = storedValueService.refundConsumption(consume.id(), 1000L, "消费退款", "b153r-r-" + s);
        assertThat(lefts()).containsExactly(750L, 2250L);
        storedValueService.undoConsumptionRefund(refund.id(), "退款撤回", "b153r-u-" + s);
        assertThat(lefts()).containsExactly(500L, 1500L);
        assertThat(jdbc.queryForObject("SELECT principal_cent FROM customer_stored_value_accounts WHERE customer_id = ? AND merchant_id = ?",
                Long.class, customerId, merchantId)).isEqualTo(2000L);
    }

    /** 先开发卡资格再设退款规则：发卡行建行时是版本 1（可退、全额），之后每次改退款规则进一版。 */
    private void rule(boolean allowed, int bps) {
        storedValueService.configureMerchantCard(merchantId, true, null);
        storedValueService.configureMerchantRefundRule(merchantId, allowed, bps);
    }

    private void topup(String tag, long amountCent) {
        counterTopups.topup(new StoredValueCounterTopupRequest("b153r-" + tag + "-" + s, phone, amountCent, "cash", null, null));
    }

    private String ruleVersion() {
        return jdbc.queryForObject("SELECT to_jsonb(r)->>'refund_rule_version' FROM stored_value_merchant_refund_rules r WHERE merchant_id = ?",
                String.class, merchantId);
    }

    private List<String> batches() {
        return jdbc.queryForList("SELECT payment_channel || ' fee ' || fee_bps || ' v' || COALESCE(to_jsonb(b)->>'refund_rule_version', '无') || ' '"
                + " || COALESCE(to_jsonb(b)->>'refund_allowed', '无') || ' ' || COALESCE(to_jsonb(b)->>'refund_ratio_bps', '无')"
                + " || ' left ' || remaining_principal_cent FROM stored_value_topup_batches b WHERE customer_id = ? ORDER BY paid_at, id",
                String.class, customerId);
    }

    private List<Long> lefts() {
        return jdbc.queryForList("SELECT remaining_principal_cent FROM stored_value_topup_batches WHERE customer_id = ? ORDER BY paid_at, id",
                Long.class, customerId);
    }
}
